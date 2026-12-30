@file:JvmName("MutationProposeMolecule")

package wishKnish.knishIO.client.mutation

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import wishKnish.knishIO.client.Molecule
import wishKnish.knishIO.client.Wallet
import wishKnish.knishIO.client.data.RecoveryHandle
import wishKnish.knishIO.client.data.json.mutation.MoleculeMutation
import wishKnish.knishIO.client.data.json.query.QueryInterface
import wishKnish.knishIO.client.data.json.variables.MoleculeMutationVariable
import wishKnish.knishIO.client.data.json.variables.IVariable
import wishKnish.knishIO.client.exception.HttpStatusException
import wishKnish.knishIO.client.exception.InvalidResponseException
import wishKnish.knishIO.client.exception.MolecularHashMissingException
import wishKnish.knishIO.client.exception.UnknownOutcomeException
import wishKnish.knishIO.client.exception.UnsentMoleculeException
import wishKnish.knishIO.client.httpClient.Endpoint
import wishKnish.knishIO.client.httpClient.HttpClient
import wishKnish.knishIO.client.httpClient.ReplyLostException
import wishKnish.knishIO.client.httpClient.SpentPositions
import wishKnish.knishIO.client.httpClient.SpentPositions.Fate
import wishKnish.knishIO.client.response.IResponse
import wishKnish.knishIO.client.response.ResponseProposeMolecule
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException

open class MutationProposeMolecule @JvmOverloads constructor(
  httpClient: HttpClient,
  open val molecule: Molecule? = null
) : Mutation(
  // Whoever built the molecule: when this mutation signs it, its position is reserved. Done here, not
  // in an init block, which would read the overriding property of a subclass before it is set.
  httpClient.also { http -> molecule?.let { http.guardSigning(it, check = true) } }
) {
  var remainderWallet: Wallet? = null

  fun molecule(): Molecule? {
    return molecule
  }

  fun remainderWallet(): Wallet? {
    return remainderWallet
  }

  override fun createResponse(json: String): ResponseProposeMolecule {
    return ResponseProposeMolecule(this, json)
  }

  override fun getQuery(variables: IVariable): QueryInterface {
    return MoleculeMutation(variables as MoleculeMutationVariable)
  }

  override fun execute(variables: IVariable): IResponse {
    return execute(variables as MoleculeMutationVariable)
  }

  /**
   * Sends the signed molecule once and returns the ledger's verdict on it, accepted or rejected.
   *
   * @throws UnknownOutcomeException when the molecule may have reached the validator and the reply
   *   does not state its verdict, or when a client of this process signed a different molecule at the
   *   same position before (nothing is sent then).
   * @throws HttpStatusException when the validator refused the request before executing it; its
   *   handle resubmits the molecule.
   * @throws UnsentMoleculeException when the request failed before a byte of it was sent, for example
   *   because the connection was refused; its handle resubmits the molecule.
   */
  @Throws(UnknownOutcomeException::class, HttpStatusException::class)
  fun execute(variables: MoleculeMutationVariable): IResponse {
    val signed = variables.molecule
    val hash = signed.molecularHash ?: throw MolecularHashMissingException()
    val input = HttpClient.moleculeInput(signed)
    // The identical molecule keeps its secret: a receipt of an earlier attempt may be stored.
    val secret = SpentPositions.handleOf(signed.bundle, hash)?.recoverySecret ?: RecoveryHandle.generateSecret()
    return propose(variables, RecoveryHandle(hash, secret, uri(), signed.cellSlug, input), null)
  }

  /** Sends the molecule of [handle] once more, unchanged and with the same recovery digest. */
  internal fun resubmit(
    handle: RecoveryHandle,
    endpoint: Endpoint
  ): ResponseProposeMolecule {
    return propose(MoleculeMutationVariable(molecule !!), handle, endpoint) as ResponseProposeMolecule
  }

  private fun propose(
    variables: MoleculeMutationVariable,
    handle: RecoveryHandle,
    endpoint: Endpoint?
  ): IResponse {
    response = null
    client.acceptedHead = null
    val mutation = createQuery(variables) as MoleculeMutation
    mutation.signedInput = handle.molecule
    mutation.recoveryDigest = handle.digest()
    request = mutation

    val before = SpentPositions.dispatching(handle)
    val neverSent = before == null || before == Fate.SIGNED
    val reply = try {
      if (endpoint == null) client.mutate(mutation) else client.mutate(mutation, endpoint)
    } catch (e: HttpStatusException) {
      if (e.status !in refusedBeforeExecution) {
        throw unknownOutcome(handle, "HTTP status ${e.status}", e)
      }
      // An earlier attempt whose outcome is unknown may have been executed; this one was not.
      if (neverSent) {
        SpentPositions.settle(handle, Fate.REFUSED)
      }
      throw HttpStatusException(e.status, "The validator refused molecule ${handle.molecularHash} with HTTP status ${e.status}.", handle)
    } catch (e: Exception) {
      if (mayHaveReachedLedger(e)) {
        throw unknownOutcome(handle, describe(e), e)
      }
      if (neverSent) {
        SpentPositions.settle(handle, Fate.SIGNED)
      }
      throw UnsentMoleculeException(handle, reason(e))
    }

    missingVerdict(reply, handle.molecularHash)?.let { problem ->
      throw unknownOutcome(handle, problem)
    }
    val accepted = accepted(reply)
    SpentPositions.settle(handle, if (accepted) Fate.ACCEPTED else Fate.REJECTED)

    return try {
      createResponseRaw(reply).also {
        (it as? ResponseProposeMolecule)?.handle = handle.takeUnless { accepted }
        response = it
      }
    } catch (e: IllegalArgumentException) {
      // The parser quotes the reply, which can hold a session token: neither its text nor the cause is kept.
      throw InvalidResponseException("The ledger decided molecule ${handle.molecularHash}, but the reply's details are unreadable (${e::class.simpleName})")
    }
  }

  private fun unknownOutcome(
    handle: RecoveryHandle,
    problem: String,
    cause: Throwable? = null
  ): UnknownOutcomeException {
    SpentPositions.settle(handle, Fate.UNKNOWN)
    val message = "The outcome of molecule ${handle.molecularHash} is unknown: $problem"
    return if (cause == null) UnknownOutcomeException(handle, message) else UnknownOutcomeException(handle, message, cause)
  }

  private companion object {
    /** Statuses a validator answers with before it executes the request. */
    val refusedBeforeExecution = setOf(400, 401, 403, 404, 413, 429)

    /** Both duplicate reasons (live and pruned copy) start so; neither states the copy's status. */
    const val DUPLICATE_REASON = "Molecule with this hash already exists"

    fun causes(e: Throwable) = generateSequence(e) { it.cause }

    fun mayHaveReachedLedger(e: Exception): Boolean = when (e) {
      is InterruptedException, is CancellationException -> true
      else -> causes(e).any { it is ReplyLostException }
    }

    /** What [HttpClient.mutate] failed with, without the wrapper its future adds. */
    fun reason(e: Exception): Throwable = if (e is ExecutionException) e.cause ?: e else e

    fun describe(e: Exception): String = when (e) {
      is InterruptedException, is CancellationException -> "the request was cancelled"
      else -> "the reply was lost or unreadable (${causes(e).last()::class.simpleName})"
    }

    /** Null when [reply] states whether the molecule [hash] was accepted or rejected, else why it does not. */
    fun missingVerdict(
      reply: String,
      hash: String
    ): String? {
      val root = try {
        Json.parseToJsonElement(reply) as? JsonObject
      } catch (_: SerializationException) {
        null
      } ?: return "the reply is unreadable"

      val result = (root["data"] as? JsonObject)?.get("ProposeMolecule") as? JsonObject
      if (result == null) {
        val error = (root["errors"] as? JsonArray)?.firstOrNull() as? JsonObject
        return "the reply has no result (${text(error, "message") ?: "no error message"})"
      }
      val status = text(result, "status")
      return when {
        text(result, "molecularHash") != hash -> "the reply is about another molecule"
        status == "accepted" -> null
        status != "rejected" -> "the reply states no verdict"
        text(result, "reason")?.startsWith(DUPLICATE_REASON) == true -> "the validator already holds this molecule"
        else -> null
      }
    }

    /** Whether a [reply] that states the verdict states an acceptance. */
    fun accepted(reply: String): Boolean =
      text(((Json.parseToJsonElement(reply) as? JsonObject)?.get("data") as? JsonObject)?.get("ProposeMolecule") as? JsonObject, "status") == "accepted"

    fun text(
      json: JsonObject?,
      key: String
    ): String? = (json?.get(key) as? JsonPrimitive)?.contentOrNull
  }
}
