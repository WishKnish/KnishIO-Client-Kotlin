package wishKnish.knishIO.client

import io.mockk.every
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import strikt.api.expectThat
import strikt.api.expectThrows
import strikt.assertions.contains
import strikt.assertions.hasSize
import strikt.assertions.isA
import strikt.assertions.isEmpty
import strikt.assertions.isEqualTo
import strikt.assertions.isFalse
import strikt.assertions.isNotNull
import strikt.assertions.isTrue
import wishKnish.knishIO.client.LoopbackLedger.Cut
import wishKnish.knishIO.client.LoopbackLedger.Reply
import wishKnish.knishIO.client.data.MetaData
import wishKnish.knishIO.client.data.RecoveryHandle
import wishKnish.knishIO.client.data.graphql.types.AccessToken
import wishKnish.knishIO.client.exception.BaseException
import wishKnish.knishIO.client.exception.InvalidResponseException
import wishKnish.knishIO.client.exception.NegativeAmountException
import wishKnish.knishIO.client.exception.PolicyInvalidException
import wishKnish.knishIO.client.exception.SignatureMismatchException
import wishKnish.knishIO.client.exception.TransferBalanceException
import wishKnish.knishIO.client.exception.TransferMalformedException
import wishKnish.knishIO.client.exception.UnknownOutcomeException
import wishKnish.knishIO.client.exception.UnsentMoleculeException
import wishKnish.knishIO.client.exception.WrongTokenTypeException
import wishKnish.knishIO.client.libraries.CheckMolecule
import wishKnish.knishIO.client.libraries.Crypto
import wishKnish.knishIO.client.response.ResponseProposeMolecule
import java.net.ConnectException
import java.util.concurrent.ExecutionException
import kotlin.concurrent.thread

/**
 * A position is spent when a molecule is signed there, also when that molecule never leaves the
 * process. [SignatureRecorder] sees every signature, so a second one is caught without a POST.
 */
class SignedNotSentTest {
  // A new identity per ledger: spent positions are remembered for the whole process.
  private var secret = Crypto.generateSecret()
  private var pointer = newPointer()

  private fun newPointer() = Wallet(secret, "USER", otsVersion = 2)

  private fun newIdentity() {
    secret = Crypto.generateSecret()
    pointer = newPointer()
  }

  private fun KnishIOClient.write(value: String = "v") = createMeta("T", "1", mutableListOf(MetaData("k", value)))

  private fun unknown(operation: () -> Any): UnknownOutcomeException = expectThrows<UnknownOutcomeException> { operation() }.subject

  private fun fresh(encrypt: Boolean = false, block: (LoopbackLedger, SignatureRecorder, KnishIOClient) -> Unit) = LoopbackLedger().use { ledger ->
    newIdentity()
    SignatureRecorder().use { recorder ->
      KnishIOClient(listOf(ledger.uri), encrypt = encrypt).use { block(ledger, recorder, it) }
    }
  }

  private fun session(encrypt: Boolean = false, block: (LoopbackLedger, SignatureRecorder, KnishIOClient) -> Unit) = fresh(encrypt) { ledger, recorder, client ->
    ledger.setHead(pointer)
    client.setSecret(secret)
    client.authTokenObjects[ledger.uri.toASCIIString()] = ledger.session(pointer, encrypt)
    block(ledger, recorder, client)
  }

  @TestFactory
  fun `a write that could not connect keeps its position until the identical molecule is accepted`(): List<DynamicTest> = listOf(false, true).map { encrypt ->
    DynamicTest.dynamicTest("encrypt=$encrypt") {
      session(encrypt) { ledger, recorder, client ->
        ledger.goDownAfterHead = true
        val error = expectThrows<ExecutionException> { client.write() }.subject
        expectThat(generateSequence<Throwable>(error) { it.cause }.last()).isA<ConnectException>()
        val handle = (error as UnsentMoleculeException).handle
        expectThat(handle.signingPosition).isEqualTo(pointer.position)
        expectThat(error.stackTraceToString().contains(handle.recoverySecret)).isFalse()

        // Down for good while other operations are tried: they sign nothing.
        ledger.comeUp()
        val guard = unknown { client.write("different") }
        expectThat(guard.handle.molecularHash).isEqualTo(handle.molecularHash)
        expectThat(guard.message!!).contains("signed but not sent")
        unknown { client.createWallet("FOO") }
        unknown { client.requestAuthToken(secret = secret, encrypt = encrypt) }
        expectThat(recorder.signatures).hasSize(1)
        expectThat(ledger.proposals).isEmpty()

        expectThat(client.resubmit(RecoveryHandle.fromJson(handle.toJson())).success()).isTrue()
        expectThat(ledger.proposals.single().molecule).isEqualTo(handle.molecule)
        val head = Regex("\"position\":\"([0-9a-f]+)\"").find(ledger.head)!!.groupValues[1]
        if (!client.write("different").success()) throw AssertionError("next write")
        expectThat(recorder.signatures.last().position).isEqualTo(head)
      }
    }
  }

  @Test
  fun `a resubmission that cannot connect keeps the position`() = session { ledger, recorder, client ->
    ledger.goDownAfterHead = true
    val handle = (expectThrows<ExecutionException> { client.write() }.subject as UnsentMoleculeException).handle
    val again = expectThrows<ExecutionException> { client.resubmit(handle) }.subject as UnsentMoleculeException
    expectThat(again.handle).isEqualTo(handle)
    ledger.comeUp()
    expectThat(unknown { client.write("different") }.message!!).contains("signed but not sent")
    expectThat(recorder.signatures).hasSize(1)
  }

  @Test
  fun `an encryption failure after signing keeps the position`() = session(encrypt = true) { ledger, recorder, client ->
    client.authTokenObjects[ledger.uri.toASCIIString()] =
      AuthToken.create(AccessToken("S", 1, "not a key", "not a key", true, 2000000000), pointer, true)
    val error = expectThrows<ExecutionException> { client.write() }.subject as UnsentMoleculeException
    expectThat(ledger.proposals).isEmpty()

    client.authTokenObjects[ledger.uri.toASCIIString()] = ledger.session(pointer, true)
    expectThat(unknown { client.write("different") }.molecularHash).isEqualTo(error.handle.molecularHash)
    expectThat(recorder.signatures).hasSize(1)
    expectThat(client.resubmit(error.handle).success()).isTrue()
  }

  @TestFactory
  fun `invalid input is refused before signing, and a valid write follows at the same head`(): List<DynamicTest> {
    val tokens = Wallet(secret, "FOO", Wallet.generatePosition(), otsVersion = 2)
    val source = { Wallet(secret, "FOO", tokens.position, otsVersion = 2).apply { balance = 100.0 } }
    val recipient = Crypto.generateBundleHash("someone")
    fun transfer(client: KnishIOClient, amount: Number) =
      client.transferToken(Wallet.create(recipient, "FOO"), "FOO", amount, sourceWallet = source())
    val cases = mapOf<String, Triple<Class<out Throwable>, (KnishIOClient) -> Any, (KnishIOClient) -> ResponseProposeMolecule>>(
      "a policy that is not JSON" to Triple(
        PolicyInvalidException::class.java,
        { it.createMeta("T", "1", mutableListOf(MetaData("k", "v"), MetaData("readPolicy", "{oops"))) },
        { it.write() }
      ),
      "a negative amount" to Triple(TransferMalformedException::class.java, { transfer(it, -5) }, { transfer(it, 5) }),
      "a negative burn" to Triple(
        NegativeAmountException::class.java,
        { it.burnTokens("FOO", -5, sourceWallet = source()) },
        { it.burnTokens("FOO", 5, sourceWallet = source()) }
      ),
      "more than the balance" to Triple(TransferBalanceException::class.java, { transfer(it, 500) }, { transfer(it, 5) }),
      "a signer of the wrong token" to Triple(
        WrongTokenTypeException::class.java,
        { it.claimShadowWallet("FOO", "batch", it.createMolecule(sourceWallet = source())) },
        { transfer(it, 5) }
      )
    )
    return cases.map { (case, operations) ->
      val (expected, invalid, valid) = operations
      DynamicTest.dynamicTest(case) {
        session { ledger, recorder, client ->
          val error = runCatching { invalid(client) }.exceptionOrNull()
          expectThat(error?.javaClass?.simpleName).isEqualTo(expected.simpleName)
          expectThat((error as BaseException).handle == null).isTrue()
          expectThat(recorder.signatures).isEmpty()
          expectThat(valid(client).success()).isTrue()
          expectThat(recorder.signatures).hasSize(1)
          expectThat(ledger.proposals).hasSize(1)
        }
      }
    }
  }

  @Test
  fun `a failed check of the signature itself keeps the position`() = session { ledger, recorder, client ->
    every { CheckMolecule.ots(any()) } throws SignatureMismatchException()
    val error = expectThrows<SignatureMismatchException> { client.write() }.subject
    expectThat(recorder.signatures).hasSize(1)
    expectThat(error.handle).isNotNull().get { signingPosition }.isEqualTo(pointer.position)
    expectThat(unknown { client.write("different") }.molecularHash).isEqualTo(error.handle!!.molecularHash)
    expectThat(recorder.signatures).hasSize(1)
    expectThat(ledger.proposals).isEmpty()
  }

  @Test
  fun `a failure or an interruption before signing reserves nothing`() = session { ledger, recorder, client ->
    ledger.headReply = { Reply("busy", 503) }
    val failed = expectThrows<InvalidResponseException> { client.write() }.subject
    expectThat(failed.handle == null).isTrue()

    ledger.headReply = { Reply(it, cut = Cut.HANG) }
    var interrupted: Throwable? = null
    val reads = ledger.requestsFor("ContinuId").size
    val writer = thread { interrupted = runCatching { client.write() }.exceptionOrNull() }
    while (ledger.requestsFor("ContinuId").size == reads) Thread.sleep(5)
    writer.interrupt()
    writer.join(10000)
    expectThat(interrupted).isNotNull()
    expectThat(recorder.signatures).isEmpty()

    ledger.headReply = null
    expectThat(client.write().success()).isTrue()
    expectThat(recorder.signatures.single().position).isEqualTo(pointer.position)
  }

  @Test
  fun `a pointer-signed login that could not connect keeps the pointer`() = fresh { ledger, recorder, client ->
    ledger.setHead(pointer)
    ledger.goDownAfterHead = true
    val handle = (expectThrows<ExecutionException> { client.requestAuthToken(secret = secret) }.subject as UnsentMoleculeException).handle
    ledger.comeUp()
    expectThat(unknown { client.requestAuthToken(secret = secret) }.handle.molecularHash).isEqualTo(handle.molecularHash)
    // Also when a write starts the login by itself.
    expectThat(unknown { client.write() }.handle.molecularHash).isEqualTo(handle.molecularHash)
    expectThat(recorder.signatures).hasSize(1)

    expectThat(client.resubmit(handle).success()).isTrue()
    client.requestAuthToken(secret = secret)
    expectThat(client.write().success()).isTrue()
  }

  @Test
  fun `a first login that could not connect does not block the next one`() = fresh { ledger, recorder, client ->
    client.setSecret(secret)
    // Started by a write, it reports itself, not a failed head read.
    ledger.goDownAfterHead = true
    expectThat(runCatching { client.write() }.exceptionOrNull()).isA<UnsentMoleculeException>()
    ledger.comeUp()
    client.requestAuthToken(secret = secret)
    expectThat(client.write().success()).isTrue()
    expectThat(recorder.signatures.map { it.position }.toSet()).hasSize(3)
  }

  @Test
  fun `a client-made molecule cannot be changed and signed again`() = session { _, recorder, client ->
    val molecule = client.createMolecule()
    molecule.initMeta(mutableListOf(MetaData("k", "one")), "T", "1")
    molecule.sign()
    molecule.sign() // the same molecule: the same signature
    molecule.atoms[0].meta = listOf(MetaData("k", "two"))
    val guard = unknown { molecule.sign()!! }
    expectThat(guard.handle.signingPosition).isEqualTo(pointer.position)
    expectThat(recorder.signatures.map { it.molecularHash }.toSet()).hasSize(1)
  }
}
