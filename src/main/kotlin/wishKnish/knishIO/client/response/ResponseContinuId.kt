@file:JvmName("ResponseContinuId")

package wishKnish.knishIO.client.response

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import wishKnish.knishIO.client.Wallet
import wishKnish.knishIO.client.data.json.response.query.continuId.ContinuIdResponse
import wishKnish.knishIO.client.exception.InvalidResponseException
import wishKnish.knishIO.client.query.QueryContinuId
import wishKnish.knishIO.client.data.graphql.types.Wallet as GraphqlWallet

class ResponseContinuId(
  query: QueryContinuId,
  json: String,
) : Response(query, json, "data.ContinuId") {

  override fun mapping(response: String): ContinuIdResponse {
    return ContinuIdResponse.jsonToObject(response)
  }

  /**
   * The USER head a molecule of [bundle] may be signed from, or null when the validator states that
   * the identity has none (`data.ContinuId` is present and null). [payload] cannot tell that from
   * a missing field, an error or a malformed head.
   *
   * @throws InvalidResponseException for every other reply.
   */
  @Throws(InvalidResponseException::class)
  fun userHead(bundle: String): Wallet? {
    val reply = try {
      Json.parseToJsonElement(originResponse) as? JsonObject
    } catch (e: SerializationException) {
      throw InvalidResponseException("The ContinuID head reply is not JSON", e)
    } ?: throw InvalidResponseException("The ContinuID head reply is not a JSON object")

    val errors = reply["errors"]
    if (errors != null && errors !is JsonNull && (errors as? JsonArray)?.isEmpty() != true) {
      throw InvalidResponseException("The ContinuID head query failed: ${status() ?: "GraphQL error"}")
    }
    val head = (reply["data"] as? JsonObject)?.get("ContinuId")
      ?: throw InvalidResponseException("The ContinuID head reply has no ContinuId field")
    if (head is JsonNull) {
      return null
    }

    val field = { name: String -> ((head as? JsonObject)?.get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content }
    val problem = when {
      head !is JsonObject -> "is not an object"
      field("bundleHash") != bundle -> "belongs to another bundle"
      field("tokenSlug") != "USER" -> "is not a USER wallet"
      field("position")?.matches(hex64) != true -> "has no valid position"
      field("address")?.matches(hex64) != true -> "has no valid address"
      field("amount")?.toDoubleOrNull() == null -> "has no valid amount"
      else -> null
    }
    if (problem != null) {
      throw InvalidResponseException("The ContinuID head the validator returned $problem")
    }
    return payload()
  }

  override fun data(): GraphqlWallet? {
    return super.data() as? GraphqlWallet
  }

  override fun payload(): Wallet? {
    return data()?.let {
      Wallet(token = it.tokenSlug as String).apply {
        address = it.address
        position = it.position
        bundle = it.bundleHash
        batchId = it.batchId
        characters = it.characters
        pubkey = it.pubkey
        balance = it.amount !!.toDouble()
      }
    }
  }

  private companion object {
    val hex64 = Regex("^[0-9a-fA-F]{64}$")
  }
}