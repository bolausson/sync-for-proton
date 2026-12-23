package me.proton.sync.crypto

import me.proton.sync.crypto.PgpPackets.u32
import me.proton.sync.crypto.PgpPackets.u8

/**
 * Whether an armored private key is locked with a password at all (2.2.12, B-131). Pure, so it is tested without a device.
 *
 * The app takes a user key for the account's own because the mailbox password opens it, and an address key without a token
 * too. But the bridge (gopenpgp's NewPrivateKeyFromArmored) opens a key that is not locked with any password, and one of
 * which only a part is locked with that part's. So somebody able to answer in Proton's place could have sent an unlocked key
 * of their own as either, and the check of the address keys' tokens would have been worth nothing. Proton's clients refuse
 * such a key: OpenPGP.js says "Key packet is already decrypted", gopenpgp's Key.Unlock, which go-proton-api calls, "key is
 * not locked". Checked here, as a change of the bridge needs its AAR rebuilt.
 *
 * This and go-crypto are two readers of one text, and whatever they read differently is a way past the check. So:
 *  - the bridge never gets the text Proton sent, only [Key.text], written anew from the packets read here;
 *  - only what belongs into a private key block is let through, each key packet read to its end. go-crypto goes on reading
 *    inside a marker packet or after a left-out secret, and the bridge crashes on a public subkey;
 *  - once the key is open, its public half must show the very parts read here, the first of them first ([Key.isWhole]). That
 *    catches what is left: go-crypto passes over a part it does not know and takes the next one for the key.
 */
internal object SecretKeyLock {

    /** The key is not taken: a part of it is not locked, or not to be read here. */
    class NotLocked(state: State) : Exception(
        if (state == State.UNREADABLE) "whether the key is locked could not be read, so it is not taken (B-131)"
        else "the key is not locked with a password, so it is not taken (B-131)"
    )

    enum class State {
        /** Every part of the key is locked. */
        LOCKED,

        /** The secret of a subkey is left out (GnuPG's "dummy"), every other part is locked. */
        SUBKEY_LEFT_OUT,

        /**
         * The secret of the first part, the key itself, is left out. Anybody can make such a part, put a locked subkey of the
         * account's under it, which the right password opens, and subkeys of their own beside it.
         */
        PRIMARY_LEFT_OUT,

        /** A part of the key lies open. */
        OPEN,

        /** Not a private key this can read to its end. */
        UNREADABLE,
    }

    /** A key that may be opened: [text] is what the bridge gets. */
    class Key(
        val text: String,
        val state: State,
        private val parts: List<ByteArray>,
        private val lockedParts: List<ByteArray>
    ) {

        /** Its first part is anybody's ([State.PRIMARY_LEFT_OUT]): it decrypts, and nothing is signed with it or encrypted to it. */
        val decryptsOnly: Boolean get() = state == State.PRIMARY_LEFT_OUT

        /**
         * The public numbers of the parts whose secret is there, the key itself or a subkey, and which the bridge opened: only those it shows in
         * [armoredPublicKey], the public half it gives of the open key ([isWhole]). What they signed, the account signed.
         */
        fun ownParts(armoredPublicKey: String): List<ByteArray> {
            val bytes = PgpPackets.dearmored(armoredPublicKey) ?: return emptyList()
            val shown = PgpPackets.packets(bytes).filter { it.tag == PUBLIC_KEY_PACKET || it.tag == PUBLIC_SUBKEY_PACKET }.map { bytes.copyOfRange(it.start, it.end) }
            return lockedParts.filter { part -> shown.any { it.contentEquals(part) } }
        }

        /**
         * Whether the bridge opened this key and nothing else: [armoredPublicKey], the public half it gives of it, has this
         * key's first part first and no part that is not this key's. A part may be missing: go-crypto passes over one it does
         * not know, and leaves a forwarding key's out of the public half.
         */
        fun isWhole(armoredPublicKey: String): Boolean {
            val bytes = PgpPackets.dearmored(armoredPublicKey) ?: return false
            val packets = PgpPackets.packets(bytes)
            if (packets.lastOrNull()?.end != bytes.size) return false
            val shown = packets.filter { it.tag == PUBLIC_KEY_PACKET || it.tag == PUBLIC_SUBKEY_PACKET }
            if (shown.firstOrNull()?.tag != PUBLIC_KEY_PACKET || shown.count { it.tag == PUBLIC_KEY_PACKET } != 1) return false
            val bodies = shown.map { bytes.copyOfRange(it.start, it.end) }
            return bodies.first().contentEquals(parts.first()) && bodies.drop(1).all { body -> parts.drop(1).any { it.contentEquals(body) } }
        }
    }

    /**
     * [armoredKey] to be opened; throws [NotLocked] unless it is locked. With [mayLeaveOut], for an address key, a part
     * whose secret is left out is let through, as such keys can be imported at Proton ([Key.decryptsOnly]). Never for a
     * user key, whose public half vouches for the address keys' tokens and the contact cards.
     */
    fun require(armoredKey: String, mayLeaveOut: Boolean): Key {
        val key = read(armoredKey) ?: throw NotLocked(State.UNREADABLE)
        val leftOut = key.state == State.SUBKEY_LEFT_OUT || key.state == State.PRIMARY_LEFT_OUT
        if (key.state != State.LOCKED && !(mayLeaveOut && leftOut)) throw NotLocked(key.state)
        return key
    }

    fun state(armoredKey: String): State = read(armoredKey)?.state ?: State.UNREADABLE

    private fun read(armoredKey: String): Key? {
        if (!armoredKey.trimStart().startsWith("-----BEGIN PGP $BLOCK-----")) return null
        val bytes = PgpPackets.dearmored(armoredKey) ?: return null
        val all = PgpPackets.packets(bytes)
        // Read to the very end, or a part this did not see could lie open.
        if (all.lastOrNull()?.end != bytes.size) return null
        val packets = ofTheKey(bytes, all)
        if (packets.firstOrNull()?.tag != SECRET_KEY_PACKET) return null
        if (packets.any { it.tag !in KEY_BLOCK_PACKETS } || packets.count { it.tag == SECRET_KEY_PACKET } != 1) return null
        return try {
            val parts = packets.filter { it.tag == SECRET_KEY_PACKET || it.tag == SECRET_SUBKEY_PACKET }
            val states = parts.map { stateOf(bytes, it) }
            // The worst of them: the states are in that order.
            val worst = states.maxByOrNull { it.ordinal } ?: return null
            if (worst == State.UNREADABLE) return null
            val public = parts.map { bytes.copyOfRange(it.start, afterPublicPart(bytes, it.start) ?: return null) }
            Key(PgpPackets.armored(bytes, packets, BLOCK), worst, public, public.filterIndexed { i, _ -> states[i] == State.LOCKED })
        } catch (e: IndexOutOfBoundsException) {
            null
        }
    }

    /**
     * [all] without what go-crypto passes over: packets that are no part of a key (a marker, trust, padding, private use), and a
     * subkey of a kind this does not know, with its signatures. Left out of [Key.text] too, so the bridge never sees them.
     */
    private fun ofTheKey(bytes: ByteArray, all: List<PgpPackets.Packet>): List<PgpPackets.Packet> {
        var unknown = false
        return all.filter { packet ->
            if (packet.tag == SECRET_SUBKEY_PACKET) unknown = packet.end - packet.start > 5 &&
                (u8(bytes, packet.start) != 4 && u8(bytes, packet.start) != 6 || u8(bytes, packet.start + 5) !in KNOWN_ALGORITHMS)
            else if (packet.tag != 2) unknown = false
            packet.tag !in PASSED_OVER && !unknown
        }
    }

    /** The state of one secret key or subkey packet (RFC 9580 5.5.3): the octet after its public part says how it is locked. */
    private fun stateOf(bytes: ByteArray, packet: PgpPackets.Packet): State {
        val v6 = u8(bytes, packet.start) == 6
        var pos = afterPublicPart(bytes, packet.start) ?: return State.UNREADABLE
        if (pos >= packet.end) return State.UNREADABLE
        val usage = u8(bytes, pos++)
        if (usage == 0) return State.OPEN
        if (usage != USAGE_AEAD && usage != USAGE_SHA1 && usage != USAGE_CHECKSUM) return State.UNREADABLE
        if (v6) pos++ // how long the fields up to the secret are
        pos++ // the cipher
        if (usage == USAGE_AEAD) pos++ // its mode
        if (v6) pos++ // how long the next field is
        if (pos >= packet.end) return State.UNREADABLE
        if (u8(bytes, pos) != S2K_LEFT_OUT) return State.LOCKED
        // Nothing after the mark: go-crypto stops at it and takes what follows for the next packet.
        if (pos + S2K_LEFT_OUT_LENGTH != packet.end) return State.UNREADABLE
        return if (packet.tag == SECRET_KEY_PACKET) State.PRIMARY_LEFT_OUT else State.SUBKEY_LEFT_OUT
    }

    /** Where the public part of the key packet at [start] ends, or null for a kind of key this does not know. */
    private fun afterPublicPart(bytes: ByteArray, start: Int): Int? {
        // Version, creation time and algorithm. Version 6 then says how long the rest is, which go-crypto does not look at.
        val v6 = u8(bytes, start) == 6
        if (!v6 && u8(bytes, start) != 4) return null
        val pos = start + if (v6) 10 else 6
        val end = afterMaterial(bytes, u8(bytes, start + 5), pos) ?: return null
        return end.takeIf { !v6 || (end - pos).toLong() == u32(bytes, start + 6) }
    }

    /** Where the public numbers of [algorithm] that start at [pos] end, or null for an algorithm this does not know. */
    private fun afterMaterial(bytes: ByteArray, algorithm: Int, pos: Int): Int? = when (algorithm) {
        1, 2, 3 -> afterNumbers(bytes, pos, 2) // RSA
        16 -> afterNumbers(bytes, pos, 3) // ElGamal
        17 -> afterNumbers(bytes, pos, 4) // DSA
        18 -> afterNumbers(bytes, afterField(bytes, pos), 1).let { afterField(bytes, it) } // ECDH: curve, point, KDF
        19, 22 -> afterNumbers(bytes, afterField(bytes, pos), 1) // ECDSA, EdDSA: curve, point
        25, 27 -> pos + 32 // X25519, Ed25519
        26 -> pos + 56 // X448
        28 -> pos + 57 // Ed448
        30 -> pos + 32 + 1952 // ML-DSA-65 + Ed25519
        31 -> pos + 57 + 2592 // ML-DSA-87 + Ed448
        35 -> pos + 32 + 1184 // ML-KEM-768 + X25519
        36 -> pos + 56 + 1568 // ML-KEM-1024 + X448
        else -> null
    }

    /** The end of [count] numbers (MPIs) from [pos]: each two octets of length in bits, then its octets. */
    private fun afterNumbers(bytes: ByteArray, pos: Int, count: Int): Int {
        var at = pos
        repeat(count) { at += 2 + (((u8(bytes, at) shl 8) or u8(bytes, at + 1)) + 7) / 8 }
        return at
    }

    /** The end of a field at [pos] whose first octet is its length. */
    private fun afterField(bytes: ByteArray, pos: Int): Int = pos + 1 + u8(bytes, pos)

    /** Apart from the line it stands in, which the public source snapshot's check takes for a real key. */
    private const val BLOCK = "PRIVATE KEY BLOCK"
    private const val SECRET_KEY_PACKET = 5
    private const val PUBLIC_KEY_PACKET = 6
    private const val SECRET_SUBKEY_PACKET = 7
    private const val PUBLIC_SUBKEY_PACKET = 14
    /** Signatures, the key, its subkeys, user ids and user attributes */
    private val KEY_BLOCK_PACKETS = setOf(2, SECRET_KEY_PACKET, SECRET_SUBKEY_PACKET, 13, 17)
    /** Marker, trust, padding, and the tags every reader passes over when it does not know them (RFC 9580 4.3) */
    private val PASSED_OVER = setOf(10, 12, 21) + (40..63)
    private val KNOWN_ALGORITHMS = setOf(1, 2, 3, 16, 17, 18, 19, 22, 25, 26, 27, 28, 30, 31, 35, 36)
    private const val USAGE_AEAD = 253
    private const val USAGE_SHA1 = 254
    private const val USAGE_CHECKSUM = 255
    private const val S2K_LEFT_OUT = 101
    /** The mark itself, a hash number, "GNU" and which kind of it */
    private const val S2K_LEFT_OUT_LENGTH = 6
}
