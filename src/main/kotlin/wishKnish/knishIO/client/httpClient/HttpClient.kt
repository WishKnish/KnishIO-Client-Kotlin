/*
                               (
                              (/(
                              (//(
                              (///(
                             (/////(
                             (//////(                          )
                            (////////(                        (/)
                            (////////(                       (///)
                           (//////////(                      (////)
                           (//////////(                     (//////)
                          (////////////(                    (///////)
                         (/////////////(                   (/////////)
                        (//////////////(                  (///////////)
                        (///////////////(                (/////////////)
                       (////////////////(               (//////////////)
                      (((((((((((((((((((              (((((((((((((((
                     (((((((((((((((((((              ((((((((((((((
                     (((((((((((((((((((            ((((((((((((((
                    ((((((((((((((((((((           (((((((((((((
                    ((((((((((((((((((((          ((((((((((((
                    (((((((((((((((((((         ((((((((((((
                    (((((((((((((((((((        ((((((((((
                    ((((((((((((((((((/      (((((((((
                    ((((((((((((((((((     ((((((((
                    (((((((((((((((((    (((((((
                   ((((((((((((((((((  (((((
                   #################  ##
                   ################  #
                  ################# ##
                 %################  ###
                 ###############(   ####
                ###############      ####
               ###############       ######
              %#############(        (#######
             %#############           #########
            ############(              ##########
           ###########                  #############
          #########                      ##############
        %######

        Powered by Knish.IO: Connecting a Decentralized World

Please visit https://github.com/WishKnish/KnishIO-Client-Kotlin for information.

License: https://github.com/WishKnish/KnishIO-Client-Kotlin/blob/master/LICENSE
*/
@file:JvmName("HttpClient")

package wishKnish.knishIO.client.httpClient

import graphql.language.Document
import graphql.language.Field
import graphql.language.OperationDefinition
import graphql.parser.InvalidSyntaxException
import graphql.parser.Parser
import io.ktor.client.engine.okhttp.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.plugins.logging.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.future.future
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import wishKnish.knishIO.client.Wallet
import wishKnish.knishIO.client.data.ClientTokenData
import wishKnish.knishIO.client.data.QueryData
import wishKnish.knishIO.client.data.json.query.CipherHash
import wishKnish.knishIO.client.data.json.query.QueryInterface
import wishKnish.knishIO.client.data.json.query.ContinuId
import wishKnish.knishIO.client.data.json.query.MetaType
import wishKnish.knishIO.client.data.json.query.Balance
import wishKnish.knishIO.client.data.json.query.WalletList
import wishKnish.knishIO.client.data.json.query.Batch
import wishKnish.knishIO.client.data.json.query.BatchHistory
import wishKnish.knishIO.client.data.json.query.ActiveSession
import wishKnish.knishIO.client.data.json.mutation.MoleculeMutation
import wishKnish.knishIO.client.data.json.variables.CipherHashVariable
import wishKnish.knishIO.client.data.json.variables.ContinuIdVariable
import wishKnish.knishIO.client.data.json.variables.MetaTypeVariable
import wishKnish.knishIO.client.data.json.variables.BalanceVariable
import wishKnish.knishIO.client.data.json.variables.WalletListVariable
import wishKnish.knishIO.client.data.json.variables.BatchVariable
import wishKnish.knishIO.client.data.json.variables.BatchHistoryVariable
import wishKnish.knishIO.client.data.json.variables.ActiveSessionVariable
import wishKnish.knishIO.client.data.json.variables.MoleculeMutationVariable
import wishKnish.knishIO.client.exception.CodeException
import java.io.Closeable
import java.net.URI
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import kotlin.jvm.Throws
import kotlinx.serialization.json.Json as KotlinJson


class HttpClient @JvmOverloads constructor(
  @JvmField var uri: URI,
  @JvmField var encrypt: Boolean = false,
  @JvmField var insecureTls: Boolean = false,
  validatorKeyFingerprint: String? = null
) : Closeable {

  companion object {
    // Shared Json instances to avoid repeated creation - performance optimization
    private val contentNegotiationJson = KotlinJson {
      encodeDefaults = true
      ignoreUnknownKeys = true
      coerceInputValues = true
    }
    
    private val decryptionJson = KotlinJson {
      isLenient = true
      coerceInputValues = true
      encodeDefaults = true
    }

    private val fingerprintPattern = Regex("^[0-9a-fA-F]{64}$")

    /** Validates a pinned fingerprint (64 hex characters, either case) and lowercases it. */
    @JvmStatic
    @Throws(CodeException::class)
    fun normalizeValidatorKeyFingerprint(fingerprint: String?): String? {
      if (fingerprint == null) {
        return null
      }
      if (!fingerprintPattern.matches(fingerprint)) {
        throw CodeException("validatorKeyFingerprint must be 64 hex characters")
      }
      return fingerprint.lowercase()
    }

    /**
     * Lowercase hex SHA-256 of the raw ML-KEM key bytes (the validator's kem_fingerprint rule),
     * or null when the key is not strict standard base64.
     */
    private fun keyFingerprint(pubkey: String): String? {
      val raw = try {
        Base64.getDecoder().decode(pubkey)
      } catch (e: IllegalArgumentException) {
        return null
      }
      return MessageDigest.getInstance("SHA-256").digest(raw).joinToString("") { "%02x".format(it) }
    }
  }

  /**
   * Optional pin: lowercase hex SHA-256 of the validator's ML-KEM public key. When set, a key
   * received with the auth data must match it, or the auth data is refused and nothing is stored.
   */
  var validatorKeyFingerprint: String? = normalizeValidatorKeyFingerprint(validatorKeyFingerprint)
    set(value) {
      field = normalizeValidatorKeyFingerprint(value)
    }

  @JvmField var authToken = ""
  @JvmField var pubkey: String? = null
  @JvmField var wallet: Wallet? = null
  @Volatile private var cachedClient: io.ktor.client.HttpClient? = null
  @Volatile private var cachedInsecureTls: Boolean = insecureTls

  @Synchronized
  private fun ktorClient(): io.ktor.client.HttpClient {
    val existing = cachedClient
    if (existing != null && cachedInsecureTls == insecureTls) {
      return existing
    }
    existing?.close()
    val useInsecureTls = insecureTls
    return io.ktor.client.HttpClient(OkHttp) {
      expectSuccess = false
      engine {
        config {
          connectTimeout(java.time.Duration.ofMillis(10000))
          readTimeout(java.time.Duration.ofMillis(30000))
          writeTimeout(java.time.Duration.ofMillis(30000))
          // Daemon dispatcher threads so an unclosed client never holds a CLI JVM open for
          // OkHttp's 60-second idle worker keep-alive after main() returns.
          dispatcher(
            okhttp3.Dispatcher(
              java.util.concurrent.ThreadPoolExecutor(
                0,
                Int.MAX_VALUE,
                60L,
                java.util.concurrent.TimeUnit.SECONDS,
                java.util.concurrent.SynchronousQueue()
              ) { runnable ->
                Thread(runnable, "KnishIO OkHttp Dispatcher").apply { isDaemon = true }
              }
            )
          )
          // Opt-in, dev-only TLS bypass for self-signed validators — secure by default
          // (insecureTls defaults to false), parity with the C/C++/Rust SDKs' insecure_tls
          // knob and the validator's own dev knob. Never enable in production.
          // NOTE: the engine is OkHttp (JVM TLS stack → TLS 1.3) because Ktor CIO's
          // TLS only negotiates 1.2 and cannot reach a TLS-1.3-only node.
          if (useInsecureTls) {
            val trustAll = object : X509TrustManager {
              override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {}
              override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {}
              override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
            }
            val sslContext = SSLContext.getInstance("TLS").apply {
              init(null, arrayOf<javax.net.ssl.TrustManager>(trustAll), java.security.SecureRandom())
            }
            sslSocketFactory(sslContext.socketFactory, trustAll)
            hostnameVerifier { _, _ -> true }
          }
        }
      }
      install(UserAgent) {
        agent = "KnishIO/0.1"
      }
      install(ContentNegotiation) {
        json(contentNegotiationJson)
      }
      install(Logging) {
        logger = Logger.DEFAULT
        level = LogLevel.NONE
      }
    }.also {
      cachedClient = it
      cachedInsecureTls = useInsecureTls
    }
  }

  @Synchronized
  override fun close() {
    cachedClient?.close()
    cachedClient = null
  }

  @Throws(CodeException::class)
  fun wallet(): Wallet {
    return wallet ?: throw CodeException("Authorized wallet missing.")
  }

  @Throws(CodeException::class)
  fun pubkey(): String {
    val key = pubkey
    if (key.isNullOrEmpty()) {
      throw CodeException("Server public key missing.")
    }
    return key
  }

  @OptIn(DelicateCoroutinesApi::class)
  @Throws(
    TimeoutCancellationException::class,
    IllegalArgumentException::class,
    GeneralSecurityException::class,
    SerializationException::class
  )
  fun query(request: QueryInterface): String {
    val client = ktorClient()
    val completable = GlobalScope.future {
      // Convert request to QueryData format
      val queryData = QueryData(request.query, when (request) {
        is CipherHash -> Json.encodeToString(CipherHashVariable.serializer(), request.variables)
        is ContinuId -> Json.encodeToString(ContinuIdVariable.serializer(), request.variables)
        is MetaType -> Json.encodeToString(MetaTypeVariable.serializer(), request.variables)
        is Balance -> Json.encodeToString(BalanceVariable.serializer(), request.variables)
        is WalletList -> Json.encodeToString(WalletListVariable.serializer(), request.variables)
        is Batch -> Json.encodeToString(BatchVariable.serializer(), request.variables)
        is BatchHistory -> Json.encodeToString(BatchHistoryVariable.serializer(), request.variables)
        is ActiveSession -> Json.encodeToString(ActiveSessionVariable.serializer(), request.variables)
        // Use encodeDefaults=true so default-valued atom fields (notably index=0 on the
        // first/source atom) are emitted — otherwise the validator's CheckMolecule rejects
        // with AtomIndex (an atom with no index). The default Json omits defaults.
        is MoleculeMutation -> contentNegotiationJson.encodeToString(MoleculeMutationVariable.serializer(), request.variables)
        else -> null
      })

      val requestBody = Json.encodeToString(QueryData.serializer(), queryData)

      val finalBody = if (encrypt) {
        encryptBody(requestBody)
      } else {
        requestBody
      }
      // encryptBody returns bootstrap operations (__schema, ContinuId, AccessToken, U-isotope
      // ProposeMolecule) unchanged; only a wrapped request is held to the encrypted-reply rule.
      val wrapped = encrypt && finalBody != requestBody

      val response = client.post(uri.normalize().toASCIIString()) {
        headers {
          append("X-Auth-Token", authToken)
        }
        contentType(ContentType.Application.Json)
        setBody(finalBody)
      }

      val responseText = response.bodyAsText()
      if (wrapped) decryptReply(responseText) else responseText
    }

    return completable.get()
  }

  @Throws(
    TimeoutCancellationException::class,
    IllegalArgumentException::class,
    GeneralSecurityException::class,
    SerializationException::class
  )
  fun mutate(request: QueryInterface): String {
    return query(request)
  }

  @Throws(CodeException::class)
  fun setAuthData(data: ClientTokenData) {
    validatorKeyFingerprint?.let { pinned ->
      if (data.pubkey.isEmpty()) {
        throw CodeException("Validator sent no ML-KEM key; a fingerprint is pinned")
      }
      if (keyFingerprint(data.pubkey) != pinned) {
        throw CodeException("Validator ML-KEM key does not match the pinned fingerprint")
      }
    }
    pubkey = data.pubkey
    wallet = data.wallet
    authToken = data.token
  }

  fun setUri(uri: URI) {
    this.uri = uri
  }

  @Throws(InvalidSyntaxException::class)
  private fun operationType(query: String): String? {
    return operationDefinition(query)?.operation?.name?.lowercase()
  }

  @Throws(InvalidSyntaxException::class)
  private fun operationDefinition(query: String): OperationDefinition? {
    require(query.isNotEmpty())
    val graphql = Parser.parse(query) as Document
    return graphql.getFirstDefinitionOfType(OperationDefinition::class.java)?.get()
  }

  @Throws(InvalidSyntaxException::class)
  private fun operationName(query: String): String? {
    return (operationDefinition(query)?.selectionSet?.selections?.get(0) as? Field)?.name
  }

  @Throws(
    InvalidSyntaxException::class, IllegalArgumentException::class, GeneralSecurityException::class
  )
  private fun encryptBody(body: String): String {
    val queryData = QueryData.jsonToObject(body)
    val requestName = operationName(queryData.query)
    val requestType = operationType(queryData.query)
    val isMoleculeMutation = requestName == "ProposeMolecule" && requestType == "mutation"
    val condition = listOf(
      requestType == "query" && listOf("__schema", "ContinuId").contains(requestName),
      requestType == "mutation" && requestName == "AccessToken",
      isMoleculeMutation && queryData.molecule?.atoms?.get(0)?.isotope == 'U'
    )

    if (condition.any { it }) {
      return body
    }

    // PQ-transport (cycle 161): the live CipherHash transport is post-quantum ML-KEM
    // (was classical NaCl). encryptStringML produces the canonical envelope the Rust
    // validator's CipherHash handler decrypts: { "<hashShare>": {cipherText, encryptedMessage} }.
    val cipherHash = CipherHash(CipherHashVariable(wallet().encryptStringML(body, pubkey())))
    return cipherHash.toJson()
  }

  /**
   * The reply to a request this client wrapped in the CipherHash envelope. Accepted only as a
   * decryptable envelope, or as an errors-only reply (`data` missing, null or `{}`), which is
   * returned unchanged so the validator's `errors` stay visible. Any other plaintext `data` is
   * refused: the validator re-encrypts every successful reply to a wrapped request.
   */
  @Throws(CodeException::class, SerializationException::class)
  private fun decryptReply(body: String): String {
    val data = (Json.parseToJsonElement(body) as? JsonObject)?.get("data")
    val hash = ((data as? JsonObject)?.get("CipherHash") as? JsonObject)?.get("hash")
      ?.let { it as? JsonPrimitive }
      ?.takeIf { it.isString }
      ?.content

    if (hash != null) {
      // PQ-transport (cycle 161): the response is the ML-KEM envelope map keyed by hashShare,
      // each value the object {cipherText, encryptedMessage} (not the classical NaCl String).
      // decryptMyMessageML returns the RAW decrypted GraphQL response JSON text.
      val decrypted = try {
        val message = decryptionJson.decodeFromString<Map<String, Map<String, String>>>(hash)
        wallet().decryptMyMessageML(message)
      } catch (e: Exception) {
        throw CodeException("CipherHash: reply could not be decrypted", e)
      }
      return decrypted ?: throw CodeException("CipherHash: reply could not be decrypted")
    }

    if (data == null || data is JsonNull || (data is JsonObject && data.isEmpty())) {
      return body
    }
    throw CodeException("CipherHash: plaintext reply to an encrypted request")
  }
}
