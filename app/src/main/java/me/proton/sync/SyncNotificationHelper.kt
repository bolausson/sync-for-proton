package me.proton.sync

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.preference.PreferenceManager
import me.proton.sync.calendar.BulkDeletionReceiver
import me.proton.sync.calendar.EventConflictReceiver
import me.proton.sync.crypto.KeyAttention
import me.proton.sync.settings.LogViewerActivity
import me.proton.sync.settings.SoftHyphens
import me.proton.sync.settings.SyncSettingsActivity
import me.proton.sync.R
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object SyncNotificationHelper {

    /**
     * Tag for lines recording what the user was actually TOLD.
     *
     * Registered in [SyncLogTags] so the informational line survives the default sync view; the
     * two "nothing was shown" cases are warnings, which pass from any tag regardless.
     */
    private const val TAG = "SyncNotify"

    private const val CHANNEL_ID = "sync_failures"
    internal const val CHANNEL_ID_PROGRESS = "sync_progress"
    internal const val CHANNEL_ID_ALERTS = "sync_alerts"
    internal const val CHANNEL_ID_BACKUP = "data_backup"

    /**
     * Tracks which sync types are currently active per account so the ongoing
     * notification body string ("Contacts" / "Calendar" / "Contacts and calendar")
     * stays accurate as the two adapters come and go independently. Sync adapters
     * can run on different threads concurrently, so the map is synchronized.
     */
    private val activeSyncTypes = HashMap<String, MutableSet<String>>()
    private val activeSyncLock = Any()

    /**
     * Latest "x/y" progress per (account, syncType). Adapters call [updateProgress]
     * every 50 processed items; the notification body and progress bar reflect the
     * most recently updated entry for the account. Cleared when [clearOngoing]
     * finishes that syncType.
     */
    private data class ProgressEntry(
        val syncType: String,
        val phase: String,    // "uploading" or "downloading" — picks the localized verb
        val current: Int,
        val total: Int
    )
    private val progressByAccount = HashMap<String, ProgressEntry>()

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm?.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.notification_channel_sync_failures),
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = context.getString(R.string.notification_channel_sync_description)
                    setShowBadge(false)
                }
                nm?.createNotificationChannel(channel)
            }
        }
    }

    private fun ensureProgressChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm?.getNotificationChannel(CHANNEL_ID_PROGRESS) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID_PROGRESS,
                    context.getString(R.string.notification_channel_sync_progress),
                    NotificationManager.IMPORTANCE_MIN
                ).apply {
                    description = context.getString(R.string.notification_channel_sync_progress_description)
                    setShowBadge(false)
                    setSound(null, null)
                    enableVibration(false)
                    enableLights(false)
                }
                nm?.createNotificationChannel(channel)
            }
        }
    }

    private fun notificationId(accountName: String, syncType: String): Int {
        return ("sync_fail_${accountName}_$syncType").hashCode()
    }

    /** Per-account ongoing-progress notification id (one per logical account, not per type). */
    private fun progressNotificationId(accountName: String): Int {
        return ("sync_progress_$accountName").hashCode()
    }

    fun notifyFailure(context: Context, accountName: String, syncType: String, errorMsg: String) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val prefKey = SyncPreferences.notifySyncFailureKey(syncType, accountName)
        if (!prefs.getBoolean(prefKey, true)) return

        ensureChannel(context)

        val nId = notificationId(accountName, syncType)
        val typeLabel = syncType.replaceFirstChar { it.uppercase() }
        val friendly = friendlyMessage(context, errorMsg, SyncScheduling.userSyncRetriesFor(context, accountName))
        val time = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date())

        // Tap notification → SyncSettingsActivity
        val settingsIntent = Intent(context, SyncSettingsActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val settingsPending = PendingIntent.getActivity(
            context, nId, settingsIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // "View Details" action → LogViewerActivity
        val logIntent = Intent(context, LogViewerActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        val logPending = PendingIntent.getActivity(
            context, nId + 1, logIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync_noanim)
            .setContentTitle(context.getString(R.string.notification_sync_failed_title, typeLabel))
            .setContentText(friendly)
            .setStyle(NotificationCompat.BigTextStyle()
                .bigText("$friendly\n$time, $accountName"))
            .setAutoCancel(true)
            .setSilent(true)
            .setContentIntent(settingsPending)
            .addAction(
                android.R.drawable.ic_menu_info_details,
                context.getString(R.string.notification_action_view_details),
                logPending
            )
            .build()

        val nm = context.getSystemService(NotificationManager::class.java)
        try {
            nm?.notify(nId, notification)
        } catch (e: SecurityException) {
            // Notification permission not granted — ignore silently
        }
    }

    fun clearFailure(context: Context, accountName: String, syncType: String) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm?.cancel(notificationId(accountName, syncType))
    }

    /** The lines of a rejected-events notice: the [new] ones, then those of the notice still [shown] (its text, a summary first). Pure. */
    internal fun rejectedLines(shown: String?, new: List<String>): String =
        (new + shown.orEmpty().lines().drop(1).filter { it.isNotBlank() }).distinct().joinToString("\n")

    /**
     * The notice about this run's events whose change did not go through as it was made, each with its reason: given up
     * after Proton refused it (three times, or for good), kept on this phone alone, or saved while the email about it was not
     * sent. Its heading is neutral, as only the first are refusals (2.2.15). Gated on the same per-account calendar
     * sync-failure preference as [notifyFailure].
     *
     * @param events (title, reason) per skipped event.
     * @return whether the user got to see it.
     */
    fun notifyEventsRejected(context: Context, accountName: String, events: List<Pair<String, String>>): Boolean {
        if (events.isEmpty()) return false
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        if (!prefs.getBoolean(SyncPreferences.notifySyncFailureKey("calendar", accountName), true)) {
            // Not a fault, but it is the difference between "we told them" and "they never knew".
            // A log that cannot tell those apart cannot answer the only question that matters when
            // somebody reports events quietly not syncing.
            SyncLog.w(
                TAG,
                "Gave up on " + events.size + " event(s) for " + accountName + ", but failure " +
                    "notifications are switched off for this account, so nothing was shown."
            )
            return false
        }
        ensureChannel(context)

        val nId = ("events_rejected_$accountName").hashCode()
        val summary = context.getString(R.string.notification_events_rejected_summary, accountName)
        // Each event is named once, so the lines of a notice still on screen stay in the one that takes its place (2.2.11, B-126).
        val shown = try {
            context.getSystemService(NotificationManager::class.java)?.activeNotifications?.firstOrNull { it.id == nId }
                ?.notification?.extras?.getCharSequence(NotificationCompat.EXTRA_BIG_TEXT)?.toString()
        } catch (e: Exception) {
            null
        }
        val lines = rejectedLines(shown, events.map { context.getString(R.string.notification_events_rejected_line, it.first, it.second) })

        val settingsIntent = Intent(context, SyncSettingsActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val settingsPending = PendingIntent.getActivity(
            context, nId, settingsIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val logIntent = Intent(context, LogViewerActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        val logPending = PendingIntent.getActivity(
            context, nId + 1, logIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(context.getString(R.string.notification_events_rejected_title))
            .setContentText(summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText("$summary\n$lines"))
            .setAutoCancel(true)
            .setSilent(true)
            .setContentIntent(settingsPending)
            .addAction(
                android.R.drawable.ic_menu_info_details,
                context.getString(R.string.notification_action_view_details),
                logPending
            )
            .build()

        // Counts only, deliberately. Event titles are event content, and the app promises in
        // public that a log may hold calendar NAMES but never the contents of events. The matching
        // "Proton refuses writes to calendar ..." line already carries the calendar and the local
        // event id, which is enough to correlate without quoting the user's data.
        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm == null) {
            SyncLog.w(
                TAG,
                "Gave up on " + events.size + " event(s) for " + accountName +
                    ", but this device returned no NotificationManager, so nothing was shown."
            )
            return false
        }
        try {
            nm.notify(nId, notification)
            SyncLog.i(
                TAG,
                "Told " + accountName + " about " + events.size + " event(s) Proton refused."
            )
            // Switched off in Android's settings, the app's notifications or this category alone, it goes nowhere and says nothing.
            return showsPrompts(context)
        } catch (e: SecurityException) {
            SyncLog.w(
                TAG,
                "Could not show the rejected-events notification for " + accountName +
                    "; notification permission is not granted, so nothing was shown.",
                e
            )
            return false
        }
    }

    /**
     * Contacts created on the phone that could not be saved to Proton: refused by Proton, failed to
     * prepare on the phone, or answered with nothing usable. Some are still being retried, some the app
     * gave up on after three attempts; none is deleted, and an edit retries a given-up one. Posted after
     * a sync in which something failed, listing every contact still stuck, and withdrawn once none is.
     * Silent, gated like [notifyFailure] on the per-account contacts failure preference. The names
     * appear in the notification only, never in the log.
     *
     * @param contacts (display name or null, reason) per contact still stuck.
     */
    fun notifyContactsRejected(context: Context, accountName: String, contacts: List<Pair<String?, String>>) =
        postContactList(
            context, accountName, contacts,
            notificationKey = "contacts_rejected_$accountName",
            title = context.getString(R.string.notification_contacts_rejected_title),
            summary = context.getString(R.string.notification_contacts_rejected_summary, accountName),
            what = "contact(s) that could not be saved to Proton",
        )

    /**
     * Contacts on Proton too large for this phone's contacts storage: not written, or kept at an older
     * version, and skipped until they change on Proton. Posted when a sync finds a new one, listing every
     * contact still held; withdrawn once none is. Same gating and privacy as [notifyContactsRejected].
     *
     * @param contacts (display name or null, what the phone has instead) per held contact.
     */
    fun notifyContactsTooLarge(context: Context, accountName: String, contacts: List<Pair<String?, String>>) =
        postContactList(
            context, accountName, contacts,
            notificationKey = "contacts_too_large_$accountName",
            title = context.getString(R.string.notification_contacts_too_large_title),
            summary = context.getString(R.string.notification_contacts_too_large_summary, accountName),
            what = "contact(s) too large for this phone",
        )

    /**
     * Contacts Proton answers with a server error at every sync (2.2.12; contacts.ContactReadFailures): the phone goes on
     * asking, but they fail no sync any more, so this notice tells of them until each comes down. Its texts are those of the
     * refused contacts, of a server error and of the contacts too large for the phone; the account is in the line above them.
     * There can be many: it names [UNREAD_NAMED] of them, those not on the phone first, and says how many more there are.
     *
     * @param contacts (display name or null, what the phone has of it) per contact.
     */
    internal fun notifyContactsUnread(
        context: Context, accountName: String, contacts: List<Pair<String?, me.proton.sync.contacts.ContactReadFailures.OnPhone>>
    ) = postContactList(
        context, accountName,
        contacts.take(UNREAD_NAMED).map { (name, onPhone) ->
            name to when (onPhone) {
                me.proton.sync.contacts.ContactReadFailures.OnPhone.MISSING -> context.getString(R.string.notification_contacts_too_large_missing)
                me.proton.sync.contacts.ContactReadFailures.OnPhone.OLDER -> context.getString(R.string.notification_contacts_too_large_outdated)
                me.proton.sync.contacts.ContactReadFailures.OnPhone.CURRENT -> null
            }
        },
        notificationKey = "contacts_unread_$accountName",
        title = context.getString(R.string.notification_contacts_rejected_title),
        summary = friendlyMessage(context, "HTTP 500", SyncScheduling.userSyncRetriesFor(context, accountName)),
        what = "contact(s) Proton cannot give",
        subText = accountName,
        more = (contacts.size - UNREAD_NAMED).coerceAtLeast(0),
    )

    /** How many contacts [notifyContactsUnread] names: about what an open notification shows. */
    private const val UNREAD_NAMED = 8

    /** Whether that notification is still on screen (not dismissed by the user). */
    fun isContactsUnreadShown(context: Context, accountName: String): Boolean = try {
        val id = ("contacts_unread_$accountName").hashCode()
        context.getSystemService(NotificationManager::class.java)?.activeNotifications?.any { it.id == id } == true
    } catch (e: Exception) {
        false
    }

    /** Withdraw it once no such contact is left. */
    fun cancelContactsUnread(context: Context, accountName: String) {
        context.getSystemService(NotificationManager::class.java)?.cancel(("contacts_unread_$accountName").hashCode())
    }

    /** Whether the too-large notification is still on screen (not dismissed by the user). */
    fun isContactsTooLargeShown(context: Context, accountName: String): Boolean = try {
        val id = ("contacts_too_large_$accountName").hashCode()
        context.getSystemService(NotificationManager::class.java)?.activeNotifications?.any { it.id == id } == true
    } catch (e: Exception) {
        false
    }

    /** Withdraw the too-large notification once no contact is held any more. */
    fun cancelContactsTooLarge(context: Context, accountName: String) {
        context.getSystemService(NotificationManager::class.java)?.cancel(("contacts_too_large_$accountName").hashCode())
    }

    /**
     * Contacts deleted on this phone whose deletion Proton refused three syncs or more (ContactDeletionFailures): they
     * still exist on Proton and on the user's other devices, and the deletion stays pending. Their refusals no longer
     * fail a sync, so this notice tells of them instead, until each deletion reaches Proton or is no longer pending:
     * posted when one joins, brought up to date while shown, withdrawn once none is left. Each contact is named as
     * [notifyContactsRejected] names it, with nothing else of it; the names appear in the notification only, never in the
     * log. Same gating.
     *
     * @param names the display name, or null, of each contact.
     */
    fun notifyContactDeletionsRefused(context: Context, accountName: String, names: List<String?>) =
        postContactList(
            context, accountName, names.map { it to null },
            notificationKey = "contacts_delete_refused_$accountName",
            title = context.getString(R.string.notification_contacts_delete_refused_title),
            summary = context.getString(R.string.notification_contacts_delete_refused_summary, accountName),
            what = "contact(s) whose deletion Proton refused",
        )

    /** Whether the refused-deletions notification is still on screen (not dismissed by the user). */
    fun isContactDeletionsRefusedShown(context: Context, accountName: String): Boolean = try {
        val id = ("contacts_delete_refused_$accountName").hashCode()
        context.getSystemService(NotificationManager::class.java)?.activeNotifications?.any { it.id == id } == true
    } catch (e: Exception) {
        false
    }

    /** Withdraw the refused-deletions notification once no such deletion is left. */
    fun cancelContactDeletionsRefused(context: Context, accountName: String) {
        context.getSystemService(NotificationManager::class.java)?.cancel(("contacts_delete_refused_$accountName").hashCode())
    }

    /**
     * Contacts this phone could not remove at three syncs or more although Proton no longer has them (B-018, 2.2.10;
     * contacts.ContactRemovalFailures): deleted on Proton, or left on the phone with nothing on Proton standing for them.
     * The phone keeps trying at every sync, but those failures no longer fail a sync, so this notice tells of them
     * instead: posted when one joins, brought up to date while shown, withdrawn once none is left. Each contact is named
     * as [notifyContactDeletionsRefused] names it; the names appear in the notification only, never in the log. Same
     * gating.
     *
     * @param names the display name, or null, of each contact.
     */
    fun notifyContactRemovalsFailed(context: Context, accountName: String, names: List<String?>) =
        postContactList(
            context, accountName, names.map { it to null },
            notificationKey = "contacts_remove_failed_$accountName",
            title = context.getString(R.string.notification_contacts_remove_failed_title),
            summary = context.getString(R.string.notification_contacts_remove_failed_summary, accountName),
            what = "contact(s) this phone could not remove",
        )

    /** Whether the failed-removals notification is still on screen (not dismissed by the user). */
    fun isContactRemovalsFailedShown(context: Context, accountName: String): Boolean = try {
        val id = ("contacts_remove_failed_$accountName").hashCode()
        context.getSystemService(NotificationManager::class.java)?.activeNotifications?.any { it.id == id } == true
    } catch (e: Exception) {
        false
    }

    /** Withdraw the failed-removals notification once no such contact is left. */
    fun cancelContactRemovalsFailed(context: Context, accountName: String) {
        context.getSystemService(NotificationManager::class.java)?.cancel(("contacts_remove_failed_$accountName").hashCode())
    }

    /**
     * Contacts changed on this phone whose change did not reach Proton at three syncs or more (2.2.10;
     * contacts.ContactEditRefusals): Proton refused it, or it could not be prepared. Proton and the user's other devices
     * still have the earlier version; the phone keeps the change and sends it again at every sync, but those failures no
     * longer fail a sync, so this notice tells of them instead: posted when one joins, brought up to date while shown,
     * withdrawn once none is left. Each contact is named as [notifyContactsRejected] names it, with Proton's own error
     * where it gave one; the names appear in the notification only, never in the log. Same gating.
     *
     * @param contacts (display name or null, the line's reason or null) per contact.
     */
    fun notifyContactEditsRefused(context: Context, accountName: String, contacts: List<Pair<String?, String?>>) =
        postContactList(
            context, accountName, contacts,
            notificationKey = "contacts_edit_refused_$accountName",
            title = context.getString(R.string.notification_contacts_edit_refused_title),
            summary = context.getString(R.string.notification_contacts_edit_refused_summary, accountName),
            what = "contact(s) whose changes could not be saved to Proton",
        )

    /** Whether the refused-edits notification is still on screen (not dismissed by the user). */
    fun isContactEditsRefusedShown(context: Context, accountName: String): Boolean = try {
        val id = ("contacts_edit_refused_$accountName").hashCode()
        context.getSystemService(NotificationManager::class.java)?.activeNotifications?.any { it.id == id } == true
    } catch (e: Exception) {
        false
    }

    /** Withdraw the refused-edits notification once no such contact is left. */
    fun cancelContactEditsRefused(context: Context, accountName: String) {
        context.getSystemService(NotificationManager::class.java)?.cancel(("contacts_edit_refused_$accountName").hashCode())
    }

    /**
     * One silent notification listing contacts by name, with a reason each where one is given (a null reason lists the
     * name alone), opening the settings and offering the log. Gated on the per-account contacts failure preference.
     * Logs counts only.
     */
    private fun postContactList(
        context: Context,
        accountName: String,
        contacts: List<Pair<String?, String?>>,
        notificationKey: String,
        title: String,
        summary: String,
        what: String,
        /** The account, where [summary] does not name it. */
        subText: String? = null,
        /** How many more there are than [contacts] lists. */
        more: Int = 0,
    ) {
        if (contacts.isEmpty()) return
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        if (!prefs.getBoolean(SyncPreferences.notifySyncFailureKey("contacts", accountName), true)) {
            SyncLog.w(
                TAG,
                "Found " + (contacts.size + more) + " " + what + " for " + accountName +
                    ", but failure notifications are switched off for this account, so nothing was shown."
            )
            return
        }
        ensureChannel(context)

        val nId = notificationKey.hashCode()
        val unnamed = context.getString(R.string.notification_contacts_rejected_unnamed)
        val lines = contacts.joinToString("\n") { (name, reason) ->
            val shownName = name?.takeIf { it.isNotBlank() } ?: unnamed
            if (reason == null) "\u2022 $shownName"
            else context.getString(R.string.notification_events_rejected_line, shownName, reason)
        } + if (more > 0) "\n" + Plurals.text(context, R.plurals.contact_filter_preview_and_more, more, more) else ""
        val settingsIntent = Intent(context, SyncSettingsActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val settingsPending = PendingIntent.getActivity(
            context, nId, settingsIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val logIntent = Intent(context, LogViewerActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        val logPending = PendingIntent.getActivity(
            context, nId + 1, logIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(title)
            .setContentText(summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText("$summary\n$lines"))
            .setSubText(subText)
            .setAutoCancel(true)
            .setSilent(true)
            .setContentIntent(settingsPending)
            .addAction(
                android.R.drawable.ic_menu_info_details,
                context.getString(R.string.notification_action_view_details),
                logPending
            )
            .build()
        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm == null) {
            SyncLog.w(TAG, "Found " + (contacts.size + more) + " " + what + " for " + accountName +
                ", but this device returned no NotificationManager, so nothing was shown.")
            return
        }
        try {
            nm.notify(nId, notification)
            SyncLog.i(TAG, "Told " + accountName + " about " + (contacts.size + more) + " " + what + ".")
        } catch (e: SecurityException) {
            SyncLog.w(TAG, "Could not show the notification about " + what + " for " + accountName +
                "; notification permission is not granted, so nothing was shown.", e)
        }
    }

    /** Withdraw the rejected-contacts notification once no contact is stuck any more. */
    fun cancelContactsRejected(context: Context, accountName: String) {
        context.getSystemService(NotificationManager::class.java)?.cancel(("contacts_rejected_$accountName").hashCode())
    }

    /** Whether the rejected-contacts notification is still on screen (not dismissed by the user), for an account rename. */
    fun isContactsRejectedShown(context: Context, accountName: String): Boolean = try {
        val id = ("contacts_rejected_$accountName").hashCode()
        context.getSystemService(NotificationManager::class.java)?.activeNotifications?.any { it.id == id } == true
    } catch (e: Exception) {
        false
    }

    /**
     * Events deleted on this phone whose deletion Proton refused three syncs or more (calendar.EventDeletionFailures):
     * they still exist on Proton and on the user's other devices, and the deletion stays pending, so the event does not
     * come back here either. Their refusals no longer fail a sync, so this notice tells of them instead, until each
     * deletion reaches Proton or is no longer pending: posted when one joins, brought up to date while shown, withdrawn
     * once none is left. Built like [notifyContactDeletionsRefused]; each event is named as [notifyEventsRejected] names
     * it (its title, or the "(no title)" text), with nothing else of it, and the titles appear in the notification only,
     * never in the log. Silent, gated on the per-account calendar failure preference like [notifyEventsRejected].
     *
     * @param titles the title each event is shown by.
     */
    fun notifyEventDeletionsRefused(context: Context, accountName: String, titles: List<String>) {
        if (titles.isEmpty()) return
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        if (!prefs.getBoolean(SyncPreferences.notifySyncFailureKey("calendar", accountName), true)) {
            SyncLog.w(
                TAG,
                "Found " + titles.size + " event(s) whose deletion Proton refused for " + accountName +
                    ", but failure notifications are switched off for this account, so nothing was shown."
            )
            return
        }
        ensureChannel(context)

        val nId = ("events_delete_refused_$accountName").hashCode()
        val summary = context.getString(R.string.notification_events_delete_refused_summary, accountName)
        val lines = titles.joinToString("\n") { "\u2022 $it" }
        val settingsIntent = Intent(context, SyncSettingsActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val settingsPending = PendingIntent.getActivity(
            context, nId, settingsIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val logIntent = Intent(context, LogViewerActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        val logPending = PendingIntent.getActivity(
            context, nId + 1, logIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(context.getString(R.string.notification_events_delete_refused_title))
            .setContentText(summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText("$summary\n$lines"))
            .setAutoCancel(true)
            .setSilent(true)
            .setContentIntent(settingsPending)
            .addAction(
                android.R.drawable.ic_menu_info_details,
                context.getString(R.string.notification_action_view_details),
                logPending
            )
            .build()
        // Counts only: event titles are event content, which the log never holds (see notifyEventsRejected).
        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm == null) {
            SyncLog.w(TAG, "Found " + titles.size + " event(s) whose deletion Proton refused for " + accountName +
                ", but this device returned no NotificationManager, so nothing was shown.")
            return
        }
        try {
            nm.notify(nId, notification)
            SyncLog.i(TAG, "Told " + accountName + " about " + titles.size + " event(s) whose deletion Proton refused.")
        } catch (e: SecurityException) {
            SyncLog.w(TAG, "Could not show the notification about event deletions Proton refused for " + accountName +
                "; notification permission is not granted, so nothing was shown.", e)
        }
    }

    /** Whether the refused event deletions notification is still on screen (not dismissed by the user). */
    fun isEventDeletionsRefusedShown(context: Context, accountName: String): Boolean = try {
        val id = ("events_delete_refused_$accountName").hashCode()
        context.getSystemService(NotificationManager::class.java)?.activeNotifications?.any { it.id == id } == true
    } catch (e: Exception) {
        false
    }

    /** Withdraw the refused event deletions notification once no such deletion is left. */
    fun cancelEventDeletionsRefused(context: Context, accountName: String) {
        context.getSystemService(NotificationManager::class.java)?.cancel(("events_delete_refused_$accountName").hashCode())
    }

    /**
     * Events this phone could not remove at three syncs or more although Proton no longer has them (2.2.10, B-018 for the
     * calendar; calendar.EventRemovalFailures): deleted on Proton, removed from the phone at once or confirmed with
     * "Delete from phone". The phone keeps trying, but those failures no longer fail a sync, so this notice tells of them
     * instead, until each is removed or no longer to be removed: posted when one joins, brought up to date while shown,
     * withdrawn once none is left. Built like [notifyEventDeletionsRefused]; each event is named by its title, or the
     * "(no title)" text, and the titles appear in the notification only, never in the log. Silent, gated on the
     * per-account calendar failure preference like [notifyEventsRejected].
     *
     * @param titles the title each event is shown by.
     */
    fun notifyEventRemovalsFailed(context: Context, accountName: String, titles: List<String>) {
        if (titles.isEmpty()) return
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        if (!prefs.getBoolean(SyncPreferences.notifySyncFailureKey("calendar", accountName), true)) {
            SyncLog.w(
                TAG,
                "Found " + titles.size + " event(s) this phone could not remove for " + accountName +
                    ", but failure notifications are switched off for this account, so nothing was shown."
            )
            return
        }
        ensureChannel(context)

        val nId = ("events_remove_failed_$accountName").hashCode()
        val summary = context.getString(R.string.notification_events_remove_failed_summary, accountName)
        val lines = titles.joinToString("\n") { "\u2022 $it" }
        val settingsIntent = Intent(context, SyncSettingsActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val settingsPending = PendingIntent.getActivity(
            context, nId, settingsIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val logIntent = Intent(context, LogViewerActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        val logPending = PendingIntent.getActivity(
            context, nId + 1, logIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(context.getString(R.string.notification_events_remove_failed_title))
            .setContentText(summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText("$summary\n$lines"))
            .setAutoCancel(true)
            .setSilent(true)
            .setContentIntent(settingsPending)
            .addAction(
                android.R.drawable.ic_menu_info_details,
                context.getString(R.string.notification_action_view_details),
                logPending
            )
            .build()
        // Counts only: event titles are event content, which the log never holds (see notifyEventsRejected).
        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm == null) {
            SyncLog.w(TAG, "Found " + titles.size + " event(s) this phone could not remove for " + accountName +
                ", but this device returned no NotificationManager, so nothing was shown.")
            return
        }
        try {
            nm.notify(nId, notification)
            SyncLog.i(TAG, "Told " + accountName + " about " + titles.size + " event(s) this phone could not remove.")
        } catch (e: SecurityException) {
            SyncLog.w(TAG, "Could not show the notification about events this phone could not remove for " + accountName +
                "; notification permission is not granted, so nothing was shown.", e)
        }
    }

    /** Whether the notification of events this phone could not remove is still on screen (not dismissed by the user). */
    fun isEventRemovalsFailedShown(context: Context, accountName: String): Boolean = try {
        val id = ("events_remove_failed_$accountName").hashCode()
        context.getSystemService(NotificationManager::class.java)?.activeNotifications?.any { it.id == id } == true
    } catch (e: Exception) {
        false
    }

    /** Withdraw the notification of events this phone could not remove once no such event is left. */
    fun cancelEventRemovalsFailed(context: Context, accountName: String) {
        context.getSystemService(NotificationManager::class.java)?.cancel(("events_remove_failed_$accountName").hashCode())
    }

    /**
     * Events created or changed on this phone whose upload did not reach Proton at three syncs or more (2.2.10;
     * calendar.EventUploadRefusals): Proton refused it, or it could not be prepared. Proton and the user's other devices
     * do not have the change; the phone keeps the event as it is and sends it again at every sync, but those failures no
     * longer fail a sync, so this notice tells of them instead: posted when one joins, brought up to date while shown,
     * withdrawn once none is left. Built like [notifyEventDeletionsRefused]; each event is named as [notifyEventsRejected]
     * names it (its title, or the "(no title)" text), with Proton's own error where it gave one, and the titles appear in
     * the notification only, never in the log. Silent, gated on the per-account calendar failure preference.
     *
     * @param events (title, the line's reason or null) per event.
     */
    fun notifyEventUploadsRefused(context: Context, accountName: String, events: List<Pair<String, String?>>) {
        if (events.isEmpty()) return
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        if (!prefs.getBoolean(SyncPreferences.notifySyncFailureKey("calendar", accountName), true)) {
            SyncLog.w(
                TAG,
                "Found " + events.size + " event(s) whose changes could not be saved to Proton for " + accountName +
                    ", but failure notifications are switched off for this account, so nothing was shown."
            )
            return
        }
        ensureChannel(context)

        val nId = ("events_upload_refused_$accountName").hashCode()
        val summary = context.getString(R.string.notification_events_upload_refused_summary, accountName)
        val lines = events.joinToString("\n") { (title, reason) ->
            if (reason == null) "\u2022 $title" else context.getString(R.string.notification_events_rejected_line, title, reason)
        }
        val settingsIntent = Intent(context, SyncSettingsActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val settingsPending = PendingIntent.getActivity(
            context, nId, settingsIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val logIntent = Intent(context, LogViewerActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        val logPending = PendingIntent.getActivity(
            context, nId + 1, logIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(context.getString(R.string.notification_events_upload_refused_title))
            .setContentText(summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText("$summary\n$lines"))
            .setAutoCancel(true)
            .setSilent(true)
            .setContentIntent(settingsPending)
            .addAction(
                android.R.drawable.ic_menu_info_details,
                context.getString(R.string.notification_action_view_details),
                logPending
            )
            .build()
        // Counts only: event titles are event content, which the log never holds (see notifyEventsRejected).
        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm == null) {
            SyncLog.w(TAG, "Found " + events.size + " event(s) whose changes could not be saved to Proton for " + accountName +
                ", but this device returned no NotificationManager, so nothing was shown.")
            return
        }
        try {
            nm.notify(nId, notification)
            SyncLog.i(TAG, "Told " + accountName + " about " + events.size + " event(s) whose changes could not be saved to Proton.")
        } catch (e: SecurityException) {
            SyncLog.w(TAG, "Could not show the notification about event changes not saved to Proton for " + accountName +
                "; notification permission is not granted, so nothing was shown.", e)
        }
    }

    /** Whether the refused event uploads notification is still on screen (not dismissed by the user). */
    fun isEventUploadsRefusedShown(context: Context, accountName: String): Boolean = try {
        val id = ("events_upload_refused_$accountName").hashCode()
        context.getSystemService(NotificationManager::class.java)?.activeNotifications?.any { it.id == id } == true
    } catch (e: Exception) {
        false
    }

    /** Withdraw the refused event uploads notification once no such upload is left. */
    fun cancelEventUploadsRefused(context: Context, accountName: String) {
        context.getSystemService(NotificationManager::class.java)?.cancel(("events_upload_refused_$accountName").hashCode())
    }

    /**
     * Events the calendar download could not bring to this phone three syncs or more (calendar.EventDownloadFailures,
     * 2.2.10, B-017): their write failed, or Proton refused their GET, so the phone is missing them or shows an older
     * version, while Proton and the user's other devices have them. Their failures no longer fail a sync, so this notice
     * tells of them instead, until each comes down or is gone from Proton: posted when one joins, brought up to date while
     * shown, withdrawn once none is left. Built like [notifyEventDeletionsRefused], but it names the calendars, not the
     * events: an event that never came down has no title on this phone. Calendar names appear in the notification only;
     * the log gets counts. Silent, gated on the per-account calendar failure preference like [notifyEventsRejected].
     *
     * @param calendars the name each calendar is shown by, once each.
     */
    fun notifyEventDownloadsFailed(context: Context, accountName: String, calendars: List<String>) {
        if (calendars.isEmpty()) return
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        if (!prefs.getBoolean(SyncPreferences.notifySyncFailureKey("calendar", accountName), true)) {
            SyncLog.w(
                TAG,
                "Found events in " + calendars.size + " calendar(s) that could not be downloaded for " + accountName +
                    ", but failure notifications are switched off for this account, so nothing was shown."
            )
            return
        }
        ensureChannel(context)

        val nId = ("events_download_failed_$accountName").hashCode()
        val summary = context.getString(R.string.notification_events_download_failed_summary, accountName)
        val lines = calendars.joinToString("\n") { "\u2022 $it" }
        val settingsIntent = Intent(context, SyncSettingsActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val settingsPending = PendingIntent.getActivity(
            context, nId, settingsIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val logIntent = Intent(context, LogViewerActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        val logPending = PendingIntent.getActivity(
            context, nId + 1, logIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(context.getString(R.string.notification_events_download_failed_title))
            .setContentText(summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText("$summary\n$lines"))
            .setAutoCancel(true)
            .setSilent(true)
            .setContentIntent(settingsPending)
            .addAction(
                android.R.drawable.ic_menu_info_details,
                context.getString(R.string.notification_action_view_details),
                logPending
            )
            .build()
        // Counts only: the log never holds what the notification names.
        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm == null) {
            SyncLog.w(TAG, "Found events in " + calendars.size + " calendar(s) that could not be downloaded for " + accountName +
                ", but this device returned no NotificationManager, so nothing was shown.")
            return
        }
        try {
            nm.notify(nId, notification)
            SyncLog.i(TAG, "Told " + accountName + " about events in " + calendars.size + " calendar(s) that could not be downloaded.")
        } catch (e: SecurityException) {
            SyncLog.w(TAG, "Could not show the notification about events that could not be downloaded for " + accountName +
                "; notification permission is not granted, so nothing was shown.", e)
        }
    }

    /** Whether the notification of events that could not be downloaded is still on screen (not dismissed by the user). */
    fun isEventDownloadsFailedShown(context: Context, accountName: String): Boolean = try {
        val id = ("events_download_failed_$accountName").hashCode()
        context.getSystemService(NotificationManager::class.java)?.activeNotifications?.any { it.id == id } == true
    } catch (e: Exception) {
        false
    }

    /** Withdraw the notification of events that could not be downloaded once no such event is left. */
    fun cancelEventDownloadsFailed(context: Context, accountName: String) {
        context.getSystemService(NotificationManager::class.java)?.cancel(("events_download_failed_$accountName").hashCode())
    }

    /**
     * Take an event-collision prompt down. Keyed exactly as [notifyEventConflict] keys it, because a
     * prompt that outlives the question it asks is worse than no prompt: the user answers about an
     * event that is already gone.
     */
    fun cancelEventConflict(context: Context, accountName: String, protonEventId: String) {
        val nId = ("event_conflict_${accountName}_$protonEventId").hashCode()
        context.getSystemService(NotificationManager::class.java)?.cancel(nId)
    }

    /**
     * Whether that prompt is on screen right now.
     *
     * [notifyEventConflict] promises the prompt comes back on a later sync, and the download
     * deliberately does not re-notify an event it is already holding, so nothing kept that promise:
     * a prompt swiped away, cleared at a reboot, or stranded under the account's previous name left
     * the event held for ever, syncing in neither direction, with no way left to answer. Asked of
     * the system rather than remembered, because every one of those disappearances happens where
     * this app cannot see it.
     *
     * A look that fails answers true, so a failure re-posts nothing rather than nagging.
     */
    fun isEventConflictShowing(context: Context, accountName: String, protonEventId: String): Boolean {
        val nId = ("event_conflict_${accountName}_$protonEventId").hashCode()
        return try {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return true
            nm.activeNotifications.any { it.id == nId }
        } catch (e: Exception) {
            true
        }
    }

    /** Whether Android shows this channel's questions at all: not with the app's notifications, or the channel, switched off. */
    fun showsPrompts(context: Context): Boolean =
        androidx.core.app.NotificationManagerCompat.from(context).areNotificationsEnabled() &&
            context.getSystemService(NotificationManager::class.java)
                ?.getNotificationChannel(CHANNEL_ID)?.importance != NotificationManager.IMPORTANCE_NONE

    /**
     * Ask which version of an event to keep after it was changed on the phone AND on the server
     * since the last sync.
     *
     * One notification per event on purpose: the choice discards the other side irreversibly, and a
     * grouped "apply to all" would make that decision blind. Not silent and not auto-cancelling,
     * because until it is answered the event syncs in neither direction, so it must not be easy to
     * miss. Dismissing it only hides it; the hold survives and the prompt returns on a later sync.
     *
     * [otherEditor] is set only when the server-side edit came from somebody else on a shared
     * calendar, in which case keeping the local version replaces their work and the text says so.
     */
    fun notifyEventConflict(
        context: Context,
        accountName: String,
        protonCalendarId: String,
        protonEventId: String,
        androidEventId: Long,
        eventTitle: String,
        otherEditor: String?
    ) {
        ensureChannel(context)

        // Keyed on the event, so re-notifying the same conflict replaces its notification instead
        // of stacking a new one on every sync.
        val nId = ("event_conflict_${accountName}_$protonEventId").hashCode()
        val displayTitle = eventTitle.ifBlank { context.getString(R.string.notification_conflict_untitled_event) }
        val body = if (otherEditor != null) {
            context.getString(R.string.notification_conflict_body_shared, displayTitle, otherEditor)
        } else {
            context.getString(R.string.notification_conflict_body, displayTitle)
        }

        fun conflictAction(actionName: String, requestOffset: Int): PendingIntent {
            val intent = Intent(context, EventConflictReceiver::class.java).apply {
                setAction(actionName)
                putExtra(EventConflictReceiver.EXTRA_ACCOUNT_NAME, accountName)
                putExtra(EventConflictReceiver.EXTRA_CALENDAR_ID, protonCalendarId)
                putExtra(EventConflictReceiver.EXTRA_PROTON_EVENT_ID, protonEventId)
                putExtra(EventConflictReceiver.EXTRA_ANDROID_EVENT_ID, androidEventId)
                putExtra(EventConflictReceiver.EXTRA_NOTIFICATION_ID, nId)
            }
            return PendingIntent.getBroadcast(
                context, nId + requestOffset, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(context.getString(R.string.notification_conflict_title))
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(false)
            .setOngoing(false)
            .addAction(
                android.R.drawable.ic_menu_upload,
                context.getString(R.string.notification_conflict_keep_remote),
                conflictAction(EventConflictReceiver.ACTION_KEEP_REMOTE, 1)
            )
            .addAction(
                android.R.drawable.ic_menu_save,
                context.getString(R.string.notification_conflict_keep_local),
                conflictAction(EventConflictReceiver.ACTION_KEEP_LOCAL, 2)
            )
            .build()

        val nm = context.getSystemService(NotificationManager::class.java)
        try {
            nm?.notify(nId, notification)
        } catch (e: SecurityException) {
            // Notification permission not granted — the hold still stands, so nothing is lost;
            // the event simply stays unsynced until the user grants permission and we re-prompt.
        }
    }

    /**
     * Post (or update) an ongoing low-priority notification while a sync is running.
     * [syncType] is `"contacts"` or `"calendar"`. If both types are active for the
     * same account the body text reads "Contacts and calendar"; the two adapters can
     * therefore call this independently without coordinating.
     *
     * The channel is `IMPORTANCE_MIN` — silent, no badge, sits at the bottom of the
     * shade so it doesn't compete with real notifications.
     */
    fun showOngoing(context: Context, accountName: String, syncType: String) {
        // Always track active types so the body composes correctly when the user
        // re-enables the toggle mid-sync — but only post if the per-account preference
        // is on (default true; refreshProgressNotification checks it).
        synchronized(activeSyncLock) {
            activeSyncTypes.getOrPut(accountName) { mutableSetOf() }.add(syncType)
            refreshProgressNotification(context, accountName)
        }
    }

    /**
     * Drop any currently-shown progress notification for [accountName] and forget its
     * active-type tracking. Used when the user toggles the per-account "show notification
     * while syncing" preference off mid-sync — the in-flight syncs continue but stop
     * being announced.
     */
    fun cancelOngoingForAccount(context: Context, accountName: String) {
        synchronized(activeSyncLock) {
            activeSyncTypes.remove(accountName)
            progressByAccount.remove(accountName)
            refreshProgressNotification(context, accountName)
        }
    }

    /**
     * Publish "current/total" progress for an active sync. Adapters call this from
     * their upload/download loops at milestone boundaries (every 50 items). The
     * notification's body and progress bar update; system flicker is avoided by
     * `setOnlyAlertOnce(true)` on the underlying builder.
     *
     * [phase] is `"uploading"` or `"downloading"` — picks the localized verb. The
     * caller does not need to coordinate with [showOngoing]; this method assumes the
     * type is already marked active (the adapter brackets its own run).
     */
    fun updateProgress(
        context: Context,
        accountName: String,
        syncType: String,
        phase: String,
        current: Int,
        total: Int
    ) {
        synchronized(activeSyncLock) {
            if (activeSyncTypes[accountName].isNullOrEmpty()) return // adapter cleared before progress arrived
            progressByAccount[accountName] = ProgressEntry(syncType, phase, current, total)
            refreshProgressNotification(context, accountName)
        }
    }

    /**
     * Mark a sync type finished for an account. Updates the body if the other type
     * is still active; clears the notification entirely once both types are done.
     */
    fun clearOngoing(context: Context, accountName: String, syncType: String) {
        synchronized(activeSyncLock) {
            // Drop progress entry only if it belonged to the type that's finishing —
            // otherwise the other type's progress should stay on screen.
            progressByAccount[accountName]?.let { if (it.syncType == syncType) progressByAccount.remove(accountName) }
            activeSyncTypes[accountName]?.let { s ->
                s.remove(syncType)
                if (s.isEmpty()) {
                    activeSyncTypes.remove(accountName)
                    progressByAccount.remove(accountName)
                }
            }
            // Other type still syncing: re-posted with a refined body, so the user sees "Contacts" instead of "Contacts
            // and calendar" once one finishes. Nothing left: taken down.
            refreshProgressNotification(context, accountName)
        }
    }

    /**
     * Shows the progress notification for the types of [accountName] active now, or takes it down when none is (or the
     * account's "show while syncing" switch is off). Called with [activeSyncLock] held, so the last change decides what
     * shows. Posting outside the lock let a stale post land after a take-down: contacts and calendar ending within the
     * same millisecond (both refused at once, as when Proton asks for a human verification on every call) left a
     * "syncing" notification up after both had finished. The re-post for the type still running also ignored the switch.
     */
    private fun refreshProgressNotification(context: Context, accountName: String) {
        val active = activeSyncTypes[accountName]?.toSet().orEmpty()
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        if (active.isEmpty() || !prefs.getBoolean(SyncPreferences.notifySyncInProgressKey(accountName), true)) {
            context.getSystemService(NotificationManager::class.java)?.cancel(progressNotificationId(accountName))
        } else {
            postProgressNotification(context, accountName, active)
        }
    }

    private fun postProgressNotification(context: Context, accountName: String, activeTypes: Set<String>) {
        if (activeTypes.isEmpty()) return
        ensureProgressChannel(context)

        val nId = progressNotificationId(accountName)

        // If we have a determinate progress entry for one of the active types, the
        // body becomes "Calendar - uploading 124/600" with a real progress bar.
        // Otherwise fall back to the simple "Contacts" / "Calendar" / "both" body
        // and an indeterminate spinner.
        val progress = synchronized(activeSyncLock) {
            progressByAccount[accountName]?.takeIf { it.syncType in activeTypes }
        }

        val body: String
        val builder = NotificationCompat.Builder(context, CHANNEL_ID_PROGRESS)
        if (progress != null) {
            val typeLabel = context.getString(
                if (progress.syncType == "contacts") R.string.notification_sync_in_progress_contacts
                else R.string.notification_sync_in_progress_calendar
            )
            val phaseFmt = when (progress.phase) {
                "uploading" -> R.string.notification_sync_phase_uploading
                "downloading" -> R.string.notification_sync_phase_downloading
                "scanning" -> R.string.notification_sync_phase_scanning
                "decrypting" -> R.string.notification_sync_phase_decrypting
                else -> R.string.notification_sync_phase_uploading
            }
            body = context.getString(
                R.string.notification_sync_progress_body,
                typeLabel,
                context.getString(phaseFmt, progress.current, progress.total)
            )
            builder.setProgress(progress.total.coerceAtLeast(1), progress.current.coerceAtMost(progress.total), false)
        } else {
            val bodyResId = when {
                "contacts" in activeTypes && "calendar" in activeTypes ->
                    R.string.notification_sync_in_progress_both
                "contacts" in activeTypes -> R.string.notification_sync_in_progress_contacts
                else -> R.string.notification_sync_in_progress_calendar
            }
            body = context.getString(bodyResId)
            builder.setProgress(0, 0, true)
        }

        val tapIntent = Intent(context, SyncSettingsActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val tapPending = PendingIntent.getActivity(
            context, nId, tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = builder
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(context.getString(R.string.notification_sync_in_progress_title, accountName))
            .setContentText(body)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(tapPending)
            .build()

        val nm = context.getSystemService(NotificationManager::class.java)
        try {
            nm?.notify(nId, notification)
        } catch (e: SecurityException) {
            // Notification permission not granted — ignore silently
        }
    }

    // ===================== Bulk-deletion safety prompt =====================

    /**
     * Also called by NewEventHoldDebug.postPromptFixture before it switches the prompt's language, so the channel is
     * named in the app's language, as a sync names it.
     */
    internal fun ensureAlertsChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm?.getNotificationChannel(CHANNEL_ID_ALERTS) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID_ALERTS,
                    context.getString(R.string.notification_channel_alerts),
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = context.getString(R.string.notification_channel_alerts_description)
                    setShowBadge(true)
                }
                nm?.createNotificationChannel(channel)
            }
        }
    }

    /** The bulk-deletion prompt's id; internal for the debug verb bulk-deletion, which presses its buttons (B-020). */
    internal fun bulkDeletionNotificationId(accountName: String): Int =
        ("bulk_del_$accountName").hashCode()

    /**
     * Post (or refresh) an ONGOING high-importance notification asking the user to confirm a
     * suspiciously large calendar-event deletion that the sync adapter has held back (see
     * [me.proton.sync.calendar.BulkDeletionGuard]). The two actions broadcast to
     * [BulkDeletionReceiver]: "Keep on Proton" (restore locally) or "Delete on Proton" (confirm).
     *
     * Deliberately NOT gated on any sync-notification preference — this needs a decision.
     */
    fun showBulkDeletionPrompt(context: Context, accountName: String, count: Int) {
        ensureAlertsChannel(context)
        val nId = bulkDeletionNotificationId(accountName)

        fun action(act: String, requestCode: Int): PendingIntent {
            val i = Intent(context, BulkDeletionReceiver::class.java).apply {
                action = act
                putExtra(BulkDeletionReceiver.EXTRA_ACCOUNT_NAME, accountName)
                putExtra(BulkDeletionReceiver.EXTRA_NOTIFICATION_ID, nId)
            }
            return PendingIntent.getBroadcast(
                context, requestCode, i,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
        val keepPending = action(BulkDeletionReceiver.ACTION_KEEP, nId + 1)
        val deletePending = action(BulkDeletionReceiver.ACTION_DELETE, nId + 2)

        val tapIntent = Intent(context, SyncSettingsActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val tapPending = PendingIntent.getActivity(
            context, nId, tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val body = Plurals.text(context, R.plurals.notification_bulk_delete_body, count, count, accountName)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID_ALERTS)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle(context.getString(R.string.notification_bulk_delete_title))
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setOngoing(true)
            .setAutoCancel(false)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(tapPending)
            .addAction(android.R.drawable.ic_menu_revert, context.getString(R.string.notification_bulk_delete_keep), keepPending)
            .addAction(android.R.drawable.ic_menu_delete, context.getString(R.string.notification_bulk_delete_delete), deletePending)
            .build()

        val nm = context.getSystemService(NotificationManager::class.java)
        try {
            nm?.notify(nId, notification)
        } catch (e: SecurityException) {
            // Notification permission not granted — ignore silently
        }
    }

    fun cancelBulkDeletionPrompt(context: Context, accountName: String) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm?.cancel(bulkDeletionNotificationId(accountName))
    }

    /** Whether [accountName]'s bulk-deletion prompt is up, for the debug verb bulk-deletion's show (B-020, 2.2.10). */
    internal fun isBulkDeletionPromptShowing(context: Context, accountName: String): Boolean = try {
        val id = bulkDeletionNotificationId(accountName)
        context.getSystemService(NotificationManager::class.java)?.activeNotifications?.any { it.id == id } == true
    } catch (_: Exception) {
        false
    }

    // ===================== Server→local deletion confirmation =====================

    private fun remoteDeletionNotificationId(type: String, accountName: String): Int =
        ("remote_del_${type}_$accountName").hashCode()

    /**
     * Post (or refresh) an ongoing prompt asking whether items deleted on Proton (contacts or
     * calendar events) should also be removed from this phone. Actions broadcast to
     * [RemoteDeletionReceiver]: Delete from phone / Keep on phone. See [RemoteDeletionGuard].
     */
    fun showRemoteDeletionPrompt(context: Context, accountName: String, type: String, count: Int) {
        ensureAlertsChannel(context)
        val nId = remoteDeletionNotificationId(type, accountName)

        fun action(act: String, requestCode: Int): PendingIntent {
            val i = Intent(context, RemoteDeletionReceiver::class.java).apply {
                action = act
                putExtra(RemoteDeletionReceiver.EXTRA_ACCOUNT_NAME, accountName)
                putExtra(RemoteDeletionReceiver.EXTRA_TYPE, type)
                putExtra(RemoteDeletionReceiver.EXTRA_NOTIFICATION_ID, nId)
            }
            return PendingIntent.getBroadcast(
                context, requestCode, i,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
        val deletePending = action(RemoteDeletionReceiver.ACTION_DELETE, nId + 1)
        val keepPending = action(RemoteDeletionReceiver.ACTION_KEEP, nId + 2)

        val tapIntent = Intent(context, SyncSettingsActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val tapPending = PendingIntent.getActivity(
            context, nId, tapIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // A filter removal is not a remote deletion and must not claim to be one: those contacts
        // are untouched on Proton and only stop being copied here.
        val isFilter = type == RemoteDeletionGuard.TYPE_CONTACTS_FILTER
        val body = Plurals.text(context, 
            when {
                isFilter -> R.plurals.contact_filter_removal_body
                type == RemoteDeletionGuard.TYPE_CALENDAR -> R.plurals.remote_deletion_body_calendar
                else -> R.plurals.remote_deletion_body_contacts
            },
            count, count, accountName
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID_ALERTS)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle(
                // Without the soft hyphens the title carries for the app's own views: the shade and other apps draw it.
                SoftHyphens.strip(
                    context.getString(
                        if (isFilter) R.string.contact_filter_removal_title
                        else R.string.remote_deletion_title
                    )
                )
            )
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setOngoing(true)
            .setAutoCancel(false)
            .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(tapPending)
            // The labels of the contact filter screen's narrow buttons, whose translations carry soft hyphens (2.2.10,
            // B-032). The shade draws an action on one line in its own style, where they could only widen the words.
            .addAction(android.R.drawable.ic_menu_delete, SoftHyphens.strip(context.getString(R.string.remote_deletion_delete)), deletePending)
            .addAction(android.R.drawable.ic_menu_revert, SoftHyphens.strip(context.getString(R.string.remote_deletion_keep)), keepPending)
            .build()

        val nm = context.getSystemService(NotificationManager::class.java)
        // B-107: the question still waits when Android shows nothing; the log says where it can be answered.
        val shown = androidx.core.app.NotificationManagerCompat.from(context).areNotificationsEnabled() &&
            nm?.getNotificationChannel(CHANNEL_ID_ALERTS)?.importance != NotificationManager.IMPORTANCE_NONE
        if (!shown) {
            SyncLog.w(
                TAG,
                "Notifications are off: the $type removal question of $accountName was not shown; it waits on " +
                    if (isFilter) "the Contact filters screen" else "the account card"
            )
        }
        try { nm?.notify(nId, notification) } catch (e: SecurityException) { /* no notif permission */ }
    }

    fun cancelRemoteDeletionPrompt(context: Context, accountName: String, type: String) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm?.cancel(remoteDeletionNotificationId(type, accountName))
    }

    // ===================== New event in a shared calendar =====================

    /** One prompt per held series, keyed on the account and the series' parent row. */
    fun newEventHoldNotificationId(accountName: String, eventId: Long): Int =
        ("new_event_hold_${accountName}_$eventId").hashCode()

    /**
     * Ask what to do with a new event that an app which is not a calendar app wrote into a calendar someone else shared
     * with [accountName] ([me.proton.sync.calendar.NewEventHoldRules]): Move to the default calendar, Keep on phone,
     * Publish. Its buttons read one word each (notification_new_event_hold_*): Android puts them on one line and cuts a
     * longer label, so only the dialog says "Move to <calendar>" and "Keep on phone". One notification per series on
     * purpose, as for a collision: each answer decides where one event goes, and a grouped answer would be blind. At
     * most NewEventHoldRules.MAX_PROMPTS of them per account, which NewEventHolds.refreshPrompts alone posts for an
     * account (debug builds: NewEventHoldDebug.postPromptFixture posts one made-up prompt under a made-up account
     * name, refused while an account has it); the waiting series past them share [showNewEventHoldSummary]. Tapping
     * it opens the decision dialog for that event.
     *
     * [alert] only for a series held in this sync run; every other post (the next sync's, one after the screen opened)
     * is silent, so a prompt swiped away comes back without a sound. Every action asks for the unlock first on
     * Android 12 and later, where alone Move and Publish are buttons (below that, the notification offers Keep only and
     * the dialog offers them), and a lock screen that hides content shows the title only. Not gated on any
     * sync-notification preference, like the deletion prompts: it needs a decision. Returns false when nothing could
     * be shown (notifications off for the app, the alerts channel switched off, no permission); the caller logs it.
     */
    internal fun showNewEventHoldPrompt(
        context: Context,
        accountName: String,
        prompt: me.proton.sync.calendar.NewEventHolds.Prompt,
        alert: Boolean,
    ): Boolean {
        if (!androidx.core.app.NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        ensureAlertsChannel(context)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            context.getSystemService(NotificationManager::class.java)
                ?.getNotificationChannel(CHANNEL_ID_ALERTS)?.importance == NotificationManager.IMPORTANCE_NONE
        ) return false

        val entry = prompt.entry
        val nId = newEventHoldNotificationId(accountName, entry.eventId)
        val title = SoftHyphens.strip(context.getString(R.string.notification_new_event_hold_title))
        val body = me.proton.sync.calendar.NewEventHolds.promptText(context, prompt)
        val target = prompt.moveTarget

        fun action(act: String, requestCode: Int): PendingIntent {
            val i = Intent(context, me.proton.sync.calendar.NewEventHoldReceiver::class.java).apply {
                action = act
                // The Move target is part of the intent's identity, not only an extra: a re-post with a new default
                // calendar then makes a new PendingIntent instead of rewriting the one a shown notification holds, so a
                // notification whose update Android dropped still sends the calendar it was drawn for, which answer()
                // refuses once that is no longer the default.
                identifier = "${entry.eventId}:${target?.calendarId ?: -1L}"
                putExtra(me.proton.sync.calendar.NewEventHoldReceiver.EXTRA_ACCOUNT_NAME, accountName)
                putExtra(me.proton.sync.calendar.NewEventHoldReceiver.EXTRA_EVENT_ID, entry.eventId)
                putExtra(me.proton.sync.calendar.NewEventHoldReceiver.EXTRA_TARGET_CALENDAR_ID, target?.calendarId ?: -1L)
                putExtra(me.proton.sync.calendar.NewEventHoldReceiver.EXTRA_NOTIFICATION_ID, nId)
            }
            return PendingIntent.getBroadcast(
                context, requestCode, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
        fun button(icon: Int, label: String, pending: PendingIntent): NotificationCompat.Action =
            NotificationCompat.Action.Builder(icon, label, pending).setAuthenticationRequired(true).build()

        val tapIntent = Intent(context, SyncSettingsActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(me.proton.sync.calendar.NewEventHolds.EXTRA_ACCOUNT, accountName)
            putExtra(me.proton.sync.calendar.NewEventHolds.EXTRA_EVENT, entry.eventId)
        }
        val tapPending = PendingIntent.getActivity(
            context, nId, tapIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        // A lock screen that hides sensitive content shows this one: the title only, never the event's.
        val publicVersion = NotificationCompat.Builder(context, CHANNEL_ID_ALERTS)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle(title)
            .build()
        val builder = NotificationCompat.Builder(context, CHANNEL_ID_ALERTS)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setSubText(accountName)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(false)
            .setOngoing(false)
            .setOnlyAlertOnce(true)
            .setSilent(!alert)
            .setWhen(entry.heldAtMillis)
            .setShowWhen(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .setContentIntent(tapPending)
        // Android asks for the unlock before an action only from Android 12 on; below that a button runs from the lock
        // screen, so there the notification offers Keep only, and Move and Publish are left to the decision dialog, which
        // the phone has to be unlocked to open. Publish sends the event to everyone who shares the calendar; Move asks
        // for the user's own sync, which with "Send invitations" on emails the guests another app wrote into the event.
        if (target != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.addAction(button(
                android.R.drawable.ic_menu_revert,
                context.getString(R.string.notification_new_event_hold_move),
                action(me.proton.sync.calendar.NewEventHoldReceiver.ACTION_MOVE, nId + 1),
            ))
        }
        builder.addAction(button(
            android.R.drawable.ic_menu_save,
            context.getString(R.string.notification_new_event_hold_keep),
            action(me.proton.sync.calendar.NewEventHoldReceiver.ACTION_KEEP, nId + 2),
        ))
        if (prompt.canPublish && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.addAction(button(
                android.R.drawable.ic_menu_upload,
                context.getString(R.string.notification_new_event_hold_publish),
                action(me.proton.sync.calendar.NewEventHoldReceiver.ACTION_PUBLISH, nId + 3),
            ))
        }
        return try {
            context.getSystemService(NotificationManager::class.java)?.notify(nId, builder.build()) ?: return false
            // The calendar's name only with Verbose logging (LogNames).
            if (alert) SyncLog.i(TAG, "Told $accountName about new event ${entry.eventId} waiting in calendar ${entry.calendarId}${LogNames.named(prompt.calendarName)}")
            true
        } catch (e: SecurityException) {
            false
        }
    }

    private fun unsureEmailTag(accountName: String) = "unsure_email|$accountName"

    /**
     * "Was this email sent?" about an email to an event's guests Proton can no longer tell about (calendar.UnsureEmails, 2.2.11):
     * Send again, or dismissed where the Sent folder has it (calendar.UnsureEmailReceiver). One still showing is left as it is.
     */
    internal fun showUnsureEmailPrompt(context: Context, accountName: String, email: me.proton.sync.calendar.UnsureEmail) {
        ensureChannel(context)
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val nId = email.draftId.hashCode()
        val tag = unsureEmailTag(accountName)
        try {
            if (nm.activeNotifications.any { it.tag == tag && it.id == nId }) return
            fun answer(action: String): PendingIntent = PendingIntent.getBroadcast(
                context, nId,
                Intent(context, me.proton.sync.calendar.UnsureEmailReceiver::class.java).setAction(action)
                    .putExtra(me.proton.sync.calendar.UnsureEmailReceiver.EXTRA_ACCOUNT_NAME, accountName)
                    .putExtra(me.proton.sync.calendar.UnsureEmailReceiver.EXTRA_DRAFT_ID, email.draftId),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val guests = email.recipients.sorted().let { if (it.size <= 3) it.joinToString(", ") else it.take(3).joinToString(", ") + ", …" }
            val body = context.getString(
                R.string.notification_unsure_email_body, email.title.ifBlank { context.getString(R.string.notification_conflict_untitled_event) }, guests
            )
            nm.notify(
                tag, nId,
                NotificationCompat.Builder(context, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.stat_notify_sync)
                    .setContentTitle(context.getString(R.string.notification_unsure_email_title))
                    .setContentText(body)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                    .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                    // When it was sent, to find it in the Sent folder.
                    .setWhen(email.sentAt)
                    .setShowWhen(true)
                    .setAutoCancel(false)
                    .setDeleteIntent(answer(me.proton.sync.calendar.UnsureEmailReceiver.ACTION_WAS_SENT))
                    .addAction(
                        NotificationCompat.Action.Builder(
                            android.R.drawable.ic_menu_send, context.getString(R.string.notification_unsure_email_again),
                            answer(me.proton.sync.calendar.UnsureEmailReceiver.ACTION_SEND_AGAIN)
                        ).setAuthenticationRequired(true).build()
                    )
                    .build()
            )
        } catch (e: SecurityException) {
            // No permission to notify: its guests go on counting as reached, and the next sync asks again.
        }
    }

    /** Takes down [accountName]'s questions about emails other than those of [draftIds]. */
    fun retainUnsureEmailPrompts(context: Context, accountName: String, draftIds: Set<String>) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val keep = draftIds.map { it.hashCode() }
        try {
            nm.activeNotifications.filter { it.tag == unsureEmailTag(accountName) && it.id !in keep }.forEach { nm.cancel(it.tag, it.id) }
        } catch (e: Exception) {
            SyncLog.w(TAG, "Questions about emails to guests could not be taken down (${e.javaClass.simpleName})")
        }
    }

    /** Take a new-event prompt down. Keyed exactly as [showNewEventHoldPrompt] keys it. */
    fun cancelNewEventHoldPrompt(context: Context, accountName: String, eventId: Long) {
        context.getSystemService(NotificationManager::class.java)?.cancel(newEventHoldNotificationId(accountName, eventId))
    }

    /** Whether that prompt is on screen now. A look that fails answers true, so a failure re-posts nothing. */
    fun isNewEventHoldPromptShowing(context: Context, accountName: String, eventId: Long): Boolean {
        val nId = newEventHoldNotificationId(accountName, eventId)
        return try {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return true
            nm.activeNotifications.any { it.id == nId }
        } catch (e: Exception) {
            true
        }
    }

    /** The ids of this app's notifications on screen now, or null when they could not be read. */
    internal fun activeNotificationIds(context: Context): Set<Int>? = try {
        context.getSystemService(NotificationManager::class.java)?.activeNotifications?.mapTo(HashSet()) { it.id }
    } catch (e: Exception) {
        null
    }

    /** The one summary of an account's waiting series past the prompts' limit, keyed on the account. */
    fun newEventHoldSummaryId(accountName: String): Int =
        ("new_event_hold_more_$accountName").hashCode()

    /**
     * The one notification for the waiting series of [accountName] that get no prompt of their own, past
     * NewEventHoldRules.MAX_PROMPTS: "[count] more events waiting for your choice", dated [whenMillis], when the newest
     * of them was held. Android refuses every new notification of an app that already has 50 up, the app's other
     * prompts included, so the series past the limit are never one notification each. Tapping it opens the walk
     * through the account's waiting events, oldest first, as the account card's row does. No buttons: each answer
     * decides where one event goes. Always silent, since the prompt of a series held in this run carries the alert;
     * a lock screen that hides sensitive content shows the title only, as for the prompts. Not gated on any
     * sync-notification preference. Returns false when nothing could be shown (notifications off for the app, the
     * alerts channel switched off, no permission); the caller logs it.
     */
    internal fun showNewEventHoldSummary(context: Context, accountName: String, count: Int, whenMillis: Long): Boolean {
        if (!androidx.core.app.NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        ensureAlertsChannel(context)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            context.getSystemService(NotificationManager::class.java)
                ?.getNotificationChannel(CHANNEL_ID_ALERTS)?.importance == NotificationManager.IMPORTANCE_NONE
        ) return false

        val nId = newEventHoldSummaryId(accountName)
        val title = SoftHyphens.strip(context.getString(R.string.notification_new_event_hold_title))
        val body = Plurals.text(context, R.plurals.notification_new_event_hold_more, count, count)
        val tapIntent = Intent(context, SyncSettingsActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            // Its own identity, so no prompt's tap intent can stand in for it, whatever their request codes.
            identifier = "new_event_hold_walk:$accountName"
            putExtra(me.proton.sync.calendar.NewEventHolds.EXTRA_ACCOUNT, accountName)
            putExtra(me.proton.sync.calendar.NewEventHolds.EXTRA_WALK, true)
        }
        val tapPending = PendingIntent.getActivity(
            context, nId, tapIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        // A lock screen that hides sensitive content shows this one: the title only.
        val publicVersion = NotificationCompat.Builder(context, CHANNEL_ID_ALERTS)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle(title)
            .build()
        val notification = NotificationCompat.Builder(context, CHANNEL_ID_ALERTS)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle(title)
            .setContentText(body)
            .setSubText(accountName)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(false)
            .setOngoing(false)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setWhen(whenMillis)
            .setShowWhen(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .setContentIntent(tapPending)
            .build()
        return try {
            context.getSystemService(NotificationManager::class.java)?.notify(nId, notification) ?: return false
            true
        } catch (e: SecurityException) {
            false
        }
    }

    /** Take the summary of [accountName]'s waiting series past the prompts' limit down. */
    fun cancelNewEventHoldSummary(context: Context, accountName: String) {
        context.getSystemService(NotificationManager::class.java)?.cancel(newEventHoldSummaryId(accountName))
    }

    /** Whether that summary is on screen now; a look that fails answers false. For the event-holds debug verb. */
    fun isNewEventHoldSummaryShowing(context: Context, accountName: String): Boolean =
        activeNotificationIds(context)?.contains(newEventHoldSummaryId(accountName)) == true

    // ===================== Data backup result =====================

    private fun ensureBackupChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm?.getNotificationChannel(CHANNEL_ID_BACKUP) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID_BACKUP,
                    context.getString(R.string.notification_channel_backup),
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = context.getString(R.string.notification_channel_backup_description)
                    setShowBadge(false)
                }
                nm?.createNotificationChannel(channel)
            }
        }
    }

    private const val PAYMENT_FAILED_ID = 0x5A7E_FA11

    /**
     * Paddle could not take the subscription payment (direct flavour). [syncOn]: a renewal failed and
     * sync keeps running while Paddle retries; otherwise sync is off (the first payment never went
     * through, or the subscription stayed past due too long). The caller decides when: once per
     * episode, and again when sync turns off or on during it, which replaces the text. Tapping opens settings, where the card's button
     * fetches Paddle's payment page: its link expires after about a day, so it cannot live in here.
     */
    fun notifyPaymentFailed(context: Context, syncOn: Boolean) {
        // Without the permission Android drops the notification without an error, so check first:
        // the log line below records what the user was actually told.
        if (!androidx.core.app.NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            SyncLog.w(TAG, "Could not show the payment-failed notification: notifications are off for the app")
            return
        }
        ensureAlertsChannel(context)
        // The app can be allowed to notify while this one channel is switched off.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            context.getSystemService(NotificationManager::class.java)
                ?.getNotificationChannel(CHANNEL_ID_ALERTS)?.importance == NotificationManager.IMPORTANCE_NONE
        ) {
            SyncLog.w(TAG, "Could not show the payment-failed notification: the alerts channel is switched off")
            return
        }
        val body = context.getString(if (syncOn) R.string.label_subscription_grace else R.string.label_subscription_unpaid)
        val tapIntent = Intent(context, SyncSettingsActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val tapPending = PendingIntent.getActivity(
            context, PAYMENT_FAILED_ID, tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID_ALERTS)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle(context.getString(R.string.notification_payment_failed_title))
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(tapPending)
            .build()
        try {
            context.getSystemService(NotificationManager::class.java)?.notify(PAYMENT_FAILED_ID, notification)
            SyncLog.i(TAG, "Told the user the subscription payment failed (sync ${if (syncOn) "still on" else "off"}).")
        } catch (e: SecurityException) {
            SyncLog.w(TAG, "Could not show the payment-failed notification: notification permission missing")
        }
    }

    /** The payment went through, or the subscription ended: the prompt no longer applies. */
    fun cancelPaymentFailed(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(PAYMENT_FAILED_ID)
    }

    /**
     * Post the outcome of a data-backup run (success counts, emptiness-guard skip, or a
     * failure). Low-importance + silent so a routine success is unobtrusive; the user can
     * tap through to settings. [isAlert] raises it onto the high-importance alerts channel
     * for cases that need attention (e.g. a lost backup folder).
     */
    fun showBackupResult(context: Context, title: String, body: String, isAlert: Boolean = false) {
        val channelId = if (isAlert) { ensureAlertsChannel(context); CHANNEL_ID_ALERTS } else { ensureBackupChannel(context); CHANNEL_ID_BACKUP }
        val nId = "data_backup_result".hashCode()

        val tapIntent = Intent(context, SyncSettingsActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val tapPending = PendingIntent.getActivity(
            context, nId, tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setSilent(!isAlert)
            .setPriority(if (isAlert) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_LOW)
            .setContentIntent(tapPending)
            .build()

        val nm = context.getSystemService(NotificationManager::class.java)
        try {
            nm?.notify(nId, notification)
        } catch (e: SecurityException) {
            // Notification permission not granted — ignore silently
        }
    }

    /**
     * The reason shown for a failure whose raw message is [rawError]: in the failure notification ([notifyFailure]), the
     * account card's failure dialog and the scheduled backup's failure notification. [retries] says whether the failed
     * work is tried again without the user; for a sync, SyncScheduling.userSyncRetriesFor of the account the failure
     * belongs to. While that says no (Android's automatic sync is off, or the account is on Manual only), Android retries
     * no failed sync the user started and none it started by itself, so the four texts that say the sync will retry (no
     * internet, too many requests, a server error, an interrupted connection) give way to their variant that asks for a
     * tap on Sync (owner, 2026-11-22). A full re-sync, and on Manual only with automatic sync on a sync the app asked for
     * on its own (the Fallback full sync's), are still retried and show the variant too: the failure record does not say
     * which run failed. [friendlyMessageRes] is the choice.
     */
    fun friendlyMessage(context: Context, rawError: String, retries: Boolean): String =
        context.getString(friendlyMessageRes(rawError, retries))

    /**
     * [friendlyMessage]'s text for [rawError] and [retries], as a string resource: the rule without a Context. The network
     * cause a sync wrote after its failure's text (NetworkCause.describe) decides first, ahead of the words below: the
     * rest of the text can quote a calendar's name, which may hold any of them.
     */
    internal fun friendlyMessageRes(rawError: String, retries: Boolean): Int {
        when (NetworkCause.carriedBy(rawError)) {
            NetworkCause.NO_CONNECTION -> return if (retries) R.string.error_no_internet else R.string.error_no_internet_tap_sync
            NetworkCause.TIMEOUT -> return R.string.error_timeout
            NetworkCause.INTERRUPTED ->
                return if (retries) R.string.error_connection_interrupted else R.string.error_connection_interrupted_tap_sync
            NetworkCause.SECURE_CONNECTION -> return R.string.error_ssl
            null -> Unit
        }
        // A sync that failed because Proton asks for a human verification (SyncUtils.savePostSyncResult): only signing
        // in again answers it, which neither the retry nor a tap on Sync does.
        if (rawError.contains(me.proton.sync.api.HumanVerification.SYNC_FAILURE_REASON)) return R.string.error_verification_required
        // Proton refused the run's list, or its refresh, for the app's version (Code 5003, 2.3.2): only an update helps.
        if (rawError.contains(me.proton.sync.api.ProtonRefusal.APP_VERSION_REASON)) return R.string.error_app_version
        if (rawError.contains(SyncPermissions.REASON)) return R.string.error_no_permission
        // A key only the user can put right (2.2.12): what to do about it.
        if (rawError.contains(KeyAttention.CALENDAR_KEY)) return R.string.error_calendar_key
        if (rawError.contains(KeyAttention.ADDRESS_KEY)) return R.string.error_address_key
        // Items left unchanged because they did not decrypt (2.2.9): before the keyword checks, so no word of it is read as
        // another cause.
        if (DecryptionFailures.matches(rawError)) return R.string.error_items_undecryptable
        // A contact deletion Proton refused inside an answer that succeeded as a request (B-014, 2.2.10): the text of a
        // refusal by status, which no keyword below picks for it.
        if (me.proton.sync.contacts.ContactDeletionFailures.refusedInAnswer(rawError)) return R.string.error_request_rejected
        val lower = rawError.lowercase()
        return when {
            lower.contains("unable to resolve host") || lower.contains("unknownhostexception") ->
                if (retries) R.string.error_no_internet else R.string.error_no_internet_tap_sync
            lower.contains("timeout") ->
                R.string.error_timeout
            // Be specific about what counts as an auth error — bare "auth" used to match
            // synthesized messages like "Sync incomplete (io=1, auth=0)" and surface the
            // misleading "session expired" string. We only want true auth signals here.
            lower.contains("http 401") || lower.contains("http 403") ||
                lower.contains("unauthorized") || lower.contains("authentic") ||
                lower.contains("authexception") || lower.contains("session expired") ||
                lower.contains("auth failed") || lower.contains("auth required") ->
                R.string.error_session_expired
            lower.contains("http 429") ->
                if (retries) R.string.error_too_many_requests else R.string.error_too_many_requests_tap_sync
            // A request timeout: retried like a server error (B-019), not "rejected".
            lower.contains("http 5") || lower.contains("http 408") ->
                if (retries) R.string.error_server_error else R.string.error_server_error_tap_sync
            lower.contains("http 4") ->
                R.string.error_request_rejected
            lower.contains("ssl") || lower.contains("certificate") ->
                R.string.error_ssl
            lower.contains("socketexception") || lower.contains("connectionreset") || lower.contains("broken pipe") ->
                if (retries) R.string.error_connection_interrupted else R.string.error_connection_interrupted_tap_sync
            else ->
                R.string.error_unexpected
        }
    }
}
