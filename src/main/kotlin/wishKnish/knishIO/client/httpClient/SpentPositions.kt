@file:JvmName("SpentPositions")

package wishKnish.knishIO.client.httpClient

import wishKnish.knishIO.client.Molecule
import wishKnish.knishIO.client.Wallet
import wishKnish.knishIO.client.data.RecoveryHandle
import wishKnish.knishIO.client.exception.InvalidResponseException
import wishKnish.knishIO.client.exception.UnknownOutcomeException
import java.util.concurrent.ConcurrentHashMap

/**
 * The signing positions used by the clients of this process, per signing identity (bundle hash). A
 * signature spends its one-time key, so the position belongs to that molecule as long as the process
 * lives, whether it was sent or not and whatever the answer was: a second signature there would
 * expose the key. Signing goes on when the ledger reports a head that was not used yet.
 *
 * Other processes, and this one after a restart, know only the handles a caller hands back.
 */
internal object SpentPositions {
  /** What is known of a molecule; [text] completes "molecule <hash> ...". */
  enum class Fate(val text: String) {
    SIGNED("was signed but not sent; resubmit it"),
    UNKNOWN("has an unknown outcome; resolve it"),
    REFUSED("was refused by the validator before execution; resubmit it"),
    REJECTED(
      "was rejected by the ledger, and the validator still reports its position as the head. If the reason was " +
        "temporary (a validator that is catching up, a storage stop, an inactive cell), resubmit the molecule; " +
        "otherwise this process cannot use the position again"
    ),
    ACCEPTED("was accepted")
  }

  /** The [handle] holds a whole molecule; it is dropped once it can no longer be of use. */
  private class Attempt(
    val molecularHash: String,
    val fate: Fate,
    val handle: RecoveryHandle?
  )

  /** Everything about one identity happens under the lock of its instance. */
  private class Identity {
    val attempts = HashMap<String, Attempt>()
    val rejected = ArrayDeque<String>()
  }

  /** Rejected molecules per identity whose handle is kept for the guard's error; positions stay. */
  private const val REJECTED_HANDLES = 8

  private val identities = ConcurrentHashMap<String, Identity>()

  private inline fun <T> locked(
    bundle: String?,
    action: Identity.() -> T
  ): T {
    val identity = identities.getOrPut(bundle.orEmpty().lowercase()) { Identity() }
    return synchronized(identity) { identity.action() }
  }

  /** One one-time key, one entry: positions are told apart by the number the key derivation uses, not by their text. */
  private fun key(position: String): String = Wallet.positionNumber(position).toString(16)

  /**
   * Runs [sign], the signing of [molecule], and reserves its position with it, as one step: of two
   * threads or clients that sign different molecules at one position, the second is refused before
   * it signs.
   *
   * @throws UnknownOutcomeException when another molecule holds the position; nothing is signed then.
   */
  fun signing(
    molecule: Molecule,
    uri: String,
    sign: () -> String?
  ): String? = locked(molecule.bundle) {
    val hash = molecule.molecularHash !!
    val position = molecule.atoms.first().position
    requireFree(position, hash)
    val lastPosition = sign()
    if (key(position) !in attempts) {
      val handle = RecoveryHandle(hash, RecoveryHandle.generateSecret(), uri, molecule.cellSlug, HttpClient.moleculeInput(molecule))
      attempts[key(position)] = Attempt(hash, Fate.SIGNED, handle)
    }
    lastPosition
  }

  /**
   * Takes note that the molecule of [handle] is being sent. [Fate.UNKNOWN] until there is an answer.
   *
   * @return what was known of it before: null for a molecule no client signed or sent yet.
   * @throws UnknownOutcomeException when another molecule holds the position.
   */
  fun dispatching(handle: RecoveryHandle): Fate? = locked(handle.bundle) {
    val position = handle.signingPosition ?: return null
    requireFree(position, handle.molecularHash)
    val before = attempts[key(position)]?.fate
    if (before == null || before == Fate.SIGNED) {
      attempts[key(position)] = Attempt(handle.molecularHash, Fate.UNKNOWN, handle)
    }
    before
  }

  /** Reserves the position of [handle], restored from elsewhere, unless another molecule holds it. */
  fun adopt(handle: RecoveryHandle) {
    val position = handle.signingPosition ?: return
    locked(handle.bundle) { attempts.putIfAbsent(key(position), Attempt(handle.molecularHash, Fate.UNKNOWN, handle)) }
  }

  /** Records what became of the molecule of [handle], if it holds its position. Accepted is final. */
  fun settle(
    handle: RecoveryHandle,
    fate: Fate
  ): Unit = locked(handle.bundle) {
    val position = key(handle.signingPosition ?: return)
    val current = attempts[position]
    if (current?.molecularHash != handle.molecularHash || current.fate == Fate.ACCEPTED) {
      return
    }
    attempts[position] = Attempt(handle.molecularHash, fate, handle.takeIf { fate != Fate.ACCEPTED })
    rejected.remove(position)
    if (fate == Fate.REJECTED) {
      rejected.addLast(position)
      if (rejected.size > REJECTED_HANDLES) {
        val oldest = rejected.removeFirst()
        attempts[oldest] = Attempt(attempts.getValue(oldest).molecularHash, Fate.REJECTED, null)
      }
    }
  }

  /** Refuses a login the caller did not ask for while the outcome of a login of [bundle] is unknown. */
  fun requireNoLogin(bundle: String): Unit = locked(bundle) {
    val login = attempts.values.firstOrNull { it.fate == Fate.UNKNOWN && it.handle?.isLogin == true }?.handle ?: return
    throw UnknownOutcomeException(
      login,
      "The outcome of login ${login.molecularHash} is unknown; resolve it before signing in again"
    )
  }

  /** The handle of the molecule [molecularHash] of [bundle], when it is still of use. */
  fun handleOf(
    bundle: String?,
    molecularHash: String?
  ): RecoveryHandle? = locked(bundle) { attempts.values.firstOrNull { it.molecularHash == molecularHash }?.handle }

  /** Refuses [position] when a molecule of [bundle] other than [molecularHash] was signed there. */
  fun requireFree(
    bundle: String?,
    position: String?,
    molecularHash: String? = null
  ) {
    if (position != null) {
      locked(bundle) { requireFree(position, molecularHash) }
    }
  }

  private fun Identity.requireFree(
    position: String,
    molecularHash: String?
  ) {
    val earlier = attempts[key(position)] ?: return
    if (earlier.molecularHash == molecularHash) {
      return
    }
    val message = "Refusing to sign a second molecule at one position: molecule ${earlier.molecularHash} ${earlier.fate.text}"
    // Decided long ago: there is nothing to recover, the validator reports an old position.
    earlier.handle ?: throw InvalidResponseException("$message. The validator that reports the position may be behind.")
    throw UnknownOutcomeException(earlier.handle, message)
  }
}
