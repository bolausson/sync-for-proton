package me.proton.sync.crypto

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import me.proton.sync.SyncLog
import java.security.KeyStore
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypts/decrypts sensitive strings using Android Keystore (AES-256-GCM).
 *
 * The AES key is hardware-backed on supported devices and never leaves the
 * secure element. Encrypted data is stored as Base64(IV + ciphertext + tag).
 *
 * Backward compatibility: if decryption fails, assumes the data is either
 * Base64-encoded plaintext (v1.2.43) or raw plaintext (pre-v1.2.43).
 */
object SecureStorage {

    private const val TAG = "SecureStorage"
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "proton_sync_secret"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_IV_LENGTH = 12
    private const val GCM_TAG_LENGTH = 128 // bits
    // Prefix to identify Keystore-encrypted values
    private const val ENCRYPTED_PREFIX = "KS:"
    // Prefix for the no-Keystore fallback: Base64-obfuscated only, NOT encrypted.
    // Distinct from KS: so encrypted vs merely-obfuscated values are honestly
    // distinguishable (the old fallback reused KS:, making the prefix meaningless).
    private const val OBFUSCATED_PREFIX = "B64:"

    /** Whether [encrypt] encrypts at this moment, where it would else only obscure (2.2.12: asked before the typed password itself is stored). */
    fun works(): Boolean = isHardwareEncrypted(encrypt("probe"))

    /**
     * Encrypt a plaintext string. Returns a storable string (KS: prefix + Base64).
     */
    fun encrypt(plaintext: String): String {
        return try {
            ENCRYPTED_PREFIX + Base64.encodeToString(seal(plaintext, keyStore(), ::newKey), Base64.NO_WRAP)
        } catch (e: Exception) {
            SyncLog.w(TAG, "Keystore encryption failed, falling back to Base64 obfuscation: ${e.javaClass.simpleName}")
            // Fallback: Base64 encode (better than plaintext, but NOT encryption —
            // marked with its own prefix so readers and diagnostics can tell)
            OBFUSCATED_PREFIX + Base64.encodeToString(plaintext.toByteArray(), Base64.NO_WRAP)
        }
    }

    /**
     * Decrypt a stored string. Handles four formats:
     * 1. "KS:..." — Keystore-encrypted (v1.2.44+), or the pre-1.6.18 no-Keystore
     *    fallback which reused the KS: prefix for Base64 plaintext
     * 2. "B64:..." — Base64-obfuscated no-Keystore fallback (v1.6.18+)
     * 3. Base64-encoded plaintext (v1.2.43)
     * 4. Raw plaintext (pre-v1.2.43)
     */
    fun decrypt(stored: String): String {
        if (stored.startsWith(OBFUSCATED_PREFIX)) {
            return try {
                String(Base64.decode(stored.removePrefix(OBFUSCATED_PREFIX), Base64.NO_WRAP), Charsets.UTF_8)
            } catch (_: Exception) {
                stored // Corrupt marker — return as-is
            }
        }
        if (stored.startsWith(ENCRYPTED_PREFIX)) {
            val data = stored.removePrefix(ENCRYPTED_PREFIX)
            try {
                val combined = Base64.decode(data, Base64.NO_WRAP)
                if (combined.size <= GCM_IV_LENGTH) {
                    // Too short for IV + ciphertext — treat as Base64 plaintext
                    return String(combined, Charsets.UTF_8)
                }
                return unseal(combined, keyStore())
            } catch (e: Exception) {
                // Decryption failed — might be Base64-only fallback from encrypt()
                return try {
                    String(Base64.decode(data, Base64.NO_WRAP), Charsets.UTF_8)
                } catch (_: Exception) {
                    stored // Return as-is
                }
            }
        }

        // No prefix — legacy format. Try Base64 decode first (v1.2.43), then plaintext
        return try {
            val decoded = Base64.decode(stored, Base64.NO_WRAP)
            val result = String(decoded, Charsets.UTF_8)
            // Sanity check: if decoded looks like a valid password (printable chars), use it
            if (result.all { it.code in 32..126 }) result else stored
        } catch (_: Exception) {
            stored // Raw plaintext (pre-v1.2.43)
        }
    }

    /**
     * Strict variant for the session fields wrapped at rest since 1.6.18 (tokens, uid,
     * key salt, encrypted private key). Unlike [decrypt] it applies NO legacy Base64
     * heuristic: an unprefixed value is returned verbatim, because a legacy plaintext
     * token/uid can look like valid Base64 and the heuristic would corrupt it.
     *
     * These fields were never wrapped before 1.6.18, so a KS: value here is always
     * GCM ciphertext from this build line. If the Keystore key was lost (device
     * reset/repair), decryption fails and we return "" — the empty credential then
     * drives the normal re-auth path instead of feeding garbage to the API.
     */
    fun decryptStrict(stored: String): String {
        if (stored.startsWith(OBFUSCATED_PREFIX)) {
            return try {
                String(Base64.decode(stored.removePrefix(OBFUSCATED_PREFIX), Base64.NO_WRAP), Charsets.UTF_8)
            } catch (e: Exception) {
                SyncLog.w(TAG, "Obfuscated value unreadable (${e.javaClass.simpleName}); treating as absent")
                ""
            }
        }
        if (stored.startsWith(ENCRYPTED_PREFIX)) {
            return try {
                val combined = Base64.decode(stored.removePrefix(ENCRYPTED_PREFIX), Base64.NO_WRAP)
                if (combined.size <= GCM_IV_LENGTH) return ""
                unseal(combined, keyStore())
            } catch (e: Exception) {
                SyncLog.w(TAG, "Keystore decryption failed (${e.javaClass.simpleName}); credential treated as absent, re-auth will be required")
                ""
            }
        }
        // Unprefixed — legacy plaintext written before 1.6.18. Return verbatim.
        return stored
    }

    /**
     * [decryptStrict] for a caller that has to know why a KS: value does not open (2.2.10, the database passphrase):
     *  - AEADBadTagException: the key that sealed it is not on this phone, so it never opens here. It came with a copy of
     *    another phone's files, or this phone has lost its key. (The Keystore ends a damaged value like this too.)
     *  - Any other exception: the Keystore failed. The same value may open later.
     */
    fun decryptOrThrow(stored: String): String =
        if (isHardwareEncrypted(stored)) unseal(Base64.decode(stored.removePrefix(ENCRYPTED_PREFIX), Base64.NO_WRAP), keyStore())
        else decryptStrict(stored)

    /**
     * Removes the app's key, so that the next value sealed makes a new one: everything sealed with it is given up. For the
     * user's start-over alone (recovery.StartOver, 2.2.10), where the Keystore still has the key and has failed to use it
     * through a restart of the phone.
     */
    fun dropKey() = keyStore().deleteEntry(KEY_ALIAS)

    /** True if a stored value carries one of the at-rest wrapper prefixes. */
    fun isWrapped(stored: String): Boolean =
        stored.startsWith(ENCRYPTED_PREFIX) || stored.startsWith(OBFUSCATED_PREFIX)

    /**
     * True only if the value is real Keystore ciphertext (KS:), NOT plaintext and NOT
     * the B64: obfuscation fallback. Used to decide what still needs (re-)encrypting:
     * a B64: value written during a transient Keystore outage is deliberately treated
     * as still-eligible so it upgrades to genuine ciphertext once the Keystore recovers.
     */
    fun isHardwareEncrypted(stored: String): Boolean = stored.startsWith(ENCRYPTED_PREFIX)

    /**
     * Seals [text]: IV, ciphertext and tag. The only place that makes the key ([newKey]), once [keyStore] says that it has
     * none. Both stand in for Android's in a JVM test.
     */
    internal fun seal(text: String, keyStore: KeyStore, newKey: () -> SecretKey): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, storedKey(keyStore) ?: newKey())
        val iv = cipher.iv
        return iv + cipher.doFinal(text.toByteArray(Charsets.UTF_8))
    }

    /**
     * Opens what [seal] sealed, or throws, as [decryptOrThrow] says. A read never makes a key (2.2.10): up to 2.2.9 one did
     * where it found none, also when the Keystore had only failed for a moment, and the new key took the place of the one
     * everything stored was sealed with. No key at all is a key that is not here, and ends like another phone's.
     */
    internal fun unseal(sealed: ByteArray, keyStore: KeyStore): String {
        val key = storedKey(keyStore) ?: throw AEADBadTagException("no key")
        val iv = sealed.copyOfRange(0, GCM_IV_LENGTH)
        val ciphertext = sealed.copyOfRange(GCM_IV_LENGTH, sealed.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_LENGTH, iv))
        return String(cipher.doFinal(ciphertext), Charsets.UTF_8)
    }

    /**
     * The app's key, or null when [keyStore] has none. By getKey, never by getEntry (2.2.10): when the Keystore fails,
     * getEntry answers null, as if there were no key, while getKey throws from Android 12 on. Before that it may answer
     * null as well, one more reason why a read makes no key.
     */
    private fun storedKey(keyStore: KeyStore): SecretKey? = keyStore.getKey(KEY_ALIAS, null) as SecretKey?

    private fun keyStore(): KeyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }

    /** A new key under the app's one alias. It replaces a key that is there, for good: for [seal] only. */
    private fun newKey(): SecretKey {
        // Generate new AES-256-GCM key in Keystore
        val keyGenerator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            KEYSTORE_PROVIDER
        )
        keyGenerator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return keyGenerator.generateKey()
    }
}
