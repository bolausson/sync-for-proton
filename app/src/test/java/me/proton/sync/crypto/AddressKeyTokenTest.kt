package me.proton.sync.crypto

import me.proton.sync.crypto.AddressKeyToken.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * B-131 (2.2.12): the token that opens an address key is taken only when a user key of the account signed it, as Proton's
 * web and go-proton-api take it. Made-up keys and values only; what the bridge makes of real signatures is pinned in
 * native/gopenpgp-bridge/address_token_test.go, whose keys the two armored blocks here come from.
 */
class AddressKeyTokenTest {

    private companion object {
        const val TOKEN = "made-up token"
        const val SIGNATURE = "made-up signature"
        const val MAILBOX = "made-up mailbox password"
        const val PASSPHRASE = "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff"
        const val DAY = 24L * 60 * 60

        /** A user key made on 2020-12-22 that still has the user id it was made with. */
        const val AS_MADE = """-----BEGIN PGP PUBLIC KEY BLOCK-----

xjMEX+JwnRYJKwYBBAHaRw8BAQdArxx5B+WbR6qYWUasRTRhtOLCTkDE2RWPi0KX
IT4ZTqzNBlVzZXJJRMK9BBMWCABvBYJf4nCdAgsHCRDg8m/uVq8WizUUAAAAAAAc
ABBzYWx0QG5vdGF0aW9ucy5vcGVucGdwanMub3JnCo2UhjrDBI4qmAifhIoHBAIV
CAIWAAIZAQKbAwIeARYhBCMgjL3zVYFbp+kpluDyb+5WrxaLAAA50AD9GTSxjUES
9IsHpEBWiNiDfgdFSFEVK6W8QzYQ77G9TlEA/1mdtm/fB6WQgPnAEobNgEoIrhpM
t9oiP9VZCbyKCVUHzjgEX+JwnRIKKwYBBAGXVQEFAQEHQPI20ofTAqu42XGoAh37
oy/24ypOJ9PzkY1HWkMttqVQAwEKCcKuBBgWCABgBYJf4nCdCRDg8m/uVq8WizUU
AAAAAAAcABBzYWx0QG5vdGF0aW9ucy5vcGVucGdwanMub3JnRO9g12pNEbw4qhTF
5hvgkQKbDBYhBCMgjL3zVYFbp+kpluDyb+5WrxaLAABM9wD/Ys/pevXamU3PrS73
ZG+HB69Yt+RQi+1A1UaF4QqiBDYBANrnMviwUi+6Zi/f3PZpQrTfw5BBbD9LFtxL
tsLU1lUJ
=KcA3
-----END PGP PUBLIC KEY BLOCK-----"""

        /** The same key with a new user id, given to it on 2025-12-22. */
        const val NEW_USER_ID = """-----BEGIN PGP PUBLIC KEY BLOCK-----

xjMEX+JwnRYJKwYBBAHaRw8BAQdArxx5B+WbR6qYWUasRTRhtOLCTkDE2RWPi0KX
IT4ZTqzNHmNsYXNzaWMgPGNsYXNzaWNAZXhhbXBsZS50ZXN0PsK9BBMWCABvBYJp
ScOdAgsHCRDg8m/uVq8WizUUAAAAAAAcABBzYWx0QG5vdGF0aW9ucy5vcGVucGdw
anMub3Jnbm0osECx6pFSwAokvJtHgQIVCAIWAAIZAQKbAwIeARYhBCMgjL3zVYFb
p+kpluDyb+5WrxaLAADnuAD+OFcEP0eukViszl4h7a0EZPQkXeoP5nJ/hzyIFfwT
wswBANZusTPTXAJuSZ3v1+nLBeJA3gT4Ql7yOridnNBT4iINzjgEX+JwnRIKKwYB
BAGXVQEFAQEHQPI20ofTAqu42XGoAh37oy/24ypOJ9PzkY1HWkMttqVQAwEKCcKu
BBgWCABgBYJf4nCdCRDg8m/uVq8WizUUAAAAAAAcABBzYWx0QG5vdGF0aW9ucy5v
cGVucGdwanMub3JnRO9g12pNEbw4qhTF5hvgkQKbDBYhBCMgjL3zVYFbp+kpluDy
b+5WrxaLAABM9wD/Ys/pevXamU3PrS73ZG+HB69Yt+RQi+1A1UaF4QqiBDYBANrn
MviwUi+6Zi/f3PZpQrTfw5BBbD9LFtxLtsLU1lUJ
=MxB5
-----END PGP PUBLIC KEY BLOCK-----"""

        const val MADE = 1608675485L          // 0x5FE2709D
        const val USER_ID_REPLACED = 1766441885L // 0x6949C39D
    }

    private fun source(path: String) = File("src/main/java/me/proton/sync/$path").readText().replace("\r\n", "\n")

    private fun passphrase(token: String?, signature: String?, verdict: Verdict?): String =
        AddressKeyToken.passphrase(
            token, signature, MAILBOX,
            decrypt = { assertEquals(TOKEN, it); PASSPHRASE },
            verdict = { text, sig ->
                assertEquals(PASSPHRASE, text)
                assertEquals(SIGNATURE, sig)
                verdict ?: throw AssertionError("nothing to check, but the check was asked")
            }
        )

    private fun refuses(block: () -> String) {
        try {
            block()
        } catch (e: AddressKeyToken.Refused) {
            return
        }
        fail("the token was taken")
    }

    @Test
    fun `a token no user key signed opens nothing`() {
        refuses { passphrase(TOKEN, SIGNATURE, Verdict.NOT_VERIFIED) }
        refuses { passphrase(TOKEN, SIGNATURE, Verdict.NOT_CHECKED) }
        // Its date is the signature's own claim: taken for a reason to accept it, anybody could date one ahead.
        refuses { passphrase(TOKEN, SIGNATURE, Verdict.DATED_AHEAD) }
    }

    @Test
    fun `a refusal is for good unless the phone's clock or a sign-out caused it`() {
        fun forGood(passphrase: String, verdict: Verdict): Boolean = try {
            AddressKeyToken.passphrase(TOKEN, SIGNATURE, MAILBOX, { passphrase }, { _, _ -> verdict })
            throw AssertionError("taken")
        } catch (e: AddressKeyToken.Refused) {
            e.forGood
        }
        assertTrue(forGood(PASSPHRASE, Verdict.NOT_VERIFIED))
        assertTrue(forGood("a contact card, say", Verdict.VERIFIED))
        assertFalse(forGood(PASSPHRASE, Verdict.DATED_AHEAD))
        assertFalse(forGood(PASSPHRASE, Verdict.NOT_CHECKED))
        // However far ahead: for good, the calendars of a new address stayed empty after the phone's date was put right (full review).
        val now = 1_800_000_000L
        for (ahead in listOf(1L, 5 * 86_400L)) assertEquals(Verdict.DATED_AHEAD, AddressKeyToken.verdict(false, { false }, listOf(now + ahead), now))
        assertEquals(Verdict.NOT_VERIFIED, AddressKeyToken.verdict(false, { false }, listOf(now), now))
    }

    @Test
    fun `a token a user key signed gives the key's passphrase`() {
        assertEquals(PASSPHRASE, passphrase(TOKEN, SIGNATURE, Verdict.VERIFIED))
        assertEquals(PASSPHRASE, passphrase(TOKEN, SIGNATURE, Verdict.BEFORE_NEW_USER_ID))
    }

    @Test
    fun `a key without a token, or whose token has no signature, opens with the mailbox password alone`() {
        // Old accounts; as go-proton-api takes both. Nobody without the password can lock a key of theirs with it.
        assertEquals(MAILBOX, passphrase(null, null, null))
        assertEquals(MAILBOX, passphrase("", null, null))
        assertEquals(MAILBOX, passphrase(null, SIGNATURE, null))
        assertEquals(MAILBOX, passphrase(TOKEN, null, null))
        assertEquals(MAILBOX, passphrase(TOKEN, " ", null))
    }

    @Test
    fun `the verdict follows the user keys, and a date is never a reason to take a token`() {
        val now = 1_800_000_000L
        val asked = ArrayList<Boolean>()
        fun verdict(verified: Boolean?, signedAt: List<Long>, byNumbers: Boolean = false) =
            AddressKeyToken.verdict(verified, { asked += byNumbers; byNumbers }, signedAt, now)
        assertEquals(Verdict.VERIFIED, verdict(true, listOf(now - 5)))
        // No ring to ask: signed out meanwhile
        assertEquals(Verdict.NOT_CHECKED, verdict(null, listOf(now - 5), byNumbers = true))
        assertTrue("asked although there was no need or no key", asked.isEmpty())
        assertEquals(Verdict.NOT_VERIFIED, verdict(false, listOf(now - 5)))
        assertEquals(Verdict.NOT_VERIFIED, verdict(false, emptyList()))
        assertEquals(Verdict.DATED_AHEAD, verdict(false, listOf(now + 5)))
        // An old signature is taken only when the user key made it (OldTokenSignature).
        assertEquals(Verdict.NOT_VERIFIED, verdict(false, listOf(MADE + 5)))
        assertEquals(Verdict.BEFORE_NEW_USER_ID, verdict(false, listOf(MADE + 5), byNumbers = true))
    }

    @Test
    fun `only a key whose user id was replaced has a time no user id covers`() {
        assertEquals(MADE until USER_ID_REPLACED, SignatureTimes.beforeNewUserId(NEW_USER_ID))
        assertTrue(USER_ID_REPLACED - MADE > DAY)
        // A key as it was made has none.
        assertNull(SignatureTimes.beforeNewUserId(AS_MADE))
        assertNull(SignatureTimes.beforeNewUserId(null))
        assertNull(SignatureTimes.beforeNewUserId("no key"))
        // The reading of the packets is shared with the signatures' dates: one user id certification, one subkey binding.
        assertEquals(listOf(MADE, MADE), SignatureTimes.created(AS_MADE))
        assertEquals(listOf(USER_ID_REPLACED, MADE), SignatureTimes.created(NEW_USER_ID))
    }

    @Test
    fun `both ways in go through the one rule, which asks the user keys and no other`() {
        val keys = source("crypto/KeyManager.kt")
        val unlock = keys.substringAfter("fun unlockAddressKeysWithMailboxPassword(").substringBefore("\n    }\n")
        assertTrue(unlock.contains("val passphrase = addressKeyPassphrase(accountName, mailboxPassword, addressKey)"))
        assertFalse(unlock.contains("addressKey.token"))
        // The exception for a new user id is the key's own arithmetic, not a date (the review of B-131, attack D).
        assertTrue(keys.contains("goKeysWithNewUserId[accountName].orEmpty().any { OldTokenSignature.verifies(it, passphrase, signature, now) }"))
        val rule = keys.substringAfter("private fun addressKeyPassphrase(").substringBefore("\n    )\n")
        assertTrue(rule.contains("AddressKeyToken.passphrase("))
        assertTrue(rule.contains("val ring = goCardCheckRings[accountName]"))
        assertFalse(rule.contains("goKeyRings"))
        // The sign-in and the syncs both call it; nothing else opens a token.
        assertTrue(source("api/SrpAuthHandler.kt").contains("keyManager.unlockAddressKeysWithMailboxPassword("))
        assertTrue(source("SyncUtils.kt").contains("keyManager.unlockAddressKeysWithMailboxPassword("))
        assertFalse(keys.contains("fun unlockAddressKeys("))
        // Proton's Signature is read.
        assertTrue(source("api/models/AuthApiModels.kt").contains("@SerializedName(\"Signature\") val signature: String? = null"))
        // Each key left out is kept with whether that is for good: an unlocked key is, a refused token says so itself.
        assertTrue(unlock.contains("leftOutForGood(accountName, addressKey, e)?.let { notSigned[addressKey.id] = it }"))
        assertTrue(keys.contains("failure is AddressKeyToken.Refused -> failure.forGood"))
        assertTrue(keys.contains("failure is SecretKeyLock.NotLocked -> true"))
        // A sign-out forgets both notes.
        val clear = keys.substringAfter("fun clearKeyRing(").substringBefore("\n    }\n")
        assertTrue(clear.contains("goKeysWithNewUserId.remove(accountName)") && clear.contains("addressKeysNotSigned.remove(accountName)"))
    }

    @Test
    fun `keys left out for their token's signature never ask to sign in again`() {
        val state = me.proton.sync.AddressKeysLocked.state(activeKeys = 2, readableActiveKeys = 2, anyAddressKeyLoaded = false, notSignedKeys = 2)
        assertEquals(me.proton.sync.AddressKeysLocked.State.TOKENS_NOT_SIGNED, state)
        val read = me.proton.sync.AddressKeysLocked.Read(state, 2)
        assertFalse(me.proton.sync.AddressKeysLocked.signsInAgain(read, anyAddressKeyLoaded = false))
        assertTrue(me.proton.sync.AddressKeysLocked.reason("calTestId", read)!!.contains("no user key signed the tokens"))
        // One of them the password did not open: signing in again may help.
        assertEquals(
            me.proton.sync.AddressKeysLocked.State.SIGN_IN_AGAIN,
            me.proton.sync.AddressKeysLocked.state(activeKeys = 2, readableActiveKeys = 2, anyAddressKeyLoaded = false, notSignedKeys = 1)
        )
        assertEquals(
            me.proton.sync.AddressKeysLocked.State.LOADED,
            me.proton.sync.AddressKeysLocked.state(activeKeys = 2, readableActiveKeys = 2, anyAddressKeyLoaded = true, notSignedKeys = 1)
        )
    }
}
