package me.proton.sync.recovery

import android.accounts.Account
import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.SyncResult
import android.os.Bundle
import android.os.Process
import androidx.preference.PreferenceManager
import me.proton.sync.FileLogController
import me.proton.sync.SyncLog
import me.proton.sync.SyncScheduling
import me.proton.sync.db.DatabaseEncryption
import me.proton.sync.settings.RecoveryActivity
import me.proton.sync.settings.SyncSettingsActivity

/**
 * The recovery state (2.2.10, the owner's decision of 2026-12-21): the sync database is encrypted and does not open at this
 * start of the app, while an account of the app is on the phone, or may be. Through 2.2.9 the app stopped then, at every
 * start and with no message. Now it starts, changes nothing on the phone or on Proton, and shows one screen
 * ([RecoveryActivity]) that says what is wrong and what the user can do; only the user's word starts over ([StartOver]).
 *
 * Entered while Hilt makes the database (di.AppModule, inside ProtonSyncApp's super.onCreate(), before any other code of the
 * app), and never left: the process has an empty database in memory, so only the next start of the app is a normal one.
 * [restartApp] makes that start for the user, and [endsSync] for a sync. Until then nothing syncs, uploads, deletes, cleans
 * up, schedules or asks Proton anything. ProtonSyncApp starts only what the screen needs (startInRecovery), and every entry
 * Android has into the app asks here first and returns at once: the sync adapters [endsSync], workers, receivers and the
 * account removal in Android's settings [stops], every other screen [showsInsteadOf]. RecoveryEntriesTest lists the entries
 * of the manifests and the workers, so a new one cannot be forgotten. docs/ARCHITECTURE.md has the whole picture.
 */
object DataRecovery {

    enum class Reason {
        /**
         * The key that opens the data is gone from this phone, or the Keystore has not used it through a restart of the
         * phone (DatabaseEncryption.failsForGood): nothing opens the data any more, and the user may start over.
         */
        LOST,

        /**
         * Android's Keystore failed, or Android could not say whether an account of the app is here. That proves nothing
         * about the key: a later start may open the data, so nothing is offered that gives it up.
         */
        NOT_ANSWERING,

        /**
         * This copy of the app came without the library that opens the database (an app put back from a saved file that was
         * only a part of it). Neither a restart nor a new start-over helps, only installing the app again.
         */
        INCOMPLETE,
    }

    private const val TAG = "DataRecovery"

    /** On a sync request made in place of one that ended with the process ([endsSync]), so that it is made only once. */
    private const val EXTRA_AFTER_RECOVERY = "afterRecovery"

    /** How long the log file (FileLogController), if the user keeps one, gets for its last lines before the process ends. */
    private const val LOG_FLUSH_MS = 400L

    /** Why the data does not open at this start; null in every normal start. */
    @Volatile
    var reason: Reason? = null
        private set

    /** Whether this process is in the recovery state. */
    val active: Boolean get() = reason != null

    /** Whether the last [look] found that the app's next start is a normal one: this process has only to end. */
    @Volatile
    var over: Boolean = false
        private set

    private var startedScreens = 0
    private var runningWork = 0

    /** Whether a screen of the app is on display, counted by [screens]. */
    private val screenUp: Boolean get() = synchronized(this) { startedScreens > 0 }

    /** Whether one is, or its work goes on after it closed ([working]). */
    private val inUse: Boolean get() = synchronized(this) { startedScreens > 0 || runningWork > 0 }

    /**
     * A piece of the recovery screen's work [begins] or ends (a copy written, a start-over, the system's save dialog open for
     * one): no sync ends the process under it.
     */
    fun working(begins: Boolean) = synchronized(this) { runningWork += if (begins) 1 else -1 }

    /** This start cannot open its data, for [found]; or, already in the state, a later look found another reason ([look]). */
    fun enter(found: Reason) {
        val before = reason
        reason = found
        if (before == null) SyncLog.w(TAG, "The app starts in its recovery state ($found): nothing syncs until its data opens or the user starts over")
        else if (before != found) SyncLog.w(TAG, "The recovery state is $found now, no longer $before")
    }

    /**
     * Reads the database's passphrase once more. Null when the next start of the app opens its data, or starts a new
     * database by itself ([over]); else why it does not, which [reason] says from now on. Changes nothing on the phone.
     * Blocking, for up to a second: not on the main thread.
     */
    fun look(context: Context): Reason? {
        val found = DatabaseEncryption.lookAgain(context)
        over = found == null
        if (found != null) enter(found)
        return found
    }

    /**
     * True while the app's data does not open: then [what], a worker, a receiver or the like, ends here, with nothing done.
     * Found this way, with no screen of the app open, the state is told by a notification ([RecoveryNotice]).
     */
    fun stops(context: Context, what: String): Boolean {
        val found = reason ?: return false
        SyncLog.w(TAG, "$what does nothing: the app's data does not open ($found)")
        if (!screenUp) RecoveryNotice.tell(context, found)
        return true
    }

    /** What a sync does that finds the recovery state ([endsSync]). */
    internal enum class SyncEnd {
        /** The data still does not open: nothing is done and nothing fails, so that Android asks for no retry. */
        NOTHING,

        /** It opens again, while the recovery screen is in use: the run fails, Android retries it later, the screen stays. */
        RETRY,

        /** It opens again: the process ends, so that Android's retry of this sync starts the app normally. */
        RESTART,
    }

    /** What a sync does when a look just now found [now] (null: the data opens again). Pure, for the tests. */
    internal fun syncEnd(now: Reason?, inUse: Boolean): SyncEnd = when {
        now != null -> SyncEnd.NOTHING
        inUse -> SyncEnd.RETRY
        else -> SyncEnd.RESTART
    }

    /**
     * The first line of both sync adapters. True in the recovery state: the sync ends here, before the sync's own checks,
     * notifications and records, having asked Proton nothing. It reads the passphrase again first. When that opens, the
     * process ends in the middle of the sync: Android takes a sync whose app died for one that failed for the network and
     * runs the same request again, half a minute later at first, in a new process, which starts normally. So no request is
     * lost, but one made without retries (SYNC_EXTRAS_DO_NOT_RETRY): that one is asked for again first, once, with an id of
     * its own, as Android drops a request equal to the one that runs (SyncScheduling.putRunningSyncId).
     */
    fun endsSync(context: Context, account: Account, authority: String, extras: Bundle, syncResult: SyncResult): Boolean {
        if (!active) return false
        val now = look(context)
        when (syncEnd(now, inUse)) {
            SyncEnd.NOTHING -> stops(context, "A sync")
            SyncEnd.RETRY -> {
                SyncLog.i(TAG, "The app's data opens again; this sync waits for the app's next start")
                syncResult.stats.numIoExceptions++
            }
            SyncEnd.RESTART -> {
                if (extras.getBoolean(ContentResolver.SYNC_EXTRAS_DO_NOT_RETRY) && !extras.getBoolean(EXTRA_AFTER_RECOVERY)) {
                    // The very request that runs: this run reads nothing of it any more.
                    extras.putBoolean(EXTRA_AFTER_RECOVERY, true)
                    SyncScheduling.putRunningSyncId(extras, account, authority)
                    ContentResolver.requestSync(account, authority, extras)
                }
                SyncLog.i(TAG, "The app's data opens again; the app ends, and this sync's retry starts it normally")
                endProcess(context)
            }
        }
        return true
    }

    /**
     * True while the app's data does not open: [screen], any screen of the app but the recovery screen, shows that one
     * instead, in the app's own task and alone there, so that Back leaves the app. Called right after super.onCreate();
     * the screen returns from its onCreate then.
     */
    fun showsInsteadOf(screen: Activity): Boolean {
        if (!active) return false
        SyncLog.i(TAG, "${screen.javaClass.simpleName} makes room for the recovery screen")
        screen.startActivity(RecoveryActivity.intent(screen))
        screen.finish()
        return true
    }

    /** On the start [restartApp] makes: whether the user started over, so that settings goes on to the sign-in. */
    const val EXTRA_SIGN_IN = "sign_in_after_start_over"

    @Volatile
    private var startedOver = false

    /** The user's own start-over is done ([StartOver]). */
    fun startedOver() {
        startedOver = true
    }

    /**
     * Ends the process and starts the app at its settings screen, for the recovery screen once the data opens again or the
     * user started over. The button for that says "Sign in again", so settings then opens the sign-in ([EXTRA_SIGN_IN]) and
     * not only its cards. On the main thread, with the screen on display: the two calls after each other, so that Android
     * starts the new task's screen in the next process.
     */
    fun restartApp(screen: Activity) {
        settle(screen)
        val start = Intent.makeRestartActivityTask(ComponentName(screen, SyncSettingsActivity::class.java)).putExtra(EXTRA_SIGN_IN, startedOver)
        screen.startActivity(start)
        Process.killProcess(Process.myPid())
    }

    /** Ends the process with nothing left to write. Never on the main thread. */
    private fun endProcess(context: Context) {
        FileLogController.flushNow()
        Thread.sleep(LOG_FLUSH_MS)
        settle(context)
        Process.killProcess(Process.myPid())
    }

    /** Settings written with apply() are on disk when this returns: a commit waits for the writes before it. */
    private fun settle(context: Context) {
        PreferenceManager.getDefaultSharedPreferences(context).edit().commit()
    }

    /** Counts the app's screens on display; registered by ProtonSyncApp in the recovery state only. */
    val screens: Application.ActivityLifecycleCallbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityStarted(activity: Activity) {
            synchronized(DataRecovery) { startedScreens++ }
        }

        override fun onActivityStopped(activity: Activity) {
            synchronized(DataRecovery) { startedScreens = (startedScreens - 1).coerceAtLeast(0) }
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }
}
