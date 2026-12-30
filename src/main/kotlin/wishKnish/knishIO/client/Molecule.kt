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
@file:JvmName("Molecule")

package wishKnish.knishIO.client

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import wishKnish.knishIO.client.data.MetaData
import wishKnish.knishIO.client.data.graphql.types.TokenUnit
import wishKnish.knishIO.client.exception.*
import wishKnish.knishIO.client.libraries.*
import kotlin.jvm.Throws
import kotlin.math.ceil

/**
 * Molecule class used for committing changes to the ledger
 */
@Serializable data class Molecule @JvmOverloads constructor(
  @Transient val secret: String? = null,
  @Transient var sourceWallet: Wallet = Wallet(),
  @Transient var remainderWallet: Wallet? = null,
  @JvmField var cellSlug: String? = null,
  @Transient var mlkemParameterSet: Int = 1024,
  // Lowest OTS version for the wallets this molecule creates for its signer (1 or 2); see
  // successorOtsVersion()
  @Transient var minOtsVersion: Int = 1
) {

  @JvmField var createdAt: String = Strings.currentTimeMillis()
  @JvmField var status: String? = null
  @JvmField var bundle: String? = null
  @JvmField var molecularHash: String? = null
  @JvmField var atoms: MutableList<Atom> = mutableListOf()
  
  /**
   * Set by the client that made this molecule: it wraps the computation of the signature, reserves
   * the signing position and refuses a second molecule there.
   */
  @Transient internal var signingGuard: ((Molecule, () -> String?) -> String?)? = null

  // Internal backing field for the cellSlugOrigin computed property — must NOT serialize
  // onto the wire (the validator's MoleculeInput rejects the unknown "_cellSlugOrigin"
  // field). It was silently omitted under encodeDefaults=false but leaks once defaults
  // are encoded (needed for atom index=0), so mark it @Transient explicitly.
  @Transient private var _cellSlugOrigin: String? = null

  init {
    // Preserve the original cellSlug value
    _cellSlugOrigin = cellSlug
    mlkemParameterSet = if (mlkemParameterSet in listOf(1024, 768)) mlkemParameterSet else sourceWallet.mlkemParameterSet
    Wallet.requireSupportedOtsVersion(minOtsVersion)
    
    // If sourceWallet is not properly initialized but we have a secret, create a proper sourceWallet
    if (sourceWallet.position == null && secret != null && molecularHash == null) {
      sourceWallet = Wallet(secret, sourceWallet.token ?: "USER", null, sourceWallet.batchId, sourceWallet.characters, mlkemParameterSet = mlkemParameterSet, otsVersion = sourceWallet.otsVersion)
    }
    
    // JS `new Molecule({})`: without a source wallet or remainder wallet the molecule is an empty
    // shell (e.g. ResponseProposeMolecule.molecule()); signing it still requires a secret.
    if (molecularHash == null && (sourceWallet.position != null || remainderWallet != null)) {
      // Set the remainder wallet for this transaction
      remainderWallet = remainderWallet ?: Wallet.create(
        secretOrBundle = secret,
        token = sourceWallet.token,
        batchId = sourceWallet.batchId,
        characters = sourceWallet.characters,
        mlkemParameterSet = mlkemParameterSet,
        otsVersion = successorOtsVersion()
      )

      clear()
      // Set bundle to sourceWallet's bundle after clearing
      bundle = sourceWallet.bundle
    }
  }
  
  var cellSlugOrigin: String?
    get() {
      // If cellSlugOrigin hasn't been set yet but cellSlug has a value, use that as the origin
      if (_cellSlugOrigin == null && cellSlug != null) {
        _cellSlugOrigin = cellSlug
      }
      return _cellSlugOrigin
    }
    internal set(value) {
      _cellSlugOrigin = value
    }
  
  /**
   * Returns the Meta Type for ContinuID
   */
  val continuIdMetaType
    get() = "walletBundle"

  val cellSlugDelimiter
    get() = "."

  companion object {
    /** The all-zeros bundle that burned value and units are credited to (token destruction). */
    const val BURN_BUNDLE = "0000000000000000000000000000000000000000000000000000000000000000"

    private val jsonFormat: Json
      get() = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
      }

    /**
     * Serialize an atom value the way JS String(Number) does: a whole-number
     * value carries NO trailing ".0". The validator parses V/B/F values as
     * integers, so "1000.0" would fail to parse and the molecule would be
     * rejected. JS/TS/PHP/Rust all emit "1000"; Kotlin Double.toString() emits
     * "1000.0" — this normalizes it (cross-SDK molecular-hash parity).
     *
     * Lives in the companion (NOT top-level): a top-level fun in this file would
     * generate a file-facade class colliding with @file:JvmName("Molecule") +
     * `class Molecule` ("Duplicate JVM class name").
     */
    @JvmStatic
    internal fun formatAtomValue(n: Number): String {
      val d = n.toDouble()
      return if (d.isFinite() && d == kotlin.math.floor(d)) n.toLong().toString() else n.toString()
    }

    /**
     * Generates the next atomic index
     */
    @JvmStatic
    fun generateNextAtomIndex(atoms: List<Atom>): Int {
      val length = atoms.size - 1

      return if (length > - 1) atoms[length].index + 1 else 0
    }

    @JvmStatic
    fun jsonToObject(json: String): Molecule {
      return jsonFormat.decodeFromString(json)
    }

    /**
     * Creates a Molecule instance from JSON data (Kotlin best practices)
     *
     * Handles cross-SDK deserialization with robust error handling following
     * JavaScript canonical patterns for perfect cross-platform compatibility.
     * No secret is ever read: the source wallet is the JSON `sourceWallet` (when
     * [includeValidationContext] is set and it has a position), otherwise a secretless
     * wallet at the first atom's position, address and token, so [verify] can check
     * a molecule another SDK signed.
     *
     * @param json JSON string or data to deserialize
     * @param options Deserialization options
     * @return Reconstructed molecule instance
     * @throws Exception If JSON is invalid or required fields are missing
     */
    @JvmStatic
    @JvmOverloads
    fun fromJSON(
      json: String,
      includeValidationContext: Boolean = true,
      validateStructure: Boolean = true
    ): Molecule {
      return try {
        // Parse JSON safely using Gson for flexibility
        val gson = com.google.gson.GsonBuilder()
          .setLenient()
          .create()
        val jsonObject = gson.fromJson(json, com.google.gson.JsonObject::class.java)
        
        // Validate required fields in strict mode
        if (validateStructure) {
          if (!jsonObject.has("molecularHash") || !jsonObject.has("atoms")) {
            throw IllegalArgumentException("Invalid molecule data: missing molecularHash or atoms array")
          }
        }

        // Reconstruct atoms array with proper Atom instances
        val atoms = mutableListOf<Atom>()
        if (jsonObject.has("atoms") && jsonObject.get("atoms").isJsonArray) {
          for ((index, atomElement) in jsonObject.getAsJsonArray("atoms").withIndex()) {
            try {
              atoms.add(Atom.fromJSON(gson.toJson(atomElement)))
            } catch (e: Exception) {
              throw Exception("Failed to reconstruct atom $index: ${e.message}")
            }
          }
        }

        // Source wallet for validation (never with a secret)
        val sourceWalletObj = jsonObject.get("sourceWallet")
          ?.takeIf { includeValidationContext && it.isJsonObject }?.asJsonObject
        val sourceWallet = sourceWalletObj?.let { secretlessWallet(it) }?.takeIf { it.position != null } ?: run {
          val signer = atoms.firstOrNull()
            ?: throw IllegalArgumentException("Invalid molecule data: no atoms and no sourceWallet")
          Wallet(secret = null, token = signer.token, position = signer.position).apply {
            address = signer.walletAddress
          }
        }

        // Create minimal molecule instance (never include secret from JSON)
        val molecule = Molecule(
          secret = null,
          sourceWallet = sourceWallet,
          cellSlug = jsonObject.get("cellSlug")?.takeIf { !it.isJsonNull }?.asString
        )

        // Populate core properties
        molecule.status = jsonObject.get("status")?.takeIf { !it.isJsonNull }?.asString
        molecule.molecularHash = jsonObject.get("molecularHash")?.takeIf { !it.isJsonNull }?.asString
        molecule.bundle = jsonObject.get("bundle")?.takeIf { !it.isJsonNull }?.asString
        molecule.createdAt = jsonObject.get("createdAt")?.takeIf { !it.isJsonNull }?.asString ?: Strings.currentTimeMillis()
        molecule._cellSlugOrigin = jsonObject.get("cellSlugOrigin")?.takeIf { !it.isJsonNull }?.asString
        molecule.atoms.clear()
        molecule.atoms.addAll(atoms)

        // Reconstruct the remaining validation context if available and requested
        if (includeValidationContext) {
          jsonObject.get("remainderWallet")?.takeIf { it.isJsonObject }?.let {
            molecule.remainderWallet = secretlessWallet(it.asJsonObject)
          }
        }

        molecule

      } catch (e: Exception) {
        throw Exception("Molecule deserialization failed: ${e.message}")
      }
    }

    /** A wallet for validation context, read from wallet JSON without any secret. */
    private fun secretlessWallet(obj: com.google.gson.JsonObject): Wallet {
      fun text(key: String) = obj.get(key)?.takeIf { !it.isJsonNull }?.asString

      return Wallet(
        secret = null,
        token = text("token") ?: "USER",
        position = text("position"),
        batchId = text("batchId"),
        characters = text("characters") ?: "BASE64"
      ).apply {
        balance = obj.get("balance")?.takeIf { !it.isJsonNull }?.asDouble ?: 0.0
        address = text("address")
        bundle = text("bundle")
        pubkey = text("pubkey")
      }
    }

    @JvmStatic
    @JvmOverloads
    @Throws(
      MolecularHashMissingException::class,
      AtomsMissingException::class,
      AtomIndexException::class,
      TransferMismatchedException::class,
      TransferMalformedException::class,
      IllegalArgumentException::class,
      TransferToSelfException::class,
      TransferBalanceException::class,
      TransferRemainderException::class,
      SignatureMalformedException::class,
      SignatureMismatchException::class,
      MolecularHashMismatchException::class,
      MetaMissingException::class,
      WrongTokenTypeException::class
    )
    fun verify(
      molecule: Molecule,
      sourceWallet: Wallet? = null
    ): Boolean {
      return CheckMolecule.molecularHash(molecule) && CheckMolecule.ots(molecule) && verifyUnsigned(molecule, sourceWallet)
    }

    /**
     * The checks of [verify] that need no signature. A client runs them before it signs, so that
     * invalid input does not spend a one-time key.
     */
    internal fun verifyUnsigned(
      molecule: Molecule,
      sourceWallet: Wallet? = null
    ): Boolean {
      return CheckMolecule.index(molecule) && CheckMolecule.batchId(
        molecule
      ) && CheckMolecule.continuId(molecule) && CheckMolecule.isotopeM(molecule) && CheckMolecule.isotopeT(molecule) && CheckMolecule.isotopeC(
        molecule
      ) && CheckMolecule.isotopeU(molecule) && CheckMolecule.isotopeI(molecule) && CheckMolecule.isotopeR(
        molecule
      ) && CheckMolecule.isotopeP(molecule) && CheckMolecule.isotopeA(molecule) && CheckMolecule.isotopeB(
        molecule
      ) && CheckMolecule.isotopeF(molecule) && CheckMolecule.isotopeV(
        molecule, sourceWallet
      )
    }
  }

  fun cellSlugBase(): String {
    return (cellSlug ?: "").split(cellSlugDelimiter).first()
  }

  /**
   * Returns JSON-ready object for cross-SDK compatibility (Kotlin best practices)
   *
   * Includes all necessary fields for cross-SDK validation while excluding sensitive data.
   * Follows JavaScript canonical patterns for perfect cross-platform compatibility.
   *
   * @param includeValidationContext Include sourceWallet/remainderWallet for validation (default: true)
   * @param includeOtsFragments Include OTS signature fragments (default: true)
   * @param secureMode Extra security checks (default: false)
   * @return JSON-serializable Map
   * @throws Exception If molecule is in invalid state for serialization
   */
  @JvmOverloads
  fun toJSON(
    includeValidationContext: Boolean = true,
    includeOtsFragments: Boolean = true,
    secureMode: Boolean = false
  ): Map<String, Any?> {
    return try {
      // Core molecule properties (always included)
      val serialized = mutableMapOf<String, Any?>(
        "status" to status,
        "molecularHash" to molecularHash,
        "createdAt" to createdAt,
        "cellSlug" to cellSlug,
        "cellSlugOrigin" to cellSlugOrigin,
        "bundle" to bundle,
        
        // Serialized atoms array with optional OTS fragments
        "atoms" to atoms.map { atom -> atom.toJSON(includeOtsFragments) }
      )

      // Validation context (essential for cross-SDK validation)
      if (includeValidationContext) {
        sourceWallet.let { wallet ->
          if (wallet.position != null) { // Only include if properly initialized
            serialized["sourceWallet"] = mapOf(
              "address" to wallet.address,
              "position" to wallet.position,
              "token" to wallet.token,
              "balance" to (wallet.balance ?: 0.0),
              "bundle" to wallet.bundle,
              "batchId" to wallet.batchId,
              "characters" to (wallet.characters ?: "BASE64"),
              // Exclude sensitive fields like secret, key, privkey
              "pubkey" to wallet.pubkey,
              "tokenUnits" to (wallet.tokenUnits ?: emptyList<Any>()),
              "tradeRates" to emptyMap<String, Any>(),
              "molecules" to emptyMap<String, Any>()
            )
          }
        }

        remainderWallet?.let { wallet ->
          if (wallet.position != null) { // Only include if properly initialized
            serialized["remainderWallet"] = mapOf(
              "address" to wallet.address,
              "position" to wallet.position,
              "token" to wallet.token,
              "balance" to (wallet.balance ?: 0.0),
              "bundle" to wallet.bundle,
              "batchId" to wallet.batchId,
              "characters" to (wallet.characters ?: "BASE64"),
              // Exclude sensitive fields
              "pubkey" to wallet.pubkey,
              "tokenUnits" to (wallet.tokenUnits ?: emptyList<Any>()),
              "tradeRates" to emptyMap<String, Any>(),
              "molecules" to emptyMap<String, Any>()
            )
          }
        }
      }

      serialized.toMap()

    } catch (e: Exception) {
      throw Exception("Molecule serialization failed: ${e.message}")
    }
  }

  private fun toJson(): String {
    return jsonFormat.encodeToString(this)
  }

  override fun toString(): String {
    return toJson()
  }

  @JvmOverloads
  @Throws(
    MolecularHashMissingException::class,
    AtomsMissingException::class,
    AtomIndexException::class,
    TransferMismatchedException::class,
    TransferMalformedException::class,
    IllegalArgumentException::class,
    TransferToSelfException::class,
    TransferBalanceException::class,
    TransferRemainderException::class,
    SignatureMalformedException::class,
    SignatureMismatchException::class,
    MolecularHashMismatchException::class,
    MetaMissingException::class,
    WrongTokenTypeException::class
  )
  fun check(sourceWallet: Wallet? = null): Boolean {
    // Return false for empty molecules instead of throwing exception
    if (atoms.isEmpty()) {
      return false
    }

    // Molecular hash is REQUIRED for all molecules to be valid
    // Without a molecular hash, the molecule hasn't been properly signed
    if (molecularHash.isNullOrEmpty()) {
      return false
    }

    return try {
      verify(this, sourceWallet)
      true
    } catch (e: Exception) {
      false
    }
  }

  /**
   * Clears the instance of the data, leads the instance to a state equivalent to that after new Molecule()
   */
  fun clear(): Molecule {
    createdAt = Strings.currentTimeMillis()
    bundle = null
    status = null
    molecularHash = null
    atoms = mutableListOf()

    return this
  }

  /**
   * Fills a Molecule's properties with the provided object
   */
  fun fill(molecule: Molecule): Molecule {
    return this merge molecule
  }

  /**
   * Adds an atom to an existing Molecule
   */
  fun addAtom(atom: Atom): Molecule {
    molecularHash = null
    atoms.add(atom)
    atoms = Atom.sortAtoms(atoms).toMutableList()

    return this
  }


  /**
   * Final meta array
   */
  @JvmOverloads
  fun finalMetas(
    metas: MutableList<MetaData> = mutableListOf(),
    wallet: Wallet? = null
  ): List<MetaData> {
    return metas.also {
      (wallet ?: sourceWallet).let { wallet ->
        if (wallet.hasTokenUnits()) {
          it.add(MetaData(key = "tokenUnits", value = wallet.tokenUnitsJson()))
        }
        // Removed automatic addition of pubkey and characters for cross-SDK compatibility
        // Only add metadata that is explicitly needed for the specific operation
      }
    }.toList()
  }

  @JvmOverloads
  fun contextMetas(
    metas: MutableList<MetaData> = mutableListOf(),
    context: String? = null
  ): List<MetaData> {
    return metas.also {
      if (USE_META_CONTEXT) {
        it.add(MetaData(key = "context", value = context ?: DEFAULT_META_CONTEXT))
      }
    }.toList()
  }

  /**
   * Append wallet metadata in the JS-canonical order for cross-SDK molecular-hash parity
   * (mirrors AtomMeta.setMetaWallet). Adds the 7 PREFIXED keys — walletTokenSlug, walletBundleHash,
   * walletAddress, walletPosition, walletBatchId, walletPubkey, walletCharacters — in that insertion
   * order, each only when non-null/non-empty (empty/None values are hash-skipped anyway, matching JS).
   */
  fun setMetaWallet(metas: MutableList<MetaData>, wallet: Wallet): MutableList<MetaData> {
    wallet.token.takeIf { it.isNotEmpty() }?.let {
      metas.add(MetaData(key = "walletTokenSlug", value = it))
    }
    wallet.bundle?.takeIf { it.isNotEmpty() }?.let {
      metas.add(MetaData(key = "walletBundleHash", value = it))
    }
    wallet.address?.takeIf { it.isNotEmpty() }?.let {
      metas.add(MetaData(key = "walletAddress", value = it))
    }
    wallet.position?.takeIf { it.isNotEmpty() }?.let {
      metas.add(MetaData(key = "walletPosition", value = it))
    }
    wallet.batchId?.takeIf { it.isNotEmpty() }?.let {
      metas.add(MetaData(key = "walletBatchId", value = it))
    }
    wallet.pubkey?.takeIf { it.isNotEmpty() }?.let {
      metas.add(MetaData(key = "walletPubkey", value = it))
    }
    wallet.characters?.takeIf { it.isNotEmpty() }?.let {
      metas.add(MetaData(key = "walletCharacters", value = it))
    }
    return metas
  }

  /**
   * Add user remainder atom for ContinuID. The ContinuID head is a USER wallet (mirrors JS
   * Molecule.addContinuIdAtom): a missing or non-USER [userRemainderWallet] is replaced with a USER
   * wallet derived from the molecule secret, which also becomes the molecule's remainder wallet.
   */
  fun addUserRemainderAtom(userRemainderWallet: Wallet? = remainderWallet): Molecule {
    val headWallet = if (userRemainderWallet != null && userRemainderWallet.token == "USER") {
      userRemainderWallet
    } else {
      val moleculeSecret = secret?.takeIf { it.isNotEmpty() }
        ?: error("KnishIO: a ContinuID remainder needs the molecule secret.")
      Wallet.create(moleculeSecret, mlkemParameterSet = mlkemParameterSet, otsVersion = successorOtsVersion())
        .also { remainderWallet = it }
    }

    // ContinuID metadata for chain-integrity validation (mirrors JS Molecule.addContinuIdAtom).
    // Key ORDER is load-bearing for the cross-SDK molecular hash: previousPosition, pubkey, characters.
    // Built INLINE (not via finalMetas) so V-atoms stay empty; each entry only when truthy, like JS.
    val continuIdMeta = mutableListOf<MetaData>()
    sourceWallet.position?.takeIf { it.isNotEmpty() }?.let {
      continuIdMeta.add(MetaData(key = "previousPosition", value = it))
    }
    headWallet.pubkey?.takeIf { it.isNotEmpty() }?.let {
      continuIdMeta.add(MetaData(key = "pubkey", value = it))
    }
    headWallet.characters?.takeIf { it.isNotEmpty() }?.let {
      continuIdMeta.add(MetaData(key = "characters", value = it))
    }

    return addAtom(
      Atom(
        position = headWallet.position !!,
        walletAddress = headWallet.address !!,
        isotope = 'I',
        token = headWallet.token,
        batchId = headWallet.batchId,
        metaType = "walletBundle",
        metaId = headWallet.bundle,
        meta = continuIdMeta,
        index = generateIndex()
      )
    )
  }

  /**
   * Generates the next atomic index
   */
  fun generateIndex(): Int {
    return generateNextAtomIndex(atoms)
  }

  /**
   * Replenishes a non-finite token supply (contract 9.1): a C atom signed by the identity's USER
   * wallet, as [initTokenCreation] signs, followed by the ContinuID atom. The C value is [amount]
   * for a fungible token or the number of new [units] for a stackable one. Metas, in order: `action`
   * = `add`, then the `address`, `position` and `pubkey` of [creditedWallet] (the identity's wallet
   * for the token), its `batchId` when it has one, and `tokenUnits` for the new units.
   *
   * @throws StackableUnitAmountException when [units] are given with a different [amount].
   * @throws NegativeAmountException when the replenished value is not positive.
   */
  @JvmOverloads
  @Throws(NegativeAmountException::class, StackableUnitAmountException::class)
  fun replenishTokens(
    amount: Number?,
    token: String,
    creditedWallet: Wallet,
    units: List<TokenUnit> = emptyList()
  ): Molecule {
    if (units.isNotEmpty() && amount != null && amount.toDouble() != units.size.toDouble()) {
      throw StackableUnitAmountException()
    }
    val value: Number = if (units.isNotEmpty()) units.size else amount ?: 0
    if (value.toDouble() <= 0.0) {
      throw NegativeAmountException("Molecule::replenishTokens() - Amount to replenish must be positive!")
    }

    val meta = mutableListOf(
      MetaData(key = "action", value = "add"),
      MetaData(key = "address", value = creditedWallet.address),
      MetaData(key = "position", value = creditedWallet.position),
      MetaData(key = "pubkey", value = creditedWallet.pubkey)
    )
    creditedWallet.batchId?.takeIf { it.isNotEmpty() }?.let {
      meta.add(MetaData(key = "batchId", value = it))
    }
    if (units.isNotEmpty()) {
      meta.add(MetaData(key = "tokenUnits", value = Wallet.tokenUnitsJson(units)))
    }

    addAtom(
      Atom(
        position = sourceWallet.position !!,
        walletAddress = sourceWallet.address !!,
        isotope = 'C',
        token = sourceWallet.token,
        value = formatAtomValue(value),
        batchId = creditedWallet.batchId,
        metaType = "token",
        metaId = token,
        meta = meta,
        index = generateIndex()
      )
    )

    return addUserRemainderAtom(remainderWallet)
  }

  /**
   * Fuses the stackable units [fusedTokenUnitIds] (caller order, at least two) held by the source
   * wallet S into the one new unit [newTokenUnit] (contract 9.2), delivered to [recipientWallet].
   * Atoms, in order, with no ContinuID atom (S signs at its own position, as in a transfer):
   *  - V  S           -B      tokenUnits = the fused units in S's order (the SENT set)
   *  - V  burn wallet +(M-1)  tokenUnits = the fused units except the last, caller order
   *  - F  recipient   +1      tokenUnits = [N], N's metas.fusedTokenUnits = every fused unit
   *  - V  remainder   +(B-M)  tokenUnits = S's other units, S's order (the atom is emitted at 0)
   * The burn atom gets a fresh batch id when S has one; the caller sets the recipient's and the
   * remainder's batch ids, as for a transfer. The validator tombstones the last fused unit.
   *
   * @throws TransferBalanceException for fewer than two units, a unit S does not hold, or a new
   *   unit id S already holds.
   */
  @Throws(TransferBalanceException::class, BalanceInsufficientException::class)
  fun fuseToken(
    fusedTokenUnitIds: List<String>,
    newTokenUnit: TokenUnit,
    recipientWallet: Wallet
  ): Molecule {
    if (fusedTokenUnitIds.size < 2) {
      throw TransferBalanceException("Token fusion requires at least two token units")
    }

    val sourceUnits = sourceWallet.tokenUnits.toList()
    val sourceById = sourceUnits.associateBy { it.id }
    val fusedUnits = fusedTokenUnitIds.map {
      sourceById[it] ?: throw TransferBalanceException("Fused token unit ID = $it does not found in the source wallet.")
    }
    if (newTokenUnit.id in sourceById) {
      throw TransferBalanceException("Token fusion unit id already exists in the source wallet")
    }

    val balance = sourceWallet.balance
    val fusedCount = fusedTokenUnitIds.size
    if (balance < fusedCount) {
      throw BalanceInsufficientException()
    }

    // SENT (source) and KEPT (remainder) in source order; the burn takes all fused units but the last.
    sourceWallet.tokenUnits = sourceUnits.filter { it.id in fusedTokenUnitIds }.toMutableList()
    remainderWallet !!.tokenUnits = sourceUnits.filter { it.id !in fusedTokenUnitIds }.toMutableList()
    val burnWallet = Wallet.create(BURN_BUNDLE, sourceWallet.token, mlkemParameterSet = mlkemParameterSet).apply {
      initBatchId(sourceWallet)
      tokenUnits = fusedUnits.dropLast(1).toMutableList()
    }
    val newUnitMetas = kotlinx.serialization.json.JsonObject(
      mapOf("fusedTokenUnits" to kotlinx.serialization.json.JsonArray(fusedUnits.map { it.toTriple() }))
    )
    val newUnitsJson = kotlinx.serialization.json.JsonArray(listOf(newTokenUnit.toTriple(newUnitMetas))).toString()

    addAtom(
      Atom(
        position = sourceWallet.position !!,
        walletAddress = sourceWallet.address !!,
        isotope = 'V',
        token = sourceWallet.token,
        value = formatAtomValue(- balance),
        batchId = sourceWallet.batchId,
        meta = finalMetas(),
        index = generateIndex()
      )
    )

    addAtom(
      Atom(
        position = burnWallet.position ?: "",
        walletAddress = burnWallet.address ?: "",
        isotope = 'V',
        token = sourceWallet.token,
        value = formatAtomValue(fusedCount - 1),
        batchId = burnWallet.batchId,
        metaType = "walletBundle",
        metaId = BURN_BUNDLE,
        meta = finalMetas(wallet = burnWallet),
        index = generateIndex()
      )
    )

    addAtom(
      Atom(
        position = recipientWallet.position ?: "",
        walletAddress = recipientWallet.address ?: "",
        isotope = 'F',
        token = sourceWallet.token,
        value = formatAtomValue(1),
        batchId = recipientWallet.batchId,
        metaType = "walletBundle",
        metaId = recipientWallet.bundle,
        meta = listOf(MetaData(key = "tokenUnits", value = newUnitsJson)),
        index = generateIndex()
      )
    )

    return addAtom(
      Atom(
        position = remainderWallet !!.position !!,
        walletAddress = remainderWallet !!.address !!,
        isotope = 'V',
        token = sourceWallet.token,
        value = formatAtomValue(balance - fusedCount),
        batchId = remainderWallet !!.batchId,
        metaType = "walletBundle",
        metaId = remainderWallet !!.bundle,
        meta = finalMetas(wallet = remainderWallet),
        index = generateIndex()
      )
    )
  }

  /**
   * Burns some amount of tokens from a wallet
   */
  @JvmOverloads
  @Throws(NegativeAmountException::class)
  fun burnToken(
    amount: Number,
    walletBundle: String? = null // vestigial (JS parity): the burn always targets the all-zeros bundle
  ): Molecule {
    if (amount.toDouble() < 0.0) {
      throw NegativeAmountException("Molecule::burnToken() - Amount to burn must be positive!")
    }

    if (sourceWallet.balance - amount.toDouble() < 0.0) {
      throw BalanceInsufficientException()
    }

    // Burn-address wallet: the all-zeros bundle = token destruction. No secret, so it has
    // no position/address (coerced to "" below; the hash absorbs "" as a no-op). The
    // validator credits the burn amount to this unspendable bundle, satisfying V-isotope
    // conservation (sum == 0) while permanently destroying the tokens. Mirrors JS burnToken.
    // A batch-bearing source needs a batch id on every V atom (CheckMolecule.batchId), so the
    // burn atom gets a fresh one, as the fusion burn atom does.
    val burnWallet = Wallet.create(
      BURN_BUNDLE,
      sourceWallet.token,
      mlkemParameterSet = mlkemParameterSet
    ).apply { initBatchId(sourceWallet) }

    // V-atom 1: debit the ENTIRE source balance (UTXO model). Must be -balance (not -amount):
    // the burn target gets +amount and the remainder gets +(balance-amount), so the three
    // V-atoms sum to zero. -amount left the molecule unbalanced (validator: TransferUnbalanced)
    // and only emitted 2 atoms (validator requires exactly 3) — the pre-fix bug.
    addAtom(
      Atom(
        position = sourceWallet.position !!,
        walletAddress = sourceWallet.address !!,
        isotope = 'V',
        token = sourceWallet.token,
        value = formatAtomValue(- sourceWallet.balance),
        batchId = sourceWallet.batchId,
        meta = finalMetas(),
        index = generateIndex()
      )
    )

    // V-atom 2: credit the burn amount to the all-zeros burn address (destruction).
    addAtom(
      Atom(
        position = burnWallet.position ?: "",
        walletAddress = burnWallet.address ?: "",
        isotope = 'V',
        token = sourceWallet.token,
        value = formatAtomValue(amount.toDouble()),
        batchId = burnWallet.batchId,
        metaType = "walletBundle",
        metaId = burnWallet.bundle,
        meta = finalMetas(wallet = burnWallet),
        index = generateIndex()
      )
    )

    // V-atom 3: remainder back to the source identity.
    return addAtom(
      Atom(
        position = remainderWallet !!.position !!,
        walletAddress = remainderWallet !!.address !!,
        isotope = 'V',
        token = sourceWallet.token,
        value = formatAtomValue(sourceWallet.balance - amount.toDouble()),
        batchId = remainderWallet !!.batchId,
        metaType = "walletBundle",
        metaId = remainderWallet !!.bundle,
        meta = finalMetas(wallet = remainderWallet),
        index = generateIndex()
      )
    )
  }

  /**
   * Initialize a V-type molecule to transfer value from one wallet to another, with a third,
   * regenerated wallet receiving the remainder
   */
  @Throws(BalanceInsufficientException::class)
  fun initValue(
    recipientWallet: Wallet,
    amount: Number
  ): Molecule {
    if (sourceWallet.balance - amount.toDouble() < 0) {
      throw BalanceInsufficientException()
    }

    // Initializing a new Atom to remove the ENTIRE balance from source (UTXO model).
    // Must be -balance (not -amount): recipient gets +amount and remainder gets
    // +(balance-amount), so the three V-atoms sum to zero. Using -amount left the
    // molecule unbalanced (validator: TransferUnbalanced) whenever amount != balance;
    // the offline self-test masked it by transferring the whole balance.
    addAtom(
      Atom(
        position = sourceWallet.position !!,
        walletAddress = sourceWallet.address !!,
        isotope = 'V',
        token = sourceWallet.token,
        value = formatAtomValue(- sourceWallet.balance),
        batchId = sourceWallet.batchId,
        meta = finalMetas(),
        index = generateIndex()
      )
    )

    // Initializing a new Atom to add tokens to recipient.
    // A shadow/batched recipient (Wallet.create(bundleHash, token)) has no
    // position/address (it is keyed by bundle + batchId, assigned at claim time);
    // coerce null -> "" instead of asserting (the hash already absorbs "" for
    // null/empty position/walletAddress, so it stays consistent).
    addAtom(
      Atom(
        position = recipientWallet.position ?: "",
        walletAddress = recipientWallet.address ?: "",
        isotope = 'V',
        token = sourceWallet.token,
        value = formatAtomValue(amount.toDouble()),
        batchId = recipientWallet.batchId,
        metaType = "walletBundle",
        metaId = recipientWallet.bundle,
        meta = finalMetas(wallet = recipientWallet),
        index = generateIndex()
      )
    )

    return addAtom(
      Atom(
        position = remainderWallet !!.position !!,
        walletAddress = remainderWallet !!.address !!,
        isotope = 'V',
        token = sourceWallet.token,
        value = formatAtomValue(sourceWallet.balance - amount.toDouble()),
        batchId = remainderWallet !!.batchId,
        metaType = "walletBundle",
        metaId = remainderWallet !!.bundle,
        meta = finalMetas(wallet = remainderWallet),
        index = generateIndex()
      )
    )
  }

  /**
   * Initialize a buffer-deposit (B-isotope) molecule: debit the FULL source balance, deposit
   * [amount] into a new buffer wallet via a B-atom, and route the change back to the remainder.
   * The deposit-buffer half of the B/F isotope family; sibling of [initValue]. Mirrors the
   * JS/PHP reference so the three V+B atoms conserve to zero (source -balance + buffer +amount +
   * remainder +(balance-amount) = 0 — the validator's b_isotope conservation check). A partial
   * deposit (amount < balance) MUST still conserve via the full-balance debit + remainder.
   * Cross-SDK conservation lock: buffer_deposit_conservation (Batch BF).
   *
   * @param amount the amount to deposit into the buffer.
   * @param tradeRates rides for cross-SDK API parity (JS/PHP set bufferWallet.tradeRates); the
   *   Kotlin Wallet has no tradeRates field yet, so this parameter is currently unused.
   */
  @JvmOverloads
  @Throws(BalanceInsufficientException::class)
  fun initDepositBuffer(
    amount: Number,
    tradeRates: Map<String, Any> = emptyMap()
  ): Molecule {
    if (sourceWallet.balance - amount.toDouble() < 0) {
      throw BalanceInsufficientException()
    }

    // Create the buffer wallet (the B-atom destination), derived from the same secret.
    val bufferWallet = Wallet.create(
      secretOrBundle = secret,
      token = sourceWallet.token,
      batchId = sourceWallet.batchId,
      mlkemParameterSet = mlkemParameterSet,
      otsVersion = successorOtsVersion()
    )

    // Source V-atom: debit the ENTIRE balance (UTXO drain) so the B + remainder atoms conserve.
    addAtom(
      Atom(
        position = sourceWallet.position !!,
        walletAddress = sourceWallet.address !!,
        isotope = 'V',
        token = sourceWallet.token,
        value = formatAtomValue(- sourceWallet.balance),
        batchId = sourceWallet.batchId,
        meta = finalMetas(),
        index = generateIndex()
      )
    )

    // Buffer B-atom: credit the deposit amount to the buffer wallet.
    addAtom(
      Atom(
        position = bufferWallet.position !!,
        walletAddress = bufferWallet.address !!,
        isotope = 'B',
        token = sourceWallet.token,
        value = formatAtomValue(amount.toDouble()),
        batchId = bufferWallet.batchId,
        metaType = "walletBundle",
        metaId = bufferWallet.bundle,
        meta = finalMetas(wallet = bufferWallet),
        index = generateIndex()
      )
    )

    // Remainder V-atom: route the change (balance - amount) back to the remainder wallet.
    return addAtom(
      Atom(
        position = remainderWallet !!.position !!,
        walletAddress = remainderWallet !!.address !!,
        isotope = 'V',
        token = sourceWallet.token,
        value = formatAtomValue(sourceWallet.balance - amount.toDouble()),
        batchId = remainderWallet !!.batchId,
        metaType = "walletBundle",
        metaId = remainderWallet !!.bundle,
        meta = finalMetas(wallet = remainderWallet),
        index = generateIndex()
      )
    )
  }

  /**
   * Initialize a buffer-WITHDRAW (B-isotope) molecule: debit the FULL source balance via a
   * B-atom, credit N recipients with V-atoms, and route the change back via a remainder B-atom
   * (a BVB / BV..VB molecule). The withdraw half of the B/F buffer family; inverse of
   * [initDepositBuffer]. Mirrors the JS/PHP/Rust/Python reference so the B+V atoms conserve to
   * zero (source -balance + Σ recipients + remainder +(balance-Σ) = 0).
   *
   * The remainder wallet must be a FRESH position (contract 9.6): a remainder at the source's
   * signing position sits behind a consumed one-time key, and validator 0.6.1 rejects it with
   * "Value may not be credited to a consumed signing position".
   *
   * @param recipients map of recipient bundle-hash -> amount.
   */
  @Throws(BalanceInsufficientException::class)
  fun initWithdrawBuffer(
    recipients: Map<String, Number>
  ): Molecule {
    val amount = recipients.values.sumOf { it.toDouble() }
    if (sourceWallet.balance - amount < 0) {
      throw BalanceInsufficientException()
    }

    // Source B-atom: debit the ENTIRE balance (UTXO drain) so the V + remainder atoms conserve.
    addAtom(
      Atom(
        position = sourceWallet.position !!,
        walletAddress = sourceWallet.address !!,
        isotope = 'B',
        token = sourceWallet.token,
        value = formatAtomValue(- sourceWallet.balance),
        batchId = sourceWallet.batchId,
        metaType = "walletBundle",
        metaId = sourceWallet.bundle,
        meta = finalMetas(wallet = sourceWallet),
        index = generateIndex()
      )
    )

    // Recipient V-atoms: credit each recipient bundle (no wallet — keyed by metaId = bundle).
    recipients.forEach { (recipientBundle, recipientAmount) ->
      addAtom(
        Atom(
          position = "",
          walletAddress = "",
          isotope = 'V',
          token = sourceWallet.token,
          value = formatAtomValue(recipientAmount.toDouble()),
          batchId = if (sourceWallet.batchId != null) Crypto.generateBatchId() else null,
          metaType = "walletBundle",
          metaId = recipientBundle,
          meta = listOf(),
          index = generateIndex()
        )
      )
    }

    // Remainder B-atom: route the change (balance - Σamounts) back to the remainder wallet.
    return addAtom(
      Atom(
        position = remainderWallet !!.position !!,
        walletAddress = remainderWallet !!.address !!,
        isotope = 'B',
        token = sourceWallet.token,
        value = formatAtomValue(sourceWallet.balance - amount),
        batchId = remainderWallet !!.batchId,
        metaType = "walletBundle",
        metaId = remainderWallet !!.bundle,
        meta = finalMetas(wallet = remainderWallet),
        index = generateIndex()
      )
    )
  }

  /**
   * Initialize a MULTI-recipient V-type molecule: one source debits its FULL balance to fund
   * N recipients (each its own amount + stackable units) plus a remainder back to the sender.
   * Multi-recipient sibling of initValue (WP line 544). recipientWallets is parallel to amounts.
   */
  fun initValues(
    recipientWallets: List<Wallet>,
    amounts: List<Number>
  ): Molecule {
    val total = amounts.sumOf { it.toDouble() }
    if (sourceWallet.balance - total < 0) {
      throw BalanceInsufficientException()
    }

    // Source atom: debit the ENTIRE balance (UTXO drain); carries the SENT union of token units
    addAtom(
      Atom(
        position = sourceWallet.position !!,
        walletAddress = sourceWallet.address !!,
        isotope = 'V',
        token = sourceWallet.token,
        value = formatAtomValue(- sourceWallet.balance),
        batchId = sourceWallet.batchId,
        meta = finalMetas(),
        index = generateIndex()
      )
    )

    // One atom per recipient: +amount_i, walletBundle -> recipient bundle, its own SENT units.
    // Shadow recipients (Wallet.create(bundle, token)) have no position/address -> coerce null to "".
    recipientWallets.forEachIndexed { i, recipientWallet ->
      addAtom(
        Atom(
          position = recipientWallet.position ?: "",
          walletAddress = recipientWallet.address ?: "",
          isotope = 'V',
          token = sourceWallet.token,
          value = formatAtomValue(amounts[i].toDouble()),
          batchId = recipientWallet.batchId,
          metaType = "walletBundle",
          metaId = recipientWallet.bundle,
          meta = finalMetas(wallet = recipientWallet),
          index = generateIndex()
        )
      )
    }

    // Remainder atom: +(balance - total), walletBundle -> sender bundle, KEPT units
    return addAtom(
      Atom(
        position = remainderWallet !!.position !!,
        walletAddress = remainderWallet !!.address !!,
        isotope = 'V',
        token = sourceWallet.token,
        value = formatAtomValue(sourceWallet.balance - total),
        batchId = remainderWallet !!.batchId,
        metaType = "walletBundle",
        metaId = remainderWallet !!.bundle,
        meta = finalMetas(wallet = remainderWallet),
        index = generateIndex()
      )
    )
  }

  /**
   * Builds Atoms to define a new wallet on the ledger
   */
  fun initWalletCreation(newWallet: Wallet): Molecule {
    // Build the C-atom meta: the 7 PREFIXED wallet* keys via setMetaWallet, in JS insertion order
    // (mirrors JS `new AtomMeta().setMetaWallet(newWallet)`). Replaces the prior unprefixed
    // address/token/bundle/position/amount/batchId list, and sources metaId/batchId from the NEW
    // wallet (JS uses newWallet.address / newWallet.batchId, not the source wallet's).
    val metas = mutableListOf<MetaData>()
    setMetaWallet(metas, newWallet)

    addAtom(
      Atom(
        position = sourceWallet.position !!,
        walletAddress = sourceWallet.address !!,
        isotope = 'C',
        token = sourceWallet.token,
        batchId = newWallet.batchId,
        metaType = "wallet",
        metaId = newWallet.address,
        meta = finalMetas(
          metas = contextMetas(metas).toMutableList(), wallet = sourceWallet
        ),
        index = generateIndex()
      )
    )

    return addUserRemainderAtom(remainderWallet)
  }

  /**
   * Initialize a C-type molecule to issue a new type of token
   */
  @JvmOverloads
  fun initTokenCreation(
    recipientWallet: Wallet,
    amount: Number,
    meta: MutableList<MetaData> = mutableListOf()
  ): Molecule {
    // Build the C-atom meta: user meta + the 7 PREFIXED wallet* keys via setMetaWallet, in JS
    // insertion order (mirrors JS `new AtomMeta(meta).setMetaWallet(recipientWallet)`). Replaces the
    // prior reflection loop, which injected only 4 keys (missing walletTokenSlug/walletBundleHash/
    // walletBatchId) in the wrong order.
    val metas = meta.toMutableList()
    setMetaWallet(metas, recipientWallet)

    // The primary atom tells the ledger that a certain amount of the new token is being issued.
    addAtom(
      Atom(
        position = sourceWallet.position !!,
        walletAddress = sourceWallet.address !!,
        isotope = 'C',
        token = sourceWallet.token,
        value = formatAtomValue(amount),
        batchId = recipientWallet.batchId,
        metaType = "token",
        metaId = recipientWallet.token,
        meta = finalMetas(metas = contextMetas(metas).toMutableList(), wallet = sourceWallet),
        index = generateIndex()
      )
    )

    // User remainder atom
    return addUserRemainderAtom(remainderWallet)
  }

  /**
   * Builds an R atom that attaches [rule] (a list of `{condition: [...], callback: [...]}` rules)
   * and [policy] (`read`/`write` holder lists) to a meta asset, followed by the ContinuID atom.
   * The `rule` and `policy` metas are written exactly as JS `Molecule.createRule()` writes them.
   *
   * @throws MetaMissingException when a rule has no condition or callback field
   * @throws RuleArgumentException when a condition or callback is incomplete
   */
  @JvmOverloads
  @Throws(MetaMissingException::class, RuleArgumentException::class, CodeException::class)
  fun createRule(
    metaType: String,
    metaId: String,
    rule: kotlinx.serialization.json.JsonArray,
    policy: kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.JsonObject(emptyMap())
  ): Molecule {
    val rules = kotlinx.serialization.json.JsonArray(rule.map { RuleMeta.rule(it) })
    val metas = mutableListOf(MetaData(key = "rule", value = rules.toString()))
    // JS AtomMeta.addPolicy passes the meta array's indexes as the keys to default
    metas.add(MetaData(key = "policy", value = RuleMeta.policy(policy, metas.indices.map { it.toString() })))

    addAtom(
      Atom(
        position = sourceWallet.position !!,
        walletAddress = sourceWallet.address !!,
        isotope = 'R',
        token = sourceWallet.token,
        batchId = sourceWallet.batchId,
        metaType = metaType,
        metaId = metaId,
        meta = finalMetas(metas = metas, wallet = sourceWallet),
        index = generateIndex()
      )
    )

    // User remainder atom
    return addUserRemainderAtom(remainderWallet)
  }

  /**
   * Init shadow wallet claim
   */
  fun initShadowWalletClaim(
    wallet: Wallet
  ): Molecule {

    // Build the C-atom meta: the shadowWalletClaim flag FIRST, then the 7 PREFIXED wallet* keys via
    // setMetaWallet, in JS insertion order (mirrors JS `setShadowWalletClaim(true)` delegating to
    // initWalletCreation → `[shadowWalletClaim, then setMetaWallet(wallet)]`). Replaces the prior
    // manual tokenSlug/walletAddress/walletPosition/batchId list.
    val metas = mutableListOf(
      MetaData(key = "shadowWalletClaim", value = "1")
    )
    setMetaWallet(metas, wallet)

    // Create an 'C' atom
    addAtom(
      Atom(
        position = sourceWallet.position !!,
        walletAddress = sourceWallet.address !!,
        isotope = 'C',
        token = sourceWallet.token,
        batchId = wallet.batchId,
        metaType = "wallet",
        metaId = wallet.address,
        meta = finalMetas(metas = contextMetas(metas).toMutableList(), wallet = sourceWallet),
        index = generateIndex()
      )
    )

    // User remainder atom
    return addUserRemainderAtom(remainderWallet)
  }

  /**
   * Builds Atoms to define a new identifier on the ledger
   */
  fun initIdentifierCreation(
    type: String, // phone or email
    contact: String, // phone number or email string
    code: String
  ): Molecule {
    val metas = mutableListOf(
      MetaData(key = "code", value = code), MetaData(key = "hash", value = Crypto.generateBundleHash(contact))
    )

    addAtom(
      Atom(
        position = sourceWallet.position !!,
        walletAddress = sourceWallet.address !!,
        isotope = 'C',
        token = sourceWallet.token,
        metaType = "identifier",
        metaId = type,
        meta = finalMetas(metas = metas, wallet = sourceWallet),
        index = generateIndex()
      )
    )

    return addUserRemainderAtom(remainderWallet)
  }

  /**
   * Initialize an M-type molecule with the given data
   */
  fun initMeta(
    meta: MutableList<MetaData>,
    metaType: String,
    metaId: String
  ): Molecule {

    // Initializing a new Atom to hold our metadata
    addAtom(
      Atom(
        position = sourceWallet.position !!,
        walletAddress = sourceWallet.address !!,
        isotope = 'M',
        token = sourceWallet.token,
        batchId = sourceWallet.batchId,
        metaType = metaType,
        metaId = metaId,
        meta = finalMetas(metas = meta, wallet = sourceWallet),
        index = generateIndex()
      )
    )

    // User remainder atom
    return addUserRemainderAtom(remainderWallet)
  }

  /**
   * Arranges atoms to request tokens from the node itself
   */
  @JvmOverloads
  fun initTokenRequest(
    token: String,
    amount: Number,
    metaType: String? = null,
    metaId: String? = null,
    meta: MutableList<MetaData> = mutableListOf(),
    batchId: String? = null
  ): Molecule {
    meta.find { mataData -> mataData.key == "token" }?.run { value = token } ?: meta.add(MetaData("token", token))
    // JS: meta.amount = String(amount), the same text as the atom value
    val amountText = formatAtomValue(amount)
    meta.find { mataData -> mataData.key == "amount" }?.run { value = amountText } ?: meta.add(MetaData("amount", amountText))

    addAtom(
      Atom(
        position = sourceWallet.position !!,
        walletAddress = sourceWallet.address !!,
        isotope = 'T',
        token = sourceWallet.token,
        value = formatAtomValue(amount),
        batchId = batchId,
        metaType = metaType,
        metaId = metaId,
        meta = finalMetas(metas = meta),
        index = generateIndex()
      )
    )

    // User remainder atom
    return addUserRemainderAtom(remainderWallet)
  }

  /**
   * Arranges atoms to request an authorization token from the node
   */
  fun initAuthorization(meta: MutableList<MetaData>): Molecule {

    // Initializing a new Atom to hold our metadata
    addAtom(
      Atom(
        position = sourceWallet.position !!,
        walletAddress = sourceWallet.address !!,
        isotope = 'U',
        token = sourceWallet.token,
        batchId = sourceWallet.batchId,
        meta = finalMetas(metas = meta),
        index = generateIndex()
      )
    )

    // ContinuID I-atom — registers the bundle's relay head on-ledger so subsequent molecules
    // advance the chain instead of falling to fresh genesis (mirror JS initAuthorization + every
    // other init*).
    return addUserRemainderAtom(remainderWallet)
  }

  /**
   * OTS version this molecule signs with: the source wallet's version (1 by default).
   */
  fun signingOtsVersion(): Int = sourceWallet.otsVersion

  /**
   * OTS version of the wallets this molecule creates for its signer (remainder, ContinuID,
   * buffer): the higher of the signing version and [minOtsVersion].
   */
  fun successorOtsVersion(): Int = maxOf(signingOtsVersion(), minOtsVersion)

  /**
   * Creates a one-time signature for a molecule and breaks it up across multiple atoms within that
   * molecule. The signature (2048 hex for v1, 8192 hex for v2) is then optionally base64-compressed.
   *
   * Signing a molecule made by a client (`KnishIOClient.createMolecule`) reserves the position there:
   * changing it and signing again, or signing another one at that position, throws
   * `UnknownOutcomeException`.
   */
  @JvmOverloads
  @Throws(AtomsMissingException::class, IllegalArgumentException::class, SignatureMalformedException::class)
  fun sign(
    anonymous: Boolean = false,
    compressed: Boolean = true
  ): String? {

    requireNotNull(secret) {
      "The molecule was created without a secret signature. The operation is not possible."
    }

    // Do we have atoms?
    if (atoms.isEmpty()) {
      throw AtomsMissingException()
    }

    // Derive the user's bundle
    if (! anonymous) {
      bundle = Crypto.generateBundleHash(secret)
    }

    // Hash atoms to get molecular hash
    molecularHash = Atom.hashAtoms(atoms = atoms)
    if (!CheckMolecule.isSignableHash(molecularHash)) {
      throw SignatureMalformedException()
    }

    val guard = signingGuard ?: return writeSignature(secret, compressed)
    return guard(this) { writeSignature(secret, compressed) }
  }

  private fun writeSignature(
    secret: String,
    compressed: Boolean
  ): String? {
    // Determine signing atom
    val signingAtom = atoms.first()

    // Generate the private signing key for this molecule using original secret (same as Wallet constructor)
    val key = Wallet.generatePrivateKey(
      secret = secret, token = signingAtom.token, position = signingAtom.position, otsVersion = signingOtsVersion()
    )

    // Building a one-time-signature
    var signatureFragments = signatureFragments(key)

    // Compressing the OTS
    if (compressed) {
      signatureFragments = Strings.hexToBase64(signatureFragments)
    }

    var lastPosition: String? = null

    // Chunking the signature across multiple atoms
    signatureFragments.chunked(
      ceil(signatureFragments.length.toDouble() / atoms.size).toInt()
    ).forEachIndexed { chunkCount, chunk ->
      atoms[chunkCount].otsFragment = chunk
      lastPosition = atoms[chunkCount].position
    }

    return lastPosition
  }

  @JvmOverloads
  fun signatureFragments(
    key: String,
    encode: Boolean = true
  ): String {

    // Subdivide Kk into 16 segments of 256 bytes (128 characters) each
    val keyChunks = key.chunked(128)

    // Convert Hm to numeric notation, and then normalize
    val normalizedHash = CheckMolecule.normalizedHash(molecularHash !!)

    // Building a one-time-signature
    return mutableListOf<String>().also {
      keyChunks.forEachIndexed { idx, keyChunk ->
        var workingChunk = keyChunk
        var iterationCount = 0
        // For signing (encode=true): iterate (8 - normalizedHash[idx]) times
        // For verification (encode=false): iterate (8 + normalizedHash[idx]) times
        val condition = if (encode) 8 - normalizedHash[idx]!! else 8 + normalizedHash[idx]!!

        while (iterationCount < condition) {
          workingChunk = Shake256.hash(workingChunk, 64)
          iterationCount ++
        }

        it.add(workingChunk)
      }
    }.joinToString("")
  }
}