package me.proton.sync.crypto

import android.util.Base64
import at.favre.lib.crypto.bcrypt.BCrypt
import me.proton.sync.SyncLog
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Pure Kotlin implementation of Proton's SRP 6a authentication protocol.
 *
 * IMPORTANT: Proton uses little-endian byte order for all BigInteger operations.
 * The other parameters of Proton's variant: a 2048-bit modulus, SHA-512 stretched to 256 bytes
 * ([expandHash]) as the hash, and a password hash of bcrypt (cost 10, salt + "proton") over the
 * modulus ([hashPasswordV4]).
 */
object SrpCrypto {

    private const val TAG = "SrpCrypto"
    private const val SRP_LEN = SrpParameterCheck.BIT_LENGTH / 8 // 256 bytes
    private const val BCRYPT_PREFIX = "\$2a\$10\$"

    /**
     * Client secrets [computeProofs] draws for a scrambling parameter u other than 0 before it gives up, as it did
     * before 2.2.10 (go-srp draws until one works; u is 0 about once in 2^2048 draws).
     */
    private const val MAX_SECRET_DRAWS = 1000

    /**
     * Proton's SRP modulus key, the Ed25519 key that signs every modulus Proton's servers hand out.
     * Proton's own clients carry the same key (modulusPubkey in github.com/ProtonMail/go-srp).
     */
    internal const val SRP_MODULUS_KEY = """-----BEGIN PGP PUBLIC KEY BLOCK-----

xjMEXAHLgxYJKwYBBAHaRw8BAQdAFurWXXwjTemqjD7CXjXVyKf0of7n9Ctm
L8v9enkzggHNEnByb3RvbkBzcnAubW9kdWx1c8J3BBAWCgApBQJcAcuDBgsJ
BwgDAgkQNQWFxOlRjyYEFQgKAgMWAgECGQECGwMCHgEAAPGRAP9sauJsW12U
MnTQUZpsbJb53d0Wv55mZIIiJL2XulpWPQD/V6NglBd96lZKBmInSXX/kXat
Sv+y0io+LR8i2+jV+AbOOARcAcuDEgorBgEEAZdVAQUBAQdAeJHUz1c9+KfE
kSIgcBRE3WuXC4oj5a2/U3oASExGDW4DAQgHwmEEGBYIABMFAlwBy4MJEDUF
hcTpUY8mAhsMAAD/XQD8DxNI6E78meodQI+wLsrKLeHn32iLvUqJbVDhfWSU
WO4BAMcm1u02t4VKw++ttECPt+HUgPUq5pqQWe5Q2cW4TMsE
=Y4Mw
-----END PGP PUBLIC KEY BLOCK-----"""

    data class SrpProofs(
        val clientEphemeral: ByteArray,
        val clientProof: ByteArray,
        val expectedServerProof: ByteArray
    )

    /** The modulus does not carry a valid signature by Proton's modulus key, so the sign-in must stop. */
    class UnsignedModulusException(message: String) : SecurityException(message)

    /** An OpenPGP cleartext-signed message: the text its signature covers, and that signature. */
    internal class ClearSigned(val text: String, val armoredSignature: String)

    /**
     * The oldest auth version (auth info's Version) whose password hash this app has: 3 and 4 share it ([hashPasswordV4]).
     * An account of an older one hashes its password another way until Proton upgrades it, which its web sign-in does
     * (WebClients finalizeSignIn.ts). A sign-in stops before any proof for it (SrpAuthHandler.OldAuthVersionException).
     */
    const val OLDEST_AUTH_VERSION = 3

    /**
     * Main entry point: compute SRP proofs for authentication, of an account at [OLDEST_AUTH_VERSION] or later.
     *
     * @throws UnsignedModulusException when Proton's modulus key did not sign the modulus.
     * @throws SrpParameterCheck.RefusedException when the modulus or the server ephemeral fails go-srp's checks
     *   ([computeProofs] makes them before anything else, since 2.2.10).
     */
    fun generateSrpProofs(
        password: String,
        salt: String,
        signedModulus: String,
        serverEphemeral: String
    ): SrpProofs {
        val modulusBytes = readSignedModulus(signedModulus)
        val serverEphemeralBytes = Base64.decode(serverEphemeral, Base64.DEFAULT)

        SyncLog.d(TAG, "Modulus bytes: ${modulusBytes.size}, ServerEphemeral bytes: ${serverEphemeralBytes.size}")

        val hashedPassword = hashPasswordV4(password, salt, modulusBytes)

        // 2.2.10 (B-043): the time includes go-srp's checks, whose primality test is the one new cost of a sign-in.
        val started = System.nanoTime()
        val proofs = computeProofs(modulusBytes, serverEphemeralBytes, hashedPassword)
        val millis = (System.nanoTime() - started) / 1_000_000
        SyncLog.d(TAG, "SRP parameters pass go-srp's checks; proofs computed in $millis ms")
        return proofs
    }

    /**
     * Verify the server's proof matches what we expect.
     */
    fun verifyServerProof(expectedServerProof: ByteArray, serverProof: String): Boolean {
        val serverProofBytes = Base64.decode(serverProof, Base64.DEFAULT)
        return expectedServerProof.contentEquals(serverProofBytes)
    }

    /**
     * The modulus from Proton's signed message, once Proton's modulus key ([SRP_MODULUS_KEY]) is
     * shown to have signed it, the check Proton's own clients make. Without it the modulus could
     * come from anybody able to answer in Proton's place, and a modulus of their choosing could let
     * them test password guesses offline against the proof this app sends.
     *
     * [verify] stands in for the GopenPGP bridge in unit tests, which cannot load its native code.
     *
     * @throws UnsignedModulusException when the message is not cleartext-signed, or the signature
     *   does not verify.
     */
    internal fun readSignedModulus(
        signedModulus: String,
        verify: (text: String, armoredSignature: String) -> Boolean = ::verifyWithModulusKey
    ): ByteArray {
        val signed = try {
            splitClearSigned(signedModulus)
        } catch (e: IllegalArgumentException) {
            throw UnsignedModulusException("The modulus is not a signed message: ${e.message}")
        }
        if (!verify(signed.text, signed.armoredSignature)) {
            throw UnsignedModulusException("The modulus's signature does not verify with Proton's modulus key")
        }
        return java.util.Base64.getDecoder().decode(signed.text.filterNot { it.isWhitespace() })
    }

    /**
     * Split an OpenPGP cleartext-signed message (RFC 9580, section 7) into the text its signature
     * covers and the armored signature. The text comes out in the form it was signed in: dash
     * escapes removed, trailing spaces and tabs dropped from each line, lines joined with CRLF, and
     * no line break after the last one. Anything after the signature other than blank lines is
     * refused, as Proton's go-srp refuses it.
     *
     * @throws IllegalArgumentException when [message] is not shaped like a cleartext-signed message.
     */
    internal fun splitClearSigned(message: String): ClearSigned {
        val lines = message.replace("\r\n", "\n").split("\n")
        var i = lines.indexOfFirst { it.trimEnd() == "-----BEGIN PGP SIGNED MESSAGE-----" }
        require(i >= 0) { "no BEGIN PGP SIGNED MESSAGE line" }
        i++
        while (i < lines.size && lines[i].isNotBlank()) i++ // the armor headers, such as "Hash: SHA256"
        require(i < lines.size) { "no blank line after the headers" }
        i++
        val text = mutableListOf<String>()
        while (i < lines.size && lines[i].trimEnd() != "-----BEGIN PGP SIGNATURE-----") {
            val line = lines[i]
            text.add((if (line.startsWith("- ")) line.substring(2) else line).trimEnd(' ', '\t'))
            i++
        }
        require(i < lines.size) { "no signature" }
        val signatureStart = i
        while (i < lines.size && lines[i].trimEnd() != "-----END PGP SIGNATURE-----") i++
        require(i < lines.size) { "the signature does not end" }
        require(lines.drop(i + 1).all { it.isBlank() }) { "data after the signature" }
        return ClearSigned(
            text = text.joinToString("\r\n"),
            armoredSignature = lines.subList(signatureStart, i + 1).joinToString("\n")
        )
    }

    /** Does [armoredSignature] by [SRP_MODULUS_KEY] cover [text]? Checked in GopenPGP. */
    private fun verifyWithModulusKey(text: String, armoredSignature: String): Boolean {
        val ring = bridge.Bridge.newPublicKeyRing(SRP_MODULUS_KEY)
        try {
            return ring.verifyDetachedArmored(text, armoredSignature)
        } finally {
            ring.close()
        }
    }

    /**
     * Hash the password for SRP (auth version >= 3).
     *
     * Flow: bcrypt(password, salt+"proton") -> replace $2a$ with $2y$ ->
     *       expandHash(bcryptOutput || modulus)
     *
     * This is Proton's password hash for auth version 3 and later, the only one the app has ([OLDEST_AUTH_VERSION]).
     */
    private fun hashPasswordV4(password: String, salt: String, modulusBytes: ByteArray): ByteArray {
        // Decode salt, append "proton", take first 16 bytes for bcrypt
        val saltBinary = Base64.decode(salt, Base64.DEFAULT)
        val protonBytes = "proton".toByteArray(Charsets.UTF_8)
        val combined = ByteArray(saltBinary.size + protonBytes.size)
        System.arraycopy(saltBinary, 0, combined, 0, saltBinary.size)
        System.arraycopy(protonBytes, 0, combined, saltBinary.size, protonBytes.size)
        val bcryptSalt = bcryptBase64Encode(combined.copyOf(16))
            .let { if (it.length > 22) it.substring(0, 22) else it }

        // bcrypt hash
        val fullSaltStr = BCRYPT_PREFIX + bcryptSalt
        val rawSalt = bcryptBase64Decode(bcryptSalt).copyOf(16)

        val hashResult = PROTON_BCRYPT.hash(10, rawSalt, password.toByteArray(Charsets.UTF_8))
        var hashStr = String(hashResult, Charsets.UTF_8)

        // Proton uses $2y$ — replace prefix so the full hash string matches
        hashStr = hashStr.replace("\$2a\$", "\$2y\$")

        val hashBytes = hashStr.toByteArray(Charsets.UTF_8)

        // expandHash(bcryptOutput || modulus)
        return expandHash(hashBytes + modulusBytes)
    }

    /**
     * go-srp's checks on one sign-in's modulus and server ephemeral (SrpParameterCheck.checkParams), and on the
     * multiplier k the modulus gives (SrpParameterCheck.checkMultiplier). Added in 2.2.10 (B-043): [computeProofs]
     * makes them before anything else, as go-srp's GenerateProofs does, and the srp_modulus debug probe makes them
     * alone. Returns k.
     *
     * @throws SrpParameterCheck.RefusedException at the first check that fails.
     */
    internal fun checkParameters(modulusBytes: ByteArray, serverEphemeralBytes: ByteArray): BigInteger {
        val modulus = leToBigInt(modulusBytes)
        SrpParameterCheck.checkParams(
            SrpParameterCheck.BIT_LENGTH, leToBigInt(serverEphemeralBytes), SrpParameterCheck.GENERATOR, modulus
        )
        val multiplier = multiplier(modulus)
        SrpParameterCheck.checkMultiplier(multiplier, modulus)
        return multiplier
    }

    /**
     * k = H(g_le || N_le) mod N, each 256 bytes, as go-srp's computeMultiplier. Before 2.2.10 the hash read the
     * modulus as Proton sent it and k stayed unreduced: the same k mod N for every 256-byte modulus, which is all the
     * proofs use, but go-srp's bounds check needs the reduced value.
     */
    private fun multiplier(modulus: BigInteger): BigInteger =
        leToBigInt(expandHash(bigIntToLE(SrpParameterCheck.GENERATOR, SRP_LEN) + bigIntToLE(modulus, SRP_LEN)))
            .mod(modulus)

    /**
     * Whether [secret] is a client secret go-srp would draw (generateClientEphemeral): above 2 * 2048, so g^a wraps
     * the modulus and A never shows a, and below N - 1 ([modulusMinusOne]). Used since 2.2.10 (B-043); until then any
     * 2048 random bits were used, which gave valid proofs (g^a and the exponent depend only on a mod N - 1) but not
     * the secrets Proton's clients draw.
     */
    internal fun isUsableClientSecret(secret: BigInteger, modulusMinusOne: BigInteger): Boolean =
        secret > BigInteger.valueOf(2L * SrpParameterCheck.BIT_LENGTH) && secret < modulusMinusOne

    /**
     * Generate SRP client proofs, in go-srp's GenerateProofs order: its checks on the parameters first
     * ([checkParameters], since 2.2.10, so no proof is ever computed from a modulus or a server ephemeral that fails
     * them), then the client secret and ephemeral, then the proofs.
     * All BigInteger operations use LITTLE-ENDIAN byte order, matching Proton's protocol.
     * Internal and without logging so that the unit tests can run it against the server's side of the exchange.
     *
     * @throws SrpParameterCheck.RefusedException when a check fails.
     */
    internal fun computeProofs(
        modulusBytes: ByteArray,
        serverEphemeralBytes: ByteArray,
        hashedPassword: ByteArray,
        random: java.util.Random = SecureRandom()
    ): SrpProofs {
        val k = checkParameters(modulusBytes, serverEphemeralBytes)
        val N = leToBigInt(modulusBytes)
        val g = SrpParameterCheck.GENERATOR
        val B = leToBigInt(serverEphemeralBytes)
        val Nm1 = N.subtract(BigInteger.ONE)

        // x from hashed password (already 256 bytes from expandHash)
        val x = leToBigInt(hashedPassword)

        // The client secret a as go-srp draws it (uniform below N - 1, kept above 2 * 2048: isUsableClientSecret), and
        // the scrambling parameter u, which must not be 0: go-srp draws again until both work, and so does this.
        var a: BigInteger
        var ALE: ByteArray
        var u: BigInteger
        var draws = 0
        do {
            require(draws++ < MAX_SECRET_DRAWS) { "Failed to generate valid SRP parameters" }
            do {
                a = BigInteger(Nm1.bitLength(), random)
            } while (!isUsableClientSecret(a, Nm1))
            ALE = bigIntToLE(g.modPow(a, N), SRP_LEN)
            u = leToBigInt(expandHash(ALE + serverEphemeralBytes))
        } while (u.signum() == 0)

        // S = (B - k*g^x mod N) ^ (u*x + a) mod (N-1)
        val kgx = k.multiply(g.modPow(x, N)).mod(N)
        val base = B.subtract(kgx).mod(N).add(N).mod(N)
        val exp = u.multiply(x).add(a).mod(Nm1).add(Nm1).mod(Nm1)
        val S = base.modPow(exp, N)

        val SLE = bigIntToLE(S, SRP_LEN)

        // M1 = H(A_le || B_le || S_le): the client proof
        val M1 = expandHash(ALE + serverEphemeralBytes + SLE)

        // M2 = H(A_le || M1 || S_le): the expected server proof
        val M2 = expandHash(ALE + M1 + SLE)

        return SrpProofs(
            clientEphemeral = ALE,
            clientProof = M1,
            expectedServerProof = M2
        )
    }

    // --- Little-endian BigInteger conversions ---

    /**
     * Convert little-endian byte array to BigInteger.
     */
    private fun leToBigInt(bytes: ByteArray): BigInteger {
        val reversed = bytes.reversedArray()
        return BigInteger(1, reversed)
    }

    /**
     * Convert BigInteger to little-endian byte array, padded to `length` bytes.
     */
    private fun bigIntToLE(value: BigInteger, length: Int): ByteArray {
        val bytes = value.toByteArray()
        // Remove leading zero byte if present (sign byte)
        val unsigned = if (bytes.isNotEmpty() && bytes[0] == 0.toByte()) {
            bytes.copyOfRange(1, bytes.size)
        } else {
            bytes
        }
        // Reverse to little-endian
        val reversed = unsigned.reversedArray()
        // Pad or truncate to desired length
        return if (reversed.size >= length) {
            reversed.copyOf(length)
        } else {
            reversed + ByteArray(length - reversed.size)
        }
    }

    /**
     * Expand a byte array into 256 bytes using SHA-512.
     * Hashes input+[0], input+[1], input+[2], input+[3] and concatenates (4 * 64 = 256 bytes).
     */
    internal fun expandHash(input: ByteArray): ByteArray {
        val result = ByteArray(256)
        for (i in 0 until 4) {
            val md = MessageDigest.getInstance("SHA-512")
            md.update(input)
            md.update(byteArrayOf(i.toByte()))
            val hash = md.digest()
            System.arraycopy(hash, 0, result, i * 64, 64)
        }
        return result
    }

    // ---- bcrypt custom base64 ----
    // bcrypt uses a non-standard base64 alphabet

    private const val BCRYPT_BASE64_CHARS = "./ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"

    internal fun bcryptBase64Encode(data: ByteArray): String {
        val sb = StringBuilder()
        var i = 0
        while (i < data.size) {
            val b0 = data[i].toInt() and 0xFF
            sb.append(BCRYPT_BASE64_CHARS[(b0 shr 2) and 0x3F])

            if (i + 1 < data.size) {
                val b1 = data[i + 1].toInt() and 0xFF
                sb.append(BCRYPT_BASE64_CHARS[((b0 and 0x03) shl 4) or ((b1 shr 4) and 0x0F)])

                if (i + 2 < data.size) {
                    val b2 = data[i + 2].toInt() and 0xFF
                    sb.append(BCRYPT_BASE64_CHARS[((b1 and 0x0F) shl 2) or ((b2 shr 6) and 0x03)])
                    sb.append(BCRYPT_BASE64_CHARS[b2 and 0x3F])
                } else {
                    sb.append(BCRYPT_BASE64_CHARS[(b1 and 0x0F) shl 2])
                }
            } else {
                sb.append(BCRYPT_BASE64_CHARS[(b0 and 0x03) shl 4])
            }
            i += 3
        }
        return sb.toString()
    }

    internal fun bcryptBase64Decode(encoded: String): ByteArray {
        val result = mutableListOf<Byte>()
        var i = 0
        while (i < encoded.length) {
            val c0 = BCRYPT_BASE64_CHARS.indexOf(encoded[i])
            if (c0 < 0) break

            if (i + 1 >= encoded.length) break
            val c1 = BCRYPT_BASE64_CHARS.indexOf(encoded[i + 1])
            if (c1 < 0) break
            result.add(((c0 shl 2) or (c1 shr 4)).toByte())

            if (i + 2 >= encoded.length) break
            val c2 = BCRYPT_BASE64_CHARS.indexOf(encoded[i + 2])
            if (c2 < 0) break
            result.add((((c1 and 0x0F) shl 4) or (c2 shr 2)).toByte())

            if (i + 3 >= encoded.length) break
            val c3 = BCRYPT_BASE64_CHARS.indexOf(encoded[i + 3])
            if (c3 < 0) break
            result.add((((c2 and 0x03) shl 6) or c3).toByte())

            i += 4
        }
        return result.toByteArray()
    }

    // ---- bcrypt as Proton runs it ----

    /**
     * bcrypt as Proton's clients run it, for the SRP password hash ([hashPasswordV4]) and the key passphrase
     * (KeyManager.deriveMailboxPassword). bcrypt keys on at most 72 bytes, and Proton's implementations (go-srp
     * through github.com/ProtonMail/bcrypt, bcryptjs on the web) hash a longer password from its first 72 UTF-8
     * bytes, so such a password is a valid Proton password. `BCrypt.withDefaults()` refused it with an
     * IllegalArgumentException, which kept those accounts from signing in to the app until 2.0.0. The truncating
     * strategy gives the hash Proton's clients compute, and runs only on a password over 72 bytes, so every
     * shorter one hashes exactly as before.
     */
    internal val PROTON_BCRYPT: BCrypt.Hasher =
        BCrypt.with(at.favre.lib.crypto.bcrypt.LongPasswordStrategies.truncate(BCrypt.Version.VERSION_2A))
}
