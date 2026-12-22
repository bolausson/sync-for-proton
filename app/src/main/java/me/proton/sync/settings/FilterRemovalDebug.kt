package me.proton.sync.settings

import android.accounts.Account
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.provider.ContactsContract
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import me.proton.sync.RemoteDeletionGuard
import me.proton.sync.RemoteDeletionReceiver
import me.proton.sync.SyncLog
import me.proton.sync.SyncUtils
import me.proton.sync.contacts.filter.Combinator
import me.proton.sync.contacts.filter.Condition
import me.proton.sync.contacts.filter.ContactFilterStore
import me.proton.sync.contacts.filter.FilterRemovalAnswers
import me.proton.sync.contacts.filter.FilterRule
import me.proton.sync.contacts.filter.FilterTag
import me.proton.sync.contacts.filter.RuleAction
import me.proton.sync.contacts.filter.RuleDirection
import me.proton.sync.contacts.filter.RuleField
import me.proton.sync.contacts.filter.RuleOp
import me.proton.sync.db.SyncDatabase

/**
 * Debug builds' contact filter removal verbs (tools/debug/sync-debug.sh filter-removal and filter-fixture, through
 * SyncSettingsActivity.handleDebugCommand; B-107, B-049). [answer]: show, read-only and without the network, or the
 * question's answers through the handlers the notification and the Contact filters screen use. [fixture]: the probe
 * rule, a probe contact's row and mapping taken away as a Remote-to-Local resync does, or its recorded modify time set
 * to 0, for probe contacts only, or (2.2.10) their removal made to fail. Logs Proton ids, raw contact ids, flags and
 * counts, never a contact's name.
 */
internal object FilterRemovalDebug {
    private const val TAG = "DebugCommand"
    private const val TYPE = RemoteDeletionGuard.TYPE_CONTACTS_FILTER
    private const val PROBE_RULE_ID = "sfp-filter-probe"

    /** Made up, never a real contact's name: the probe contacts' display names start with it. */
    private const val PROBE_PREFIX = "SFP filter probe"

    fun answer(context: Context, db: SyncDatabase, accountName: String, ab: Account, intent: Intent, scope: CoroutineScope) {
        val mode = intent.getStringExtra("mode")
        val nosync = intent.getBooleanExtra("nosync", false)
        intent.removeExtra("mode")
        intent.removeExtra("nosync")
        when (mode) {
            "show" -> scope.launch(Dispatchers.IO) {
                try {
                    show(context, db, accountName, ab)
                } catch (e: Exception) {
                    SyncLog.w(TAG, "filter_removal show failed: ${e.message}")
                }
            }
            "delete" -> {
                val given = RemoteDeletionReceiver.answerDelete(context, accountName, TYPE, askForSync = !nosync)
                SyncLog.i(
                    TAG,
                    "filter_removal delete for '$accountName': " + when {
                        !given -> "nothing is waiting"
                        nosync -> "approved, no sync requested"
                        else -> "approved, contacts sync requested"
                    }
                )
            }
            "keep" -> SyncLog.i(
                TAG,
                "filter_removal keep for '$accountName': " +
                    if (RemoteDeletionReceiver.answerKeep(context, accountName, TYPE)) "kept" else "nothing is waiting"
            )
            "ask-again" -> scope.launch(Dispatchers.IO) {
                try {
                    val n = FilterRemovalAnswers.askAgain(context, db.contactSyncDao(), accountName, askForSync = !nosync)
                    SyncLog.i(TAG, "filter_removal ask-again for '$accountName': $n kept contact(s) to be asked about again")
                } catch (e: Exception) {
                    SyncLog.w(TAG, "filter_removal ask-again failed: ${e.javaClass.simpleName}")
                }
            }
            else -> SyncLog.w(TAG, "filter_removal ignored: mode must be show, delete, keep or ask-again, not '$mode'")
        }
    }

    private suspend fun show(context: Context, db: SyncDatabase, accountName: String, ab: Account) {
        val waiting = RemoteDeletionGuard.pendingIds(context, TYPE, accountName)
        val kept = RemoteDeletionGuard.keptIds(context, TYPE, accountName)
        val confirmed = RemoteDeletionGuard.confirmedIds(context, TYPE, accountName)
        val failures = me.proton.sync.contacts.filter.FilterRemovalFailures.counts(
            androidx.preference.PreferenceManager.getDefaultSharedPreferences(context), accountName
        )
        val mappings = db.contactSyncDao().getAllByAccount(accountName)
        val byId = mappings.associateBy { it.protonContactId }
        val byRow = mappings.mapNotNull { m -> m.androidRawContactId?.let { it to m } }.toMap()
        val rows = rowStates(context, ab)
        val excludedOff = mappings.count {
            it.androidRawContactId == null && FilterTag.verdictOf(it.syncTag) == RuleAction.EXCLUDE
        }
        // Since 2.2.10 Delete from phone confirms the waiting contacts (confirmed, until each is removed or given up at
        // its third failure); "Delete given before 2.2.10" is an answer to a question an older version asked.
        SyncLog.i(
            TAG,
            "filter_removal show '$accountName': waiting ${waiting.size}, confirmed ${confirmed.size}, Delete given " +
                "before 2.2.10 ${RemoteDeletionGuard.isApproved(context, TYPE, accountName)}, kept ${kept.size}, " +
                "excluded without a phone row $excludedOff, failed removals by raw contact $failures, removal fault " +
                "${me.proton.sync.contacts.ContactRemovalFailures.debugFailing ?: "off"}"
        )
        fun line(label: String, id: String) {
            val m = byId[id]
            val raw = m?.androidRawContactId
            val dirty = if (raw == null) "-" else rows[raw]?.dirty?.toString() ?: "gone"
            SyncLog.i(
                TAG,
                "  $label $id: row=${raw ?: "none"} dirty=$dirty verdict=${FilterTag.verdictOf(m?.syncTag) ?: "none"} " +
                    "modified=${m?.lastModified ?: "-"}"
            )
        }
        waiting.sorted().forEach { line("waiting", it) }
        confirmed.sorted().forEach { line("confirmed", it) }
        kept.sorted().forEach { line("kept", it) }
        for ((raw, state) in rows) {
            if (!state.probe) continue
            val m = byRow[raw]
            if (m == null) SyncLog.i(TAG, "  probe without a mapping: row=$raw dirty=${state.dirty}")
            else line("probe", m.protonContactId)
        }
        // Probes with no phone row: their mapping's recorded name says so (excluded ones never reach the phone).
        mappings.filter { it.androidRawContactId == null && it.serverFn?.startsWith(PROBE_PREFIX) == true }
            .forEach { line("probe off the phone", it.protonContactId) }
    }

    private class RowState(val dirty: Int, val probe: Boolean)

    /** Every raw contact of the address book [ab]: its DIRTY flag, and whether it is a probe (by the made-up prefix). */
    private fun rowStates(context: Context, ab: Account): Map<Long, RowState> {
        val out = HashMap<Long, RowState>()
        context.contentResolver.query(
            ContactsContract.RawContacts.CONTENT_URI,
            arrayOf(
                ContactsContract.RawContacts._ID,
                ContactsContract.RawContacts.DIRTY,
                ContactsContract.RawContacts.DISPLAY_NAME_PRIMARY
            ),
            "${ContactsContract.RawContacts.ACCOUNT_NAME} = ? AND ${ContactsContract.RawContacts.ACCOUNT_TYPE} = ?",
            arrayOf(ab.name, ab.type),
            null
        )?.use { c ->
            while (c.moveToNext()) {
                out[c.getLong(0)] = RowState(c.getInt(1), c.getString(2)?.startsWith(PROBE_PREFIX) == true)
            }
        }
        return out
    }

    private fun displayNameOf(context: Context, rawId: Long): String? =
        context.contentResolver.query(
            ContentUris.withAppendedId(ContactsContract.RawContacts.CONTENT_URI, rawId),
            arrayOf(ContactsContract.RawContacts.DISPLAY_NAME_PRIMARY), null, null, null
        )?.use { if (it.moveToFirst()) it.getString(0) else null }

    fun fixture(context: Context, db: SyncDatabase, accountName: String, ab: Account, intent: Intent, scope: CoroutineScope) {
        val mode = intent.getStringExtra("mode")
        val arg = intent.getStringExtra("arg").orEmpty()
        intent.removeExtra("mode")
        intent.removeExtra("arg")
        when (mode) {
            "probe-rule" -> {
                if (arg != "on" && arg != "off") {
                    SyncLog.w(TAG, "filter_fixture probe-rule ignored: on or off, not '$arg'")
                    return
                }
                val rules = ContactFilterStore.load(context, accountName)
                val others = rules.rules.filterNot { it.id == PROBE_RULE_ID }
                val wanted = if (arg == "on") listOf(probeRule()) + others else others
                if (wanted == rules.rules) {
                    SyncLog.i(TAG, "filter_fixture probe-rule $arg for '$accountName': nothing to change")
                    return
                }
                // As the rules screen stores an edit (ContactFilterRulesActivity.onStop): one revision up.
                ContactFilterStore.save(context, accountName, rules.copy(rules = wanted, revision = rules.revision + 1))
                SyncLog.i(
                    TAG,
                    "filter_fixture probe-rule $arg for '$accountName': rev ${rules.revision + 1}, " +
                        "${wanted.size} rule(s); no sync requested"
                )
            }
            "unmap", "rewind" -> scope.launch(Dispatchers.IO) {
                val dao = db.contactSyncDao()
                val m = dao.getByProtonId(accountName, arg)
                if (m == null) {
                    SyncLog.w(TAG, "filter_fixture $mode ignored: no mapping for '$arg'")
                    return@launch
                }
                // Probe contacts only: the phone row's name, or the name the last download recorded.
                val name = m.androidRawContactId?.let { displayNameOf(context, it) } ?: m.serverFn
                if (name?.startsWith(PROBE_PREFIX) != true) {
                    SyncLog.w(TAG, "filter_fixture $mode refused: '$arg' is not a probe contact")
                    return@launch
                }
                if (mode == "rewind") {
                    dao.upsert(m.copy(lastModified = 0L))
                    SyncLog.i(
                        TAG,
                        "filter_fixture rewind $arg: recorded modify time ${m.lastModified} -> 0, as if Proton's copy " +
                            "had moved; no sync requested"
                    )
                } else {
                    val raw = m.androidRawContactId
                    val deleted = raw?.let {
                        context.contentResolver.delete(
                            SyncUtils.asCallerSyncAdapter(
                                ContentUris.withAppendedId(ContactsContract.RawContacts.CONTENT_URI, it), ab
                            ),
                            null, null
                        )
                    } ?: 0
                    dao.deleteByProtonId(accountName, arg)
                    SyncLog.i(
                        TAG,
                        "filter_fixture unmap $arg: row ${raw ?: "none"} deleted ($deleted) and its mapping removed, " +
                            "as a Remote-to-Local resync does; no sync requested"
                    )
                }
            }
            // 2.2.10: removing the probe contacts fails as a provider error would, until off or the app's process ends
            // (ContactRemovalFailures.debugFailing, also read by the approved filter removals), for the device check of
            // a filter removal whose "Delete from phone" stays until its third failure.
            "removal-fault" -> removalFault(context, ab, arg)
            else -> SyncLog.w(TAG, "filter_fixture ignored: mode must be probe-rule, unmap, rewind or removal-fault, not '$mode'")
        }
    }

    /** filter_fixture removal-fault on|off: the probe contacts' raw contacts as they are now, or none. */
    private fun removalFault(context: Context, ab: Account, arg: String) {
        if (arg != "on" && arg != "off") {
            SyncLog.w(TAG, "filter_fixture removal-fault ignored: on or off, not '$arg'")
            return
        }
        val probes = if (arg == "on") rowStates(context, ab).filterValues { it.probe }.keys else emptySet()
        me.proton.sync.contacts.ContactRemovalFailures.debugFailing = if (arg == "on") probes else null
        SyncLog.i(TAG, "filter_fixture removal-fault $arg: ${if (arg == "on") "raw contacts $probes" else "off"}; no sync requested")
    }

    private fun probeRule() = FilterRule(
        id = PROBE_RULE_ID,
        name = PROBE_PREFIX,
        action = RuleAction.EXCLUDE,
        direction = RuleDirection.DOWNLOAD,
        match = Combinator.ALL,
        conditions = listOf(
            Condition(field = RuleField.DISPLAY_NAME, op = RuleOp.STARTS_WITH, values = listOf(PROBE_PREFIX))
        ),
    )
}
