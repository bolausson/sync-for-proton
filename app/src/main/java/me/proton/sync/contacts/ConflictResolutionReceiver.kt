package me.proton.sync.contacts

import android.accounts.AccountManager
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import me.proton.sync.ProtonSyncApp
import me.proton.sync.SyncLog
import me.proton.sync.recovery.DataRecovery
import androidx.preference.PreferenceManager

/**
 * Handles conflict resolution actions from notifications.
 * Stores the user's decision in SharedPreferences for the next sync to act on, while the account it is for exists
 * (2.2.10, ContactConflictPrompts).
 */
class ConflictResolutionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (DataRecovery.stops(context, "An answer about a contact changed on both sides")) return
        val protonContactId = intent.getStringExtra(EXTRA_CONTACT_ID) ?: return
        val accountName = intent.getStringExtra(EXTRA_ACCOUNT_NAME) ?: return
        val action = intent.getStringExtra(EXTRA_ACTION) ?: return
        val notificationId = intent.getIntExtra(EXTRA_NOTIFICATION_ID, 0)
        // The prompt's tag, which names its account (2.2.10, SH-1); none on a prompt 2.2.9 posted, which had no tag.
        val notificationTag = intent.getStringExtra(EXTRA_NOTIFICATION_TAG)

        if (ContactConflictPrompts.accountExists(context, accountName)) {
            SyncLog.i(TAG, "Conflict resolution for $protonContactId: $action")

            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            val key = decisionKey(accountName, protonContactId)

            when (action) {
                ACTION_USE_LOCAL -> prefs.edit().putString(key, keepMine(intent.getLongExtra(EXTRA_MODIFY_TIME, 0L))).apply()
                ACTION_USE_REMOTE -> prefs.edit().putString(key, useProtons(intent.getStringExtra(EXTRA_PHONE_COPY))).apply()
                ACTION_SKIP -> prefs.edit().putString(key, DECISION_SKIP).apply()
            }
        } else {
            // A prompt that outlived its account (2.2.10, SH-1): the account was removed, or renamed, after it was
            // posted. Stored, the answer would wait for an account signed in again under that name; through 2.2.9 "Use
            // Proton's" then dropped that contact's next edit on the phone. The prompt only goes.
            SyncLog.i(TAG, "Conflict resolution for $protonContactId not stored: its account no longer exists")
        }

        // Dismiss the notification: under its tag, or with none for a prompt 2.2.9 posted.
        val nm = context.getSystemService(NotificationManager::class.java)
        nm?.cancel(notificationTag, notificationId)
    }

    companion object {
        private const val TAG = "ConflictResolver"

        const val EXTRA_CONTACT_ID = "contact_id"
        const val EXTRA_ACCOUNT_NAME = "account_name"
        const val EXTRA_ACTION = "action"
        const val EXTRA_NOTIFICATION_ID = "notification_id"
        /** The prompt's notification tag (2.2.10, ContactConflictPrompts.tagOf). */
        const val EXTRA_NOTIFICATION_TAG = "notification_tag"
        /** Proton's modify time of the version the prompt asks about (2.2.10, [keepMine]). */
        const val EXTRA_MODIFY_TIME = "modify_time"
        /** What the phone's version the prompt asks about holds (PhoneCopy.digestOf; 2.2.10, [useProtons]). */
        const val EXTRA_PHONE_COPY = "phone_copy"

        const val ACTION_USE_LOCAL = "use_local"
        const val ACTION_USE_REMOTE = "use_remote"
        const val ACTION_SKIP = "skip"

        const val DECISION_LOCAL = "local"
        const val DECISION_REMOTE = "remote"
        const val DECISION_SKIP = "skip"

        /**
         * Where the answer about [protonContactId] of [accountName] is stored: the account's name, then the contact's
         * Proton id (SyncPreferences.ACCOUNT_THEN_ID_PREFIXES, which drops the answers of an account that is gone).
         */
        private fun decisionKey(accountName: String, protonContactId: String) = "conflict_${accountName}_${protonContactId}"

        /**
         * What "Keep mine" stores (2.2.10, R10-REV-8): the answer with [modifyTime], that of the version of Proton's the prompt
         * asked about. Without one, for a prompt that named none, it stands for whatever version comes, as through 2.2.9.
         */
        internal fun keepMine(modifyTime: Long): String = if (modifyTime > 0) "$DECISION_LOCAL:$modifyTime" else DECISION_LOCAL

        /**
         * What "Use Proton's" stores (2.2.10, R10B-REV-6): the answer with [phoneCopy], what the phone's version the prompt asked
         * about holds. Without it, for a prompt that carried none or a contact that could not be read, it stands for whatever
         * the phone holds, as through 2.2.9.
         */
        internal fun useProtons(phoneCopy: String?): String = if (phoneCopy != null) "$DECISION_REMOTE:$phoneCopy" else DECISION_REMOTE

        /**
         * What the [stored] answer says about a contact Proton lists with [modifyTime] now, and whose rows on the phone hold
         * [phoneCopy] now (null when they cannot be read; asked for a "Use Proton's" alone); null for none. "Keep mine" has the
         * phone's version replace Proton's, and since 2.2.10 it waits until Proton took it, which can be many syncs later
         * (ContactsSyncAdapter.routeHeader): it says nothing about a version Proton got meanwhile, which the user has not been
         * asked about. Nor does "Use Proton's", which drops the phone's version, say anything about an edit made on the phone
         * since, which can be minutes before the next sync applies the answer, or days on Manual only: through 2.2.9 that edit
         * went with the one asked about. "Skip" stands for any version. Pure.
         */
        internal fun answerAbout(stored: String?, modifyTime: Long, phoneCopy: () -> String? = { null }): String? = when {
            stored == null -> null
            stored.startsWith("$DECISION_LOCAL:") -> DECISION_LOCAL.takeIf { stored == keepMine(modifyTime) }
            stored.startsWith("$DECISION_REMOTE:") -> phoneCopy().let { now -> DECISION_REMOTE.takeIf { now == null || stored == useProtons(now) } }
            else -> stored
        }

        fun getDecision(context: Context, accountName: String, protonContactId: String): String? {
            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            return prefs.getString(decisionKey(accountName, protonContactId), null)
        }

        fun clearDecision(context: Context, accountName: String, protonContactId: String) {
            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            prefs.edit().remove(decisionKey(accountName, protonContactId)).apply()
        }

        /**
         * Drops the answers about [protonContactIds] of [accountName], in one write; how many there were (2.2.10, with
         * review finding SH-1). For contacts whose phone copies were just removed (ContactConflictPrompts.forgetRemovedCopies).
         */
        fun clearDecisions(prefs: SharedPreferences, accountName: String, protonContactIds: Collection<String>): Int =
            remove(prefs, protonContactIds.map { decisionKey(accountName, it) }.filter { prefs.contains(it) })

        /**
         * Drops the answers of [accountName] about every contact but [standing], in one write; how many there were (2.2.10,
         * ContactConflictPrompts.sweep). [accountNames]: this app's accounts on the phone ([answerKeys]).
         */
        internal fun clearDecisionsExcept(
            prefs: SharedPreferences,
            accountName: String,
            standing: Set<String>,
            accountNames: Collection<String>
        ): Int {
            val kept = standing.mapTo(HashSet()) { decisionKey(accountName, it) }
            return remove(prefs, answerKeys(prefs, accountName, accountNames, ::isAnswer).filter { it !in kept })
        }

        fun clearAllSkipDecisions(context: Context, accountName: String) {
            val names = AccountManager.get(context).getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE).map { it.name }
            val cleared = clearAllSkipDecisions(PreferenceManager.getDefaultSharedPreferences(context), accountName, names)
            if (cleared > 0) SyncLog.i(TAG, "Cleared $cleared skip decisions for $accountName")
        }

        /** The Skip answers of [accountName] go, in one write; how many there were. [accountNames]: see [answerKeys]. */
        internal fun clearAllSkipDecisions(prefs: SharedPreferences, accountName: String, accountNames: Collection<String> = emptyList()): Int =
            remove(prefs, answerKeys(prefs, accountName, accountNames) { it == DECISION_SKIP })

        /** Whether a stored [value] is an answer: one of the three, the first two with or without their version ([keepMine], [useProtons]). */
        private fun isAnswer(value: Any?): Boolean =
            value == DECISION_SKIP || value is String && value.substringBefore(':') in setOf(DECISION_LOCAL, DECISION_REMOTE)

        /**
         * The keys of the answers stored for [accountName] whose value is [wanted]. By the stored value, never getString
         * (2.2.10): the calendar's collision holds are string sets under conflict_held_<account> and
         * conflict_local_wins_<account>, which this prefix takes for answers of an account called "held" or "local", and
         * getString threw on them, out of the sync buttons' handler. Not the answers of another account of [accountNames]
         * (this app's accounts on the phone) whose name starts with this one's and an underscore (2.2.10, as
         * SyncPreferences.rangeKeysOf tells a calendar's keys apart): the prefix of an account called "work" also begins
         * every answer of one called "work_personal", whose Skip answers a manual sync of "work" cleared.
         */
        private fun answerKeys(
            prefs: SharedPreferences,
            accountName: String,
            accountNames: Collection<String>,
            wanted: (Any?) -> Boolean
        ): List<String> {
            val prefix = "conflict_${accountName}_"
            val others = accountNames.filter { it != accountName && it.startsWith(accountName + "_") }.map { decisionKey(it, "") }
            return prefs.all.entries
                .filter { (key, value) -> key.startsWith(prefix) && wanted(value) && others.none { key.startsWith(it) } }
                .map { it.key }
        }

        /** Removes [keys], in one write, none for none; how many there were. */
        private fun remove(prefs: SharedPreferences, keys: Collection<String>): Int {
            if (keys.isNotEmpty()) {
                val editor = prefs.edit()
                keys.forEach { editor.remove(it) }
                editor.apply()
            }
            return keys.size
        }
    }
}
