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
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.OkHttpClient
import wishKnish.knishIO.client.Molecule
import wishKnish.knishIO.client.Wallet
import wishKnish.knishIO.client.data.ClientTokenData
import wishKnish.knishIO.client.data.ProposalOutcome
import wishKnish.knishIO.client.data.ProposalStatus
import wishKnish.knishIO.client.data.RecoveryHandle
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
import wishKnish.knishIO.client.data.json.query.OutcomeRequest
import wishKnish.knishIO.client.data.json.mutation.AccessTokenMutation
import wishKnish.knishIO.client.data.json.mutation.MoleculeMutation
import wishKnish.knishIO.client.data.json.variables.AccessTokenMutationVariable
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
import wishKnish.knishIO.client.exception.HttpStatusException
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

    /** The `MoleculeInput` this client sends for [molecule]. */
    internal fun moleculeInput(molecule: Molecule): JsonObject =
      // encodeDefaults keeps default-valued atom fields (index = 0 on the first atom): without them
      // the validator's CheckMolecule rejects the molecule with AtomIndex.
      contentNegotiationJson.encodeToJsonElement(Molecule.serializer(), molecule) as JsonObject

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

  /**
   * The USER remainder of the last proposal, when the client built it and the ledger accepted it:
   * the one case in which the next head is known without a read. Every dispatch clears it.
   */
  @Volatile internal var acceptedHead: Wallet? = null
  @Volatile private var cachedClient: Transport? = null
  @Volatile private var cachedInsecureTls: Boolean = insecureTls

  /** Two Ktor clients over one connection pool: queries may be retried, mutations are sent once. */
  private class Transport(insecureTls: Boolean) : Closeable {
    // Daemon dispatcher threads so an unclosed client never holds a CLI JVM open for
    // OkHttp's 60-second idle worker keep-alive after main() returns.
    private val threads = okhttp3.Dispatcher(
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
    private val okHttp = OkHttpClient.Builder().apply {
      connectTimeout(java.time.Duration.ofMillis(10000))
      readTimeout(java.time.Duration.ofMillis(30000))
      writeTimeout(java.time.Duration.ofMillis(30000))
      // Opt-in, dev-only TLS bypass for self-signed validators — secure by default
      // (insecureTls defaults to false), parity with the C/C++/Rust SDKs' insecure_tls
      // knob and the validator's own dev knob. Never enable in production.
      // NOTE: the engine is OkHttp (JVM TLS stack → TLS 1.3) because Ktor CIO's
      // TLS only negotiates 1.2 and cannot reach a TLS-1.3-only node.
      if (insecureTls) {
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
    }.build()

    val queries = ktor {}
    val mutations = ktor {
      retryOnConnectionFailure(false)
      addInterceptor(sendOnce)
      addNetworkInterceptor(markSent)
    }

    private fun ktor(options: OkHttpClient.Builder.() -> Unit) = io.ktor.client.HttpClient(OkHttp) {
      expectSuccess = false
      followRedirects = false
      engine {
        preconfigured = okHttp
        config {
          dispatcher(threads)
          options()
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
    }

    override fun close() {
      queries.close()
      mutations.close()
    }
  }

  @Synchronized
  private fun transport(): Transport {
    val existing = cachedClient
    if (existing != null && cachedInsecureTls == insecureTls) {
      return existing
    }
    existing?.close()
    return Transport(insecureTls).also {
      cachedClient = it
      cachedInsecureTls = insecureTls
    }
  }

  @Synchronized
  override fun close() {
    cachedClient?.close()
    cachedClient = null
  }

  @Throws(CodeException::class)
  fun wallet(): Wallet = wallet(wallet)

  private fun wallet(wallet: Wallet?): Wallet {
    return wallet ?: throw CodeException("Authorized wallet missing.")
  }

  @Throws(CodeException::class)
  fun pubkey(): String = pubkey(pubkey)

  private fun pubkey(key: String?): String {
    if (key.isNullOrEmpty()) {
      throw CodeException("Server public key missing.")
    }
    return key
  }

  private fun endpoint() = Endpoint(uri, authToken, wallet, pubkey, encrypt)

  /** A reply body, decrypted when the request was wrapped, and the HTTP status it came with. */
  private class Reply(
    val status: Int,
    val body: String
  ) {
    val success: Boolean
      get() = status in 200..299
  }

  private fun requestBody(request: QueryInterface): String {
    val variables = when (request) {
      is CipherHash -> Json.encodeToString(CipherHashVariable.serializer(), request.variables)
      is ContinuId -> Json.encodeToString(ContinuIdVariable.serializer(), request.variables)
      is MetaType -> Json.encodeToString(MetaTypeVariable.serializer(), request.variables)
      is Balance -> Json.encodeToString(BalanceVariable.serializer(), request.variables)
      is WalletList -> Json.encodeToString(WalletListVariable.serializer(), request.variables)
      is Batch -> Json.encodeToString(BatchVariable.serializer(), request.variables)
      is BatchHistory -> Json.encodeToString(BatchHistoryVariable.serializer(), request.variables)
      is ActiveSession -> Json.encodeToString(ActiveSessionVariable.serializer(), request.variables)
      is AccessTokenMutation -> Json.encodeToString(AccessTokenMutationVariable.serializer(), request.variables)
      is OutcomeRequest -> request.variables.toString()
      is MoleculeMutation ->
        JsonObject(mapOf("molecule" to (request.signedInput ?: moleculeInput(request.variables.molecule)))).toString()
      else -> null
    }
    val extensions = (request as? MoleculeMutation)?.recoveryDigest
      ?.let { JsonObject(mapOf("knishioRecovery" to JsonPrimitive(it))) }
    return Json.encodeToString(QueryData.serializer(), QueryData(request.query, variables, extensions))
  }

  @OptIn(DelicateCoroutinesApi::class)
  private fun exchange(
    request: QueryInterface,
    endpoint: Endpoint,
    once: Boolean
  ): Reply {
    val transport = transport()
    val client = if (once) transport.mutations else transport.queries
    val completable = GlobalScope.future {
      val requestBody = requestBody(request)
      val finalBody = if (endpoint.encrypt) {
        encryptBody(requestBody, endpoint)
      } else {
        requestBody
      }
      // encryptBody returns bootstrap operations (__schema, ContinuId, AccessToken, U-isotope
      // ProposeMolecule) unchanged; only a wrapped request is held to the encrypted-reply rule.
      val wrapped = endpoint.encrypt && finalBody != requestBody

      try {
        val response = client.post(endpoint.uri.normalize().toASCIIString()) {
          headers {
            append("X-Auth-Token", endpoint.authToken)
          }
          contentType(ContentType.Application.Json)
          setBody(finalBody)
        }

        val responseText = response.bodyAsText()
        // The status of a refused proposal settles its outcome whatever the body holds.
        val readable = wrapped && (request !is MoleculeMutation || response.status.isSuccess())
        Reply(response.status.value, if (readable) decryptReply(responseText, endpoint) else responseText)
      } catch (e: Exception) {
        val notSent = generateSequence<Throwable>(e) { it.cause }.firstOrNull { it is NotSentException }
        throw when {
          notSent != null -> notSent.cause !!
          request is MoleculeMutation -> ReplyLostException(e)
          else -> e
        }
      }
    }

    return try {
      completable.get()
    } catch (e: InterruptedException) {
      completable.cancel(true)
      Thread.currentThread().interrupt()
      throw e
    }
  }

  /**
   * Sends a query and returns the reply body.
   *
   * @throws HttpStatusException when a ContinuID head read is answered with a status other than 2xx:
   *   its body must not be taken for the state of the ledger.
   */
  @Throws(
    TimeoutCancellationException::class,
    IllegalArgumentException::class,
    GeneralSecurityException::class,
    SerializationException::class,
    HttpStatusException::class
  )
  fun query(request: QueryInterface): String {
    val reply = exchange(request, endpoint(), once = false)
    if (request is ContinuId && !reply.success) {
      throw HttpStatusException(reply.status)
    }
    return reply.body
  }

  /**
   * Sends a mutation once: it is not repeated after a connection failure or a status that invites a
   * retry, and redirects are not followed.
   *
   * @throws HttpStatusException when a molecule proposal or a guest login is answered with a status
   *   other than 2xx.
   */
  @Throws(
    TimeoutCancellationException::class,
    IllegalArgumentException::class,
    GeneralSecurityException::class,
    SerializationException::class,
    HttpStatusException::class
  )
  fun mutate(request: QueryInterface): String {
    return mutate(request, endpoint())
  }

  internal fun mutate(
    request: QueryInterface,
    endpoint: Endpoint
  ): String {
    val reply = exchange(request, endpoint, once = true)
    if ((request is MoleculeMutation || request is AccessTokenMutation) && !reply.success) {
      throw HttpStatusException(reply.status)
    }
    return reply.body
  }

  /**
   * The outcome of the proposal of [handle]: first by its recovery secret, then, when [hasSession],
   * by its hash under the session of [endpoint]. Neither signs, submits nor logs in.
   */
  internal fun resolve(
    handle: RecoveryHandle,
    endpoint: Endpoint,
    hasSession: Boolean
  ): ProposalOutcome {
    // The secret goes inside CipherHash when the session has it, otherwise only over a protected channel.
    val channels = listOfNotNull(endpoint.takeIf { it.canEncrypt }, endpoint.anonymous().takeIf { it.isProtected })
    val receipt = channels.firstNotNullOfOrNull { ask(OutcomeRequest.recover(handle), it) }
    val outcome = verdict(receipt, handle)
      ?: verdict(if (hasSession) ask(OutcomeRequest.status(handle), endpoint) else null, handle)
      ?: ProposalOutcome(
        ProposalStatus.UNKNOWN,
        if (channels.isEmpty()) "The recovery secret is not sent over an unprotected connection" else "The validator does not state the outcome"
      )

    // Also for a handle restored from an earlier process.
    SpentPositions.adopt(handle)
    when (outcome.status) {
      ProposalStatus.ACCEPTED -> SpentPositions.settle(handle, SpentPositions.Fate.ACCEPTED)
      ProposalStatus.REJECTED -> SpentPositions.settle(handle, SpentPositions.Fate.REJECTED)
      ProposalStatus.PENDING -> SpentPositions.settle(handle, SpentPositions.Fate.UNKNOWN)
      ProposalStatus.UNKNOWN -> {} // nothing new: a refused molecule stays refused
    }
    return outcome
  }

  /** The answer of [request]'s field (JSON null included), or null when the validator gives none. */
  private fun ask(
    request: OutcomeRequest,
    endpoint: Endpoint
  ): JsonElement? = try {
    exchange(request, endpoint, once = true)
      .takeIf { it.success }
      ?.let { (Json.parseToJsonElement(it.body) as? JsonObject)?.get("data") as? JsonObject }
      ?.get(request.field)
  } catch (e: InterruptedException) {
    throw e
  } catch (_: Exception) {
    null
  }

  private fun verdict(
    answer: JsonElement?,
    handle: RecoveryHandle
  ): ProposalOutcome? {
    val text = { key: String -> ((answer as? JsonObject)?.get(key) as? JsonPrimitive)?.contentOrNull }
    if (text("molecularHash") != handle.molecularHash) {
      return null
    }
    val status = when (text("status")) {
      "accepted" -> ProposalStatus.ACCEPTED
      "rejected" -> ProposalStatus.REJECTED
      "pending" -> ProposalStatus.PENDING
      else -> return null
    }
    return ProposalOutcome(status, text("reason"))
  }

  /**
   * Makes the signing of [molecule] reserve its position. With [check], for the SDK's own operations,
   * everything that needs no signature is checked first, so that invalid input does not spend the
   * position.
   */
  internal fun guardSigning(
    molecule: Molecule,
    check: Boolean
  ): Molecule {
    molecule.signingGuard = { signed, sign ->
      if (check) {
        Molecule.verifyUnsigned(signed, signed.sourceWallet)
      }
      // The cached head is this position or an older one.
      acceptedHead = null
      SpentPositions.signing(signed, uri.toASCIIString(), sign)
    }
    return molecule
  }

  /** Forgets the session: its token, wallet and validator key. */
  internal fun clearAuthData() {
    authToken = ""
    wallet = null
    pubkey = null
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

  /** Selects the validator. The session belongs to the previous one, so another address clears it. */
  fun setUri(uri: URI) {
    if (uri != this.uri) {
      clearAuthData()
    }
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
  private fun encryptBody(
    body: String,
    endpoint: Endpoint
  ): String {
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
    val cipherHash = CipherHash(CipherHashVariable(wallet(endpoint.wallet).encryptStringML(body, pubkey(endpoint.pubkey))))
    return cipherHash.toJson()
  }

  /**
   * The reply to a request this client wrapped in the CipherHash envelope. Accepted only as a
   * decryptable envelope, or as an errors-only reply (`data` missing, null or `{}`), which is
   * returned unchanged so the validator's `errors` stay visible. Any other plaintext `data` is
   * refused: the validator re-encrypts every successful reply to a wrapped request.
   */
  @Throws(CodeException::class, SerializationException::class)
  private fun decryptReply(
    body: String,
    endpoint: Endpoint
  ): String {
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
        wallet(endpoint.wallet).decryptMyMessageML(message)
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
