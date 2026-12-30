package wishKnish.knishIO.client

import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import strikt.api.expectThat
import strikt.api.expectThrows
import strikt.assertions.contains
import strikt.assertions.hasSize
import strikt.assertions.isEmpty
import strikt.assertions.isEqualTo
import strikt.assertions.isFalse
import strikt.assertions.isNotEqualTo
import strikt.assertions.isTrue
import wishKnish.knishIO.client.LoopbackLedger.Companion.text
import wishKnish.knishIO.client.LoopbackLedger.Cut
import wishKnish.knishIO.client.LoopbackLedger.Fault
import wishKnish.knishIO.client.LoopbackLedger.Reply
import wishKnish.knishIO.client.data.MetaData
import wishKnish.knishIO.client.data.RecoveryHandle
import wishKnish.knishIO.client.data.json.variables.MoleculeMutationVariable
import wishKnish.knishIO.client.exception.HttpStatusException
import wishKnish.knishIO.client.exception.InvalidResponseException
import wishKnish.knishIO.client.exception.UnknownOutcomeException
import wishKnish.knishIO.client.httpClient.HttpClient
import wishKnish.knishIO.client.libraries.Crypto
import wishKnish.knishIO.client.mutation.MutationProposeMolecule
import java.net.ServerSocket
import java.net.URI

/**
 * A signature that left the process has spent its one-time key: whatever the answer was, only a new
 * head lets the client sign another molecule. [LoopbackLedger] sees the position of every POST, and
 * its close() fails the test when one position carries two molecules.
 */
class SpentPositionTest {
  // A new identity per ledger: spent positions are remembered for the whole process.
  private var secret = Crypto.generateSecret()
  private var pointer = newPointer()

  private fun newPointer() = Wallet(secret, "USER", otsVersion = 2)

  private fun newIdentity() {
    secret = Crypto.generateSecret()
    pointer = newPointer()
  }
  private val refusals = listOf(400, 401, 403, 404, 413, 429)

  private fun KnishIOClient.write(value: String = "v") = createMeta("T", "1", mutableListOf(MetaData("k", value)))

  private fun refused(status: Int) = Fault(store = null) { Reply("no", status) }

  private fun unknown(operation: () -> Any): UnknownOutcomeException = expectThrows<UnknownOutcomeException> { operation() }.subject

  private fun session(encrypt: Boolean = false, block: (LoopbackLedger, KnishIOClient) -> Unit) = LoopbackLedger().use { ledger ->
    newIdentity()
    ledger.setHead(pointer)
    KnishIOClient(listOf(ledger.uri), encrypt = encrypt).use { client ->
      client.setSecret(secret)
      client.authTokenObjects[ledger.uri.toASCIIString()] = ledger.session(pointer, encrypt)
      block(ledger, client)
    }
  }

  private fun perRefusal(block: (Int, LoopbackLedger, KnishIOClient) -> Unit): List<DynamicTest> = refusals.flatMap { status ->
    listOf(false, true).map { encrypt ->
      DynamicTest.dynamicTest("HTTP $status, encrypt=$encrypt") { session(encrypt) { ledger, client -> block(status, ledger, client) } }
    }
  }

  @TestFactory
  fun `after a refused write nothing else is signed at its position`() = perRefusal { status, ledger, client ->
    ledger.faults.add(refused(status))
    val refusal = expectThrows<HttpStatusException> { client.write() }.subject
    val handle = refusal.handle!!
    expectThat(refusal.status).isEqualTo(status)
    expectThat(handle.molecule).isEqualTo(ledger.writes.single().molecule)
    expectThat(refusal.stackTraceToString().contains(handle.recoverySecret)).isFalse()

    listOf({ client.write("different") }, { client.createWallet("FOO") }, { client.requestAuthToken(secret = secret) }).forEach { operation ->
      val guard = unknown { operation() }
      expectThat(guard.handle).isEqualTo(handle)
      expectThat(guard.message!!).contains("refused")
    }
    expectThat(ledger.proposals.map { it.position }).isEqualTo(listOf(pointer.position!!))
  }

  @TestFactory
  fun `resubmitting a refused write settles it and the next write signs at the new head`() = perRefusal { status, ledger, client ->
    ledger.needsSession = true
    ledger.faults.add(refused(status))
    val handle = expectThrows<HttpStatusException> { client.write() }.subject.handle!!
    if (status == 401) ledger.expireSessions()

    expectThat(client.resubmit(handle).success()).isTrue()
    val head = Regex("\"position\":\"([0-9a-f]+)\"").find(ledger.head)!!.groupValues[1]
    expectThat(client.write("next").success()).isTrue()

    expectThat(ledger.writes.map { it.position }.take(2)).isEqualTo(listOf(pointer.position!!, pointer.position!!))
    expectThat(ledger.writes[1].molecule).isEqualTo(ledger.writes[0].molecule)
    // A 401 ended the session, so the head was signed by the next login, and the write by the one after.
    val next = if (status == 401) ledger.logins.last().position else ledger.writes.last().position
    expectThat(next).isEqualTo(head)
  }

  @Test
  fun `a second refusal of the same molecule keeps the position`() = session { ledger, client ->
    ledger.faults.add(refused(429))
    ledger.faults.add(refused(429))
    val handle = expectThrows<HttpStatusException> { client.write() }.subject.handle!!
    expectThat(expectThrows<HttpStatusException> { client.resubmit(handle) }.subject.handle).isEqualTo(handle)
    unknown { client.write("different") }
    expectThat(ledger.proposals).hasSize(2)
  }

  @TestFactory
  fun `after a ledger rejection only a moved head is signed`(): List<DynamicTest> = listOf(true, false).flatMap { moves ->
    listOf(false, true).map { lost ->
      DynamicTest.dynamicTest("head moves=$moves, learnt by ${if (lost) "resolving" else "the reply"}") {
        session { ledger, client ->
          client.createWallet("FIRST") // leaves a cached head, which must not be used either
          ledger.faults.add(Fault("rejected", "policy", moves) { Reply(it, cut = if (lost) Cut.BEFORE_REPLY else Cut.NONE) })
          if (lost) {
            client.resolveOutcome(unknown { client.createWallet("NO") }.handle)
          } else {
            expectThat(client.createWallet("NO").reason()).isEqualTo("policy")
          }
          val rejected = ledger.writes.last()
          if (moves) {
            val head = Regex("\"position\":\"([0-9a-f]+)\"").find(ledger.head)!!.groupValues[1]
            expectThat(client.createWallet("NEXT").success()).isTrue()
            expectThat(ledger.writes.last().position).isEqualTo(head)
          } else {
            val guard = unknown { client.createWallet("NEXT") }
            expectThat(guard.molecularHash).isEqualTo(rejected.molecule.text("molecularHash"))
            expectThat(guard.message!!).contains("rejected")
            expectThat(ledger.writes.last()).isEqualTo(rejected)
          }
        }
      }
    }
  }

  @Test
  fun `a refused pointer-signed login keeps the pointer`(): Unit = LoopbackLedger().use { ledger ->
    ledger.setHead(pointer)
    KnishIOClient(listOf(ledger.uri)).use { client ->
      ledger.faults.add(refused(429))
      val handle = expectThrows<HttpStatusException> { client.requestAuthToken(secret = secret) }.subject.handle!!
      expectThat(handle.signingPosition).isEqualTo(pointer.position)
      // An explicit login, and one a write starts by itself.
      expectThat(unknown { client.requestAuthToken(secret = secret) }.handle).isEqualTo(handle)
      expectThat(unknown { client.write() }.handle).isEqualTo(handle)
      expectThat(ledger.proposals).hasSize(1)

      expectThat(client.resubmit(handle).success()).isTrue()
      client.requestAuthToken(secret = secret)
      expectThat(client.write().success()).isTrue()
    }
  }

  @Test
  fun `a rejected pointer-signed login falls back once and keeps the pointer when the head did not move`(): Unit = LoopbackLedger().use { ledger ->
    ledger.setHead(pointer)
    KnishIOClient(listOf(ledger.uri)).use { client ->
      ledger.faults.add(Fault("rejected", "unproven", movesHead = false))
      client.requestAuthToken(secret = secret)
      expectThat(ledger.logins).hasSize(2)
      expectThat(ledger.logins[1].position).isNotEqualTo(pointer.position!!)
      expectThat(unknown { client.write() }.handle.signingPosition).isEqualTo(pointer.position)
      expectThat(ledger.writes).isEmpty()
    }
  }

  @Test
  fun `a refused first login does not block the next one`(): Unit = LoopbackLedger().use { ledger ->
    KnishIOClient(listOf(ledger.uri)).use { client ->
      ledger.faults.add(refused(429))
      ledger.faults.add(refused(429))
      expectThrows<HttpStatusException> { client.requestAuthToken(secret = secret) }
      // The login a write starts by itself reports its own refusal, handle included.
      val implicit = expectThrows<HttpStatusException> { client.write() }.subject
      expectThat(implicit.handle!!.molecule).isEqualTo(ledger.logins[1].molecule)
      expectThat(client.write().success()).isTrue()
      expectThat(ledger.logins.map { it.position }.toSet()).hasSize(3)
    }
  }

  private fun prebuilt(value: String) = Molecule(secret, pointer, Wallet.create(secret, "USER", otsVersion = 2)).apply {
    initMeta(mutableListOf(MetaData("k", value)), "T", "1")
    sign()
  }

  private fun HttpClient.send(molecule: Molecule) = MutationProposeMolecule(this, molecule).execute(MoleculeMutationVariable(molecule))

  @Test
  fun `a prebuilt molecule reserves its position, and its identical bytes may go again`() = session { ledger, client ->
    val first = prebuilt("first")
    ledger.faults.add(refused(403))
    val handle = expectThrows<HttpStatusException> { client.client().send(first) }.subject.handle!!
    unknown { client.client().send(prebuilt("second")) }
    unknown { client.write() }
    expectThat(client.client().send(first).success()).isTrue()
    expectThat(ledger.proposals.map { it.digest }).isEqualTo(List(2) { RecoveryHandle.digest(handle.molecularHash, handle.recoverySecret) })
  }

  @Test
  fun `a head that still names an accepted molecule's position is not signed again`() = session { ledger, client ->
    val stale = ledger.head
    client.write()
    ledger.head = stale
    expectThat(expectThrows<InvalidResponseException> { client.write("different") }.subject.message!!).contains("accepted")
    expectThat(ledger.writes).hasSize(1)
  }

  @Test
  fun `a refused connection does not free the position of a prebuilt molecule`() {
    val port = ServerSocket(0).use { it.localPort }
    LoopbackLedger().use { ledger ->
      HttpClient(URI("http://127.0.0.1:$port/graphql")).use { http ->
        val never = runCatching { http.send(prebuilt("never sent")) }.exceptionOrNull()!!
        expectThat(generateSequence(never) { it.cause }.none { it is UnknownOutcomeException || it is HttpStatusException }).isTrue()
        http.setUri(ledger.uri)
        unknown { http.send(prebuilt("another")) }
        expectThat(ledger.proposals).isEmpty()
      }
      newIdentity()
      HttpClient(ledger.uri).use { http ->
        val sent = prebuilt("sent")
        ledger.faults.add(refused(400))
        expectThrows<HttpStatusException> { http.send(sent) }

        http.setUri(URI("http://127.0.0.1:$port/graphql"))
        expectThat(runCatching { http.send(sent) }.isFailure).isTrue()
        http.setUri(ledger.uri)
        unknown { http.send(prebuilt("other")) }
        expectThat(ledger.proposals).hasSize(1)
      }
    }
  }
}
