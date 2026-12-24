package me.proton.sync.recovery

import me.proton.sync.FullResyncRecord
import me.proton.sync.RemoteDeletionGuard
import me.proton.sync.SyncPreferences
import me.proton.sync.contacts.FakePrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * "Sign in again" (recovery.StartOver, 2.2.10): what goes, what stays, and in which order. The accounts and all settings
 * stay, no deletion can reach Proton because of it, and nothing leaves the phone before the user signed in again.
 */
class StartOverTest {

    private val name = "bob"
    private val names = listOf("bob", "bob_work", "alice")

    /** Every per-account key's prefix that a start-over ends, and by what (StartOver.clear). */
    private val goes = mapOf(
        // droppedKeys: how far the syncs of the old database had come, and what pointed at its rows.
        "last_contacts_sync_" to "droppedKeys", "last_contacts_sync_failed_" to "droppedKeys",
        "last_calendar_sync_" to "droppedKeys", "last_calendar_sync_failed_" to "droppedKeys",
        "contact_name_reapply_owed_" to "droppedKeys", "calendar_trim_inflight_" to "droppedKeys",
        // DeletionPassRefusals.retain: deletions for Proton that failed.
        "event_delete_pass_strikes_" to "DeletionPassRefusals", "event_delete_pass_rejects_" to "DeletionPassRefusals",
        // BulkDeletionGuard.forget: deletions for Proton, held or confirmed.
        "bulk_del_pending_count_" to "BulkDeletionGuard", "bulk_del_pending_cals_" to "BulkDeletionGuard",
        "bulk_del_approved_" to "BulkDeletionGuard", "bulk_del_restore_" to "BulkDeletionGuard",
        "bulk_del_held_" to "BulkDeletionGuard", "bulk_del_confirmed_" to "BulkDeletionGuard",
        // RemoteDeletionGuard.forgetHolds of both contact types: questions about rows the first sync replaces, and the
        // failures counted for them.
        "contact_remove_strikes_" to "forgetHolds", "contact_remove_noticed_" to "forgetHolds",
        "contact_delete_strikes_" to "forgetHolds", "contact_delete_noticed_" to "forgetHolds",
        "contact_edit_strikes_" to "forgetHolds", "contact_edit_reasons_" to "forgetHolds", "contact_edit_noticed_" to "forgetHolds",
        "contact_edit_unanswered_" to "forgetHolds",
        "contact_download_too_large_" to "forgetHolds", "contacts_too_large_repost_" to "forgetHolds",
        "contact_filter_remove_strikes_" to "forgetHolds", "contact_read_noticed_" to "forgetHolds",
        "remote_del_count_contacts_" to "forgetHolds", "remote_del_pending_contacts_" to "forgetHolds",
        "remote_del_approved_contacts_" to "forgetHolds", "remote_del_confirmed_contacts_" to "forgetHolds",
        "remote_del_count_contacts_filter_" to "forgetHolds", "remote_del_pending_contacts_filter_" to "forgetHolds",
        "remote_del_approved_contacts_filter_" to "forgetHolds", "remote_del_confirmed_contacts_filter_" to "forgetHolds",
        // Written anew: the first syncs' marks and records, the pause and the sign-in the account asks for.
        "start_over_events_" to "new", "start_over_contacts_" to "new", "start_over_answered_" to "startOverAnsweredKey", "full_resync_contacts_" to "new", "full_resync_calendar_" to "new",
        "sync_paused_until_" to "new", "relogin_reason_" to "new", "relogin_posted_at_" to "new",
    )

    /** Every per-account key's prefix that stays, and why. */
    private val stays: Map<String, String> = listOf(
        "a setting" to listOf(
            "event_loop_interval_", "calendar_sync_mode_", "calendar_past_days_", "calendar_future_days_", "calendar_trim_past_",
            "contact_filter_rules_", "contact_filter_dirty_", "display_name_user_chosen_", "display_name_recovery_offered_",
            "fallback_contacts_enabled_", "fallback_contacts_interval_", "fallback_calendar_enabled_", "fallback_calendar_interval_",
            "include_external_calendars_", "invite_subject_include_title_", "notify_sync_in_progress_", "poll_attendee_status_",
            "send_calendar_invites_", "send_calendar_updates_", "send_calendar_cancellations_", "send_calendar_replies_", "contact_name_mode_",
            "contact_name_mode_reapply_", "notify_sync_failure_contacts_", "notify_sync_failure_calendar_", "primary_calendar_last_",
        ),
        "what the user chose to keep on the phone" to listOf(
            "remote_del_kept_contacts_", "remote_del_kept_calendar_", "remote_del_kept_contacts_filter_",
        ),
        "a row of the phone that exists nowhere else" to listOf(
            "contact_filter_kept_local_", "contact_create_strikes_", "contact_create_refused_", "contact_create_reasons_",
            "contacts_rejected_repost_", "new_event_holds_",
        ),
        "an event by its Proton id, which its row keeps, or by the row itself" to listOf(
            "conflict_held_", "conflict_local_wins_", "calendar_pending_cancels_", "calendar_pending_replies_", "calendar_unsure_emails_", "calendar_series_guests_", "calendar_restore_answers_", "calendar_coming_back_", "restore_awaited_series_",
            "remote_del_count_calendar_", "remote_del_pending_calendar_", "remote_del_approved_calendar_",
            "remote_del_confirmed_calendar_", "remote_del_rekeyed_calendar_", "event_delete_strikes_", "event_delete_noticed_",
            "event_download_strikes_", "event_download_noticed_", "event_remove_strikes_", "event_remove_noticed_",
            "event_upload_strikes_", "event_upload_reasons_", "event_upload_noticed_", "cancelled_edit_quiet_",
        ),
        "a pass done once, or what one found out about this phone" to listOf(
            "tz_retime_", "contact_date_rewrite_halted_", "contact_date_rewrite_late_", "filter_tel_uri_rejudged_", "blank_event_repair_",
            "contact_card_resign_scanned_", "contact_card_resign_owed_", "contact_card_resign_page_", "contact_card_resign_seen_", "contact_card_resign_stops_",
            "cancelled_edit_repair_", "contact_groups_given_back_", "dates_given_up_named_", "every_event_looked_at_", "event_key_packets_forgotten_", "refused_calendar_key_",
            "filter_address_rejudged_", "filter_company_rejudged_", "contact_local_refusals_retried_", "contact_storage_created_",
        ),
        "the last failure's text, until the next sync" to listOf(
            "last_sync_error_msg_contacts_", "last_sync_error_msg_calendar_", "verification_failed_contacts_",
            "verification_failed_calendar_", "verification_posted_at_",
        ),
        "a contact Proton cannot give, by its Proton id" to listOf("contact_read_strikes_"),
        "a debug build's fixture" to listOf(
            "debug_default_calendar_fixture_", "debug_calendar_settings_fixture_", "debug_own_rows_fixture_", "debug_email_fault_", "debug_refusal_fixture_",
        ),
    ).flatMap { (why, prefixes) -> prefixes.map { it to why } }.toMap()

    @Test
    fun `every key kept per account is said to go or to stay`() {
        val all = (SyncPreferences.ACCOUNT_SCOPED_PREFIXES + RemoteDeletionGuard.ACCOUNT_KEY_PREFIXES).toSet()
        assertEquals("new keys: say whether a start-over ends them", emptySet<String>(), all - goes.keys - stays.keys)
        assertEquals("no such key any more", emptySet<String>(), goes.keys + stays.keys - all)
        assertEquals(emptySet<String>(), goes.keys.intersect(stays.keys))
    }

    @Test
    fun `the dropped keys are the account's own and no others`() {
        // Every key there is, of each account, and the ones with a calendar's or a contact's id behind the name.
        val prefixes = SyncPreferences.ACCOUNT_SCOPED_PREFIXES + RemoteDeletionGuard.ACCOUNT_KEY_PREFIXES
        val keys = names.flatMap { n ->
            prefixes.map { it + n } + SyncPreferences.lastSyncRangeKey(n, "cal") + SyncPreferences.lastSweepDayKey(n, "cal") +
                SyncPreferences.fetchedWholeKey(n, "cal") + "conflict_${n}_contact" + "modelevent_recheck_chain_${n}_cal"
        }.toSet() + SyncPreferences.DEVICE_WIDE_KEYS
        for (n in names) {
            val expected = goes.filterValues { it == "droppedKeys" }.keys.map { it + n } + setOf(
                SyncPreferences.lastSyncRangeKey(n, "cal"), SyncPreferences.lastSweepDayKey(n, "cal"),
                SyncPreferences.fetchedWholeKey(n, "cal"), "conflict_${n}_contact", "modelevent_recheck_chain_${n}_cal",
            )
            assertEquals(n, expected.toSet(), StartOver.droppedKeys(keys, n, names))
        }
        assertEquals("nothing where nothing is", emptySet<String>(), StartOver.droppedKeys(setOf("contact_filter_rules_bob"), name, names))
    }

    @Test
    fun `a key with an id behind the name is the longest name's`() {
        val keys = setOf("last_sync_range_bob_work_cal", "conflict_bob_work_x", "conflict_held_bob", "conflict_bob_x", "last_contacts_sync_bob")
        assertEquals(setOf("conflict_bob_x"), SyncPreferences.idKeysOf(keys, "bob", names))
        assertEquals(setOf("last_sync_range_bob_work_cal", "conflict_bob_work_x"), SyncPreferences.idKeysOf(keys, "bob_work", names))
        // Without the other account they are bob's: a calendar called "work_cal".
        assertEquals(setOf("last_sync_range_bob_work_cal", "conflict_bob_work_x", "conflict_bob_x"), SyncPreferences.idKeysOf(keys, "bob", listOf("bob")))
        // Read as the ranges' own rule reads them.
        assertEquals(
            SyncPreferences.rangeKeysOf(keys, "bob_work", names).toSet(),
            SyncPreferences.idKeysOf(keys, "bob_work", names).filterTo(HashSet()) { it.startsWith("last_sync_range_") },
        )
    }

    @Test
    fun `the first syncs run as a Remote to Local re-sync, but one already opened to keep emails off stays`() {
        val prefs = FakePrefs()
        StartOver.openRecords(prefs, name)
        for (type in listOf(FullResyncRecord.TYPE_CONTACTS, FullResyncRecord.TYPE_CALENDAR)) {
            val record = FullResyncRecord.peek(prefs, name, type)!!
            assertTrue(type, record.remoteToLocal && record.readyAt != null && record.groups.isEmpty())
        }
        // Local to Remote: its events on the phone are stamped with its id, and go up without emails while it is open.
        fun open(age: Long): FullResyncRecord.Record {
            val at = System.currentTimeMillis() - age
            return FullResyncRecord.open(prefs, name, FullResyncRecord.TYPE_CALENDAR, SyncPreferences.FORCED_RESYNC_LOCAL_TO_REMOTE, at).record
        }
        val before = FullResyncRecord.peek(prefs, name, FullResyncRecord.TYPE_CONTACTS)!!
        val kept = open(age = 1000)
        StartOver.openRecords(prefs, name)
        assertEquals(kept, FullResyncRecord.peek(prefs, name, FullResyncRecord.TYPE_CALENDAR))
        assertNotEquals(before.id, FullResyncRecord.peek(prefs, name, FullResyncRecord.TYPE_CONTACTS)!!.id)
        // One whose time is up stamps nothing any more.
        open(age = FullResyncRecord.LIFETIME_MS + 1000)
        StartOver.openRecords(prefs, name)
        assertTrue(FullResyncRecord.peek(prefs, name, FullResyncRecord.TYPE_CALENDAR)!!.remoteToLocal)
        // The contacts' one sends no emails, so it keeps nothing back.
        FullResyncRecord.open(prefs, name, FullResyncRecord.TYPE_CONTACTS, SyncPreferences.FORCED_RESYNC_LOCAL_TO_REMOTE, System.currentTimeMillis())
        StartOver.openRecords(prefs, name)
        assertTrue(FullResyncRecord.peek(prefs, name, FullResyncRecord.TYPE_CONTACTS)!!.remoteToLocal)
        assertNull(FullResyncRecord.peek(prefs, "bob_work", FullResyncRecord.TYPE_CONTACTS))
    }

    private val source = File("src/main/java/me/proton/sync/recovery/StartOver.kt").readText().replace("\r\n", "\n")

    /** The body of the function [signature] opens, without comments, every run of white space as one space. */
    private fun body(signature: String): String {
        assertEquals(signature, 2, source.split(signature).size)
        return source.substringAfter(signature).substringBefore("\n    }\n")
            .replace(Regex("(?m)//.*$"), " ").replace(Regex("\\s+"), " ").trim()
    }

    private fun assertInOrder(text: String, vararg parts: String) {
        var at = 0
        for (part in parts) {
            val found = text.indexOf(part, at)
            assertTrue("$part after ${text.take(at).takeLast(60)}: $text", found >= 0)
            at = found + part.length
        }
    }

    @Test
    fun `it looks once more and asks the Keystore before anything goes, and the database goes last`() {
        val run = body("fun run(context: Context): DataRecovery.Reason? {")
        assertInOrder(
            run,
            // Only a lost key is started over from: neither a Keystore that may answer again nor an app that lacks a part.
            "when (val found = DataRecovery.look(context)) { null -> return opensAgain()",
            "DataRecovery.Reason.LOST -> Unit else -> return found }",
            // Accounts Android does not know of yet would keep sessions nothing opens, and get no marks.
            "check(DatabaseEncryption.accountsHere(context) != null)",
            // A Keystore that works again now may open what it did not a moment ago.
            "if (DatabaseEncryption.keystoreSeals(context)) { val now = DataRecovery.look(context) " +
                "if (now != DataRecovery.Reason.LOST) return now ?: opensAgain() } else { dropKeyThatFails(context) }",
            "for (account in accounts) clear(context, prefs, account, names)",
            "DatabaseEncryption.startOverForUser(context)",
            "DataRecovery.look(context)",
            // Whatever fails, the screen says what the user can do now, and the next press starts from the top.
            "} catch (e: Exception) {", "DataRecovery.Reason.NOT_ANSWERING.also { DataRecovery.enter(it) }",
        )
        // It asks for no sync and calls no API; no account and no row of the phone goes.
        val code = source.replace(Regex("(?s)/\\*.*?\\*/"), " ").replace(Regex("(?m)//.*$"), " ")
        for (never in listOf("requestSync", "contentResolver.delete", "contentResolver.update", "contentResolver.insert", "applyBatch", "removeAccount", "Retrofit", "revoke(", "endLeftovers", ".clear()")) {
            assertFalse(never, code.contains(never))
        }
        assertTrue(body("private fun opensAgain(): DataRecovery.Reason? {").endsWith("return null"))
        val drops = File("src/main/java").walkTopDown().filter { it.extension == "kt" && "SecureStorage.dropKey(" in it.readText() }.map { it.name }.toSet()
        assertEquals(setOf("StartOver.kt"), drops)
    }

    @Test
    fun `a Keystore that makes no key any more has a way out too, after a restart of the phone`() {
        // A fresh install works on such a phone (SecureStorage.encrypt keeps what it is given without the Keystore), so a
        // start-over does: not at once, as the Keystore may work again after a restart, which the screen asks for.
        val drop = body("private fun dropKeyThatFails(context: Context) {")
        assertInOrder(
            drop,
            "if (!DatabaseEncryption.failsForGood(context)) { DatabaseEncryption.noteFailure(context) throw IllegalStateException(",
            // Only a key that failed through a restart is given up, and one the Keystore does not let go of either is no matter.
            "try { SecureStorage.dropKey() } catch (e: Exception) {",
        )
        // The start-over without an account, which a start makes by itself, goes by the same rule (NewPhoneTest).
        assertTrue(File("src/main/java/me/proton/sync/db/DatabaseEncryption.kt").readText().contains("check(keystoreSeals(context) || failsForGood(context)) {"))
        val notes = File("src/main/java").walkTopDown().filter { it.extension == "kt" && "noteFailure(context)" in it.readText() }.map { it.name }.toSet()
        assertEquals(setOf("DatabaseEncryption.kt", "StartOver.kt"), notes)
    }

    @Test
    fun `each account's marks are on disk before what they are made from goes, and its session goes before the database`() {
        val clear = body("private fun clear(context: Context, prefs: SharedPreferences, account: Account, names: List<String>) {")
        assertInOrder(
            clear,
            "check( prefs.edit() .putString(SyncPreferences.startOverEventsKey(name), StartOverEvents.newMark(prefs, name, System.currentTimeMillis())) " +
                ".putBoolean(SyncPreferences.startOverContactsKey(name), true) .remove(SyncPreferences.startOverAnsweredKey(name)) .commit() )",
            "openRecords(prefs, name)",
            "RemoteDeletionGuard.forgetHolds(context, RemoteDeletionGuard.TYPE_CONTACTS, name)",
            "RemoteDeletionGuard.forgetHolds(context, RemoteDeletionGuard.TYPE_CONTACTS_FILTER, name)",
            "ContactConflictPrompts.cancelForAccount(context, name)",
            "BulkDeletionGuard.forget(context, name)",
            "SyncNotificationHelper.cancelBulkDeletionPrompt(context, name)",
            "DeletionPassRefusals.retain(prefs, name) { false }",
            "droppedKeys(prefs.all.keys, name, names).forEach { remove(it) } }.commit()",
            ".sessionManager().dropSession(account)",
            "PendingSessionEnds.remember(context, session)",
            "SyncUtils.pauseSyncAfterAuthFailure(context, name)",
            "ProtonSyncApp.notifyReLoginRequired(context, name, silent = true)",
        )
        // Not the calendar's holds, whose questions and answers name events by the ids their rows keep; not the kept sets.
        assertFalse(clear, clear.contains("TYPE_CALENDAR"))
        for (never in listOf("forgetAllHolds", "forgetAllKept", "EventConflictGuard", "NewEventHoldStore")) assertFalse(never, clear.contains(never))
    }

    @Test
    fun `a dropped session leaves nothing to send a request with, and the account`() {
        val sessions = File("src/main/java/me/proton/sync/account/AccountSessionManager.kt").readText().replace("\r\n", "\n")
        val drop = sessions.substringAfter("fun dropSession(account: Account): AccountSession = synchronized(writeLock) {").substringBefore("\n    }\n")
        // Every secret storeSession writes, but the password mode, which is none.
        val stored = Regex("setUserData\\(account, (KEY_\\w+), SecureStorage").findAll(sessions.substringAfter("fun storeSession(").substringBefore("\n    }\n"))
            .map { it.groupValues[1] }.toSet()
        assertEquals(setOf("KEY_REFRESH_TOKEN", "KEY_UID", "KEY_SALT", "KEY_ENC_PRIVATE_KEY", "KEY_MAILBOX_PASSWORD"), stored)
        for (key in stored) assertTrue(key, drop.substringAfter("for (key in listOf(").substringBefore("))").contains(key))
        assertTrue(drop, drop.contains("accountManager.setUserData(account, key, null)"))
        assertTrue(drop, drop.contains("accountManager.peekAuthToken(account, AUTH_TOKEN_TYPE)?.let { accountManager.invalidateAuthToken(account.type, it) }"))
        assertTrue(drop, drop.contains("sessions.remove(account.name)"))
        // The Proton name the sign-in finds the account by stays, and so does the account.
        for (never in listOf("proton_username", "alias", "removeAccount")) assertFalse(never, drop.contains(never))
        val callers = File("src/main/java").walkTopDown().filter { it.extension == "kt" && ".dropSession(" in it.readText() }.map { it.name }.toSet()
        assertEquals(setOf("StartOver.kt"), callers)
    }
}
