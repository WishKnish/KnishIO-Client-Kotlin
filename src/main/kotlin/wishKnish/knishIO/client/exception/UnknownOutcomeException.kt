@file:JvmName("UnknownOutcomeException")

package wishKnish.knishIO.client.exception

import wishKnish.knishIO.client.data.RecoveryHandle

/**
 * A signed molecule may have reached the validator, but whether the ledger accepted it is not
 * known: the reply was lost, unreadable or did not state the verdict of this molecule. It is not a
 * rejection, so the write must not be signed again.
 *
 * Store [handle] in a protected place, then ask `KnishIOClient.resolveOutcome(handle)` for the
 * verdict, or send the identical molecule again with `KnishIOClient.resubmit(handle)`. Until the
 * attempt is resolved the client refuses, with this exception, to sign another molecule at the
 * same position. The message never contains the recovery secret or the signed molecule.
 */
class UnknownOutcomeException : BaseException {
  /** What resolves or resubmits the attempt. It holds a secret: do not log its JSON form. */
  override val handle: RecoveryHandle

  constructor(handle: RecoveryHandle, message: String) : super(message) {
    this.handle = handle
  }

  constructor(handle: RecoveryHandle, message: String, cause: Throwable) : super(message, cause) {
    this.handle = handle
  }

  /** The hash of the signed molecule, computed locally. */
  val molecularHash: String
    get() = handle.molecularHash
}
