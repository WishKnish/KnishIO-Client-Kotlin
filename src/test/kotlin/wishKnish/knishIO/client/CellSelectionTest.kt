package wishKnish.knishIO.client

import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import strikt.api.expectThat
import strikt.api.expectThrows
import strikt.assertions.containsExactly
import strikt.assertions.isEqualTo
import strikt.assertions.isNotEqualTo
import strikt.assertions.isNull
import wishKnish.knishIO.client.LoopbackLedger.Companion.text
import wishKnish.knishIO.client.LoopbackLedger.Fault
import wishKnish.knishIO.client.data.MetaData
import wishKnish.knishIO.client.exception.UnauthenticatedException
import wishKnish.knishIO.client.libraries.Crypto

/** The cell given to a login, or the current one, is the cell of the login and of the writes after it. */
class CellSelectionTest {
  // A new identity per ledger: spent positions are remembered for the whole process.
  private var secret = Crypto.generateSecret()

  private fun KnishIOClient.write() = createMeta("T", "1", mutableListOf(MetaData("k", "v")))

  private fun session(block: (LoopbackLedger, KnishIOClient) -> Unit) = LoopbackLedger().use { ledger ->
    KnishIOClient(listOf(ledger.uri)).use { block(ledger, it) }
  }

  private fun cells(requests: List<LoopbackLedger.Request>) = requests.map { it.molecule.text("cellSlug") }

  @Test
  fun `a profile login's cell applies to the login and the next write, then changes with the next login`() = session { ledger, client ->
    client.requestAuthToken(secret = secret, cellSlug = "A")
    client.write()
    client.requestAuthToken(secret = secret, cellSlug = "B")
    client.write()

    expectThat(cells(ledger.logins)).containsExactly("A", "B")
    expectThat(cells(ledger.writes)).containsExactly("A", "B")
    expectThat(ledger.writes[1].token).isEqualTo(client.getAuthToken()!!.getToken())
    expectThat(ledger.writes[1].token).isNotEqualTo(ledger.writes[0].token)
    // The login to B does not present A's session.
    expectThat(ledger.logins[1].token).isEqualTo("")
  }

  @Test
  fun `an omitted cell keeps the current one`() = session { ledger, client ->
    client.requestAuthToken(secret = secret, cellSlug = "A")
    client.requestAuthToken(secret = secret)
    client.authorize(secret)
    client.write()

    expectThat(cells(ledger.logins)).containsExactly("A", "A", "A")
    expectThat(cells(ledger.writes)).containsExactly("A")
  }

  @Test
  fun `a direct authorize applies its cell`() = session { ledger, client ->
    client.authorize(secret, "A")
    client.write()

    expectThat(cells(ledger.proposals)).containsExactly("A", "A")
  }

  @Test
  fun `the automatic login uses the current cell`() = session { ledger, client ->
    client.setSecret(secret)
    client.setCellSlug("A")
    client.write()

    expectThat(cells(ledger.logins)).containsExactly("A")
    expectThat(cells(ledger.writes)).containsExactly("A")
  }

  @Test
  fun `after a failed login to another cell no write uses the old cell's session`() = session { ledger, client ->
    client.requestAuthToken(secret = secret, cellSlug = "A")
    val sessionA = client.getAuthToken()!!.getToken()
    repeat(2) { ledger.faults.add(Fault("rejected", "no access")) }

    expectThrows<UnauthenticatedException> { client.requestAuthToken(secret = secret, cellSlug = "B") }
    expectThat(client.getAuthToken()).isNull()
    ledger.requests.clear()
    client.write()

    expectThat(cells(ledger.logins)).containsExactly("B")
    expectThat(cells(ledger.writes)).containsExactly("B")
    expectThat(ledger.requests.map { it.token }.filter { it == sessionA }).isEqualTo(emptyList())
  }

  @Test
  fun `a guest login sends its cell and an omitted one keeps it`() = session { ledger, client ->
    client.authorize(cellSlug = "A")
    client.authorize()
    client.authorize(cellSlug = "B")

    expectThat(ledger.requestsFor("AccessToken").map { it.variables["cellSlug"]?.jsonPrimitive?.contentOrNull }).containsExactly("A", "A", "B")
    expectThat(client.cellSlug()).isEqualTo("B")
  }
}
