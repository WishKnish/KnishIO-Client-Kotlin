package wishKnish.knishIO.client.libraries

import org.bouncycastle.crypto.CipherParameters
import org.bouncycastle.crypto.params.MLDSAParameters
import org.bouncycastle.crypto.params.MLDSAPrivateKeyParameters
import org.bouncycastle.crypto.params.MLDSAPublicKeyParameters
import org.bouncycastle.crypto.params.ParametersWithContext
import org.bouncycastle.crypto.params.ParametersWithRandom
import org.bouncycastle.crypto.signers.MLDSASigner
import java.security.SecureRandom

/**
 * ML-DSA-87 (FIPS 204) on the BouncyCastle lightweight API: pure variant, FIPS 204 external
 * interface with hedged signing (32 fresh random bytes per signature), the deterministic variant
 * (rnd = 32 zero bytes) and an optional context string of 0 to 255 bytes. The private key is the
 * 32-byte key-generation seed. A library-level primitive, not a ledger signature scheme. See
 * docs/ML_DSA_SPECIFICATION.md.
 */
object MlDsa87 {
  const val SEED_BYTES = 32
  const val PUBLIC_KEY_BYTES = 2592
  const val SIGNATURE_BYTES = 4627
  const val CONTEXT_MAX_BYTES = 255

  private val random: SecureRandom by lazy { SecureRandom() }

  private fun privateKey(seed: ByteArray): MLDSAPrivateKeyParameters {
    require(seed.size == SEED_BYTES) { "KnishIO: ML-DSA-87 seed must be $SEED_BYTES bytes, got ${seed.size}" }
    return MLDSAPrivateKeyParameters(MLDSAParameters.ml_dsa_87, seed)
  }

  /** BouncyCastle reads the context only from the outermost parameter wrapper. */
  private fun withContext(params: CipherParameters, context: ByteArray): CipherParameters =
    if (context.isEmpty()) params else ParametersWithContext(params, context)

  private fun requireContext(context: ByteArray) {
    require(context.size <= CONTEXT_MAX_BYTES) {
      "KnishIO: ML-DSA-87 context must be at most $CONTEXT_MAX_BYTES bytes, got ${context.size}"
    }
  }

  private fun generate(params: CipherParameters, message: ByteArray): ByteArray {
    val signer = MLDSASigner()
    signer.init(true, params)
    signer.update(message, 0, message.size)
    return signer.generateSignature()
  }

  /** Public key (2,592 bytes) of the key pair derived from [seed]. */
  @Throws(IllegalArgumentException::class)
  fun publicKeyFromSeed(seed: ByteArray): ByteArray = privateKey(seed).publicKeyParameters.encoded

  /**
   * Signs [message] under the key derived from [seed] with [context] (hedged: 32 fresh random
   * bytes per call); returns a 4,627-byte signature. Throws [IllegalArgumentException] for a
   * wrong-length seed or a context longer than 255 bytes.
   */
  @Throws(IllegalArgumentException::class)
  fun sign(seed: ByteArray, message: ByteArray, context: ByteArray = ByteArray(0)): ByteArray {
    requireContext(context)
    return generate(withContext(ParametersWithRandom(privateKey(seed), random), context), message)
  }

  /**
   * Signs [message] with the FIPS 204 deterministic variant (rnd = 32 zero bytes): the same seed,
   * message and context always give the same signature. FIPS 204 recommends hedged signing
   * ([sign]) where side-channel attacks are a concern; use this only when reproducible signatures
   * are required. Throws [IllegalArgumentException] for a wrong-length seed or a context longer
   * than 255 bytes.
   */
  @Throws(IllegalArgumentException::class)
  fun signDeterministic(seed: ByteArray, message: ByteArray, context: ByteArray = ByteArray(0)): ByteArray {
    requireContext(context)
    // A bare private key (no ParametersWithRandom) makes BouncyCastle 1.86 sign with rnd = 0^32.
    return generate(withContext(privateKey(seed), context), message)
  }

  /**
   * `true` when [signature] is a valid signature of [message] under [publicKey] and [context];
   * never throws. Wrong-length keys or signatures and contexts longer than 255 bytes give `false`.
   */
  fun verify(
    publicKey: ByteArray,
    message: ByteArray,
    signature: ByteArray,
    context: ByteArray = ByteArray(0)
  ): Boolean {
    if (publicKey.size != PUBLIC_KEY_BYTES || signature.size != SIGNATURE_BYTES) return false
    if (context.size > CONTEXT_MAX_BYTES) return false
    return try {
      val verifier = MLDSASigner()
      verifier.init(false, withContext(MLDSAPublicKeyParameters(MLDSAParameters.ml_dsa_87, publicKey), context))
      verifier.update(message, 0, message.size)
      verifier.verifySignature(signature)
    } catch (e: IllegalArgumentException) {
      false
    } catch (e: IllegalStateException) {
      false
    }
  }
}
