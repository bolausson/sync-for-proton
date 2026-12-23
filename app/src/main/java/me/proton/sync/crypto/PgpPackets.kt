package me.proton.sync.crypto

/**
 * The packets of an armored OpenPGP block, read without the bridge (its AAR unchanged): for the dates of signatures and user
 * ids (SignatureTimes), for a signature older than its key's user id (OldTokenSignature) and for whether a private key is locked
 * (SecretKeyLock). Pure, so it is tested without a device.
 */
internal object PgpPackets {

    /** One packet: its [tag], and its body from [start] until [end]. */
    class Packet(val tag: Int, val start: Int, val end: Int)

    /** The packets of [bytes], in order, until one that cannot be read or is cut short. */
    fun packets(bytes: ByteArray): List<Packet> {
        val packets = ArrayList<Packet>()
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
                packets += Packet(tag, pos, pos + length)
                pos += length
            }
        } catch (e: IndexOutOfBoundsException) {
            // A header cut short: the packets read before it stand
        }
        return packets
    }

    /**
     * The binary of the first ASCII-armored block of [armored], read as go-crypto reads one (openpgp/armor), null where that
     * would pass over this block: a first line of 100 characters or more, a header line without a colon, no empty line before
     * the data. Null for a carriage return on its own too, which ends a line for some
     * readers and not for go-crypto. Until the second look at B-131 (2.2.12) this took such texts, and the block go-crypto
     * then went on to could be another one.
     */
    fun dearmored(armored: String): ByteArray? {
        val whole = armored.split('\n').map { it.removeSuffix("\r") }
        val begin = whole.indexOfFirst { it.trim().startsWith("-----BEGIN PGP ") }
        if (begin < 0 || whole[begin].length >= 100) return null
        val end = (begin + 1 until whole.size).firstOrNull { whole[it].trim().startsWith("-----END PGP ") } ?: return null
        if ((begin until end).any { '\r' in whole[it] }) return null
        val lines = whole.subList(begin + 1, end).map { it.trim() }
        // Headers ("Version: ...", "Comment: ..."), then the empty line before the data
        val headers = lines.indexOfFirst { it.isEmpty() }
        if (headers < 0 || lines.take(headers).any { ':' !in it }) return null
        // The checksum ends the data
        val data = lines.drop(headers + 1).takeWhile { !(it.length == 5 && it[0] == '=') }
        return try {
            java.util.Base64.getDecoder().decode(data.joinToString(""))
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    /** [packets] of [bytes] as an armored block of the kind [label], each with its length written out: read in one way only. */
    fun armored(bytes: ByteArray, packets: List<Packet>, label: String): String {
        val out = java.io.ByteArrayOutputStream()
        for (packet in packets) {
            val length = packet.end - packet.start
            out.write(0xC0 or packet.tag)
            out.write(0xFF)
            for (shift in intArrayOf(24, 16, 8, 0)) out.write(length ushr shift)
            out.write(bytes, packet.start, length)
        }
        return "-----BEGIN PGP $label-----\n\n" + java.util.Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(out.toByteArray()) +
            "\n-----END PGP $label-----\n"
    }

    fun u8(bytes: ByteArray, at: Int): Int = bytes[at].toInt() and 0xFF

    fun u32(bytes: ByteArray, at: Int): Long =
        (u8(bytes, at).toLong() shl 24) or (u8(bytes, at + 1).toLong() shl 16) or (u8(bytes, at + 2).toLong() shl 8) or u8(bytes, at + 3).toLong()
}
