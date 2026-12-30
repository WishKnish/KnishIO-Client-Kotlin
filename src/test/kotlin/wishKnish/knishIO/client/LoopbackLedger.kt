package wishKnish.knishIO.client

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import wishKnish.knishIO.client.data.graphql.types.AccessToken
import wishKnish.knishIO.client.libraries.Crypto
import wishKnish.knishIO.client.libraries.MlKemBackend
import wishKnish.knishIO.client.libraries.Shake256
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

/**
 * A validator stand-in on 127.0.0.1 for one identity: it serves the ContinuID head, stores
 * proposals, moves the head when one is accepted, keeps recovery digests, and answers
 * RecoverMolecule / moleculeStatus. Queued [faults] decide what happens to the next proposals.
 * It does not verify signatures.
 */
class LoopbackLedger : AutoCloseable {

  /**
   * An HTTP reply; [cut] closes the connection before any byte, or after half of the body.
   * [plaintext] leaves the reply to an encrypted request unencrypted.
   */
  class Reply(
    val body: String,
    val status: Int = 200,
    val headers: String = "",
    val cut: Cut = Cut.NONE,
    val plaintext: Boolean = false
  )

  enum class Cut { NONE, BEFORE_REPLY, IN_BODY, HANG }

  /**
   * The next proposal is stored with [store] (null: not at all) and answered by [reply]. As at the
   * validator, a rejected molecule moves the head to its I atom, unless [movesHead] is false.
   */
  class Fault(
    val store: String? = "accepted",
    val reason: String? = null,
    val movesHead: Boolean = true,
    val reply: (String) -> Reply = { Reply(it) }
  )

  class Request(
    val connection: Int,
    val token: String,
    val encrypted: Boolean,
    val body: JsonObject
  ) {
    val query = body["query"]!!.jsonPrimitive.content
    val variables = body["variables"] as? JsonObject ?: JsonObject(emptyMap())
    val molecule: JsonObject
      get() = variables["molecule"]!!.jsonObject
    val digest = ((body["extensions"] as? JsonObject)?.get("knishioRecovery"))?.jsonPrimitive?.contentOrNull
    val isotope: String
      get() = molecule["atoms"]!!.jsonArray[0].text("isotope")!!
    val position: String
      get() = molecule["atoms"]!!.jsonArray[0].text("position")!!
  }

  private class Stored(
    val molecule: JsonObject,
    val digest: String?,
    @Volatile var status: String,
    val reason: String?
  )

  private val address = InetAddress.getByName("127.0.0.1")
  @Volatile private var server = ServerSocket(0, 16, address)
  private val identity = Wallet("loopback-ledger-validator", "AUTH")
  private val clientKeys = ConcurrentHashMap<String, String>()
  private val stored = ConcurrentHashMap<String, Stored>()
  private val connections = AtomicInteger(0)
  private val tokens = AtomicInteger(0)
  private val sockets = CopyOnWriteArrayList<Socket>()

  val uri: URI = URI("http://127.0.0.1:${server.localPort}/graphql")
  val requests = CopyOnWriteArrayList<Request>()
  val faults = ConcurrentLinkedQueue<Fault>()

  /** Opens when a client closes a connection whose reply is [Cut.HANG]. */
  val abandoned = CountDownLatch(1)

  @Volatile var head: String = "null"
  @Volatile var headReply: ((String) -> Reply)? = null
  @Volatile var knowsRecovery = true
  @Volatile var knowsStatus = true

  /** Refuse, with HTTP 401, a write that does not present a token this ledger issued. */
  @Volatile var needsSession = false

  /** Answers RecoverMolecule with a redirect to this address. */
  @Volatile var recoverRedirect: URI? = null

  /** Replaces the reply to a guest login. */
  @Volatile var guestReply: Reply? = null

  /** Replaces the stored outcome RecoverMolecule reports. */
  @Volatile var recoverReply: String? = null

  val proposals: List<Request>
    get() = requests.filter { it.query.contains("ProposeMolecule") }
  val logins: List<Request>
    get() = proposals.filter { it.isotope == "U" }
  val writes: List<Request>
    get() = proposals.filter { it.isotope != "U" }

  fun requestsFor(field: String) = requests.filter { it.query.contains("$field(") }

  /** Answer the next head read and be down from then on: connections are refused until [comeUp]. */
  @Volatile var goDownAfterHead = false

  init {
    listen(server)
  }

  fun comeUp() {
    server = ServerSocket().apply {
      reuseAddress = true
      bind(InetSocketAddress(address, uri.port), 16)
    }
    listen(server)
  }

  private fun listen(listener: ServerSocket) {
    thread(isDaemon = true, name = "loopback-ledger") {
      while (!listener.isClosed) {
        val socket = runCatching { listener.accept() }.getOrNull() ?: break
        sockets.add(socket)
        val id = connections.incrementAndGet()
        thread(isDaemon = true, name = "loopback-ledger-$id") { runCatching { socket.use { serve(it, id) } } }
      }
    }
  }

  fun setHead(wallet: Wallet) {
    head = headJson(wallet.bundle!!, wallet.position!!, wallet.address!!)
  }

  /** Forgets every session; the clients still believe in theirs. */
  fun expireSessions() = clientKeys.clear()

  /** A session this ledger accepts, bound to [wallet], without a login. */
  fun session(wallet: Wallet, encrypt: Boolean = false): AuthToken {
    val token = "S${tokens.incrementAndGet()}"
    clientKeys[token] = wallet.pubkey!!
    return AuthToken.create(AccessToken(token, 9999999, identity.pubkey!!, identity.pubkey!!, encrypt, 2000000000), wallet, encrypt)
  }

  private fun serve(socket: Socket, connection: Int) {
    val input = socket.getInputStream().buffered()
    while (true) {
      val (headers, raw) = readRequest(input) ?: return
      val token = headers.lineSequence().firstOrNull { it.startsWith("X-Auth-Token:", ignoreCase = true) }
        ?.substringAfter(':')?.trim().orEmpty()
      val outer = Json.parseToJsonElement(raw).jsonObject
      val envelope = (outer["variables"] as? JsonObject)?.get("Hash")?.jsonPrimitive?.contentOrNull
      val request = if (envelope == null) {
        Request(connection, token, false, outer)
      } else {
        val inner = identity.decryptMyMessageML(Json.decodeFromString<Map<String, Map<String, String>>>(envelope))!!
        // The SDKs encrypt JSON.stringify(body): a JSON string that holds the request.
        Request(connection, token, true, Json.parseToJsonElement(Json.parseToJsonElement(inner).jsonPrimitive.content).jsonObject)
      }
      requests.add(request)
      val reply = answer(request)
      if (reply.cut == Cut.HANG) {
        input.read()
        abandoned.countDown()
        return
      }
      if (reply.cut == Cut.BEFORE_REPLY) {
        return
      }
      val body = if (request.encrypted && reply.status == 200 && !reply.plaintext) {
        val hash = seal(reply.body, clientKeys.getValue(token))
        buildJsonObject { put("data", buildJsonObject { put("CipherHash", buildJsonObject { put("hash", hash) }) }) }.toString()
      } else {
        reply.body
      }.toByteArray()
      val sent = if (reply.cut == Cut.IN_BODY) body.copyOf(body.size / 2) else body
      val head = "HTTP/1.1 ${reply.status} X\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\n${reply.headers}\r\n"
      socket.getOutputStream().apply { write(head.toByteArray() + sent); flush() }
      if (reply.cut == Cut.IN_BODY || reply.headers.contains("Connection: close")) {
        return
      }
    }
  }

  /** The CipherHash reply envelope for [pubkey] around the raw reply text, as the validator builds it. */
  private fun seal(reply: String, pubkey: String): String {
    val (key, cipherText) = MlKemBackend.instance.encapsulate(Base64.getDecoder().decode(pubkey))
    val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
    val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv)) }
    val base64 = Base64.getEncoder()
    return buildJsonObject {
      put(Crypto.hashShare(pubkey), buildJsonObject {
        put("cipherText", base64.encodeToString(cipherText))
        put("encryptedMessage", base64.encodeToString(iv + cipher.doFinal(reply.toByteArray())))
      })
    }.toString()
  }

  private fun answer(request: Request): Reply = when {
    request.query.contains("ProposeMolecule") -> propose(request)
    request.query.contains("RecoverMolecule") -> recoverRedirect?.let { Reply("", 307, "Location: $it\r\n") } ?: Reply(recover(request))
    request.query.contains("moleculeStatus") -> Reply(status(request))
    request.query.contains("ContinuId") -> """{"data":{"ContinuId":$head}}""".let {
      if (goDownAfterHead) {
        goDownAfterHead = false
        server.close()
        Reply(it, headers = "Connection: close\r\n")
      } else {
        headReply?.invoke(it) ?: Reply(it)
      }
    }
    request.query.contains("AccessToken") -> {
      val token = "G${tokens.incrementAndGet()}"
      guestReply ?: Reply("""{"data":{"AccessToken":${accessToken(token, false)}}}""")
    }
    else -> Reply("""{"data":null,"errors":[{"message":"unexpected request"}]}""")
  }

  private fun propose(request: Request): Reply {
    val molecule = request.molecule
    val hash = molecule.text("molecularHash")!!
    if (needsSession && request.isotope != "U" && !clientKeys.containsKey(request.token)) {
      return Reply("unauthorized", 401)
    }
    val fault = faults.poll() ?: Fault()
    val known = stored[hash]
    if (known != null) {
      return fault.reply(result(hash, "rejected", "Molecule with this hash already exists"))
    }
    fault.store?.let {
      stored[hash] = Stored(molecule, request.digest, it, fault.reason)
      if (it == "accepted" || (it == "rejected" && fault.movesHead)) accept(molecule)
    }
    val status = fault.store ?: "accepted"
    val payload = if (request.isotope == "U" && status == "accepted") {
      val metas = molecule["atoms"]!!.jsonArray[0].jsonObject["meta"]!!.jsonArray.associate { it.text("key") to it.text("value") }
      val token = "T${tokens.incrementAndGet()}"
      metas["walletPubkey"]?.let { clientKeys[token] = it }
      accessToken(token, metas["encrypt"] == "true")
    } else {
      null
    }
    return fault.reply(result(hash, status, fault.reason, payload))
  }

  private fun accept(molecule: JsonObject) {
    // As the validator: a repeated login from an AUTH wallet is unproven and does not move the head.
    val signer = molecule["atoms"]!!.jsonArray[0]
    if (head != "null" && signer.text("isotope") == "U" && signer.text("token") == "AUTH") {
      return
    }
    molecule["atoms"]!!.jsonArray.lastOrNull { it.text("isotope") == "I" }?.let {
      head = headJson(molecule.text("bundle")!!, it.text("position")!!, it.text("walletAddress")!!)
    }
  }

  private fun recover(request: Request): String {
    recoverReply?.let { return it }
    if (!knowsRecovery) {
      return """{"data":null,"errors":[{"message":"Unknown field \"RecoverMolecule\" on type \"Mutation\"."}]}"""
    }
    val hash = request.variables.text("molecularHash")!!
    val digest = Shake256.hash("knishio-recovery:v1:$hash:${request.variables.text("recoverySecret")}", 32)
    val row = stored[hash]?.takeIf { it.digest == digest } ?: return """{"data":{"RecoverMolecule":null}}"""
    if (row.status == "pending") {
      row.status = "accepted"
      accept(row.molecule)
    }
    return """{"data":{"RecoverMolecule":${verdict(hash, row)}}}"""
  }

  private fun status(request: Request): String {
    if (!knowsStatus) {
      return """{"data":null,"errors":[{"message":"Unknown field \"moleculeStatus\" on type \"Query\"."}]}"""
    }
    val hash = request.variables.text("hash")!!
    return """{"data":{"moleculeStatus":${stored[hash]?.let { verdict(hash, it) }}}}"""
  }

  private fun verdict(hash: String, row: Stored) =
    """{"molecularHash":"$hash","status":"${row.status}","reason":${row.reason?.let { "\"$it\"" }}}"""

  private fun result(hash: String, status: String, reason: String?, payload: String? = null): String = buildJsonObject {
    put("data", buildJsonObject {
      put("ProposeMolecule", buildJsonObject {
        put("molecularHash", hash)
        put("status", status)
        put("reason", reason)
        put("payload", payload)
      })
    })
  }.toString()

  private fun accessToken(token: String, encrypt: Boolean) =
    """{"token":"$token","time":2000000000,"key":"${identity.pubkey}","pubkey":"${identity.pubkey}","encrypt":$encrypt,"expiresAt":2000000000}"""

  private fun readRequest(input: InputStream): Pair<String, String>? {
    val head = StringBuilder()
    while (!head.endsWith("\r\n\r\n")) {
      val b = input.read()
      if (b < 0) return null
      head.append(b.toChar())
    }
    val length = head.lineSequence().first { it.startsWith("Content-Length:", ignoreCase = true) }.substringAfter(':').trim().toInt()
    return head.toString() to String(input.readNBytes(length))
  }

  /** Positions at which this ledger was sent two different signed molecules: a one-time key used twice. */
  fun reusedPositions(): Map<String, Set<String?>> = proposals
    .groupBy({ it.position }, { it.molecule.text("molecularHash") })
    .mapValues { it.value.toSet() }
    .filter { it.value.size > 1 }

  /** Whatever a test is about, it must not make the client use a one-time key twice. */
  override fun close() {
    server.close()
    sockets.forEach { runCatching { it.close() } }
    check(reusedPositions().isEmpty()) { "two different molecules were signed at one position: ${reusedPositions()}" }
  }

  companion object {
    fun headJson(bundle: String, position: String, address: String, token: String = "USER") =
      """{"address":"$address","bundleHash":"$bundle","tokenSlug":"$token","position":"$position","batchId":null,"characters":"BASE64","pubkey":null,"amount":"0","createdAt":"1"}"""

    fun kotlinx.serialization.json.JsonElement.text(key: String): String? =
      (this.jsonObject[key]?.takeIf { it !is JsonNull && it !is JsonObject && it !is JsonArray })?.jsonPrimitive?.contentOrNull
  }
}
