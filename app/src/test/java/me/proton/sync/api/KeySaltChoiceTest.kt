package me.proton.sync.api

import me.proton.sync.api.models.KeySaltInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * B-132 (2.2.12): a user key Proton lists no salt for is opened with the typed password itself, as Proton's web opens it
 * (unlockKey.ts, "Support for versions without a key salt"). Made-up ids and salts only.
 */
class KeySaltChoiceTest {

    private fun source(path: String) = File("src/main/java/me/proton/sync/$path").readText().replace("\r\n", "\n")

    private fun salts(vararg entries: Pair<String, String?>) = entries.map { KeySaltInfo(it.first, it.second) }

    private fun tried(salts: List<KeySaltInfo>?, authSalt: String? = null) =
        KeySaltChoice.choices("key-1", salts, authSalt).map { it.salt }

    @Test
    fun `a key without a salt takes the typed password itself first`() {
        for (none in listOf(null, "", " ")) {
            assertEquals("salt '$none'", listOf<String?>(null), tried(salts("key-1" to none)))
        }
        assertEquals(listOf<String?>(null), tried(emptyList()))
        // Another key's salt and the sign-in's own come after it, as they were tried before 2.2.12.
        assertEquals(listOf(null, "salt-2"), tried(salts("key-1" to null, "key-2" to "salt-2")))
        assertEquals(listOf(null, "salt-2", "auth"), tried(salts("key-2" to "salt-2"), authSalt = "auth"))
    }

    @Test
    fun `a key with a salt of its own is only ever tried with that one`() {
        assertEquals(listOf<String?>("salt-1"), tried(salts("key-2" to "salt-2", "key-1" to "salt-1"), authSalt = "auth"))
    }

    @Test
    fun `salts that could not be read say nothing about the key`() {
        assertEquals(listOf<String?>("auth"), tried(null, authSalt = "auth"))
        assertTrue(tried(null).isEmpty())
        assertTrue(tried(null, authSalt = "").isEmpty())
    }

    @Test
    fun `the first choice that opens the key is taken, and the first failure told when none does`() {
        val choices = KeySaltChoice.choices("key-1", salts("key-2" to "salt-2"), "auth")
        val asked = ArrayList<String?>()
        val (choice, opened) = KeySaltChoice.firstThatOpens(choices) {
            asked += it.salt
            if (it.salt == "salt-2") "opened" else throw IllegalStateException("not with ${it.salt}")
        }
        assertEquals("salt-2", choice.salt)
        assertEquals("opened", opened)
        assertEquals(listOf(null, "salt-2"), asked)
        val first = IllegalStateException("first")
        try {
            KeySaltChoice.firstThatOpens(choices) { if (it.salt == null) throw first else throw IllegalStateException("later") }
            fail("nothing opened")
        } catch (e: IllegalStateException) {
            assertSame(first, e)
        }
    }

    @Test
    fun `the sign-in tries the choices and keeps the password that opened the key for the syncs`() {
        val srp = source("api/SrpAuthHandler.kt")
        val keys = srp.substringAfter("suspend fun fetchAndUnlockUserKeys(")
        assertTrue(keys.contains("val saltChoices = KeySaltChoice.choices(primaryKeyId, allSalts, session.keySalt)"))
        assertTrue(keys.contains("KeySaltChoice.firstThatOpens(saltChoices) { choice ->"))
        assertTrue(keys.contains("updatedSession = updatedSession.copy(keySalt = opening.salt, mailboxPassword = mbPassword)"))
        // Every further user key without a salt of its own takes the same password, as in Proton's web.
        assertTrue(keys.contains("?.keySalt?.takeIf { it.isNotBlank() }"))
        assertTrue(keys.contains("keyManager.addUserKeyWithMailboxPassword(session.accountName, mbPassword.toCharArray(), extra.privateKey)"))
        val unlock = source("crypto/KeyManager.kt").substringAfter("fun unlockUserKey(").substringBefore("\n    }\n")
        assertTrue(unlock.contains("if (keySalt == null) password.toCharArray()"))
    }

    @Test
    fun `the user is asked before the typed password itself is stored, and only then`() {
        fun session(password: String?, salt: String?) = me.proton.sync.account.AccountSession("a", "", "", "u", keySalt = salt, mailboxPassword = password)
        assertTrue(KeySaltChoice.storesTypedPassword(session("typed", null)))
        assertTrue(KeySaltChoice.storesTypedPassword(session("typed", "")))
        org.junit.Assert.assertFalse(KeySaltChoice.storesTypedPassword(session("derived", "c2FsdA==")))
        org.junit.Assert.assertFalse(KeySaltChoice.storesTypedPassword(session(null, null)))
        val screen = java.io.File("src/main/java/me/proton/sync/account/LoginActivity.kt").readText().replace(Regex("\\s+"), " ")
        // Before the session goes anywhere; not again for an account that agreed, whose stored session holds it already.
        assertTrue(screen.contains("sessionManager.getPersistedSession(existing)?.let { KeySaltChoice.storesTypedPassword(it) } == true"))
        val asked = screen.indexOf("!KeySaltChoice.storesTypedPassword(finalSession) || agreedToStore(existing) -> goOnWithKeys(finalSession, existing)")
        val storage = screen.indexOf("!SecureStorage.works() -> declineToStore(finalSession, getString(R.string.error_store_password_unsafe))")
        val dialogShown = screen.indexOf("StorePasswordDialog.show(this@LoginActivity, store = { goOnWithKeys(finalSession, resolveExistingAccount(finalSession)) }) { declineToStore(finalSession, null) }")
        assertTrue(asked >= 0 && storage > asked && dialogShown > storage)
        assertEquals(1, Regex("goOnWithKeys\\(finalSession, existing\\)").findAll(screen).count())
        assertEquals(1, Regex("onReauthComplete\\(session, existing\\)").findAll(screen).count())
        // Cancel: the attempt's session ended on Proton (resetToLogin), the field emptied, the keys gone also under an account's own name.
        val decline = screen.substringAfter("private fun declineToStore(").substringBefore(" /** ")
        assertTrue(decline, decline.contains("resetToLogin(message) binding.inputPassword.text?.clear() SyncUtils.forgetKeys(keyManager, session.accountName) }"))
        // Never stored merely obscured, as SecureStorage writes a value while the Keystore does not work.
        val store = java.io.File("src/main/java/me/proton/sync/account/AccountSessionManager.kt").readText()
        assertTrue(store.contains("KeySaltChoice.storesTypedPassword(session) || SecureStorage.isHardwareEncrypted(wrapped)"))
        assertTrue(store.contains("SecureStorage.encrypt(it).takeIf { wrapped ->"))
        val dialog = java.io.File("src/main/java/me/proton/sync/account/StorePasswordDialog.kt").readText()
        assertTrue(dialog.contains(".setCancelable(false)"))
        assertTrue(dialog.contains(".setPositiveButton(R.string.btn_store_password) { _, _ -> store() }"))
        assertTrue(dialog.contains(".setNegativeButton(R.string.btn_cancel) { _, _ -> cancel() }"))
    }
}
