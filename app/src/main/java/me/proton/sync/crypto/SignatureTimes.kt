package me.proton.sync.crypto

import me.proton.sync.crypto.PgpPackets.dearmored
import me.proton.sync.crypto.PgpPackets.packets
import me.proton.sync.crypto.PgpPackets.u32
import me.proton.sync.crypto.PgpPackets.u8

/**
 * The creation times an armored detached OpenPGP signature claims (2.2.10, B-120 review, finding CLOCK-SKEW-LEAVE-OUT;
 * ContactCardSignature.datedAheadOfClock): the bridge verifies a signature with go-crypto at this phone's clock and no
 * margin, and takes one made after it for expired, whoever made it, where Proton's web checks with the server's clock. A
 * phone that runs behind then saw a card Proton's web signed moments before as not verified, and an upload built on it
 * left out pins Proton Mail verifies and uses. Read from the signature itself, without the bridge (its AAR unchanged): the
 * creation time subpacket (type 2) in the hashed area of each signature packet, versions 4 and 6 (v6 is the post-quantum
 * key's), and the field of a version 3 one. Unauthenticated until the signature verifies, so only ever a reason to wait,
 * within a bound (ContactCardSignature.CLOCK_AHEAD_LIMIT_S). Pure, so it is tested without a device; nothing here throws.
 */
internal object SignatureTimes {

    /** Every creation time (Unix seconds) the signature packets of [armored] claim, in order; empty when none can be read. */
    fun created(armored: String?): List<Long> {
        val bytes = dearmored(armored ?: return emptyList()) ?: return emptyList()
        val times = ArrayList<Long>()
        try {
            for (packet in packets(bytes)) if (packet.tag == SIGNATURE_PACKET) createdIn(bytes, packet.start, packet.end)?.let { times += it }
        } catch (e: IndexOutOfBoundsException) {
            // A packet cut short: the times read before it stand
        }
        return times
    }

    /**
     * The times (Unix seconds) at which the key [armoredPublicKey] existed while none of the user ids it has now did
     * (2.2.12, B-131; AddressKeyToken.Verdict.BEFORE_NEW_USER_ID): from the key's creation to just before its oldest
     * certification of a user id, for a version 4 key where a day or more lies between the two. Null for every other key: one is
     * made with its user id, so nothing it signed is older, and seconds between the two are the making itself. A version 6
     * key needs no user id. The dates are the key block's own claim, unchecked, so the span only says which signatures to look
     * at once more (OldTokenSignature), never that one is good. Null for a revoked key too. Proton's web replaces the user id of a very old key it reactivates (WebClients
     * reactivateKeyHelper.ts, resetOrReplaceUserId).
     */
    fun beforeNewUserId(armoredPublicKey: String?): LongRange? {
        val bytes = dearmored(armoredPublicKey ?: return null) ?: return null
        return try {
            val packets = packets(bytes)
            val key = packets.firstOrNull()?.takeIf { it.tag == PUBLIC_KEY_PACKET && u8(bytes, it.start) == 4 } ?: return null
            val made = u32(bytes, key.start + 1)
            val own = packets.takeWhile { it.tag != PUBLIC_SUBKEY_PACKET }.filter { it.tag == SIGNATURE_PACKET && u8(bytes, it.start) == 4 }
            // A revoked key vouches for nothing.
            if (own.any { u8(bytes, it.start + 1) == KEY_REVOCATION }) return null
            val oldest = own.filter { u8(bytes, it.start + 1) in USER_ID_CERTIFICATIONS }
                .mapNotNull { createdIn(bytes, it.start, it.end) }
                .minOrNull() ?: return null
            if (oldest - made >= DAY_S) made until oldest else null
        } catch (e: IndexOutOfBoundsException) {
            null
        }
    }

    /** The creation time of the signature packet whose body is [start] until [end] in [bytes], or null when it has none. */
    private fun createdIn(bytes: ByteArray, start: Int, end: Int): Long? {
        val version = u8(bytes, start)
        if (version == 3) return if (start + 7 <= end && u8(bytes, start + 1) == 5) u32(bytes, start + 3) else null
        if (version != 4 && version != 6) return null
        // Version, signature type, public-key algorithm and hash algorithm, then the hashed area's length (4: 2 octets, 6: 4)
        var pos = start + 4
        val hashed = if (version == 4) ((u8(bytes, pos) shl 8) or u8(bytes, pos + 1)).also { pos += 2 } else u32(bytes, pos).toInt().also { pos += 4 }
        val hashedEnd = pos + hashed
        if (hashed < 0 || hashedEnd > end) return null
        while (pos < hashedEnd) {
            val first = u8(bytes, pos++)
            val length = when {
                first < 192 -> first
                first < 255 -> ((first - 192) shl 8) + u8(bytes, pos++) + 192
                else -> u32(bytes, pos).toInt().also { pos += 4 }
            }
            if (length < 1 || pos + length > hashedEnd) return null
            // The type without its critical bit
            if (u8(bytes, pos) and 0x7F == CREATION_TIME && length == 5) return u32(bytes, pos + 1)
            pos += length
        }
        return null
    }

    private const val SIGNATURE_PACKET = 2
    private const val PUBLIC_KEY_PACKET = 6
    private const val PUBLIC_SUBKEY_PACKET = 14
    /** The signature types that bind a user id to its key (RFC 9580 5.2.1.4 to 5.2.1.7) */
    private val USER_ID_CERTIFICATIONS = 0x10..0x13
    private const val KEY_REVOCATION = 0x20
    private const val DAY_S = 24L * 60 * 60
    private const val CREATION_TIME = 2
}
