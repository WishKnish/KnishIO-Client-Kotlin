package wishKnish.knishIO.client

import strikt.api.expectThat
import strikt.assertions.isEqualTo
import strikt.assertions.isNotNull
import strikt.assertions.isTrue
import strikt.assertions.matches
import wishKnish.knishIO.client.response.ResponseBalance

private val hex64 = Regex("[0-9a-f]{64}")

/**
 * The encrypted and the plaintext reply of one session both succeeded and hold the same real USER
 * wallet of [bundle]. Two empty or two failed replies are equal too, and must not pass.
 */
internal fun expectSameUserWallet(encrypted: ResponseBalance, plaintext: ResponseBalance, bundle: String) {
  expectThat(encrypted.success()).describedAs("encrypted reply succeeded").isTrue()
  expectThat(plaintext.success()).describedAs("plaintext reply succeeded").isTrue()
  val viaCipherHash = encrypted.payload()
  val viaPlaintext = plaintext.payload()
  expectThat(viaCipherHash).describedAs("encrypted wallet").isNotNull()
  expectThat(viaPlaintext).describedAs("plaintext wallet").isNotNull()

  expectThat(viaCipherHash!!) {
    get { address }.isNotNull().matches(hex64)
    get { position }.isNotNull().matches(hex64)
    get { token }.isEqualTo("USER")
    get { this.bundle }.isEqualTo(bundle)
    get { address }.isEqualTo(viaPlaintext!!.address)
    get { position }.isEqualTo(viaPlaintext.position)
    get { pubkey }.isEqualTo(viaPlaintext.pubkey)
    get { token }.isEqualTo(viaPlaintext.token)
    get { this.bundle }.isEqualTo(viaPlaintext.bundle)
    get { balance }.isEqualTo(viaPlaintext.balance)
  }
}
