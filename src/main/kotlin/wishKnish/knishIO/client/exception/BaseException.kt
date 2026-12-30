@file:JvmName("BaseException")

package wishKnish.knishIO.client.exception

import wishKnish.knishIO.client.data.RecoveryHandle

open class BaseException : RuntimeException {
  internal var attached: RecoveryHandle? = null

  /**
   * The molecule the failed operation had already signed, or null when it signed none. Its one-time
   * key is spent, so the client signs nothing else at that position: `KnishIOClient.resubmit(handle)`
   * sends the identical molecule. The handle holds a secret: do not log its JSON form.
   */
  open val handle: RecoveryHandle?
    get() = attached

  constructor() : super()
  constructor(message: String) : super(message)
  constructor(
    message: String,
    cause: Throwable
  ) : super(message, cause)

  constructor(cause: Throwable) : super(cause)
}
