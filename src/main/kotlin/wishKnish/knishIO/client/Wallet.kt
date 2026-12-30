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
@file:JvmName("Wallet")

package wishKnish.knishIO.client

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import wishKnish.knishIO.client.libraries.*
import wishKnish.knishIO.client.data.graphql.types.TokenUnit
import wishKnish.knishIO.client.data.graphql.types.Molecule
import java.security.PrivateKey
import java.security.PublicKey
import java.math.BigInteger
import java.security.GeneralSecurityException
import kotlin.jvm.Throws

/**
 * Wallet class represents the set of public and private
 * keys to sign Molecules
 */
class Wallet @JvmOverloads constructor(
  secret: String? = null, // typically a 2048-character biometric hash
  @JvmField var token: String = "USER", // slug for the token this wallet is intended for
  @JvmField var position: String? = null, // hexadecimal string used to salt the secret and produce one-time signatures
  @JvmField var batchId: String? = null,
  @JvmField var characters: String? = null,
  @JvmField var mlkemParameterSet: Int = 1024,
  otsVersion: Int = 1 // OTS key version: 1 (16 chains) or 2 (64 chains)
) {

  /**
   * OTS key version: 1 (16 chains) or 2 (64 chains). Settable on a wallet that holds no key
   * (e.g. a wallet rebuilt from ledger data); a keyed wallet keeps the version its key was derived at.
   */
  var otsVersion: Int = otsVersion
    set(value) {
      requireSupportedOtsVersion(value)
      check(key == null || value == field) { "KnishIO: cannot change the OTS version of a keyed wallet." }
      field = value
    }

  @JvmField var balance: Double = 0.0
  @JvmField var key: String? = null
  @JvmField var address: String? = null
  @JvmField var privkey: String? = null
  @JvmField var pubkey: String? = null
  @JvmField var tokenUnits = mutableListOf<TokenUnit>()
  @JvmField var bundle: String? = null
  @JvmField var molecules: List<Molecule> = listOf()
  
  // Post-quantum cryptography keys (ML-KEM)
  @JvmField var pqPrivateKey: PrivateKey? = null
  @JvmField var pqPublicKey: PublicKey? = null
  @JvmField var encryptionMode: EncryptionMode = EncryptionMode.HYBRID
  @JvmField var supportedMethods: Set<EncryptionMethod> = setOf(
    EncryptionMethod.NACL_BOX, 
    EncryptionMethod.NACL_SEALED_BOX,
    EncryptionMethod.POST_QUANTUM
  )
  
  // Raw ML-KEM private key bytes for JavaScript SDK compatibility
  private var mlkemRawPrivkey: ByteArray? = null

  @JvmField var createdAt: String? = null
  @JvmField var tokenName: String? = null
  @JvmField var tokenAmount: String? = null
  @JvmField var tokenSupply: String? = null
  @JvmField var tokenFungibility: String? = null

  init {
    require(mlkemParameterSet in listOf(1024, 768)) {
      "KnishIO: unsupported ML-KEM parameter set $mlkemParameterSet; expected 1024 or 768."
    }
    requireSupportedOtsVersion(otsVersion)
    // Set default characters to BASE64 to match JS SDK
    characters = characters ?: "BASE64"
    
    bundle = secret?.let {
      // Generate a position when none is given; a given position is used as-is (stage 0 hashes a non-hex one)
      position = position?.takeIf { p -> p.isNotEmpty() } ?: Wallet.generatePosition()
      val bundleHash = Crypto.generateBundleHash(it)
      prepareKeys(it)
      // Re-enable post-quantum key generation
      preparePostQuantumKeys(it)
      bundleHash
    }
  }

  companion object {
    /**
     * Domain tag prepended to the wallet key before deriving the ML-DSA-87 seed. SHAKE256 output is
     * prefix-extendable, so without it the ML-DSA seed would equal the first 32 bytes of the ML-KEM
     * seed (docs/ML_DSA_SPECIFICATION.md §3).
     */
    private const val ML_DSA_SEED_DOMAIN_TAG = "KnishIO-ML-DSA-87|"

    @JvmStatic
    @JvmOverloads
    @Throws(NoSuchElementException::class)
    fun create(
      secretOrBundle: String? = null,
      token: String = "USER",
      batchId: String? = null,
      characters: String? = null,
      mlkemParameterSet: Int = 1024,
      otsVersion: Int = 1
    ): Wallet {

      val secret = secretOrBundle?.let {
        if (isBundleHash(it)) {
          null
        } else it
      }

      val position = secret?.let {
        generatePosition() // fresh random position (mirror JS; chaining resolved via ContinuId)
      }

      // Wallet initialization
      return Wallet(
        secret, token, position, batchId, characters, mlkemParameterSet, otsVersion
      ).apply {
        bundle = secret?.let {
          Crypto.generateBundleHash(it)
        } ?: secretOrBundle
      }
    }

    /**
     * A unit list as the `tokenUnits` meta value: compact `[[id, name, metas], …]` triples.
     */
    @JvmStatic
    fun tokenUnitsJson(units: List<TokenUnit>): String {
      return kotlinx.serialization.json.JsonArray(units.map { it.toTriple() }).toString()
    }

    /**
     * Token units from stored `[id, name, metas]` rows (JS `TokenUnit.createFromDB`); a row
     * without a JSON-object metas element gets `{}`.
     */
    @JvmStatic
    fun getTokenUnits(unitsData: List<List<String>>): List<TokenUnit> {
      return unitsData.map { row ->
        val metas = row.getOrNull(2)?.let {
          runCatching { kotlinx.serialization.json.Json.parseToJsonElement(it) }.getOrNull() as? kotlinx.serialization.json.JsonObject
        }
        TokenUnit(row[0], row[1], metas ?: kotlinx.serialization.json.JsonObject(emptyMap()))
      }
    }

    /**
     * Throws [IllegalArgumentException] unless [otsVersion] is 1 or 2.
     */
    @JvmStatic
    fun requireSupportedOtsVersion(otsVersion: Int) {
      require(otsVersion == 1 || otsVersion == 2) {
        "KnishIO: unsupported OTS version $otsVersion; expected 1 or 2."
      }
    }

    /**
     * The OTS version whose key, derived from [secret], [token] and [position], has [address].
     * Tries [preferred] first, then the other version; null when neither matches.
     */
    @JvmStatic
    @JvmOverloads
    fun detectOtsVersion(
      secret: String?,
      token: String,
      position: String?,
      address: String?,
      preferred: Int = 1
    ): Int? {
      requireSupportedOtsVersion(preferred)
      if (secret.isNullOrEmpty() || position.isNullOrEmpty() || address.isNullOrEmpty()) {
        return null
      }
      val wanted = address.lowercase()
      return listOf(preferred, if (preferred == 1) 2 else 1).firstOrNull { version ->
        generatePublicKey(generatePrivateKey(secret, token, position, version)) == wanted
      }
    }

    private val HEX_PATTERN = Regex("[0-9A-Fa-f]+")

    /**
     * The number the key derivation takes from [position]: its hex value, or that of its hash when it
     * is not hex. Positions with the same number (another case, other leading zeros) have the same key.
     */
    internal fun positionNumber(position: String): BigInteger =
      BigInteger(if (HEX_PATTERN.matches(position)) position else Shake256.hash(position, 32), 16)

    /**
     * Generates a private key for the given parameters.
     *
     * [otsVersion] 1 yields a 2048-hex key (16 chains); 2 yields an 8192-hex key (64 chains).
     */
    @JvmStatic
    @JvmOverloads
    @Throws(NumberFormatException::class)
    fun generatePrivateKey(
      secret: String,
      token: String,
      position: String,
      otsVersion: Int = 1
    ): String {
      requireSupportedOtsVersion(otsVersion)
      if (secret.isEmpty() || position.isEmpty()) {
        throw NumberFormatException("KnishIO: secret and position are required to generate a key.")
      }

      // Normalize secret to hex if it's not already valid hex
      val secretHex = if (HEX_PATTERN.matches(secret)) {
        secret
      } else {
        Shake256.hash(secret, 128) // 128 bytes = 256 hex chars
      }

      // Converting secret to bigInt
      val bigIntSecret = BigInteger(secretHex, 16)

      // Adding new position to the user secret to produce the indexed key
      val indexedKey = bigIntSecret.add(positionNumber(position))

      // Convert to hex string without padding (matches JS implementation)
      val indexedKeyHex = indexedKey.toString(16).lowercase()

      if (otsVersion == 2) {
        val intermediate = Shake256.hash("KnishIO-OTS-v2|$indexedKeyHex|$token", 1024)
        return Shake256.hash(intermediate, 4096)
      }

      // Hashing the indexed key to produce the intermediate key
      val intermediateKeySponge = Shake256.create()
      intermediateKeySponge.absorb(indexedKeyHex)
      intermediateKeySponge.absorb(token)

      // Hashing the intermediate key to produce the private key
      return Shake256.hash(intermediateKeySponge.hexString(1024), 1024)
    }

    @JvmStatic
    fun isBundleHash(code: String): Boolean {
      return code.length == 64 && code.matches(Regex("^(?:[a-fA-F0-9]+)?$"))
    }

    @JvmStatic
    @JvmOverloads
    @Throws(NoSuchElementException::class)
    fun generateWalletPosition(
      saltLength: Int = 64,
      secret: String? = null,
      index: Int = 0
    ): String {
      return if (secret != null) {
        // Deterministic position generation for cross-SDK compatibility
        val sponge = Shake256.create()
        sponge.absorb(secret)
        sponge.absorb("WalletPosition")
        sponge.absorb(index.toString())
        sponge.hexString(32) // 32 bytes = 64 hex characters
      } else {
        // Fallback to random for backward compatibility
        Strings.randomString(saltLength, "abcdef0123456789")
      }
    }

    /**
     * Generates a fresh RANDOM wallet position (mirrors JS Wallet.generatePosition). KnishIO
     * one-time signatures require a unique position per wallet; deriving positions
     * deterministically from (secret, index) collided the auth source with the createToken
     * source (OTS reuse). Random matches JS/C/C++; chaining is resolved via ContinuId queries.
     */
    @JvmStatic
    @JvmOverloads
    fun generatePosition(saltLength: Int = 64): String {
      return Strings.randomString(saltLength, "abcdef0123456789")
    }

    /**
     * Generates a public key (wallet address)
     */
    @JvmStatic
    fun generatePublicKey(key: String): String {

      // Generating wallet digest
      val digestSponge = Shake256.create()

      // Subdivide private key into fragments of 128 characters each (16 for v1, 64 for v2)
      key.chunked(128).forEach {
        var workingFragment = it

        (1..16).forEach { _ ->
          workingFragment = Shake256.hash(workingFragment, 64)
        }

        digestSponge.absorb(workingFragment)
      }

      // Producing wallet address
      return Shake256.hash(digestSponge.hexString(1024), 32)
    }

    /**
     * ML-KEM parameter set implied by a serialized public key's raw byte length. FIPS 203's key
     * lengths are disjoint (1568 bytes → ML-KEM-1024, 1184 bytes → ML-KEM-768), so a stored peer
     * key recovers the parameter set of the session it belongs to without a wire-format change.
     * Used by [AuthToken.resolveMlkemParameterSet] to resolve a snapshot that predates the field.
     *
     * @return 1024, 768, or `null` when the length matches neither.
     */
    @JvmStatic
    fun mlkemParameterSetFromPubkey(pubkey: String?): Int? {
      if (pubkey.isNullOrEmpty()) {
        return null
      }
      val byteLength = try {
        java.util.Base64.getDecoder().decode(pubkey).size
      } catch (e: IllegalArgumentException) {
        return null
      }
      return when (byteLength) {
        1568 -> 1024
        1184 -> 768
        else -> null
      }
    }
  }

  /**
   * Has token units?
   */
  fun hasTokenUnits(): Boolean {
    return tokenUnits.isNotEmpty()
  }

  /**
   * This wallet's units as the `tokenUnits` meta value: compact `[[id, name, metas], …]`, the
   * JS `JSON.stringify(wallet.getTokenUnitsData())` form. Null when the wallet holds no units.
   */
  fun tokenUnitsJson(): String? {
    return if (hasTokenUnits()) tokenUnitsJson(tokenUnits) else null
  }

  /**
   * Split token units
   */
  @JvmOverloads
  fun splitUnits(
    units: List<TokenUnit>,
    remainderWallet: Wallet,
    recipientWallet: Wallet? = null
  ) {

    // No units supplied, nothing to split
    if (units.isEmpty()) {
      return
    }

    // Partition the SOURCE's own units by membership in the send-list (single pass, mirror
    // PHP/Rust): SENT -> source + recipient; KEPT -> remainder. Use the source's own TokenUnit
    // objects (full id/name/metas), not the param stubs. (The prior nested
    // `tokenUnits.forEach { units.filter{…} }` lost the KEPT units and duplicated a SENT unit
    // into the remainder, so the remainder atom carried SENT -> validator Phase 2a rejected it.)
    val sendIds = units.map { it.id }.toSet()
    val recipientTokenUnits = arrayListOf<TokenUnit>()  // SENT
    val remainderTokenUnits = arrayListOf<TokenUnit>()  // KEPT
    tokenUnits.forEach {
      if (sendIds.contains(it.id)) {
        recipientTokenUnits.add(it)
      } else {
        remainderTokenUnits.add(it)
      }
    }

    // Source (fully drained in the UTXO transfer) declares the SENT units; the recipient gets
    // the same SENT list; the new remainder wallet carries the KEPT units.
    tokenUnits = recipientTokenUnits
    recipientWallet?.let {
      it.tokenUnits = recipientTokenUnits
    }
    remainderWallet.tokenUnits = remainderTokenUnits
  }

  /**
   * Split token units across MULTIPLE recipients (N-way sibling of splitUnits).
   *
   * The source retains the SENT union (all units leaving), each recipientWallets[i] gets its own
   * subset (recipientUnitLists[i], by id), and remainderWallet keeps the KEPT units (those not
   * assigned to any recipient). recipientUnitLists is parallel to recipientWallets; ids are matched
   * against this wallet's own TokenUnit objects. No-op when no units are sent (fungible).
   */
  fun splitUnitsMulti(
    recipientUnitLists: List<List<String>>,
    recipientWallets: List<Wallet>,
    remainderWallet: Wallet
  ) {
    val sentIds = recipientUnitLists.flatten().toSet()

    // Nothing to split (fungible transfer) — leave token units untouched
    if (sentIds.isEmpty()) {
      return
    }

    // Each recipient gets its own subset of the source's token units
    recipientWallets.forEachIndexed { i, recipientWallet ->
      val ids = recipientUnitLists.getOrElse(i) { emptyList() }.toSet()
      recipientWallet.tokenUnits = tokenUnits.filter { it.id in ids }.toMutableList()
    }

    // The remainder keeps everything not sent to any recipient (KEPT)
    remainderWallet.tokenUnits = tokenUnits.filter { it.id !in sentIds }.toMutableList()

    // The source carries the SENT union (the ownership authority the validator reads)
    tokenUnits = tokenUnits.filter { it.id in sentIds }.toMutableList()
  }

  fun isShadow(): Boolean {
    return position == null && address == null
  }

  /**
   * Sets up a batch ID - either using the sender's, or a new one
   */
  @JvmOverloads
  fun initBatchId(
    sourceWallet: Wallet,
    remainder: Boolean = false
  ) {
    sourceWallet.batchId?.let {
      batchId = if (remainder) it else Crypto.generateBatchId()
    }
  }

  /**
   * Prepares wallet for signing by generating all required keys
   */
  private fun prepareKeys(secret: String) {
    if (key == null && address == null) {

      key = generatePrivateKey(
        secret = secret, token = token, position = position as String, otsVersion = otsVersion
      )
      address = generatePublicKey(key = key as String)
      // Note: pubkey is now set by preparePostQuantumKeys() for ML-KEM compatibility
    }
  }

  /**
   * Derives a private key for encrypting data with this wallet's key
   */
  @Throws(IllegalArgumentException::class)
  fun getMyEncPrivateKey(): String? {
    if (privkey == null) {
      key?.let {
        privkey = Crypto.generateEncPrivateKey(it, characters ?: "BASE64")
      }
    }

    return privkey
  }

  /**
   * Derives a public key for encrypting data for this wallet's consumption
   */
  @Throws(IllegalArgumentException::class, NumberFormatException::class)
  fun getMyEncPublicKey(): String? {
    val privateKey = getMyEncPrivateKey()

    // Always generate Base58-encoded encryption public key for encryption compatibility
    // Even if pubkey is set by post-quantum initialization (which uses Base64)
    return privateKey?.let {
      Crypto.generateEncPublicKey(it, characters ?: "BASE64")
    }
  }

  /**
   * Encrypts a message for this wallet instance
   */
  @Throws(IllegalArgumentException::class, GeneralSecurityException::class)
  fun <T : Collection<*>> encryptMyMessage(
    message: T,
    vararg publicKeys: String
  ): Map<String, String> {
    val encrypt = mutableMapOf<String, String>()

    publicKeys.forEach {
      encrypt[Crypto.hashShare(it, characters ?: "BASE64")] = Crypto.encryptMessage(
        message, it, characters ?: "BASE64"
      )
    }

    return encrypt.toMap()
  }

  /**
   * Encrypts a string for the given public keys
   */
  @Throws(IllegalArgumentException::class, GeneralSecurityException::class)
  fun encryptString(
    message: String,
    vararg publicKeys: String
  ): String {
    val keys = publicKeys.toMutableList()
    val encrypt = mutableMapOf<String, String>()

    // Retrieving sender's encryption public key
    getMyEncPublicKey()?.let {
      keys.add(it)
    }

    // Encrypting message
    keys.forEach {
      encrypt[Crypto.hashShare(it, characters ?: "BASE64")] = Crypto.encryptMessage(
        message, it, characters ?: "BASE64"
      )
    }
    return encrypt.toJsonElement().toString()
  }

  /**
   * Post-quantum (ML-KEM) variant of [encryptString] for the `CipherHash` transport.
   *
   * Builds the canonical cross-SDK multi-recipient envelope keyed by `hashShare(recipientPubkey)`
   * with the **object-valued** ML-KEM message `{cipherText, encryptedMessage}` (via [encryptMessage]),
   * NOT the classical NaCl String. This matches the Rust validator's `CipherHash` handler
   * (it parses `Hash` as `{ "<hashShare>": {cipherText, encryptedMessage} }`). Single recipient —
   * the validator reads only its own entry — so no self-recipient is added.
   */
  @Throws(IllegalArgumentException::class, GeneralSecurityException::class)
  fun encryptStringML(message: String, recipientPubkey: String): String {
    val envelope = encryptMessage(message, recipientPubkey)
    val recipientMap = mapOf(
      Crypto.hashShare(recipientPubkey, characters ?: "BASE64") to envelope
    )
    return com.google.gson.Gson().toJson(recipientMap)
  }

  /**
   * Attempts to decrypt the given string
   */
  @JvmOverloads
  @Throws(
    IllegalArgumentException::class, GeneralSecurityException::class, SerializationException::class
  )
  fun decryptString(
    data: String,
    fallbackValue: String? = null
  ): String? {
    val json = Json {
      isLenient = true
      coerceInputValues = true
      encodeDefaults = true
    }

    return try {
      try {
        val message = json.decodeFromString<Map<String, String>>(data)
        when (val result = decryptMyMessage(message)) {
          is kotlinx.serialization.json.JsonPrimitive -> result.content
          is String -> result
          else -> result?.toString() ?: fallbackValue
        }
      } catch (e: SerializationException) {
        when (val result = decryptMyMessage(data)) {
          is kotlinx.serialization.json.JsonPrimitive -> result.content
          is String -> result
          else -> result?.toString() ?: fallbackValue
        }
      }
    } catch (e: Exception) {
      // Probably not actually encrypted
      fallbackValue
    }
  }

  /**
   * Uses the current wallet's private key to decrypt the given message
   */
  @Throws(
    IllegalArgumentException::class, GeneralSecurityException::class, SerializationException::class
  )
  fun decryptMyMessage(message: String): Any? {
    val privateKey = getMyEncPrivateKey() ?: ""
    val publicKey = getMyEncPublicKey() ?: ""

    return Crypto.decryptMessage(message, privateKey, publicKey, characters ?: "BASE64")
  }

  /**
   * Uses the current wallet's private key to decrypt the given message
   */
  @Throws(
    IllegalArgumentException::class, GeneralSecurityException::class, SerializationException::class
  )
  fun decryptMyMessage(message: Map<String, String>): Any? {
    val publicKey = getMyEncPublicKey() ?: ""
    val privateKey = getMyEncPrivateKey() ?: ""
    val encrypt = message[Crypto.hashShare(publicKey, characters ?: "BASE64")] ?: ""
    return Crypto.decryptMessage(encrypt, privateKey, publicKey, characters ?: "BASE64")
  }
  
  /**
   * Derives an ML-KEM keypair for an ARBITRARY parameter set from this wallet's key seed,
   * without mutating the wallet.
   *
   * The 64-byte `d‖z` seed (`generateSecret(key, 128)`) takes no parameter-set input — only the
   * final keygen call differs — so a single KnishIO wallet owns both its ML-KEM-768 and its
   * ML-KEM-1024 identity. That is what lets [decryptMessage] read a record a pre-bump peer
   * addressed to our 768 identity without a second wallet.
   *
   * Returns `null` when this wallet has no key material (a shadow/address-only wallet).
   */
  private fun deriveMlKemKeypair(parameterSet: Int): java.security.KeyPair? {
    require(parameterSet in listOf(1024, 768)) {
      "KnishIO: unsupported ML-KEM parameter set $parameterSet; expected 1024 or 768."
    }
    // JavaScript: generateSecret(key, 256) → 256*2=512 bits = 64 bytes = 128 hex chars
    // Kotlin: generateSecret(key, 128) → hash(key, 128/2=64) = 64 bytes = 128 hex chars
    val pqSeedHex = key?.let { Crypto.generateSecret(it, 128) } ?: return null
    val pqSeed = org.bouncycastle.util.encoders.Hex.decode(pqSeedHex)
    val (ek, dk) = MlKemBackend.instance.keygenFromSeed(pqSeed, parameterSet)
    return java.security.KeyPair(MlKemRawPublicKey(ek), MlKemRawPrivateKey(dk))
  }

  /** `generateSecret("KnishIO-ML-DSA-87|" + key, 64)` as 32 bytes, or `null` without a key. Never cached. */
  private fun deriveMlDsaSeed(): ByteArray? {
    val walletKey = key ?: return null
    return org.bouncycastle.util.encoders.Hex.decode(Crypto.generateSecret(ML_DSA_SEED_DOMAIN_TAG + walletKey, 64))
  }

  /** ML-DSA-87 (FIPS 204) public key derived from this wallet's key, base64-encoded; `null` without a key. */
  fun mldsaPublicKey(): String? {
    val seed = deriveMlDsaSeed() ?: return null
    try {
      return java.util.Base64.getEncoder().encodeToString(MlDsa87.publicKeyFromSeed(seed))
    } finally {
      seed.fill(0)
    }
  }

  /** Signs [message] with this wallet's ML-DSA-87 key (pure, empty context, hedged). */
  @Throws(IllegalStateException::class)
  fun signMlDsa(message: ByteArray): ByteArray {
    val seed = checkNotNull(deriveMlDsaSeed()) { "KnishIO: wallet has no key for ML-DSA signing" }
    try {
      return MlDsa87.sign(seed, message)
    } finally {
      seed.fill(0)
    }
  }

  /**
   * Generate post-quantum keys from the wallet secret
   */
  @Throws(Exception::class)
  private fun preparePostQuantumKeys(secret: String) {
    val mlkemKeyPair = deriveMlKemKeypair(mlkemParameterSet)
    if (mlkemKeyPair != null) {
      // Store BouncyCastle format for existing hybrid compatibility
      pqPrivateKey = mlkemKeyPair.private
      pqPublicKey = mlkemKeyPair.public

      // Store raw bytes for JavaScript SDK compatibility
      mlkemRawPrivkey = mlkemKeyPair.private.encoded

      // Set pubkey field to the raw ML-KEM public key (Base64 like JavaScript)
      pubkey = java.util.Base64.getEncoder().encodeToString(mlkemKeyPair.public.encoded)
    }
  }
  
  /**
   * Encrypts a string with hybrid cryptography. A wallet holding a post-quantum key encrypts for
   * the first of [publicKeys] in its [encryptionMode]; a post-quantum failure is thrown, never
   * downgraded to classical NaCl. A wallet without a post-quantum key uses classical encryption.
   */
  @Throws(IllegalArgumentException::class, GeneralSecurityException::class)
  fun encryptStringHybrid(
    message: String,
    vararg publicKeys: String
  ): Map<String, String> {
    if (publicKeys.isNotEmpty() && pqPublicKey != null) {
      return HybridCrypto.encryptMessage(
        message,
        publicKeys[0],
        encryptionMode,
        getMyEncPrivateKey()
      )
    }
    val classicalResult = encryptString(message, *publicKeys)
    // Convert string result to map format for consistency
    return mapOf("data" to classicalResult, "version" to "1", "algorithm" to "NaCl-Box")
  }
  
  /**
   * Decrypts an envelope from [encryptStringHybrid] or [HybridCrypto.encryptMessage]. A `NaCl-Box`
   * envelope with `version` `"1"` (written by a wallet without a post-quantum key) is decrypted
   * with [decryptString]; any other envelope goes to [HybridCrypto.decryptMessage] by its version
   * (a missing version is post-quantum), with no classical retry. A wallet in
   * [EncryptionMode.POST_QUANTUM_ONLY] decrypts post-quantum envelopes only.
   * Returns [fallbackValue] when the envelope cannot be decrypted or is refused.
   */
  @Throws(IllegalArgumentException::class, GeneralSecurityException::class)
  fun decryptStringHybrid(
    encryptedMessage: Map<String, String>,
    fallbackValue: String? = null
  ): String? {
    if (encryptedMessage["algorithm"] == "NaCl-Box" && encryptedMessage["version"] == "1") {
      if (encryptionMode == EncryptionMode.POST_QUANTUM_ONLY) {
        return fallbackValue
      }
      return encryptedMessage["data"]?.let { decryptString(it, fallbackValue) } ?: fallbackValue
    }
    return try {
      HybridCrypto.decryptMessage(
        encryptedMessage,
        getMyEncPrivateKey() ?: "",
        pqPrivateKey,
        encryptionMode
      )
    } catch (e: Exception) {
      fallbackValue
    }
  }
  
  /**
   * Get the post-quantum public key as hex string
   */
  fun getPostQuantumPublicKey(): String? {
    return pqPublicKey?.let { PostQuantumCrypto.publicKeyToHex(it) }
  }
  
  /**
   * Get the post-quantum private key as hex string (use with extreme caution)
   */
  fun getPostQuantumPrivateKey(): String? {
    return pqPrivateKey?.let { PostQuantumCrypto.privateKeyToHex(it) }
  }
  
  /**
   * Check if wallet supports a specific encryption method
   */
  fun supportsEncryptionMethod(method: EncryptionMethod): Boolean {
    return supportedMethods.contains(method)
  }
  
  /**
   * Get the best available encryption method for this wallet
   */
  fun getBestEncryptionMethod(): EncryptionMethod {
    return when {
      supportedMethods.contains(EncryptionMethod.POST_QUANTUM) -> EncryptionMethod.POST_QUANTUM
      supportedMethods.contains(EncryptionMethod.NACL_BOX) -> EncryptionMethod.NACL_BOX
      supportedMethods.contains(EncryptionMethod.NACL_SEALED_BOX) -> EncryptionMethod.NACL_SEALED_BOX
      else -> EncryptionMethod.UNKNOWN
    }
  }
  
  /**
   * Set encryption mode preference
   */
  fun setEncryptionMode(mode: EncryptionMode) {
    encryptionMode = mode
  }

  // =============================================================================
  // DIRECT ML-KEM METHODS (JavaScript SDK Compatibility)
  // =============================================================================

  /**
   * Encrypt a message using ML-KEM (mirrors JavaScript SDK encryptMessage exactly).
   *
   * CANONICAL cross-SDK ML-KEM envelope: returns `{ cipherText, encryptedMessage }`
   * (b64(KEM ciphertext) + b64(IV‖AES-256-GCM ct‖tag)) — the form every KnishIO SDK
   * interoperates on, asserted by the cross-platform vector layer + strong cross-validation.
   * Prefer this over the non-canonical hex-joined [libraries.PostQuantumCrypto.encryptMessage].
   */
  fun encryptMessage(message: String, recipientPubkey: String): Map<String, String> {
    // Convert message to JSON string then bytes (matching JavaScript JSON.stringify)
    val gson = com.google.gson.Gson()
    val messageString = gson.toJson(message) // Like JavaScript JSON.stringify(message)
    val messageBytes = messageString.toByteArray(Charsets.UTF_8)
    
    // Deserialize public key from Base64 to raw bytes (like JavaScript)
    val recipientPublicKeyBytes = java.util.Base64.getDecoder().decode(recipientPubkey)

    // An ML-KEM public key is exactly 1568 bytes (ML-KEM-1024) or 1184 bytes (ML-KEM-768) — the
    // length expected here is the one this wallet is configured for. A wrong-length key almost always means the
    // node did not advertise an ML-KEM public key in its auth `key` field (e.g. a validator predating
    // the PQ-transport build). Fail with an actionable message rather than a cryptic bridge error.
    val expectedPkBytes = if (mlkemParameterSet == 1024) 1568 else 1184
    require(recipientPublicKeyBytes.size == expectedPkBytes) {
      "KnishIO: cannot ML-KEM-encrypt — recipient public key is ${recipientPublicKeyBytes.size} bytes, " +
        "expected $expectedPkBytes (ML-KEM-$mlkemParameterSet). The peer is not running ML-KEM-$mlkemParameterSet; " +
        "upgrade the peer, or step this client back to the other parameter set."
    }
    val (sharedSecret, cipherText) = MlKemBackend.instance.encapsulate(recipientPublicKeyBytes)
    
    // Encrypt message using shared secret (AES-GCM like JavaScript)
    val encryptedMessage = encryptWithSharedSecret(messageBytes, sharedSecret)
    
    return mapOf(
      "cipherText" to java.util.Base64.getEncoder().encodeToString(cipherText),
      "encryptedMessage" to java.util.Base64.getEncoder().encodeToString(encryptedMessage)
    )
  }

  /**
   * ML-KEM ciphertext length for a parameter set (FIPS 203: the two are disjoint, which is what
   * makes length dispatch unambiguous).
   */
  private fun ciphertextBytesFor(parameterSet: Int): Int = if (parameterSet == 1024) 1568 else 1088

  /**
   * Decapsulates a ciphertext at EITHER of this wallet's ML-KEM identities, returning the shared
   * secret, or `null` when the ciphertext matches neither parameter set.
   *
   * Inbound is PERMISSIVE: a ciphertext at the other parameter set decapsulates provided it is
   * addressed to one of THIS wallet's own identities, derived on demand from the shared 64-byte
   * seed. The derived private key is never cached on the wallet and is zeroized before this
   * function returns. Outbound encapsulation stays STRICT (see [encryptMessage]) — reading a 768
   * record we own downgrades nothing, but encapsulating at 768 would.
   */
  private fun mlkemDecapsulate(cipherTextBytes: ByteArray): ByteArray? {
    if (cipherTextBytes.size == ciphertextBytesFor(mlkemParameterSet)) {
      // Use raw private key bytes (like JavaScript SDK)
      val rawPrivkeyBytes = mlkemRawPrivkey ?: return null
      return MlKemBackend.instance.decapsulate(cipherTextBytes, rawPrivkeyBytes)
    }

    val otherSet = if (mlkemParameterSet == 1024) 768 else 1024
    if (cipherTextBytes.size != ciphertextBytesFor(otherSet)) {
      return null
    }
    val derivedPrivkey = (deriveMlKemKeypair(otherSet) ?: return null).private.encoded
    return try {
      MlKemBackend.instance.decapsulate(cipherTextBytes, derivedPrivkey)
    } finally {
      SecureMemory.zeroize(derivedPrivkey)
    }
  }

  /**
   * Decrypt a message using ML-KEM (mirrors JavaScript SDK decryptMessage exactly).
   *
   * CANONICAL cross-SDK ML-KEM envelope: consumes `{ cipherText, encryptedMessage }` — the
   * form every KnishIO SDK interoperates on. Prefer this over the non-canonical hex-joined
   * [libraries.PostQuantumCrypto.decryptMessage].
   */
  fun decryptMessage(encryptedData: Map<String, String>): String? {
    return try {
      val cipherText = encryptedData["cipherText"] ?: return null
      val encryptedMessage = encryptedData["encryptedMessage"] ?: return null

      // Recover the shared secret through MlKemBackend
      val cipherTextBytes = java.util.Base64.getDecoder().decode(cipherText)

      val sharedSecret = mlkemDecapsulate(cipherTextBytes) ?: return null

      // Decrypt message using shared secret
      val encryptedMessageBytes = java.util.Base64.getDecoder().decode(encryptedMessage)
      
      val decryptedBytes = decryptWithSharedSecret(encryptedMessageBytes, sharedSecret)
      
      // Convert back to string and parse JSON (matching JavaScript JSON.parse)
      val decryptedString = String(decryptedBytes, Charsets.UTF_8)
      
      val gson = com.google.gson.Gson()
      gson.fromJson(decryptedString, String::class.java)
    } catch (e: Exception) {
      println("Wallet::decryptMessage() - Decryption failed: ${e.message}")
      null
    }
  }

  /**
   * Post-quantum (ML-KEM) variant of [decryptMyMessage] for the `CipherHash` transport.
   *
   * Selects this wallet's entry by `hashShare(this.pubkey)` — the wallet's **ML-KEM** public key
   * (the one sent at auth, which the validator encrypts the response to) — then decapsulates with
   * `mlkemRawPrivkey` + AES-256-GCM. Returns the **RAW decrypted JSON text** (the GraphQL response
   * object `{"data":…}`), NOT a gson-parsed String — [decryptMessage] assumes a string payload and
   * would fail on the validator's object response.
   *
   * The map is addressed by hash share, so a pre-bump peer that encrypted to our ML-KEM-768
   * identity keyed its entry by `hashShare(our_768_pubkey)` — which a wallet configured at 1024
   * would never look up. Both identities' shares are therefore tried, configured set first;
   * without this the length dispatch in [mlkemDecapsulate] is unreachable on the wire path.
   */
  fun decryptMyMessageML(message: Map<String, Map<String, String>>): String? {
    val myPubkey = pubkey ?: return null
    val encoding = characters ?: "BASE64"

    var envelope = message[Crypto.hashShare(myPubkey, encoding)]
    if (envelope == null) {
      val otherSet = if (mlkemParameterSet == 1024) 768 else 1024
      val otherPubkey = deriveMlKemKeypair(otherSet)?.public?.encoded?.let {
        java.util.Base64.getEncoder().encodeToString(it)
      }
      envelope = otherPubkey?.let { message[Crypto.hashShare(it, encoding)] }
    }

    return envelope?.let { mlkemDecryptToString(it) }
  }

  /**
   * Decapsulate (ML-KEM) + AES-256-GCM-decrypt a `{cipherText, encryptedMessage}` envelope with
   * this wallet's ML-KEM private key, returning the raw UTF-8 plaintext. Shared by the transport
   * decrypt path; kept separate from [decryptMessage] (which is cross-platform-vector-asserted and
   * additionally gson-parses the result as a String).
   */
  private fun mlkemDecryptToString(encryptedData: Map<String, String>): String? {
    return try {
      val cipherText = encryptedData["cipherText"] ?: return null
      val encryptedMessage = encryptedData["encryptedMessage"] ?: return null

      val cipherTextBytes = java.util.Base64.getDecoder().decode(cipherText)
      val sharedSecret = mlkemDecapsulate(cipherTextBytes) ?: return null

      val encryptedMessageBytes = java.util.Base64.getDecoder().decode(encryptedMessage)
      val decryptedBytes = decryptWithSharedSecret(encryptedMessageBytes, sharedSecret)
      String(decryptedBytes, Charsets.UTF_8)
    } catch (e: Exception) {
      println("Wallet::mlkemDecryptToString() - Decryption failed: ${e.message}")
      null
    }
  }

  /**
   * Encrypt data using AES-GCM with shared secret (JavaScript SDK compatible)
   */
  private fun encryptWithSharedSecret(message: ByteArray, sharedSecret: ByteArray): ByteArray {
    // Generate random IV for AES-GCM (like JavaScript)
    val iv = ByteArray(12)
    java.security.SecureRandom().nextBytes(iv)
    
    // Use AES-GCM encryption
    val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
    val aesKey = javax.crypto.spec.SecretKeySpec(sharedSecret, "AES")
    val gcmSpec = javax.crypto.spec.GCMParameterSpec(128, iv)
    
    cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, aesKey, gcmSpec)
    val encryptedContent = cipher.doFinal(message)
    
    // Combine IV and encrypted content (like JavaScript)
    return iv + encryptedContent
  }

  /**
   * Decrypt data using AES-GCM with shared secret (JavaScript SDK compatible)
   */
  private fun decryptWithSharedSecret(encryptedMessage: ByteArray, sharedSecret: ByteArray): ByteArray {
    // Extract IV from encrypted message (like JavaScript)
    val iv = encryptedMessage.sliceArray(0..11)
    val ciphertext = encryptedMessage.sliceArray(12 until encryptedMessage.size)
    
    // Use AES-GCM decryption
    val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
    val aesKey = javax.crypto.spec.SecretKeySpec(sharedSecret, "AES")
    val gcmSpec = javax.crypto.spec.GCMParameterSpec(128, iv)
    
    cipher.init(javax.crypto.Cipher.DECRYPT_MODE, aesKey, gcmSpec)
    return cipher.doFinal(ciphertext)
  }
}
