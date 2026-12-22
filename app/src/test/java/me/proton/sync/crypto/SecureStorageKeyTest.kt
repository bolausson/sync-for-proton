package me.proton.sync.crypto

import me.proton.sync.db.DatabaseEncryption
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.Key
import java.security.KeyStore
import java.security.KeyStoreSpi
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import java.security.cert.Certificate
import java.util.Collections
import java.util.Date
import java.util.Enumeration
import javax.crypto.AEADBadTagException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * The one Keystore key that every secret of the app is sealed with, the database passphrase included, is never replaced
 * because the Keystore failed for a moment, and a value that never opens again is told from one that may open later
 * (2.2.10, review findings B002-R2-START-1 and -2). Runs what SecureStorage does with a key, on a stand-in Keystore; the
 * functions around it need Android and are pinned in the source.
 */
class SecureStorageKeyTest {

    /**
     * A phone's Keystore, by the rules read in the Android 15 and 16 emulator images (AndroidKeyStoreSpi, KeyStoreSpi). While
     * it [fails], getKey throws, but isKeyEntry and containsAlias answer false, and getEntry, which asks those two first,
     * null: the same as for a key that is not there. A new key takes the place of the one before it.
     */
    private class Phone : KeyStoreSpi() {
        var key: SecretKey? = null
        var fails = false

        /** Whether a new key can be made: it can while the lookups still fail, when the Keystore answers again in between. */
        var makesKeys = true

        fun keyStore(): KeyStore = object : KeyStore(this, null, "AndroidKeyStore") {}.apply { load(null) }

        fun newKey(): SecretKey {
            if (!makesKeys) throw ProviderException("Keystore key generation failed")
            return KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { key = it }
        }

        fun seal(text: String): ByteArray = SecureStorage.seal(text, keyStore(), ::newKey)
        fun unseal(sealed: ByteArray): String = SecureStorage.unseal(sealed, keyStore())

        override fun engineGetKey(alias: String?, password: CharArray?): Key? {
            if (fails) throw UnrecoverableKeyException("Failed to obtain information about key")
            return key
        }

        override fun engineContainsAlias(alias: String?): Boolean = !fails && key != null
        override fun engineIsKeyEntry(alias: String?): Boolean = engineContainsAlias(alias)
        override fun engineGetEntry(alias: String?, protParam: KeyStore.ProtectionParameter?): KeyStore.Entry? =
            if (engineIsKeyEntry(alias)) KeyStore.SecretKeyEntry(engineGetKey(alias, null) as SecretKey) else null

        override fun engineLoad(stream: InputStream?, password: CharArray?) = Unit
        override fun engineStore(stream: OutputStream?, password: CharArray?) = Unit
        override fun engineAliases(): Enumeration<String> = Collections.emptyEnumeration()
        override fun engineSize(): Int = 0
        override fun engineIsCertificateEntry(alias: String?): Boolean = false
        override fun engineGetCertificate(alias: String?): Certificate? = null
        override fun engineGetCertificateChain(alias: String?): Array<Certificate>? = null
        override fun engineGetCertificateAlias(cert: Certificate?): String? = null
        override fun engineGetCreationDate(alias: String?): Date? = null
        override fun engineSetKeyEntry(alias: String?, key: Key?, password: CharArray?, chain: Array<out Certificate>?) = Unit
        override fun engineSetKeyEntry(alias: String?, key: ByteArray?, chain: Array<out Certificate>?) = Unit
        override fun engineSetCertificateEntry(alias: String?, cert: Certificate?) = Unit
        override fun engineDeleteEntry(alias: String?) = Unit
    }

    private fun failure(block: () -> Unit): Exception = try {
        block()
        throw AssertionError("it went through")
    } catch (e: Exception) {
        e
    }

    @Test
    fun `the first value sealed makes the key and the next ones use it`() {
        val phone = Phone()
        val first = phone.seal("first")
        val key = phone.key
        val second = phone.seal("second")
        assertSame(key, phone.key)
        assertEquals("first", phone.unseal(first))
        assertEquals("second", phone.unseal(second))
        assertFalse("each value has an IV of its own", first.copyOf(12).contentEquals(second.copyOf(12)))
    }

    @Test
    fun `a Keystore that fails for a moment keeps its key, whether a value is read or sealed`() {
        for (makesKeys in listOf(true, false)) {
            val phone = Phone()
            val sealed = phone.seal("secret")
            val key = phone.key
            phone.fails = true
            phone.makesKeys = makesKeys
            // Not a sign that the key is gone, so the caller waits for a later start.
            assertFalse(failure { phone.unseal(sealed) } is AEADBadTagException)
            assertSame("a read, keys can be made: $makesKeys", key, phone.key)
            failure { phone.seal("another") }
            assertSame("a new value, keys can be made: $makesKeys", key, phone.key)
            phone.fails = false
            assertEquals("secret", phone.unseal(sealed))
        }
    }

    @Test
    fun `a value whose key is not here says so, and reading it makes no key`() {
        val sealed = Phone().seal("secret")
        // The copy came with this version, or was not opened before the update: nothing has made a key here yet.
        val newPhone = Phone()
        assertTrue(failure { newPhone.unseal(sealed) } is AEADBadTagException)
        assertNull(newPhone.key)
        // Up to 2.2.9 the first start on the new phone made one.
        newPhone.seal("the new phone's own")
        val key = newPhone.key
        assertTrue(failure { newPhone.unseal(sealed) } is AEADBadTagException)
        assertSame(key, newPhone.key)
        // A damaged value never opens either.
        val own = newPhone.seal("the new phone's own")
        own[own.size - 1] = (own.last() + 1).toByte()
        assertTrue(failure { newPhone.unseal(own) } is AEADBadTagException)
    }

    /** The passphrase a start of the app on [phone] goes on with, whose Keystore [recovers] before the second read or not. */
    private fun start(phone: Phone, sealed: ByteArray, accounts: Int?, recovers: Boolean): ByteArray? =
        DatabaseEncryption.ownPassphrase(
            read = { phone.unseal(sealed).toByteArray() },
            accounts = { accounts },
            sleep = { if (recovers) phone.fails = false },
        )

    @Test
    fun `a start at which the Keystore fails costs no key and no database, whatever the accounts look like`() {
        for (accounts in listOf(0, 1, null)) {
            val phone = Phone()
            val sealed = phone.seal("passphrase")
            val key = phone.key
            // It answers again a moment later: the second read of the same start opens the passphrase.
            phone.fails = true
            assertArrayEquals("passphrase".toByteArray(), start(phone, sealed, accounts, recovers = true))
            // It does not: this start is refused, and the next one opens the passphrase. A read or a check that makes a key
            // here replaces the one that was only out of reach, and the passphrase never opens again.
            phone.fails = true
            assertFalse(failure { start(phone, sealed, accounts, recovers = false) } is AEADBadTagException)
            assertSame("$accounts accounts", key, phone.key)
            phone.fails = false
            assertArrayEquals("passphrase".toByteArray(), start(phone, sealed, accounts, recovers = false))
        }
    }

    @Test
    fun `another phone's passphrase is given up where no account is, and nowhere else`() {
        val sealed = Phone().seal("the old phone's")
        // Opened once by 2.2.9, whose read made a key, and never opened before the update.
        for (newPhone in listOf(Phone().apply { newKey() }, Phone())) {
            assertNull(start(newPhone, sealed, accounts = 0, recovers = false))
            for (accounts in listOf(1, 2, null)) {
                val refused = failure { start(newPhone, sealed, accounts, recovers = false) }
                assertTrue("$accounts accounts", refused is AEADBadTagException)
            }
            // Not at a start at which its Keystore fails: that says nothing about the key.
            newPhone.fails = true
            assertFalse(failure { start(newPhone, sealed, accounts = 0, recovers = false) } is AEADBadTagException)
        }
    }

    private val source = File("src/main/java/me/proton/sync/crypto/SecureStorage.kt").readText().replace("\r\n", "\n")
        .replace(Regex("(?s)/\\*.*?\\*/"), " ").replace(Regex("//[^\n]*"), " ")

    /** The body of the function [signature] opens, every run of white space as one space. */
    private fun body(signature: String): String {
        assertEquals(signature, 2, source.split(signature).size)
        return source.substringAfter(signature).substringBefore("\n    }\n").replace(Regex("\\s+"), " ").trim()
    }

    @Test
    fun `every value goes through those two functions, and only sealing can make a key`() {
        // Android's own Keystore and key generator, each in one place.
        assertEquals(1, Regex("KeyStore\\.getInstance\\(").findAll(source).count())
        assertEquals(1, Regex("KeyGenerator\\.getInstance\\(").findAll(source).count())
        assertTrue(body("private fun newKey(): SecretKey {").endsWith("return keyGenerator.generateKey()"))
        assertEquals(1, Regex("\\.generateKey\\(").findAll(source).count())
        // Its definition, seal's parameter and call, and the one caller that hands it over: encrypt.
        assertEquals(4, Regex("\\bnewKey\\b").findAll(source).count())
        assertTrue(body("fun encrypt(plaintext: String): String {").contains("seal(plaintext, keyStore(), ::newKey)"))
        for (reader in listOf("fun decrypt(stored: String): String {", "fun decryptStrict(stored: String): String {")) {
            assertTrue(reader, body(reader).contains("unseal(combined, keyStore())"))
        }
        assertEquals("a value is opened in one place", 1, Regex("Cipher\\.DECRYPT_MODE").findAll(source).count())
        assertEquals("and sealed in one", 1, Regex("Cipher\\.ENCRYPT_MODE").findAll(source).count())
        assertFalse(source.contains(".getEntry("))
    }
}
