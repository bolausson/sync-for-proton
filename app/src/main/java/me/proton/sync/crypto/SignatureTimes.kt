package me.proton.sync.crypto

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
            var pos = 0
            while (pos < bytes.size) {
                val head = u8(bytes, pos++)
                if (head and 0x80 == 0) break
                val tag: Int
                val length: Int
                if (head and 0x40 != 0) {
                    // The new packet format (RFC 9580 4.2.1); a partial length is never one of a signature packet's
                    tag = head and 0x3F
                    val first = u8(bytes, pos++)
                    length = when {
                        first < 192 -> first
                        first < 224 -> ((first - 192) shl 8) + u8(bytes, pos++) + 192
                        first == 255 -> u32(bytes, pos).toInt().also { pos += 4 }
                        else -> break
                    }
                } else {
                    // The legacy packet format (RFC 9580 4.2.2)
                    tag = (head shr 2) and 0x0F
                    length = when (head and 0x03) {
                        0 -> u8(bytes, pos++)
                        1 -> ((u8(bytes, pos) shl 8) or u8(bytes, pos + 1)).also { pos += 2 }
                        2 -> u32(bytes, pos).toInt().also { pos += 4 }
                        else -> bytes.size - pos
                    }
                }
                if (length < 0 || pos + length > bytes.size) break
                if (tag == SIGNATURE_PACKET) createdIn(bytes, pos, pos + length)?.let { times += it }
                pos += length
            }
        } catch (e: IndexOutOfBoundsException) {
            // A packet cut short: the times read before it stand
        }
        return times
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

    /** The binary of an ASCII-armored block: the lines between its BEGIN and END lines, after its headers, without its checksum. */
    private fun dearmored(armored: String): ByteArray? {
        val lines = armored.lines().map { it.trim() }
        val begin = lines.indexOfFirst { it.startsWith("-----BEGIN PGP ") }
        if (begin < 0) return null
        val end = (begin + 1 until lines.size).firstOrNull { lines[it].startsWith("-----END PGP ") } ?: return null
        var body = begin + 1
        // Armor headers ("Version: ...", "Comment: ..."), then the empty line before the data
        while (body < end && lines[body].contains(':')) body++
        val data = (body until end).map { lines[it] }.filter { it.isNotEmpty() && !it.startsWith("=") }.joinToString("")
        return try {
            java.util.Base64.getDecoder().decode(data)
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    private fun u8(bytes: ByteArray, at: Int): Int = bytes[at].toInt() and 0xFF

    private fun u32(bytes: ByteArray, at: Int): Long =
        (u8(bytes, at).toLong() shl 24) or (u8(bytes, at + 1).toLong() shl 16) or (u8(bytes, at + 2).toLong() shl 8) or u8(bytes, at + 3).toLong()

    private const val SIGNATURE_PACKET = 2
    private const val CREATION_TIME = 2
}
