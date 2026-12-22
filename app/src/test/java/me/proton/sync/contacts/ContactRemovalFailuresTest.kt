package me.proton.sync.contacts

import me.proton.sync.NetworkCause
import me.proton.sync.R
import me.proton.sync.SyncNotificationHelper
import me.proton.sync.SyncPreferences
import me.proton.sync.backup.BackupSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * B-018 (2.2.10): a contact this phone could not remove although Proton no longer has it (deleted on Proton, or an
 * orphan nothing on Proton stands for). Through 2.2.9 a log line, tried again at every sync while every sync reported
 * success. Now its first three failures fail their run with a reason, the later ones are named by a lasting notice, as
 * the deletions Proton refuses are since 2.2.0 (ContactDeletionFailures). Made-up accounts and ids only.
 */
class ContactRemovalFailuresTest {

    private val account = "removal-a@example.test"

    private val adapter: String by lazy {
        File("src/main/java/me/proton/sync/contacts/ContactsSyncAdapter.kt").readText().replace("\r\n", "\n")
    }

    /** [text] without KDoc, block comment lines and line comments. */
    private fun code(text: String): String =
        text.lines()
            .filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
            .joinToString("\n") { it.substringBefore(" // ") }

    private fun squash(text: String): String = text.replace(Regex("\\s+"), " ")

    private fun body(signature: String, text: String = adapter): String {
        assertTrue("$signature not found", text.contains(signature))
        return text.substringAfter(signature).substringBefore("\n    }\n")
    }

    /** One sync in which [rawContactId] could not be removed: whether the run fails (reportRemovalFailed's steps). */
    private fun fail(prefs: FakePrefs, rawContactId: Long): Boolean =
        ContactRemovalFailures.failsRun(ContactRemovalFailures.recordFailure(prefs, account, rawContactId))

    /** The end of a sync, as settleRemovalFailures runs it: [failedNow] kept, and the notice's verdict. */
    private fun settle(prefs: FakePrefs, failedNow: Set<Long>, shown: Boolean): ContactDeletionFailures.Notice {
        ContactRemovalFailures.retain(prefs, account) { it in failedNow }
        val now = ContactRemovalFailures.failedForGood(prefs, account)
        val verdict = ContactDeletionFailures.notice(ContactRemovalFailures.noticedIds(prefs, account), now) { shown }
        ContactRemovalFailures.rememberNoticed(prefs, account, now)
        return verdict
    }

    @Test
    fun `a removal that keeps failing fails its first three syncs only, and starts again once it went`() {
        val prefs = FakePrefs()
        assertEquals(3, ContactRemovalFailures.MAX_REPORTED_FAILURES)
        assertEquals(listOf(true, true, true) + List(7) { false }, List(10) { fail(prefs, 7) })
        // Each contact has its own count, and each account its own.
        assertTrue(fail(prefs, 8))
        assertEquals(1, ContactRemovalFailures.recordFailure(prefs, "removal-b@example.test", 7))
        // Removed at last (or no longer to be removed): forgotten, so a later failure is reported again.
        ContactRemovalFailures.retain(prefs, account) { it == 8L }
        assertTrue(fail(prefs, 7))
        assertFalse(ContactRemovalFailures.failsRun(0))
    }

    @Test
    fun `the lasting notice comes at the third failure, follows the list, and goes once none is left`() {
        val prefs = FakePrefs()
        val post = ContactDeletionFailures.Notice.POST
        val keep = ContactDeletionFailures.Notice.KEEP
        val cancel = ContactDeletionFailures.Notice.CANCEL
        val verdicts = List(5) { fail(prefs, 7); settle(prefs, setOf(7L), shown = it >= 3) }
        assertEquals(listOf(cancel, cancel, post, keep, keep), verdicts)
        assertEquals(setOf(7L), ContactRemovalFailures.noticedIds(prefs, account))
        // A second contact joins at its third failure: posted again, naming both.
        repeat(2) { fail(prefs, 8); fail(prefs, 7); settle(prefs, setOf(7L, 8L), shown = true) }
        fail(prefs, 8); fail(prefs, 7)
        assertEquals(post, settle(prefs, setOf(7L, 8L), shown = false))
        assertEquals(setOf(7L, 8L), ContactRemovalFailures.failedForGood(prefs, account))
        // 7 was removed this sync: forgotten; the notice, still up, is brought up to date.
        fail(prefs, 8)
        assertEquals(post, settle(prefs, setOf(8L), shown = true))
        assertEquals(setOf(8L), ContactRemovalFailures.noticedIds(prefs, account))
        // Nothing failed any more: withdrawn, and nothing is kept.
        assertEquals(cancel, settle(prefs, emptySet(), shown = true))
        assertFalse(prefs.contains(SyncPreferences.contactRemoveStrikesKey(account)))
        assertFalse(prefs.contains(SyncPreferences.contactRemoveNoticedKey(account)))
        ContactRemovalFailures.rememberNoticed(prefs, account, setOf(4L))
        ContactRemovalFailures.forgetNoticed(prefs, account)
        assertFalse(prefs.contains(SyncPreferences.contactRemoveNoticedKey(account)))
    }

    @Test
    fun `the reason names no contact and shows as an unexpected error`() {
        assertEquals("Could not remove a contact from this phone that is no longer on Proton", ContactRemovalFailures.REASON)
        val shown = SyncNotificationHelper.friendlyMessageRes(
            NetworkCause.describe(ContactRemovalFailures.REASON, IllegalStateException("provider"))!!, retries = true
        )
        assertEquals(R.string.error_unexpected, shown)
    }

    @Test
    fun `the counts and the notice's list belong to their account and never travel`() {
        for (key in listOf(SyncPreferences.contactRemoveStrikesKey(account), SyncPreferences.contactRemoveNoticedKey(account))) {
            assertEquals(listOf(account), SyncPreferences.accountNamesOfKey(key))
            assertEquals(mapOf(key to account), SyncPreferences.keysOfRemovedAccounts(listOf(key), setOf("other@example.test")))
            assertEquals(emptyMap<String, String>(), SyncPreferences.keysOfRemovedAccounts(listOf(key), setOf(account)))
            assertEquals(key.replace(account, "renamed"), SyncPreferences.renamedAccountKey(key, account, "renamed"))
            // Raw contact ids of this phone: meaningless on another.
            assertFalse(key, BackupSettings.isExportable(key))
        }
        assertEquals("contact_remove_strikes_$account", SyncPreferences.contactRemoveStrikesKey(account))
        assertEquals("contact_remove_noticed_$account", SyncPreferences.contactRemoveNoticedKey(account))
    }

    @Test
    fun `the debug fault fails only the raw contacts it names`() {
        try {
            ContactRemovalFailures.debugFailing = setOf(5L)
            ContactRemovalFailures.failIfDebugFault(6L)
            assertTrue(runCatching { ContactRemovalFailures.failIfDebugFault(5L) }.exceptionOrNull() is IllegalStateException)
            ContactRemovalFailures.debugFailing = null
            ContactRemovalFailures.failIfDebugFault(5L)
        } finally {
            ContactRemovalFailures.debugFailing = null
        }
    }

    // ---- Where it is wired --------------------------------------------------------------------------------------------

    @Test
    fun `both removals go through the account's own rows, report a failure, and the sync settles them after the sweep`() {
        val remove = squash(code(body("private fun removeRawContact(")))
        assertTrue(remove, remove.contains("ContactRemovalFailures.failIfDebugFault(rawId)"))
        assertTrue(remove, remove.contains("SyncUtils.asCallerSyncAdapter(ContactsContract.RawContacts.CONTENT_URI, account)"))
        assertTrue(remove, remove.contains("ContactsContract.RawContacts.ACCOUNT_NAME} = ? AND"))
        assertTrue(remove, remove.contains("if (onlyClean) \" AND \${ContactsContract.RawContacts.DIRTY} = 0\""))
        assertFalse(remove, remove.contains("withAppendedId"))

        val server = squash(code(body("private suspend fun applyServerDeletions(")))
        assertTrue(server, server.contains(
            "val removed = removeRawContact(provider, account, rawId, onlyClean = false) " +
                "contactSyncDao.deleteByProtonId(parentAccountName, protonId) if (removed > 0) syncResult.stats.numDeletes++"
        ))
        assertTrue(server, server.contains(
            "reportRemovalFailed(parentAccountName, syncResult, rawId, e) removalFailures += rawId"
        ))
        val sweep = squash(code(body("private suspend fun sweepOrphanedLocalContacts(")))
        assertTrue(sweep, sweep.contains("if (removeRawContact(provider, account, id, onlyClean = true) > 0) syncResult.stats.numDeletes++"))
        assertTrue(sweep, sweep.contains("reportRemovalFailed(parentAccountName, syncResult, id, e) removalFailures += id"))
        assertFalse(sweep, sweep.contains("withAppendedId"))

        val report = squash(code(body("private fun reportRemovalFailed(")))
        assertTrue(report, report.contains(
            "if (ContactRemovalFailures.failsRun(failures)) { syncResult.stats.numIoExceptions++ " +
                "SyncUtils.recordSwallowedFailure(\"contacts\", parentAccountName, ContactRemovalFailures.REASON, cause) }"
        ))
        val perform = squash(code(body("private suspend fun performContactsSync(")))
        val swept = perform.indexOf("sweepOrphanedLocalContacts(account, parentAccountName, provider, syncResult, filterSession, removalFailures)")
        // Since 2.2.10 the server deletions run inside applyRemovals, with the filter removals after them.
        val removals = perform.indexOf(
            "applyRemovals(account, parentAccountName, provider, syncResult, serverContactIds, existingMappings, removalFailures, filterSession)"
        )
        assertTrue(perform, removals >= 0 && swept > removals)
        assertTrue(perform, perform.indexOf("settleRemovalFailures(parentAccountName, provider, removalFailures)") > swept)
        val both = squash(code(body("private suspend fun applyRemovals(")))
        val serverFirst = both.indexOf("applyServerDeletions(account, parentAccountName, provider, syncResult, serverContactIds, existingMappings, removalFailures)")
        assertTrue(both, serverFirst >= 0 && both.indexOf("applyFilterRemovals(account, parentAccountName, provider, filterSession, existingMappings, syncResult)") > serverFirst)
        // Plain functions: kept off the suspend functions that call them, for the ART limits.
        for (fn in listOf("removeRawContact(", "reportRemovalFailed(", "settleRemovalFailures(")) {
            assertFalse(fn, adapter.contains("suspend fun $fn"))
        }
    }

    @Test
    fun `the notice names the contacts as the refused-deletions notice does, and an account rename or removal takes it down`() {
        val settle = squash(code(body("private fun settleRemovalFailures(")))
        assertTrue(settle, settle.contains("SyncNotificationHelper.notifyContactRemovalsFailed( context, parentAccountName, now.sorted().map { displayNameOf(provider, it) } )"))
        assertTrue(settle, settle.indexOf("ContactRemovalFailures.rememberNoticed(") > settle.indexOf("notifyContactRemovalsFailed("))
        assertFalse(settle, settle.contains("SyncLog"))

        val helper = squash(code(File("src/main/java/me/proton/sync/SyncNotificationHelper.kt").readText()))
        val post = helper.substringAfter("fun notifyContactRemovalsFailed(").substringBefore("fun isContactRemovalsFailedShown(")
        assertTrue(post, post.contains("notificationKey = \"contacts_remove_failed_\$accountName\","))
        assertTrue(post, post.contains("title = context.getString(R.string.notification_contacts_remove_failed_title),"))
        assertTrue(post, post.contains("summary = context.getString(R.string.notification_contacts_remove_failed_summary, accountName),"))

        val app = squash(code(File("src/main/java/me/proton/sync/ProtonSyncApp.kt").readText()))
        val rename = app.substringAfter("fun renameParentAccount(").substringBefore("renameAccountInPrefs(oldParent.name, desired)")
        assertTrue(rename, rename.contains(
            "if (SyncNotificationHelper.isContactRemovalsFailedShown(this, oldParent.name)) { " +
                "SyncNotificationHelper.cancelContactRemovalsFailed(this, oldParent.name) " +
                "me.proton.sync.contacts.ContactRemovalFailures.forgetNoticed(prefsForHolds, oldParent.name) }"
        ))
        assertTrue(rename, rename.indexOf("ContactRemovalFailures.forgetNoticed(") < rename.indexOf("return try {"))
        val removal = app.substringAfter("private fun forgetRemovedAccounts(").substringBefore("private fun renameAccountInPrefs(")
        assertTrue(removal, removal.substringAfter("for (name in stale) {").contains("SyncNotificationHelper.cancelContactRemovalsFailed(this, name)"))
    }
}
