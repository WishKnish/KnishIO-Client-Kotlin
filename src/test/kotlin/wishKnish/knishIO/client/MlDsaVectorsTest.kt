/*
 * ML-DSA-87 cross-SDK vectors: seed keygen, deterministic, fixed-rnd and context signatures,
 * verification (with and without a context), wallet identity, NIST ACVP keyGen/sigVer samples.
 *
 * Reads mldsa-vectors.json from the test resources (vendored byte-for-byte from
 * sdks/shared-test-results/ by scripts/sync-cross-sdk-fixtures.sh). A missing or unparsable
 * file fails the suite; it never skips.
 */

package wishKnish.knishIO.client

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.bouncycastle.crypto.params.MLDSAParameters
import org.bouncycastle.crypto.params.MLDSAPrivateKeyParameters
import org.bouncycastle.crypto.params.ParametersWithRandom
import org.bouncycastle.crypto.signers.MLDSASigner
import org.bouncycastle.util.encoders.Hex
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import wishKnish.knishIO.client.libraries.MlDsa87
import java.security.SecureRandom
import java.util.Base64

@DisplayName("ML-DSA-87")
class MlDsaVectorsTest {

  private val vectors: JsonObject by lazy {
    val stream = javaClass.classLoader.getResourceAsStream("mldsa-vectors.json")
      ?: throw IllegalStateException("mldsa-vectors.json not found in test resources")
    Json.parseToJsonElement(stream.bufferedReader().use { it.readText() }).jsonObject["vectors"]!!.jsonObject
  }

  /** Ordered case names of every section of the master. */
  private val sections: Map<String, List<String>> = linkedMapOf(
    "keygen" to listOf("seed_counting", "seed_zero", "seed_ff"),
    "sign_deterministic" to listOf("empty_message", "ascii_probe", "kilobyte"),
    "sign_rnd" to listOf("ascii_probe_rnd07", "kilobyte_rnd_counting"),
    "verify" to listOf(
      "valid", "message_changed", "signature_first_byte", "signature_middle_byte", "signature_last_byte",
      "signature_truncated", "signature_extended", "signature_empty", "wrong_public_key", "public_key_truncated"
    ),
    "wallet_identity" to listOf(
      "hex_secret_user_v1", "hex_secret_user_v2", "nonhex_secret_test_v1",
      "nonhex_secret_test_v2", "hex_secret_empty_token_v1", "hex_secret_empty_token_v2"
    ),
    "sign_context" to listOf("context_ascii", "context_255", "context_one_byte_empty_message"),
    "verify_context" to listOf(
      "valid", "context_missing", "context_changed", "context_too_long", "empty_context_signature_with_context"
    ),
    "acvp_keygen" to (51..75).map { "tc$it" },
    "acvp_sigver" to (61..75).map { "tc$it" }
  )

  /** Asserts the ordered case names of all nine sections, then returns the cases of [section]. */
  private fun tests(section: String): List<JsonObject> {
    assertEquals(sections.keys.toList(), vectors.keys.toList(), "sections")
    val all = sections.mapValues { (name, names) ->
      val cases = vectors[name]!!.jsonObject["tests"]!!.jsonArray.map { it.jsonObject }
      assertEquals(names, cases.map { it.str("name") }, "$name: case names")
      cases
    }
    return all.getValue(section)
  }

  private fun JsonObject.str(key: String): String = this[key]!!.jsonPrimitive.content
  private fun JsonObject.hex(key: String): ByteArray = Hex.decode(str(key))

  /** Returns the vector's rnd for the single 32-byte draw BC makes per signature. */
  private class FixedRandom(private val rnd: ByteArray) : SecureRandom() {
    override fun nextBytes(bytes: ByteArray) {
      require(bytes.size == rnd.size) { "unexpected draw of ${bytes.size} bytes" }
      rnd.copyInto(bytes)
    }
  }

  /** Fixed-rnd signing (test-only): BC 1.86 with ParametersWithRandom draws exactly 32 bytes. */
  private fun bcSignWithRnd(seed: ByteArray, message: ByteArray, rnd: ByteArray): ByteArray {
    val key = MLDSAPrivateKeyParameters(MLDSAParameters.ml_dsa_87, seed)
    return MLDSASigner().run {
      init(true, ParametersWithRandom(key, FixedRandom(rnd)))
      update(message, 0, message.size)
      generateSignature()
    }
  }

  private fun checkPublicKeys(section: String) {
    for (case in tests(section)) {
      assertArrayEquals(case.hex("expectedPublicKey"), MlDsa87.publicKeyFromSeed(case.hex("seed")), case.str("name"))
    }
  }

  @Test
  fun keygen() {
    checkPublicKeys("keygen")
    for (case in tests("keygen")) {
      val sk = MLDSAPrivateKeyParameters(MLDSAParameters.ml_dsa_87, case.hex("seed")).privateKey
      assertArrayEquals(case.hex("expectedSecretKey"), sk, case.str("name"))
    }
  }

  @Test
  fun acvpKeygen() = checkPublicKeys("acvp_keygen")

  private fun checkDeterministic(section: String, withContext: Boolean) {
    for (case in tests(section)) {
      val context = if (withContext) case.hex("context") else ByteArray(0)
      assertArrayEquals(
        case.hex("expectedSignature"),
        MlDsa87.signDeterministic(case.hex("seed"), case.hex("message"), context),
        case.str("name")
      )
    }
  }

  @Test
  fun signDeterministic() = checkDeterministic("sign_deterministic", withContext = false)

  @Test
  fun signContext() = checkDeterministic("sign_context", withContext = true)

  @Test
  fun signRnd() {
    for (case in tests("sign_rnd")) {
      assertArrayEquals(
        case.hex("expectedSignature"),
        bcSignWithRnd(case.hex("seed"), case.hex("message"), case.hex("rnd")),
        case.str("name")
      )
    }
  }

  private fun checkVerdicts(section: String, withContext: Boolean) {
    for (case in tests(section)) {
      val context = if (withContext) case.hex("context") else ByteArray(0)
      assertEquals(
        case["expectedValid"]!!.jsonPrimitive.boolean,
        MlDsa87.verify(case.hex("publicKey"), case.hex("message"), case.hex("signature"), context),
        case.str("name")
      )
    }
  }

  @Test
  fun verify() = checkVerdicts("verify", withContext = false)

  @Test
  fun verifyContext() = checkVerdicts("verify_context", withContext = true)

  @Test
  fun acvpSigver() = checkVerdicts("acvp_sigver", withContext = true)

  @Test
  fun hedged() {
    val case = tests("sign_context").first()
    val seed = case.hex("seed")
    val message = case.hex("message")
    val context = case.hex("context")
    val publicKey = MlDsa87.publicKeyFromSeed(seed)
    val hedged = MlDsa87.sign(seed, message, context)
    assertEquals(MlDsa87.SIGNATURE_BYTES, hedged.size)
    assertTrue(MlDsa87.verify(publicKey, message, hedged, context))
    assertFalse(MlDsa87.verify(publicKey, message, hedged, "other".toByteArray()))
    assertFalse(MlDsa87.verify(publicKey, message, hedged))
    assertFalse(hedged.contentEquals(MlDsa87.signDeterministic(seed, message, context)))
  }

  @Test
  fun contextLimits() {
    val case = tests("sign_context").first()
    val seed = case.hex("seed")
    val message = case.hex("message")
    val publicKey = MlDsa87.publicKeyFromSeed(seed)
    val max = ByteArray(MlDsa87.CONTEXT_MAX_BYTES) { 7 }
    val tooLong = ByteArray(MlDsa87.CONTEXT_MAX_BYTES + 1) { 7 }
    val signature = MlDsa87.sign(seed, message, max)
    assertTrue(MlDsa87.verify(publicKey, message, signature, max))
    assertThrows(IllegalArgumentException::class.java) { MlDsa87.sign(seed, message, tooLong) }
    assertThrows(IllegalArgumentException::class.java) { MlDsa87.signDeterministic(seed, message, tooLong) }
    assertFalse(MlDsa87.verify(publicKey, message, signature, tooLong))
  }

  @Test
  fun walletIdentity() {
    val message = "KnishIO ML-DSA wallet probe".toByteArray()
    for (case in tests("wallet_identity")) {
      val name = case.str("name")
      val wallet = Wallet(
        secret = case.str("secret"),
        token = case.str("token"),
        position = case.str("position"),
        otsVersion = case["otsVersion"]!!.jsonPrimitive.int
      )
      val expected = case.str("expectedPublicKey")
      assertEquals(expected, wallet.mldsaPublicKey(), name)
      val publicKey = Base64.getDecoder().decode(expected)
      val first = wallet.signMlDsa(message)
      val second = wallet.signMlDsa(message)
      assertTrue(MlDsa87.verify(publicKey, message, first), name)
      assertTrue(MlDsa87.verify(publicKey, message, second), name)
      assertFalse(first.contentEquals(second), "$name: hedged signatures differ")
    }
  }

  @Test
  fun walletWithoutKey() {
    val wallet = Wallet(secret = null, token = "USER")
    assertNull(wallet.mldsaPublicKey())
    assertThrows(IllegalStateException::class.java) { wallet.signMlDsa(byteArrayOf(1)) }
  }
}
