@file:Suppress("DEPRECATION")

package me.proton.sync.crypto

import android.util.Base64
import me.proton.sync.SyncLog
import me.proton.sync.account.AccountSessionManager
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Security
import java.util.Arrays
import java.util.concurrent.ConcurrentHashMap

/**
 * Manages per-account PGP key rings for decrypting Proton data.
 *
 * Key hierarchy per account:
 *   Password + KeySalt -> bcrypt -> Mailbox Passphrase
 *     -> decrypt EncPrivateKey (armored PGP private key) -> User Key Ring
 *       -> decrypt contact vCards (Type 1/3)
 *       -> decrypt calendar passphrases -> Calendar Key Ring -> decrypt events
 */
@javax.inject.Singleton
class KeyManager @javax.inject.Inject constructor(
    private val sessionManager: AccountSessionManager
) {

    init {
        // Normally a no-op: ProtonSyncApp.onCreate installs the bundled provider
        // before any TLS/PGP use. Kept as a safety net for non-Application entry
        // points (see BouncyCastleSetup for why the install must happen early).
        BouncyCastleSetup.ensureInstalled()
    }

    /**
     * Whether GopenPGP can parse this armored key at all, passphrase aside.
     *
     * Used during key SELECTION. A Proton account with post-quantum protection enabled carries two
     * primary user keys, a v4 and a v6; GopenPGP reads both, which is the entire reason this app
     * no longer uses BouncyCastle's OpenPGP layer — it has no RFC 9980 algorithm (30-36) on any
     * release or on main, and threw "unknown signature key algorithm: 30" before any passphrase
     * was involved, which is exactly how sign-in was failing on such accounts.
     */
    fun canParseKey(armoredPrivateKey: String): Boolean {
        if (bridge.Bridge.canParseKey(armoredPrivateKey)) return true
        SyncLog.w(TAG, "GopenPGP cannot parse this key; it will be skipped during selection")
        return false
    }

    /**
     * Unlock the user's private key: derive the mailbox password from the password and key salt,
     * then unlock the key with it.
     * Must be called after login, before any decrypt operations.
     *
     * @param accountName The account name
     * @param password The user's plaintext password
     * @param keySalt Base64-encoded key salt; null for a key without one, which the password itself opens (2.2.12, B-132)
     * @param armoredPrivateKey The user's armored PGP private key
     * @return The mailbox password: what the salt makes of the password, or without a salt the password itself
     */
    fun unlockUserKey(accountName: String, password: String, keySalt: String?, armoredPrivateKey: String): String {
        val mailboxPassword = if (keySalt == null) password.toCharArray()
            else deriveMailboxPassword(password.toByteArray(Charsets.UTF_8), Base64.decode(keySalt, Base64.DEFAULT))
        unlockUserKeyWithMailboxPassword(accountName, mailboxPassword, armoredPrivateKey)
        // The sign-in chose this key on purpose (the first active primary one, as Proton's clients do): contact cards
        // are written with it from now on, also in a process whose ring was filled by an earlier session.
        useUserKeyForWrites(accountName, mailboxPassword, armoredPrivateKey)
        return String(mailboxPassword)
    }

    /**
     * Add a FURTHER user key to the account's decryption ring.
     *
     * A post-quantum account holds two primary user keys, a v4 and a v6, and Proton may encrypt to
     * either. Its own clients hand the whole set to OpenPGP and let it route by PKESK, so holding
     * only the one key we happened to unlock first would leave the other's data unreadable.
     *
     * Each user key has its OWN salt, so the passphrase must be derived per key rather than reusing
     * the primary's mailbox password.
     *
     * Best effort by design: this runs after sign-in has already succeeded, and one key that will
     * not unlock must not turn a working sign-in into a failure.
     *
     * @return true if the key went into the ring
     */
    fun addUserKey(accountName: String, password: String, keySalt: String, armoredPrivateKey: String): Boolean = try {
        val saltBytes = Base64.decode(keySalt, Base64.DEFAULT)
        val mailboxPassword = deriveMailboxPassword(password.toByteArray(Charsets.UTF_8), saltBytes)
        val before = goKeyRings[accountName]?.countKeys() ?: 0
        val inRing = addKeyToGoRing(accountName, armoredPrivateKey, String(mailboxPassword), "user(additional)")
        // And its public half into the ring contact cards are checked with (2.2.10, B-120 review F8)
        if (inRing) addCardCheckKey(accountName, armoredPrivateKey, passphrase = String(mailboxPassword))
        val after = goKeyRings[accountName]?.countKeys() ?: 0
        if (after > before) {
            SyncLog.i(
                TAG,
                "Additional user key added for $accountName " +
                    "(v${bridge.Bridge.keyVersion(armoredPrivateKey)}, alg ${bridge.Bridge.keyAlgorithm(armoredPrivateKey)})"
            )
        }
        after > before
    } catch (e: Throwable) {
        SyncLog.w(TAG, "Could not add an additional user key for $accountName: ${e.message}")
        false
    }

    // ---------------------------------------------------------------------------------------
    // GopenPGP key ring.
    //
    // One ring per account holding EVERY key we unlock (user, address, calendar). That mirrors
    // decryptBinaryWithAllKeys, and matches how Proton's own clients decrypt: hand over the whole
    // key set and let OpenPGP route by PKESK rather than choosing a key up front.
    //
    // Crucially the ring accepts post-quantum v6 keys, which BouncyCastle could not even parse.
    //
    // The differential harness that licensed this migration decrypted everything twice and
    // compared: 30/30 byte-identical on a real account, all three key kinds present. It is gone,
    // because leaving it in would double the crypto work on every sync for no new information.
    // ---------------------------------------------------------------------------------------

    private val goKeyRings = java.util.concurrent.ConcurrentHashMap<String, bridge.KeyRing>()

    /**
     * Per-address GopenPGP signing rings: "accountName:" (the account's default, [accountSlot]) or "accountName:email@addr".
     *
     * Signing has to name ONE key rather than let OpenPGP route by
     * PKESK the way decryption does, so the account-wide ring is not enough: Proton signs as a
     * specific address, and signing as the wrong one produces a message the recipient rejects.
     */
    private val goAddressRings = java.util.concurrent.ConcurrentHashMap<String, bridge.KeyRing>()

    /**
     * The account-level slot of [goAddressRings], the ring an account signs with when its address has none: the account's
     * name and a colon (2.2.10, review finding R7-ACC-REV-3), which no address slot ("name:email") can be, as an address
     * never ends with a colon. Up to then it was the name alone, and the address b@x of an account "a" signed from the slot
     * "a:b@x", the account-level slot of an account called "a:b@x" (a name with a colon, allowed before 2.2.10 and kept by
     * a restore): the two took the slot from each other, and clearing one closed a ring the other still signed with.
     */
    private fun accountSlot(accountName: String): String = "$accountName:"

    /**
     * Single-key rings used as ENCRYPTION targets, keyed by account (user key) and
     * "accountName:cal:calendarId" (that calendar's key).
     *
     * Deliberately not [goKeyRings]: that one holds every key on the account — user, address and
     * calendar, seven on a typical account — and encrypting to it would emit a key packet per key
     * rather than the single one Proton expects. Decryption wants the whole set so OpenPGP can
     * route by PKESK; encryption wants exactly one recipient. Same reason [goAddressRings] exists
     * for signing.
     */
    private val goUserRings = java.util.concurrent.ConcurrentHashMap<String, bridge.KeyRing>()
    private val goCalendarRings = java.util.concurrent.ConcurrentHashMap<String, bridge.KeyRing>()

    /**
     * The ring contact cards are checked with, per account (2.2.10, B-120 review F8; [checkCardSignature]): the public half
     * of every user key in the account ring, v4 and v6, and nothing else, as Proton's web checks them (splitKeys of the
     * user keys). Not [goKeyRings]: that one also holds the address keys and the calendar keys, and a calendar key is held
     * by other people too (every member of a shared calendar, every subscriber of a holiday calendar), so a card one of
     * them signed passed the check there. Public keys only, filled by [addCardCheckKey] wherever a user key goes into the
     * account ring; installed only while the account ring is there, under its own lock, which [clearKeyRing] takes too.
     */
    private val goCardCheckRings = java.util.concurrent.ConcurrentHashMap<String, bridge.KeyRing>()

    /** The user keys already in [goCardCheckRings], by account and the armored key's hash. */
    private val goCardCheckKeysAdded = java.util.Collections.newSetFromMap(
        java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    )

    /**
     * Per account, the public halves of those of its user keys in [goCardCheckRings] that got a new user id (2.2.12, B-131;
     * SignatureTimes.beforeNewUserId, OldTokenSignature): none for nearly every account.
     */
    private val goKeysWithNewUserId = java.util.concurrent.ConcurrentHashMap<String, List<String>>()

    /** The accounts with an address key that only decrypts (2.2.12, B-131; SecretKeyLock.Key.decryptsOnly). */
    private val goDecryptOnlyAddressKeys = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    /**
     * Per account, the ids of the address keys the last unlock left out for want of a user key's signature on their token, or
     * because they are not locked (2.2.12, B-131; [addressKeysLeftOut]), each with whether that is for good
     * ([addressKeysRefusedForGood]).
     */
    private val addressKeysNotSigned = java.util.concurrent.ConcurrentHashMap<String, Map<String, Boolean>>()

    /**
     * What each opened address key holds the secrets of (SecretKeyLock.Key.ownParts), those that only decrypt included, by the same names as
     * [goAddressSigningRingsByKey]: whose signature under a calendar's passphrase is the account's ([checkPassphraseSignature]).
     */
    private val goAddressKeyParts = java.util.concurrent.ConcurrentHashMap<String, List<ByteArray>>()

    /** Per account, its addresses with active keys of which the app can use none to send ([addressesWithoutUsableKey]). */
    private val goUnusableAddresses = java.util.concurrent.ConcurrentHashMap<String, Set<String>>()

    /** The calendar slots whose own (primary) key was refused at its last check, and why ([calendarKeyRefused], 2.2.12, B-028). */
    private val refusedCalendarKeys = java.util.concurrent.ConcurrentHashMap<String, CalendarPassphraseSignature.Verdict>()

    /** Calendar keys that only read (CalendarPassphraseSignature.Use.READ), with how many address keys there were to check them with. */
    private val readingCalendarKeys = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /** Address emails seen per account, for getAddressEmails(). */
    private val goAddressEmails = java.util.concurrent.ConcurrentHashMap<String, MutableSet<String>>()

    /**
     * Which calendar keys have unlocked, and which one each calendar encrypts with.
     *
     * unlockCalendarKey is called once per calendar per sync, and decrypting a calendar passphrase
     * is not free, so this keeps that work to once per key while still letting a primary key take
     * over from a non-primary one. See [CalendarKeySelection] for why it is not a plain set.
     */
    private val calendarKeySelection = CalendarKeySelection()

    /**
     * Keys already in an account ring, so re-authentication does not append duplicates. A key is marked once it is in,
     * never before ([addKeyToGoRing]).
     */
    private val goRingKeysAdded = java.util.Collections.newSetFromMap(
        java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    )

    /**
     * Per-address signing rings already built, keyed by account + email + key.
     *
     * Separate from [goRingKeysAdded] because that one guards the shared account ring, while this
     * guards the one-key rings in [goAddressRings]. Rebuilding those is not merely wasteful: the
     * replaced instance may still be aliased by the account-level default slot. See
     * [unlockAddressKeysWithMailboxPassword].
     */
    private val goAddressSigningRingsAdded = java.util.Collections.newSetFromMap(
        java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    )

    /**
     * Every per-address signing ring built, by the same key as [goAddressSigningRingsAdded] (2.2.9), so the key an address
     * signs with (AddressSigningKeyChoice) can take the slot on any later pass: a key made primary on the web after its
     * ring was built, say. Never closed but at sign-out ([clearKeyRing], [clearAll]).
     */
    private val goAddressSigningRingsByKey = java.util.concurrent.ConcurrentHashMap<String, bridge.KeyRing>()

    /**
     * The ring each address encrypts its own copies to, "accountName:email@addr" (2.2.10, B-113): the ring of the key
     * AddressSigningKeyChoice.forOwnCopies names, its v6 primary key on a post-quantum address, as Proton's web encrypts
     * there. Only a ring of [goAddressSigningRingsByKey] (an alias, never closed through this map); an address without an
     * entry encrypts to the ring it signs with ([ownCopyRing]).
     */
    private val goAddressEncryptionRings = java.util.concurrent.ConcurrentHashMap<String, bridge.KeyRing>()

    /**
     * Add one unlocked key to this account's GopenPGP ring. Only the unlock of the user key makes the ring ([mayCreate],
     * [unlockUserKeyWithMailboxPassword]); every other key goes into the ring that is there, and none goes in without one
     * (2.2.10, B-120 review F6). Until then any key made a ring when there was none: an address or calendar key that
     * finished unlocking after a sign-out made a new ring of a removed account, which then passed every "signed out
     * meanwhile" check below ([unlockCalendarKey]) and kept the key in memory, unwiped, until the app ended.
     *
     * Re-adding the same key is skipped rather than duplicated. In the normal flow this cannot
     * happen — SyncUtils.ensureKeysUnlocked short-circuits on isKeyUnlocked() so keys are unlocked
     * once per process, which a second sync in the same process confirmed — but re-authentication
     * calls the unlock path again on a live ring, and without this guard every such round would
     * add another copy of every key. Unlike the BouncyCastle maps this replaced, a ring appends.
     */
    private fun addKeyToGoRing(accountName: String, armoredKey: String, passphrase: String, kind: String, mayCreate: Boolean = false): Boolean {
        try {
            // The bridge opens an unlocked key with any password (2.2.12, B-131)
            val key = SecretKeyLock.require(armoredKey, mayLeaveOut = kind == "address")
            synchronized(goKeyRings) {
                // Marked once the key is in, never before (2.2.0). A mark set first stayed when the add failed: an
                // address key that would not open with a stale mailbox password (a password changed elsewhere) was then
                // skipped for the rest of the process, even by a sign-in with the new password, and the next sync asked
                // the user to sign in again (AddressKeysLocked). A key that failed is tried again by the next unlock.
                val mark = "$accountName:${armoredKey.hashCode()}"
                val existing = goKeyRings[accountName]
                if (existing == null && !mayCreate) {
                    SyncLog.w(TAG, "GOPGP-RING $kind key for $accountName not added: the account has no ring (signed out)")
                    return false
                }
                // A mark counts only with a ring: one left without a ring is no key in one.
                if (existing != null && mark in goRingKeysAdded) {
                    SyncLog.d(TAG, "GOPGP-RING $kind key already in the ring for $accountName, not re-adding")
                    return true
                }
                val ring = openedAsRead(key, passphrase)
                if (existing == null) {
                    goKeyRings[accountName] = ring
                    goRingKeysAdded.add(mark)
                    SyncLog.i(
                        TAG,
                        "GOPGP-RING $accountName created from $kind key " +
                            "(v${bridge.Bridge.keyVersion(armoredKey)}, alg ${bridge.Bridge.keyAlgorithm(armoredKey)})"
                    )
                } else {
                    ring.close() // opened only to see that it is the key read here
                    existing.addKey(key.text, passphrase)
                    goRingKeysAdded.add(mark)
                    // Log every add. A silent success here is what let two missing key kinds
                    // (address, and calendar on a warm cache) masquerade as GopenPGP failures.
                    SyncLog.i(
                        TAG,
                        "GOPGP-RING $accountName added $kind key " +
                            "(v${bridge.Bridge.keyVersion(armoredKey)}, alg ${bridge.Bridge.keyAlgorithm(armoredKey)}), " +
                            "ring now holds ${existing.countKeys()}"
                    )
                }
                // clearKeyRing takes no lock here (it runs on the main thread, and an unlock can take a while): a sign-out
                // that took the ring during this add has dropped the marks already, so this one would outlive the ring
                // and make the next sign-in skip the key (2.2.10, B-120 review F6). Taken back: the key is in no ring.
                val now = goKeyRings[accountName]
                if (now == null || (existing != null && now !== existing)) {
                    goRingKeysAdded.remove(mark)
                    SyncLog.w(TAG, "GOPGP-RING $kind key for $accountName: the ring went with a sign-out meanwhile")
                    return false
                }
            }
            return true
        } catch (e: Throwable) {
            // Logged rather than thrown, so one key that will not go in does not stop the others.
            // A post-quantum key that GopenPGP cannot read would show up here.
            SyncLog.w(TAG, "GOPGP-RING could not add $kind key for $accountName: ${e.message}")
            return false
        }
    }

    // All OpenPGP work goes through the GopenPGP rings above; BouncyCastle is only the JCA
    // provider (see BouncyCastleSetup). This counter is left from when GopenPGP was a fallback
    // behind BouncyCastle, and nothing uses it now.
    private val goFallbackHits = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * Unlock user key with an already-derived mailbox password.
     * Used by sync adapters when re-unlocking from stored credentials.
     */
    fun unlockUserKeyWithMailboxPassword(accountName: String, mailboxPassword: CharArray, armoredPrivateKey: String) {
        // Opening the key is the passphrase check, on every call, a warm ring or not: it is what rejects a wrong mailbox
        // password at sign-in and a stale stored one at a re-unlock. Throws on a wrong one, before anything is changed.
        // The bridge opens a key that is not locked with any password, so that is refused first (2.2.12, B-131).
        val opened = openedAsRead(SecretKeyLock.require(armoredPrivateKey, mayLeaveOut = false), String(mailboxPassword))

        // Shared path, so this also covers accounts already signed in that re-unlock from stored
        // credentials on every sync. The only one that makes the account ring (2.2.10, B-120 review F6).
        addKeyToGoRing(accountName, armoredPrivateKey, String(mailboxPassword), "user", mayCreate = true)
        // And the key's public half into the ring contact cards are checked with, from the ring just opened (B-120 review F8)
        addCardCheckKey(accountName, armoredPrivateKey, opened = opened)

        // Single-key ring used as an encryption target and for signing with the user key: only filled here when empty.
        // The stored key is the one the sign-in unlocked first, which is not Proton's primary any more once the account
        // has opted into post-quantum keys after that sign-in; SyncUtils.loadAllUserKeys then names the primary one
        // (useUserKeyForWrites, which closes the ring it replaces). Rebuilding it here on every re-unlock flipped it back
        // and forth, and before B-113 closing the replaced ring cleared its key under a contacts upload still holding it
        // ("key ring is closed"). The ring just opened is used when the slot is empty; otherwise it was only the check,
        // never shared, and is closed. And only while the account ring is there, under the lock clearKeyRing empties the
        // slot with (2.2.10, B-120 review F6): a sign-out during this unlock left the user key in the slot of a removed
        // account, unwiped, until the app ended.
        val kept = synchronized(goUserRings) {
            if (goKeyRings.containsKey(accountName) && !goUserRings.containsKey(accountName)) {
                goUserRings[accountName] = opened
                goUserRingKeys[accountName] = armoredPrivateKey.hashCode()
                true
            } else {
                false
            }
        }
        if (!kept) opened.close()

        val ring = goKeyRings[accountName]
            ?: throw IllegalStateException("Failed to unlock the user key for $accountName")
        SyncLog.i(TAG, "User key unlocked for $accountName (ring holds ${ring.countKeys()})")
    }

    /**
     * Add one more of the account's user keys to its ring with the stored mailbox password, as the re-unlock from stored
     * credentials does for every active user key (SyncUtils.loadAllUserKeys). Proton locks every user key of an account
     * with the one key password: its web client opens them all with the first key's password, and the post-quantum
     * opt-in locks the new key with the password of the session that makes it (WebClients addUserKeysProcess). So the
     * stored mailbox password opens a key made after the sign-in too. True when the key is in the ring afterwards,
     * already there included.
     */
    fun addUserKeyWithMailboxPassword(accountName: String, mailboxPassword: CharArray, armoredPrivateKey: String): Boolean =
        addKeyToGoRing(accountName, armoredPrivateKey, String(mailboxPassword), "user").also { inRing ->
            // And its public half into the ring contact cards are checked with (2.2.10, B-120 review F8)
            if (inRing) addCardCheckKey(accountName, armoredPrivateKey, passphrase = String(mailboxPassword))
        }

    /**
     * Put the public half of the user key [armoredKey] into the ring contact cards are checked with ([goCardCheckRings],
     * 2.2.10, B-120 review F8), once per key: from [opened], a ring of the key already open, else from a ring opened with
     * [passphrase] for it and closed at once. The key that opened at sign-in and the one contact cards are written with
     * come from their own rings, so only a further user key is opened once more (the v4 key of a post-quantum account,
     * say). Only while the account ring is there, under the lock [clearKeyRing] takes too. Logged, never thrown: a key
     * that did not go in leaves the cards it signed not verified, never unread.
     */
    private fun addCardCheckKey(accountName: String, armoredKey: String, opened: bridge.KeyRing? = null, passphrase: String? = null) {
        val mark = "$accountName:${armoredKey.hashCode()}"
        if (mark in goCardCheckKeysAdded) return
        try {
            val publicKey = opened?.armoredPublicKey()
                ?: openedAsRead(SecretKeyLock.require(armoredKey, mayLeaveOut = false), passphrase ?: return).let { single ->
                    try { single.armoredPublicKey() } finally { single.close() }
                }
            synchronized(goCardCheckRings) {
                // Signed out meanwhile: clearKeyRing drops the account ring first, then these under this lock.
                if (!goKeyRings.containsKey(accountName) || mark in goCardCheckKeysAdded) return
                val ring = goCardCheckRings[accountName]
                if (ring == null) goCardCheckRings[accountName] = bridge.Bridge.newPublicKeyRing(publicKey) else ring.addPublicKey(publicKey)
                if (SignatureTimes.beforeNewUserId(publicKey) != null) {
                    goKeysWithNewUserId[accountName] = goKeysWithNewUserId[accountName].orEmpty() + publicKey
                }
                goCardCheckKeysAdded.add(mark)
            }
        } catch (e: Throwable) {
            SyncLog.w(TAG, "A user key of $accountName did not go into the contact card check: ${e.message}")
        }
    }

    /**
     * [key] opened with [passphrase], and seen to be the key that was read (2.2.12, B-131; SecretKeyLock.Key.isWhole). Every
     * private key of an account is opened here or, once this has opened it, by the addKey of [addKeyToGoRing].
     */
    private fun openedAsRead(key: SecretKeyLock.Key, passphrase: String): bridge.KeyRing {
        val ring = bridge.Bridge.newKeyRing(key.text, passphrase)
        if (key.isWhole(ring.armoredPublicKey())) return ring
        ring.close()
        throw SecretKeyLock.NotLocked(SecretKeyLock.State.UNREADABLE)
    }

    /** The OpenPGP version of an armored key (4 or 6), 0 when it cannot be read. */
    fun keyVersion(armoredKey: String): Int = try { bridge.Bridge.keyVersion(armoredKey).toInt() } catch (_: Throwable) { 0 }

    /**
     * Whether this phone can encrypt to the armored public key [armoredPublicKey] now: a key packet is made for a throwaway
     * session key and dropped (2.2.10, review finding INV-6). Proton's web asks the same of a guest's key before it encrypts
     * to it (getKeyEncryptionCapableStatus: not expired, not revoked, an encryption key), and go-crypto also refuses a key
     * made after the phone's clock, so a post-quantum key made minutes ago fails here on a phone that runs behind. False
     * when the key cannot be read. The ring holds a public key only; it is closed at once all the same.
     */
    fun canEncryptTo(armoredPublicKey: String): Boolean = try {
        val ring = bridge.Bridge.newPublicKeyRing(armoredPublicKey)
        try {
            ring.encryptSessionKey(bridge.Bridge.generateSessionKey())
            true
        } finally {
            ring.close()
        }
    } catch (_: Throwable) {
        false
    }

    /** Which key [goUserRings] holds per account, by the armored key's hash, so it is rebuilt only when that changes. */
    private val goUserRingKeys = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /**
     * Make [armoredPrivateKey] the user key this account's own contact cards are encrypted to and signed with
     * ([goUserRings]): the first active primary user key, as Proton's web client writes them (userKeys[0], the
     * post-quantum one once the account has opted in). Rebuilt only when the key differs from the one held. The ring it
     * replaces is taken out of the slot under the slot's lock and closed after it (2.2.10, the third B-120 review,
     * KEY-WRITE-RING-LEAK). Until then it was left to the garbage collector, which frees a key without wiping it, and
     * nothing else held it, so not even a sign-out wiped it: an account that opted into post-quantum keys after this
     * phone signed in left its unlocked v4 user key in memory at every app start. Closing it was not safe before B-113;
     * now the bridge wipes a ring only once the operations running on it have ended, and a contacts upload that starts on
     * it afterwards fails with "key ring is closed", which leaves its edit for the next sync (ContactDecryptor
     * .EncryptionUnavailable). The swap happens at an app's first key load or when the primary key changes, before any
     * upload of that load. True when the ring holds the key.
     */
    fun useUserKeyForWrites(accountName: String, mailboxPassword: CharArray, armoredPrivateKey: String): Boolean {
        val hash = armoredPrivateKey.hashCode()
        if (goUserRingKeys[accountName] == hash && goUserRings.containsKey(accountName)) return true
        return try {
            val ring = openedAsRead(SecretKeyLock.require(armoredPrivateKey, mayLeaveOut = false), String(mailboxPassword))
            // Its public half for the contact card check, from this ring: not opened once more (2.2.10, B-120 review F8)
            addCardCheckKey(accountName, armoredPrivateKey, opened = ring)
            // Only while the account ring is there, under the lock clearKeyRing empties the slot with (B-120 review F6)
            var replaced: bridge.KeyRing? = null
            val placed = synchronized(goUserRings) {
                goKeyRings.containsKey(accountName).also { open ->
                    if (open) {
                        replaced = goUserRings[accountName]
                        goUserRings[accountName] = ring
                        goUserRingKeys[accountName] = hash
                    }
                }
            }
            if (!placed) {
                ring.close()
                SyncLog.w(TAG, "The user key for contact cards of $accountName opened after a sign-out; discarded")
                return false
            }
            // Out of every slot now, held by nothing else: wiped once the operations running on it have ended.
            replaced?.close()
            SyncLog.i(
                TAG,
                "Contact cards of $accountName are written with the v${bridge.Bridge.keyVersion(armoredPrivateKey)} user key " +
                    "(alg ${bridge.Bridge.keyAlgorithm(armoredPrivateKey)})"
            )
            true
        } catch (e: Throwable) {
            SyncLog.w(TAG, "The user key for contact cards of $accountName did not open: ${e.message}")
            false
        }
    }

    /**
     * Unlock address keys with the mailbox password and add them to the account's GopenPGP rings, at the sign-in and at
     * every key load of a sync. A key with a Token opens with what that holds, once a user key of the account is known to have
     * signed it (2.2.12, B-131); one without opens with the mailbox password ([addressKeyPassphrase]). A key that does
     * not open, or whose token is not taken, is left out alone.
     *
     * Each unlocked key goes into the account-wide ring, so decrypt() can route to it, and into a
     * per-address ring used for signing. Returns how many of [addressKeys] are open.
     */
    fun unlockAddressKeysWithMailboxPassword(
        accountName: String,
        mailboxPassword: CharArray,
        addressKeys: List<me.proton.sync.api.models.UserKey>
    ): Int {
        var unlocked = 0
        val notSigned = HashMap<String, Boolean>()
        val decryptOnly = HashSet<String>()
        val candidates = addressKeys.map { key ->
            AddressSigningKeyChoice.Candidate(
                id = key.id,
                email = key.addressEmail,
                // A key that only decrypts takes the place of none that signs (2.2.12, B-131)
                active = key.active == 1 && SecretKeyLock.state(key.privateKey) != SecretKeyLock.State.PRIMARY_LEFT_OUT,
                primary = key.primary == 1,
                version = try { bridge.Bridge.keyVersion(key.privateKey).toInt() } catch (_: Throwable) { 0 }
            )
        }
        // The key each address signs with, as Proton's clients sign events and mail: its first active primary key that is
        // not v6 (AddressSigningKeyChoice). Before 2.2.9 it was whichever key's ring was built last, which on an address
        // holding a v4 and a v6 key turned on the order the keys unlocked in, and could be the v6 one.
        val preferredSigners = AddressSigningKeyChoice.preferred(candidates)
        // And the key it encrypts its own copies to (2.2.10, B-113): its v6 primary key when it has one, as Proton's web.
        val ownCopyKeys = AddressSigningKeyChoice.forOwnCopies(candidates)
        for (addressKey in addressKeys) {
            if (addressKey.active != 1) continue
            try {
                val key = SecretKeyLock.require(addressKey.privateKey, mayLeaveOut = true)
                val passphrase = addressKeyPassphrase(accountName, mailboxPassword, addressKey)

                // Into the account-wide ring, so decrypt() can route to it by PKESK.
                val inRing = addKeyToGoRing(accountName, addressKey.privateKey, passphrase, "address")
                if (key.decryptsOnly) {
                    // Its first part may be anybody's, with a subkey of the account's under it that the token opens (B-131):
                    // never signed with, never encrypted to, and its address not taken for one with keys.
                    SyncLog.w(TAG, "Address key ${addressKey.id} has no secret of its own, only a subkey's: used to decrypt only")
                    if (inRing) {
                        val name = "$accountName:${addressKey.addressEmail?.lowercase()}:${addressKey.privateKey.hashCode()}"
                        val own = goAddressKeyParts[name] ?: openedAsRead(key, passphrase).let { ring ->
                            try { key.ownParts(ring.armoredPublicKey()) } finally { ring.close() }
                        }
                        synchronized(goAddressRings) {
                            if (goKeyRings.containsKey(accountName)) {
                                goDecryptOnlyAddressKeys[accountName] = true
                                goAddressKeyParts[name] = own
                            }
                        }
                        unlocked++
                    }
                    decryptOnly += addressKey.id
                    continue
                }

                // And into a per-address ring, because signing must name ONE key: Proton signs as
                // a specific address, and signing as the wrong one produces a message the
                // recipient rejects.
                //
                // Built at most once per key. Rebuilding on a later call orphaned whatever the
                // account-level default was aliasing and closed it: the old code pinned the first
                // ring into goAddressRings[accountName] with putIfAbsent, then the per-email put()
                // returned that same instance and closed it, leaving the account-level slot
                // pointing at a dead ring for the rest of the process ("key ring is closed" out of
                // every account-level fallback, [accountSlot]). That needed two unlock passes,
                // so it used to take a re-authentication; it also fires on the FIRST pass whenever
                // one address carries two active keys, which is exactly what a post-quantum
                // account looks like (a v4 and a v6 key sharing one addressEmail).
                val ringKey = "$accountName:${addressKey.addressEmail?.lowercase()}:${addressKey.privateKey.hashCode()}"
                // Built outside the lock below, as an unlock takes a while; claimed first, so two passes at once build it once.
                val built = if (goAddressSigningRingsAdded.add(ringKey)) {
                    try {
                        openedAsRead(key, passphrase)
                    } catch (e: Throwable) {
                        // Not built, so not marked (2.2.0, as in addKeyToGoRing): the next unlock builds it, after a
                        // sign-in with a new password say.
                        goAddressSigningRingsAdded.remove(ringKey)
                        throw e
                    }
                } else {
                    null
                }
                // Placed only while the account ring is there, under the lock clearKeyRing empties these with (2.2.10,
                // B-120 review F6): a sign-out during the unlock left the signing rings of a removed account in place,
                // their keys unwiped, until the app ended.
                val placed = synchronized(goAddressRings) {
                    if (!goKeyRings.containsKey(accountName)) {
                        false
                    } else {
                        if (built != null) goAddressSigningRingsByKey[ringKey] = built
                        // On every pass, not only when the ring is first built (2.2.9): the preferred key takes the slot from
                        // whichever key holds it. Null only while another pass is still building it, which then places it.
                        goAddressSigningRingsByKey[ringKey]?.let { signingRing ->
                            if (!goAddressKeyParts.containsKey(ringKey)) goAddressKeyParts[ringKey] = key.ownParts(signingRing.armoredPublicKey())
                            val preferred = addressKey.id in preferredSigners
                            addressKey.addressEmail?.let { email ->
                                // Replace, never close: the displaced ring may still be aliased by the
                                // account-level slot below or by an earlier key for the same address.
                                // Leaking one ring per genuine key rotation is far cheaper than a
                                // use-after-close, and dedup means that is the only time we get here.
                                // Only the preferred key takes a slot another key holds (2.2.9); any key fills an empty one, so an
                                // address whose preferred key did not open still signs, until that key opens.
                                val slot = "$accountName:${email.lowercase()}"
                                if ((preferred && goAddressRings[slot] !== signingRing) || !goAddressRings.containsKey(slot)) {
                                    goAddressRings[slot] = signingRing
                                    SyncLog.i(
                                        TAG,
                                        "Signing key for ${email.lowercase()} of $accountName: v${bridge.Bridge.keyVersion(addressKey.privateKey)}, " +
                                            "alg ${bridge.Bridge.keyAlgorithm(addressKey.privateKey)}" + if (preferred) "" else " (until the preferred key opens)"
                                    )
                                }
                                // On every pass too, so a key made primary later takes over; replaced, never closed, as above.
                                if (addressKey.id in ownCopyKeys && goAddressEncryptionRings[slot] !== signingRing) {
                                    goAddressEncryptionRings[slot] = signingRing
                                    SyncLog.i(
                                        TAG,
                                        "Own copies for ${email.lowercase()} of $accountName are encrypted to its " +
                                            "v${bridge.Bridge.keyVersion(addressKey.privateKey)} key (alg ${bridge.Bridge.keyAlgorithm(addressKey.privateKey)})"
                                    )
                                }
                                goAddressEmails.getOrPut(accountName) { java.util.concurrent.ConcurrentHashMap.newKeySet() }
                                    .add(email.lowercase())
                            }
                            // Account-level default: a preferred key's ring, or any ring while there is none yet, never a
                            // replaced one (the ring it points at stays live: rings are replaced, never closed here).
                            val defaultSlot = accountSlot(accountName)
                            if ((preferred && goAddressRings[defaultSlot] !== signingRing) || !goAddressRings.containsKey(defaultSlot)) {
                                goAddressRings[defaultSlot] = signingRing
                            }
                        }
                        true
                    }
                }
                if (!placed) {
                    built?.close()
                    if (built != null) goAddressSigningRingsAdded.remove(ringKey)
                    SyncLog.w(TAG, "Address keys of $accountName finished unlocking after a sign-out; discarded")
                    break
                }
                unlocked++
            } catch (e: Throwable) {
                leftOutForGood(accountName, addressKey, e)?.let { notSigned[addressKey.id] = it }
                SyncLog.w(TAG, "Failed to unlock address key ${addressKey.id}: ${e.message}")
            }
        }
        // Only while the account ring is there: a sign-out meanwhile has cleared this account's entry (clearKeyRing).
        if (notSigned.isNotEmpty() && goKeyRings.containsKey(accountName)) addressKeysNotSigned[accountName] = notSigned
        else addressKeysNotSigned.remove(accountName)
        // By the keys of this read: an address that has got a new key since is no longer among them.
        val left = addressKeys.filter { it.active == 1 && it.addressEmail != null }.groupBy { it.addressEmail!!.lowercase() }
            .filterValues { keys -> keys.all { it.id in decryptOnly || notSigned[it.id] == true } }.keys
        if (goKeyRings.containsKey(accountName)) goUnusableAddresses[accountName] = left
        SyncLog.d(TAG, "Address keys unlocked for $accountName: $unlocked")
        return unlocked
    }

    /**
     * What opens [addressKey] (AddressKeyToken, 2.2.12, B-131). Its token's signature is checked with the user keys that
     * opened with the account's mailbox password, v4 and v6, the primary one or not ([goCardCheckRings]): the keys
     * Proton's clients check it with. An address or calendar key vouches for no token. Throws when the token does not
     * decrypt or is not taken.
     */
    private fun addressKeyPassphrase(
        accountName: String,
        mailboxPassword: CharArray,
        addressKey: me.proton.sync.api.models.UserKey
    ): String = AddressKeyToken.passphrase(
        addressKey.token, addressKey.signature, String(mailboxPassword),
        decrypt = { decrypt(accountName, it) },
        verdict = { passphrase, signature ->
            val now = System.currentTimeMillis() / 1000
            val ring = goCardCheckRings[accountName]
            // A closed ring holds no keys and verifies nothing: no check was made.
            val verified = when {
                ring == null -> null
                ring.verifyDetachedArmored(passphrase, signature) -> true
                else -> if (ring.countKeys() > 0) false else null
            }
            val beforeNewUserId = { goKeysWithNewUserId[accountName].orEmpty().any { OldTokenSignature.verifies(it, passphrase, signature, now) } }
            AddressKeyToken.verdict(verified, beforeNewUserId, SignatureTimes.created(signature), now).also {
                if (it == AddressKeyToken.Verdict.BEFORE_NEW_USER_ID) {
                    SyncLog.i(TAG, "Address key ${addressKey.id}: a user key signed its token before it got its present user id (B-131)")
                }
            }
        }
    )

    /**
     * Null unless [addressKey] did not open for what Proton sent, not for the mailbox password (B-131): the key is not locked, its
     * token was refused, or it has no signature although a key of the account opens it, and the mailbox password did not open the
     * key either. Signing in again changes neither (AddressKeysLocked.State.TOKENS_NOT_SIGNED). Then whether no later sync
     * opens it either, as long as Proton sends the same.
     */
    private fun leftOutForGood(accountName: String, addressKey: me.proton.sync.api.models.UserKey, failure: Throwable): Boolean? = when {
        failure is AddressKeyToken.Refused -> failure.forGood
        failure is SecretKeyLock.NotLocked -> true
        !AddressKeyToken.unsigned(addressKey.token, addressKey.signature) -> null
        else -> try { decrypt(accountName, addressKey.token.orEmpty()); true } catch (_: Exception) { null }
    }

    /** The ids of [accountName]'s address keys the last unlock left out for what Proton sent, not for the mailbox password (B-131). */
    fun addressKeysLeftOut(accountName: String): Set<String> = addressKeysNotSigned[accountName].orEmpty().keys

    /** Those of [addressKeysLeftOut] that no later sync opens either (AddressKeysLocked.noneMissing). */
    fun addressKeysRefusedForGood(accountName: String): Set<String> = addressKeysNotSigned[accountName].orEmpty().filterValues { it }.keys

    /**
     * The addresses of [accountName], in lower case, that have an active key and none the app can send with: each only decrypts or was refused for
     * good (2.2.12, KeyAttention.ADDRESS_KEY). Not one whose key may still open later.
     */
    fun addressesWithoutUsableKey(accountName: String): Set<String> = goUnusableAddresses[accountName].orEmpty() - getAddressEmails(accountName)

    /** Why the key new events of calendar [calendarId] are encrypted to was refused at its last check ([unlockCalendarKey]); null when it was not. */
    internal fun calendarKeyRefusal(accountName: String, calendarId: String): CalendarPassphraseSignature.Verdict? =
        refusedCalendarKeys["$accountName:cal:$calendarId"]

    /** Whether it was ([calendarKeyRefusal]). */
    fun calendarKeyRefused(accountName: String, calendarId: String): Boolean = calendarKeyRefusal(accountName, calendarId) != null

    /**
     * Check if a user's key ring is unlocked.
     */
    fun isKeyUnlocked(accountName: String): Boolean = goKeyRings.containsKey(accountName)

    /** Whether any address key has been unlocked for this account, one that only decrypts included. */
    fun hasAddressKeys(accountName: String): Boolean =
        goAddressRings.containsKey(accountSlot(accountName)) || goDecryptOnlyAddressKeys.containsKey(accountName)

    /**
     * Every name keys are held under (2.2.10, B-120 review), for the accounts listener to drop those of a name that is no
     * account (ProtonSyncApp): a renamed account's former name, the name a sign-in was typed with. From the maps keyed by
     * the name alone: every other ring of an account is placed only while its account ring is there ([clearKeyRing]), and
     * the keys of those others ("name:email", "name:cal:id") cannot be told from an account name holding a colon. Also
     * what [clearKeyRing] keeps the keys of other accounts apart by (AccountKeyNames).
     */
    fun accountNames(): Set<String> = HashSet<String>().apply {
        addAll(goKeyRings.keys)
        addAll(goUserRings.keys)
        addAll(goCardCheckRings.keys)
    }

    /**
     * Decrypt an armored PGP message using the account's key ring.
     *
     * The ring holds the user, address and calendar keys, and OpenPGP routes to whichever one the
     * PKESK names — including a post-quantum v6 key, which is the whole point of the migration.
     */
    fun decrypt(accountName: String, armoredMessage: String): String {
        val ring = goKeyRings[accountName]
            ?: throw IllegalStateException("User key not unlocked for $accountName. Call unlockUserKey() first.")
        return ring.decryptArmored(armoredMessage)
    }

    /**
     * [decrypt] for a caller that must tell a message no key of the account opens from keys that are not here (2.2.10,
     * the third B-120 review, RESIGN-UNDECRYPTABLE-SETTLED; ContactDecryptor.resignPlan): null when the account has no
     * ring on this phone, or when a sign-out or a restore over the account closed the ring it read while it decrypted (a
     * closed ring holds no keys, as [checkSignature] reads it). Throws, as [decrypt] does, when the ring is open and no key
     * of it opens the message.
     */
    fun decryptWithOpenKeys(accountName: String, armoredMessage: String): String? {
        val ring = goKeyRings[accountName] ?: return null
        return try {
            ring.decryptArmored(armoredMessage)
        } catch (e: Exception) {
            if (ring.countKeys() <= 0) null else throw e
        }
    }

    /**
     * Decrypt an armored PGP message. Retained for call sites that used to pass a specific key;
     * the account ring routes by PKESK, so naming a key is no longer necessary or possible.
     */
    fun decryptWithKey(armoredMessage: String, accountName: String): String =
        decrypt(accountName, armoredMessage)

    /**
     * Decrypt raw binary PGP data (not armored) using the account's key ring.
     *
     * Used for calendar event parts, where the full PGP message is formed by
     * concatenating the binary-decoded KeyPacket and DataPacket blobs.
     */
    fun decryptBinary(accountName: String, combinedData: ByteArray): String {
        val ring = goKeyRings[accountName]
            ?: throw IllegalStateException("User key not unlocked for $accountName. Call unlockUserKey() first.")
        return ring.decryptBinary(combinedData)
    }

    /**
     * Decrypt raw binary PGP data across every key on the account.
     *
     * OpenPGP routes by the PKESK key ID, so one ring holding the user, address and calendar keys
     * replaces the old "merge two keyID maps and try each in turn" loop. It also means a key
     * BouncyCastle could not parse — a post-quantum v6 key — participates like any other.
     */
    fun decryptBinaryWithAllKeys(accountName: String, combinedData: ByteArray): String {
        val ring = goKeyRings[accountName]
            ?: throw CryptoException("No keys available for $accountName (keys not unlocked)")
        return ring.decryptBinary(combinedData)
    }

    /**
     * Whether a key of the account's ring verifies the armored detached [armoredSignature] over [data]: true when one
     * does, false when none does (a signature that does not parse included), null when the account has no key on this
     * phone to check it with, no ring or one a sign-out closed during the check (2.2.10, B-120). Never throws. For event
     * parts (CalendarDecryptor, EventPartSignature): the ring holds the user, address and calendar keys, and Proton signs
     * an event part with the address key of its author (some with the user key: signWithAddressKey falls back to it).
     *
     * Until 2.2.10 this was verifySignature, which answered true without a ring ("cannot verify" read as acceptable) and
     * false for a ring a sign-out closed meanwhile, so a sign-out during a sync could log a part as signed or as a mismatch
     * (B-120 review F7). Contact cards are checked with the user keys only ([checkCardSignature]). Checked at this phone's
     * clock: a signature dated after it answers false whoever made it, which the event part check tells apart by the
     * signature's own date (EventPartSignature.Verdict.DATED_AHEAD, CalendarDecryptor reading the clock before the check).
     */
    fun checkSignature(accountName: String, data: String, armoredSignature: String): Boolean? {
        val ring = goKeyRings[accountName] ?: return null
        if (ring.verifyDetachedArmored(data, armoredSignature)) return true
        // A closed ring holds no keys and verifies nothing: no check was made, which is no mismatch.
        return if (ring.countKeys() > 0) false else null
    }

    /**
     * [checkSignature] for a contact card: with the user keys of the account only, v4 and v6 ([goCardCheckRings]), as
     * Proton's web checks a card (2.2.10, B-120 review F8; ContactCardSignature). True when one verifies [armoredSignature]
     * over [data], false when none does, null when no user key of the account is open on this phone, and null too for a
     * signature dated after this phone's clock (the second B-120 review): go-crypto takes such a one for expired whoever
     * made it, where Proton's web checks with the server's clock, so a phone that runs behind cannot judge it yet
     * (ContactCardSignature.datedAheadOfClock, the clock read before the check). Never throws.
     */
    fun checkCardSignature(accountName: String, data: String, armoredSignature: String): Boolean? {
        val now = System.currentTimeMillis() / 1000
        val ring = goCardCheckRings[accountName] ?: return null
        if (ring.verifyDetachedArmored(data, armoredSignature)) return true
        // A closed ring holds no keys and verifies nothing: no check was made, which is no mismatch.
        if (ring.countKeys() <= 0) return null
        return if (ContactCardSignature.datedAheadOfClock(SignatureTimes.created(armoredSignature), now)) null else false
    }

    /**
     * Whether the public half of the user key [armoredKey] is in the ring [accountName]'s contact cards are checked with
     * ([goCardCheckRings], by the mark [addCardCheckKey] sets): SyncUtils.loadAllUserKeys asks it of every active user key,
     * so a card no key here verifies is known to be no card of the account's only when none is missing (B-120).
     */
    fun hasCardCheckKey(accountName: String, armoredKey: String): Boolean =
        "$accountName:${armoredKey.hashCode()}" in goCardCheckKeysAdded

    /**
     * Decrypt a calendar passphrase using the user's key ring,
     * then use it to unlock the calendar's private key.
     *
     * @param accountName The account name
     * @param calendarId  The Proton calendar ID this key belongs to (used to route encrypts
     *                    to the correct calendar's key on multi-calendar accounts)
     * @param isPrimary   True if this is the calendar's active primary key, per
     *                    [isPrimaryCalendarKey] (Flags ACTIVE=1 and PRIMARY=2 both set, so 3).
     *                    Primary wins over non-primary in the per-calendar encryption ring.
     * @param encryptedPassphrase Armored PGP message containing the passphrase
     * @param passphraseSignature The member passphrase's armored detached signature (MemberPassphrase.Signature), checked
     *                    once the passphrase decrypts ([checkPassphraseSignature], 2.2.10, B-028)
     * @param armoredCalendarKey Armored PGP private key for the calendar
     * @throws CryptoException if the key could not be unlocked
     * @throws CalendarPassphraseSignature.Refused for a primary key whose passphrase is not known to be the account's own (2.2.12)
     */
    fun unlockCalendarKey(
        accountName: String,
        calendarId: String,
        isPrimary: Boolean,
        encryptedPassphrase: String,
        passphraseSignature: String?,
        armoredCalendarKey: String
    ) {
        val keyId = "$accountName:${armoredCalendarKey.hashCode()}"
        val slot = "$accountName:cal:$calendarId"

        // Nothing to do only when this key has ALREADY unlocked and the calendar's encryption key
        // is settled with respect to it. Deciding that from a set filled before the unlock, as this
        // used to, let a failed attempt (another member's passphrase, tried first by our callers)
        // pass as success, and stopped a primary key from ever replacing a non-primary one.
        // The key must also still be in the account ring: sign-out clears that set, so a record
        // left behind by an unlock that raced a sign-out can never skip putting the key back.
        if (keyId in goRingKeysAdded &&
            (calendarKeySelection.isSettled(keyId, slot, isPrimary, slotHasRing = goCalendarRings.containsKey(slot)) ||
                !isPrimary && readingCalendarKeys[keyId] == passphraseCheckers(accountName)) && KeyAttention.fixture == null
        ) {
            // The key verified before is back: a refusal of another one in between is over.
            if (isPrimary) refusedCalendarKeys.remove(slot)
            return
        }

        val passphrase = try {
            decrypt(accountName, encryptedPassphrase)
        } catch (e: Exception) {
            throw CryptoException("Could not decrypt the calendar passphrase for cal=$calendarId: ${e.message}")
        }
        // The bridge opens an unlocked key with any password, and crashes on a public subkey in it (2.2.12, B-131). Proton's
        // clients lock every calendar key they make with this passphrase, and its web refuses one that is not locked.
        val key = try {
            SecretKeyLock.require(armoredCalendarKey, mayLeaveOut = false)
        } catch (e: SecretKeyLock.NotLocked) {
            throw CryptoException("The key of cal=$calendarId is not taken: ${e.message}")
        }
        // Only the passphrase that decrypted is checked: the other members' ones are not this account's to check.
        val verdict = checkPassphraseSignature(accountName, calendarId, armoredCalendarKey.hashCode(), passphrase, passphraseSignature, isPrimary)
        val use = CalendarPassphraseSignature.use(verdict, isPrimary)
        if (use == CalendarPassphraseSignature.Use.NONE) {
            synchronized(goCalendarRings) { if (goKeyRings.containsKey(accountName)) refusedCalendarKeys[slot] = verdict }
            throw CalendarPassphraseSignature.Refused(calendarId)
        }
        if (isPrimary) refusedCalendarKeys.remove(slot)

        // Into the account-wide ring, so events encrypted to ANY calendar key (including rotated
        // ones) decrypt without the caller knowing which key was used. It de-duplicates itself.
        addKeyToGoRing(accountName, armoredCalendarKey, passphrase, "calendar")
        if (use == CalendarPassphraseSignature.Use.READ) {
            synchronized(goCalendarRings) { if (goKeyRings.containsKey(accountName)) readingCalendarKeys[keyId] = passphraseCheckers(accountName) }
            return
        }

        // And into a single-key ring used as the encryption target for this calendar. The active
        // primary key wins: encrypting to whichever key happened to be seen first mis-routes the
        // upload (the server rejects it with code 2001), and after a key rotation it encrypts new
        // events to a key Proton no longer treats as current. The ring is built before anything is
        // recorded, so a failure here leaves the next attempt free to try again.
        synchronized(goCalendarRings) {
            // Signed out while this key was unlocking. clearKeyRing drops the account ring first and
            // clears the calendar slots under this lock, so anything installed or recorded now would
            // outlive the account, and after a sign-in with the same name would pass as settled.
            if (!goKeyRings.containsKey(accountName)) {
                SyncLog.w(TAG, "Calendar key for $accountName cal=$calendarId finished unlocking after sign-out; discarded")
                return
            }
            val takes = calendarKeySelection.takesRing(keyId, slot, isPrimary, slotHasRing = goCalendarRings.containsKey(slot))
            if (takes) {
                goCalendarRings.put(slot, openedAsRead(key, passphrase))?.close()
            }
            calendarKeySelection.recordUnlocked(keyId, slot, isPrimary, tookRing = takes)
            SyncLog.d(
                TAG,
                "Calendar key unlocked for $accountName cal=$calendarId primary=$isPrimary encryptionKey=$takes"
            )
        }
    }

    /**
     * Check the signature of a calendar key passphrase that just decrypted, as Proton's web does before it unlocks a
     * calendar key (2.2.10, B-028; CalendarPassphraseSignature). Against every address key of the account that opened
     * ([goAddressSigningRingsByKey], one ring per key, v4 and v6 alike), and with their own numbers where the bridge says no
     * ([goAddressKeyParts], OldTokenSignature.madeByOne). Logs the verdict, with what the key is used for ([isPrimary]: it is the
     * calendar's own; CalendarPassphraseSignature.use, 2.2.12), and returns it. Never throws. A check that breaks off verified nothing. A failure of a signature dated after this phone's clock, read before the check, is told apart
     * (CalendarPassphraseSignature.Verdict.DATED_AHEAD: go-crypto takes such a one for expired; the contacts side's rule,
     * ContactCardSignature.datedAheadOfClock).
     */
    private fun checkPassphraseSignature(
        accountName: String, calendarId: String, keyRef: Int, passphrase: String, signature: String?, isPrimary: Boolean
    ): CalendarPassphraseSignature.Verdict {
        // The account's own address keys (AccountKeyNames): not those of an account whose name starts with this one's and a colon.
        val others = otherAccountNames(accountName)
        val addressRings = goAddressSigningRingsByKey.entries
            .filter { AccountKeyNames.owns(it.key, accountName, AccountKeyNames.Shape.ADDRESS_KEY, others) }.map { it.value }
        val parts = goAddressKeyParts.entries
            .filter { AccountKeyNames.owns(it.key, accountName, AccountKeyNames.Shape.ADDRESS_KEY, others) }.map { it.value }
        val now = System.currentTimeMillis() / 1000
        val verdict = try {
            CalendarPassphraseSignature.verdict(
                signature, parts.size,
                verifies = { armored ->
                    addressRings.any { it.verifyDetachedArmored(passphrase, armored) } || OldTokenSignature.madeByOne(parts.flatten(), passphrase, armored, now)
                },
                datedAhead = { ContactCardSignature.datedAheadOfClock(SignatureTimes.created(it), now) },
                aPassphrase = CalendarPassphraseSignature.looksLikeAPassphrase(passphrase)
            )
        } catch (e: Throwable) {
            SyncLog.w(TAG, "Calendar key passphrase of cal=$calendarId: its signature could not be checked: ${e.message}")
            CalendarPassphraseSignature.Verdict.NOT_VERIFIED
        }.let { if (KeyAttention.fixture == "calendar") CalendarPassphraseSignature.Verdict.NOT_VERIFIED else it }
        val line = CalendarPassphraseSignature.logLine(verdict, calendarId, keyRef, CalendarPassphraseSignature.use(verdict, isPrimary))
        if (verdict == CalendarPassphraseSignature.Verdict.VERIFIED) SyncLog.d(TAG, line) else SyncLog.w(TAG, line)
        return verdict
    }

    /** How many address keys of the account there are to check a calendar's passphrase with. */
    private fun passphraseCheckers(accountName: String): Int {
        val others = otherAccountNames(accountName)
        return goAddressKeyParts.keys.count { AccountKeyNames.owns(it, accountName, AccountKeyNames.Shape.ADDRESS_KEY, others) }
    }

    /**
     * An event's session key, as [recoverSessionKey] recovers it from the event's key packet (2.2.10, B-113).
     *
     * [algorithmId] is the OpenPGP cipher (9 = AES-256) a v3 key packet names. A v6 key packet (RFC 9580) names none: its
     * data packets are SEIPDv2, which carry their own. For such a key [aead] is true and [algorithmId] 0, and the bridge's
     * own handle is kept, because only that handle writes SEIPDv2 and wraps v6 key packets for it: rebuilt from [bytes]
     * it would write SEIPDv1, which the event's key packet cannot open. [bytes] is the raw key, what an invitation
     * carries as X-PM-SESSION-KEY.
     */
    class EventSessionKey internal constructor(
        val algorithmId: Int,
        val bytes: ByteArray,
        internal val aeadHandle: bridge.SessionKey?
    ) {
        val aead: Boolean get() = aeadHandle != null
    }

    /**
     * Recover the session key from an existing SharedKeyPacket (a PKESK packet).
     *
     * GopenPGP opens the PKESK with the account's ring, which holds the user, address and
     * calendar keys, and uses whichever key the packet names. A v6 key packet gives an AEAD key (2.2.10, B-113; see
     * [EventSessionKey]): before, asking it for its algorithm threw and the edit stayed dirty for good.
     *
     * @param keyPacketBytes Raw binary PKESK packet bytes (base64-decoded SharedKeyPacket)
     * @param accountName    Account whose key ring to use
     * @return the key, or null if no key in the ring opened the packet or its key cannot be written under
     */
    fun recoverSessionKey(keyPacketBytes: ByteArray, accountName: String): EventSessionKey? {
        val ring = goKeyRings[accountName]
        if (ring == null) {
            SyncLog.w(TAG, "recoverSessionKey: no key ring for $accountName")
            return null
        }
        val version = KeyPacketVersion.of(keyPacketBytes)
        val sessionKey = try {
            ring.decryptSessionKey(keyPacketBytes)
        } catch (e: Throwable) {
            SyncLog.w(TAG, "recoverSessionKey: no key in the ring opened the SharedKeyPacket for $accountName: ${e.message}")
            return null
        }
        return try {
            val keyBytes = sessionKey.bytes()
            if (version == 6) {
                if (!KeyPacketVersion.aeadKeyUsable(keyBytes.size)) {
                    SyncLog.w(TAG, "recoverSessionKey: the v6 key packet of $accountName holds a ${keyBytes.size}-byte key; " +
                        "only AES-256 data is written, so the event is not changed from this phone")
                    return null
                }
                SyncLog.d(TAG, "Session key recovered from a v6 key packet: AEAD (SEIPDv2), len=${keyBytes.size}")
                EventSessionKey(0, keyBytes, sessionKey)
            } else {
                // gomobile binds Go's int as Java long.
                val algorithmId = sessionKey.algorithmID().toInt()
                SyncLog.d(TAG, "Session key recovered: algo=$algorithmId, len=${keyBytes.size}")
                EventSessionKey(algorithmId, keyBytes, null)
            }
        } catch (e: Throwable) {
            SyncLog.w(TAG, "recoverSessionKey: the session key of a v${version ?: "?"} key packet of $accountName " +
                "could not be used: ${e.message}")
            null
        }
    }

    /**
     * Encrypt and SIGN plaintext using a session key, producing a raw binary SEIPD packet.
     * Used for mail sending — the body must be signed inside the encrypted message.
     *
     * Structure: SEIPD { Compressed { OnePassSig + LiteralData + Signature } }
     *
     * @param plaintext  The text to encrypt and sign
     * @param symAlg     Symmetric algorithm ID (9=AES-256)
     * @param sessionKey The raw session key bytes
     * @param accountName Account for signing key lookup
     * @param senderEmail Sender's email for signing key lookup
     * @return Raw binary SEIPD packet bytes (base64-encode before sending)
     */
    fun encryptAndSignWithSessionKey(
        plaintext: String,
        symAlg: Int,
        sessionKey: ByteArray,
        accountName: String,
        senderEmail: String
    ): ByteArray {
        val signingRing = addressSigningRing(accountName, senderEmail)

        val sk = bridge.Bridge.newSessionKeyFromBytes(sessionKey, symAlg.toLong())
        val dataPacket = bridge.Bridge.encryptDataWithSessionKeyAndSign(sk, plaintext, signingRing)
        SyncLog.d(TAG, "encryptAndSignWithSessionKey: produced ${dataPacket.size} byte signed data packet (algo=$symAlg)")
        return dataPacket
    }

    /**
     * Wrap an EXISTING session key for each recipient public key: one key packet each, in order. An
     * update gives the guests it adds the event's key this way, as Proton's clients do; the event
     * keeps its key and its key packet. An AEAD key gets v6 key packets, as its data needs (2.2.10, B-113).
     */
    fun wrapSessionKeyForRecipients(sessionKey: EventSessionKey, recipientArmoredPubKeys: List<String>): List<ByteArray> {
        val sk = bridgeSessionKey(sessionKey)
        return recipientArmoredPubKeys.map { armored -> bridge.Bridge.newPublicKeyRing(armored).encryptSessionKey(sk) }
    }

    /**
     * Encrypt plaintext under an existing session key, producing the raw binary data packet: SEIPDv1 for a key of a v3
     * key packet, SEIPDv2 for an AEAD one ([EventSessionKey], 2.2.10, B-113), the kind its key packet opens.
     *
     * The result is NOT armored and NOT base64. Base64-encode it before putting it in the API's
     * DataPacket field.
     *
     * @param plaintext  The iCal string to encrypt
     * @param sessionKey The event's session key ([recoverSessionKey])
     * @return Raw binary data packet bytes
     */
    fun encryptWithSessionKey(plaintext: String, sessionKey: EventSessionKey): ByteArray {
        val dataPacket = bridge.Bridge.encryptDataWithSessionKey(bridgeSessionKey(sessionKey), plaintext)
        SyncLog.d(TAG, "encryptWithSessionKey: produced ${dataPacket.size} byte data packet " +
            if (sessionKey.aead) "(AEAD)" else "(algo=${sessionKey.algorithmId})")
        return dataPacket
    }

    /** The bridge's session key for [sessionKey]: an AEAD key's own handle, else one rebuilt from its bytes and cipher. */
    private fun bridgeSessionKey(sessionKey: EventSessionKey): bridge.SessionKey =
        sessionKey.aeadHandle ?: bridge.Bridge.newSessionKeyFromBytes(sessionKey.bytes, sessionKey.algorithmId.toLong())

    /**
     * Encrypt a string with the user's public key.
     */
    fun encrypt(accountName: String, plaintext: String): String {
        val ring = goUserRings[accountName]
            ?: throw IllegalStateException("User key not unlocked for $accountName")
        return encryptPgpMessage(plaintext, ring)
    }

    /**
     * Encrypt and sign a string with the user's key pair.
     */
    fun encryptAndSign(accountName: String, plaintext: String): String {
        val ring = goUserRings[accountName]
            ?: throw IllegalStateException("User key not unlocked for $accountName")
        return encryptPgpMessage(plaintext, ring, ring)
    }

    /**
     * The ring the sender's own copies are encrypted to (2.2.10, B-113): the address's v6 primary key on a post-quantum
     * address ([goAddressEncryptionRings]), as Proton's web encrypts them, else the key it signs with. Before 2.2.10 both
     * were the key it signs with, the v4 one.
     */
    private fun ownCopyRing(accountName: String, senderEmail: String): bridge.KeyRing {
        val emailKey = "$accountName:${senderEmail.lowercase()}"
        return goAddressEncryptionRings[emailKey]
            ?: goAddressRings[emailKey]
            ?: goAddressRings[accountSlot(accountName)]
            ?: throw IllegalStateException("No address key for $senderEmail ($accountName)")
    }

    /** The ring [senderEmail] signs with: its v4 primary key (AddressSigningKeyChoice), whatever its own copies go to. */
    private fun addressSigningRing(accountName: String, senderEmail: String): bridge.KeyRing =
        goAddressRings["$accountName:${senderEmail.lowercase()}"]
            ?: goAddressRings[accountSlot(accountName)]
            ?: throw IllegalStateException("No address signing key for $senderEmail")

    /**
     * [encrypt] with the own-copy ring ([ownCopyRing]), and when that ring is not the signing one and refuses, with the
     * signing ring, as before 2.2.10 (B-113). A v6 key made minutes ago can be refused on a phone whose clock is behind
     * (go-crypto checks a key's creation time when it encrypts to it); an invitation must not fail for that, and the v4
     * key is as much the sender's own as the v6 one.
     */
    private fun <T> toOwnCopy(accountName: String, senderEmail: String, encrypt: (bridge.KeyRing) -> T): T {
        val ownCopy = ownCopyRing(accountName, senderEmail)
        return try {
            encrypt(ownCopy)
        } catch (e: Throwable) {
            val signer = addressSigningRing(accountName, senderEmail)
            if (signer === ownCopy) throw e
            SyncLog.w(TAG, "The own copy for $senderEmail of $accountName did not go to its v6 key (${e.message}); " +
                "encrypted to the key it signs with, as before 2.2.10")
            encrypt(signer)
        }
    }

    /**
     * One message to the sender's own copy and to each recipient, under one session key ([encryptForAddressAndRecipients]):
     * [senderKeyPacket] opens it for the sender, [recipientKeyPackets] for each recipient in the order given, and
     * [sessionKey] is the raw AES-256 key itself, what Proton is handed for outside guests ("aes256").
     */
    class SharedMessage(
        val senderKeyPacket: ByteArray,
        val recipientKeyPackets: List<ByteArray>,
        val dataPacket: ByteArray,
        val sessionKey: ByteArray
    )

    /**
     * Encrypt data to sender + multiple recipients (none is fine) in a single PGP message.
     * All PKESKs share the same session key, a fresh AES-256 one: v3 key packets and SEIPDv1, the shape Proton's own
     * clients send there, also to a post-quantum v6 key. The sender's key packet goes to [ownCopyRing] (2.2.10, B-113);
     * [signed] signs the data inside with the address's signing key, as Proton signs every message body.
     *
     * The key comes back with the message ([SharedMessage.sessionKey]), so nothing has to open the sender's key packet
     * again to learn it: before 2.2.10 the invitation did that, and named its cipher "aes256" without knowing it.
     */
    fun encryptForAddressAndRecipients(
        accountName: String,
        senderEmail: String,
        plaintext: String,
        recipientArmoredPubKeys: List<String>,
        signed: Boolean = false
    ): SharedMessage {
        // One session key, wrapped once per party. Recipient order is preserved because the
        // callers pair each PKESK back up with the attendee it belongs to.
        val sessionKey = bridge.Bridge.generateSessionKey()
        val seipd = if (signed) {
            bridge.Bridge.encryptDataWithSessionKeyAndSign(sessionKey, plaintext, addressSigningRing(accountName, senderEmail))
        } else {
            bridge.Bridge.encryptDataWithSessionKey(sessionKey, plaintext)
        }
        val senderPkesk = toOwnCopy(accountName, senderEmail) { it.encryptSessionKey(sessionKey) }
        val recipientPkesks = recipientArmoredPubKeys.map { armored ->
            bridge.Bridge.newPublicKeyRing(armored).encryptSessionKey(sessionKey)
        }

        SyncLog.d(TAG, "encryptForAddressAndRecipients: senderPKESK=${senderPkesk.size}b, ${recipientPkesks.size} recipientPKESKs, " +
            "SEIPD=${seipd.size}b${if (signed) " (signed)" else ""}")
        return SharedMessage(senderPkesk, recipientPkesks, seipd, sessionKey.bytes())
    }

    /**
     * Encrypt to a RECIPIENT's public key and sign with sender's address key.
     * Returns Pair(keyPacketBytes, dataPacketBytes) — split PGP message.
     * Used for internal Proton recipients in mail sending (Type=1).
     */
    fun encryptToRecipientAndSign(
        accountName: String,
        senderEmail: String,
        plaintext: String,
        recipientArmoredPubKey: String
    ): Pair<ByteArray, ByteArray> {
        val emailKey = "$accountName:${senderEmail.lowercase()}"
        val signingRing = goAddressRings[emailKey]
            ?: goAddressRings[accountSlot(accountName)]
            ?: throw IllegalStateException("No address key for $senderEmail")
        val recipientRing = bridge.Bridge.newPublicKeyRing(recipientArmoredPubKey)

        val message = recipientRing.encryptAndSign(plaintext, signingRing)
        val keyPacket = message.keyPacket()
        val dataPacket = message.dataPacket()
        if (keyPacket == null || keyPacket.isEmpty() || dataPacket == null || dataPacket.isEmpty()) {
            throw CryptoException("encryptToRecipientAndSign produced no key/data packet split")
        }
        SyncLog.d(TAG, "encryptToRecipientAndSign: PKESK=${keyPacket.size}b, SEIPD=${dataPacket.size}b")
        return Pair(keyPacket, dataPacket)
    }

    /**
     * Encrypt to the sender's own copy and sign: the invitation's draft, its Sent copy. Encrypted to [ownCopyRing] and
     * signed with the address's signing key, as Proton's web encrypts and signs a draft (2.2.10, B-113; before, both were
     * the signing key).
     */
    fun encryptAndSignForAddress(accountName: String, senderEmail: String, plaintext: String): String {
        val signer = addressSigningRing(accountName, senderEmail)
        SyncLog.d(TAG, "Encrypting and signing for address $senderEmail")
        return toOwnCopy(accountName, senderEmail) { recipient -> encryptPgpMessage(plaintext, recipient, signer) }
    }

    /**
     * Create a detached PGP signature using the default address key.
     * Prefer [sign] with an explicit addressEmail for calendar events on
     * multi-address accounts — Proton verifies signatures against the
     * calendar-owner address key, not the account default.
     */
    fun sign(accountName: String, data: String): String =
        signWithAddressKey(accountName, null, data)

    /**
     * Create a detached PGP signature using the address key for [addressEmail].
     * Falls back to the account-default address key, then to the user key, when
     * the per-email key isn't cached.
     */
    fun sign(accountName: String, addressEmail: String?, data: String): String =
        signWithAddressKey(accountName, addressEmail, data)

    fun signWithAddressKey(accountName: String, data: String): String =
        signWithAddressKey(accountName, null, data)

    fun signWithAddressKey(accountName: String, addressEmail: String?, data: String): String {
        val emailKey = addressEmail?.lowercase()?.let { "$accountName:$it" }
        val ring = (emailKey?.let { goAddressRings[it] }) ?: goAddressRings[accountSlot(accountName)]
        if (ring != null) {
            return createDetachedSignature(data, ring)
        }
        if (emailKey != null) {
            SyncLog.w(TAG, "signWithAddressKey: no address key cached for $emailKey, falling back to user key")
        }
        return signWithUserKey(accountName, data)
    }

    /**
     * Sign [data] exactly as given with the primary user key, which Proton uses for contacts (WebClients
     * useSaveVCardContact.tsx). ContactDecryptor.cardTexts decides what each card's signature covers.
     */
    fun signWithUserKey(accountName: String, data: String): String {
        val ring = goUserRings[accountName]
            ?: throw IllegalStateException("User key not unlocked for $accountName")
        return createDetachedSignature(data, ring)
    }

    /**
     * Encrypt a string with the SPECIFIC calendar's key (for uploading events).
     * Returns the armored PGP message.
     *
     * @param accountName The account name
     * @param calendarId  The Proton calendar ID being uploaded to. Required so we route to
     *                    the correct key on multi-calendar accounts.
     * @param plaintext   The plaintext to encrypt
     * @return Armored PGP message encrypted to that calendar's key
     */
    fun encryptWithCalendarKey(accountName: String, calendarId: String, plaintext: String): String {
        val ring = goCalendarRings["$accountName:cal:$calendarId"]
            ?: throw IllegalStateException("No calendar key ring for $accountName cal=$calendarId - ensure unlockCalendarKey was called for this calendar first")
        return encryptPgpMessage(plaintext, ring)
    }

    /**
     * Encrypt plaintext with the calendar key AND additional recipient public keys.
     * Returns Triple(calendarPKESK, List<recipientPKESK>, SEIPD) — all sharing the same session key.
     * Used for AddedProtonAttendees: each attendee gets an AddressKeyPacket that wraps
     * the shared event session key, enabling them to decrypt the SharedEventContent.
     */
    fun encryptWithCalendarKeyAndRecipients(
        accountName: String,
        calendarId: String,
        plaintext: String,
        recipientArmoredPubKeys: List<String>
    ): Triple<ByteArray, List<ByteArray>, ByteArray> {
        val calRing = goCalendarRings["$accountName:cal:$calendarId"]
            ?: throw IllegalStateException("No calendar key ring for $accountName cal=$calendarId - ensure unlockCalendarKey was called for this calendar first")

        // Generate the session key explicitly and wrap it once per party. This is what the format
        // actually is, so no packet splitting is needed: BouncyCastle could only encrypt to all
        // recipients at once and hand back one blob, which then had to be taken apart by walking
        // packet headers and computing tag/length boundaries to find each PKESK.
        val sessionKey = bridge.Bridge.generateSessionKey()
        val seipd = bridge.Bridge.encryptDataWithSessionKey(sessionKey, plaintext)
        val calPkesk = calRing.encryptSessionKey(sessionKey)
        val recipientPkesks = recipientArmoredPubKeys.map { armored ->
            bridge.Bridge.newPublicKeyRing(armored).encryptSessionKey(sessionKey)
        }

        SyncLog.d(TAG, "encryptWithCalendarKeyAndRecipients: calPKESK=${calPkesk.size}b, ${recipientPkesks.size} recipientPKESKs, SEIPD=${seipd.size}b")
        return Triple(calPkesk, recipientPkesks, seipd)
    }

    /**
     * The key of an event ([keyPacketBytes], a key packet any key of the account opens) wrapped to calendar [calendarId]'s key: the
     * SharedKeyPacket that takes an invitation over (2.2.11, CalendarSyncAdapter.takeOver). Null when the packet does not open, the
     * calendar has no key here, or the calendar's own key does not open the new packet to the very same key: sent, such a packet
     * would leave the event unreadable in every client.
     */
    fun wrapEventKeyForCalendar(accountName: String, calendarId: String, keyPacketBytes: ByteArray): ByteArray? {
        val sessionKey = recoverSessionKey(keyPacketBytes, accountName) ?: return null
        val calRing = goCalendarRings["$accountName:cal:$calendarId"] ?: run {
            SyncLog.w(TAG, "wrapEventKeyForCalendar: no key ring for $accountName cal=$calendarId")
            return null
        }
        return try {
            val packet = calRing.encryptSessionKey(bridgeSessionKey(sessionKey))
            val opened = calRing.decryptSessionKey(packet).bytes()
            if (!opened.contentEquals(sessionKey.bytes)) {
                SyncLog.e(TAG, "wrapEventKeyForCalendar: the new key packet does not open to the event's key; not used")
                return null
            }
            packet
        } catch (e: Throwable) {
            SyncLog.w(TAG, "wrapEventKeyForCalendar: the event's key could not be wrapped for cal=$calendarId: ${e.message}")
            null
        }
    }

    /**
     * Split an armored PGP message into its KeyPacket (PKESK) and DataPacket (SEIPD) parts.
     * Returns a Pair of (keyPacketBytes, dataPacketBytes).
     *
     * The PKESK packet(s) come first, then the SEIPD packet follows. GopenPGP parses the message
     * and finds the boundary.
     *
     * @throws CryptoException if the message does not hold both a key packet and a data packet
     */
    fun splitPgpMessage(armoredMessage: String): Pair<ByteArray, ByteArray> {
        // GopenPGP parses the packet stream and hands back the two halves Proton stores
        // separately. This replaced a hand-written packet walker that computed tag and length
        // boundaries itself to locate the SEIPD.
        val parsed = bridge.Bridge.parseArmoredMessage(armoredMessage)
        val keyPacket = parsed.keyPacket()
        val dataPacket = parsed.dataPacket()
        if (keyPacket == null || keyPacket.isEmpty() || dataPacket == null || dataPacket.isEmpty()) {
            throw CryptoException("Message did not split into a key packet and a data packet")
        }
        return Pair(keyPacket, dataPacket)
    }

    /**
     * Get all email addresses associated with an account (from address key rings).
     */
    fun getAddressEmails(accountName: String): Set<String> =
        goAddressEmails[accountName]?.toSet() ?: emptySet()

    /**
     * Drop every cached key for one account (sign-out).
     *
     * A sync of the account may still be running (removal runs on the main thread). The bridge wipes a ring an operation
     * is using only when that operation ends (2.2.10, B-113, KeyRing in native/gopenpgp-bridge/bridge.go), so the sync
     * never works with half-wiped keys; its next call on a closed ring fails with "key ring is closed". Every removal takes
     * the account's session away first: a re-unlock from stored credentials ([unlockUserKeyWithMailboxPassword], the one
     * call that makes an account ring) then finds none and unlocks nothing, or drops what it unlocked meanwhile
     * (SyncUtils.ensureKeysUnlocked, SignedInUnlock; 2.2.10, B-120 review).
     *
     * Only the account's own keys (2.2.10, [AccountKeyNames]): until then every key "<name>:..." went, so clearing "work"
     * (its removal, its rename, the accounts listener's sweep of a sign-in typed "work") also closed the address and
     * calendar rings of an account called "work:team", and clearing "work:cal" closed the calendar rings of "work". Each
     * part reads the names keys are held under ([otherAccountNames]) under the lock it is emptied with, which an install
     * of another account's ring there takes too, only while that account's ring is there.
     */
    fun clearKeyRing(accountName: String) {
        // The account ring first. Every other ring of the account is installed only while it is there, checked under the
        // lock each part below is emptied with (2.2.10, B-120 review F6, as the calendar rings were): an unlock finishing
        // concurrently either lands before its part is emptied and goes with it, or sees no account ring and discards
        // itself. Only the user key's unlock makes an account ring (addKeyToGoRing).
        goKeyRings.remove(accountName)?.close()
        synchronized(goUserRings) {
            goUserRings.remove(accountName)?.close()
            goUserRingKeys.remove(accountName)
        }
        synchronized(goCardCheckRings) {
            goCardCheckRings.remove(accountName)?.close()
            goKeysWithNewUserId.remove(accountName)
            val others = otherAccountNames(accountName)
            goCardCheckKeysAdded.removeAll { AccountKeyNames.owns(it, accountName, AccountKeyNames.Shape.MARK, others) }
        }
        // The account-level slot deliberately aliases one of the per-email rings, so collect by
        // identity and close each distinct ring exactly once rather than closing the same one twice.
        val addressRings = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<bridge.KeyRing, Boolean>())
        synchronized(goAddressRings) {
            val others = otherAccountNames(accountName)
            goAddressEmails.remove(accountName)
            goDecryptOnlyAddressKeys.remove(accountName)
            goAddressRings.keys.filter { AccountKeyNames.owns(it, accountName, AccountKeyNames.Shape.ACCOUNT_OR_ADDRESS, others) }
                .forEach { key -> goAddressRings.remove(key)?.let { addressRings.add(it) } }
            goAddressSigningRingsByKey.keys.filter { AccountKeyNames.owns(it, accountName, AccountKeyNames.Shape.ADDRESS_KEY, others) }
                .forEach { key -> goAddressSigningRingsByKey.remove(key)?.let { addressRings.add(it) } }
            goAddressKeyParts.keys.removeAll { AccountKeyNames.owns(it, accountName, AccountKeyNames.Shape.ADDRESS_KEY, others) }
            // Aliases of the rings above (2.2.10): collected into the same identity set, so each is closed once.
            goAddressEncryptionRings.keys.filter { AccountKeyNames.owns(it, accountName, AccountKeyNames.Shape.ADDRESS, others) }
                .forEach { key -> goAddressEncryptionRings.remove(key)?.let { addressRings.add(it) } }
            goAddressSigningRingsAdded.removeAll { AccountKeyNames.owns(it, accountName, AccountKeyNames.Shape.ADDRESS_KEY, others) }
        }
        addressRings.forEach { it.close() }
        // Under the lock unlockCalendarKey installs rings with, after the account ring is gone: an
        // unlock finishing concurrently either lands before this and is cleared, or sees no account
        // ring and discards itself.
        synchronized(goCalendarRings) {
            val others = otherAccountNames(accountName)
            goCalendarRings.keys.filter { AccountKeyNames.owns(it, accountName, AccountKeyNames.Shape.CALENDAR, others) }
                .forEach { goCalendarRings.remove(it)?.close() }
            refusedCalendarKeys.keys.removeAll { AccountKeyNames.owns(it, accountName, AccountKeyNames.Shape.CALENDAR, others) }
            readingCalendarKeys.keys.removeAll { AccountKeyNames.owns(it, accountName, AccountKeyNames.Shape.MARK, others) }
            calendarKeySelection.clearAccount(accountName, others)
        }
        addressKeysNotSigned.remove(accountName)
        goUnusableAddresses.remove(accountName)
        // A key added to the account ring meanwhile takes its own mark back (addKeyToGoRing).
        val others = otherAccountNames(accountName)
        goRingKeysAdded.removeAll { AccountKeyNames.owns(it, accountName, AccountKeyNames.Shape.MARK, others) }
        SyncLog.d(TAG, "Cleared key rings for $accountName")
    }

    /**
     * The names other than [accountName] keys are held under now ([accountNames]), read by each part of [clearKeyRing]
     * under its lock: another account's ring placed there was placed while that account's ring was there, so its name is
     * among them, unless that account is being cleared too.
     */
    private fun otherAccountNames(accountName: String): Set<String> = accountNames() - accountName

    /**
     * Drop every cached key for every account.
     */
    fun clearAll() {
        goKeyRings.values.forEach { it.close() }
        goUserRings.values.forEach { it.close() }
        goCardCheckRings.values.forEach { it.close() }
        // As in clearKeyRing: account-level and per-email slots alias, so close by identity.
        val addressRings = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<bridge.KeyRing, Boolean>())
        addressRings.addAll(goAddressRings.values)
        addressRings.addAll(goAddressSigningRingsByKey.values)
        addressRings.addAll(goAddressEncryptionRings.values)
        addressRings.forEach { it.close() }
        goCalendarRings.values.forEach { it.close() }
        goKeyRings.clear(); goUserRings.clear(); goUserRingKeys.clear(); goAddressRings.clear(); goCalendarRings.clear()
        goAddressEmails.clear(); calendarKeySelection.clear(); goRingKeysAdded.clear()
        goAddressSigningRingsAdded.clear()
        goAddressSigningRingsByKey.clear()
        goAddressEncryptionRings.clear()
        goCardCheckRings.clear(); goCardCheckKeysAdded.clear()
        goKeysWithNewUserId.clear(); addressKeysNotSigned.clear(); goDecryptOnlyAddressKeys.clear()
        goAddressKeyParts.clear(); goUnusableAddresses.clear(); refusedCalendarKeys.clear(); readingCalendarKeys.clear()
        SyncLog.d(TAG, "Cleared all key rings")
    }

    // ---- Internal helpers ----

    /**
     * Derive the key password (mailbox password) from the user's password and key salt.
     *
     * IMPORTANT: This is different from SRP password hashing!
     * - No "proton" suffix on the salt
     * - Result is last 31 chars of bcrypt output (hash.slice(29))
     *
     * As Proton's own clients derive it:
     *   bcrypt(password, $2a$10$ + bcryptBase64(rawSalt, 16)) -> take last 31 chars
     */
    private fun deriveMailboxPassword(password: ByteArray, keySalt: ByteArray): CharArray {
        // Encode raw salt bytes to bcrypt's custom base64 (no "proton" suffix!)
        val encodedSalt = SrpCrypto.bcryptBase64Encode(keySalt.copyOf(16))
            .let { if (it.length > 22) it.substring(0, 22) else it }

        val rawSalt = SrpCrypto.bcryptBase64Decode(encodedSalt).copyOf(16)
        val hashResult = SrpCrypto.PROTON_BCRYPT // a password over 72 bytes counts by its first 72, as at Proton
            .hash(10, rawSalt, password)

        // Key password is last 31 chars: skip "$2a$10$" (7) + salt (22) = 29
        val hashStr = String(hashResult, Charsets.UTF_8)
        return hashStr.substring(29).toCharArray()
    }

    /**
     * Encrypt to one recipient ring, optionally signing with another.
     *
     * GopenPGP picks the right encryption subkey out of each key in the recipient ring, which this
     * class used to do by hand. Pass a SINGLE-key ring unless several recipients are genuinely
     * intended: one key packet is emitted per key.
     */
    private fun encryptPgpMessage(
        plaintext: String,
        recipients: bridge.KeyRing,
        signingRing: bridge.KeyRing? = null
    ): String {
        val message = if (signingRing != null) {
            recipients.encryptAndSign(plaintext, signingRing)
        } else {
            recipients.encrypt(plaintext)
        }
        return message.armored()
    }

    /** Create an armored detached signature over text. */
    private fun createDetachedSignature(data: String, signingRing: bridge.KeyRing): String =
        signingRing.signDetachedArmored(data)

    /**
     * Create a detached PGP signature in BINARY format (not armored).
     * Used for attachment uploads where the server expects raw binary.
     */
    fun createBinaryDetachedSignature(
        data: ByteArray,
        accountName: String,
        senderEmail: String
    ): ByteArray = addressSigningRing(accountName, senderEmail).signDetachedRaw(data)

    companion object {
        private const val TAG = "KeyManager"
    }
}




/** Raised when an OpenPGP operation fails. Replaces BouncyCastle's PGPException. */
class CryptoException(message: String) : Exception(message)


