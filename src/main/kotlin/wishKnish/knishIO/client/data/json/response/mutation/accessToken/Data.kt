@file:JvmName("Data")

package wishKnish.knishIO.client.data.json.response.mutation.accessToken

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import wishKnish.knishIO.client.data.graphql.types.AccessToken

// The property is named after the reply key, `data.AccessToken`, which is also how Response.data()
// finds it: under any other name every guest login fails to read its token.
@Serializable data class Data @JvmOverloads constructor(@JvmField var AccessToken: AccessToken? = null) {
  companion object {
    private val jsonFormat: Json
      get() = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
        coerceInputValues = true
      }

    @JvmStatic
    @JvmOverloads
    fun create(accessToken: AccessToken? = null): Data {
      return Data(accessToken)
    }

    @JvmStatic
    fun jsonToObject(json: String): Data {
      return jsonFormat.decodeFromString(json)
    }
  }

  private fun toJson(): String {
    return jsonFormat.encodeToString(this)
  }

  override fun toString(): String {
    return toJson()
  }
}
