@file:JvmName("MoleculeMutation")

package wishKnish.knishIO.client.data.json.mutation

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonObject
import wishKnish.knishIO.client.data.json.query.QueryInterface
import wishKnish.knishIO.client.data.json.variables.MoleculeMutationVariable

@Serializable data class MoleculeMutation(@JvmField val variables: MoleculeMutationVariable) : QueryInterface {
  override val query = $$"""
        mutation($molecule: MoleculeInput! ) {
          ProposeMolecule( molecule: $molecule ) {
            molecularHash,
            height,
            depth,
            status,
            reason,
            payload,
            createdAt,
            receivedAt,
            processedAt,
            broadcastedAt
          }
        }
    """.trimIndent()

  /** The signed molecule exactly as it goes on the wire; encoded from [variables] when null. */
  @Transient internal var signedInput: JsonObject? = null

  /** Digest of the attempt's recovery secret, sent as the request extension `knishioRecovery`. */
  @Transient internal var recoveryDigest: String? = null
}
