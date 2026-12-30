/*
                               (
                              (/(
                              (//(
                              (///(
                             (/////(
                             (//////(                          )
                            (////////(                        (/)
                            (////////(                       (///)
                           (//////////(                      (////)
                           (//////////(                     (//////)
                          (////////////(                    (///////)
                         (/////////////(                   (/////////)
                        (//////////////(                  (///////////)
                        (///////////////(                (/////////////)
                       (////////////////(               (//////////////)
                      (((((((((((((((((((              (((((((((((((((
                     (((((((((((((((((((              ((((((((((((((
                     (((((((((((((((((((            ((((((((((((((
                    ((((((((((((((((((((           (((((((((((((
                    ((((((((((((((((((((          ((((((((((((
                    (((((((((((((((((((         ((((((((((((
                    (((((((((((((((((((        ((((((((((
                    ((((((((((((((((((/      (((((((((
                    ((((((((((((((((((     ((((((((
                    (((((((((((((((((    (((((((
                   ((((((((((((((((((  (((((
                   #################  ##
                   ################  #
                  ################# ##
                 %################  ###
                 ###############(   ####
                ###############      ####
               ###############       ######
              %#############(        (#######
             %#############           #########
            ############(              ##########
           ###########                  #############
          #########                      ##############
        %######

        Powered by Knish.IO: Connecting a Decentralized World

Please visit https://github.com/WishKnish/KnishIO-Client-Kotlin for information.

License: https://github.com/WishKnish/KnishIO-Client-Kotlin/blob/master/LICENSE
*/
@file:JvmName("KnishIOClient")

package wishKnish.knishIO.client

import kotlinx.serialization.encodeToString
import wishKnish.knishIO.client.data.MetaData
import wishKnish.knishIO.client.data.ProposalOutcome
import wishKnish.knishIO.client.data.RecoveryHandle
import wishKnish.knishIO.client.data.graphql.types.*
import wishKnish.knishIO.client.data.json.variables.*
import wishKnish.knishIO.client.httpClient.Endpoint
import wishKnish.knishIO.client.httpClient.HttpClient
import wishKnish.knishIO.client.httpClient.SpentPositions
import wishKnish.knishIO.client.libraries.Crypto
import wishKnish.knishIO.client.mutation.*
import wishKnish.knishIO.client.query.*
import wishKnish.knishIO.client.response.*
import java.net.URI
import java.io.Closeable
import kotlin.reflect.KClass
import kotlin.reflect.full.primaryConstructor
import kotlinx.serialization.json.Json
import wishKnish.knishIO.client.exception.*
import kotlin.jvm.Throws
import wishKnish.knishIO.client.storage.*

/**
 * One destination of a multi-recipient stackable transfer (see KnishIOClient.transferTokens).
 * Provide EITHER units (stackable/NFT: amount = units.size) OR amount (fungible), not both.
 * batchId makes the recipient a claimable shadow under that batch.
 */
data class TransferRecipient(
  val bundleHash: String,
  val units: List<String> = emptyList(),
  val amount: Number? = null,
  val batchId: String? = null
)

/**
 * Base client class providing a powerful but user-friendly wrapper
 * around complex Knish.IO ledger transactions.
 */
class KnishIOClient @JvmOverloads constructor(
  @JvmField val uris: List<URI>,
  @JvmField val serverSdkVersion: Int = 3,
  @JvmField val logging: Boolean = false,
  encrypt: Boolean = false,
  insecureTls: Boolean = false,
  secretStorage: SecretStorageProvider? = null,
  @JvmField val mlkemParameterSet: Int = 1024,
  otsVersion: Int = 2,
  validatorKeyFingerprint: String? = null
) : Closeable {
  /**
   * OTS version of the keys this client creates from its secret: 2 (default) or 1. Wallets the
   * ledger returns keep the version their address was derived at.
   */
  var otsVersion: Int = otsVersion
    set(value) {
      Wallet.requireSupportedOtsVersion(value)
      field = value
    }
  @JvmField var secretStorage: SecretStorageProvider? = secretStorage
  @JvmField var authTokenObjects = mutableMapOf<String, AuthToken?>()
  private var authToken: AuthToken? = null
  @JvmField var authInProcess: Boolean = false
  private val client = HttpClient(getRandomUri(), insecureTls = insecureTls, validatorKeyFingerprint = validatorKeyFingerprint)
  private var secret = ""
  @JvmField var bundle = ""
  @JvmField var remainderWallet: Wallet? = null
  @JvmField var cellSlug: String? = null
  @JvmField var lastMoleculeQuery: Mutation? = null

  companion object {
    private const val UNAUTHORIZED = 401

    private val jsonFormat: Json
      get() = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
        coerceInputValues = true
      }
  }

  init {
    require(mlkemParameterSet in listOf(1024, 768)) {
      "KnishIO: unsupported ML-KEM parameter set $mlkemParameterSet; expected 1024 or 768."
    }
    Wallet.requireSupportedOtsVersion(otsVersion)
  }
  init {
    uris.forEach {
      authTokenObjects[it.toASCIIString()] = null
    }

    if (encrypt) {
      enableEncryption()
    }
  }

  private fun switchEncryption(encrypt: Boolean): Boolean {
    if(hasEncryption() == encrypt) {
      return false
    }

    if(encrypt) {
      enableEncryption()
    }
    else {
      disableEncryption()
    }
    return true
  }

  /**
   *  Enables end-to-end encryption protocol.
   */
  fun enableEncryption() {
    client.encrypt = true
  }

  /**
   *  Disables end-to-end encryption protocol.
   */
  fun disableEncryption() {
    client.encrypt = false
  }

  /**
   * Returns whether or not the end-to-end encryption protocol is enabled
   */
  fun hasEncryption(): Boolean {
    return client.encrypt
  }

  /**
   * Get random uri from specified uris
   */
  fun getRandomUri(): URI {
    return uris.random()
  }

  /**
   * Reset common properties
   */
  fun reset() {
    secret = ""
    bundle = ""
    secretStorage = null
    remainderWallet = null
    client.acceptedHead = null
  }

  /**
   * Deinitializes the Knish.IO client session so that a new session can replace it
   */
  fun deinitialize() {
    reset()
  }

  /**
   * Retrieves the endpoint URI for this session
   */
  fun uri(): String {
    return client.uri.toASCIIString()
  }

  /**
   * Returns the HTTP client class session, signing in first when the picked validator has none.
   *
   * @throws UnknownOutcomeException when it would sign in while an earlier login is unresolved.
   */
  fun client(): HttpClient {
    if (! authInProcess) {
      val randomUri = getRandomUri()
      client.setUri(randomUri)

      // Try to get stored auth token object
      val authDataObj = authTokenObjects[randomUri.toASCIIString()]

      // Not authorized - try to do it
      if (authDataObj != null) {
        client.setAuthData(authDataObj.getAuthData())
      } else {
        client.clearAuthData()
        val loginSecret = getSecret()
        SpentPositions.requireNoLogin(bundle())
        authorize(loginSecret, cellSlug(), client.encrypt)
      }
    }

    return client
  }

  /**
   * Returns whether or not a secret is being stored for this session
   */
  fun hasSecret(): Boolean {
    return secret.isNotEmpty() || (secretStorage != null && bundle.isNotEmpty())
  }

  /**
   * Returns whether or not a bundle hash is being stored for this session
   */
  fun hasBundle(): Boolean {
    return bundle.isNotEmpty()
  }

  /**
   * Set the client's secret
   */
  fun setSecret(value: String): KnishIOClient {
    secret = value
    bundle = Crypto.generateBundleHash(value)
    if (secretStorage == null) {
      val memStorage = MemorySecretStorageProvider()
      memStorage.storeSecret(bundle, value)
      secretStorage = memStorage
    } else {
      secretStorage?.storeSecret(bundle, value)
    }
    return this
  }

  /**
   * Sets the secret storage provider and optionally associates an active bundle hash
   */
  @JvmOverloads
  fun setSecretStorage(storage: SecretStorageProvider, bundleHash: String? = null): KnishIOClient {
    secretStorage = storage
    if (bundleHash != null) {
      bundle = bundleHash
    }
    return this
  }

  /**
   * Returns the current secret storage provider
   */
  fun getSecretStorage(): SecretStorageProvider? {
    return secretStorage
  }

  /**
   * Asynchronously or synchronously retrieves the secret from storage or returns in-memory secret
   */
  @JvmOverloads
  fun retrieveSecret(options: StorageOptions = StorageOptions()): String? {
    if (secret.isNotEmpty()) {
      return secret
    }
    if (secretStorage != null && bundle.isNotEmpty()) {
      return secretStorage?.retrieveSecret(bundle, options)
    }
    return null
  }

  /**
   * The secret for this session: the in-memory one, else the one the secret storage provider
   * unwraps for the active bundle (not cached in memory).
   */
  @Throws(UnauthenticatedException::class)
  fun getSecret(): String {
    return retrieveSecret()?.takeIf { it.isNotEmpty() }
      ?: throw UnauthenticatedException("KnishIOClient::getSecret() - Unable to find a stored secret!")
  }

  /**
   * Returns the bundle hash for this session
   */
  @Throws(UnauthenticatedException::class)
  fun bundle(): String {
    if (bundle.isEmpty()) {
      throw UnauthenticatedException("KnishIOClient::bundle() - Unable to find a stored bundle!")
    }

    return bundle
  }

  /**
   * Retrieves this session's remainder wallet
   */
  fun remainderWallet(): Wallet? {
    return remainderWallet
  }

  /**
   * Builds a new instance of the provided Query class
   */
  fun <T : KClass<*>> createQuery(queryClass: T): IQuery {
    return queryClass.primaryConstructor?.call(client()) as? IQuery ?: throw CodeException("invalid Query")
  }

  /**
   * Requests an authorization token from the node endpoint, for [cellSlug] or, when it is omitted,
   * for the current cell. See [authorize].
   */
  @JvmOverloads
  fun requestAuthToken(
    secret: String? = null,
    seed: String? = null,
    cellSlug: String? = null,
    encrypt: Boolean = false
  ): AuthToken {
    val _secret = secret ?: seed?.let { Crypto.generateSecret(it) } ?: retrieveSecret()

    return authorize(_secret, cellSlug, encrypt)
  }

  fun setAuthToken(authToken: AuthToken) {
    val uriKey = uri()
    val previous = authTokenObjects[uriKey]
    authTokenObjects[uriKey] = authToken
    try {
      client.setAuthData(authToken.getAuthData())
    } catch (e: CodeException) {
      // A token whose validator key the pin refused is not kept for later requests.
      authTokenObjects[uriKey] = previous
      throw e
    }
    this.authToken = authToken
  }

  fun getAuthToken(): AuthToken? {
    return authToken
  }

  fun setCellSlug(cellSlug: String?) {
    this.cellSlug = cellSlug
  }

  private fun getGuestAuthToken(encrypt: Boolean = false): AuthToken {
    val wallet = Wallet(Crypto.generateSecret(), "AUTH", mlkemParameterSet = mlkemParameterSet, otsVersion = otsVersion)
    val query = createQuery(MutationRequestAuthorizationGuest::class) as MutationRequestAuthorizationGuest
    val response = query.execute(AccessTokenMutationVariable(cellSlug, wallet.pubkey, encrypt)) as ResponseRequestAuthorizationGuest

    val payload = response.payload()?.takeIf { response.success() }
      ?: throw UnauthenticatedException("Authorization attempt rejected by ledger. Reason: ${response.reason()}")

    return AuthToken.create(payload, wallet, encrypt)
  }

  private fun getProfileAuthToken(secret: String, encrypt: Boolean = false): AuthToken {
    // A secret of the storage-backed active bundle is already stored: re-storing would re-seal it
    // with default StorageOptions (hardware providers refuse that) and keep it in cleartext.
    if (secretStorage == null || Crypto.generateBundleHash(secret) != bundle) {
      setSecret(secret)
    }

    // A returning identity signs from its ContinuID pointer with the USER wallet registered there,
    // so validator 0.5.0+ marks the token proven (unproven tokens are guests on permissioned and
    // private cells). No pointer → genesis/first login from a fresh AUTH wallet.
    val pointerWallet = continuIdAuthWallet(secret)
    if (pointerWallet != null) {
      val response = proposeAuthorization(secret, pointerWallet, encrypt)
      if (response.success()) {
        log("KnishIOClient::getProfileAuthToken() - token pointer-signed from ContinuID position ${pointerWallet.position}")
        return AuthToken.create(response.payload()!!, response.wallet(), encrypt)
      }
      if (response.status() != "rejected") {
        throw InvalidResponseException("The ledger accepted the login molecule but returned no session token")
      }
      // One fallback only, and only after a definitive rejection (a lost reply raises
      // UnknownOutcomeException above): testnet allows 3 auths/min/IP, so a login sends at most
      // two molecules.
      System.err.println("KnishIOClient::getProfileAuthToken() - WARNING: pointer-signed authorization rejected (${response.reason()}); falling back to an AUTH wallet")
    }

    val response = proposeAuthorization(secret, Wallet(secret, "AUTH", mlkemParameterSet = mlkemParameterSet, otsVersion = otsVersion), encrypt)
    log("KnishIOClient::getProfileAuthToken() - token signed from a fresh AUTH wallet (${if (pointerWallet == null) "no ContinuID pointer" else "pointer fallback"})")

    val payload = response.payload()?.takeIf { response.success() }
      ?: throw rejectedLogin(response)

    return AuthToken.create(payload, response.wallet(), encrypt)
  }

  /**
   * The USER wallet registered at the bundle's ContinuID pointer, derived from [secret] at the OTS
   * version its ledger address was derived at, or null when the identity has no pointer yet.
   */
  private fun continuIdAuthWallet(secret: String): Wallet? = continuIdHead { secret }?.let {
    Wallet(secret, "USER", it.position, mlkemParameterSet = mlkemParameterSet, otsVersion = it.otsVersion)
  }

  /**
   * Sets the OTS version of one of this client's own wallets returned by the ledger, from the
   * address it was derived at; the client's version when the wallet has no position or address.
   */
  private fun bindOwnWalletOtsVersion(wallet: Wallet): Wallet {
    val position = wallet.position
    val address = wallet.address
    if (position.isNullOrEmpty() || address.isNullOrEmpty()) {
      wallet.otsVersion = otsVersion
      return wallet
    }
    val detected = Wallet.detectOtsVersion(getSecret(), wallet.token, position, address, otsVersion)
      ?: error("KnishIO: wallet $address is not derived from this secret at position $position under OTS version 1 or 2.")
    wallet.otsVersion = detected
    return wallet
  }

  private fun rejectedLogin(response: ResponseRequestAuthorization) =
    UnauthenticatedException("Authorization attempt rejected by ledger. Reason: ${response.reason()}").apply { attached = response.handle }

  private fun proposeAuthorization(secret: String, wallet: Wallet, encrypt: Boolean): ResponseRequestAuthorization {
    // The source wallet (AUTH, or the USER wallet at the ContinuID pointer) signs the U-atom;
    // createMolecule's default USER remainder registers the next ContinuID position.
    val molecule = createMolecule(secret, wallet)
    val query = createMoleculeMutation(MutationRequestAuthorization::class, molecule) as MutationRequestAuthorization
    // Its USER remainder is not a head to sign from, whatever becomes of the login.
    lastMoleculeQuery = null

    // PQ-transport (cycle 162): convey the source wallet's ML-KEM public key as a SIGNED
    // `walletPubkey` meta on the U-atom (initAuthorization → finalMetas → sign), so the
    // validator can encrypt CipherHash responses back to THIS wallet (the one the client
    // decrypts with). Signed → tamper-proof. Only when present (PQ-capable wallet).
    val authMeta = mutableListOf(MetaData("encrypt", if (encrypt) "true" else "false"))
    wallet.pubkey?.takeIf { it.isNotEmpty() }?.let {
      authMeta.add(MetaData("walletPubkey", it))
    }
    query.fillMolecule(authMeta)

    return query.execute(MoleculeMutationVariable(query.molecule() !!)) as ResponseRequestAuthorization
  }

  private fun log(message: String) {
    if (logging) {
      println(message)
    }
  }

  /**
   * Logs in: with [secret], or as a guest when it is null. [cellSlug] becomes the client's cell for
   * the login and every later molecule; omit it to keep the current one. Changing the cell drops
   * the sessions of the previous cell, also when the login then fails.
   *
   * @throws UnauthenticatedException when the ledger rejects the login.
   * @throws InvalidResponseException when the identity's ContinuID head cannot be read; nothing is
   *   signed or sent then.
   * @throws UnknownOutcomeException when the reply to the login molecule is lost: resolve its handle
   *   with [resolveOutcome] before logging in again. Also when another molecule was already signed at
   *   the ContinuID head; nothing is signed then.
   * @throws HttpStatusException when the validator refused the login before executing it. When the
   *   login was signed from the ContinuID head, [resubmit] its handle, then log in again.
   * @throws UnsentMoleculeException when the login could not be sent; the same applies.
   */
  @JvmOverloads
  fun authorize(
    secret: String? = null,
    cellSlug: String? = null,
    encrypt: Boolean = false
  ): AuthToken {
    authInProcess = true

    try {
      if (cellSlug != null && cellSlug != this.cellSlug) {
        this.cellSlug = cellSlug
        authTokenObjects.keys.forEach { authTokenObjects[it] = null }
        authToken = null
        client.clearAuthData()
      }

      val authToken = when (secret) {
        null -> getGuestAuthToken(encrypt)
        else -> getProfileAuthToken(secret, encrypt)
      }

      setAuthToken(authToken)
      switchEncryption(encrypt)

      return authToken
    } finally {
      authInProcess = false
    }
  }

  /**
   * Uses the supplied Mutation class to build a new tailored Molecule
   */
  @JvmOverloads
  fun <T : KClass<*>> createMoleculeMutation(
    mutationClass: T,
    molecule: Molecule? = null
  ): MutationProposeMolecule {

    // If you don't supply the molecule, we'll generate one for you
    val newOrExistingMolecule = molecule ?: createMolecule()
    SpentPositions.requireFree(
      newOrExistingMolecule.bundle ?: newOrExistingMolecule.sourceWallet.bundle,
      newOrExistingMolecule.sourceWallet.position,
      newOrExistingMolecule.molecularHash
    )

    // Stay on the validator the molecule was prepared with when it has a session: picking another
    // could log in there, which signs from the very head this molecule is about to sign from.
    val httpClient = if (authTokenObjects[uri()] != null) client else client()
    val mutation =
      mutationClass.primaryConstructor?.call(httpClient, newOrExistingMolecule) ?: throw CodeException("invalid Mutation")

    if (mutation !is MutationProposeMolecule) {
      throw CodeException("${mutationClass.simpleName}::createMoleculeMutation() - This method only accepts MutationProposeMolecule!")
    }

    lastMoleculeQuery = mutation

    return mutation
  }

  /**
   * Instantiates a new Molecule and prepares this client session to operate on it. Signing it
   * reserves its position: no client of this process then signs another molecule there.
   */
  @JvmOverloads
  fun createMolecule(
    secret: String? = null,
    sourceWallet: Wallet? = null,
    remainderWallet: Wallet? = null
  ): Molecule {
    val currentSecret = secret ?: (if (this.secret.isNotEmpty()) this.secret else retrieveSecret()) ?: getSecret()
    val currentBundle = Crypto.generateBundleHash(currentSecret)
    var signingWallet = sourceWallet

    // Continue the ContinuID chain from this client's last accepted molecule without a head read
    // (see submit()), if that molecule was this identity's.
    if (signingWallet == null) {
      signingWallet = client.acceptedHead?.takeIf { it.bundle == currentBundle }
    }

    // Unable to use last remainder wallet; Figure out what wallet to use:
    if (signingWallet == null) {
      signingWallet = sourceWallet()
    }

    SpentPositions.requireFree(currentBundle, signingWallet.position)

    // Set the remainder wallet for the next transaction: a USER wallet (JS createMolecule), never
    // below the client's OTS version, so a client set to v2 moves the identity's ContinuID head to v2
    val nextWallet = remainderWallet ?: Wallet.create(
      currentSecret, "USER", signingWallet.batchId, signingWallet.characters,
      mlkemParameterSet = mlkemParameterSet, otsVersion = maxOf(signingWallet.otsVersion, otsVersion)
    )

    this.remainderWallet = nextWallet

    val molecule = Molecule(
      currentSecret, signingWallet, nextWallet, cellSlug, mlkemParameterSet = mlkemParameterSet,
      minOtsVersion = otsVersion
    )
    if (hasBundle()) {
      molecule.bundle = bundle()
    }
    return client.guardSigning(molecule, check = false)
  }

  /**
   * The identity's USER ContinuID head as the ledger reports it, at the OTS version its address was
   * derived at, or null when the ledger states that the identity has none. Every signing path goes
   * through here: a head that cannot be read, or is not this identity's, is an error and never a
   * reason to sign from a fresh position.
   */
  private fun continuIdHead(secret: () -> String): Wallet? {
    val bundleHash = bundle()
    val response = try {
      queryContinuId(bundleHash, "USER")
    } catch (e: UnsentMoleculeException) {
      // Not the head read: the login before it could not be sent.
      throw e
    } catch (e: HttpStatusException) {
      if (e.handle != null) {
        // Not the head read: the login before it was refused.
        throw e
      }
      throw InvalidResponseException("The ContinuID head could not be read: ${e.message}", e)
    } catch (e: BaseException) {
      throw e
    } catch (e: InterruptedException) {
      throw e
    } catch (e: Exception) {
      throw InvalidResponseException("The ContinuID head could not be read", e)
    }
    val head = response.userHead(bundleHash) ?: return null
    head.otsVersion = Wallet.detectOtsVersion(secret(), "USER", head.position !!, head.address !!, otsVersion)
      ?: throw InvalidResponseException("KnishIO: wallet ${head.address} is not derived from this secret at position ${head.position} under OTS version 1 or 2.")
    return head
  }

  /**
   * Retrieves this session's wallet used for signing the next Molecule: the identity's ContinuID
   * head, or a wallet at a fresh position when the ledger states that it has none.
   *
   * @throws InvalidResponseException when the head cannot be read or is not this identity's.
   */
  @Throws(InvalidResponseException::class)
  fun sourceWallet(): Wallet {
    continuIdHead(::getSecret)?.let { return it }
    // Genesis: Wallet(secret) is a USER wallet at a random position.
    if (hasSecret()) {
      val sec = if (secret.isNotEmpty()) secret else retrieveSecret()
      if (!sec.isNullOrEmpty()) {
        return Wallet(sec, mlkemParameterSet = mlkemParameterSet, otsVersion = otsVersion)
      }
    }
    return Wallet(mlkemParameterSet = mlkemParameterSet, otsVersion = otsVersion)
  }

  /**
   * Queries the ledger for the next ContinuId wallet
   */
  @JvmOverloads
  fun queryContinuId(bundle: String, token: String = "USER"): ResponseContinuId {
    val query = createQuery(QueryContinuId::class) as QueryContinuId
    return query.execute(ContinuIdVariable(bundle, token)) as ResponseContinuId
  }

  /**
   * Retrieves the balance wallet for a specified Knish.IO identity and token slug. [type]
   * `"buffer"` selects the identity's buffer wallet; null selects its regular wallet.
   */
  @JvmOverloads
  fun queryBalance(
    token: String,
    bundle: String? = null,
    type: String? = null
  ): ResponseBalance {
    // Execute query with either the provided bundle hash or the active client's bundle.
    // Default to the client's own bundle when none is given (the documented contract + cross-SDK
    // parity: JS/TS/Python/PHP/C++ all self-scope a bundle-less queryBalance). Passing null sent
    // bundleHash:null to the validator -> a token-global query that returns an arbitrary wallet
    // (a stale-read footgun; e.g. a multi-recipient claimant read back another bundle's unit).
    val query = createQuery(QueryBalance::class) as QueryBalance
    return query.execute(BalanceVariable(token = token, bundleHash = bundle ?: bundle(), type = type)) as ResponseBalance
  }

  /**
   * Retrieves metadata for the given metaType and provided parameters. [latest] defaults to
   * `true` (only the newest value per key), and is sent as `latest == true`, as JS `queryMeta` does.
   */
  @JvmOverloads
  fun queryMeta(
    metaType: String? = null,
    metaIds: List<String> = listOf(),
    keys: List<String> = listOf(),
    values: List<String> = listOf(),
    latest: Boolean? = true,
    latestMetas: Boolean? = null,
    filter: List<MetaFilter> = listOf(),
    queryArgs: QueryArgs? = null,
    count: String? = null,
    countBy: String? = null
  ): ResponseMetaType.Response? {
    val response = (createQuery(QueryMetaType::class) as QueryMetaType).execute(
      MetaTypeVariable(
        metaType = metaType,
        metaIds = metaIds,
        keys = keys,
        values = values,
        latest = latest == true,
        latestMetas = latestMetas,
        filter = filter,
        queryArgs = queryArgs,
        count = count,
        countBy = countBy
      )
    ) as ResponseMetaType

    return response.payload()
  }


  /**
   * Retrieves metadata for the given metaType and provided parameters
   */
  @JvmOverloads
  fun queryMetaInstance(
    metaType: String,
    metaId: String? = null,
    key: String? = null,
    value: String? = null,
    latest: Boolean? = null,
    filter: List<MetaFilter>? = null
  ): List<MetaType>? {

    val query = createQuery(QueryMetaType::class) as QueryMetaType
    val variables = MetaTypeVariable(metaType)

    metaId?.let {
      variables.metaIds = listOf(it)
    }
    key?.let {
      variables.keys = listOf(it)
    }
    value?.let {
      variables.values = listOf(it)
    }
    latest?.let {
      variables.latest = it
    }
    filter?.let {
      variables.filter = it
    }

    val response = query.execute(variables) as ResponseMetaType

    return response.data()
  }

  /**
   * Query batch to get cascading meta instances by batchID
   */
  fun queryBatch(batchId: String): ResponseBatch {
    val query = createQuery(QueryBatch::class) as QueryBatch
    return query.execute(BatchVariable(batchId)) as ResponseBatch
  }

  /**
   * Query batch history to get cascading meta instances by batchID
   */
  fun queryBatchHistory(batchId: String): ResponseBatchHistory {
    val query = createQuery(QueryBatchHistory::class) as QueryBatchHistory
    return query.execute(BatchHistoryVariable(batchId)) as ResponseBatchHistory
  }

  /**
   * Queries the ledger to retrieve a list of active sessions for the given MetaType
   */
  @JvmOverloads
  fun queryActiveSession(
    bundleHash: String? = null,
    metaType: String? = null,
    metaId: String? = null
  ): ResponseActiveSession {
    val query = createQuery(QueryActiveSession::class) as QueryActiveSession
    return query.execute(ActiveSessionVariable(bundleHash, metaType, metaId)) as ResponseActiveSession
  }

  /**
   * Retrieves a list of your active wallets (unspent)
   */
  @JvmOverloads
  fun queryWallets(
    bundle: String? = null,
    token: String? = null,
    unspent: Boolean? = null
  ): List<Wallet> {
    val walletQuery = createQuery(QueryWalletList::class) as QueryWalletList

    val response = walletQuery.execute(
      WalletListVariable(bundleHash = bundle, token = token, unspent = unspent)
    ) as ResponseWalletList

    return response.getWallets()
  }

  /**
   * Retrieves a list of your shadow wallets (balance, but no keys)
   */
  @JvmOverloads
  fun queryShadowWallets(
    token: String = "KNISH",
    bundle: String? = null
  ): List<Wallet> {
    val shadowWalletQuery = createQuery(QueryWalletList::class) as QueryWalletList
    val response = shadowWalletQuery.execute(
      WalletListVariable(bundleHash = bundle ?: bundle(), token = token)
    ) as ResponseWalletList

    return response.payload().filter { it.isShadow() }
  }

  @JvmOverloads
  fun queryBundleRaw(
    bundle: String? = null,
    key: String? = null,
    value: String? = null,
    latest: Boolean = true
  ): ResponseWalletBundle {
    val query = createQuery(QueryWalletBundle::class) as QueryWalletBundle

    return query.execute(
      WalletBundleVariable(
        bundleHash = bundle ?: bundle(), key = key, value = value, latest = latest
      )
    ) as ResponseWalletBundle
  }

  /**
   * Retrieves your wallet bundle's metadata from the ledger
   */
  @JvmOverloads
  fun queryBundle(
    bundle: String? = null,
    key: String? = null,
    value: String? = null,
    latest: Boolean = true
  ): Map<String, WalletBundle> {
    return queryBundleRaw(bundle, key, value, latest).payload()
  }

  /**
   * Builds and executes a molecule to issue a new Wallet on the ledger
   */
  fun createWallet(token: String): ResponseProposeMolecule {
    val newWallet = Wallet(getSecret(), token, mlkemParameterSet = mlkemParameterSet, otsVersion = otsVersion)
    val query = createMoleculeMutation(MutationCreateWallet::class) as MutationCreateWallet

    query.fillMolecule(newWallet)

    return submit(query)
  }

  /**
   * Builds and executes a molecule to issue a new token on the ledger
   */
  @JvmOverloads
  fun createToken(
    token: String,
    amount: Number? = null,
    meta: MutableList<MetaData> = mutableListOf(),
    batchId: String? = null,
    units: MutableList<TokenUnit> = mutableListOf()
  ): ResponseProposeMolecule {
    val fungibility = meta.firstOrNull { it.key == "fungibility" }?.value
    var tokenAmount: Number = amount ?: 0

    // Stackable tokens carry a batch ID in their meta (JS createToken)
    if (fungibility == "stackable") {
      meta.putMeta("batchId", batchId ?: Crypto.generateBatchId())
    }

    // Token units (nonfungible or stackable)
    if (fungibility in listOf("nonfungible", "stackable") && units.isNotEmpty()) {

      // Tokens with unit IDs must not use decimals
      if ((meta.firstOrNull { it.key == "decimals" }?.value?.toDoubleOrNull() ?: 0.0) > 0) {
        throw StackableUnitDecimalsException()
      }

      // Can't create units AND provide amount
      if (amount != null && amount.toDouble() > 0) {
        throw StackableUnitAmountException()
      }

      // Calculating amount based on unit IDs
      tokenAmount = units.size
      meta.putMeta("splittable", "1")
      meta.putMeta("decimals", "0")
      // [id, name, metas] triples, as every other unit operation sends them
      meta.putMeta("tokenUnits", Wallet.tokenUnitsJson(units))
    }

    // Creating the wallet that will receive the new tokens; JS gives it the caller's batch ID
    val recipientWallet = Wallet(getSecret(), token, batchId = batchId, mlkemParameterSet = mlkemParameterSet, otsVersion = otsVersion)
    val query = createMoleculeMutation(MutationCreateToken::class) as MutationCreateToken

    query.fillMolecule(recipientWallet, tokenAmount, meta)

    return submit(query)
  }

  /**
   * Builds and executes a molecule to convey new metadata to the ledger
   */
  @JvmOverloads
  fun createMeta(
    metaType: String,
    metaId: String,
    meta: MutableList<MetaData> = mutableListOf()
  ): ResponseProposeMolecule {
    val query = createMoleculeMutation(
      MutationCreateMeta::class, createMolecule(getSecret(), sourceWallet())
    ) as MutationCreateMeta

    query.fillMolecule(metaType, metaId, meta)

    return submit(query)
  }

  /**
   * Builds and executes a molecule to create a new identifier on the ledger
   */
  fun createIdentifier(
    type: String,
    contact: String,
    code: String
  ): ResponseProposeMolecule {
    val query = createMoleculeMutation(MutationCreateIdentifier::class) as MutationCreateIdentifier

    query.fillMolecule(type, contact, code)

    return submit(query)
  }

  /**
   * Builds and executes a Molecule that requests token payment from the node for wallet [to]
   * (the node is given its position and bundle), or for this client's own bundle when [to] is null.
   */
  @JvmOverloads
  fun requestTokens(
    token: String,
    to: Wallet? = null,
    amount: Number? = null,
    units: MutableList<TokenUnit> = mutableListOf(),
    meta: MutableList<MetaData> = mutableListOf(),
    batchId: String? = null
  ): ResponseProposeMolecule {
    return requestTokensFor(token, to, amount, units, meta, batchId)
  }

  /**
   * Builds and executes a Molecule that requests token payment from the node. [to] is a bundle
   * hash, or a secret from which a new recipient wallet is derived; empty requests tokens for this
   * client's own bundle. Omit [to] (the `Wallet?` overload) to request for the own bundle.
   */
  @JvmOverloads
  fun requestTokens(
    token: String,
    to: String,
    amount: Number? = null,
    units: MutableList<TokenUnit> = mutableListOf(),
    meta: MutableList<MetaData> = mutableListOf(),
    batchId: String? = null
  ): ResponseProposeMolecule {
    return requestTokensFor(token, to.takeIf { it.isNotEmpty() }, amount, units, meta, batchId)
  }

  /** JS `requestTokens`: unit meta first, then the recipient's `position`/`bundle`. */
  private fun requestTokensFor(
    token: String,
    to: Any?,
    amount: Number?,
    units: MutableList<TokenUnit>,
    meta: MutableList<MetaData>,
    batchId: String?
  ): ResponseProposeMolecule {
    var requestedAmount = amount ?: 0

    // Calculate amount & set meta key
    if (units.isNotEmpty()) {

      // Can't move stackable units AND provide amount
      if (requestedAmount.toDouble() > 0) {
        throw StackableUnitAmountException()
      }

      // Calculating amount based on Unit IDs; JS writes JSON.stringify(units)
      requestedAmount = units.size
      meta.putMeta("tokenUnits", jsonFormat.encodeToString(units))
    }

    // A recipient given as a secret becomes a wallet derived from it
    val recipient = if (to is String && !Wallet.isBundleHash(to)) {
      Wallet.create(to, token, mlkemParameterSet = mlkemParameterSet, otsVersion = otsVersion)
    } else {
      to
    }

    val (metaType, metaId) = when (recipient) {
      // A wallet recipient: help the node triangulate it by its position and bundle hash
      is Wallet -> {
        meta.putMeta("position", recipient.position)
        meta.putMeta("bundle", recipient.bundle)
        "wallet" to recipient.address
      }
      is String -> "walletBundle" to recipient
      // No recipient, so request tokens for ourselves
      else -> "walletBundle" to bundle()
    }

    val query = createMoleculeMutation(MutationRequestTokens::class) as MutationRequestTokens

    query.fillMolecule(token, requestedAmount, metaType, metaId, meta, batchId)

    return submit(query)
  }

  /** Sets meta [key] to [value], keeping the key's position when it is already present. */
  private fun MutableList<MetaData>.putMeta(key: String, value: String?) {
    firstOrNull { it.key == key }?.let { it.value = value } ?: add(MetaData(key, value))
  }

  /**
   * Creates and executes a Molecule that assigns keys to an unclaimed shadow wallet. Without a
   * [batchId] it claims the first shadow wallet `queryWallets` lists for [token] in this bundle.
   *
   * @throws WalletShadowException when no [batchId] is given and the bundle has no shadow wallet
   *   for [token].
   */
  @JvmOverloads
  @Throws(WalletShadowException::class)
  fun claimShadowWallet(
    token: String,
    batchId: String? = null,
    molecule: Molecule? = null
  ): ResponseProposeMolecule {
    val claimBatchId = batchId ?: queryWallets(bundle = bundle(), token = token).firstOrNull { it.isShadow() }?.batchId
      ?: throw WalletShadowException("KnishIOClient::claimShadowWallet() - No shadow wallets found for token $token")
    val query = createMoleculeMutation(MutationClaimShadowWallet::class, molecule) as MutationClaimShadowWallet

    query.fillMolecule(token, claimBatchId, otsVersion)

    return submit(query)
  }

  /**
   * Creates and executes a Molecule that moves tokens from one user to another
   */
  @JvmOverloads
  fun transferToken(
    recipient: Wallet,
    token: String,
    amount: Number,
    units: MutableList<TokenUnit> = mutableListOf(),
    batchId: String? = null,
    sourceWallet: Wallet? = null
  ): ResponseProposeMolecule {
    val signingWallet = sourceWallet ?: queryBalance(token).payload()?.let { bindOwnWalletOtsVersion(it) }
    var transferAmount = amount

    // Calculate amount & set meta key
    if (units.isNotEmpty()) {

      // Can't move stackable units AND provide amount
      if (transferAmount.toDouble() > 0) {
        throw StackableUnitAmountException()
      }

      transferAmount = units.size
    }

    // Do you have enough tokens?
    if (signingWallet == null || signingWallet.balance < transferAmount.toDouble()) {
      throw TransferBalanceException()
    }

    // Compute the batch ID for the recipient
    // (typically used by stackable tokens)
    batchId?.let {
      recipient.batchId = batchId
    } ?: recipient.initBatchId(signingWallet)

    remainderWallet = Wallet.create(
      getSecret(), token, characters = signingWallet.characters, mlkemParameterSet = mlkemParameterSet,
      otsVersion = maxOf(signingWallet.otsVersion, otsVersion)
    )

    remainderWallet !!.initBatchId(signingWallet, true)

    // Token units splitting
    signingWallet.splitUnits(units, remainderWallet !!, recipient)

    // Build the molecule itself
    val molecule = createMolecule(sourceWallet = signingWallet, remainderWallet = remainderWallet)
    val query = createMoleculeMutation(MutationTransferTokens::class, molecule) as MutationTransferTokens

    query.fillMolecule(recipient, transferAmount)

    return submit(query)
  }

  /**
   * Creates and executes a Molecule that moves tokens from one user to another
   */
  @JvmOverloads
  fun transferToken(
    recipient: String,
    token: String,
    amount: Number,
    units: MutableList<TokenUnit> = mutableListOf(),
    batchId: String? = null,
    sourceWallet: Wallet? = null
  ): ResponseProposeMolecule {
    var recipientWallet = queryBalance(token, recipient).payload()

    if (recipientWallet == null) {
      recipientWallet = Wallet.create(recipient, token, mlkemParameterSet = mlkemParameterSet, otsVersion = otsVersion)
    }

    return transferToken(recipientWallet, token, amount, units, batchId, sourceWallet)
  }

  /**
   * Creates and executes a Molecule that funds N recipients from a single source in ONE molecule
   * (multi-recipient sibling of transferToken). Each recipient gets its own subset of stackable
   * units (or a fungible amount); a remainder returns the rest to the sender.
   */
  @JvmOverloads
  fun transferTokens(
    token: String,
    recipients: List<TransferRecipient>,
    sourceWallet: Wallet? = null
  ): ResponseProposeMolecule {
    val signingWallet = sourceWallet ?: queryBalance(token).payload()?.let { bindOwnWalletOtsVersion(it) }
    ?: throw TransferBalanceException()

    // Per-recipient amount: stackable -> unit count; fungible -> explicit amount (never both)
    val amounts: List<Number> = recipients.map { recipient ->
      if (recipient.units.isNotEmpty()) {
        if ((recipient.amount?.toDouble() ?: 0.0) > 0) {
          throw StackableUnitAmountException()
        }
        recipient.units.size
      } else {
        recipient.amount ?: 0
      }
    }
    val total = amounts.sumOf { it.toDouble() }

    // Do you have enough tokens?
    if (signingWallet.balance < total) {
      throw TransferBalanceException()
    }

    // A shadow recipient wallet per destination + a distinct batch id
    val recipientWallets = recipients.map { recipient ->
      Wallet.create(recipient.bundleHash, token, mlkemParameterSet = mlkemParameterSet).also { rw ->
        recipient.batchId?.let { rw.batchId = it } ?: rw.initBatchId(signingWallet)
      }
    }

    remainderWallet = Wallet.create(
      getSecret(), token, characters = signingWallet.characters, mlkemParameterSet = mlkemParameterSet,
      otsVersion = maxOf(signingWallet.otsVersion, otsVersion)
    )
    remainderWallet !!.initBatchId(signingWallet, true)

    // Stackable (NFT): partition the source's tokenUnits across source (SENT union), each recipient
    // (its subset), and remainder (KEPT) before the molecule is built. No-op for fungible.
    if (recipients.any { it.units.isNotEmpty() }) {
      signingWallet.splitUnitsMulti(recipients.map { it.units }, recipientWallets, remainderWallet !!)
    }

    val molecule = createMolecule(sourceWallet = signingWallet, remainderWallet = remainderWallet)
    val query = createMoleculeMutation(MutationTransferTokens::class, molecule) as MutationTransferTokens

    query.fillMoleculeMulti(recipientWallets, amounts)

    return submit(query)
  }

  /**
   * Builds and executes a molecule to destroy the specified Token units
   */
  @JvmOverloads
  fun burnTokens(
    token: String,
    amount: Number = 0,
    units: MutableList<TokenUnit> = mutableListOf(),
    sourceWallet: Wallet? = null
  ): ResponseProposeMolecule {
    // Resolve the signing wallet ONCE (the passed source, else the on-ledger balance wallet).
    // Every downstream use must be this resolved wallet — referencing the nullable `sourceWallet`
    // param NPEs when the caller omits it (the common burnTokens(token, amount) call). Mirrors
    // transferToken's resolve-once pattern.
    val signingWallet = sourceWallet ?: queryBalance(token).payload()?.let { bindOwnWalletOtsVersion(it) }
      ?: throw TransferBalanceException()
    val remainderWallet = Wallet.create(
      getSecret(), token, characters = signingWallet.characters, mlkemParameterSet = mlkemParameterSet,
      otsVersion = maxOf(signingWallet.otsVersion, otsVersion)
    )
    var burnAmount = amount

    remainderWallet.initBatchId(signingWallet, true)

    // Calculate amount & set meta key
    if (units.isNotEmpty()) {

      // Can't burn stackable units AND provide amount
      if (burnAmount.toDouble() > 0) {
        throw StackableUnitAmountException()
      }

      // Calculating amount based on Unit IDs
      burnAmount = units.size

      // Token units splitting
      signingWallet.splitUnits(units, remainderWallet)
    }

    // Burn tokens
    val molecule = createMolecule(null, signingWallet, remainderWallet)

    val query = createMoleculeMutation(MutationProposeMolecule::class, molecule)

    molecule.burnToken(burnAmount)
    molecule.sign()

    return submit(query)
  }

  /**
   * Replenishes the supply of [token], a token this identity created with supply `infinite` or
   * `replenishable` (contract 9.1): a C atom with `action` = `add` plus the ContinuID atom, signed
   * by the USER wallet. Fungible: [amount] > 0. Stackable: the new [units] (their count is the
   * amount). The identity's wallet for [token] is credited, or a new one when it holds none.
   *
   * @throws StackableUnitAmountException for a stackable wallet without [units], or [units] with a
   *   different [amount].
   * @throws NegativeAmountException when the replenished amount is not positive.
   */
  @JvmOverloads
  @Throws(StackableUnitAmountException::class, NegativeAmountException::class)
  fun replenishToken(
    token: String,
    amount: Number? = null,
    units: MutableList<TokenUnit> = mutableListOf()
  ): ResponseProposeMolecule {
    val creditedWallet = queryBalance(token).payload()?.let { bindOwnWalletOtsVersion(it) }
      ?: Wallet.create(getSecret(), token, mlkemParameterSet = mlkemParameterSet, otsVersion = otsVersion)

    // A wallet that holds units is stackable: its supply grows by new units, never by a bare amount.
    if (units.isEmpty() && creditedWallet.hasTokenUnits()) {
      throw StackableUnitAmountException("KnishIOClient::replenishToken() - Stackable token $token is replenished with new units")
    }

    val query = createMoleculeMutation(MutationProposeMolecule::class)
    query.molecule() !!.apply {
      replenishTokens(amount, token, creditedWallet, units)
      sign()
    }

    return submit(query)
  }

  /**
   * Fuses the units [fusedTokenUnitIds] (at least two) of the stackable token [tokenSlug] held by
   * this identity into one new unit [newTokenUnit] (contract 9.2), delivered to [bundleHash]: the
   * caller's own bundle by default. The fused units leave circulation; the validator records them
   * in the new unit's `fusedTokenUnits` meta.
   *
   * @throws TransferBalanceException for fewer than two units, a unit this identity does not hold,
   *   a new unit id it already holds, or no wallet for [tokenSlug].
   */
  @JvmOverloads
  @Throws(TransferBalanceException::class)
  fun fuseToken(
    tokenSlug: String,
    newTokenUnit: TokenUnit,
    fusedTokenUnitIds: List<String>,
    bundleHash: String? = null,
    sourceWallet: Wallet? = null
  ): ResponseProposeMolecule {
    val signingWallet = sourceWallet ?: queryBalance(tokenSlug).payload()?.let { bindOwnWalletOtsVersion(it) }
      ?: throw TransferBalanceException()

    val recipientBundle = bundleHash ?: bundle()
    val recipientWallet = if (recipientBundle == bundle()) {
      Wallet.create(getSecret(), tokenSlug, mlkemParameterSet = mlkemParameterSet, otsVersion = otsVersion)
    } else {
      queryBalance(tokenSlug, recipientBundle).payload()
        ?: Wallet.create(recipientBundle, tokenSlug, mlkemParameterSet = mlkemParameterSet)
    }
    recipientWallet.initBatchId(signingWallet)

    remainderWallet = Wallet.create(
      getSecret(), tokenSlug, characters = signingWallet.characters, mlkemParameterSet = mlkemParameterSet,
      otsVersion = maxOf(signingWallet.otsVersion, otsVersion)
    )
    remainderWallet !!.initBatchId(signingWallet, true)

    val molecule = createMolecule(sourceWallet = signingWallet, remainderWallet = remainderWallet)
    val query = createMoleculeMutation(MutationProposeMolecule::class, molecule)

    molecule.fuseToken(fusedTokenUnitIds, newTokenUnit, recipientWallet)
    molecule.sign()

    return submit(query)
  }

  /**
   * Fuses [fusedTokenUnitIds] into a new unit whose id and name are [newTokenUnitId].
   */
  @JvmOverloads
  @Throws(TransferBalanceException::class)
  fun fuseToken(
    tokenSlug: String,
    newTokenUnitId: String,
    fusedTokenUnitIds: List<String>,
    bundleHash: String? = null,
    sourceWallet: Wallet? = null
  ): ResponseProposeMolecule {
    return fuseToken(tokenSlug, TokenUnit(newTokenUnitId, newTokenUnitId), fusedTokenUnitIds, bundleHash, sourceWallet)
  }

  /**
   * Withdraws [amount] of [token] from this identity's buffer (B-isotope) wallet back to its own
   * bundle (contract 9.6): source B `-balance`, recipient V `+amount`, remainder B `+(balance -
   * amount)` at a FRESH position (a remainder at the source's consumed signing position would be
   * stranded). The source is [sourceWallet], else `Balance(token, type: "buffer")`.
   *
   * @throws TransferBalanceException when there is no buffer wallet or its balance is below [amount].
   */
  @JvmOverloads
  @Throws(TransferBalanceException::class)
  fun withdrawBufferToken(
    token: String,
    amount: Number,
    sourceWallet: Wallet? = null
  ): ResponseProposeMolecule {
    val source = sourceWallet ?: queryBalance(token, type = "buffer").payload()?.let { bindOwnWalletOtsVersion(it) }
    if (source == null || source.balance < amount.toDouble()) {
      throw TransferBalanceException()
    }

    // JS parity: withdraw `amount` from the buffer back to the caller's own bundle.
    val recipients = mapOf(bundle() to amount)

    val remainder = Wallet.create(
      getSecret(), token, characters = source.characters, mlkemParameterSet = mlkemParameterSet,
      otsVersion = maxOf(source.otsVersion, otsVersion)
    )
    remainder.initBatchId(source, true)

    val molecule = createMolecule(sourceWallet = source, remainderWallet = remainder)
    val query = createMoleculeMutation(MutationWithdrawBufferToken::class, molecule) as MutationWithdrawBufferToken

    query.fillMolecule(recipients)

    return submit(query)
  }

  /**
   * Deposits [amount] of [token] from the caller's regular balance wallet INTO a buffer
   * (B-isotope) wallet.
   *
   * Client-level wrapper over [Molecule.initDepositBuffer] (V-B-V), mirroring JS
   * `depositBufferToken` / Rust `deposit_buffer_token`: the source is the regular balance wallet
   * and the change routes to a FRESH remainder. Pass an explicit [sourceWallet] to override the
   * resolved balance wallet; [tradeRates] rides for cross-SDK API parity.
   */
  @JvmOverloads
  fun depositBufferToken(
    token: String,
    amount: Number,
    tradeRates: Map<String, Any> = emptyMap(),
    sourceWallet: Wallet? = null
  ): ResponseProposeMolecule {
    // Resolve the source (the passed wallet, else the on-ledger balance wallet).
    val source = sourceWallet ?: queryBalance(token).payload()?.let { bindOwnWalletOtsVersion(it) }
      ?: throw TransferBalanceException()

    // Deposit routes the change to a FRESH remainder (not the source, unlike withdraw).
    val remainder = Wallet.create(
      getSecret(), token, characters = source.characters, mlkemParameterSet = mlkemParameterSet,
      otsVersion = maxOf(source.otsVersion, otsVersion)
    )
    remainder.initBatchId(source, true)

    val molecule = createMolecule(sourceWallet = source, remainderWallet = remainder)
    val query = createMoleculeMutation(MutationDepositBufferToken::class, molecule) as MutationDepositBufferToken

    query.fillMolecule(amount, tradeRates)

    return submit(query)
  }

  /**
   * Sends a molecule this client built, after the SDK's own check of the signed molecule
   * ([Molecule.verify], contract 9.7). A molecule that fails it throws the check's exception and
   * is never sent: the validator would reject it after consuming the signing key (for example a
   * USER-signed molecule without its ContinuID atom). Whatever needs no signature was checked before
   * signing; here the position stays reserved, and the exception carries the handle. A caller-built molecule sent through
   * [MutationProposeMolecule.execute] directly is not checked. After a 401 the session is dropped.
   */
  private fun submit(query: MutationProposeMolecule): ResponseProposeMolecule {
    val molecule = query.molecule() ?: throw CodeException("KnishIOClient::submit() - the mutation holds no molecule")
    try {
      Molecule.verify(molecule, molecule.sourceWallet)
    } catch (e: BaseException) {
      e.attached = SpentPositions.handleOf(molecule.bundle, molecule.molecularHash)
      throw e
    }
    val response = droppingEndedSession(uri()) {
      query.execute(MoleculeMutationVariable(molecule)) as ResponseProposeMolecule
    }
    // Only a USER remainder this molecule registered (its I atom) is the next head: after a transfer,
    // fusion or buffer operation the remainder is a token wallet, which cannot sign a C or M molecule.
    client.acceptedHead = remainderWallet?.takeIf { wallet ->
      response.success() && wallet.token == "USER" &&
        molecule.atoms.any { it.isotope == 'I' && it.position == wallet.position && it.walletAddress == wallet.address }
    }
    return response
  }

  /** The validator at [uri] with the session this client holds there, if any. */
  private fun endpointOf(uri: String): Endpoint {
    val session = authTokenObjects[uri]?.getAuthData()
    return Endpoint(URI.create(uri), session?.token.orEmpty(), session?.wallet, session?.pubkey, client.encrypt)
  }

  /**
   * Asks the validator a proposal was sent to what became of it, after an [UnknownOutcomeException].
   * A molecule it refused ([HttpStatusException]) was not executed: [resubmit] that one.
   *
   * The recovery secret of [handle] authorizes the question, so it works without a session and after
   * one expired, and it also asks the validator to finish a molecule it stored but has not decided.
   * A validator without that operation is asked by molecular hash when this client has a session
   * there. This never logs in, signs or submits. The secret is sent only over https, to this
   * machine, or inside the CipherHash envelope.
   *
   * `ACCEPTED` and `REJECTED` are final, and the next write signs at the head the ledger then
   * reports; its own position is not signed again. After `PENDING` or `UNKNOWN` ask again, or [resubmit] the identical molecule. For a
   * lost login: once `ACCEPTED`, log in again; while `PENDING`, wait.
   */
  fun resolveOutcome(handle: RecoveryHandle): ProposalOutcome =
    client.resolve(handle, endpointOf(handle.uri), authTokenObjects[handle.uri] != null)

  /**
   * Sends the molecule of [handle] once more: the same signed bytes, so no position is used twice,
   * to the same validator.
   *
   * It uses the session this client holds there. Without a live one, a write is preceded by a login
   * from a new `AUTH` wallet (never from the ContinuID head, whose key the lost molecule used), and
   * that session is dropped afterwards. When this login fails, the molecule is not sent. A login
   * molecule is sent without a session. The position stays reserved for this molecule.
   *
   * @throws UnauthenticatedException when the write needs a login and this client does not hold the
   *   identity's secret, or the ledger rejects the login.
   * @throws UnknownOutcomeException when this attempt does not state the verdict either, for
   *   example because the validator already holds the molecule; use [resolveOutcome] then. When the
   *   login before it is lost, the exception carries that login's handle.
   * @throws HttpStatusException when the validator refused the request before executing it; its handle
   *   is that of the login when the login was refused. After a 401 the client drops the session the validator no longer knows, so calling again signs in.
   */
  @Throws(UnknownOutcomeException::class, HttpStatusException::class)
  fun resubmit(handle: RecoveryHandle): ResponseProposeMolecule {
    SpentPositions.requireFree(handle.bundle, handle.signingPosition, handle.molecularHash)
    SpentPositions.adopt(handle)

    val endpoint = endpointOf(handle.uri)
    val session = when {
      handle.isLogin -> endpoint.anonymous()
      authTokenObjects[handle.uri]?.isExpired() == false -> endpoint
      else -> signInToResubmit(handle)
    }
    return droppingEndedSession(handle.uri) {
      MutationProposeMolecule(client, Molecule.jsonToObject(handle.molecule.toString())).resubmit(handle, session)
    }
  }

  /** Runs [send]; when the validator at [uri] answers that it does not know the session, forgets it. */
  private fun droppingEndedSession(
    uri: String,
    send: () -> ResponseProposeMolecule
  ): ResponseProposeMolecule = try {
    send()
  } catch (e: HttpStatusException) {
    if (e.status == UNAUTHORIZED) {
      dropSession(uri)
    }
    throw e
  }

  /** Forgets the session at [uri], so the next request there signs in. */
  private fun dropSession(uri: String) {
    val dropped = authTokenObjects[uri] ?: return
    authTokenObjects[uri] = null
    if (authToken === dropped) {
      authToken = null
    }
  }

  /**
   * A session for the validator, cell and identity of [handle], from a new AUTH wallet. The client
   * does not keep it: such a session is unproven, so the next operation signs in from the new head.
   */
  private fun signInToResubmit(handle: RecoveryHandle): Endpoint {
    val signer = getSecret()
    if (Crypto.generateBundleHash(signer) != handle.bundle) {
      throw UnauthenticatedException("KnishIOClient::resubmit() - the molecule was signed by another identity")
    }
    SpentPositions.requireNoLogin(handle.bundle !!)

    val currentUri = client.uri
    val currentCell = cellSlug
    dropSession(handle.uri)
    authInProcess = true
    client.setUri(URI.create(handle.uri))
    client.clearAuthData()
    cellSlug = handle.cellSlug
    try {
      val wallet = Wallet(signer, "AUTH", mlkemParameterSet = mlkemParameterSet, otsVersion = otsVersion)
      val response = proposeAuthorization(signer, wallet, client.encrypt)
      val payload = response.payload()?.takeIf { response.success() }
        ?: throw rejectedLogin(response)
      // Refuses a validator key other than the pinned one.
      client.setAuthData(AuthToken.create(payload, wallet, client.encrypt).getAuthData())
      return Endpoint(client.uri, client.authToken, client.wallet, client.pubkey, client.encrypt)
    } finally {
      cellSlug = currentCell
      client.clearAuthData()
      client.setUri(currentUri)
      authTokenObjects[uri()]?.let { client.setAuthData(it.getAuthData()) }
      authInProcess = false
    }
  }

  /**
   * Returns the currently defined Cell identifier for this session
   */
  fun cellSlug(): String? {
    return cellSlug
  }

  /**
   * Closes the underlying HTTP client and releases its pooled keep-alive connections.
   */
  override fun close() {
    client.close()
  }
}
