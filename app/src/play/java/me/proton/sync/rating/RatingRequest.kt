package me.proton.sync.rating

import android.accounts.Account
import android.accounts.AccountManager
import android.app.Activity
import android.app.Application
import android.app.NotificationManager
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.preference.PreferenceManager
import com.google.android.play.core.review.ReviewManagerFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import me.proton.sync.BuildConfig
import me.proton.sync.ProtonSyncApp
import me.proton.sync.RemoteDeletionGuard
import me.proton.sync.SyncConstants
import me.proton.sync.SyncLog
import me.proton.sync.SyncNotificationHelper
import me.proton.sync.SyncPreferences
import me.proton.sync.SyncUtils
import me.proton.sync.billing.SubscriptionGate
import me.proton.sync.calendar.BulkDeletionGuard
import me.proton.sync.calendar.EventConflictGuard
import me.proton.sync.calendar.NewEventHoldStore
import me.proton.sync.settings.SyncSettingsActivity

/**
 * The Google Play version's request for a rating ([RatingRequester], [RatingCheck]). This part connects the check to the app: once the settings
 * screen, opened from the app's icon, is in front and calm ([isCalm]) for a few seconds. Opened from a notification or after a sign-in it asks nothing:
 * the user came for that. Nor does any other screen, or a process Android starts for a sync.
 */
object RatingRequest : RatingRequester {

    private const val TAG = "RatingRequest"

    /** The channels whose notifications ask nothing of the user: a running sync's, and a backup that was made. */
    private val QUIET_CHANNELS = setOf(SyncNotificationHelper.CHANNEL_ID_PROGRESS, SyncNotificationHelper.CHANNEL_ID_BACKUP)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Volatile
    private var check: RatingCheck? = null

    /** A debug command's wait: a second command replaces it. */
    private var forced: Job? = null

    override fun register(app: Application) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(app)
        check = RatingCheck(
            prefs = prefs,
            state = { state(app) },
            google = { (if (BuildConfig.DEBUG) RatingDebug.takeArmed(app) else null) ?: ReviewManagerFactory.create(app) },
            log = { SyncLog.i(TAG, it) },
        )
        app.registerActivityLifecycleCallbacks(Screens)
    }

    override fun debugCommand(context: Context, intent: Intent) {
        if (BuildConfig.DEBUG) RatingDebug.run(context, intent, state(context)) { force ->
            forced?.cancel()
            forced = (context as? Activity)?.let { look(it, force) }
        }
    }

    private fun look(activity: Activity, force: Boolean = false): Job = scope.launch {
        // LoginActivity.openSettings gives it to the screen the app's icon leads to; a notification's intent and a sign-in's have none.
        if (!force && activity.intent?.action != Intent.ACTION_MAIN) return@launch
        check?.run(activity, { isCalm(activity) }, force)
    }

    /** What the rules go by, read from what the syncs record of themselves. */
    private fun state(context: Context): RatingRules.State {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        fun time(key: String) = prefs.getLong(key, 0L)
        val manager = AccountManager.get(context)
        val accounts = manager.getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE).toList()
        return RatingRules.State(
            installedMs = context.packageManager.getPackageInfo(context.packageName, 0).firstInstallTime,
            // Switched-on types only, as the overview at the top of the settings screen: a failure of one switched off since says nothing.
            syncs = accounts.flatMap { account ->
                val book = Account(SyncUtils.addressBookAccountName(manager, account), ProtonSyncApp.ACCOUNT_TYPE_ADDRESS_BOOK)
                listOf(Triple("contacts", book, SyncConstants.AUTHORITY_CONTACTS), Triple("calendar", account, SyncConstants.AUTHORITY_CALENDAR))
                    .filter { (_, owner, authority) -> ContentResolver.getSyncAutomatically(owner, authority) }
                    .map { (type, _, _) ->
                        RatingRules.Sync(
                            time(SyncPreferences.lastSyncKey(account.name, type)), time(SyncPreferences.lastSyncFailedKey(account.name, type)),
                            time(SyncPreferences.syncPausedUntilKey(account.name))
                        )
                    }
            },
            requests = prefs.getInt(SyncPreferences.KEY_RATING_REQUESTS, 0),
            lastRequestMs = time(SyncPreferences.KEY_RATING_LAST_REQUEST),
            lastTryMs = time(SyncPreferences.KEY_RATING_LAST_TRY),
            stopped = !SubscriptionGate.isSyncAllowed(prefs),
            signIn = accounts.any { prefs.getString(SyncPreferences.reLoginReasonKey(it.name), null) != null },
            questions = accounts.sumOf { questions(context, it.name) },
        )
    }

    /** How many of the app's questions wait for [name]'s answer, from where the syncs keep them: the user may have switched notifications off. */
    private fun questions(context: Context, name: String): Int =
        listOf(RemoteDeletionGuard.TYPE_CONTACTS, RemoteDeletionGuard.TYPE_CALENDAR, RemoteDeletionGuard.TYPE_CONTACTS_FILTER)
            .sumOf { RemoteDeletionGuard.pendingCount(context, it, name) } +
            BulkDeletionGuard.pendingCount(context, name) + EventConflictGuard.heldIds(context, name).size +
            NewEventHoldStore.counts(PreferenceManager.getDefaultSharedPreferences(context), name).waiting

    /**
     * Whether nothing else wants the user's attention on [activity]: it is in front and has the focus (a dialog, the notification shade or another
     * window over it takes that), no sync of an account runs, and no notification of the app waits, a question or a failure ([QUIET_CHANNELS] do not).
     */
    private fun isCalm(activity: Activity): Boolean = try {
        val inFront = (activity as? AppCompatActivity)?.lifecycle?.currentState == Lifecycle.State.RESUMED
        val manager = AccountManager.get(activity)
        val syncing = listOf(ProtonSyncApp.ACCOUNT_TYPE to SyncConstants.AUTHORITY_CALENDAR, ProtonSyncApp.ACCOUNT_TYPE_ADDRESS_BOOK to SyncConstants.AUTHORITY_CONTACTS)
            .any { (type, authority) -> manager.getAccountsByType(type).any { ContentResolver.isSyncActive(it, authority) } }
        val waiting = activity.getSystemService(NotificationManager::class.java)?.activeNotifications.orEmpty()
            .any { it.notification.channelId !in QUIET_CHANNELS }
        inFront && activity.hasWindowFocus() && !activity.isFinishing && !syncing && !waiting
    } catch (e: Exception) {
        false
    }

    private object Screens : Application.ActivityLifecycleCallbacks {
        private var waiting: Job? = null

        override fun onActivityResumed(activity: Activity) {
            if (activity !is SyncSettingsActivity) return
            waiting?.cancel()
            waiting = look(activity)
        }

        override fun onActivityPaused(activity: Activity) {
            if (activity is SyncSettingsActivity) waiting?.cancel()
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }
}
