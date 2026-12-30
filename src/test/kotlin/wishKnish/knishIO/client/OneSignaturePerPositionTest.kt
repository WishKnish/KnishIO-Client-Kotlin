package wishKnish.knishIO.client

import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import strikt.api.expectThat
import strikt.api.expectThrows
import strikt.assertions.contains
import strikt.assertions.hasSize
import strikt.assertions.isA
import strikt.assertions.isEqualTo
import strikt.assertions.isNotNull
import strikt.assertions.isNull
import strikt.assertions.isTrue
import wishKnish.knishIO.client.LoopbackLedger.Cut
import wishKnish.knishIO.client.LoopbackLedger.Fault
import wishKnish.knishIO.client.LoopbackLedger.Reply
import wishKnish.knishIO.client.data.MetaData
import wishKnish.knishIO.client.data.json.variables.MoleculeMutationVariable
import wishKnish.knishIO.client.exception.HttpStatusException
import wishKnish.knishIO.client.exception.InvalidResponseException
import wishKnish.knishIO.client.exception.UnauthenticatedException
import wishKnish.knishIO.client.exception.UnknownOutcomeException
import wishKnish.knishIO.client.libraries.Crypto
import wishKnish.knishIO.client.libraries.Shake256
import wishKnish.knishIO.client.mutation.MutationCreateMeta
import java.net.URI
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** The record of spent positions is atomic, shared by every client of the process, and forgets nothing. */
class OneSignaturePerPositionTest {
  private var secret = Crypto.generateSecret()
  private var pointer = Wallet(secret, "USER", otsVersion = 2)

  private fun KnishIOClient.write(value: String = "v") = createMeta("T", "1", mutableListOf(MetaData("k", value)))

  private fun unknown(operation: () -> Any): UnknownOutcomeException = expectThrows<UnknownOutcomeException> { operation() }.subject

  private fun LoopbackLedger.client() = KnishIOClient(listOf(uri)).also {
    it.setSecret(secret)
    it.authTokenObjects[uri.toASCIIString()] = session(pointer)
  }

  private fun session(block: (LoopbackLedger, SignatureRecorder, KnishIOClient) -> Unit) = LoopbackLedger().use { ledger ->
    secret = Crypto.generateSecret()
    pointer = Wallet(secret, "USER", otsVersion = 2)
    ledger.setHead(pointer)
    SignatureRecorder().use { recorder -> ledger.client().use { block(ledger, recorder, it) } }
  }

  /** Runs [writes] on a thread each; all stand in `Molecule.sign`, before the guard, at the same time. */
  private fun race(recorder: SignatureRecorder, vararg writes: () -> Any): List<Result<Any>> {
    val barrier = CyclicBarrier(writes.size)
    recorder.beforeGuard = { barrier.await(20, TimeUnit.SECONDS) }
    val results = arrayOfNulls<Result<Any>>(writes.size)
    writes.mapIndexed { i, write -> thread { results[i] = runCatching(write) } }.forEach { it.join(60000) }
    recorder.beforeGuard = null
    return results.map { it!! }
  }

  @TestFactory
  fun `concurrent writes at one head make one signature`(): List<DynamicTest> = listOf(true, false).map { oneClient ->
    DynamicTest.dynamicTest(if (oneClient) "one client" else "two clients of one secret") {
      session { ledger, recorder, client ->
        ledger.client().use { other ->
          val results = race(recorder, { client.write("one") }, { (if (oneClient) client else other).write("two") })
          expectThat(recorder.signatures).hasSize(1)
          expectThat(ledger.proposals).hasSize(1)
          expectThat(results.count { it.isSuccess }).isEqualTo(1)
          expectThat(results.firstNotNullOf { it.exceptionOrNull() }).isA<UnknownOutcomeException>()
            .get { molecularHash }.isEqualTo(recorder.signatures.single().molecularHash)
        }
      }
    }
  }

  @Test
  fun `another client of the same secret is refused at a spent head`() = session { ledger, recorder, client ->
    ledger.faults.add(Fault(store = null) { Reply("no", 429) })
    val handle = expectThrows<HttpStatusException> { client.write() }.subject.handle!!
    ledger.client().use { other ->
      expectThat(unknown { other.write("different") }.handle).isEqualTo(handle)
      expectThat(recorder.signatures).hasSize(1)
      expectThat(other.resubmit(handle).success()).isTrue()
    }
    expectThat(client.write("next").success()).isTrue()
  }

  @TestFactory
  fun `a caller-built molecule the SDK signs is guarded`(): List<DynamicTest> = listOf(true, false).map { viaClient ->
    DynamicTest.dynamicTest(if (viaClient) "createMoleculeMutation" else "a mutation the caller constructs") {
      session { _, recorder, client ->
        val mutation = {
          val own = Molecule(secret, Wallet(secret, "USER", pointer.position, otsVersion = 2), Wallet.create(secret, "USER", otsVersion = 2))
          if (viaClient) client.createMoleculeMutation(MutationCreateMeta::class, own) as MutationCreateMeta else MutationCreateMeta(client.client(), own)
        }
        // Both exist before the first is signed.
        val (first, second) = mutation() to mutation()
        first.fillMolecule("T", "1", mutableListOf(MetaData("k", "one")))
        val guard = unknown { second.fillMolecule("T", "1", mutableListOf(MetaData("k", "two"))) }
        expectThat(guard.molecularHash).isEqualTo(first.molecule()!!.molecularHash!!)
        expectThat(recorder.signatures).hasSize(1)
      }
    }
  }

  @Test
  fun `a head that goes back to any earlier position is refused before signing`() = session { ledger, recorder, client ->
    val heads = mutableListOf<String>()
    repeat(80) {
      heads.add(ledger.head)
      if (it % 7 == 0) ledger.faults.add(Fault("rejected", "policy"))
      client.write("$it")
    }
    val signed = recorder.signatures.size
    expectThat(signed).isEqualTo(80)
    listOf(0, 1, 2, 7, 35, 63, 77, 79).forEach {
      ledger.head = heads[it]
      val error = runCatching { client.write("again") }.exceptionOrNull()
      expectThat(error is UnknownOutcomeException || error is InvalidResponseException).describedAs("head $it: $error").isTrue()
    }
    expectThat(recorder.signatures).hasSize(signed)
  }

  /** The key derivation reads a position as a number, and text that is not hex as the hash of that text. */
  @TestFactory
  fun `another spelling of a spent position is the same position`(): List<DynamicTest> {
    val digits = "00" + "c0ffee1".repeat(9).take(62)
    val text = "not a hex position"
    val number = Shake256.hash(text, 32)
    fun spellings(position: String) = listOf(position.uppercase(), position.trimStart('0'), "000$position")
    val asSource = (spellings(digits).map { digits to it } + listOf(number to text, text to number)).map { (first, second) ->
      DynamicTest.dynamicTest("source wallet: $first, then $second") {
        session { ledger, recorder, client ->
          val source = { position: String -> Wallet(secret, "USER", position, otsVersion = 2) }
          expectThat(source(second).address).isEqualTo(source(first).address)
          ledger.faults.add(Fault(store = null) { Reply("no", 429) })
          val write = { position: String ->
            val mutation = client.createMoleculeMutation(MutationCreateMeta::class, client.createMolecule(sourceWallet = source(position))) as MutationCreateMeta
            mutation.fillMolecule("T", "1", mutableListOf(MetaData("k", position)))
            mutation.execute(MoleculeMutationVariable(mutation.molecule()!!))
          }
          val handle = expectThrows<HttpStatusException> { write(first) }.subject.handle
          expectThat(unknown { write(second) }.handle).isEqualTo(handle)
          expectThat(recorder.signatures).hasSize(1)
        }
      }
    }
    val asHead = spellings(digits).map { spelling ->
      DynamicTest.dynamicTest("head: $digits, then $spelling") {
        session { ledger, recorder, client ->
          pointer = Wallet(secret, "USER", digits, otsVersion = 2)
          ledger.setHead(pointer)
          ledger.faults.add(Fault(store = null) { Reply("no", 429) })
          val handle = expectThrows<HttpStatusException> { client.write() }.subject.handle
          ledger.head = LoopbackLedger.headJson(pointer.bundle!!, spelling, pointer.address!!)
          val error = runCatching { client.write("different") }.exceptionOrNull()
          if (spelling.length == 64) {
            expectThat(error).isA<UnknownOutcomeException>().get { this.handle }.isEqualTo(handle)
          } else {
            // Not 64 characters: the head check refuses it as malformed.
            expectThat(error).isA<InvalidResponseException>().get { message!! }.contains("no valid position")
          }
          expectThat(recorder.signatures).hasSize(1)
        }
      }
    }
    return asSource + asHead
  }

  @TestFactory
  fun `nothing the client is told makes it forget a position`(): List<DynamicTest> = mapOf<String, (LoopbackLedger, KnishIOClient) -> Unit>(
    "another validator and back" to { ledger, client ->
      client.client().setUri(URI("http://127.0.0.1:1/graphql"))
      client.client().setUri(ledger.uri)
    },
    "another secret and back" to { _, client ->
      client.setSecret(Crypto.generateSecret())
      client.setSecret(secret)
    },
    "another cell" to { _, client -> client.setCellSlug("B") },
    "a logout" to { ledger, client ->
      client.deinitialize()
      client.setSecret(secret)
      client.authTokenObjects[ledger.uri.toASCIIString()] = ledger.session(pointer)
    }
  ).map { (case, change) ->
    DynamicTest.dynamicTest(case) {
      session { ledger, recorder, client ->
        ledger.faults.add(Fault(store = null) { Reply("no", 429) })
        val handle = expectThrows<HttpStatusException> { client.write() }.subject.handle
        change(ledger, client)
        expectThat(unknown { client.write("different") }.handle).isEqualTo(handle)
        expectThat(recorder.signatures).hasSize(1)
      }
    }
  }

  @Test
  fun `an unknown login stays unknown after a refused resubmission`() = session { ledger, recorder, client ->
    ledger.faults.add(Fault(store = null) { Reply(it, cut = Cut.BEFORE_REPLY) })
    client.authTokenObjects[ledger.uri.toASCIIString()] = null
    ledger.head = "null"
    val handle = unknown { client.requestAuthToken(secret = secret) }.handle
    ledger.faults.add(Fault(store = null) { Reply("busy", 429) })
    expectThrows<HttpStatusException> { client.resubmit(handle) }

    val implicit = unknown { client.write() }
    expectThat(implicit.handle).isEqualTo(handle)
    expectThat(implicit.message!!).contains("unknown")
    expectThat(recorder.signatures).hasSize(1)
  }

  @Test
  fun `a rejection carries the handle, and with the head unmoved the guard says what can be done`() = session { ledger, recorder, client ->
    ledger.faults.add(Fault("rejected", "catching up", movesHead = false))
    val response = client.write()
    val handle = response.handle
    expectThat(response.status()).isEqualTo("rejected")
    expectThat(handle).isNotNull().get { molecule }.isEqualTo(ledger.writes.single().molecule)
    val guard = unknown { client.write("different") }
    expectThat(guard.handle).isEqualTo(handle)
    expectThat(guard.message!!).contains("temporary").contains("resubmit").contains("process")
    expectThat(recorder.signatures).hasSize(1)

    ledger.setHead(Wallet(secret, "USER", otsVersion = 2))
    expectThat(client.write("accepted").handle).isNull()
  }

  @Test
  fun `a rejected login carries the handle`() = LoopbackLedger().use { ledger ->
    KnishIOClient(listOf(ledger.uri)).use { client ->
      ledger.faults.add(Fault("rejected", "no"))
      val error = expectThrows<UnauthenticatedException> { client.requestAuthToken(secret = secret) }.subject
      expectThat(error.handle).isNotNull().get { molecule }.isEqualTo(ledger.logins.single().molecule)
    }
    Unit
  }
}
