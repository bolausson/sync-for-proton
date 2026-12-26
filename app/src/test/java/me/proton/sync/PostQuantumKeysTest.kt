package me.proton.sync

import me.proton.sync.calendar.BlankEventRepair
import me.proton.sync.crypto.AddressSigningKeyChoice
import me.proton.sync.crypto.UserKeyChoice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The 2.2.9 fix for accounts that opted into Proton's post-quantum keys (B-061). Tested on a test account on
 * 2026-12-18: the opt-in adds a v6 user key (made the primary one) and a v6 key on every address (both address keys
 * primary, the v4 one Proton's "fallback"), moves the existing address keys' tokens to the new user key and leaves the
 * new address keys' tokens on the old one. A restarted app rebuilt its ring from the one user key stored at sign-in, so
 * one address key per address stopped opening: new and changed events arrived without their title and description and
 * the run reported success, and contacts encrypted to the other user key stopped decrypting. Made-up ids and addresses
 * only.
 */
class PostQuantumKeysTest {

    private companion object {
        const val ADDRESS = "someone@example.test"
        const val OTHER = "other@example.test"
        const val UTILS = "main/java/me/proton/sync/SyncUtils.kt"
        const val DECRYPTOR = "main/java/me/proton/sync/crypto/CalendarDecryptor.kt"
        const val ADAPTER = "main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt"
    }

    private fun source(path: String) = File("src/$path").readText().replace("\r\n", "\n")

    private fun key(id: String, email: String? = ADDRESS, active: Boolean = true, primary: Boolean = true, version: Int = 4) =
        AddressSigningKeyChoice.Candidate(id, email, active, primary, version)

    @Test
    fun `an address with a v4 and a v6 primary key signs with the v4 one whatever the order`() {
        // Proton's clients sign events and mail with the v4 primary key; before 2.2.9 the app took the last ring built.
        assertEquals(setOf("v4"), AddressSigningKeyChoice.preferred(listOf(key("v4"), key("v6", version = 6))))
        assertEquals(setOf("v4"), AddressSigningKeyChoice.preferred(listOf(key("v6", version = 6), key("v4"))))
    }

    @Test
    fun `an address whose only primary key is v6 signs with it, and inactive keys never sign`() {
        assertEquals(setOf("v6"), AddressSigningKeyChoice.preferred(listOf(key("old", primary = false), key("v6", version = 6))))
        assertEquals(setOf("v6"), AddressSigningKeyChoice.preferred(listOf(key("gone", active = false), key("v6", version = 6))))
        assertEquals(emptySet<String>(), AddressSigningKeyChoice.preferred(listOf(key("gone", active = false))))
    }

    @Test
    fun `every address gets its own signing key, its email read without case`() {
        val keys = listOf(
            key("a6", email = ADDRESS.uppercase(), version = 6), key("a4", email = ADDRESS),
            key("b4", email = OTHER), key("b6", email = OTHER, version = 6)
        )
        assertEquals(setOf("a4", "b4"), AddressSigningKeyChoice.preferred(keys))
    }

    @Test
    fun `contact cards are written with the first primary user key this app can read`() {
        fun user(id: String, primary: Boolean, readable: Boolean = true, active: Boolean = true) =
            UserKeyChoice.Candidate(id, active, primary, readable)
        // After the opt-in the v6 key is the only primary one, as on the test account, and what Proton's web writes with.
        assertEquals("v6", UserKeyChoice.forWrites(listOf(user("v6", true), user("v4", false))))
        assertEquals("v6", UserKeyChoice.forWrites(listOf(user("v4", false), user("v6", true))))
        // A primary key this app cannot read gives way to a readable one; no active key gives none.
        assertEquals("v4", UserKeyChoice.forWrites(listOf(user("odd", true, readable = false), user("v4", false))))
        assertEquals("v4", UserKeyChoice.forWrites(listOf(user("v4", false), user("v6", true, active = false))))
        assertNull(UserKeyChoice.forWrites(listOf(user("gone", true, active = false))))
    }

    @Test
    fun `the repair downloads again the synced rows without a title, edited ones included, and no others`() {
        fun row(title: String?, dirty: Boolean = false, deleted: Boolean = false) = BlankEventRepair.Row(title, dirty, deleted)
        assertTrue(BlankEventRepair.isBlank(row(null)))
        assertTrue(BlankEventRepair.isBlank(row("")))
        assertTrue(BlankEventRepair.isBlank(row("   ")))
        assertTrue(BlankEventRepair.isBlank(row(BlankEventRepair.PLACEHOLDER_TITLE)))
        assertFalse(BlankEventRepair.isBlank(row("Dentist")))
        // A blank row with an unsent edit is taken too: the download reaches it before the upload, and the collision guard
        // keeps the edit over Proton's titled copy or asks, instead of the edit's upload wiping Proton's title.
        assertTrue(BlankEventRepair.isBlank(row(null, dirty = true)))
        // A row being deleted is left to its deletion.
        assertFalse(BlankEventRepair.isBlank(row(null, deleted = true)))
        // And the listing's stored modify time is cleared with the rest, for calendars on the windowed listing. The stamp is
        // the repair's mark, which since 2.2.10 also holds such a row's upload until a download re-applied it (B-113).
        assertTrue(source(ADAPTER).contains("calendarEventSyncDao.upsert(m.copy(lastModified = RepairHold.RESET_STAMP, cachedModifyTime = null))"))
        assertEquals(0L, me.proton.sync.calendar.RepairHold.RESET_STAMP)
    }

    @Test
    fun `items that did not decrypt show their own message, never one of another cause`() {
        val reasons = listOf(DecryptionFailures.calendarReason("calPqcTest0123456789=="), DecryptionFailures.contactsReason())
        for (raw in reasons) {
            assertTrue(raw, DecryptionFailures.matches(raw))
            for (retries in listOf(true, false)) {
                assertEquals(raw, R.string.error_items_undecryptable, SyncNotificationHelper.friendlyMessageRes(raw, retries))
            }
        }
        // The calendar is named by the start of its id only, as the other calendar reasons do.
        assertTrue(DecryptionFailures.calendarReason("calPqcTest0123456789==").contains("'calPqcTe'"))
        assertFalse(DecryptionFailures.matches("HTTP 422 Unprocessable Entity"))
    }

    @Test
    fun `an item that did not decrypt fails the run only while a key of the account is missing`() {
        assertTrue(DecryptionFailures.reported(accountKeysIncomplete = true))
        // Every key loaded: encrypted to a key the account no longer has (a calendar to reactivate after a password reset
        // included), so skipped with a log line, instead of a notice signing in again cannot clear and a full download
        // on every run.
        assertFalse(DecryptionFailures.reported(accountKeysIncomplete = false))
        // A calendar without any keys (a subscribed one whose keys Proton did not give) keeps its unencrypted sync.
        assertTrue(source(DECRYPTOR).contains("if (undecrypted > 0 && calendarKeys.isNotEmpty()) {"))
    }

    @Test
    fun `on a post-quantum account the repair downloads every event again once, stale ones included`() {
        fun row(title: String?, dirty: Boolean = false, deleted: Boolean = false) = BlankEventRepair.Row(title, dirty, deleted)
        assertTrue(BlankEventRepair.takes(row("Dentist"), postQuantum = true))
        assertTrue(BlankEventRepair.takes(row("Dentist", dirty = true), postQuantum = true))
        assertFalse(BlankEventRepair.takes(row("Dentist", deleted = true), postQuantum = true))
        // Elsewhere only the blank ones.
        assertFalse(BlankEventRepair.takes(row("Dentist"), postQuantum = false))
        assertTrue(BlankEventRepair.takes(row(null), postQuantum = false))
        // And only after a sync with every key loaded.
        val repair = source(ADAPTER).substringAfter("private suspend fun runBlankEventRepair(").substringBefore("\n    }\n")
        assertTrue(repair.indexOf("if (SyncUtils.keysIncomplete(account.name)) {") in 0 until repair.indexOf("prefs.edit().putBoolean(key, true)"))
    }

    @Test
    fun `every unlock still opens the stored key itself, so a wrong mailbox password is refused with a warm ring too`() {
        val keys = source("main/java/me/proton/sync/crypto/KeyManager.kt")
        val unlock = keys.substringAfter("fun unlockUserKeyWithMailboxPassword(").substringBefore("\n    }\n")
        val check = unlock.indexOf("val opened = openedAsRead(SecretKeyLock.require(armoredPrivateKey, mayLeaveOut = false), String(mailboxPassword))")
        assertTrue("the passphrase check is gone", check >= 0)
        assertTrue("the check must come before anything is added", check < unlock.indexOf("addKeyToGoRing("))
        // The ring opened for the check is never closed while it serves as the write ring.
        assertTrue(unlock.contains("goUserRings[accountName] = opened"))
    }

    @Test
    fun `a restarted app reads every user key before it opens the address keys`() {
        val unlock = source(UTILS).substringAfter("private fun doEnsureKeysUnlocked(").substringBefore("\n    }\n")
        val users = unlock.indexOf("val users = loadAllUserKeys(account, mbPassword, keyManager, apiClient, tag)")
        val addresses = unlock.indexOf("apiClient.getAddresses(account.name)")
        assertTrue("loadAllUserKeys not called", users >= 0)
        assertTrue("user keys must be loaded before the address keys", users in 0 until addresses)
        // The freshness clock starts only when both were read.
        assertTrue(unlock.contains("if (addressKeysRefreshed && userKeysRefreshed) keysLoadedAt[account.name]"))
        // And whether a key is missing is recorded for the decrypt failures (DecryptionFailures.reported).
        assertTrue(unlock.contains("keysIncompleteByAccount[account.name] = !(userKeysComplete && addressKeysComplete)"))
    }

    @Test
    fun `an event missing an encrypted part is thrown, never handed back half and recorded as synced`() {
        val decrypt = source(DECRYPTOR).substringAfter("fun decryptEvent(").substringBefore("\n    }\n")
        assertTrue(decrypt.contains("if (undecrypted > 0 && calendarKeys.isNotEmpty()) {"))
        assertTrue(decrypt.contains("throw EventDecryptionIncomplete("))
        // The download counts it as a failure of the run instead of a silent skip, in a subscribed calendar too. Since
        // 2.2.10 the apply loop has one catch, whose handler tells this failure from the others (noteEventFailure).
        val adapter = source(ADAPTER)
        assertTrue(adapter.contains("} catch (e: Throwable) {\n" +
            "                // One handler, which tells the failures apart (noteEventFailure)"))
        assertTrue(adapter.contains("noteEventFailure(account, calInfo, calLogName, event, e, syncResult, ctx)\n            }\n        }"))
        assertTrue(adapter.contains(
            "            is me.proton.sync.crypto.EventDecryptionIncomplete -> noteUndecryptableEvent(account, calInfo, event.id, e, syncResult, ctx)\n"
        ))
        // One left unchanged for want of a key keeps the calendar's cursor unsaved, so the next sync tries it again (and,
        // since 2.2.10, defaults that could not be read or a reset event not fetched, retryCalendar: DefaultReminders and
        // RepairHold; and one whose write failed while that fails the run: B-017).
        assertTrue(adapter.contains(
            "val triesAgain = fetchHadFailures || applyCtx.retryUndecryptable.get() || applyCtx.retryCalendar.get() || applyCtx.retryFailed.get()\n"
        ))
        assertTrue(adapter.contains(
            "            triesAgain,\n            backfilledReminders"
        ))
        // And the decryptor is still the singleton it was: the exception class sits before its annotation.
        assertTrue(source(DECRYPTOR).contains("@Singleton\nclass CalendarDecryptor @Inject constructor("))
        assertTrue(adapter.contains("if (!isExternalCalendar || e is me.proton.sync.crypto.EventDecryptionIncomplete) throw e"))
    }
}
