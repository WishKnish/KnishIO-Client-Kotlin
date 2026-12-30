@file:JvmName("HttpStatusException")

package wishKnish.knishIO.client.exception

import wishKnish.knishIO.client.data.RecoveryHandle

/**
 * The validator answered a ContinuID head read or a molecule proposal with an HTTP status other
 * than 2xx. For a proposal it is thrown only for a status that refuses the request before it is
 * executed (400, 401, 403, 404, 413, 429); any other status raises [UnknownOutcomeException].
 *
 * @property status the HTTP status
 * @property handle the refused molecule, null when no signed molecule was refused. Its signature was
 *   sent, so its one-time key is spent: send the identical molecule again with
 *   `KnishIOClient.resubmit(handle)`. The client refuses to sign another molecule at that position.
 *   The handle holds a secret: do not log its JSON form.
 */
class HttpStatusException @JvmOverloads constructor(
  @JvmField val status: Int,
  message: String = "The validator answered with HTTP status $status.",
  override val handle: RecoveryHandle? = null
) : BaseException(message)
