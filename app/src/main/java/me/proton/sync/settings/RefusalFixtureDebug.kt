package me.proton.sync.settings

import android.accounts.Account
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import androidx.preference.PreferenceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import me.proton.sync.SyncLog
import me.proton.sync.SyncPreferences
import me.proton.sync.api.RefusalFixture
import me.proton.sync.calendar.BulkDeletionGuard
import me.proton.sync.calendar.DeletionPassRefusals
import me.proton.sync.calendar.EventDeletionFailures
import me.proton.sync.calendar.EventUploadRefusals
import me.proton.sync.contacts.ContactDeletionFailures
import me.proton.sync.contacts.ContactEditRefusals
import me.proton.sync.contacts.ContactUploadRefusals
import me.proton.sync.db.SyncDatabase

/**
 * Debug builds' refusal fixture verb (tools/debug/sync-debug.sh refusal-fixture, through
 * SyncSettingsActivity.handleDebugCommand; B-030, 2.2.10): arms [RefusalFixture] for one event or one contact of the
 * account (its phone row, its Proton id, or every new one), shows what it is armed with and what the refusal paths have
 * counted for it, or ends it. Sends nothing to Proton and requests no sync: the syncs the test runs are the user's own
 * (sync, card-button). Logs ids and counts, never a title or a name.
 */
internal object RefusalFixtureDebug {
    private const val TAG = "DebugCommand"

    fun run(context: Context, db: SyncDatabase, account: Account, intent: Intent, scope: CoroutineScope) {
        val what = intent.getStringExtra("what")
        val target = intent.getStringExtra("target").orEmpty()
        val mode = intent.getStringExtra("mode")
        intent.removeExtra("what")
        intent.removeExtra("target")
        intent.removeExtra("mode")
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        when (what) {
            "off" -> {
                val was = RefusalFixture.disarm(prefs, account.name)
                SyncLog.i(
                    TAG,
                    "refusal_fixture off for '${account.name}': " +
                        (was?.let { "${it.kind.word} ${it.protonId} is answered by Proton again" } ?: "nothing was armed")
                )
            }
            "show" -> scope.launch(Dispatchers.IO) {
                try {
                    show(context, db, account.name, prefs)
                } catch (e: Exception) {
                    SyncLog.w(TAG, "refusal_fixture show failed: ${e.javaClass.simpleName}")
                }
            }
            "event", "contact" -> scope.launch(Dispatchers.IO) {
                try {
                    arm(db, account.name, prefs, what, target, mode)
                } catch (e: Exception) {
                    SyncLog.w(TAG, "refusal_fixture failed: ${e.javaClass.simpleName}")
                }
            }
            else -> SyncLog.w(TAG, "refusal_fixture ignored: give event or contact with a target, show or off, not '$what'")
        }
    }

    private suspend fun arm(db: SyncDatabase, accountName: String, prefs: SharedPreferences, what: String, text: String, modeWord: String?) {
        val kind = if (what == "event") RefusalFixture.Kind.EVENT else RefusalFixture.Kind.CONTACT
        val mode = RefusalFixture.Mode.entries.firstOrNull { it.word == (modeWord ?: "refuse") }
        if (mode == null || !RefusalFixture.applies(kind, mode)) {
            SyncLog.w(TAG, "refusal_fixture ignored: a ${kind.word} is answered refuse or reject" +
                (if (kind == RefusalFixture.Kind.EVENT) " or readonly" else "") + ", or its answer is lost")
            return
        }
        val protonId = when {
            text == RefusalFixture.NEW -> RefusalFixture.NEW
            text.startsWith("proton:") -> text.removePrefix("proton:")
            else -> text.toLongOrNull()?.let { row ->
                if (kind == RefusalFixture.Kind.EVENT) db.calendarEventSyncDao().getByAndroidId(accountName, row)?.protonEventId
                else db.contactSyncDao().getByAndroidId(accountName, row)?.protonContactId
            }
        }
        if (protonId == null || !RefusalFixture.validId(protonId)) {
            SyncLog.w(
                TAG,
                "refusal_fixture ignored: '$text' is no ${kind.word} of '$accountName' that Proton has (a phone row id with a " +
                    "mapping, proton:<id> or new)"
            )
            return
        }
        RefusalFixture.arm(prefs, accountName, RefusalFixture.Target(kind, protonId, mode))
        val answer = when (mode) {
            RefusalFixture.Mode.REFUSE -> "HTTP 422, Code 2001"
            RefusalFixture.Mode.REJECT -> "HTTP 200, its own Code 2001" +
                if (kind == RefusalFixture.Kind.CONTACT) " (an update: HTTP 422)" else ""
            RefusalFixture.Mode.READ_ONLY -> "HTTP 400, Code 2011"
            RefusalFixture.Mode.LOST -> null
        }
        val subject = if (protonId == RefusalFixture.NEW) "every new ${kind.word}" else "${kind.word} $protonId"
        if (answer == null) {
            SyncLog.i(
                TAG,
                "refusal_fixture armed for '$accountName': the upload and the deletion of $subject go to Proton, and their answers " +
                    "are lost on the phone (${mode.word}: a read timeout); every other request goes as usual. Off with: refusal-fixture <account> off"
            )
            return
        }
        SyncLog.i(
            TAG,
            "refusal_fixture armed for '$accountName': the upload and the deletion of $subject are answered " +
                "${mode.word} ($answer) on the phone; every other request goes to Proton. Off with: refusal-fixture <account> off"
        )
    }

    /** What is armed, and for an event or a contact by its id, the counts each refusal path keeps for it. */
    private suspend fun show(context: Context, db: SyncDatabase, accountName: String, prefs: SharedPreferences) {
        val target = RefusalFixture.targetOf(accountName)
        if (target == null) {
            SyncLog.i(TAG, "refusal_fixture show '$accountName': nothing armed")
            return
        }
        SyncLog.i(TAG, "refusal_fixture show '$accountName': ${target.kind.word} ${target.protonId} answered ${target.mode.word}")
        val id = target.protonId
        if (id == RefusalFixture.NEW) {
            if (target.kind == RefusalFixture.Kind.CONTACT) {
                val strikes = ContactUploadRefusals.parseStrikes(prefs.getString(SyncPreferences.contactCreateStrikesKey(accountName), null))
                SyncLog.i(TAG, "  new contacts refused so far: $strikes (row:refusals)")
            } else {
                // A new event has no Proton id before its upload: its refusals are counted by row (EventUploadRefusals, 2.2.10).
                SyncLog.i(
                    TAG,
                    "  event uploads refused so far: ${EventUploadRefusals.strikesOf(prefs, accountName)} (row:refusals); " +
                        "in the lasting notice: ${EventUploadRefusals.noticedIds(prefs, accountName).sorted()}"
                )
            }
            return
        }
        if (target.kind == RefusalFixture.Kind.EVENT) {
            val row = db.calendarEventSyncDao().getByProtonId(accountName, id)?.androidEventId
            val tombstone = row?.let {
                ContactUploadRefusals.parseStrikes(prefs.getString(SyncPreferences.eventDeleteStrikesKey(accountName), null))[it]
            } ?: 0
            val (passRefusals, passRejections) = DeletionPassRefusals.countsOf(prefs, accountName, id)
            val question = when (id) {
                in BulkDeletionGuard.confirmedIds(context, accountName) -> "confirmed"
                in BulkDeletionGuard.heldIds(context, accountName) -> "held"
                else -> "no"
            }
            SyncLog.i(
                TAG,
                "  event $id: mapped row ${row ?: "none (given up, or not on the phone)"}; deleted on the phone: refusals $tombstone, " +
                    "rejections ${row?.let { prefs.getInt("delete_reject_count_$it", 0) } ?: 0}, " +
                    "in the lasting notice ${row != null && row in EventDeletionFailures.noticedIds(prefs, accountName)}; " +
                    "deletion pass: refusals $passRefusals, rejections $passRejections, bulk question $question; " +
                    "upload rejections ${row?.let { prefs.getInt("upload_reject_count_$it", 0) } ?: 0}; " +
                    "upload refusals ${row?.let { EventUploadRefusals.strikesOf(prefs, accountName)[it] } ?: 0}, in their lasting notice " +
                    "${row != null && row in EventUploadRefusals.noticedIds(prefs, accountName)}"
            )
        } else {
            val row = db.contactSyncDao().getByProtonId(accountName, id)?.androidRawContactId
            val refusals = row?.let {
                ContactUploadRefusals.parseStrikes(prefs.getString(SyncPreferences.contactDeleteStrikesKey(accountName), null))[it]
            } ?: 0
            SyncLog.i(
                TAG,
                "  contact $id: mapped row ${row ?: "none"}; deletion refusals $refusals, in the lasting notice " +
                    "${row != null && row in ContactDeletionFailures.noticedIds(prefs, accountName)}; " +
                    "edit refusals ${row?.let { ContactEditRefusals.strikesOf(prefs, accountName)[it] } ?: 0}, in their lasting notice " +
                    "${row != null && row in ContactEditRefusals.noticedIds(prefs, accountName)}"
            )
        }
    }
}
