package me.proton.sync.crypto

/**
 * The version of the key packet (PKESK) an event's SharedKeyPacket holds, read from its header (2.2.10, B-113). Pure, so
 * it is tested without a device.
 *
 * Every key packet Proton writes today, and every one this app writes, is a v3 one: it names the cipher of the data it
 * opens (SEIPDv1). A v6 key packet (RFC 9580) names none; its data is an AEAD-protected SEIPDv2 packet, which carries the
 * cipher itself. So the session key KeyManager.recoverSessionKey recovers from a v6 one has no algorithm, and before
 * 2.2.10 an edit of such an event stayed dirty for good ("no key in the ring opened the SharedKeyPacket"). Data written
 * under that key must be SEIPDv2 too, or the event's own key packet no longer opens it: KeyManager.EventSessionKey.
 */
internal object KeyPacketVersion {

    /** OpenPGP packet tag 1: Public-Key Encrypted Session Key. */
    private const val TAG_PKESK = 1

    /**
     * The version octet of the PKESK [packet] starts with (3 or 6 in practice), or null when it does not start with a
     * complete PKESK header: another packet, an empty or cut one.
     */
    fun of(packet: ByteArray): Int? {
        if (packet.size < 2) return null
        val header = packet[0].toInt() and 0xff
        if (header and 0x80 == 0) return null
        val tag: Int
        val body: Int
        if (header and 0x40 != 0) {
            // New format: one octet of tag, then a length of one, two or five octets.
            tag = header and 0x3f
            val first = packet[1].toInt() and 0xff
            body = when {
                first < 192 -> 2
                first < 224 -> 3
                first == 255 -> 6
                else -> return null // a partial body length: never used for a key packet
            }
        } else {
            // Old format: the tag in bits 5 to 2, the length's size in bits 1 and 0 (3: no length, unusable here).
            tag = (header shr 2) and 0x0f
            body = when (header and 0x03) {
                0 -> 2
                1 -> 3
                2 -> 5
                else -> return null
            }
        }
        if (tag != TAG_PKESK || packet.size <= body) return null
        return packet[body].toInt() and 0xff
    }

    /**
     * Whether a session key of [length] octets from a v6 key packet can be written under. The bridge writes SEIPDv2 with
     * AES-256 (its profile's cipher), so only a 32-octet key fits; Proton uses AES-256 throughout. Any other is left as
     * it was rather than written under a cipher it was not made for.
     */
    fun aeadKeyUsable(length: Int): Boolean = length == AES_256_KEY_LENGTH

    private const val AES_256_KEY_LENGTH = 32
}
