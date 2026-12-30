@file:JvmName("RecoveryHandle")

package wishKnish.knishIO.client.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import wishKnish.knishIO.client.libraries.Shake256
import java.security.SecureRandom

/**
 * Everything needed to find out, or finish, one signed proposal whose outcome is unknown.
 *
 * [toJson] and [fromJson] let a caller keep it across restarts. The JSON contains [recoverySecret]
 * and the signed [molecule]: store it protected and never log it. [toString] leaves both out.
 *
 * @property molecularHash the hash of the signed molecule
 * @property recoverySecret 64 lowercase hex characters, valid for this one attempt only
 * @property uri the validator the molecule was sent to
 * @property cellSlug the cell of the molecule
 * @property molecule the signed molecule exactly as it was sent
 */
@Serializable
data class RecoveryHandle(
  val molecularHash: String,
  val recoverySecret: String,
  val uri: String,
  val cellSlug: String? = null,
  val molecule: JsonObject
) {
  init {
    require(secretPattern.matches(recoverySecret)) { "The recovery secret must be 64 lowercase hex characters" }
    require((molecule["molecularHash"] as? JsonPrimitive)?.contentOrNull == molecularHash) {
      "The recovery handle's molecule does not have the handle's molecular hash"
    }
  }

  private fun signingAtom(field: String): String? =
    (((molecule["atoms"] as? JsonArray)?.firstOrNull() as? JsonObject)?.get(field) as? JsonPrimitive)?.contentOrNull

  /** The one-time position the molecule is signed at. */
  internal val signingPosition: String?
    get() = signingAtom("position")

  /** Whether the molecule is a login, which needs no session. */
  internal val isLogin: Boolean
    get() = signingAtom("isotope") == "U"

  /** The identity that signed the molecule. */
  internal val bundle: String?
    get() = (molecule["bundle"] as? JsonPrimitive)?.contentOrNull

  /** The only form of the secret that travels with the proposal. */
  internal fun digest(): String = digest(molecularHash, recoverySecret)

  /** This handle as JSON, including the secret and the signed molecule. */
  fun toJson(): String = Json.encodeToString(serializer(), this)

  override fun toString(): String =
    "RecoveryHandle(molecularHash=$molecularHash, uri=$uri, cellSlug=$cellSlug, recoverySecret=<redacted>, molecule=<redacted>)"

  companion object {
    private const val SECRET_BYTES = 32
    private const val DIGEST_BYTES = 32
    private val secretPattern = Regex("^[0-9a-f]{64}$")
    private val secureRandom = SecureRandom()

    /** Reads the JSON form written by [toJson]. */
    @JvmStatic
    fun fromJson(json: String): RecoveryHandle = Json.decodeFromString(serializer(), json)

    /** A new recovery secret: 32 bytes from the platform's secure random source, in lowercase hex. */
    internal fun generateSecret(): String =
      ByteArray(SECRET_BYTES).also { secureRandom.nextBytes(it) }.joinToString("") { "%02x".format(it) }

    /** SHAKE256 (256 bits, lowercase hex) of `knishio-recovery:v1:<molecularHash>:<recoverySecret>`. */
    @JvmStatic
    fun digest(
      molecularHash: String,
      recoverySecret: String
    ): String = Shake256.hash("knishio-recovery:v1:$molecularHash:$recoverySecret", DIGEST_BYTES)
  }
}
