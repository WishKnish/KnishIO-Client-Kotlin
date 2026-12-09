/*
 * Offline fail-closed checks for the encrypted (CipherHash) transport: with encryption on, a
 * normal operation must be refused before any connection when the authorized wallet or the
 * validator public key is missing (null or empty). The client points at 127.0.0.1:1, so a
 * request that did reach the network would surface as a connection error, not a CodeException.
 * The validator ML-KEM key pin (validatorKeyFingerprint) is checked offline in setAuthData.
 */

package wishKnish.knishIO.client

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import wishKnish.knishIO.client.data.ClientTokenData
import wishKnish.knishIO.client.data.json.query.Balance
import wishKnish.knishIO.client.data.json.query.ContinuId
import wishKnish.knishIO.client.data.json.variables.BalanceVariable
import wishKnish.knishIO.client.data.json.variables.ContinuIdVariable
import wishKnish.knishIO.client.exception.CodeException
import wishKnish.knishIO.client.httpClient.HttpClient
import java.net.URI
import java.util.Base64

class EncryptedTransportFailClosedTest {

  private val missingKeyMessages = setOf("Authorized wallet missing.", "Server public key missing.")

  private fun client(wallet: Wallet?, pubkey: String?): HttpClient =
    HttpClient(URI.create("http://127.0.0.1:1/graphql"), encrypt = true).also {
      it.wallet = wallet
      it.pubkey = pubkey
    }

  private fun authWallet() = Wallet("a1b2c3d4e5f6".repeat(8), "AUTH")

  /** Runs the call and returns the root cause (query() wraps failures in an ExecutionException). */
  private fun rootCause(block: () -> Unit): Throwable {
    val thrown = assertThrows(Throwable::class.java) { block() }
    var cause: Throwable = thrown
    while (cause !is CodeException && cause.cause != null && cause.cause !== cause) {
      cause = cause.cause!!
    }
    return cause
  }

  private fun assertRefused(client: HttpClient, message: String) {
    val cause = rootCause { client.query(Balance(BalanceVariable(token = "USER"))) }
    assertEquals(CodeException::class.java, cause::class.java, "expected a pre-send refusal, got $cause")
    assertEquals(message, cause.message)
  }

  @Test
  fun `refuses a normal operation without a wallet`() {
    assertRefused(client(null, null), "Authorized wallet missing.")
  }

  @Test
  fun `refuses a normal operation when the validator pubkey is null`() {
    assertRefused(client(authWallet(), null), "Server public key missing.")
  }

  @Test
  fun `refuses a normal operation when the validator pubkey is empty`() {
    assertRefused(client(authWallet(), ""), "Server public key missing.")
  }

  @Test
  fun `wallet and pubkey accessors fail closed`() {
    assertEquals("Authorized wallet missing.", assertThrows(CodeException::class.java) { client(null, null).wallet() }.message)
    assertEquals("Server public key missing.", assertThrows(CodeException::class.java) { client(null, null).pubkey() }.message)
    assertEquals("Server public key missing.", assertThrows(CodeException::class.java) { client(null, "").pubkey() }.message)
  }

  @Test
  fun `bypassed ContinuId query is not rejected by the key checks`() {
    val cause = rootCause { client(null, null).query(ContinuId(ContinuIdVariable(bundle = "0".repeat(64)))) }
    assertFalse(
      cause is CodeException && cause.message in missingKeyMessages,
      "bypassed operation was refused by the key check: $cause"
    )
  }

  // Validator ML-KEM key pin. Key: 1,568 bytes of 0x01; wrong pin: SHA-256 of 1,568 bytes of 0x02.
  private val pinnedKey = Base64.getEncoder().encodeToString(ByteArray(1568) { 0x01 })
  private val pinnedFingerprint = "2580b8f4d43523776340a2895a99bcb943f42f6aa46ff7d35692ac7b2113aa8a"
  private val wrongFingerprint = "804da2290fddcb44d163679b0f6f64eeff2b1fc47d44778075fbd3b4c85f178e"

  private fun pinnedClient(fingerprint: String?): HttpClient =
    HttpClient(URI.create("http://127.0.0.1:1/graphql"), encrypt = true, validatorKeyFingerprint = fingerprint)

  private fun authData(pubkey: String) = ClientTokenData("token", pubkey, authWallet())

  @Test
  fun `(a) a matching pin stores the key`() {
    val client = pinnedClient(pinnedFingerprint.uppercase())
    assertEquals(pinnedFingerprint, client.validatorKeyFingerprint)
    client.setAuthData(authData(pinnedKey))
    assertEquals(pinnedKey, client.pubkey)
    assertEquals("token", client.authToken)
  }

  @Test
  fun `(b) a pin mismatch throws and stores no key`() {
    val client = pinnedClient(wrongFingerprint)
    val thrown = assertThrows(CodeException::class.java) { client.setAuthData(authData(pinnedKey)) }
    assertEquals("Validator ML-KEM key does not match the pinned fingerprint", thrown.message)
    assertNull(client.pubkey)
    assertNull(client.wallet)
    assertEquals("", client.authToken)

    // A key that is not strict base64 is a mismatch too.
    val badEncoding = pinnedClient(pinnedFingerprint)
    val thrownBadEncoding = assertThrows(CodeException::class.java) { badEncoding.setAuthData(authData("$pinnedKey\n")) }
    assertEquals("Validator ML-KEM key does not match the pinned fingerprint", thrownBadEncoding.message)
    assertNull(badEncoding.pubkey)
  }

  @Test
  fun `(c) without a pin any key is stored`() {
    val client = pinnedClient(null)
    val otherKey = Base64.getEncoder().encodeToString(ByteArray(1568) { 0x02 })
    client.setAuthData(authData(otherKey))
    assertEquals(otherKey, client.pubkey)
  }

  @Test
  fun `(d) a pin with an absent key throws`() {
    val client = pinnedClient(pinnedFingerprint)
    val thrown = assertThrows(CodeException::class.java) { client.setAuthData(authData("")) }
    assertEquals("Validator sent no ML-KEM key; a fingerprint is pinned", thrown.message)
    assertNull(client.pubkey)
  }

  @Test
  fun `(e) a 63-character fingerprint throws at configuration`() {
    val short = pinnedFingerprint.dropLast(1)
    val message = "validatorKeyFingerprint must be 64 hex characters"
    assertEquals(message, assertThrows(CodeException::class.java) { pinnedClient(short) }.message)
    assertEquals(
      message,
      assertThrows(CodeException::class.java) {
        KnishIOClient(listOf(URI.create("http://127.0.0.1:1/graphql")), validatorKeyFingerprint = short)
      }.message
    )
    assertEquals(message, assertThrows(CodeException::class.java) { pinnedClient(null).validatorKeyFingerprint = short }.message)
  }
}
