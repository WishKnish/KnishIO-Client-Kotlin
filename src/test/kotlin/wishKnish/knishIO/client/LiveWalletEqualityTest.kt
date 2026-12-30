package wishKnish.knishIO.client

import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import strikt.api.expectCatching
import strikt.assertions.isA
import strikt.assertions.isFailure
import wishKnish.knishIO.client.httpClient.HttpClient
import wishKnish.knishIO.client.query.QueryBalance
import wishKnish.knishIO.client.response.ResponseBalance
import java.net.URI

/** The live CipherHash comparison must fail on replies that are equal only because both are empty. */
class LiveWalletEqualityTest {
  private val bundle = "b".repeat(64)
  private val address = "a".repeat(64)
  private val position = "c".repeat(64)

  private fun reply(json: String) = ResponseBalance(QueryBalance(HttpClient(URI("http://127.0.0.1:1/graphql"))), json)

  private fun wallet(address: String? = this.address, position: String? = this.position, bundle: String = this.bundle, token: String = "USER"): String {
    val quoted = { value: String? -> value?.let { "\"$it\"" } }
    return """{"data":{"Balance":{"address":${quoted(address)},"bundleHash":"$bundle","tokenSlug":"$token","position":${quoted(position)},"pubkey":"k","amount":"0"}}}"""
  }

  @Test
  fun `the same real wallet passes`() = expectSameUserWallet(reply(wallet()), reply(wallet()), bundle)

  @TestFactory
  fun `empty, invalid or different replies fail`(): List<DynamicTest> = mapOf(
    "both empty" to (reply("""{"data":{"Balance":null}}""") to reply("""{"data":{"Balance":null}}""")),
    "both refused" to (reply("""{"data":null,"errors":[{"message":"no"}]}""") to reply("""{"data":null,"errors":[{"message":"no"}]}""")),
    "encrypted empty" to (reply("""{"data":{"Balance":null}}""") to reply(wallet())),
    "plaintext empty" to (reply(wallet()) to reply("""{"data":{"Balance":null}}""")),
    "no address" to (reply(wallet(address = null)) to reply(wallet(address = null))),
    "a short address" to (reply(wallet(address = "a")) to reply(wallet(address = "a"))),
    "no position" to (reply(wallet(position = null)) to reply(wallet(position = null))),
    "another token" to (reply(wallet(token = "FOO")) to reply(wallet(token = "FOO"))),
    "another bundle" to (reply(wallet(bundle = "d".repeat(64))) to reply(wallet(bundle = "d".repeat(64)))),
    "different addresses" to (reply(wallet()) to reply(wallet(address = "e".repeat(64))))
  ).map { (case, replies) ->
    DynamicTest.dynamicTest(case) {
      expectCatching { expectSameUserWallet(replies.first, replies.second, bundle) }.isFailure().isA<AssertionError>()
    }
  }
}
