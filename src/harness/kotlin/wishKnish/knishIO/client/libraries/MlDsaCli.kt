package wishKnish.knishIO.client.libraries

import org.bouncycastle.util.encoders.Hex
import wishKnish.knishIO.client.Wallet
import java.util.Base64
import kotlin.system.exitProcess

/*
 * ML-DSA-87 command-line helper for the cross-SDK matrix (scripts/mldsa-matrix.sh).
 *
 * Byte arguments are lowercase hex, `-` meaning empty; secret, token and position are literal
 * text. One line on stdout. Exit 0 on success (a `false` verdict included), 2 on bad usage, 1 on
 * any other failure with the reason on stderr.
 *
 * Test helper: secrets and seeds are command-line arguments. Use test vectors only.
 */

private const val USAGE = """Usage: MlDsaCliKt backend
       MlDsaCliKt pubkey <seed>
       MlDsaCliKt sign <seed> <message> <context>
       MlDsaCliKt sign-deterministic <seed> <message> <context>
       MlDsaCliKt verify <publicKey> <message> <signature> <context>
       MlDsaCliKt wallet-pubkey <secret> <token> <position> <otsVersion>
       MlDsaCliKt wallet-sign <secret> <token> <position> <otsVersion> <message>"""

private class UsageException(message: String) : Exception(message)

private fun hexArg(value: String): ByteArray {
    if (value == "-") return ByteArray(0)
    if (value.length % 2 != 0 || !value.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
        throw UsageException("invalid hex argument")
    }
    return Hex.decode(value)
}

private fun seedArg(value: String): ByteArray {
    val seed = hexArg(value)
    if (seed.size != MlDsa87.SEED_BYTES) throw UsageException("seed must be ${MlDsa87.SEED_BYTES} bytes")
    return seed
}

private fun wallet(secret: String, token: String, position: String, ots: String): Wallet {
    val otsVersion = when (ots) {
        "1" -> 1
        "2" -> 2
        else -> throw UsageException("otsVersion must be 1 or 2, got $ots")
    }
    return Wallet(secret = secret, token = token, position = position, otsVersion = otsVersion)
}

private fun run(args: Array<String>): String {
    val command = args.firstOrNull() ?: throw UsageException("missing command")
    val arity = mapOf(
        "backend" to 1, "pubkey" to 2, "sign" to 4, "sign-deterministic" to 4,
        "verify" to 5, "wallet-pubkey" to 5, "wallet-sign" to 6
    )
    if (arity[command] != args.size) throw UsageException("unknown command or wrong number of arguments")
    return when (command) {
        "backend" -> "bouncycastle"
        "pubkey" -> Hex.toHexString(MlDsa87.publicKeyFromSeed(seedArg(args[1])))
        "sign" -> Hex.toHexString(MlDsa87.sign(seedArg(args[1]), hexArg(args[2]), hexArg(args[3])))
        "sign-deterministic" ->
            Hex.toHexString(MlDsa87.signDeterministic(seedArg(args[1]), hexArg(args[2]), hexArg(args[3])))
        "verify" ->
            MlDsa87.verify(hexArg(args[1]), hexArg(args[2]), hexArg(args[3]), hexArg(args[4])).toString()
        "wallet-pubkey" -> {
            val publicKey = wallet(args[1], args[2], args[3], args[4]).mldsaPublicKey()
                ?: error("wallet has no key")
            Hex.toHexString(Base64.getDecoder().decode(publicKey))
        }
        else -> {
            val message = hexArg(args[5])
            Hex.toHexString(wallet(args[1], args[2], args[3], args[4]).signMlDsa(message))
        }
    }
}

fun main(args: Array<String>) {
    val line = try {
        run(args)
    } catch (e: UsageException) {
        System.err.println("MlDsaCliKt: ${e.message}\n$USAGE")
        exitProcess(2)
    } catch (e: Exception) {
        System.err.println("MlDsaCliKt: ${e.message ?: e.javaClass.name}")
        exitProcess(1)
    }
    println(line)
}
