@file:JvmName("UnsentMoleculeException")

package wishKnish.knishIO.client.exception

import wishKnish.knishIO.client.data.RecoveryHandle
import java.util.concurrent.ExecutionException

/**
 * A molecule was signed, and nothing of it was sent: [cause] is the reason, for example a
 * `ConnectException`, an unknown host, a TLS failure or an encryption error.
 *
 * Its one-time key is spent all the same. When the reason is gone, `KnishIOClient.resubmit(handle)`
 * sends the identical molecule; until then the client refuses to sign another one at its position.
 *
 * @property handle the signed molecule. It holds a secret: do not log its JSON form.
 */
class UnsentMoleculeException(
  val handle: RecoveryHandle,
  cause: Throwable
) : ExecutionException("Molecule ${handle.molecularHash} was signed but not sent: $cause", cause)
