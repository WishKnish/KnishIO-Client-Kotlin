@file:JvmName("OutcomeRequest")

package wishKnish.knishIO.client.data.json.query

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import wishKnish.knishIO.client.data.RecoveryHandle

/**
 * A question about the outcome of an earlier proposal: [field] is the GraphQL field that answers it.
 */
internal class OutcomeRequest private constructor(
  val field: String,
  override val query: String,
  val variables: JsonObject
) : QueryInterface {
  companion object {
    /** Authorized by the recovery secret alone; also asks the validator to finish the molecule. */
    fun recover(handle: RecoveryHandle) = OutcomeRequest(
      "RecoverMolecule",
      $$"mutation($molecularHash:String!,$recoverySecret:String!){RecoverMolecule(molecularHash:$molecularHash,recoverySecret:$recoverySecret){molecularHash status reason}}",
      JsonObject(
        mapOf(
          "molecularHash" to JsonPrimitive(handle.molecularHash),
          "recoverySecret" to JsonPrimitive(handle.recoverySecret)
        )
      )
    )

    /** Authorized by the session. */
    fun status(handle: RecoveryHandle) = OutcomeRequest(
      "moleculeStatus",
      $$"query($hash:String!){moleculeStatus(hash:$hash){molecularHash status reason}}",
      JsonObject(mapOf("hash" to JsonPrimitive(handle.molecularHash)))
    )
  }
}
