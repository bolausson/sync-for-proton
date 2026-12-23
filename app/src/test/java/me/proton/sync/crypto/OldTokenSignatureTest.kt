package me.proton.sync.crypto

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * B-131 (2.2.12): a token's signature that is older than its user key's present user id is checked with the key's own numbers,
 * where the first version took it on its date, which anybody can write (its review, attack D). The keys and signatures were
 * made with gopenpgp for this test: a key of 2 January 2016, a token it signed on 2 January 2021, a new user id of 2 January
 * 2024, and a signature over the same token of the same day by another key.
 */
class OldTokenSignatureTest {

    private companion object {
        const val TOKEN = "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff"
        const val NOW = 1_800_000_000L

        const val ED_KEY = """-----BEGIN PGP PUBLIC KEY BLOCK-----

xjMEVoc+JRYJKwYBBAHaRw8BAQdAe9VZj1zPAxTzujHen8N4P5ip3Yb2bgO0wKMj
rP/ZSp3NHmNsYXNzaWMgPGNsYXNzaWNAZXhhbXBsZS50ZXN0PsK9BBMWCABvBYJl
k30lAgsHCRCgGsc2SYYxujUUAAAAAAAcABBzYWx0QG5vdGF0aW9ucy5vcGVucGdw
anMub3JnKQwAK5c1k8LHGPotlvzLFAIVCAIWAAIZAQKbAwIeARYhBEzIoXBynLVJ
m226ZaAaxzZJhjG6AAAQgwD8CYhAKDoCHbYi44rkB2P0WyFf+hDZWw1AK2ivxVG4
X6oBANMXQ8pkRZSWLzA2UrHky4JvqZ8TlLCKt8MnfKZJyHYOzjgEVoc+JRIKKwYB
BAGXVQEFAQEHQBV2OUeVsmSdmN3pF4Q7dtAw19qRlh5N5w1byHI5PvJpAwEKCcKu
BBgWCABgBYJWhz4lCRCgGsc2SYYxujUUAAAAAAAcABBzYWx0QG5vdGF0aW9ucy5v
cGVucGdwanMub3Jnl2Ci/bwgLieR7ySIHKTqnwKbDBYhBEzIoXBynLVJm226ZaAa
xzZJhjG6AADDlgEAuRj0+SPiJl1oMYVnAOAinziOyGn1z4PXFgVQdYD7fN8A/R15
rAYCbd2QnpTmXUmU5iE3aq1OF/aeaU93o22cFaMB
=4U+U
-----END PGP PUBLIC KEY BLOCK-----"""
        const val ED_TEXT = """-----BEGIN PGP SIGNATURE-----

wqsEARYIAF0Fgl/v4qUJEKAaxzZJhjG6NRQAAAAAABwAEHNhbHRAbm90YXRpb25z
Lm9wZW5wZ3Bqcy5vcmeszkz0Q26YrntFEyLxGXGjFiEETMihcHKctUmbbbploBrH
NkmGMboAALyeAQDaBlSTp440xpr55Bl8ZU5XoXPjYfktg+ra6UEfqzn8NgEAufEB
NBYXMMjdmbV79g4fmvw7BK4IIgUEGNF6CnLsVQo=
=URql
-----END PGP SIGNATURE-----"""
        const val ED_BINARY = """-----BEGIN PGP SIGNATURE-----

wqsEABYIAF0Fgl/v4qUJEKAaxzZJhjG6NRQAAAAAABwAEHNhbHRAbm90YXRpb25z
Lm9wZW5wZ3Bqcy5vcmfk2EMD5wzl1bN8KxuZZ0qeFiEETMihcHKctUmbbbploBrH
NkmGMboAACzYAQD9BSZUVlKU+/DyZjiwKTEVMULzMgAjC3Yhd5EgO0I76AD+MpRt
lOtZ7M+mwuRgPjhrc5YgE/re+hK9AxcTBZ6bnwY=
=GXtw
-----END PGP SIGNATURE-----"""
        const val ED_STRANGER = """-----BEGIN PGP SIGNATURE-----

wqsEARYIAF0Fgl/v4qUJEA+LfWw8MyPINRQAAAAAABwAEHNhbHRAbm90YXRpb25z
Lm9wZW5wZ3Bqcy5vcmebSpSrbn2NBrLuPM31hEUKFiEEMdD/Q5xfZP9myTZ3D4t9
bDwzI8gAAGStAPwMZz8iSgilszabEAjOMicgVMJVUNEFWQgJwhtauRzYSwEAv7Pk
Y6jJZnYvXbtqPPHD7GOERF8pCG4YWhWcqn7j9wE=
=Vv9I
-----END PGP SIGNATURE-----"""

        const val RSA_KEY = """-----BEGIN PGP PUBLIC KEY BLOCK-----

xsBNBFaHPiUBCACnuxafd1KAZ9qbPx87vaAK7D1nY1ETGkGPNdyY5iuCdO4pkEIh
ZfHowJg6jrAbx8tx5Zs4NPN+szAUdfa9oPDIQvNWQUw40UEI9YDW2dd9GFjjNYkf
hEZfq3Ga2zS9Z14w4MkSPnfHh13fQotDJFJfkc11PZcsHHVWn+8ML1rCjtrfsVLB
nXLkfncfYi/E33bC5G0OZQNm2aNrNewSotKx6/pvoWj0Cpt15QSZfHjforxYX64x
wE5M2qb7v+2W48GX6+wDn6AeePyEr7w7LI1tGmW4EH5ShcgfxfUiy1e+WCY1heuy
Yi6rAq9oUE6F8Wrl5zjg+2H8WcHM56SmiVzBABEBAAHNHmNsYXNzaWMgPGNsYXNz
aWNAZXhhbXBsZS50ZXN0PsLAuwQTAQgAbwWCZZN9JQILBwkQtvv3M6WhhzE1FAAA
AAAAHAAQc2FsdEBub3RhdGlvbnMub3BlbnBncGpzLm9yZ2fTdLTfH+OSyvFshqZ1
W2cCFQgCFgACGQECmwMCHgEWIQT7cUcnXjTFeZyDz9K2+/czpaGHMQAAl+AIAKEX
E2O1HhwcGdwvaRzjGyTXj+cCm+ShiAmx+SBap2g9SP86hHqxogtXVOqzZil2FofL
KoP4VOaUiUU18YpkO9GuOw4JX+blU4Hp61BLN47rOgS/VtkRngn4N+3h4VJ7c4+h
IczgvmIRVu3+OPBsFcy8bmOg5cvnBiZ6gN6EWbSNg7kOIjErQkdx2StSLRgoLmN+
IqW6FLbyfwIspTyP3ZLcBoZpcAgM9/phLO3NKAS8P/BPNtXltV/tJifYDFR24mLv
IwPnInE48/Xl5aLAsyiISLrVaXvHRvaKLxbRUZHANXWbVkQO86Q0irltMOjl1t7+
7ZLK+5Mvl4xCUDmA1rfOwE0EVoc+JQEIAMe+4wpCuaaQv1BHWEaT/1myuujgKQYK
pU3H2g7jSYdSZbJTtWHSX40gk8E3sUgEEgW0dEYKCTdNm8piXfo8fScZFunDv+BX
8jEO2/j1uGDehKwokevOlSrtsyAN7xMpwp01RjMjBHtQz5zBj+h/HJFRX8uC6VqA
RiMEtJsiPXJLOjJZZ57BQkffujbXqNvSlGelX+WYu9GExCu+xNHOBPfr1zYll0Lf
fvFepuc0Dr16JuRRJSHMnUCF0yfU7f1cMWkQpc2TMIGRF2Cq/tTOjlMqxKvtF/Ut
lU2+P/q5HviZ/bXvd80IMo3LwHBhO3b8xcaV6vIZt9rys9U7u8NmUhkAEQEAAcLA
rAQYAQgAYAWCVoc+JQkQtvv3M6WhhzE1FAAAAAAAHAAQc2FsdEBub3RhdGlvbnMu
b3BlbnBncGpzLm9yZ1IGu0LeYnjTVIvdPRBnoygCmwwWIQT7cUcnXjTFeZyDz9K2
+/czpaGHMQAA4n4H/Asp/d0y2PJzQiigC6R22mwNhLQRWBJZu2Poqcj3+lwZo7zI
mMSb+x22twPL+jHt3z7+jRBSthHlr5Wa82SF9EemBqrJobk0vqTALBbmyVLQtQTT
i1dudN7dPyIV1zSi+KugtWSlqUHzu3qPqFROZ/njb9+IEzxDvcEGhStqEg4HsWqf
6Rs25Sf/2wFm1a5R71Gz781nClACg9RU4zc48eJJRgE8VqqeWS9qIzbX+S9fnghN
a3y6Goc97FS4jAjV9G8MNC06/xCMiMzbjC2OYbG9TR/eXSVVKsnXLkx05K614M+1
+QTBf5sJCdyody+VVhOtOQ7HWsV7SXcPTw08L3s=
=JZb/
-----END PGP PUBLIC KEY BLOCK-----"""
        const val RSA_TEXT = """-----BEGIN PGP SIGNATURE-----

wsCpBAEBCABdBYJf7+KlCRC2+/czpaGHMTUUAAAAAAAcABBzYWx0QG5vdGF0aW9u
cy5vcGVucGdwanMub3JnG4mIl9n2AFOllbX5lscPNhYhBPtxRydeNMV5nIPP0rb7
9zOloYcxAACe4wf/efQZ/7ooNnS2JjfjDkWNXepFrgZZ5eFcbBo9tKg5LkVYnoYz
VTsabqsuD84c6FlorXMg6B2CfRGnLO4H8yh1+z1AQLvOYQf4JyCTAsCdGE+x+zzw
3aKDop0JTdCVfyzeXXoeenixlsyJwdcS2UVHvRS1JqO3UkcmP5CMAI9/Ny2dvjiF
lixFwq+WEc9JqAAY4vbzjiQSHbhpGHQzRtJhKoh+D4Ri1zQs4mo7n157VNyVmnWG
FjRj6qIDIobuGfWoDY7CtbCeTRGOkMMxlbsvn4VXxnT2GhefbWG8hwLrMEMPSsh5
AfuqZhS4bBknmRzQWmgL/WA7qluCzlOb+z3zlg==
=C1sT
-----END PGP SIGNATURE-----"""
        const val RSA_BINARY = """-----BEGIN PGP SIGNATURE-----

wsCpBAABCABdBYJf7+KlCRC2+/czpaGHMTUUAAAAAAAcABBzYWx0QG5vdGF0aW9u
cy5vcGVucGdwanMub3Jnz7lyIwgSrM+rHXkJ6NyC5hYhBPtxRydeNMV5nIPP0rb7
9zOloYcxAADeqggAgHbqKgmcmQnsf2imdlTz06ewmO9uOqjOrrczaUAWDQZ6h1xf
mG2QF9MNXk6hn46YV37YyVjHiJZ5wLXEuOizY0sLgqDxzR60N2svhBSWma3qTZlx
fVVDmkBPWDa8ywSvrJC7pyFhbuRvwTWgL0uyaihQV9zhn7rEVuyzABRq+LEjV4n/
DZs+rnby3peoKtC0HE8eL+mYW37FnTBwO4F0xBXJxuAVbej+FL7uk6wXZ4e1+cQG
ymagEZCoiABKXqbPu+IKSbVbghHoEGYDMYL8gKfJnScDEwPHzu+kT1mEVDIbJipK
7AMkpMtUbrIx7lYo3tUD0sujliyupG18y33X+Q==
=05ST
-----END PGP SIGNATURE-----"""
        const val RSA_STRANGER = """-----BEGIN PGP SIGNATURE-----

wsCpBAEBCABdBYJf7+KlCRDx68sWeK15hDUUAAAAAAAcABBzYWx0QG5vdGF0aW9u
cy5vcGVucGdwanMub3JncIrPTMnOyQlLVQExdJXLRxYhBBsZavvr4KhCyqRvf/Hr
yxZ4rXmEAABEngf+MBm7T/ZlFsp6CvhqLPSNVQ90nKQTnf3feIDpeO3tlfxDUOeY
+Rna20Y+A0Swlpy5YGPK0RXLv2gUuTqlG4P7q9eW8a/88rSC21KOtQPZHDyMBKMu
dGe0koXJ9/YVQ+aSBxm60oPdQKNgsiSH/QSgBeQV9TazezNey9XZ3g18iy32Vm9U
TZvKe2OAQtnf1BSoIB42M9OgZKayxkge/elr2h5SLkSm68R5lw6LX2j4TUxsYPvV
pTlPfJOKQsrijGdi6HndEJoLXbEzG8JNM7RLhlMNU4afBqtPWpH/a32npqiThYR7
j2ijWOvXyoq253fZdDb6/ruHSa4Wqz5dP8AGMg==
=zXXp
-----END PGP SIGNATURE-----"""
    }

    private fun verifies(key: String, signature: String, text: String = TOKEN, now: Long = NOW) =
        OldTokenSignature.verifies(key, text, signature, now)

    /** [armored] with the octet at [at] of its data changed. */
    private fun changed(armored: String, at: Int): String {
        val bytes = PgpPackets.dearmored(armored)!!
        val index = if (at < 0) bytes.size + at else at
        bytes[index] = (bytes[index].toInt() xor 1).toByte()
        val label = armored.substringAfter("BEGIN ").substringBefore("-----")
        return "-----BEGIN $label-----\n\n" + Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(bytes) + "\n-----END $label-----"
    }

    @Test
    fun `the key's own old signature verifies, Ed25519 and RSA, over a text and over octets`() {
        for (signature in listOf(ED_TEXT, ED_BINARY)) assertTrue(verifies(ED_KEY, signature))
        for (signature in listOf(RSA_TEXT, RSA_BINARY)) assertTrue(verifies(RSA_KEY, signature))
    }

    @Test
    fun `nobody else's does, whatever its date`() {
        assertFalse(verifies(ED_KEY, ED_STRANGER))
        assertFalse(verifies(RSA_KEY, RSA_STRANGER))
        assertFalse(verifies(ED_KEY, RSA_TEXT))
        assertFalse(verifies(RSA_KEY, ED_TEXT))
        // The token of one key is none of another.
        for ((key, signature) in listOf(ED_KEY to ED_TEXT, RSA_KEY to RSA_TEXT)) {
            assertFalse(verifies(key, signature, text = TOKEN.replace('f', 'e')))
            assertFalse(verifies(key, signature, text = ""))
        }
    }

    @Test
    fun `no octet of the signature can be changed`() {
        for ((key, signature) in listOf(ED_KEY to ED_TEXT, RSA_KEY to RSA_TEXT)) {
            val size = PgpPackets.dearmored(signature)!!.size
            // The unhashed part, whose signature it is, is the one part a signature does not cover.
            val passed = (0 until size).filter { verifies(key, changed(signature, it)) }
            assertTrue("$passed", passed.size <= 24 && passed.none { it < 60 || it > size - 60 })
        }
    }

    @Test
    fun `only within the time the user id does not cover, and never after this phone's clock`() {
        assertFalse(verifies(ED_KEY, ED_TEXT, now = 1_600_000_000L))
        // Moving the dates of the key block only changes which signatures are looked at: the stranger's stays a stranger's.
        for (at in 3..6) assertFalse(verifies(changed(ED_KEY, at), ED_STRANGER))
        for (text in listOf("", "no key", ED_TEXT)) assertFalse(verifies(text, ED_TEXT))
        for (text in listOf("", "no signature", ED_KEY)) assertFalse(verifies(ED_KEY, text))
    }
}
