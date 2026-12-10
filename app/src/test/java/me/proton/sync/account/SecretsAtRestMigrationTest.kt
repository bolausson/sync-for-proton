package me.proton.sync.account

import me.proton.sync.account.AccountSessionManager.Companion.reencryptedValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * B-025: the start-up migration encrypts each secret from what it hides, the key passphrase included. Through 2.2.7 it
 * encrypted a B64: value itself, and the next load read the inner B64: text as the secret.
 */
class SecretsAtRestMigrationTest {

    /** A B64: value hides "plain-" plus its text; anything else reads as itself. */
    private val read = { s: String -> if (s.startsWith("B64:")) "plain-" + s.removePrefix("B64:") else s }
    private val keystore = { s: String -> "KS:$s" }

    /** A Keystore that keeps failing: the same B64: text for the same secret. */
    private val failing = { s: String -> "B64:" + s.removePrefix("plain-") }

    @Test
    fun `keystore ciphertext is left alone`() = assertNull(reencryptedValue("KS:abc", read, keystore))

    @Test
    fun `nothing stored is left alone`() {
        assertNull(reencryptedValue(null, read, keystore))
        assertNull(reencryptedValue("", read, keystore))
    }

    @Test
    fun `plaintext from before 1_6_18 is encrypted as it is`() = assertEquals("KS:token", reencryptedValue("token", read, keystore))

    @Test
    fun `an obfuscated value is encrypted from what it hides, never wrapped again`() =
        assertEquals("KS:plain-dG9r", reencryptedValue("B64:dG9r", read, keystore))

    @Test
    fun `a Keystore that still fails writes nothing`() = assertNull(reencryptedValue("B64:dG9r", read, failing))

    @Test
    fun `a value that reads as empty is left alone`() = assertNull(reencryptedValue("B64:", { "" }, keystore))

    @Test
    fun `the key passphrase is migrated too, every field under the write lock`() {
        val src = File("src/main/java/me/proton/sync/account/AccountSessionManager.kt").readText()
        assertTrue(src.contains("listOfNotNull(rawAccessToken, rawRefreshToken, rawUid, rawKeySalt, rawEncPrivateKey, rawMailboxPassword)"))
        assertTrue(src.contains("migrateUserData(account, KEY_MAILBOX_PASSWORD, rawMailboxPassword, SecureStorage::decrypt)"))
        for (key in listOf("KEY_REFRESH_TOKEN, rawRefreshToken", "KEY_UID, rawUid", "KEY_SALT, rawKeySalt", "KEY_ENC_PRIVATE_KEY, rawEncPrivateKey")) {
            assertTrue(key, src.contains("migrateUserData(account, $key, SecureStorage::decryptStrict)"))
        }
        val migrate = src.substringAfter("private fun migrateSecretsAtRest(").substringBefore("private fun migrateUserData(")
        assertTrue(migrate, migrate.contains("synchronized(writeLock)"))
        assertTrue(!src.contains("SecureStorage.encrypt(v)"))
    }
}
