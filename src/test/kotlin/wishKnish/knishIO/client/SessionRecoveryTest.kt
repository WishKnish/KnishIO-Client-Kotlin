package wishKnish.knishIO.client

import kotlinx.serialization.json.jsonArray
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import strikt.api.expectThat
import strikt.api.expectThrows
import strikt.assertions.all
import strikt.assertions.contains
import strikt.assertions.hasSize
import strikt.assertions.isEmpty
import strikt.assertions.isEqualTo
import strikt.assertions.isFalse
import strikt.assertions.isNotEqualTo
import strikt.assertions.isNotNull
import strikt.assertions.isTrue
import wishKnish.knishIO.client.LoopbackLedger.Companion.text
import wishKnish.knishIO.client.LoopbackLedger.Cut
import wishKnish.knishIO.client.LoopbackLedger.Fault
import wishKnish.knishIO.client.LoopbackLedger.Reply
import wishKnish.knishIO.client.data.MetaData
import wishKnish.knishIO.client.data.ProposalStatus
import wishKnish.knishIO.client.data.RecoveryHandle
import wishKnish.knishIO.client.data.graphql.types.AccessToken
import wishKnish.knishIO.client.data.json.variables.MoleculeMutationVariable
import wishKnish.knishIO.client.exception.HttpStatusException
import wishKnish.knishIO.client.exception.UnauthenticatedException
import wishKnish.knishIO.client.exception.UnknownOutcomeException
import wishKnish.knishIO.client.libraries.Crypto
import wishKnish.knishIO.client.mutation.MutationProposeMolecule
import java.net.URI

/** Sessions around an unknown outcome: which logins happen, from which wallet, and to whom tokens go. */
class SessionRecoveryTest {
  // A new identity per ledger: spent positions are remembered for the whole process.
  private var secret = Crypto.generateSecret()
  private var pointer = newPointer()

  private fun newPointer() = Wallet(secret, "USER", otsVersion = 2)

  private fun newIdentity() {
    secret = Crypto.generateSecret()
    pointer = newPointer()
  }

  private fun KnishIOClient.write(value: String = "v") = createMeta("T", "1", mutableListOf(MetaData("k", value)))

  private fun unknown(operation: () -> Any): UnknownOutcomeException = expectThrows<UnknownOutcomeException> { operation() }.subject

  private fun lost(store: String? = "accepted") = Fault(store) { Reply(it, cut = Cut.BEFORE_REPLY) }

  private fun LoopbackLedger.signIn(client: KnishIOClient, encrypt: Boolean = false) {
    client.setSecret(secret)
    client.authTokenObjects[uri.toASCIIString()] = session(pointer, encrypt)
  }

  private fun ledger(block: (LoopbackLedger) -> Unit) = LoopbackLedger().use {
    newIdentity()
    it.setHead(pointer)
    it.needsSession = true
    block(it)
  }

  /** The handle of a write that never reached [ledger]'s store, as JSON from an earlier process. */
  private fun strandedWrite(ledger: LoopbackLedger, encrypt: Boolean, cell: String? = null): String =
    KnishIOClient(listOf(ledger.uri), encrypt = encrypt).use { client ->
      ledger.signIn(client, encrypt)
      client.setCellSlug(cell)
      ledger.faults.add(lost(store = null))
      unknown { client.write() }.handle.toJson()
    }.also { ledger.requests.clear() }

  private fun signer(login: LoopbackLedger.Request) = login.molecule["atoms"]!!.jsonArray[0].text("token")

  // --- Resubmitting without a session

  @TestFactory
  fun `without a live session resubmit signs in from a fresh AUTH wallet, posts the same bytes and drops the session`(): List<DynamicTest> =
    listOf(false, true).flatMap { encrypt ->
      listOf("no", "an expired").map { session ->
        DynamicTest.dynamicTest("$session session, encrypt=$encrypt") {
          ledger { ledger ->
            val handle = RecoveryHandle.fromJson(strandedWrite(ledger, encrypt, "A"))
            KnishIOClient(listOf(ledger.uri), encrypt = encrypt).use { client ->
              client.setSecret(secret)
              if (session == "an expired") {
                client.authTokenObjects[handle.uri] = AuthToken.create(AccessToken("old", 1, "k", "k", encrypt, 1), pointer, encrypt)
              }
              expectThat(client.resubmit(handle).success()).isTrue()

              expectThat(ledger.proposals.map { it.isotope }).isEqualTo(listOf("U", "M"))
              val login = ledger.logins.single()
              expectThat(signer(login)).isEqualTo("AUTH")
              expectThat(login.position).isNotEqualTo(pointer.position!!)
              expectThat(login.molecule.text("cellSlug")).isEqualTo("A")
              expectThat(login.token).isEqualTo("")
              expectThat(ledger.writes.single().molecule).isEqualTo(handle.molecule)
              expectThat(ledger.writes.single().digest).isEqualTo(RecoveryHandle.digest(handle.molecularHash, handle.recoverySecret))
              expectThat(ledger.writes.single().encrypted).isEqualTo(encrypt)
              expectThat(client.cellSlug() == null).isTrue()

              // The next operation signs in from the head the write created.
              ledger.requests.clear()
              expectThat(client.write("next").success()).isTrue()
              expectThat(signer(ledger.logins.single())).isEqualTo("USER")
              expectThat(ledger.proposals.map { it.position }.toSet()).hasSize(2)
            }
          }
        }
      }
    }

  @Test
  fun `when the sign-in for a resubmission fails nothing is submitted and the position stays blocked`() = ledger { ledger ->
    val handle = RecoveryHandle.fromJson(strandedWrite(ledger, false))
    KnishIOClient(listOf(ledger.uri)).use { client ->
      expectThrows<UnauthenticatedException> { client.resubmit(handle) }
      client.setSecret(secret)
      ledger.faults.add(Fault("rejected", "no"))
      expectThrows<UnauthenticatedException> { client.resubmit(handle) }
      ledger.faults.add(Fault(store = null) { Reply("busy", 429) })
      expectThrows<HttpStatusException> { client.resubmit(handle) }
      expectThat(ledger.writes).isEmpty()
      expectThat(ledger.logins.map(::signer)).all { isEqualTo("AUTH") }

      ledger.signIn(client)
      expectThat(unknown { client.write("different") }.molecularHash).isEqualTo(handle.molecularHash)
      expectThat(ledger.writes).isEmpty()
    }
  }

  @TestFactory
  fun `after the validator refuses a forgotten session the next resubmission signs in`(): List<DynamicTest> = listOf(false, true).map { encrypt ->
    DynamicTest.dynamicTest("encrypt=$encrypt") {
      ledger { ledger ->
        KnishIOClient(listOf(ledger.uri), encrypt = encrypt).use { client ->
          ledger.signIn(client, encrypt)
          ledger.faults.add(lost(store = null))
          val handle = unknown { client.write() }.handle
          ledger.expireSessions()

          expectThrows<HttpStatusException> { client.resubmit(handle) }.get { status }.isEqualTo(401)
          expectThat(ledger.logins).isEmpty()
          expectThat(client.resubmit(handle).success()).isTrue()
          expectThat(signer(ledger.logins.single())).isEqualTo("AUTH")
          expectThat(client.write("next").success()).isTrue()
        }
      }
    }
  }

  @Test
  fun `another identity's handle is not signed in for`() = ledger { ledger ->
    val handle = RecoveryHandle.fromJson(strandedWrite(ledger, false))
    KnishIOClient(listOf(ledger.uri)).use { client ->
      client.setSecret(Crypto.generateSecret("someone-else"))
      expectThrows<UnauthenticatedException> { client.resubmit(handle) }
    }
    expectThat(ledger.requests).isEmpty()
  }

  @Test
  fun `a lost login is resubmitted without a session`() = ledger { ledger ->
    KnishIOClient(listOf(ledger.uri)).use { client ->
      ledger.faults.add(lost(store = null))
      val handle = unknown { client.requestAuthToken(secret = secret) }.handle
      ledger.signIn(client)
      expectThat(client.resubmit(handle).success()).isTrue()
      expectThat(ledger.logins.map { it.token }).isEqualTo(listOf("", ""))
      expectThat(ledger.logins[1].molecule).isEqualTo(ledger.logins[0].molecule)
    }
  }

  // --- Restored handles

  @TestFactory
  fun `a restored handle that is not settled blocks its position`(): List<DynamicTest> = mapOf<String, (LoopbackLedger, KnishIOClient, RecoveryHandle) -> Unit>(
    "resolved to unknown" to { _, client, handle -> expectThat(client.resolveOutcome(handle).status).isEqualTo(ProposalStatus.UNKNOWN) },
    "resubmitted and refused with 401" to { ledger, client, handle ->
      ledger.faults.add(Fault(store = null) { Reply("no", 401) })
      expectThrows<HttpStatusException> { client.resubmit(handle) }
    },
    "resubmitted and lost" to { ledger, client, handle ->
      ledger.faults.add(lost(store = null))
      unknown { client.resubmit(handle) }
    }
  ).map { (case, attempt) ->
    DynamicTest.dynamicTest(case) {
      ledger { ledger ->
        val handle = RecoveryHandle.fromJson(strandedWrite(ledger, false))
        asAfterARestart(pointer.bundle!!)
        KnishIOClient(listOf(ledger.uri)).use { client ->
          ledger.signIn(client)
          attempt(ledger, client, handle)
          val sent = ledger.proposals.size
          expectThat(unknown { client.write("different") }.molecularHash).isEqualTo(handle.molecularHash)
          expectThat(ledger.proposals).hasSize(sent)
        }
      }
    }
  }

  /** Empties the process-wide record of [bundle] by reflection: the SDK itself has no way to. */
  private fun asAfterARestart(bundle: String) {
    val record = Class.forName("wishKnish.knishIO.client.httpClient.SpentPositions").getDeclaredField("identities")
    record.isAccessible = true
    expectThat((record.get(null) as MutableMap<*, *>).remove(bundle)).isNotNull()
  }

  // --- Implicit logins

  @Test
  fun `while a login is unresolved no operation signs in by itself, an explicit login may`(): Unit = LoopbackLedger().use { ledger ->
    KnishIOClient(listOf(ledger.uri)).use { client ->
      ledger.faults.add(lost("pending"))
      val login = unknown { client.requestAuthToken(secret = secret) }
      ledger.requests.clear()
      listOf({ client.write() }, { client.queryBalance("USER") }, { client.queryContinuId(client.bundle()) }).forEach { operation ->
        expectThat(unknown { operation() }.molecularHash).isEqualTo(login.molecularHash)
      }
      expectThat(ledger.requests).isEmpty()

      client.requestAuthToken(secret = secret)
      expectThat(ledger.logins.single().position).isNotEqualTo(login.handle.molecule["atoms"]!!.jsonArray[0].text("position")!!)
    }
    Unit
  }

  // --- Cached heads

  @Test
  fun `a caller-built proposal makes the next write read the head again`() = ledger { ledger ->
    KnishIOClient(listOf(ledger.uri)).use { client ->
      ledger.signIn(client)
      client.createWallet("ONE")
      ledger.requests.clear()
      client.createWallet("TWO")
      expectThat(ledger.requestsFor("ContinuId")).describedAs("the client's own accepted molecule is continued without a read").isEmpty()

      listOf(false, true).forEach { viaClient ->
        val head = client.queryContinuId(client.bundle()).payload()!!
        val source = Wallet(secret, "USER", head.position, otsVersion = 2)
        val own = Molecule(secret, source, Wallet.create(secret, "USER", otsVersion = 2)).apply {
          initMeta(mutableListOf(MetaData("k", "own")), "T", "1")
          sign()
        }
        val mutation = if (viaClient) client.createMoleculeMutation(MutationProposeMolecule::class, own) else MutationProposeMolecule(client.client(), own)
        mutation.execute(MoleculeMutationVariable(own))

        val moved = Regex("\"position\":\"([0-9a-f]+)\"").find(ledger.head)!!.groupValues[1]
        expectThat(client.createWallet("THREE").success()).isTrue()
        expectThat(ledger.writes.last().position).describedAs("viaClient=$viaClient").isEqualTo(moved)
      }
      expectThat(ledger.writes.map { it.position }.toSet()).hasSize(ledger.writes.size)
    }
  }

  @Test
  fun `the cached head of one identity is not used for another`() = ledger { ledger ->
    KnishIOClient(listOf(ledger.uri)).use { client ->
      ledger.signIn(client)
      client.createWallet("ONE")
      val cached = client.remainderWallet!!.position
      client.setSecret(Crypto.generateSecret("another identity"))
      ledger.head = "null"
      expectThat(client.createMolecule().sourceWallet.position).isNotNull().isNotEqualTo(cached)
    }
  }

  // --- Several validators

  @Test
  fun `a validator without a session never sees another validator's token`() = LoopbackLedger().use { a ->
    LoopbackLedger().use { b ->
      KnishIOClient(listOf(a.uri, b.uri)).use { client ->
        client.setSecret(secret)
        client.setCellSlug("A")
        // Every request picks a validator at random; 24 queries reach both.
        repeat(24) { client.queryBalance("USER") }
        val issuedByA = a.requests.map { it.token }.filter { it.isNotEmpty() }.toSet()
        val issuedByB = b.requests.map { it.token }.filter { it.isNotEmpty() }.toSet()
        listOf(a, b).forEach { ledger ->
          val login = ledger.requests.indexOfFirst { it.query.contains("ProposeMolecule") }
          expectThat(login >= 0).isTrue()
          expectThat(ledger.requests.take(login + 1).map { it.token }).describedAs("tokens before the login").all { isEqualTo("") }
        }
        expectThat(issuedByA.size to issuedByB.size).isEqualTo(1 to 1)

        // A restored session is installed at its own validator, not at a randomly picked one.
        repeat(12) {
          val home = client.uri()
          client.setAuthToken(AuthToken.create(AccessToken("restored-$home", 2000000000, "k", "k", false, 2000000000), pointer))
          expectThat(client.uri()).isEqualTo(home)
        }
      }
    }
  }

  @Test
  fun `queries do not follow a redirect`(): Unit = LoopbackLedger().use { target ->
    ledger { ledger ->
      KnishIOClient(listOf(ledger.uri)).use { client ->
        ledger.signIn(client)
        ledger.headReply = { Reply("", 307, "Location: ${target.uri}\r\n") }
        expectThat(runCatching { client.queryContinuId(client.bundle()) }.isFailure).isTrue()
        ledger.headReply = null
        ledger.faults.add(lost())
        val handle = unknown { client.write() }.handle
        ledger.recoverRedirect = target.uri
        client.authTokenObjects[handle.uri] = null
        expectThat(client.resolveOutcome(handle).status).isEqualTo(ProposalStatus.UNKNOWN)
      }
      expectThat(target.requests).isEmpty()
    }
    Unit
  }

  // --- Refusals and verdicts

  @TestFactory
  fun `a login refused before execution is not reported as a ledger rejection`(): List<DynamicTest> =
    listOf(400, 401, 403, 404, 413, 429).map { status ->
      DynamicTest.dynamicTest("HTTP $status") {
        LoopbackLedger().use { ledger ->
          KnishIOClient(listOf(ledger.uri)).use { client ->
            val body = """{"errors":[{"message":"refused"}]}"""
            ledger.faults.add(Fault(store = null) { Reply(body, status) })
            val profile = expectThrows<HttpStatusException> { client.requestAuthToken(secret = secret) }.subject
            ledger.guestReply = Reply(body, status)
            val guest = expectThrows<HttpStatusException> { client.authorize() }.subject
            listOf(profile, guest).forEach {
              expectThat(it.status).isEqualTo(status)
              expectThat(it.message!!.contains("reject", ignoreCase = true)).isFalse()
              expectThat(it.message!!).contains("$status")
            }
          }
        }
      }
    }

  @TestFactory
  fun `a result for our hash decides although errors is present`(): List<DynamicTest> = listOf(false, true).flatMap { encrypt ->
    listOf("accepted", "rejected").map { status ->
      DynamicTest.dynamicTest("$status, encrypt=$encrypt") {
        ledger { ledger ->
          KnishIOClient(listOf(ledger.uri), encrypt = encrypt).use { client ->
            ledger.signIn(client, encrypt)
            ledger.faults.add(Fault(status, "why") { Reply(it.dropLast(1) + ""","errors":[{"message":"partial"}]}""") })
            val response = client.write()
            expectThat(response.status()).isEqualTo(status)
            expectThat(response.reason()).isEqualTo("why")
            expectThat(client.write("next").success()).isTrue()
          }
        }
      }
    }
  }
}
