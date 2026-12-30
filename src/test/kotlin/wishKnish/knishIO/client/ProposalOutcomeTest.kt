package wishKnish.knishIO.client

import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import strikt.api.expectCatching
import strikt.api.expectThat
import strikt.api.expectThrows
import strikt.assertions.contains
import strikt.assertions.hasSize
import strikt.assertions.isA
import strikt.assertions.isEmpty
import strikt.assertions.isEqualTo
import strikt.assertions.isFailure
import strikt.assertions.isFalse
import strikt.assertions.isNotEqualTo
import strikt.assertions.isNotNull
import strikt.assertions.isTrue
import strikt.assertions.matches
import wishKnish.knishIO.client.LoopbackLedger.Companion.text
import wishKnish.knishIO.client.LoopbackLedger.Cut
import wishKnish.knishIO.client.LoopbackLedger.Fault
import wishKnish.knishIO.client.LoopbackLedger.Reply
import wishKnish.knishIO.client.data.MetaData
import wishKnish.knishIO.client.data.ProposalStatus
import wishKnish.knishIO.client.data.RecoveryHandle
import wishKnish.knishIO.client.data.json.variables.IVariable
import wishKnish.knishIO.client.data.json.variables.MoleculeMutationVariable
import wishKnish.knishIO.client.exception.HttpStatusException
import wishKnish.knishIO.client.exception.InvalidResponseException
import wishKnish.knishIO.client.exception.UnknownOutcomeException
import wishKnish.knishIO.client.httpClient.HttpClient
import wishKnish.knishIO.client.libraries.Crypto
import wishKnish.knishIO.client.mutation.Mutation
import wishKnish.knishIO.client.mutation.MutationProposeMolecule
import java.net.ConnectException
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * What the client concludes from the reply to a signed molecule, and how an unknown outcome is
 * resolved: [LoopbackLedger] decides what is stored and what the client gets to see of it.
 */
class ProposalOutcomeTest {
  // A new identity per ledger: spent positions are remembered for the whole process.
  private var secret = Crypto.generateSecret()
  private var pointer = newPointer()

  private fun newPointer() = Wallet(secret, "USER", otsVersion = 2)

  private fun newIdentity() {
    secret = Crypto.generateSecret()
    pointer = newPointer()
  }

  private fun KnishIOClient.write(value: String = "v") = createMeta("T", "1", mutableListOf(MetaData("k", value)))

  /** A client with a session (encrypted when [encrypt]) whose ContinuID head is [pointer]. */
  private fun session(encrypt: Boolean = false, block: (LoopbackLedger, KnishIOClient) -> Unit) = LoopbackLedger().use { ledger ->
    newIdentity()
    ledger.setHead(pointer)
    KnishIOClient(listOf(ledger.uri), encrypt = encrypt).use { client ->
      client.setSecret(secret)
      client.authTokenObjects[ledger.uri.toASCIIString()] = ledger.session(pointer, encrypt)
      block(ledger, client)
    }
  }

  private fun lost(store: String? = "accepted") = Fault(store) { Reply(it, cut = Cut.BEFORE_REPLY) }

  private fun unknown(operation: () -> Any): UnknownOutcomeException = expectThrows<UnknownOutcomeException> { operation() }.subject

  // --- The receipt

  @Test
  fun `the recovery digest matches the cross-SDK vector`() {
    expectThat(
      RecoveryHandle.digest(
        "0340dad0f2eg0cb28e0ae95f218ed1c21b69c00150725da778993692cfgf70aa",
        "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"
      )
    ).isEqualTo("18c0118e040558b2397ebf518dd0c7e26422e42749f9122cc01cd5dd1898edff")
  }

  @Test
  fun `every signed molecule, logins included, carries its own digest and nothing else`(): Unit = LoopbackLedger().use { ledger ->
    KnishIOClient(listOf(ledger.uri)).use { client ->
      client.requestAuthToken(secret = secret)
      client.write()
      client.write()
    }
    val digests = ledger.proposals.map { it.digest!! }
    expectThat(digests).hasSize(3)
    expectThat(digests.toSet()).hasSize(3)
    digests.forEach { expectThat(it).matches(Regex("[0-9a-f]{64}")) }
    ledger.proposals.forEach {
      expectThat(it.body.keys).isEqualTo(setOf("query", "variables", "extensions"))
      expectThat(it.molecule.toString().contains(it.digest!!)).isFalse()
      expectThat(it.query.contains("knishioRecovery")).isFalse()
    }
  }

  @Test
  fun `the handle survives JSON and does not print its secret or molecule`() = session { ledger, client ->
    ledger.faults.add(lost())
    val error = unknown { client.write() }
    val handle = error.handle
    val fragment = ledger.writes.single().molecule["atoms"].toString().substringAfter("\"otsFragment\":\"").take(40)

    expectThat(RecoveryHandle.fromJson(handle.toJson())).isEqualTo(handle)
    expectThat(handle.toJson()).contains(handle.recoverySecret).contains(fragment)
    listOf(handle.toString(), error.toString(), error.stackTraceToString()).forEach {
      expectThat(it.contains(handle.recoverySecret)).isFalse()
      expectThat(it.contains(fragment)).isFalse()
    }
    expectThat(handle.molecule).isEqualTo(ledger.writes.single().molecule)
    expectThat(ledger.writes.single().digest).isEqualTo(RecoveryHandle.digest(handle.molecularHash, handle.recoverySecret))
    expectCatching { RecoveryHandle.fromJson(handle.toJson().replace("\"molecularHash\":\"${handle.molecularHash}\",\"recoverySecret", "\"molecularHash\":\"x\",\"recoverySecret")) }.isFailure()
  }

  // --- Classification

  @TestFactory
  fun `replies that do not state the verdict leave the outcome unknown`(): List<DynamicTest> {
    val other = "f".repeat(64)
    val replies = mapOf<String, (String) -> Reply>(
      "dropped" to { Reply(it, cut = Cut.BEFORE_REPLY) },
      "truncated" to { Reply(it, cut = Cut.IN_BODY) },
      "HTTP 408" to { Reply("", 408, "Connection: close\r\n") },
      "HTTP 500 with an accepted body" to { Reply(it, 500) },
      "HTTP 502" to { Reply("<html>", 502) },
      "HTTP 503" to { Reply("{}", 503) },
      "a redirect" to { Reply("", 307, "Location: /graphql\r\n") },
      "errors without a result" to { Reply("""{"data":null,"errors":[{"message":"timed out"}]}""") },
      "no result" to { Reply("""{"data":{"ProposeMolecule":null}}""") },
      "empty body" to { Reply("") },
      "not JSON" to { Reply("ok") },
      "another hash" to { Reply(it.replace(Regex("\"molecularHash\":\"[^\"]*\""), "\"molecularHash\":\"$other\"")) },
      "no hash" to { Reply("""{"data":{"ProposeMolecule":{"status":"accepted"}}}""") },
      "no status" to { Reply(it.replace("\"accepted\"", "null")) },
      "pending" to { Reply(it.replace("\"accepted\"", "\"pending\"")) },
      "a duplicate" to { Reply(it.replace("\"accepted\"", "\"rejected\"").replace("\"reason\":null", "\"reason\":\"Molecule with this hash already exists\"")) },
      "a pruned duplicate" to { Reply(it.replace("\"accepted\"", "\"rejected\"").replace("\"reason\":null", "\"reason\":\"Molecule with this hash already exists (pruned)\"")) }
    )
    return replies.map { (case, reply) ->
      DynamicTest.dynamicTest(case) {
        session { ledger, client ->
          ledger.faults.add(Fault(reply = reply))
          val error = unknown { client.write() }

          expectThat(ledger.proposals).hasSize(1)
          expectThat(error.molecularHash).isEqualTo(ledger.writes.single().molecule.text("molecularHash"))
          expectThat(client.resolveOutcome(error.handle).status).isEqualTo(ProposalStatus.ACCEPTED)
          expectThat(ledger.proposals).hasSize(1)
        }
      }
    }
  }

  @TestFactory
  fun `a status that refuses the request before execution is an ordinary error`(): List<DynamicTest> =
    listOf(400, 401, 403, 404, 413, 429).map { status ->
      DynamicTest.dynamicTest("HTTP $status") {
        session { ledger, client ->
          ledger.faults.add(Fault(store = null) { Reply("no", status) })
          expectThrows<HttpStatusException> { client.write() }.get { this.status }.isEqualTo(status)
          // Not an unknown outcome, but the signature was sent: see SpentPositionTest.
          expectThat(ledger.proposals).hasSize(1)
        }
      }
    }

  @Test
  fun `a definitive rejection is returned with its reason`() = session { ledger, client ->
    ledger.faults.add(Fault("rejected", "policy"))
    val response = client.write()
    expectThat(response.success()).isFalse()
    expectThat(response.reason()).isEqualTo("policy")
    expectThat(client.write().success()).isTrue()
  }

  @Test
  fun `an accepted result that comes with a GraphQL error is accepted`() = session { ledger, client ->
    ledger.faults.add(Fault { Reply(it.dropLast(1) + ""","errors":[{"message":"createdAt unavailable"}]}""") })
    expectThat(client.write().success()).isTrue()
  }

  @Test
  fun `a refused connection is not an unknown outcome, through both execute overloads`() {
    val molecule = Molecule(secret, pointer, Wallet.create(secret, "USER", otsVersion = 2)).apply {
      initMeta(mutableListOf(MetaData("k", "v")), "T", "1")
      sign()
    }
    val port = java.net.ServerSocket(0).use { it.localPort }
    HttpClient(URI("http://127.0.0.1:$port/graphql")).use { http ->
      val mutation = MutationProposeMolecule(http, molecule)
      listOf({ mutation.execute(MoleculeMutationVariable(molecule)) }, { (mutation as Mutation).execute(MoleculeMutationVariable(molecule) as IVariable) }).forEach { send ->
        val error = runCatching { send() }.exceptionOrNull()!!
        expectThat(generateSequence(error) { it.cause }.last()).isA<ConnectException>()
        expectThat(generateSequence(error) { it.cause }.none { it is UnknownOutcomeException }).isTrue()
      }
    }
    LoopbackLedger().use { ledger ->
      HttpClient(ledger.uri).use { http ->
        ledger.faults.add(lost())
        unknown { (MutationProposeMolecule(http, molecule) as Mutation).execute(MoleculeMutationVariable(molecule) as IVariable) }
        expectThat(ledger.proposals.single().digest).isNotNull()
      }
    }
  }

  @Test
  fun `interrupting a dispatched write closes the connection and leaves the outcome unknown`() = session { ledger, client ->
    ledger.faults.add(Fault { Reply(it, cut = Cut.HANG) })
    var error: Throwable? = null
    val writer = thread { error = runCatching { client.write() }.exceptionOrNull() }
    while (ledger.proposals.isEmpty()) Thread.sleep(5)
    writer.interrupt()
    writer.join(10000)

    expectThat(error).isA<UnknownOutcomeException>()
    expectThat(ledger.abandoned.await(5, TimeUnit.SECONDS)).isTrue()
    expectThat(client.resolveOutcome((error as UnknownOutcomeException).handle).status).isEqualTo(ProposalStatus.ACCEPTED)
  }

  // --- Resolution and the position guard

  @Test
  fun `a lost reply is resolved and the next write continues from the new head`() = session { ledger, client ->
    ledger.faults.add(lost())
    val error = unknown { client.write() }
    expectThat(client.resolveOutcome(error.handle).status).isEqualTo(ProposalStatus.ACCEPTED)
    expectThat(client.write("next").success()).isTrue()

    expectThat(ledger.writes.map { it.position }.toSet()).hasSize(2)
    expectThat(ledger.logins).isEmpty()
  }

  @Test
  fun `while an attempt is unresolved nothing else is signed at its position`() = session { ledger, client ->
    ledger.faults.add(lost("pending"))
    val first = unknown { client.write() }
    val keys = client.remainderWallet

    val refused = unknown { client.write("different") }
    expectThat(refused.molecularHash).isEqualTo(first.molecularHash)
    unknown { client.createWallet("FOO") }
    // A pointer-signed login would use the same position.
    unknown { client.requestAuthToken(secret = secret) }
    expectThat(ledger.proposals).hasSize(1)
    expectThat(client.remainderWallet).isEqualTo(keys)

    // The validator finishes it when asked; then the head has moved and writing resumes.
    expectThat(client.resolveOutcome(first.handle).status).isEqualTo(ProposalStatus.ACCEPTED)
    expectThat(client.write("different").success()).isTrue()
    expectThat(ledger.writes.map { it.position }.toSet()).hasSize(2)
  }

  @Test
  fun `a rejection found by resolving lets the next write continue from the moved head`() = session { ledger, client ->
    ledger.faults.add(Fault("rejected", "policy") { Reply(it, cut = Cut.BEFORE_REPLY) })
    val handle = unknown { client.write() }.handle
    expectThat(client.resolveOutcome(handle)) {
      get { status }.isEqualTo(ProposalStatus.REJECTED)
      get { reason }.isEqualTo("policy")
    }
    expectThat(client.write("corrected").success()).isTrue()
    expectThat(ledger.writes.map { it.position }.toSet()).hasSize(2)
  }

  @Test
  fun `a head that moved on decides the earlier attempt without a lookup`() = session { ledger, client ->
    ledger.faults.add(lost())
    unknown { client.write() }
    expectThat(client.write("next").success()).isTrue()
    expectThat(ledger.requestsFor("RecoverMolecule")).isEmpty()
  }

  @Test
  fun `a prebuilt molecule signed at an unresolved position is not dispatched`() = session { ledger, client ->
    ledger.faults.add(lost("pending"))
    unknown { client.write() }
    val other = Molecule(secret, pointer, Wallet.create(secret, "USER", otsVersion = 2)).apply {
      initMeta(mutableListOf(MetaData("k", "other")), "T", "1")
      sign()
    }
    unknown { MutationProposeMolecule(client.client(), other).execute(MoleculeMutationVariable(other)) }
    expectThat(ledger.proposals).hasSize(1)
  }

  @Test
  fun `an older validator is asked by hash under the session, never answered by a new write`() = session { ledger, client ->
    ledger.knowsRecovery = false
    ledger.faults.add(lost())
    val handle = unknown { client.write() }.handle
    expectThat(client.resolveOutcome(handle).status).isEqualTo(ProposalStatus.ACCEPTED)
    expectThat(ledger.requestsFor("moleculeStatus")).hasSize(1)

    ledger.knowsStatus = false
    expectThat(client.resolveOutcome(handle).status).isEqualTo(ProposalStatus.UNKNOWN)

    ledger.knowsStatus = true
    client.authTokenObjects[handle.uri] = null
    ledger.requests.clear()
    expectThat(client.resolveOutcome(handle).status).isEqualTo(ProposalStatus.UNKNOWN)
    expectThat(ledger.requests.map { it.query.contains("RecoverMolecule") }).isEqualTo(listOf(true))
  }

  @Test
  fun `no receipt, a wrong secret or an answer about another molecule is not a verdict`() = session { ledger, client ->
    ledger.knowsStatus = false
    ledger.faults.add(lost(store = null))
    val handle = unknown { client.write() }.handle
    expectThat(client.resolveOutcome(handle).status).isEqualTo(ProposalStatus.UNKNOWN)
    unknown { client.write("different") }

    ledger.faults.add(lost("pending"))
    unknown { client.resubmit(handle) }
    expectThat(client.resolveOutcome(handle.copy(recoverySecret = "0".repeat(64))).status).isEqualTo(ProposalStatus.UNKNOWN)

    ledger.recoverReply = """{"data":{"RecoverMolecule":{"molecularHash":"${"f".repeat(64)}","status":"accepted","reason":null}}}"""
    expectThat(client.resolveOutcome(handle).status).isEqualTo(ProposalStatus.UNKNOWN)
    ledger.recoverReply = """{"data":{"RecoverMolecule":{"molecularHash":"${handle.molecularHash}","status":"pending","reason":"blocked"}}}"""
    expectThat(client.resolveOutcome(handle)) {
      get { status }.isEqualTo(ProposalStatus.PENDING)
      get { reason }.isEqualTo("blocked")
    }
    ledger.recoverReply = null
    expectThat(client.resolveOutcome(handle).status).isEqualTo(ProposalStatus.ACCEPTED)
  }

  @Test
  fun `a stored handle is resolved after a restart without a session or a login`() = session { ledger, client ->
    ledger.faults.add(lost("pending"))
    val json = unknown { client.write() }.handle.toJson()
    ledger.requests.clear()

    KnishIOClient(listOf(ledger.uri)).use { restarted ->
      expectThat(restarted.resolveOutcome(RecoveryHandle.fromJson(json)).status).isEqualTo(ProposalStatus.ACCEPTED)
    }
    expectThat(ledger.requests).hasSize(1)
    expectThat(ledger.requests.single().token).isEqualTo("")
  }

  @Test
  fun `the recovery secret is not sent over an unprotected connection`() = session { ledger, client ->
    ledger.faults.add(lost())
    val handle = unknown { client.write() }.handle
    // TEST-NET-1 and look-alike hosts: refused locally, so nothing is contacted.
    listOf("http://192.0.2.1/graphql", "http://127.example.invalid/graphql", "http://localhost.example.invalid/graphql").forEach {
      expectThat(client.resolveOutcome(handle.copy(uri = it))) {
        get { status }.isEqualTo(ProposalStatus.UNKNOWN)
        get { reason }.isNotNull().contains("unprotected")
      }
    }
  }

  @Test
  fun `resubmit posts the identical molecule once with the same digest`() = session { ledger, client ->
    ledger.faults.add(lost(store = null))
    val handle = unknown { client.write() }.handle
    val response = client.resubmit(RecoveryHandle.fromJson(handle.toJson()))

    expectThat(response.success()).isTrue()
    expectThat(ledger.proposals).hasSize(2)
    expectThat(ledger.proposals[1].body.toString()).isEqualTo(ledger.proposals[0].body.toString())
    // The validator holds it now: a duplicate is not a verdict.
    expectThat(unknown { client.resubmit(handle) }.handle).isEqualTo(handle)
    expectThat(client.resolveOutcome(handle).status).isEqualTo(ProposalStatus.ACCEPTED)
    expectThat(client.write("next").success()).isTrue()
  }

  @Test
  fun `an encrypted session keeps the digest, the recovery and the resubmission inside CipherHash`() = session(encrypt = true) { ledger, client ->
    ledger.faults.add(lost("pending"))
    val handle = unknown { client.write() }.handle
    unknown { client.resubmit(handle) }
    expectThat(client.resolveOutcome(handle).status).isEqualTo(ProposalStatus.ACCEPTED)
    ledger.knowsRecovery = false
    expectThat(client.resolveOutcome(handle).status).isEqualTo(ProposalStatus.ACCEPTED)

    expectThat(ledger.proposals.map { it.encrypted }).isEqualTo(listOf(true, true))
    expectThat(ledger.proposals.map { it.digest }.toSet()).isEqualTo(setOf(RecoveryHandle.digest(handle.molecularHash, handle.recoverySecret)))
    expectThat(ledger.requestsFor("RecoverMolecule").first().encrypted).isTrue()
    expectThat(ledger.requestsFor("moleculeStatus").single().encrypted).isTrue()
  }

  @Test
  fun `an accepted reply that is not encrypted leaves an encrypted write unknown`() = session(encrypt = true) { ledger, client ->
    ledger.faults.add(Fault { Reply(it, plaintext = true) })
    val error = unknown { client.write() }
    expectThat(client.resolveOutcome(error.handle).status).isEqualTo(ProposalStatus.ACCEPTED)
    expectThat(client.write("next").success()).isTrue()
    expectThat(ledger.writes.all { it.encrypted }).isTrue()
  }

  // --- Logins

  @TestFactory
  fun `a lost login is resolved before the next one, with no fallback login`(): List<DynamicTest> =
    listOf("accepted", "pending").flatMap { store ->
      listOf(false, true).map { returning ->
        DynamicTest.dynamicTest("${if (returning) "returning" else "first"} login, $store") {
          LoopbackLedger().use { ledger ->
            newIdentity()
            if (returning) ledger.setHead(pointer)
            KnishIOClient(listOf(ledger.uri)).use { client ->
              ledger.faults.add(lost(store))
              val error = unknown { client.requestAuthToken(secret = secret) }
              expectThat(ledger.proposals).hasSize(1)
              expectThat(client.getAuthToken() == null).isTrue()

              expectThat(client.resolveOutcome(error.handle).status).isEqualTo(ProposalStatus.ACCEPTED)
              expectThat(ledger.proposals).hasSize(1)

              client.requestAuthToken(secret = secret)
              expectThat(client.write().success()).isTrue()
              expectThat(ledger.proposals.map { it.position }.toSet()).hasSize(3)
              expectThat(ledger.logins[1].position).isNotEqualTo(ledger.logins[0].position)
            }
          }
        }
      }
    }

  @Test
  fun `an accepted login without a token does not start a second login`(): Unit = LoopbackLedger().use { ledger ->
    ledger.setHead(pointer)
    KnishIOClient(listOf(ledger.uri)).use { client ->
      ledger.faults.add(Fault { Reply(it.replace(Regex("\"payload\":\".*\"\\}"), "\"payload\":null}")) })
      expectThrows<InvalidResponseException> { client.requestAuthToken(secret = secret) }
    }
    expectThat(ledger.proposals).hasSize(1)
    Unit
  }
}
