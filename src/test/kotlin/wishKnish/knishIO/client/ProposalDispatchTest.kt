package wishKnish.knishIO.client

import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import strikt.api.expectThat
import strikt.assertions.hasSize
import strikt.assertions.isEqualTo
import strikt.assertions.isTrue
import wishKnish.knishIO.client.LoopbackLedger.Cut
import wishKnish.knishIO.client.LoopbackLedger.Fault
import wishKnish.knishIO.client.LoopbackLedger.Reply
import wishKnish.knishIO.client.data.MetaData
import wishKnish.knishIO.client.libraries.Crypto

/** Whatever happens after a signed molecule is posted, the transport posts it once. */
class ProposalDispatchTest {
  // A new identity per ledger: spent positions are remembered for the whole process.
  private var secret = Crypto.generateSecret()

  @TestFactory
  fun `one POST per signed molecule`(): List<DynamicTest> {
    val replies = mapOf<String, (String) -> Reply>(
      "dropped" to { Reply(it, cut = Cut.BEFORE_REPLY) },
      "truncated" to { Reply(it, cut = Cut.IN_BODY) },
      "503 that asks for an immediate retry" to { Reply("busy", 503, "Retry-After: 0\r\n") },
      "408" to { Reply("", 408, "Connection: close\r\n") },
      "421" to { Reply("", 421) },
      "307" to { Reply("", 307, "Location: /graphql\r\n") },
      "308" to { Reply("", 308, "Location: /graphql\r\n") }
    )
    return replies.flatMap { (case, reply) ->
      listOf(true, false).map { reused ->
        DynamicTest.dynamicTest("$case on a ${if (reused) "reused" else "new"} connection") {
          LoopbackLedger().use { ledger ->
            val wallet = Wallet(secret, "USER", otsVersion = 2)
            ledger.setHead(wallet)
            if (!reused) ledger.headReply = { Reply(it, headers = "Connection: close\r\n") }
            KnishIOClient(listOf(ledger.uri)).use { client ->
              client.setSecret(secret)
              client.authTokenObjects[ledger.uri.toASCIIString()] = ledger.session(wallet)
              ledger.faults.add(Fault(reply = reply))

              val failed = runCatching { client.createMeta("T", "1", mutableListOf(MetaData("k", "v"))) }.isFailure
              expectThat(failed).isTrue()
              expectThat(ledger.proposals).hasSize(1)
              val headRead = ledger.requestsFor("ContinuId").last()
              expectThat(ledger.proposals.single().connection == headRead.connection).isEqualTo(reused)
            }
          }
        }
      }
    }
  }
}
