# Changelog

All notable changes to the KnishIO Client Kotlin SDK will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).
Releases are published to Maven Central (`io.knish:knishio-client-kotlin`) from a
`v`-prefixed git tag — this repo is the one exception to the ecosystem's bare-tag
convention, because its publish job triggers on `refs/tags/v*`.
Conventions for tags, commits, and these entries: `docs/SDK-RELEASE-CONVENTIONS.md`
in the KnishIOClientSDK monorepo.

Entries above `0.8.0` were backfilled on 2026-07-27 from the repository's own tag
and commit history rather than written at release time; where the history does
not substantiate a detail, the entry says so instead of guessing.

## [Unreleased]

### Added

- Validator key pin: the last constructor parameter `validatorKeyFingerprint` of `KnishIOClient`
  and `HttpClient` (64 hex characters, the lowercase hex SHA-256 of the validator's raw ML-KEM
  public key, as the validator computes its `kem_fingerprint`). With a pin set,
  `HttpClient.setAuthData` throws `CodeException` for a key that is empty, not strict base64 or of
  another fingerprint, before anything is stored, and `KnishIOClient.setAuthToken` keeps no refused
  token. Without it, any key is accepted as before.
- A lost reply to a write is reported as what it is. When a signed molecule was sent and the reply
  is dropped, timed out, unreadable, an HTTP 408 or 5xx, or does not state this molecule's verdict,
  every ledger operation and login throws `UnknownOutcomeException` with the local `molecularHash`
  and a `RecoveryHandle` (`toJson()` / `fromJson()` keep it across restarts; it holds a secret, so
  store it protected). `KnishIOClient.resolveOutcome(handle)` asks the validator and returns a
  `ProposalOutcome` (`ACCEPTED`, `REJECTED`, `PENDING` or `UNKNOWN`), also without a session;
  `KnishIOClient.resubmit(handle)` sends the identical molecule once more. `resolveOutcome` never
  signs or logs in. `resubmit` of a write without a live session first logs in from a new `AUTH`
  wallet and drops that session afterwards; if the login fails, the write is not sent. While the
  outcome of a login is unknown, no operation logs in by itself. Recovery without a session needs a
  validator that has `RecoverMolecule`; older ones answer by hash when they have `moleculeStatus`, otherwise `UNKNOWN`.
- `HttpStatusException`: a write or login the validator refused with HTTP 400, 401, 403, 404, 413 or
  429, or a guest login or `queryContinuId` answered with a status other than 2xx. For a refused
  write or login, `handle` is its `RecoveryHandle`: call `resubmit(handle)` to send the identical
  molecule again. After a 401 the client also drops the ended session, so the next call logs in.
- One signature per position, within one process. Once a client has signed a molecule, no client of
  the same process signs another one for that identity at its position, whatever happened next:
  accepted, rejected, refused with an HTTP status, unknown, or not sent. This holds across threads,
  clients, validators, cells and logouts, and for molecules the caller built and the SDK signs. The
  second operation throws `UnknownOutcomeException` with the earlier molecule's handle, or
  `InvalidResponseException` when that molecule was decided and a validator reports an old position.
  After a rejection the next write reads the ContinuID head and signs there if it moved. Not covered:
  other processes, the time before a restart (hand the stored handle back), and molecules signed
  outside a client until they are submitted.
- `ResponseProposeMolecule.handle`: the rejected molecule. If the reason was temporary (a validator
  that is catching up, a storage stop, an inactive cell), `resubmit(handle)` sends it again.
- `UnsentMoleculeException`: a signed write or login could not be sent (connection refused, DNS, TLS,
  encryption). It is an `ExecutionException` with the same cause as before, plus the `handle` for
  `resubmit`. Every other SDK exception has `handle` too: null, or the molecule already signed.
- Invalid input to an operation (amounts, metas, policies, the wrong signing token) is refused before
  signing, with the same exceptions as before, so it does not use up a position.

### Changed

- Mutations are sent once: no repeat after a connection failure, a 408 or a 503 with
  `Retry-After: 0`, and no redirect is followed. Queries still recover from a stale connection.
- `ResponseRequestAuthorization.success()` requires the ledger's `accepted` status as well as a
  token. A login the ledger accepted without returning a token throws `InvalidResponseException`
  and is no longer followed by a second login.

### Fixed

- With several validators, a session token is sent only to the validator that issued it. The previous
  validator's token went along with the head read and the login at the next one, and `setAuthToken`
  could install a token at a randomly picked validator.
- After a proposal the caller built, or a change of identity, the next write reads the ContinuID head
  again. It could sign from the remainder of an earlier molecule.
- Nothing is signed after a failed ContinuID head read. An error reply, a non-2xx status, a missing
  field or a malformed head was taken for "no head", so the client signed from a fresh position (or
  logged in from an `AUTH` wallet). Every write, and login, now throws `InvalidResponseException`
  before signing; only the validator's explicit null means a new identity. A head that this secret
  does not derive throws the same exception (`sourceWallet()` threw `IllegalStateException`, login
  fell back to an `AUTH` wallet).
- `requestAuthToken` and `authorize` apply `cellSlug` to a login with a secret and to the writes
  after it; before, only guest logins did. Omitting it keeps the current cell, also for guests.
  Changing the cell drops the sessions of the previous one, even when the login then fails.
- Guest logins send their cell, public key and `encrypt` flag, and read the token from the reply.
  The variables were left out of the request, and the reply's token was not found.

## [1.8.0] — 2026-12-07

### Added

- ML-DSA-87 (FIPS 204) on the BouncyCastle 1.87 lightweight API, as a library-level primitive
  (not a ledger signature scheme): `libraries.MlDsa87` with `publicKeyFromSeed`, `sign` (hedged),
  `signDeterministic` (FIPS 204 deterministic variant, rnd = 32 zero bytes) and `verify`, all pure
  ML-DSA-87 with an optional context string of up to `CONTEXT_MAX_BYTES` = 255 bytes (longer:
  `IllegalArgumentException` when signing, `false` when verifying); the private key is the 32-byte
  seed. `Wallet.mldsaPublicKey()` / `Wallet.signMlDsa()` (experimental, hedged, empty context)
  derive the seed as `generateSecret("KnishIO-ML-DSA-87|" + key, 64)` on every call; nothing is
  stored on the wallet. Checked against the shared `mldsa-vectors.json` 1.1.0, including context
  cases and NIST ACVP keyGen/sigVer samples (`MlDsaVectorsTest`). Command-line helper for the
  cross-SDK matrix: `wishKnish.knishIO.client.libraries.MlDsaCliKt` in the shadow jar.

### Changed

- **Toolchain and dependency currency**: BouncyCastle 1.86 → 1.87 (core and Android),
  kotlinx-serialization-json 1.12.0 → 1.13.0, GraalVM polyglot 25.5.5.0.3 → 25.6.5.1,
  graphql-java 26.1 → 26.2, MockK 1.14.11 → 1.14.12, CycloneDX 3.5.1 → 3.6.1, Gradle wrapper
  9.8.2 → 9.9.2, Android Gradle Plugin 9.5.1 → 9.5.3.

## [1.7.0] — 2026-11-17

### Upgrade notes

- `queryMeta` now defaults to `latest = true` and returns only the newest value per key, as JS
  `queryMeta` does; pass `latest = false` for every value (see Fixed).
- A hybrid envelope without a `version` is treated as post-quantum and is never decrypted
  classically (see Security).
- `KeyValueInt.value` (MetaType `instanceCount` entries) is now an `Int?`, the type the validator
  sends; it was a `String?` (see Fixed).
- Decoding a `Balance`, wallet-list or batch reply throws `SerializationException` when a token
  unit's `metas` string is text the kotlinx JSON parser rejects (for example `{bad` or `{}x`), as
  JS `JSON.parse` throws; such metas read as `{}` before (see Fixed).

### Removed

- `NobleMLKEMBridge.generateSeed`. It always threw (the bundled `generateSecret` finds no SHAKE256
  implementation) and had no caller; seeds come from `Crypto.generateSecret`. The bundle's unused
  `NobleMLKEM.generateSecret` member (`noble-ml-kem-bundle.js`) is removed with it.

### Fixed

- `TokenUnitMetasSerializer` no longer turns unit `metas` the kotlinx JSON parser rejects into
  `{}`: the `SerializationException` propagates out of the reply decoding, as JS
  `TokenUnit.createFromGraphQL` throws (by code reading, nothing on the path from `queryBalance`,
  `queryWallets`, `queryShadowWallets` or `claimShadowWallet` catches it). Metas that parse to a
  value other than an object still read as `{}`, and literals the parser accepts leniently
  (`nullx`, `NaN`, `Infinity`) still read as `{}` where JS throws.

- **Signed bytes:** a token unit's `metas` are signed in `JSON.stringify` key order, as JS signs
  them: array-index keys ascending first, then the other keys in document order, recursively. The
  validator serves `metas` with keys sorted bytewise, and Kotlin signed that order, so
  `{"a":2,"10":1}` went out where JS sends `{"10":1,"a":2}`. `TokenUnit.toTriple` and the unit's
  serialized `metas` use `RuleMeta.jsOrdered`; units with `{}` metas sign the same bytes as before.
  `RuleMeta`'s array-index check no longer throws `NumberFormatException` on a digit key longer
  than 19 digits (such a key is an ordinary name in JS). Number text stays kotlinx's (`1.0` where
  JS writes `1`).

- `queryMeta` works against the Rust validator. Four defects stopped it:
  - the reply's `MetaType` list was dropped: the response `Data` property was named `metaTypes`,
    so decoding ignored the `MetaType` key and `Response.data()` threw "Response does not match
    the key". The property is now `MetaType`, as `Balance` and `Wallet` are named after their
    reply keys;
  - `MetaTypeVariable.latest` was omitted when null, and the validator's `metas(latest:)` takes a
    non-null Boolean ("Expected input type \"Boolean\", found null"). `latest` is now a `Boolean`
    that is always sent, `latest == true` as JS sends `latest === true`;
  - `Errors.path` was a `List<String>`, so an error whose path holds an index
    (`["MetaType",0,"instances"]`) failed to decode and hid the server's message. It is now a
    `List<JsonPrimitive>`;
  - `KeyValueInt.value` (the `instanceCount` entries) was a `String?`, and the validator sends an
    integer, so every reply that carried a count failed to decode. It is now an `Int?`.
- `ResponseMetaType.payload()` returns `null` for an empty `MetaType` list, as JS does; it threw
  `NoSuchElementException`.

### Security

- A hybrid envelope without a `version` is no longer decrypted classically. Missing `version`
  selected NaCl in `HybridCrypto.decryptMessage`, and `Wallet.decryptStringHybrid` decrypted any
  envelope labelled `NaCl-Box` whatever its version. A missing `version` now selects
  post-quantum (as JS, which decrypts every message with ML-KEM), a non-numeric one throws
  `IllegalArgumentException`, and the `NaCl-Box` route requires `version` `"1"`. Every envelope
  the Kotlin SDK writes carries a version, so none of them changes.

## [1.6.1] — 2026-11-13

### Upgrade notes

- `requestTokens(token, to: String, ...)` now requires `to`; omit `to` entirely to request tokens
  for your own bundle (see Fixed).
- `decryptStringHybrid` no longer retries a failed envelope classically, and a wallet in
  `POST_QUANTUM_ONLY` mode refuses classical envelopes (see Security).
- `queryShadowWallets` returns only shadow wallets, and `Molecule()` without arguments no longer
  throws (see Fixed).

### Fixed

- the `MetaType` and `WalletBundle` queries spelled GraphQL list types with spaces inside the
  brackets (`[ String! ]`). The Rust validator's parser rejects that ("expected type_") although
  GraphQL allows it, so these queries failed against it; They are now spelled `[String!]`.
- `requestTokens("TOKEN")` and `requestTokens("TOKEN", amount = 10)` compile and request tokens
  for the client's own bundle, as JS `requestTokens` does without `to`. Both overloads defaulted
  `to`, so any call without it was ambiguous and did not compile. The `to: String` overload now
  requires `to` (empty still means the own bundle); the `to: Wallet?` overload is unchanged.
- `ResponseProposeMolecule.molecule()` returns the proposed molecule's hash, status and
  `createdAt`. It always threw: `Molecule()` without a source wallet threw
  `IllegalArgumentException("SourceWallet parameter not initialized by valid wallet")`, and a reply
  without `createdAt` threw `NullPointerException`. `Molecule()` without a source or remainder
  wallet is now an empty molecule, as JS `new Molecule({})` is.
- `queryShadowWallets()` returns only shadow wallets (`isShadow()`: no position, no address). It
  returned every wallet of the bundle for the token.
- The opt-in noble ML-KEM backend can be called from several threads. Concurrent keygen,
  encapsulate or decapsulate calls entered its single GraalJS context together and failed with
  `IllegalStateException` ("Multi threaded access requested … not allowed for language(s) js");
  every `NobleMLKEMBridge` entry point is now `@Synchronized`.

### Security

- `Wallet.decryptStringHybrid` no longer decrypts an envelope classically after the hybrid path
  fails: a classical ciphertext labelled `version` `"2"` was decrypted with NaCl and returned. A
  `NaCl-Box` envelope (what `encryptStringHybrid` writes for a wallet without a post-quantum key)
  is decrypted with `decryptString`; every other envelope goes through
  `HybridCrypto.decryptMessage` only, and a failure returns `fallbackValue`. A wallet in
  `EncryptionMode.POST_QUANTUM_ONLY` returns `fallbackValue` for classical envelopes (`NaCl-Box`,
  or `version` `"1"` or missing) without attempting to decrypt them.
  `HybridCrypto.decryptMessage` throws `IllegalArgumentException` for an unknown version instead
  of trying post-quantum and then classical decryption, and gains a last parameter
  `encryptionMode: EncryptionMode = EncryptionMode.HYBRID` (additive, `@JvmOverloads`; the 2- and
  3-argument calls are unchanged); with `POST_QUANTUM_ONLY` it refuses classical envelopes with
  `IllegalArgumentException("Classical envelope refused in POST_QUANTUM_ONLY mode")`. Its classical
  path throws `GeneralSecurityException("Classical decryption failed")` when nothing decrypts (it
  returned the text `"null"`) and returns a sealed string without the JSON quotes it kept.

## [1.6.0] — 2026-11-12

### Upgrade notes

- GraalVM Polyglot and GraalJS, `bcpkix-jdk18on`, `bcutil-jdk18on` and
  `ktor-network-tls-certificates` are no longer dependencies of the published jar; the opt-in noble
  ML-KEM backend needs the two GraalVM artifacts added by the application (see Changed).
- `SelfTestKt` and `SecretStorageCliKt` moved out of the published jar into the
  `KnishIO-Client-Kotlin-<version>-harness.jar` release asset (see Changed).
- `Molecule.createRule(metaType, metaId, rule, policy)` replaces the old signature, and
  `createToken`, `requestTokens` and `TokenUnit` change signed bytes (see Fixed).
- A reply to a request sent in the CipherHash envelope is accepted only as an encrypted envelope; a
  plaintext reply now fails (see Security).
- `Wallet.encryptStringHybrid` and `HybridCrypto.encryptMessage` no longer fall back to classical
  encryption (see Security).

### Changed

- GraalVM Polyglot and GraalJS (`org.graalvm.polyglot:polyglot`, `org.graalvm.polyglot:js`) are no
  longer dependencies of the published artifact (they are `compileOnly`, built against 25.5.5.0.3).
  They run only the opt-in noble ML-KEM backend (`-Dknishio.mlkem.backend=noble`); an application
  that selects it adds the two artifacts itself, and selecting it without them now fails at once
  with an `IllegalStateException` naming them. The default BouncyCastle backend is unchanged. The
  noble bundle's GraalJS context may now reach only `java.security.SecureRandom` (it had full
  host access).
- `bcpkix-jdk18on`, `bcutil-jdk18on` and `ktor-network-tls-certificates` are no longer
  dependencies; nothing in the SDK used them.
- The self-test (`SelfTestKt`, `SelfTest.kt`) and the secret-storage CLI (`SecretStorageCliKt`)
  are no longer in the published jar, which now holds only `wishKnish.*` classes. They are in
  `KnishIO-Client-Kotlin-<version>-harness.jar`, attached to each GitHub Release, and in the
  local `./gradlew shadowJar` jar; `./gradlew selftest` runs as before. The published jar's
  manifest carries `Implementation-Version`.

### Fixed

- `CheckMolecule.isotopeV` without a sender wallet no longer throws `TransferRemainderException`
  when the last V atom is non-zero. That atom is a transfer's remainder, so ordinary balanced
  transfers checked without a wallet were rejected; the validator does not apply the rule and the
  JS SDK has dropped it too. Conservation is still enforced.
- `CheckMolecule` (and so `Molecule.check()`) applies the JS reference's isotope rules it had
  dropped: I, M, C and T atoms must carry the `USER` token (`WrongTokenTypeException`); an M
  atom's `readPolicy`/`writePolicy` must name keys present in its meta and holders that are a
  bundle hash, `all` or `self` (new `PolicyInvalidException`); a T atom needs `position`/`bundle`
  meta only when its `metaType` is `wallet`, so a T atom with no `metaType` verifies; an R atom is
  checked in the JS form — a `policy` with only `read`/`write` entries and a non-empty `rule`
  list of `{condition, callback}` rules (new `RuleArgumentException`) — instead of requiring
  `conditions`/`callback`/`rule` keys no SDK writes. Molecules with forged-token I/M/C/T atoms or
  malformed policies were accepted before; JS-built R molecules were rejected.
- `Molecule.createRule(metaType, metaId, rule, policy)` takes the rule list and policy as JSON and
  writes the `rule` and `policy` metas as JS `Molecule.createRule()` does (signed bytes change;
  no other SDK reproduced the old R atom). The old `createRule(metaType, metaId, meta)` signature
  is gone.
- `createToken` builds the C atom JS builds. A `batchId` meta is added only for `stackable` tokens
  (fungible tokens got a random one); unit tokens (`nonfungible`/`stackable`) also get
  `decimals = "0"`; and the caller's `batchId` now reaches the recipient wallet's `batchId` — it
  was passed positionally into `position`, so the C atom had no batch ID and a wallet position
  equal to the batch ID. Signed bytes change; no other SDK reproduced the old C atom.
- `TokenUnit.metas` is a JSON object parsed from the string the validator serves (it was
  discarded), and `toTriple()` writes `[id, name, metas]` with it, so transfers and fusions of
  served units carry the units' metadata as JS sends it. Signed bytes change for units with
  metas; no other SDK reproduced the old bytes. `TokenUnit(id, name)` defaults `metas` to `{}`.
- `requestTokens` builds the T atom JS builds: a `Wallet` recipient's bundle goes under `bundle`
  (it went under a second `position` key), a secret recipient now adds its `position`/`bundle`
  meta, unit meta comes before the recipient meta, and the `amount` meta is `"1000"`, not
  `"1000.0"`, for a `Double` amount. Signed bytes change; no other SDK reproduced the old T atom.

### Security

- The reply to a request `HttpClient` sent in the encrypted (CipherHash) envelope is accepted only
  as an envelope that decrypts for this wallet, or as an errors-only reply (`data` missing, `null` or
  `{}`), which is returned unchanged so the validator's `errors` stay visible. A plaintext `data`
  reply now throws `CodeException("CipherHash: plaintext reply to an encrypted request")` instead of
  being returned as if it had come through the encrypted channel, and an envelope that is malformed,
  has no entry for this wallet or fails to decrypt throws
  `CodeException("CipherHash: reply could not be decrypted")`. Bootstrap operations sent unwrapped
  (`__schema`, `ContinuId`, `AccessToken`, U-isotope `ProposeMolecule`) are unaffected. This is the
  rule the PHP and C SDKs already apply.
- `Wallet.encryptStringHybrid` and `HybridCrypto.encryptMessage` no longer fall back to classical
  NaCl when post-quantum encryption fails; the failure is thrown. A recipient key the
  post-quantum path could not use used to produce a NaCl sealed box silently.
  `EncryptionMode.HYBRID` now encrypts post-quantum only; `CLASSICAL_ONLY` is unchanged.
- A client whose secret lives only in a `SecretStorageProvider` works: `getSecret()` unwraps it
  from the provider for the active bundle (it threw `UnauthenticatedException`), and a profile
  login no longer re-stores that secret with default `StorageOptions` (which hardware providers
  refuse) or keeps it in memory in cleartext.

## [1.5.2] — 2026-10-31

### Fixed

- `HttpClient` now reuses one Ktor/OkHttp client across requests (and recreates it only if
  `insecureTls` is changed or after `close()`) instead of building a fresh client on every access
  and closing it at the end of `query()`. Every request previously opened a new TCP connection and
  OkHttp connection pool, leaving thousands of sockets in `TIME_WAIT` under sustained load. Both
  `HttpClient` and `KnishIOClient` implement `java.io.Closeable`, and OkHttp's dispatcher uses
  daemon threads so an unclosed client does not hold a CLI JVM open on exit.

## [1.5.1] — 2026-10-27

### Added

- Each GitHub Release attaches the CycloneDX SBOM that the CI audit job already scans with OSV, as
  `knishio-client-kotlin-<version>.cdx.json`.

### Fixed

- Encrypted transport treats an empty validator public key like a missing one: `HttpClient.pubkey()` throws
  `CodeException("Server public key missing.")` before any request is sent.

## [1.5.0] — 2026-10-21

### Changed

- ML-KEM runs on the BouncyCastle backend by default on the JVM, as it already did on Android. The
  GraalJS-evaluated noble backend stays available with `-Dknishio.mlkem.backend=noble`. Keys,
  ciphertexts and shared secrets are unchanged; both backends run the same `mlkem768`/`mlkem1024`
  vectors (`testMlKemNoble` runs the suite on noble).
- `KnishIOClient` defaults to OTS version 2 and ML-KEM-1024. It creates keys and signs at OTS
  version 2 (was 1); ML-KEM-1024 stays the post-quantum transport parameter set, as it has been
  by default since 1.0.0 (ML-KEM-768 remains the opt-in step-back). An identity a version-2
  client signs for moves to version 2 and stays there, so the client needs a validator that
  accepts version 2 (0.8.0 or later). Pass `otsVersion = 1` to keep version 1. Standalone
  `Wallet` construction still defaults to version 1.

## [1.4.0] — 2026-10-16

### Added

- `CheckMolecule.verifyFromServerData(json)` verifies a molecule exactly as a validator's GraphQL
  API serves it: RFC 3339 timestamps, `metasJson`, atoms carrying any version, and molecules served
  without their atom versions. It returns a `ServedVerification(molecularHash, verified, error)`
  and never throws. `CheckMolecule.fromServerData(json)` builds the `Molecule`, and
  `CheckMolecule.toSignedTimestamp(value)` normalizes a served `createdAt` to epoch milliseconds.
- `Atom.version` (optional, emitted in JSON only when set) and `Atom.version4ViewJson(atoms)`.
  `Atom.fromJSON` reads `version`, and `Atom.hashAtoms` hashes the Version4 structured view
  whenever every atom carries a version.

### Fixed

- `Molecule.fromJSON` reconstructs a molecule without a secret instead of always failing with
  "SourceWallet parameter not initialized by valid wallet". The source wallet is the JSON
  `sourceWallet`, or a secretless wallet at the first atom's position, address and token, so
  `Molecule.verify` can check a molecule another SDK signed. Null wallet fields in the JSON are
  read as absent.

## [1.3.0] — 2026-10-13

### Added

- Opt-in OTS v2 signatures (64-chain WOTS+, 8192-hex keys): `Wallet(..., otsVersion = 2)`,
  `Wallet.create(..., otsVersion)`, `Wallet.generatePrivateKey(secret, token, position, otsVersion)`,
  `Wallet.requireSupportedOtsVersion`, `Molecule.signingOtsVersion()` and
  `CheckMolecule.isSignableHash`. v1 stays the default.
- **Client-level OTS version.** `KnishIOClient(..., otsVersion = 2)` (1 default, or 2) and the
  `otsVersion` property. Keys the client creates from its secret (the first source wallet, AUTH and
  guest wallets, `createWallet`, token, recipient and claim wallets) use it.
- `Wallet.detectOtsVersion(secret, token, position, address, preferred)`: the OTS version a
  wallet address was derived at, or null.
- `AuthToken` snapshots carry the session wallet's `otsVersion` (`AuthToken.resolveOtsVersion`);
  a snapshot without it restores at v1.
- `MutationClaimShadowWallet.fillMolecule(token, batchId, otsVersion)`.

### Changed

- `CheckMolecule.ots()` verifies both v1 (2048-hex) and v2 (8192-hex) signatures, raw or base64.
- A molecular hash that is not exactly 64 characters of `[0-9a-g]` now fails with
  `SignatureMalformedException`, both in `Molecule.sign()` and in `CheckMolecule.ots()`; an invalid
  base64 signature also fails with `SignatureMalformedException`.
- Wallets a molecule creates for its signer (remainder, deposit buffer) take the higher of the
  signing wallet's OTS version and `Molecule(..., minOtsVersion)` (`Molecule.successorOtsVersion()`).
  The `KnishIOClient.createMolecule` default remainder and the new ContinuID head of a login take
  the higher of the signing wallet's and the client's OTS version.
- A client set to `otsVersion = 2` creates the ContinuID head, token remainders and deposit buffer
  of every molecule it signs at version 2, so an identity created at version 1 moves to version 2
  on its next sign-in or molecule. A client at version 1 keeps a version 2 identity at version 2.
- `ResponseWalletList.toClientWallet(data, secret)` (and `getWallets(secret)`) keys each wallet at
  the OTS version its address was derived at, and returns it without a key when neither version
  derives that address.
- Key derivation treats a secret or position as hex only when it matches `[0-9A-Fa-f]+`; anything
  else is hashed first. An empty secret or position is rejected with `NumberFormatException`.
- A keyed `Wallet` keeps the position it is given (a non-hex position is hashed during key
  derivation) instead of replacing a non-64-hex position with a random one.
- `Wallet.otsVersion` is settable on a wallet that holds no key; changing a keyed wallet's version
  throws `IllegalStateException`.
- Wallets the ledger returns for this client (the ContinuID head in `sourceWallet()` and the login
  pointer, and the balance wallets that `transferToken()`, `transferTokens()`, `burnTokens()`,
  `replenishToken()`, `fuseToken()`, `withdrawBufferToken()` and `depositBufferToken()` sign from
  or credit) are used at the OTS version their address was derived at; those operations'
  remainders take the higher of that version and the client's. They throw `IllegalStateException`
  when neither version derives the address; the login pointer falls back to an AUTH wallet as
  before.
- BouncyCastle 1.86, with ML-KEM on its `org.bouncycastle.crypto.kems` / `crypto.params` API (ML-KEM
  keys and ciphertexts are unchanged); Kotlin 2.4.20, Ktor 3.6.0, GraalVM polyglot 25.4.4.1.1 and
  Gradle 9.8.0. The Android module compiles against API 37.

### Fixed

- A ContinuID remainder that is not a USER wallet is replaced with a USER wallet, as in the other
  SDKs; the client's default remainder is a USER wallet. The ContinuID atom carries the remainder's
  `batchId`. `Molecule.addUserRemainderAtom()` throws `IllegalStateException` when it must replace
  the remainder and the molecule has no secret.

## [1.2.2] — 2026-09-29

### Fixed

- createToken sends tokenUnits as [id, name, metas] triples (a bare id becomes [id, id, {}]), the
  form every other unit operation already uses; pinned by the create_token_units vector.

## [1.2.1] — 2026-09-28

### Fixed

- `KnishIOClient.replenishToken(token, amount, units)` is new, and `Molecule.replenishTokens()`
  now takes the credited wallet: a C atom with `action` = `add`, signed by the USER wallet, then
  the ContinuID atom (contract 9.1, validator 0.6.0 and later). Its metas are `action`, then the
  `address`, `position` and `pubkey` of the identity's wallet for the token (a new wallet when it
  holds none), its `batchId` when it has one, and `tokenUnits` for a stackable token's new units.
  The C atom carries that wallet's batch id, as `createToken` does. The old builder required
  `address`/`position`/`batchId` metas from the caller, and the client had no replenish call.
- `KnishIOClient.fuseToken()` and `Molecule.fuseToken()` are new: they fuse at least two units of
  a stackable token into one new unit (contract 9.2) with the atoms `V(source, -B)`,
  `V(burn, +(M-1))`, `F(recipient, +1)` and `V(remainder, +(B-M))`, and no ContinuID atom. Fewer
  than two units, a unit the source does not hold, or a new unit id it already holds throw
  `TransferBalanceException`. When the source has a batch id, the burn and F atoms get fresh
  ones and the remainder keeps the source's.
- `claimShadowWallet(token)` without a batch id now claims the first shadow wallet that
  `queryWallets` lists for the token in the caller's bundle, as the JS SDK does, and throws the
  new `WalletShadowException` when there is none. It sent no batch id, which the validator
  rejects with "Shadow wallet claim requires batch_id".
- `queryWallets()` and `queryShadowWallets()` returned no wallets or threw
  `InvalidResponseException` ("Response does not match the key") on every call: the query sent
  `address`/`position` arguments and a `molecules` selection the validator's `Wallet` field does
  not have (a GraphQL validation error), and the wallet-list response mapped the `Wallet` field
  to a property named `wallets`.
- `withdrawBufferToken()` debits the identity's buffer wallet (`queryBalance(token, type =
  "buffer")`, a new `type` argument) and credits the change to a fresh position (contract 9.6).
  It used the regular balance wallet and put the change back at the source's consumed signing
  position, which validator 0.6.1 rejects ("Value may not be credited to a consumed signing
  position").
- Every high-level operation (createWallet, createToken, createMeta, createIdentifier,
  requestTokens, claimShadowWallet, transferToken(s), burnTokens, replenishToken, fuseToken,
  depositBufferToken, withdrawBufferToken) runs `Molecule.verify()` on the signed molecule before
  sending it (contract 9.7): a molecule the check refuses throws its exception and is not sent.
  The mutations' `fillMolecule()` called `check()` and ignored its result. A caller-built
  molecule sent through `MutationProposeMolecule.execute()` directly is not checked.
- `burnTokens()` from a wallet with a batch id gives the burn atom a fresh batch id. It had none,
  which the SDK's own batch-id check rejects.
- `createMolecule()` continues the ContinuID chain only from a USER remainder, as the JS SDK
  does. After a transfer, fusion or buffer operation it signed the next C/M molecule with that
  operation's token remainder wallet.
- Token units in `tokenUnits` metas are written as `[id, name, {}]` triples, the JS form; a unit
  without metas was written as `[id, name]`.

## [1.2.0] — 2026-09-26

### Changed

- **Breaking:** `KnishIOClient.withdrawBufferToken()` no longer takes a `signingWallet`
  argument, and `MutationWithdrawBufferToken.fillMolecule()` and `Molecule.initWithdrawBuffer()`
  take only the recipients. Code that passes a signing wallet no longer compiles. The
  `signingWallet` meta it added to the source atom was always rejected by validator 0.5.0 and
  later, on every isotope. The verifier already ignored that meta; the cross-SDK forgery fixture
  in `SigningWalletForgeryTest` now pins it.
- A rejected login (`requestAuthToken`/`authorize`, guest or with a secret) now throws
  `UnauthenticatedException` (`Authorization attempt rejected by ledger. Reason: …`) instead of
  a `NullPointerException`. A rejected login with a secret carries the ledger's reason; a
  rejected guest login always reads `Reason: Invalid response from server`, because the guest
  response has no ledger reason to report. `authorize()` also clears
  `authInProcess` when a login throws, so `client()` authorizes again on the next call instead
  of skipping authorization for the rest of the session.

### Fixed

- A returning user's login (`requestAuthToken` with a secret) is now signed from the ContinuID
  pointer, with the USER wallet registered at that position, so validator 0.5.0 and later issue
  a proven token and the user keeps read and subscription access to permissioned and private
  cells. A login that is not proven counts as a guest there. The first login of an identity is
  unchanged (fresh `AUTH` wallet), and a rejected pointer-signed login falls back once to that
  previous, unproven login, so one login sends at most two authorization molecules.
  `CheckMolecule.isotopeU()` accepts a `USER` token on the U atom as well as `AUTH`, and an
  `AuthToken` session snapshot records the bound wallet's token (`AuthToken.Wallet.token`), so
  `AuthToken.restore()` rebuilds a pointer-signed session's USER keys; a snapshot without it
  restores as `AUTH`, as before.

## [1.1.2] — 2026-09-25

### Fixed

- `CheckMolecule.isotopeV()` now rejects a 2-atom V molecule whose two values do not sum to
  zero (`TransferUnbalancedException`), as the JS reference does (`CheckMolecule.js`). The 2-atom
  branch checked only the token and the credit's sign, so `-1000 / +500` verified. The validator
  already rejects any pure-V molecule with fewer than 3 V atoms or a non-zero sum; no Kotlin
  builder emits an unbalanced 2-atom V molecule (`replenishTokens` uses C atoms). Pinned by
  `CheckMoleculeIsotopeVTest`.
- After a profile authorization (`requestAuthToken` with a secret), the next molecule is signed
  from the ContinuID position the validator reports (`queryContinuId`) instead of from the auth
  molecule's cached USER remainder wallet. From validator 0.5.0 an unproven re-authorization
  (every login of an identity after its first) no longer creates a wallet at its I-atom position
  or moves the ContinuID pointer there, so the first molecule after such a login was rejected
  with `Wallet not found: bundle=…, position=…`. Querying the pointer is correct against earlier
  validators too. Pinned by `KnishIOClientTest` (`resolves the source wallet through ContinuId
  after a profile auth`).

### Notes

- Needed against validator 0.5.0 and later, which testnet.knish.io has run since 2026-09-24:
  earlier releases are rejected with `Wallet not found` on the first molecule after the second
  and later logins of an identity.

## [1.1.1] — 2026-09-13

### Added

- The `io.knish:knishio-client-kotlin-android` AAR is now published to Maven Central alongside the core artifact (was buildable from source only in 1.1.0; its POM depends on the core with `org.graalvm.polyglot` excluded).
- `MlKemBackend` with `BouncyCastleMlKemBackend` (BC 1.85 lightweight API, seed-based `KeyGen_internal(d,z)`, ML-KEM-768 and -1024) selected automatically when `org.graalvm.polyglot.Context` is absent, overridable via `-Dknishio.mlkem.backend`.
- `MlKemRawPublicKey` and `MlKemRawPrivateKey` raw-bytes ML-KEM key wrappers.
- The `testMlKemBouncyCastle` Gradle verification task for executing the ML-KEM vector suite against the BouncyCastle backend.

### Changed

- **BREAKING:** Removal of dead BouncyCastle JCA helpers from `PostQuantumCrypto` (`generateMLKEMKeyPair`, `generateMLKEMKeyPairFromSeed`, `extractRawMLKEMPublicKey`, `hasValidMLKEMEntropy`, `rawMLKEMPublicKeyToBase64`, `privateKeyFromHex`, `publicKeyToBase64`, `privateKeyToBase64`, `publicKeyFromBase64`, `privateKeyFromBase64`, `convertJSEncryptedDataToKotlin`) and of `NobleMLKEMBridge.Companion.MLKEMPublicKey`/`MLKEMPrivateKey` (replaced by `MlKemRawPublicKey`/`MlKemRawPrivateKey`).
- `PostQuantumCrypto.publicKeyFromHex` now returns a raw-bytes key (`MlKemRawPublicKey`) instead of failing on X.509 parsing.
- The BouncyCastle JCA provider is no longer registered by this library.

### Fixed

- **ML-KEM on Android:** a secret-derived `Wallet` no longer throws `NoClassDefFoundError: org/graalvm/polyglot/Context` on ART; authentication and CipherHash transport work from the AAR.

## [1.1.0] — 2026-09-12

### Added

- **Secret Recovery (`recoverSecret` & `recoveryPassphrase`)**: cross-SDK secret recovery envelope support. When `options.recoveryPassphrase` is provided to `storeSecret`, a secondary software envelope is sealed and stored under `knishio:recovery:<bundleHash>` (`RECOVERY_KEY_PREFIX`). `recoverSecret` opens the recovery record and re-enrolls the master secret under the provider's active key.
- **Hardware provider recovery requirement**: `AndroidKeystoreSecretStorageProvider` requires `options.recoveryPassphrase` unless `allowUnrecoverable = true` is explicitly passed in `StorageOptions`.
- **`FileStorageBackend`**: atomic file-based key-value persistence backend implementing `StorageBackend`. Stores items as individual files in a specified directory with atomic temporary-file replacement (`ATOMIC_MOVE`) and restrictive POSIX file permissions (`rw-------` / 0o600) on supported filesystems. Filenames are percent-encoded (including `.` and `*`) so keys are portable to Windows and cannot escape the storage directory, and empty keys throw `IllegalArgumentException`.
- **`AndroidKeystoreSecretStorageProvider`** (`android/`, separate Gradle build, AGP 9.2, minSdk 31): hardware-backed secret storage. A non-exportable AES-256-GCM KEK in AndroidKeyStore wraps a random device passphrase; the master secret is stored as the standard cross-SDK envelope under that passphrase, so the wire format is unchanged. `hardwareBacked`/`providerType` (`android-keystore-tee` | `android-keystore-strongbox`) come from `KeyInfo.securityLevel`; a software-level key or an unavailable StrongBox fails construction closed — it never reports `true` without the platform saying so. Instrumented tests run against an emulator or device (`./gradlew -p android connectedDebugAndroidTest`; verified on a Pixel 10 at `SECURITY_LEVEL_STRONGBOX` with a 5-certificate attestation chain); CI runs the JVM fail-closed test, lint and the AAR build.
- **`SecretEnvelope`**: the PBKDF2/AES-GCM envelope crypto extracted from `AesGcmSecretStorageProvider` so both providers share one custody-agnostic implementation.
- **`attestCustody(challenge)` and `AndroidKeyAttestation`**: `AndroidKeystoreSecretStorageProvider.attestCustody` generates an EC key pair in KeyStore with an attestation challenge and returns the X.509 certificate chain attesting the device KeyMint level. `AndroidKeyAttestation` parses the ASN.1 extension (OID `1.3.6.1.4.1.11129.2.1.17`).

### Changed

- **BREAKING:** **`hardwareBacked` is no longer a caller claim.** `AesGcmSecretStorageProvider` and `SecretStorageFactory.createDefault` drop the `hardwareBacked` parameter; `providerType` is always `aes-gcm` — it previously became `android-keystore-strongbox` on the flag alone while running software JCA crypto. Envelopes previously written with a caller-supplied `true` were never attested and remain readable. Source-level break for callers that passed the parameter; the wire format (`metadata.hardwareBacked`, required boolean) is unchanged.
- **Optional metadata keys omitted when unset**: `SecretEnvelope` configures `explicitNulls = false`, omitting unset optional keys such as `label` from emitted envelope JSON instead of emitting `"label": null`, matching the cross-SDK convention.
- **StrongBox-preferred custody policy and key hardening**: `AndroidKeystoreSecretStorageProvider` replaces `requireStrongBox: Boolean` with `strongBox: StrongBoxPolicy` (`PREFERRED`, `REQUIRED`, `DISABLED`), defaulting to `PREFERRED` (attempts StrongBox and falls back to TEE). Adds `requireUnlockedDevice: Boolean` (default true) and `userAuthenticationValiditySeconds: Int?` hardening options.
- **BREAKING:** `SecretStorageProvider` gains the abstract method `recoverSecret(bundleHash, recoveryPassphrase, options)` (`SecretStorageProvider.kt:150-154`, no default body); third-party implementations must add it.

### Fixed

- **Cross-SDK envelope emitted-key assertion**: `CrossPlatformVectorsTest` now explicitly asserts that the emitted metadata contains `hardwareBacked: false` and `providerType: "aes-gcm"`.

## [1.0.0] — 2026-09-10

### Added

- A wallet now decrypts records addressed to **its own ML-KEM-768 identity even when configured at
  ML-KEM-1024**, by deriving that identity on demand from the same 64-byte wallet seed. The seed is
  parameter-set-independent, so both identities belong to one wallet; only the final keygen call
  differs. Reading pre-bump 768 records therefore needs no configuration change and no second
  wallet. The derived private key is never stored on the wallet and is zeroized before the decrypt
  call returns.
- `Wallet.decryptMyMessageML()` tries both identities' `CipherHash` map keys, so an envelope a
  pre-bump peer addressed to `hashShare(our_768_pubkey)` is found rather than missed.
- `Wallet.mlkemParameterSetFromPubkey()` recovers a parameter set from a serialized public key's
  length (FIPS 203's 1568/1184 lengths are disjoint).

  Encapsulation and the advertised public key are unchanged and remain single-set: inbound is
  permissive, outbound is strict. Reading a 768 record you own downgrades nothing — its
  confidentiality was fixed at 768 by the sender — whereas permissive outbound would be a real
  downgrade vector.

### Changed

- **ML-KEM-1024 is the default parameter set** for the post-quantum transport, replacing
  ML-KEM-768. `Wallet`, `Molecule` and `KnishIOClient` accept an `mlkemParameterSet` argument
  (`1024` default, `768` step-back) and reject any other value.
- `Wallet.encryptMessage()` is strict and **throws** `IllegalArgumentException` on a wrong-length
  recipient key rather than silently downgrading to whatever the peer advertised.
- **Consumer Kotlin floor is now 2.3** — the build moved to Kotlin 2.4.10 (from 2.2.21) with
  no `languageVersion`/`apiVersion` pin, so compiled classes carry `@Metadata(mv = [2, 4, 0])`.
  Kotlin compilers older than 2.3 cannot read that metadata and will fail to link against this
  release. 0.9.4 and earlier emitted `mv = [2, 0]`.
- **Toolchain and dependency currency**: Gradle wrapper 8.13 → 9.7.1, Shadow 8.3.6 → 9.6.1,
  Dokka 2.0.0 → 2.2.0, `com.vanniktech.maven.publish` 0.36.0 → 0.37.0, CycloneDX 3.2.4 → 3.4.1,
  Ktor 3.5.1 → 3.5.2, GraalVM polyglot 25.1.3 → 25.3.4.1, graphql-java 26.0 → 26.1,
  JUnit Jupiter 5.13.4 → 6.1.3, MockK 1.14.3 → 1.14.11.
- **`shadowJar` no longer unpacks the GraalVM `pom` metapackages** (`org.graalvm.polyglot:js`,
  `org.graalvm.js:js`), which Shadow 9 rejects outright (`Cannot expand ZIP …/js-*.pom`). The
  real engine jars (`js-language`, `truffle-runtime`) are still bundled, so the `-all` artifact
  is unchanged in behaviour. The unused `js-scriptengine` dependency was dropped.

### Removed

- `Wallet.encryptStringML768()` and `Wallet.decryptMyMessageML768()`. Use `encryptStringML()` and
  `decryptMyMessageML()`. No aliases are retained.

### Fixed

- The auth-token session snapshot now records the wallet's ML-KEM parameter set
  (`AuthToken.Wallet.mlkemParameterSet`), and `AuthToken.restore()` honours it. A session
  persisted by an 0.9.x build restores as ML-KEM-768 instead of silently becoming ML-KEM-1024
  with a public key the validator never recorded for that token. Resolution is three-tiered: an
  explicit snapshot field, then the stored validator key's length, then ML-KEM-768 — never the
  constructor default, which is what produced the defect.

### Notes

- `0.9.5`–`0.9.9` were never published. The ML-KEM-1024 cutover is a breaking API change, so it
  takes the 1.0.0 line.
- A frozen pre-bump ML-KEM-768 auth molecule
  (`vectors.legacyMlkem768AuthMolecule` in `cross-platform-test-vectors.json`) is validated by this
  SDK from a 1024-default build — molecular hash plus WOTS+ signature — so the compatibility claim
  rests on a signed artifact rather than on parameter-set-independent hashing.
- `libraries.PostQuantumCrypto` and `libraries.HybridCrypto` remain pinned to
  `MLKEMParameterSpec.ml_kem_768`. That deprecated hex-joined envelope is not on the `CipherHash`
  wire and is unaffected by this release.

## [0.9.4] — 2026-09-04

### Added

- **Hardware Envelope Encryption & Secure Memory Provider**: Introduced `SecretStorageProvider`,
  `SecretStorageMetadata`, `EncryptedSecretPayload`, `StorageOptions`, and `StorageBackend` contracts
  (`wishKnish.knishIO.client.storage`).
- **AES-GCM Envelope Encryption Provider** (`AesGcmSecretStorageProvider`): Standard JCA
  `AES/GCM/NoPadding` envelope encryption with PBKDF2WithHmacSHA256 (100,000 iterations) key
  derivation, 12-byte random IV, 16-byte random salt, pluggable `StorageBackend` (supporting
  Android `SharedPreferences` / `EncryptedSharedPreferences`), and auto-zeroized byte buffers.
- **In-Memory Storage Provider** (`MemorySecretStorageProvider`): Thread-safe in-memory fallback
  using `ConcurrentHashMap` for test harnesses and headless environments.
- **Memory Hygiene & Zeroization Utilities** (`SecureMemory`): Explicit byte/char array clearing
  (`zeroize`), scoped execution (`withSecureBytes`, `withSecureChars`), and timing-safe comparison
  (`constantTimeEquals`).
- **SecretStorageFactory**: Factory utility for instantiating default storage providers.
- **KnishIOClient Secret Storage Integration**: `KnishIOClient` accepts `secretStorage` in constructor,
  provides `setSecretStorage()`, `getSecretStorage()`, and `retrieveSecret()`, and unwraps the master secret
  just-in-time for molecule construction (`createMolecule()`) without permanently retaining cleartext
  secrets in client heap memory.
- **SecretStorageException**: Typed exception extending `BaseException` with companion factory methods
  `notFound()`, `decryptionFailed()`, and `unavailable()`.

## [0.9.3] — 2026-08-05

### Security

- The JitPack `tweetnacl-java` dependency was replaced with a BouncyCastle NaCl
  reimplementation, removing an unpinned JitPack-sourced artifact from the
  dependency graph.

### Changed

- Version currency: Kotlin 2.2.21, coroutines and serialization 1.11.0.
- Dokka migrated v1 → v2 (Gradle 8.13, vanniktech 0.36), which drops the old
  Jackson transitive.

### Changed — cross-SDK gauntlet reporting integrity

- The self-test now publishes cross-validation **coverage**, not just a verdict:
  `crossValidation.{ran,targetsExpected,targetsValidated}` and `runId` sit alongside
  `crossSdkCompatible` in the results file. The boolean alone could not distinguish
  "validated every peer, all passed" from "validated nothing and so found no failures".
- `crossSdkCompatible` now defaults to **false** and must be earned. It was `true`, so every early return out of cross-validation published a pass.
- Cross-validation **fails** instead of reporting "compatible" when the shared results
  directory is missing or holds no peer results. Absence of evidence is not evidence of
  compatibility.
- Round 1 no longer asserts a cross-SDK verdict it cannot have; it records that no
  cross-validation ran.
- A coverage floor is required before a pass: every expected peer must have been validated,
  in addition to no individual check having failed.
- Each peer is now checked for all 7 required molecule types. The validation loop iterates
  the molecule keys that are **present**, so an omitted molecule was indistinguishable from
  a validated one.
- Peer results are matched with `*-results.json`. `endsWith(".json")` also matched the
  canonical vector **masters** living in that directory and fed them into the peer loop
  as though they were SDK results.
- The Round-1 exit code no longer requires `crossSdkCompatible`, a check Round 1 skips by
  design.

Contract for these fields: `sdks/canonical-test-keys.json` in the KnishIOClientSDK
monorepo. Audit: `docs/audits/REPORTING-INTEGRITY-2026-08-05.md`.

## [0.9.2] — 2026-07-12

Coordinated dependency-security release across all 8 SDKs. Release record:
`docs/sdk-release-0.9.2-execution-2026-07-12.md` (monorepo).

### Security

- BouncyCastle 1.85, Ktor 3.5.1, GraalVM 25.1.3, graphql-java 26.

### Added

- Dependency-audit CI job: a runtime-scoped CycloneDX SBOM scanned with
  OSV-Scanner. The action must be pinned to an exact version
  (`google/osv-scanner-action@v2.3.8`) — upstream publishes no floating major
  tag, so `@v2` does not resolve.

### Fixed

- The Shadow fat jar is excluded from the Maven Central publication; it had
  inflated the published artifact set.

### Notes

- `0.9.1` was staged in `build.gradle.kts` on 2026-06-30 (a clear error when a
  node advertises a non-ML-KEM recipient key) but was never tagged and never
  published to Maven Central. That fix ships in `0.9.2`.

## [0.9.0] — 2026-06-29

Coordinated `0.9.0` across all 8 SDKs, marking the post-quantum ML-KEM transport
milestone. Runbook: `docs/sdk-release-audit-2026-06-29.md` (monorepo).

### Added

- **ML-KEM768 CipherHash encrypted transport** (PQ Phase E): the transport
  migrated from classical NaCl to ML-KEM768 on the request side, and the source
  wallet's ML-KEM public key is conveyed at auth to complete the round trip.
- Buffer family (B-isotope): `Molecule.initDepositBuffer` and
  `Molecule.initWithdrawBuffer`, client-level `depositBufferToken` and
  `withdrawBufferToken`, locked by the `buffer_deposit_conservation` and
  `buffer_withdraw_conservation` vectors.
- Multi-recipient stackable (NFT) transfer builder.
- `mlkem768` keygen + decrypt vector; canonical patent vectors re-synced to the
  shared master.
- A detekt lint gate plus a CI lint job.

### Fixed

- The CipherHash response is decoded under its PascalCase GraphQL key.
- Wallet positions are random, mirroring JS/C/C++ — `createToken` is accepted
  live.
- ContinuID resolution no longer throws (token argument and `Data` field name),
  and `Response.errors` is deserialized.
- The live HTTPS path works (OkHttp/TLS 1.3 plus 7 live-path fixes).
- `TokenUnit.metas` deserializes tolerantly, so stackable `tokenUnits` can be
  read; `Wallet.splitUnits` no longer loses the kept units.
- `burnToken` rebuilt as the JS-canonical 3-atom zero-sum molecule;
  `burnTokens` uses the resolved signing wallet instead of dereferencing a null
  source.
- `isotopeV` B/F-isotope bypass corrected.
- The USER ContinuID I-atom is registered on auth.
- `initWalletCreation`, `initShadowWalletClaim`, and the `initTokenCreation`
  C-atom metadata reconciled to the JS canonical form (adds `setMetaWallet`).
- `queryBalance` bundle handling fixed.

### Removed

- Dead `QueryUserActivity` query, the dead `NobleMLKEMBridge` wrappers, and the
  divergent `Double` `initTokenCreation` overload (a V+M footgun). The
  vestigial `token` parameter was dropped from `initShadowWalletClaim`.
- `PostQuantumCrypto` deprecated in favour of the designated canonical ML-KEM
  envelope.

### Notes

- Local version `0.8.2` was staged on 2026-06-15 (the `initTokenCreation` C-atom
  metadata fix) but was never tagged or published; it reaches consumers here.

## [0.8.1] — 2026-06-15

### Fixed

- ContinuID I-atom metadata is populated and timestamps are fixed, completing
  full 8-SDK molecular-hash parity.

### Changed

- README notes that network reads are fresh by construction (no response cache).

## [0.8.0] - 2026-06-05

### Fixed
- Atom value serialization now emits an integer string for whole-number values
  (e.g. `-1000` instead of `-1000.0`). The validator parses V/B/F values as
  integers, so the previous `Double.toString()` output (`-1000.0`) was rejected —
  this restores cross-SDK value-transfer acceptance (parity with JS/TS/PHP/Rust).

### Changed
- First release published to Maven Central via the Sonatype Central Portal
  (the legacy OSSRH endpoint was decommissioned). Build migrated to the
  Vanniktech Gradle Maven Publish plugin.
- Corrected the published POM license to GPL-3.0-or-later (matches the bundled
  `LICENSE` and the rest of the KnishIO SDK ecosystem).

## [1.0.0-RC1] - 2025-08-07

### Added
- Full cross-platform compatibility with JavaScript client
- Post-quantum cryptography support:
  - XMSS (eXtended Merkle Signature Scheme) signatures
  - ML-KEM768 (Kyber) quantum-resistant encryption (NIST FIPS-203 compliant)
  - One-time signature mechanism preventing key reuse
- DAG-based distributed ledger architecture:
  - Organism-inspired transaction model (Atoms/Molecules/Cells)
  - Network-bound scalability
  - Asynchronous "pay-it-forward" consensus
- Comprehensive SDK features:
  - Full KnishIO GraphQL API support
  - Wallet management with ContinuID
  - Token creation and transfers
  - Metadata management
  - Batch operations
- NobleMLKEMBridge for JavaScript noble-post-quantum library compatibility
- Comprehensive test suite with cross-platform validation
- Maven Central and GitHub Packages publishing configuration
- JaCoCo test coverage reporting
- KDoc/Javadoc generation

### Fixed
- WOTS+ signature verification algorithm alignment
- Molecular hash generation for cross-platform compatibility
- Private key generation consistency between signing and wallet creation
- BigInteger normalization for cross-platform cryptographic operations

### Security
- Removed hardcoded secrets from example code
- Implemented secure defaults for all cryptographic operations
- Added quantum-resistant cryptographic primitives throughout

## [0.0.1] - 2024-01-01

### Added
- Initial implementation of KnishIO Client for Kotlin
- Basic wallet functionality
- GraphQL client implementation
- Token transfer capabilities
- Metadata support
- Basic cryptographic operations with TweetNaCl
- BouncyCastle integration

---

## Version History

- **1.0.0-RC1** - First release candidate with full post-blockchain DLT support
- **0.0.1** - Initial development version

## Upcoming

### [1.0.0] - Target: 2025-09-01
- Production release after RC feedback
- Performance optimizations
- Additional documentation and examples
- Extended test coverage

### [1.1.0] - Future
- Enhanced cellular architecture support
- Advanced cross-cell communication protocols
- Performance monitoring and metrics
- Extended GraphQL query optimizations

> **Note (2026-07-27):** the two sections above predate the coordinated `0.9.x`
> SDK version line and are retained as written. The `1.0.0` / `1.1.0` targets in
> "Upcoming" are stale and do not reflect current plans. **Update (2026-09-10):**
> `1.0.0` has since shipped, dated above; it is the ML-KEM-1024 cutover release
> and bears no relation to the "Target: 2025-09-01" plan recorded here.
> **Update (2026-09-12):** `1.1.0` has now shipped as well, dated above; it is the
> hardware-custody secret-storage release and delivers none of the "Future" items
> listed here (cellular architecture, cross-cell protocols, performance monitoring,
> GraphQL query optimizations). Both stale headings now resolve as links to the
> real releases because this file defines `[1.0.0]:` and `[1.1.0]:` link targets
> at the bottom; the link destinations are correct, the surrounding plan text is not.

[Unreleased]: https://github.com/WishKnish/KnishIO-Client-Kotlin/compare/v1.8.0...HEAD
[1.8.0]: https://github.com/WishKnish/KnishIO-Client-Kotlin/releases/tag/v1.8.0
[1.7.0]: https://github.com/WishKnish/KnishIO-Client-Kotlin/releases/tag/v1.7.0
[1.6.1]: https://github.com/WishKnish/KnishIO-Client-Kotlin/releases/tag/v1.6.1
[1.6.0]: https://github.com/WishKnish/KnishIO-Client-Kotlin/releases/tag/v1.6.0
[1.5.2]: https://github.com/WishKnish/KnishIO-Client-Kotlin/releases/tag/v1.5.2
[1.5.1]: https://github.com/WishKnish/KnishIO-Client-Kotlin/releases/tag/v1.5.1
[1.5.0]: https://github.com/WishKnish/KnishIO-Client-Kotlin/releases/tag/v1.5.0
[1.4.0]: https://github.com/WishKnish/KnishIO-Client-Kotlin/releases/tag/v1.4.0
[1.3.0]: https://github.com/WishKnish/KnishIO-Client-Kotlin/releases/tag/v1.3.0
[1.2.2]: https://github.com/WishKnish/KnishIO-Client-Kotlin/releases/tag/v1.2.2
[1.2.1]: https://github.com/WishKnish/KnishIO-Client-Kotlin/releases/tag/v1.2.1
[1.2.0]: https://github.com/WishKnish/KnishIO-Client-Kotlin/releases/tag/v1.2.0
[1.1.2]: https://github.com/WishKnish/KnishIO-Client-Kotlin/releases/tag/v1.1.2
[1.1.1]: https://github.com/WishKnish/KnishIO-Client-Kotlin/releases/tag/v1.1.1
[1.1.0]: https://github.com/WishKnish/KnishIO-Client-Kotlin/releases/tag/v1.1.0
[1.0.0]: https://github.com/WishKnish/KnishIO-Client-Kotlin/releases/tag/v1.0.0
[0.9.4]: https://github.com/WishKnish/KnishIO-Client-Kotlin/releases/tag/v0.9.4
[0.9.3]: https://github.com/WishKnish/KnishIO-Client-Kotlin/releases/tag/v0.9.3
[0.9.2]: https://github.com/WishKnish/KnishIO-Client-Kotlin/releases/tag/v0.9.2
[0.9.0]: https://github.com/WishKnish/KnishIO-Client-Kotlin/releases/tag/v0.9.0
[0.8.1]: https://github.com/WishKnish/KnishIO-Client-Kotlin/releases/tag/v0.8.1
[0.8.0]: https://github.com/WishKnish/KnishIO-Client-Kotlin/releases/tag/v0.8.0