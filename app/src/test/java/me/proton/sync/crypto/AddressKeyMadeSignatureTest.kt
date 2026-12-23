package me.proton.sync.crypto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * B-028 (2.2.12, its review): the passphrase of a calendar key signed before the address key got its present user id, which Proton's web gives it when the
 * user writes the address differently. go-crypto refuses such a signature, Proton's web does not, and with the first version of the check every calendar
 * older than that change would have been gone from the phone. Made-up keys and passphrases, signed with OpenPGP.js as Proton's web does.
 */
class AddressKeyMadeSignatureTest {

    /** A [passphrase], the public numbers of the address key's own parts (by commas) and the signature, all in base64. */
    private class Made(val passphrase: String, parts: String, signature: String) {
        val parts = parts.split(',').map { Base64.getDecoder().decode(it) }
        val signature = "-----BEGIN PGP SIGNATURE-----\n\n$signature\n-----END PGP SIGNATURE-----\n"
    }

    @Test
    fun `each kind of address key vouches for what it signed, and for nothing else`() {
        for ((i, made) in MADE.withIndex()) {
            assertTrue("$i", OldTokenSignature.madeByOne(made.parts, made.passphrase, made.signature, NOW))
            assertFalse("$i, another passphrase", OldTokenSignature.madeByOne(made.parts, made.passphrase.reversed(), made.signature, NOW))
            assertFalse("$i, before it was made", OldTokenSignature.madeByOne(made.parts, made.passphrase, made.signature, 1_400_000_000L))
            for ((j, other) in MADE.withIndex()) if (j != i) assertFalse("$i by $j", OldTokenSignature.madeByOne(other.parts, made.passphrase, made.signature, NOW))
            // A part cut short, or none.
            assertFalse("$i, cut", OldTokenSignature.madeByOne(made.parts.map { it.copyOf(it.size / 2) }, made.passphrase, made.signature, NOW))
            val opened = SecretKeyLock.Key("", SecretKeyLock.State.LOCKED, made.parts, made.parts)
            assertEquals("$i", made.parts.size, opened.ownParts(publicHalf(made.parts)).size)
            assertEquals("$i, the last part passed over", made.parts.dropLast(1).size, opened.ownParts(publicHalf(made.parts.dropLast(1) + byteArrayOf(4))).size)
            assertEquals("$i, not to be read", 0, opened.ownParts("nothing").size)
            assertFalse("$i, none", OldTokenSignature.madeByOne(emptyList(), made.passphrase, made.signature, NOW))
        }
        assertFalse(OldTokenSignature.madeByOne(MADE[0].parts, MADE[0].passphrase, "no signature", NOW))
    }

    @Test
    fun `an imported key on each of the NIST curves vouches for what it signed`() {
        val text = "q83vEjRWeJCrze8SNFZ4kKvN7xI0VniQq83vEjRWeJA="
        for ((name, oid, hash) in listOf(
            Triple("secp256r1", "2A8648CE3D030107", 8 to "SHA-256"), Triple("secp384r1", "2B81040022", 9 to "SHA-384"), Triple("secp521r1", "2B81040023", 10 to "SHA-512")
        )) {
            val curve = org.bouncycastle.crypto.ec.CustomNamedCurves.getByName(name)
            val domain = org.bouncycastle.crypto.params.ECDomainParameters(curve.curve, curve.g, curve.n, curve.h)
            val secret = java.math.BigInteger("123456789012345678901234567890")
            val point = domain.g.multiply(secret).normalize().getEncoded(false)
            val number = oid.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            fun mpi(bytes: ByteArray): ByteArray = java.math.BigInteger(1, bytes).let { n ->
                byteArrayOf((n.bitLength() shr 8).toByte(), n.bitLength().toByte()) + ByteArray((n.bitLength() + 7) / 8).also { out -> n.toByteArray().takeLast(out.size).toByteArray().copyInto(out) }
            }
            val part = byteArrayOf(4, 0, 0, 0, 1, 19, number.size.toByte()) + number + mpi(point)
            // Over octets, made at 1500000000.
            val hashed = byteArrayOf(4, 0, 19, hash.first.toByte(), 0, 6, 5, 2, 0x59, 0x68, 0x2F, 0)
            val digest = java.security.MessageDigest.getInstance(hash.second).run {
                update(text.toByteArray()); update(hashed); update(byteArrayOf(4, -1, 0, 0, 0, hashed.size.toByte())); digest()
            }
            val signer = org.bouncycastle.crypto.signers.ECDSASigner()
            signer.init(true, org.bouncycastle.crypto.params.ParametersWithRandom(org.bouncycastle.crypto.params.ECPrivateKeyParameters(secret, domain), java.security.SecureRandom()))
            val (r, s) = signer.generateSignature(digest)
            val body = hashed + byteArrayOf(0, 0, digest[0], digest[1]) + mpi(r.toByteArray()) + mpi(s.toByteArray())
            val signature = PgpPackets.armored(body, listOf(PgpPackets.Packet(2, 0, body.size)), "SIGNATURE")
            assertTrue(name, OldTokenSignature.madeByOne(listOf(part), text, signature, NOW))
            assertFalse(name, OldTokenSignature.madeByOne(listOf(part), text.reversed(), signature, NOW))
            // A point that is not on the curve.
            val off = part.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
            assertFalse(name, OldTokenSignature.madeByOne(listOf(off), text, signature, NOW))
        }
    }

    @Test
    fun `only the parts whose secret is there are the account's`() {
        val lock = java.io.File("src/main/java/me/proton/sync/crypto/SecretKeyLock.kt").readText()
        assertTrue(lock.contains("public.filterIndexed { i, _ -> states[i] == State.LOCKED }"))
        val keys = java.io.File("src/main/java/me/proton/sync/crypto/KeyManager.kt").readText()
        // And only those the bridge opened, by the public half it shows of the key, in both ways a key comes in.
        assertEquals(2, Regex(Regex.escape("key.ownParts(")).findAll(keys).count())
        assertEquals(2, Regex("""key\.ownParts\((ring|signingRing)\.armoredPublicKey\(\)\)""").findAll(keys).count())
    }

    private fun publicHalf(parts: List<ByteArray>): String {
        val bytes = parts.reduce { a, b -> a + b }
        var at = 0
        val packets = parts.mapIndexed { i, part -> PgpPackets.Packet(if (i == 0) 6 else 14, at, at + part.size).also { at += part.size } }
        return PgpPackets.armored(bytes, packets, "PUBLIC KEY BLOCK")
    }

    private companion object {
        const val NOW = 1_900_000_000L

        val MADE = listOf(
            // an Ed25519 key whose address was written differently since
            Made(
                "lN/x4EucFUgyG3qlCyUh9bZwih7CeaNlJQ1MpJaTXQM=",
                "BGT9lqAWCSsGAQQB2kcPAQEHQPdgZ0b8pN/RoKOoSKxPUvf6ioOcb7tKFXtVTJUkOKYG,BGT9lqASCisGAQQBl1UBBQEBB0BcTsfnXFruCJghtD/lFEMlt9qqGwkp3yLbgvSzi7syTwM" +
                "BCAc=",
                "wrsEARYKAG0FgmdpN6AJEFK0v96+ir77RRQAAAAAABwAIHNhbHRAbm90YXRpb25zLm9wZW5wZ3Bqcy5vcmc0LcHxqRKPSEhh9KgXenePiTnjZ+/7mfW9sVtFdYsXfRYhBIuMNQVhFwIs" +
                "iYcLl1K0v96+ir77AAAL+wD/bxexi2syMfI4PB0EeAM2oHlwCSEPiodvZiCV6nWPl7QBAM3NGquqc+t8F0DlTc8CgsllMaHWx/DG+ZCnnq60JHwL"
            ),
            // an RSA key of 2017, the same
            Made(
                "ElZqoEpc5I8oJhMpg+CVU7DYTI8K3QTqgb9Q+olPk+Y=",
                "BFklXKABCADOCJDFAm3jkfySu7C0pQa/gLwxomZtLc9mAwJVZhgp9PzhfbgkHq/+eFMCuSDer5Sfm/Cf6jmbWmHhZtNnAe4Lg/F0iQV7cnrG1KfVs1tjmbS3RtI/lg28KurxrK7FHDbD" +
                "xq7y2atp2jnFhI729u2nQDuAMzPf2H6Eaaz4hM5kkXk29we987V4k7suHKrmxRSO34IwM6JwJg2BIHimvkbfVCmyvjrn8TvTLh+5fLxUCeOKqamMg6IumrkoUlwjca/wSNR24SFkVOcK" +
                "bb9w6F7Sgwthgk9IRsf0Sw1YzYCi1andH+XDh12kiKuHhpNlCZkhSbMO9J43rRyJLq3I+RxZABEBAAE=,BFklXKABCAC3zQjQ/6X3OHYsmqihHeAdqaqveNukuTrpzafMHbNsqezX/Z+" +
                "4nlpkj3cUStwoZSqdytVrJDShtQew9AaUJDjPi/J433dU1w86tq+B8PnOZTXo4RM1+G+rmB9olNVKcW/V3NApUxeAMBZMKKFB/SiNBdB0UV5eQnWydx6hO4G9SmasMgjgbU0QsBPUcOn" +
                "lgx6+QuNaw5FkwHqQeHrNySsgjeR2Z2ySVRf+vlEoNom40n/4eFjCG7pSCIoiiLMnUpvBnXnCic9afAykuYEW9fCckXpLRsOQ7djhzkgYkEFCNJLagqfrJj19+saVse/vLZ5xt883uyo" +
                "Isl3MpUDYtmrZABEBAAE=",
                "wsC5BAEBCgBtBYJnaTegCRBAJLcTopLhOkUUAAAAAAAcACBzYWx0QG5vdGF0aW9ucy5vcGVucGdwanMub3JnJJGbjjYC+IILCBgq+2oHkKCloNQ248Pg6pMt6ar62oMWIQTQsnBU+l+d" +
                "emihmPdAJLcTopLhOgAARMIH/3mdMGoT1z64Swz3Prcfy96Zo5kGEFApWD6ntAUDC3mn1iMjcnTGgI+H4zND8AlWxSOJOSVzxy5OQfJx14DE+Ejrln2VUdFsj+hsPF76cbk0EhAfsyqW" +
                "4+9bcZBNFV2kwFdXzjv+J0HLgAoyBFcddwEjSbvC012pnc7LfEJw+JhTZFaGJ4oFrMM5rYhCXCGICKCVgsKArlfkolGjAPlCnh+1jH5pJM3UFqxIHczB/9zayfzHb4FrYpdCsxhq6Qxy" +
                "8hZwWJF5T2lcqhhRL9u1h4rNyuV0EI2eAarljX54pbgwhDQlZC9NFX40Jkk5LrIRCy5uGB1izi255d3K/yiZjhA="
            ),
            // a key that signs with a subkey, the same
            Made(
                "IZd+V5kTNwKrzwZavFjyEIAZrfCNVDOCHVvzc1m4q8E=",
                "BGT9lqAWCSsGAQQB2kcPAQEHQNJieFV7P2qC/qB1W7V/NHaWWy8owgjKkju+80zTpf8G,BGT9lqAWCSsGAQQB2kcPAQEHQKFox7qm1lYkWQVTI3JBwpfiykg0cPRHFlL4asHAUAFk,BG" +
                "T9lqASCisGAQQBl1UBBQEBB0BLqnB/ZsKbKRAl56ANViTPMSX4NbiXcC9Msq2cBMzXaQMBCAc=",
                "wrsEARYKAG0FgmdpN6AJEF8IFzFlVR7URRQAAAAAABwAIHNhbHRAbm90YXRpb25zLm9wZW5wZ3Bqcy5vcmfm+QQsbP3uBoXf5IscFu4BMZZBk8K3U7jaPI1CyutwhRYhBM4Sg9B7jUK9" +
                "n+TM9l8IFzFlVR7UAAAm6QEApkZ15E6ZPYJIezW/Fc5q768HKoWXWVeTAGt2We5E010A/2dmNfQt/Q1VrqieQX/dpFe9jPzUYfnTOZbzrKWKUVkA"
            ),
            // a key on P-256, the same
            Made(
                "Kr/r5g1aoqA+GmWY6w9a8PjdgKHdPnHALBVoIlKjQZs=",
                "BGT9lqATCCqGSM49AwEHAgMExjKGTgv6P11AlXbI0xAbDbwfQ+eMbSV5zKEE6Ry1l6R/V8ei6jmD1v6SC/WD63W0o6LpQHJHIU2YojRgMKSANg==,BGT9lqASCCqGSM49AwEHAgMEFjl" +
                "gxZrASXwgTjvMNhLiebcrVyPLQtsv/9uxLYOWqajPtyQO7V5FwtpqZOQn5MpEwW4uQIibQ/8jCsqYRb/gmgMBCAc=",
                "wrsEARMKAG0FgmdpN6AJEO/FwsCpRJ19RRQAAAAAABwAIHNhbHRAbm90YXRpb25zLm9wZW5wZ3Bqcy5vcmfNqpvmQB/HVPzuX3eDZ4ActGwBfSZKjPR8Umgrq0w2uxYhBDlBCWkIHeMN" +
                "HxYmk+/FwsCpRJ19AADDnwD9HbRY4Mo/BSqYKMwXp/HGxavtuHiv/pMTDRffYZWvS1UBAPr42GbYWKUpnewt70wAU539SiYjg4zcM0VEkR9JWWEO"
            ),
            // a key without its main secret, of which only the subkey is the account's
            Made(
                "yxN7VXCMYN6VPFf9zkfDc1XnbWt3t/pKzGmNlc+2eyA=",
                "BGT9l98WCSsGAQQB2kcPAQEHQO+uiDvL2YdDiRpxXeenRWGp6CH3NnaTRa9w5/Bldoau,BGT9l98SCisGAQQBl1UBBQEBB0D/bqrwlYHUJt2HhccuY/zxxivySmQojxZhO4WUSkxFcQM" +
                "BCAc=",
                "wrsEARYKAG0FgmmgHd8JEF6zDO3SUlI/RRQAAAAAABwAIHNhbHRAbm90YXRpb25zLm9wZW5wZ3Bqcy5vcmcJDnJ6lKW/YckrWblixo/QqM9YUseaFpNCXLqUuS1OHBYhBDLb/Bw5v++m" +
                "zh2dkV6zDO3SUlI/AAC/DQD+JN8VcCxnDnTl3upAgWml+Zw/HQVUDU2IY8APVUWK0uwA/3zgIVnNWgSUdWHYW1da3b5nDUiK5oS5v9qTxENZiA0I"
            )
        )
    }
}
