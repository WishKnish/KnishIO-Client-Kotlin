@file:JvmName("Dispatch")

package wishKnish.knishIO.client.httpClient

import okhttp3.Interceptor
import okhttp3.RequestBody
import okio.BufferedSink
import wishKnish.knishIO.client.Wallet
import java.io.IOException
import java.net.URI

/** Where a request goes, and the session it goes under. */
internal class Endpoint(
  val uri: URI,
  val authToken: String,
  val wallet: Wallet?,
  val pubkey: String?,
  val encrypt: Boolean
) {
  /** Whether a request can be wrapped in the CipherHash envelope. */
  val canEncrypt: Boolean
    get() = encrypt && wallet != null && !pubkey.isNullOrEmpty()

  /** Whether a secret may travel here outside the CipherHash envelope: TLS, or this machine. */
  val isProtected: Boolean
    get() {
      val host = uri.host.orEmpty().lowercase()
      return uri.scheme?.lowercase() in setOf("https", "wss") || host == "localhost" || host == "[::1]" || loopbackIpv4.matches(host)
    }

  /** The same validator without a session. */
  fun anonymous() = Endpoint(uri, "", null, null, false)

  private companion object {
    val loopbackIpv4 = Regex("^127(\\.[0-9]{1,3}){3}$")
  }
}

/** A proposal was dispatched, or may have been, and its reply is lost or unreadable. */
internal class ReplyLostException(cause: Throwable) : Exception(cause)

/** The request failed before any byte of it was sent (DNS, connection, TLS handshake). */
internal class NotSentException(cause: IOException) : IOException(cause.message, cause)

/** The exchange failed on an open connection, so the request may have been received. */
internal class SentException(cause: IOException) : IOException(cause.message, cause)

/** A body OkHttp must not send a second time, whatever the failure or the status (408, 421, 503). */
private class OneShotBody(private val body: RequestBody) : RequestBody() {
  override fun contentType() = body.contentType()
  override fun contentLength() = body.contentLength()
  override fun writeTo(sink: BufferedSink) = body.writeTo(sink)
  override fun isOneShot() = true
}

/** Outermost interceptor of the mutation client: one dispatch, and failures sorted by whether it happened. */
internal val sendOnce = Interceptor { chain ->
  val request = chain.request()
  val once = request.newBuilder().method(request.method, request.body?.let(::OneShotBody)).build()
  try {
    chain.proceed(once)
  } catch (e: SentException) {
    throw e.cause as IOException
  } catch (e: IOException) {
    throw NotSentException(e)
  }
}

/** Innermost interceptor of the mutation client: it runs only once a connection is open. */
internal val markSent = Interceptor { chain ->
  try {
    chain.proceed(chain.request())
  } catch (e: IOException) {
    throw SentException(e)
  }
}
