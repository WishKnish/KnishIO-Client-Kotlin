package wishKnish.knishIO.client

import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import wishKnish.knishIO.client.libraries.CheckMolecule
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Records every one-time signature the SDK computes while it is open, sent or not, and fails on
 * close when two different molecules were signed at one position. [Molecule.sign] checks the hash
 * and then derives the one-time key, on one thread: the two calls give the hash and the position.
 */
class SignatureRecorder : AutoCloseable {
  data class Signature(val position: String, val molecularHash: String)

  val signatures = CopyOnWriteArrayList<Signature>()
  private val hash = ThreadLocal<String?>()

  /** Runs in [Molecule.sign] after the molecule is complete and before the client's guard. */
  @Volatile var beforeGuard: (() -> Unit)? = null

  init {
    mockkObject(CheckMolecule, Wallet)
    every { CheckMolecule.isSignableHash(any()) } answers {
      hash.set(firstArg())
      if (signing()) beforeGuard?.invoke()
      callOriginal()
    }
    every { Wallet.generatePrivateKey(any(), any(), any(), any()) } answers {
      if (signing()) {
        signatures.add(Signature(thirdArg(), hash.get()!!))
      }
      callOriginal()
    }
  }

  private fun signing() =
    Throwable().stackTrace.any { it.className == Molecule::class.java.name && it.methodName.startsWith("sign") }

  fun reused(): Map<String, Set<String>> = signatures
    .groupBy({ it.position }, { it.molecularHash })
    .mapValues { it.value.toSet() }
    .filter { it.value.size > 1 }

  override fun close() {
    unmockkObject(CheckMolecule, Wallet)
    check(reused().isEmpty()) { "one-time key used for two molecules: ${reused()}" }
  }
}
