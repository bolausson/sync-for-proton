package me.proton.sync.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.math.BigInteger

/**
 * go-srp's checks on the SRP parameters, made since 2.2.10 (B-043) before any proof is computed: [SrpParameterCheck]
 * itself, [SrpCrypto.checkParameters] and [SrpCrypto.computeProofs], which starts with them.
 *
 * The good parameters are Proton's own test vectors (github.com/ProtonMail/go-srp v0.0.7, srp_test.go): two real
 * moduli, each with server ephemerals Proton's servers handed out for it. The broken ones are built from them or are
 * well known, and each test first shows that its value is broken only in the way the test names.
 */
class SrpParameterCheckTest {

    private val modulus1 = le(b64(MODULUS_1))
    private val modulus2 = le(b64(MODULUS_2))

    @Test
    fun `Proton's moduli and server ephemerals pass every check`() {
        for ((modulus, ephemerals) in listOf(MODULUS_1 to listOf(EPHEMERAL_1), MODULUS_2 to EPHEMERALS_2)) {
            for (ephemeral in ephemerals) {
                SrpParameterCheck.checkParams(2048, le(b64(ephemeral)), TWO, le(b64(modulus)))
                val n = le(b64(modulus))
                val k = SrpCrypto.checkParameters(b64(modulus), b64(ephemeral))
                assertTrue("k in range", k > BigInteger.ONE && k < n - BigInteger.ONE)
                // go-srp's computeMultiplier, computed here: H(g || N) mod N, both 256 bytes little-endian.
                assertEquals(le(SrpCrypto.expandHash(leBytes(TWO) + leBytes(n))).mod(n), k)
            }
        }
    }

    @Test
    fun `a generator other than 2 is refused`() {
        for (generator in listOf(BigInteger.ONE, BigInteger.valueOf(3), BigInteger.valueOf(5), modulus1 - TWO)) {
            assertRefused("generator", 2048, le(b64(EPHEMERAL_1)), generator, modulus1)
        }
    }

    @Test
    fun `a modulus of another size is refused`() {
        val ephemeral = le(b64(EPHEMERAL_1))
        assertEquals(2047, modulus1.shiftRight(1).bitLength())
        assertRefused("incorrect size", 2048, ephemeral, TWO, modulus1.shiftRight(1))
        assertRefused("incorrect size", 2048, ephemeral, TWO, modulus1.shiftLeft(1).add(BigInteger.ONE))
        // The size is the caller's, as in go-srp: Proton's 2048-bit modulus is the wrong size for a 3072-bit sign-in.
        assertRefused("incorrect size", 3072, ephemeral, TWO, modulus1)
    }

    @Test
    fun `a modulus that is not 3 mod 8 is refused`() {
        val ephemeral = le(b64(EPHEMERAL_1))
        assertEquals(3, modulus1.mod(EIGHT).toInt())
        for (step in 1L..7L) {
            val other = modulus1.add(BigInteger.valueOf(step))
            assertEquals(2048, other.bitLength())
            assertRefused("3 mod 8", 2048, ephemeral, TWO, other)
        }
    }

    @Test
    fun `a real safe prime that is 7 mod 8 is refused, since 2 would generate only half its group`() {
        // RFC 3526's 2048-bit group: a safe prime, but 2 is a square modulo it (that group's generator 2 generates
        // the subgroup of order (p - 1) / 2), which go-srp refuses through the residue check.
        val half = RFC_3526_2048.shiftRight(1)
        assertEquals(2048, RFC_3526_2048.bitLength())
        assertTrue(RFC_3526_2048.isProbablePrime(64) && half.isProbablePrime(64))
        assertEquals(7, RFC_3526_2048.mod(EIGHT).toInt())
        assertEquals(BigInteger.ONE, TWO.modPow(half, RFC_3526_2048))
        assertRefused("3 mod 8", 2048, TWO, TWO, RFC_3526_2048)
    }

    @Test
    fun `a server ephemeral out of range is refused, and one just inside is not`() {
        val n = modulus1
        val outside = listOf(
            BigInteger.ZERO, BigInteger.ONE, n - BigInteger.ONE, n, n + BigInteger.ONE,
            BigInteger.ONE.shiftLeft(2048) - BigInteger.ONE
        )
        for (ephemeral in outside) assertRefused("server ephemeral", 2048, ephemeral, TWO, n)
        SrpParameterCheck.checkParams(2048, TWO, TWO, n)
        SrpParameterCheck.checkParams(2048, n - TWO, TWO, n)
    }

    @Test
    fun `a modulus that is not a safe prime is refused`() {
        // 2^2047 + 3: 2048 bits and 3 mod 8, but (N - 1) / 2 = 2^2046 + 1 is a multiple of 5.
        val power = BigInteger.ONE.shiftLeft(2047).add(BigInteger.valueOf(3))
        assertEquals(2048, power.bitLength())
        assertEquals(BigInteger.ZERO, power.shiftRight(1).mod(BigInteger.valueOf(5)))
        assertRefused("not a safe prime", 2048, TWO, TWO, power)
        // Proton's modulus plus 8: still 2048 bits and 3 mod 8, but (N - 1) / 2 is no longer prime.
        val shifted = modulus1.add(EIGHT)
        assertFalse(shifted.shiftRight(1).isProbablePrime(64))
        assertRefused("not a safe prime", 2048, le(b64(EPHEMERAL_1)), TWO, shifted)
    }

    @Test
    fun `a composite modulus whose half is prime is refused by the last check`() {
        // (N - 1) / 2 is a 2047-bit prime that is 1 mod 12, so N = 2 * it + 1 is 3 mod 8 but a multiple of 3: only
        // the closing 2^((N - 1) / 2) = -1 mod N check, go-srp's Lucas primality test, refuses it.
        val half = COMPOSITE_HALF
        val n = half.shiftLeft(1).add(BigInteger.ONE)
        assertTrue(half.isProbablePrime(64))
        assertEquals(2048, n.bitLength())
        assertEquals(3, n.mod(EIGHT).toInt())
        assertEquals(BigInteger.ZERO, n.mod(BigInteger.valueOf(3)))
        assertRefused("is not prime", 2048, TWO, TWO, n)
    }

    @Test
    fun `a half crafted to pass base 2 is refused as not a safe prime`() {
        // 2.2.10 (B-043): go-srp's ProbablyPrime always tries base 2 and takes its other bases from the number itself,
        // so a composite can be crafted for them; the app's test must not rest on fixed bases. This (N - 1) / 2 is
        // p * (2p - 1), a strong pseudoprime to base 2: a Miller-Rabin round with base 2 passes it. Random bases pass
        // it about 3 times in 16, so a phone's 20 rounds (SrpParameterCheck.SAFE_PRIME_CERTAINTY) accept it less than
        // once in 2^48; the JVM running this test refuses it in its Lucas test, whatever its two rounds draw.
        val p = PSEUDOPRIME_FACTOR
        val half = p.multiply(p.shiftLeft(1) - BigInteger.ONE)
        val n = half.shiftLeft(1).add(BigInteger.ONE)
        assertTrue("composite", p > BigInteger.ONE && p < half && half.mod(p).signum() == 0)
        assertTrue(passesMillerRabinRound(half, TWO))
        assertFalse(passesMillerRabinRound(half, BigInteger.valueOf(3)))
        assertEquals(2048, n.bitLength())
        assertEquals(3, n.mod(EIGHT).toInt())
        assertRefused("not a safe prime", 2048, TWO, TWO, n)
    }

    @Test
    fun `the safe prime test keeps its certainty, a phone's whole bound against a crafted half`() {
        // 2.2.10 (B-043): on a phone isProbablePrime is BoringSSL's Miller-Rabin alone, a random base for each unit
        // of certainty, so 20 means at most 4^-20 = 2^-40 for any composite half, crafted or not. The JVM running
        // these tests adds a Lucas test, so the tests above would pass with any certainty: this one keeps the number
        // from going down unnoticed. It is the app's own, not go-srp's (SAFE_PRIME_CERTAINTY says why).
        assertTrue(SrpParameterCheck.SAFE_PRIME_CERTAINTY >= 20)
    }

    @Test
    fun `the checks run in go-srp's order`() {
        val power = BigInteger.ONE.shiftLeft(2047).add(BigInteger.valueOf(3))
        // A modulus failing several checks is refused for the first of them, in checkParams's order.
        assertRefused("generator", 2048, BigInteger.ZERO, BigInteger.valueOf(3), modulus1.shiftRight(1))
        assertRefused("incorrect size", 2048, BigInteger.ZERO, TWO, modulus1.shiftRight(1))
        assertRefused("3 mod 8", 2048, BigInteger.ZERO, TWO, RFC_3526_2048)
        // The server ephemeral before the primality test: no time is spent on a modulus that comes with a bad one.
        assertRefused("server ephemeral", 2048, BigInteger.ZERO, TWO, power)
        assertRefused("not a safe prime", 2048, TWO, TWO, power)
    }

    @Test
    fun `the multiplier must lie strictly between 1 and N - 1`() {
        val n = modulus1
        for (k in listOf(BigInteger.ZERO, BigInteger.ONE, n - BigInteger.ONE, n)) {
            try {
                SrpParameterCheck.checkMultiplier(k, n)
                fail("multiplier $k accepted")
            } catch (e: SrpParameterCheck.RefusedException) {
                assertTrue(e.message!!.contains("multiplier"))
            }
        }
        SrpParameterCheck.checkMultiplier(TWO, n)
        SrpParameterCheck.checkMultiplier(n - TWO, n)
    }

    @Test
    fun `the client secret is drawn from go-srp's range`() {
        val nMinusOne = modulus1 - BigInteger.ONE
        assertFalse(SrpCrypto.isUsableClientSecret(BigInteger.ZERO, nMinusOne))
        assertFalse(SrpCrypto.isUsableClientSecret(BigInteger.valueOf(4096), nMinusOne))
        assertTrue(SrpCrypto.isUsableClientSecret(BigInteger.valueOf(4097), nMinusOne))
        assertTrue(SrpCrypto.isUsableClientSecret(nMinusOne - BigInteger.ONE, nMinusOne))
        assertFalse(SrpCrypto.isUsableClientSecret(nMinusOne, nMinusOne))
        assertFalse(SrpCrypto.isUsableClientSecret(BigInteger.ONE.shiftLeft(2048) - BigInteger.ONE, nMinusOne))
    }

    @Test
    fun `proofs from Proton's moduli verify against the server's side of the exchange`() {
        for ((modulus, seed) in listOf(MODULUS_1 to 1L, MODULUS_1 to 2L, MODULUS_2 to 3L)) {
            val modulusBytes = b64(modulus)
            val n = le(modulusBytes)
            val random = java.util.Random(seed)
            // The server, as go-srp's server.go computes it, with this file's own arithmetic: the verifier v = g^x,
            // k = H(g || N) mod N, B = k * v + g^b mod N for a secret b, and S = (A * v^u)^b.
            val hashedPassword = ByteArray(256).also { random.nextBytes(it) }
            val v = TWO.modPow(le(hashedPassword), n)
            val k = le(SrpCrypto.expandHash(leBytes(TWO) + leBytes(n))).mod(n)
            val b = BigInteger(2048, random).mod(n - BigInteger.valueOf(8192)).add(BigInteger.valueOf(4097))
            val serverEphemeral = leBytes(k.multiply(v).add(TWO.modPow(b, n)).mod(n))

            val proofs =
                SrpCrypto.computeProofs(modulusBytes, serverEphemeral, hashedPassword, java.util.Random(seed + 100))

            assertEquals(256, proofs.clientEphemeral.size)
            val clientEphemeral = le(proofs.clientEphemeral)
            assertTrue(clientEphemeral > BigInteger.ONE && clientEphemeral < n - BigInteger.ONE)
            val u = le(SrpCrypto.expandHash(proofs.clientEphemeral + serverEphemeral))
            fun shared(verifier: BigInteger) =
                leBytes(clientEphemeral.multiply(verifier.modPow(u, n)).mod(n).modPow(b, n))
            val s = shared(v)
            assertArrayEquals(SrpCrypto.expandHash(proofs.clientEphemeral + serverEphemeral + s), proofs.clientProof)
            assertArrayEquals(
                SrpCrypto.expandHash(proofs.clientEphemeral + proofs.clientProof + s), proofs.expectedServerProof
            )
            // And not for another password: the server's secret then differs and so would the proof.
            val wrong = shared(TWO.modPow(le(hashedPassword) + BigInteger.ONE, n))
            val wrongProof = SrpCrypto.expandHash(proofs.clientEphemeral + serverEphemeral + wrong)
            assertFalse(wrongProof.contentEquals(proofs.clientProof))
        }
    }

    @Test
    fun `no proof is computed from parameters that fail a check`() {
        val password = ByteArray(256) { it.toByte() }
        val power = leBytes(BigInteger.ONE.shiftLeft(2047).add(BigInteger.valueOf(3)))
        for ((modulus, ephemeral) in listOf(power to leBytes(TWO), b64(MODULUS_1) to leBytes(BigInteger.ONE))) {
            try {
                SrpCrypto.computeProofs(modulus, ephemeral, password)
                fail("proofs computed")
            } catch (_: SrpParameterCheck.RefusedException) {
            }
        }
    }

    @Test
    fun `a sign-in stops on a refused parameter as on an unsigned modulus`() {
        // generateSrpProofs decodes with android.util.Base64 and login calls Proton, so their source is checked: the
        // proofs come from computeProofs alone, and a refused parameter ends the sign-in as an untrusted server.
        fun source(path: String) = java.io.File("src/main/java/me/proton/sync/$path").readText().replace("\r\n", "\n")
        val crypto = source("crypto/SrpCrypto.kt")
        val generate = crypto.substringAfter("fun generateSrpProofs(").substringBefore("\n    }\n")
        assertTrue(generate.contains("computeProofs(modulusBytes, serverEphemeralBytes, hashedPassword)"))
        assertFalse(generate.contains("modPow"))
        val compute = crypto.substringAfter("internal fun computeProofs(").substringBefore("\n    }\n")
        val firstLine = compute.substringAfter("): SrpProofs {").trimStart()
        assertTrue(firstLine.startsWith("val k = checkParameters(modulusBytes, serverEphemeralBytes)"))
        val login = source("api/SrpAuthHandler.kt").substringAfter("suspend fun login(")
            .substringBefore("val clientEphemeralB64")
        val caught = login.substringAfter("catch (e: SrpParameterCheck.RefusedException) {")
        assertTrue(login.contains("catch (e: SrpParameterCheck.RefusedException) {"))
        assertTrue(caught.contains("throw AuthException(") && caught.contains("untrustedServer = true"))
    }

    /** One Miller-Rabin round of [n] with [base], written out here: a prime always passes it, most composites fail. */
    private fun passesMillerRabinRound(n: BigInteger, base: BigInteger): Boolean {
        val nMinusOne = n - BigInteger.ONE
        val twos = nMinusOne.lowestSetBit
        var y = base.modPow(nMinusOne.shiftRight(twos), n)
        if (y == BigInteger.ONE || y == nMinusOne) return true
        repeat(twos - 1) {
            y = y.multiply(y).mod(n)
            if (y == nMinusOne) return true
        }
        return false
    }

    private fun assertRefused(
        reason: String,
        bitLength: Int,
        ephemeral: BigInteger,
        generator: BigInteger,
        modulus: BigInteger,
    ) {
        try {
            SrpParameterCheck.checkParams(bitLength, ephemeral, generator, modulus)
            fail("accepted, expected a refusal for: $reason")
        } catch (e: SrpParameterCheck.RefusedException) {
            assertTrue("${e.message} names $reason", e.message!!.contains(reason))
        }
    }

    private companion object {
        val TWO: BigInteger = BigInteger.valueOf(2)
        val EIGHT: BigInteger = BigInteger.valueOf(8)

        fun b64(text: String): ByteArray = java.util.Base64.getDecoder().decode(text)

        fun le(bytes: ByteArray) = BigInteger(1, bytes.reversedArray())

        /** 256 bytes, little-endian, written byte by byte so that it does not share SrpCrypto's conversion. */
        fun leBytes(value: BigInteger): ByteArray {
            val out = ByteArray(256)
            var rest = value
            for (i in out.indices) {
                out[i] = rest.toByte()
                rest = rest.shiftRight(8)
            }
            check(rest.signum() == 0) { "more than 256 bytes" }
            return out
        }

        fun hex(text: String) = BigInteger(text.filterNot { it.isWhitespace() }, 16)

        // go-srp srp_test.go: testModulus with testServerEphemeral, and the modulus of TestNewAuth with its two.
        const val MODULUS_1 = "W2z5HBi8RvsfYzZTS7qBaUxxPhsfHJFZpu3Kd6s1JafNrCCH9rfvPLrfuqocxWPgWDH2R8neK7PkNvjxto9TStuY5z7jAzWRvFWN9cQhAKkdWgy0JY6ywVn22+HFpF4cYesHrqFIKUPDMSSIlWjBVmEJZ/MusD44ZT29xcPrOqeZvwtCffKtGAIjLYPZIEbZKnDM1Dm3q2K/xS5h+xdhjnndhsrkwm9U9oyA2wxzSXFL+pdfj2fOdRwuR5nW0J2NFrq3kJjkRmpO/Genq1UW+TEknIWAb6VzJJJA244K/H8cnSx2+nSNZO3bbo6Ys228ruV9A8m6DhxmS+bihN3ttQ=="
        const val EPHEMERAL_1 = "l13IQSVFBEV0ZZREuRQ4ZgP6OpGiIfIjbSDYQG3Yp39FkT2B/k3n1ZhwqrAdy+qvPPFq/le0b7UDtayoX4aOTJihoRvifas8Hr3icd9nAHqd0TUBbkZkT6Iy6UpzmirCXQtEhvGQIdOLuwvy+vZWh24G2ahBM75dAqwkP961EJMh67/I5PA5hJdQZjdPT5luCyVa7BS1d9ZdmuR0/VCjUOdJbYjgtIH7BQoZs+KacjhUN8gybu+fsycvTK3eC+9mCN2Y6GdsuCMuR3pFB0RF9eKae7cA6RbJfF1bjm0nNfWLXzgKguKBOeF3GEAsnCgK68q82/pq9etiUDizUlUBcA=="
        const val MODULUS_2 = "o4ycZ14/7LfHkuSKWNlpQEh6bwLMVKvo0MFqVq9wHXwkZ/zMcqYaVhqNvLyDB0WY5Uv/Bo23JQsox52lM+4jPydw9/A9saAj8erLCc3ZaZHxOl/a8tlYTq7FeDrbhSSgivwTKJ5Y9otla/U8FATZBxqi7nqDihS5/7x/yK3VRnEsBG1i5DcY1UQK3KD9i9v7N2QTuGFYnRCv0MFsHzrQZWvUa1NsUhozU5PSV5s7hZkb/p6J3B9ybD6+LzuLS9fyLMcVdxzn2WUXG7JLeBbqsoECUfq9KP2waTzVLELOenWUV1wbioceJsaiP97ViwNJdnKx1ICoYu2c+z8ctVcqlw=="
        val EPHEMERALS_2 = listOf(
            "xpBZbd761rSatefDH7TI5aYMHN1IviIb/hpG2yIz4kZQ/INDXxe11pIGxKeOKszbr8tJHrqQA9LF9OFr5vEqHgxzSQbAz/7ERaRK76mbtc+K9dOFsqq1oJ2dSxe1gI49kSyxqco33pETTLmIG3fYUqTJtE7Bmxn1A0SY3Nj5x2c1TGzGxU5yC5vstWLP7NNVDpgMfARUV6YNMjKeD6fvNdQB4bKcwn9vVTU8F04rVqagGG/VQMmIG8cYGd+cjVQavjGHagXbjsQAGblFMQ5ta6bnJn0fbdeflhk0So/FlvCpyoEqVeRZx/auZ9oUfkAXJjZOblaAIHMx+I3CCdyPUw==",
            "vl0zIXo4bLPtYVoy3kIvhWQx3ObPMYTY0c5/TFHlmwgBW6Hz/p2XDJdDykF3rBfwrSUD4tfs1YRCfgGfvxegCIQhL419OPYgA+ApXUuS2ni86AXUfjPnvJju/inYQxER8nzEhM8DZYAiNM44qeepmXGrHmwjXAMzyaggqxmkTq4v+seKntFE5oH7iIFacgP52wnV/p6OLOMNS4t/vZ3haKaoEVoFyCVVoTJ/OVPp1ZoUovOoxwDvUAOjSEgswenR96xT+4CsPz9Dm+yF/bDugcWGQ4KB8KEzBrO0PqmCQWMYOKaILegtgTjg08eQTvGylSEZmbTeVzoPe/THqh2bJw==",
        )

        /** RFC 3526, section 3: the 2048-bit MODP prime, 2^2048 - 2^1984 - 1 + 2^64 * ([2^1918 pi] + 124476). */
        val RFC_3526_2048: BigInteger = hex(
            """
            FFFFFFFF FFFFFFFF C90FDAA2 2168C234 C4C6628B 80DC1CD1 29024E08 8A67CC74
            020BBEA6 3B139B22 514A0879 8E3404DD EF9519B3 CD3A431B 302B0A6D F25F1437
            4FE1356D 6D51C245 E485B576 625E7EC6 F44C42E9 A637ED6B 0BFF5CB6 F406B7ED
            EE386BFB 5A899FA5 AE9F2411 7C4B1FE6 49286651 ECE45B3D C2007CB8 A163BF05
            98DA4836 1C55D39A 69163FA8 FD24CF5F 83655D23 DCA3AD96 1C62F356 208552BB
            9ED52907 7096966D 670C354E 4ABC9804 F1746C08 CA18217C 32905E46 2E36CE3B
            E39E772C 180E8603 9B2783A2 EC07A28F B5C55DF0 6F4C52C9 DE2BCBF6 95581718
            3995497C EA956AE5 15D22618 98FA0510 15728E5A 8AACAA68 FFFFFFFF FFFFFFFF
            """
        )

        /** A 2047-bit prime that is 1 mod 12, found for this test by a search from a fixed seed. */
        val COMPOSITE_HALF: BigInteger = hex(
            """
            76DC8787 20705081 6D818B25 4E596EAB 4FE181C0 6005953F 29A26DB9 25FD812A
            951865DB 29BC73A6 D72C16DE 39191DED 0334432F 68CE7B77 1513054C 23EE85F4
            75585FFC 9835E382 F0CEFEED CCB03589 088E41B5 062474BB 6DA26DAA 2E80C7AB
            DE67ADBB D399EE0E B60A164E FC59D4F1 0D187680 61C93DCE 7E2F34C3 34FB71F6
            AD9B7D4C 90FD2912 E05771A5 35469B18 594F59DB FC04EB94 881AA8F8 689002E0
            353C93D0 6C3002AD 55CEA747 1F2574DE 7C851D3B 390CE28B 9069337F 8383E8FE
            AE194545 772C2A8C 2CBFF7B5 E43CBE5F 5E619C9F E4FD4A74 B1BD445B B8C142F9
            1971CE47 5E5C67F1 4CB8E1B5 637E7A0A 5882217D 1A340712 CC132167 BA0BC64D
            """
        )

        /**
         * A 1023-bit prime p that is 5 mod 8, with 2p - 1 prime and 2^((2p - 2) / 4) = -1 mod 2p - 1, found for this
         * test by a search from a fixed seed: p * (2p - 1) is then a 2047-bit strong pseudoprime to base 2, 1 mod 4.
         */
        val PSEUDOPRIME_FACTOR: BigInteger = hex(
            """
            60A7B2E5 044D6DE3 82C7D49E A7FA65FF 11B00FDA 3633D3CB A29EE404 BA0E95D2
            8A1EF75F 8C9B37B1 2B1BE716 02538AE6 DD25FCE8 0D873865 F877EFF2 1C16585E
            78A74F1A D680B694 164BBADA A2715E64 9D379C12 EE714289 C6C7134A 9B491B35
            241D5191 5599AB83 07FDBCF1 149CE950 3164A111 17058059 2E9B8E77 2FC32E15
            """
        )
    }
}
