package me.proton.sync.crypto

import me.proton.sync.crypto.PgpPackets.u32
import me.proton.sync.crypto.PgpPackets.u8
import org.bouncycastle.crypto.ec.CustomNamedCurves
import org.bouncycastle.crypto.params.ECDomainParameters
import org.bouncycastle.crypto.params.ECPublicKeyParameters
import org.bouncycastle.crypto.signers.ECDSASigner
import org.bouncycastle.math.ec.rfc8032.Ed25519
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.MessageDigest

/**
 * The check of a token's signature that is older than the present user id of the user key that made it (2.2.12, B-131;
 * AddressKeyToken.Verdict.BEFORE_NEW_USER_ID). Pure, so it is tested without a device.
 *
 * go-crypto refuses such a signature before it does the arithmetic, as it finds no user id of that time
 * (SignatureTimes.beforeNewUserId). So the arithmetic is done here, with the key's own numbers: nobody without the user key
 * can make a signature that passes, whatever dates they write into a copy of the key. Only for what such a key can be: version
 * 4, RSA or Ed25519 (an address key also ECDSA, 2.2.12), and only for a plain signature (RFC 9580 5.2.4) with a hash of the SHA-2 family; anything else is not
 * verified. The bridge stays the judge of every other signature. Since the review of B-028 also for the passphrases of calendar keys ([madeByOne]).
 */
internal object OldTokenSignature {

    /**
     * Whether the key [armoredPublicKey] made [armoredSignature] over the one-line [text] at a time its present user id does
     * not cover, and not after [nowSeconds]. Never throws.
     */
    fun verifies(armoredPublicKey: String, text: String, armoredSignature: String, nowSeconds: Long): Boolean = try {
        val span = SignatureTimes.beforeNewUserId(armoredPublicKey)
        val key = PgpPackets.dearmored(armoredPublicKey)
        val signature = PgpPackets.dearmored(armoredSignature)
        if (span == null || key == null || signature == null) false
        else verifies(key, PgpPackets.packets(key).first(), text, signature, span, nowSeconds)
    } catch (e: IndexOutOfBoundsException) {
        false
    } catch (e: IllegalArgumentException) {
        false // no point of its curve
    }

    /**
     * Whether one of [parts], the public numbers of an address key and its subkeys whose secret the account holds (SecretKeyLock.Key.ownParts), made
     * [armoredSignature] over the one-line [text], not after [nowSeconds] (2.2.12, B-028: the passphrase of a calendar key). Asked where the bridge
     * says no, which goes by the dates and names in the key block besides:
     *  - Proton's web gives every key of an address a new user id when the user writes the address differently (its settings' "Edit":
     *    editInternalAddressHelper.ts, getRenamedAddressKeys) and when it reactivates or upgrades an old key. go-crypto then refuses all that the key signed
     *    before, the passphrase of every calendar the user has; Proton's web does not;
     *  - of a key without its main secret, only what its subkeys signed is the account's.
     * Never throws.
     */
    fun madeByOne(parts: List<ByteArray>, text: String, armoredSignature: String, nowSeconds: Long): Boolean {
        val signature = PgpPackets.dearmored(armoredSignature) ?: return false
        return parts.any { part ->
            try {
                u8(part, 0) == 4 && verifies(part, PgpPackets.Packet(PUBLIC_KEY_PACKET, 0, part.size), text, signature, null, nowSeconds)
            } catch (e: IndexOutOfBoundsException) {
                false
            } catch (e: IllegalArgumentException) {
                false // no point of its curve
            }
        }
    }

    /** With a [span], only a signature made in it. */
    private fun verifies(key: ByteArray, keyPacket: PgpPackets.Packet, text: String, signature: ByteArray, span: LongRange?, nowSeconds: Long): Boolean {
        val packet = PgpPackets.packets(signature).singleOrNull()?.takeIf { it.tag == 2 && it.end == signature.size } ?: return false
        val body = signature.copyOfRange(packet.start, packet.end)
        // Version, kind of signature (over octets, over a text: the same for one line), algorithm, hash, then the hashed part.
        if (u8(body, 0) != 4 || u8(body, 1) > 1 || '\n' in text || '\r' in text) return false
        val hash = HASHES[u8(body, 3)] ?: return false
        val hashedEnd = 6 + u16(body, 4)
        val made = madeAt(body, 6, hashedEnd) ?: return false
        if (span != null && made !in span || made > nowSeconds) return false
        var pos = hashedEnd + 2 + u16(body, hashedEnd)
        val digest = MessageDigest.getInstance(hash.name).run {
            update(text.toByteArray(Charsets.UTF_8))
            update(body, 0, hashedEnd)
            update(byteArrayOf(4, 0xFF.toByte(), (hashedEnd ushr 24).toByte(), (hashedEnd ushr 16).toByte(), (hashedEnd ushr 8).toByte(), hashedEnd.toByte()))
            digest()
        }
        if (u8(body, pos) != u8(digest, 0) || u8(body, pos + 1) != u8(digest, 1)) return false
        pos += 2
        val numbers = keyPacket.start + 6
        val algorithm = u8(key, keyPacket.start + 5)
        if (algorithm != u8(body, 2)) return false
        return when (algorithm) {
            1 -> {
                val (n, next) = number(key, numbers)
                val (e, _) = number(key, next)
                val (s, end) = number(body, pos)
                end == body.size && n.bitLength() >= 2047 && s < n && s.modPow(e, n) == BigInteger(1, padded(hash.prefix + digest, (n.bitLength() + 7) / 8))
            }
            22 -> {
                // The curve's name with its length, then the point: 0x40 and 32 octets
                val point = numbers + ED25519_LEGACY.size + 2
                val (r, next) = number(body, pos)
                val (s, end) = number(body, next)
                if (!key.copyOfRange(numbers, numbers + ED25519_LEGACY.size).contentEquals(ED25519_LEGACY)) return false
                if (u16(key, point - 2) != 263 || u8(key, point) != 0x40 || end != body.size || r.bitLength() > 256 || s.bitLength() > 256) return false
                Ed25519.verify(octets(r) + octets(s), 0, key, point + 1, digest, 0, digest.size)
            }
            19 -> {
                // ECDSA, which only an imported key signs with: the curve's number, then the point
                val name = key.copyOfRange(numbers + 1, numbers + 1 + u8(key, numbers))
                val curve = ECDSA_CURVES.entries.firstOrNull { it.value.contentEquals(name) }?.let { CustomNamedCurves.getByName(it.key) } ?: return false
                val at = numbers + 1 + name.size
                val point = curve.curve.decodePoint(key.copyOfRange(at + 2, at + 2 + (u16(key, at) + 7) / 8))
                val (r, next) = number(body, pos)
                val (s, end) = number(body, next)
                end == body.size && ECDSASigner().run {
                    init(false, ECPublicKeyParameters(point, ECDomainParameters(curve.curve, curve.g, curve.n, curve.h)))
                    verifySignature(digest, r, s)
                }
            }
            else -> false
        }
    }

    /**
     * When the signature was made, by the hashed subpackets of [body] from [start] until [end]; null when it says none, or says
     * more than Proton's clients write: an end of its validity, or anything a reader must understand that this does not.
     */
    private fun madeAt(body: ByteArray, start: Int, end: Int): Long? {
        var made: Long? = null
        var pos = start
        while (pos < end) {
            val first = u8(body, pos++)
            val length = when {
                first < 192 -> first
                first < 255 -> ((first - 192) shl 8) + u8(body, pos++) + 192
                else -> u32(body, pos).toInt().also { pos += 4 }
            }
            if (length < 1 || pos + length > end) return null
            val type = u8(body, pos)
            when (type and 0x7F) {
                2 -> if (length == 5 && made == null) made = u32(body, pos + 1) else return null
                3 -> return null
                16, 33 -> Unit // whose it is
                else -> if (type and 0x80 != 0) return null
            }
            pos += length
        }
        return made
    }

    /** The number (MPI) at [pos] and where it ends. */
    private fun number(bytes: ByteArray, pos: Int): Pair<BigInteger, Int> {
        val end = pos + 2 + (u16(bytes, pos) + 7) / 8
        if (end > bytes.size) throw IndexOutOfBoundsException()
        return BigInteger(1, bytes.copyOfRange(pos + 2, end)) to end
    }

    /** [number] in 32 octets. */
    private fun octets(number: BigInteger): ByteArray = number.toByteArray().let { b ->
        ByteArray(32) { i -> b.getOrElse(b.size - 32 + i) { 0 } }
    }

    /** What an RSA signature of [info] in [size] octets opens to (PKCS #1 v1.5). */
    private fun padded(info: ByteArray, size: Int): ByteArray = ByteArrayOutputStream().run {
        write(0); write(1)
        repeat(size - info.size - 3) { write(0xFF) }
        write(0); write(info, 0, info.size)
        toByteArray()
    }

    private fun u16(bytes: ByteArray, at: Int): Int = (u8(bytes, at) shl 8) or u8(bytes, at + 1)

    private class Hash(val name: String, val prefix: ByteArray)

    /** OpenPGP's numbers of the hashes, each with what stands before it in an RSA signature. */
    private val HASHES = mapOf(8 to ("SHA-256" to 1), 9 to ("SHA-384" to 2), 10 to ("SHA-512" to 3)).mapValues { (_, hash) ->
        val size = 32 + 16 * (hash.second - 1)
        Hash(hash.first, byteArrayOf(0x30, (17 + size).toByte(), 0x30, 0x0D, 6, 9, 0x60, 0x86.toByte(), 0x48, 1, 0x65, 3, 4, 2, hash.second.toByte(), 5, 0, 4, size.toByte()))
    }

    private const val PUBLIC_KEY_PACKET = 6

    /** The NIST curves by their numbers in a key, without the length before them. */
    private val ECDSA_CURVES = mapOf(
        "secp256r1" to byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 3, 1, 7),
        "secp384r1" to byteArrayOf(0x2B, 0x81.toByte(), 4, 0, 0x22),
        "secp521r1" to byteArrayOf(0x2B, 0x81.toByte(), 4, 0, 0x23),
    )

    /** The name of the curve Ed25519 in a version 4 key, after its length. */
    private val ED25519_LEGACY = byteArrayOf(9, 0x2B, 6, 1, 4, 1, 0xDA.toByte(), 0x47, 0x0F, 1)
}
