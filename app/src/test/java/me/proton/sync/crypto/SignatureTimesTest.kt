package me.proton.sync.crypto

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Base64

/**
 * The dates a contact card's signature claims (SignatureTimes, 2.2.10, the second B-120 review, CLOCK-SKEW-LEAVE-OUT),
 * read without the bridge: a signature dated after this phone's clock fails go-crypto's check whoever made it, so its
 * failure is no verdict within two days (ContactCardSignature.datedAheadOfClock). Packets built here as RFC 9580 lays
 * them out and as GopenPGP 3.4.1 writes them (decoded from real ones it made: v4 with the creation time first and
 * critical, the issuer key id, a salt notation and the issuer fingerprint in the hashed area; v6, a post-quantum key's,
 * with four-octet area lengths and a salt). Built here rather than pasted, so the test holds no blob whose decoded bytes
 * the source snapshot's gate would have to read. The bridge side: native/gopenpgp-bridge/contact_clock_test.go. Made-up
 * values only.
 */
class SignatureTimesTest {

    private companion object {
        const val CREATED = 1_767_225_600L
    }

    private fun u16(n: Int) = byteArrayOf((n shr 8).toByte(), n.toByte())
    private fun u32(n: Long) = byteArrayOf((n shr 24).toByte(), (n shr 16).toByte(), (n shr 8).toByte(), n.toByte())

    /** A creation time subpacket (type 2), critical as GopenPGP writes it unless [critical] is false. */
    private fun created(time: Long, critical: Boolean = true) = byteArrayOf(5, if (critical) 0x82.toByte() else 2) + u32(time)

    /** An issuer fingerprint subpacket (type 33) of a v6 key: 32 octets. */
    private val issuer = byteArrayOf(34, 0xA1.toByte(), 6) + ByteArray(32) { it.toByte() }

    /** An issuer key id subpacket (type 16) and a v4 issuer fingerprint (type 33), as GopenPGP writes a v4 signature. */
    private val issuerV4 = byteArrayOf(9, 16) + ByteArray(8) { 0x0B } + byteArrayOf(22, 33, 4) + ByteArray(20) { 0x0C }

    /** A notation subpacket (type 20), human-readable, as the salt notation go-crypto adds to a v4 signature. */
    private fun notation(name: String, value: ByteArray): ByteArray {
        val body = byteArrayOf(0x80.toByte(), 0, 0, 0) + u16(name.length) + u16(value.size) + name.toByteArray() + value
        return byteArrayOf((body.size + 1).toByte(), 20) + body
    }

    /** A v4 signature packet's body: version, type, EdDSA, SHA-256, the hashed and unhashed areas, a made-up signature. */
    private fun v4(hashed: ByteArray, unhashed: ByteArray = ByteArray(0)) =
        byteArrayOf(4, 0, 22, 8) + u16(hashed.size) + hashed + u16(unhashed.size) + unhashed + byteArrayOf(0x12, 0x34) + ByteArray(66) { 7 }

    /** A v6 one (a post-quantum key's, RFC 9580 5.2.3): four-octet area lengths, a salt, a made-up signature. */
    private fun v6(hashed: ByteArray, unhashed: ByteArray = ByteArray(0)) =
        byteArrayOf(6, 0, 30, 10) + u32(hashed.size.toLong()) + hashed + u32(unhashed.size.toLong()) + unhashed +
            byteArrayOf(0x12, 0x34, 32) + ByteArray(32) { 9 } + ByteArray(400) { 5 }

    /** [body] as a signature packet (tag 2) in the new format, its length in one, two or five octets as it needs. */
    private fun packet(body: ByteArray): ByteArray {
        val length = when {
            body.size < 192 -> byteArrayOf(body.size.toByte())
            body.size < 8384 -> (body.size - 192).let { byteArrayOf(((it shr 8) + 192).toByte(), it.toByte()) }
            else -> byteArrayOf(0xFF.toByte()) + u32(body.size.toLong())
        }
        return byteArrayOf(0xC2.toByte()) + length + body
    }

    /** [body] as a signature packet in the legacy format (tag 2), with a two-octet length. */
    private fun legacyPacket(body: ByteArray) = byteArrayOf((0x80 or (2 shl 2) or 1).toByte()) + u16(body.size) + body

    private fun armored(vararg packets: ByteArray, headers: String = ""): String {
        val all = ByteArrayOutputStream().apply { packets.forEach { write(it) } }.toByteArray()
        return "-----BEGIN PGP SIGNATURE-----\n$headers\n" +
            Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(all) + "\n=AAAA\n-----END PGP SIGNATURE-----"
    }

    @Test
    fun `the date of a signature laid out as GopenPGP writes one, the app's (binary) and Proton's web's (text)`() {
        for (type in listOf<Byte>(0, 1)) {
            // Version 4, the signature type, EdDSA, SHA-512; the hashed area as GopenPGP fills it, the creation time first.
            val hashed = created(CREATED) + issuerV4 + notation("salt@example.test", ByteArray(16) { 0x5A })
            val body = byteArrayOf(4, type, 22, 10) + u16(hashed.size) + hashed + u16(0) + byteArrayOf(0x12, 0x34) + ByteArray(68) { 7 }
            val signature = armored(packet(body))
            assertEquals(listOf(CREATED), SignatureTimes.created(signature))
            // With CRLF line ends, and indented as a log or a copy may leave it.
            assertEquals(listOf(CREATED), SignatureTimes.created(signature.replace("\n", "\r\n")))
            assertEquals(listOf(CREATED), SignatureTimes.created(signature.lines().joinToString("\n") { "  $it" }))
        }
    }

    @Test
    fun `the date of a v6 and a v4 packet, in either packet format, with or without armor headers`() {
        val v6 = packet(v6(created(CREATED) + issuer))
        assertEquals(listOf(CREATED), SignatureTimes.created(armored(v6)))
        // Long enough for a two-octet length, as a real ML-DSA signature is.
        assertEquals(listOf(CREATED + 5), SignatureTimes.created(armored(packet(v6(issuer + created(CREATED + 5))))))
        assertEquals(listOf(CREATED), SignatureTimes.created(armored(packet(v4(created(CREATED, critical = false))))))
        assertEquals(listOf(CREATED), SignatureTimes.created(armored(legacyPacket(v4(created(CREATED))))))
        assertEquals(listOf(CREATED), SignatureTimes.created(armored(v6, headers = "Version: GopenPGP 3.4.1\nComment: https://gopenpgp.org\n")))
        // A v3 packet carries its date in a field of its own.
        val v3 = byteArrayOf(3, 5, 0) + u32(CREATED) + ByteArray(8) + byteArrayOf(1, 8, 0x12, 0x34) + ByteArray(20)
        assertEquals(listOf(CREATED), SignatureTimes.created(armored(packet(v3))))
    }

    @Test
    fun `each signature packet's date, and only the hashed one`() {
        // Two signatures in one block (two keys): both dates.
        assertEquals(listOf(CREATED, CREATED + 60), SignatureTimes.created(armored(packet(v4(created(CREATED))), packet(v6(created(CREATED + 60))))))
        // A date in the unhashed area is no part of what the signature covers, and go-crypto takes none from there.
        assertEquals(emptyList<Long>(), SignatureTimes.created(armored(packet(v4(issuer, unhashed = created(CREATED))))))
        // A packet of another kind (a literal data packet, tag 11) is passed over.
        val literal = byteArrayOf(0xCB.toByte(), 3, 'b'.code.toByte(), 0, 0)
        assertEquals(listOf(CREATED), SignatureTimes.created(armored(literal, packet(v4(created(CREATED))))))
    }

    @Test
    fun `nothing that cannot be read gives a date, and nothing here throws`() {
        for (text in listOf(
            null, "", "-----BEGIN PGP SIGNATURE-----\n\nmadeup\n-----END PGP SIGNATURE-----", "not armored at all",
            "-----BEGIN PGP SIGNATURE-----\n\n" + Base64.getEncoder().encodeToString(byteArrayOf(0x7F, 1, 2)) + "\n-----END PGP SIGNATURE-----",
            // Cut short: the packet says it holds more than there is.
            armored(packet(v4(created(CREATED))).copyOf(20)),
            // An area length past the packet's end.
            armored(packet(byteArrayOf(4, 0, 22, 8, 0x7F, 0x7F, 5, 2))),
            // A subpacket length past its area.
            armored(packet(v4(byteArrayOf(40, 2) + u32(CREATED)))),
            // No END line.
            armored(packet(v4(created(CREATED)))).substringBefore("-----END"),
        )) {
            assertEquals(text.toString(), emptyList<Long>(), SignatureTimes.created(text))
        }
        // A version this app never meets (v5): no date rather than a guess.
        assertEquals(emptyList<Long>(), SignatureTimes.created(armored(packet(byteArrayOf(5, 0, 22, 8) + u32(6) + created(CREATED)))))
    }
}
