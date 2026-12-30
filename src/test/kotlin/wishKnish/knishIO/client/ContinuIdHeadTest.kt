package wishKnish.knishIO.client

import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import strikt.api.expectThat
import strikt.assertions.hasSize
import strikt.assertions.isA
import strikt.assertions.isEmpty
import strikt.assertions.isEqualTo
import strikt.assertions.isNotEqualTo
import strikt.assertions.isNotNull
import strikt.assertions.isNull
import wishKnish.knishIO.client.LoopbackLedger.Companion.headJson
import wishKnish.knishIO.client.LoopbackLedger.Cut
import wishKnish.knishIO.client.LoopbackLedger.Reply
import wishKnish.knishIO.client.data.MetaData
import wishKnish.knishIO.client.exception.InvalidResponseException
import wishKnish.knishIO.client.libraries.Crypto

/**
 * Only a readable USER head, or the validator's explicit `"ContinuId": null`, lets the client sign.
 * After any other answer to the head read nothing is built, signed or posted.
 */
class ContinuIdHeadTest {
  // A new identity per ledger: spent positions are remembered for the whole process.
  private var secret = Crypto.generateSecret()
  private var pointer = newPointer()

  private fun newPointer() = Wallet(secret, "USER", otsVersion = 2)

  private fun newIdentity() {
    secret = Crypto.generateSecret()
    pointer = newPointer()
  }
  private val bundle: String
    get() = pointer.bundle!!

  private fun createMeta(client: KnishIOClient) = client.createMeta("T", "1", mutableListOf(MetaData("k", "v")))

  private fun clientWithSession(ledger: LoopbackLedger) = KnishIOClient(listOf(ledger.uri)).also {
    it.setSecret(secret)
    it.authTokenObjects[ledger.uri.toASCIIString()] = ledger.session(pointer)
  }

  private val refused: Map<String, (String) -> Reply> = mapOf(
    "HTTP 500 with an explicit null" to { _ -> Reply("""{"data":{"ContinuId":null}}""", 500) },
    "HTTP 500 with a valid head" to { valid -> Reply(valid, 500) },
    "HTTP 401 with an explicit null" to { _ -> Reply("""{"data":{"ContinuId":null}}""", 401) },
    "a redirect" to { _ -> Reply("", 302, "Location: /elsewhere\r\n") },
    "errors with a null field" to { _ -> Reply("""{"data":{"ContinuId":null},"errors":[{"message":"boom"}]}""") },
    "errors with a valid head" to { valid -> Reply(valid.dropLast(1) + ""","errors":[{"message":"boom"}]}""") },
    "errors only" to { _ -> Reply("""{"errors":[{"message":"boom"}]}""") },
    "no data" to { _ -> Reply("{}") },
    "null data" to { _ -> Reply("""{"data":null}""") },
    "no field" to { _ -> Reply("""{"data":{}}""") },
    "another field" to { _ -> Reply("""{"data":{"continuId":null}}""") },
    "an empty object" to { _ -> Reply("""{"data":{"ContinuId":{}}}""") },
    "a list" to { _ -> Reply("""{"data":{"ContinuId":[]}}""") },
    "false" to { _ -> Reply("""{"data":{"ContinuId":false}}""") },
    "an empty string" to { _ -> Reply("""{"data":{"ContinuId":""}}""") },
    "another bundle" to { _ -> head(headJson("0".repeat(64), pointer.position!!, pointer.address!!)) },
    "another token" to { _ -> head(headJson(bundle, pointer.position!!, pointer.address!!, "AUTH")) },
    "an empty position" to { _ -> head(headJson(bundle, "", pointer.address!!)) },
    "a short position" to { _ -> head(headJson(bundle, "c0ffee", pointer.address!!)) },
    "an empty address" to { _ -> head(headJson(bundle, pointer.position!!, "")) },
    "a null address" to { valid -> Reply(valid.replace("\"${pointer.address}\"", "null")) },
    "an address of another secret" to { _ -> head(headJson(bundle, pointer.position!!, "ab".repeat(32))) },
    "malformed JSON" to { _ -> Reply("""{"data":{"ContinuId":nul""") },
    "HTML" to { _ -> Reply("<html>busy</html>") },
    "an empty body" to { _ -> Reply("") },
    "a dropped connection" to { valid -> Reply(valid, cut = Cut.BEFORE_REPLY) },
    "a truncated body" to { valid -> Reply(valid, cut = Cut.IN_BODY) }
  )

  private fun head(json: String) = Reply("""{"data":{"ContinuId":$json}}""")

  @TestFactory
  fun `a head that cannot be trusted signs and posts nothing`(): List<DynamicTest> {
    val operations = mapOf<String, (KnishIOClient) -> Any>(
      "createMeta" to { createMeta(it) },
      "createWallet" to { it.createWallet("FOO") },
      "createToken" to { it.createToken("FOO", 5) },
      "login" to { it.requestAuthToken(secret = secret) }
    )
    return refused.flatMap { (case, reply) ->
      operations.map { (name, operation) ->
        DynamicTest.dynamicTest("$case: $name") {
          LoopbackLedger().use { ledger ->
            ledger.setHead(pointer)
            ledger.headReply = reply
            clientWithSession(ledger).use { client ->
              // Two attempts in a row: a failure must not free the next one to sign either.
              repeat(2) {
                expectThat(runCatching { operation(client) }.exceptionOrNull()).isA<InvalidResponseException>()
              }
              expectThat(ledger.proposals).isEmpty()
              // createMolecule sets it before anything can be signed: no molecule was ever built.
              expectThat(client.remainderWallet).isNull()
            }
          }
        }
      }
    }
  }

  @Test
  fun `a refused connection to the validator signs nothing`() {
    val ledger = LoopbackLedger()
    clientWithSession(ledger).use { client ->
      ledger.close()
      expectThat(runCatching { createMeta(client) }.exceptionOrNull()).isA<InvalidResponseException>()
      expectThat(client.remainderWallet).isNull()
    }
  }

  @Test
  fun `a valid head signs, and an explicit null signs from fresh positions`() {
    LoopbackLedger().use { ledger ->
      ledger.setHead(pointer)
      clientWithSession(ledger).use { expectThat(createMeta(it).success()).isEqualTo(true) }
      expectThat(ledger.writes.single().position).isEqualTo(pointer.position!!)

      ledger.head = "null"
      ledger.requests.clear()
      val fresh = List(2) { clientWithSession(ledger).use { it.sourceWallet().position } }
      expectThat(fresh[0]).isNotNull().isNotEqualTo(fresh[1])

      clientWithSession(ledger).use { it.requestAuthToken(secret = secret) }
      expectThat(ledger.logins).hasSize(1)
      expectThat(ledger.logins.single().molecule["atoms"].toString().contains("\"token\":\"AUTH\"")).isEqualTo(true)
    }
  }
}
