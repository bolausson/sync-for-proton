package me.proton.sync.recovery

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.SharedPreferences
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import me.proton.sync.R
import me.proton.sync.SyncLog
import me.proton.sync.SyncNotificationHelper
import me.proton.sync.backup.PhoneCopyFile
import me.proton.sync.db.DatabaseEncryption
import me.proton.sync.settings.RecoveryActivity
import me.proton.sync.settings.SoftHyphens

/**
 * The notification of the recovery state ([DataRecovery]): a lost key found by a sync or another background entry, while no
 * screen of the app is open, is told at once. It opens the recovery screen, which says it too ([seen]). A Keystore that does
 * not answer mostly does so a moment later, and the next sync goes on by itself: it is told only once it has not answered for
 * [PATIENCE_MS], or sync would have stopped unnoticed. One that turns out to be a lost key after that is told too, as the
 * screen then has another way out.
 *
 * Told, or seen on the screen, it is not told at every sync. But sync stays stopped until the user decides, and Android drops
 * a notification at a restart of the phone or with "Clear all": so once it is no longer up it comes again after [AGAIN_MS], or
 * the first time the state is found after a restart. It goes with the state, at the next normal start ([over]).
 *
 * What was told and when, and since when the Keystore does not answer, is kept in a preferences file of its own, which
 * holds something only while the app is in that state (PhoneCopyFile keeps what it saves there too).
 */
internal object RecoveryNotice {

    private const val TAG = "DataRecovery"
    private const val PREFS = PhoneCopyFile.PREFS

    /** The reason told of, by its name, when (ms), and at which start of the phone (DatabaseEncryption.bootCount). */
    private const val KEY_TOLD = "told"
    private const val KEY_TOLD_AT = "told_at_ms"
    private const val KEY_TOLD_BOOT = "told_boot"
    private const val KEY_SILENT_SINCE = "silent_since_ms"

    /** How long the Keystore may not answer before the user is told: a day. */
    const val PATIENCE_MS = 24L * 60 * 60 * 1000

    /** How long after the last time the user is told again: a week. */
    const val AGAIN_MS = 7 * PATIENCE_MS

    private const val NOTIFICATION_ID = 0x5A7E_DA7A

    /** Posts the notification when one is due ([tells]). */
    fun tell(context: Context, reason: DataRecovery.Reason) {
        val prefs = prefs(context)
        val now = System.currentTimeMillis()
        val since = if (prefs.contains(KEY_SILENT_SINCE)) prefs.getLong(KEY_SILENT_SINCE, now) else null
        if (since == null && reason == DataRecovery.Reason.NOT_ANSWERING) prefs.edit().putLong(KEY_SILENT_SINCE, now).apply()
        if (!tells(reason, told(prefs), since, now, DatabaseEncryption.bootCount(context)) { isUp(context) }) return
        // Not told while the app may not notify: the next entry tries again.
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return
        SyncNotificationHelper.ensureAlertsChannel(context)
        val text = context.getString(R.string.recovery_notification_text)
        val notification = NotificationCompat.Builder(context, SyncNotificationHelper.CHANNEL_ID_ALERTS)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(SoftHyphens.strip(context.getString(R.string.recovery_title)))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(
                PendingIntent.getActivity(
                    context, NOTIFICATION_ID, RecoveryActivity.intent(context),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            )
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        try {
            context.getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification)
            note(context, reason).commit()
            SyncLog.i(TAG, "Told the user by a notification that sync has stopped")
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not post the notification that sync has stopped: ${e.javaClass.simpleName}")
        }
    }

    /** What the user was told of last, [at] a time (ms) and at the phone's start number [boot]. */
    class Told(val reason: DataRecovery.Reason, val at: Long, val boot: Int)

    /**
     * Whether a notification is due [now] (ms), at the phone's start number [boot], where [told] was the last (null: none).
     * The first at once, but for a Keystore that has not answered [since] a time (ms; null: from now on) after [PATIENCE_MS];
     * at once too when that turns out to be more than it. Then again after a restart of the phone or [AGAIN_MS] later, unless
     * the last one is still [up]. Pure, for the tests.
     */
    internal fun tells(reason: DataRecovery.Reason, told: Told?, since: Long?, now: Long, boot: Int, up: () -> Boolean): Boolean {
        val mayPass = reason == DataRecovery.Reason.NOT_ANSWERING
        return when {
            told == null -> !mayPass || (since != null && now - since >= PATIENCE_MS)
            told.reason == DataRecovery.Reason.NOT_ANSWERING && !mayPass -> true
            // A clock set back since says nothing about how long it is.
            else -> (boot != told.boot || now - told.at >= AGAIN_MS || now < told.at) && !up()
        }
    }

    private fun told(prefs: SharedPreferences): Told? =
        prefs.getString(KEY_TOLD, null)?.let { name -> DataRecovery.Reason.values().firstOrNull { it.name == name } }
            ?.let { Told(it, prefs.getLong(KEY_TOLD_AT, 0L), prefs.getInt(KEY_TOLD_BOOT, -1)) }

    /** That [reason] is told of now. */
    private fun note(context: Context, reason: DataRecovery.Reason): SharedPreferences.Editor = prefs(context).edit()
        .putString(KEY_TOLD, reason.name).putLong(KEY_TOLD_AT, System.currentTimeMillis()).putInt(KEY_TOLD_BOOT, DatabaseEncryption.bootCount(context))

    /** Whether the notification is on display; not known counts as no. */
    private fun isUp(context: Context): Boolean = try {
        context.getSystemService(NotificationManager::class.java)?.activeNotifications.orEmpty().any { it.id == NOTIFICATION_ID }
    } catch (e: Exception) {
        false
    }

    /** The recovery screen is open: what it shows needs no notification for now, and one that is up goes. */
    fun seen(context: Context, reason: DataRecovery.Reason) {
        note(context, reason).apply()
        cancel(context)
    }

    /** A normal start: the notification goes, and another time is told again. Nothing where the app was not in that state. */
    fun over(context: Context) {
        val prefs = prefs(context)
        if (prefs.all.isEmpty()) return
        prefs.edit().clear().apply()
        cancel(context)
    }

    private fun cancel(context: Context) {
        try {
            context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not take the notification down: ${e.javaClass.simpleName}")
        }
    }

    private fun prefs(context: Context): SharedPreferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
