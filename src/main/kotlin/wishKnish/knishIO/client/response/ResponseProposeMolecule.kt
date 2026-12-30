@file:JvmName("ResponseProposeMolecule")

package wishKnish.knishIO.client.response


import wishKnish.knishIO.client.Molecule
import wishKnish.knishIO.client.data.RecoveryHandle
import wishKnish.knishIO.client.data.json.response.mutation.molecule.MoleculeResponse
import wishKnish.knishIO.client.mutation.MutationProposeMolecule
import wishKnish.knishIO.client.data.graphql.types.Molecule as ProposeMolecule


open class ResponseProposeMolecule(
  query: MutationProposeMolecule,
  json: String,
) : Response(query, json, "data.ProposeMolecule") {
  var clientMolecule: Molecule? = null

  /**
   * The rejected molecule, null after an acceptance. When the reason was temporary (a validator that
   * is catching up, a storage stop, an inactive cell), `KnishIOClient.resubmit(handle)` sends the
   * identical molecule again. The handle holds a secret: do not log its JSON form.
   */
  var handle: RecoveryHandle? = null
    internal set

  init {
    clientMolecule = query.molecule()
  }

  override fun mapping(response: String): MoleculeResponse {
    return MoleculeResponse.jsonToObject(response)
  }

  override fun data(): ProposeMolecule? {
    return (response as MoleculeResponse).data?.ProposeMolecule
  }

  fun clientMolecule(): Molecule? {
    return clientMolecule
  }

  fun molecule(): Molecule? {
    val data = data()

    return data?.let {
      Molecule().apply {
        molecularHash = it.molecularHash
        status = it.status
        it.createdAt?.let { ts -> createdAt = ts }
      }
    }
  }

  fun reason(): String? {
    return data()?.reason
  }

  override fun status(): String? {
    return data()?.status
  }

  override fun success(): Boolean {
    return status() == "accepted"
  }
}