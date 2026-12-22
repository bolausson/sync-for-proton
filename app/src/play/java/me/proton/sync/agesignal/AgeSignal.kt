package me.proton.sync.agesignal

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.preference.PreferenceManager
import com.google.android.play.agesignals.AgeSignalsManager
import com.google.android.play.agesignals.AgeSignalsManagerFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import me.proton.sync.BuildConfig
import me.proton.sync.SyncLog
import java.lang.ref.WeakReference

/**
 * The Google Play version asks Google Play once for the age signal where a law requires it ([AgeSignalRequester],
 * [AgeSignalCheck]). This part connects the check to the app: when it runs, on which screen, and Google's library.
 *
 * The app counts as opened when one of its screens comes to the front. The check follows [AFTER_SCREEN_MS] later and off
 * the main thread, so it never slows or blocks the app's start, and [AgeSignalRules.isDue] makes all but the first of a day
 * end at once. Without Google Play the library answers with an error, which the check logs.
 */
object AgeSignal : AgeSignalRequester {

    private const val TAG = "AgeSignal"

    /** How long after a screen came to the front a check starts. */
    internal const val AFTER_SCREEN_MS = 2_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** The app's screen last in front. Weak, so that it never keeps a closed screen. */
    private val front = MutableStateFlow<WeakReference<Activity>?>(null)

    @Volatile
    private var check: AgeSignalCheck? = null

    override fun register(app: Application) {
        val check = AgeSignalCheck(
            prefs = PreferenceManager.getDefaultSharedPreferences(app),
            installedMs = { installedMs(app) },
            google = { library(app) },
            screen = { openScreen() },
            log = { SyncLog.i(TAG, it) },
        )
        this.check = check
        app.registerActivityLifecycleCallbacks(Screens(check))
    }

    override fun debugCommand(context: Context, intent: Intent) {
        if (BuildConfig.DEBUG) AgeSignalDebug.run(context, intent, installedMs(context), checkRunning = check?.isRunning == true)
    }

    /** Google's library, or once what the debug command armed in its place. */
    private fun library(app: Application): AgeSignalsManager =
        (if (BuildConfig.DEBUG) AgeSignalDebug.takeArmed() else null) ?: AgeSignalsManagerFactory.create(app)

    private fun installedMs(context: Context): Long =
        context.packageManager.getPackageInfo(context.packageName, 0).firstInstallTime

    /** The screen in front, or the next one when that has closed meanwhile (a rotation, Back). */
    private suspend fun openScreen(): Activity =
        front.mapNotNull { it?.get() }.first { !it.isFinishing && !it.isDestroyed }

    private class Screens(private val check: AgeSignalCheck) : Application.ActivityLifecycleCallbacks {

        override fun onActivityResumed(activity: Activity) {
            // The app's own screens only, not Google's purchase sheet or the library's own activity.
            if (activity !is AppCompatActivity) return
            front.value = WeakReference(activity)
            scope.launch {
                delay(AFTER_SCREEN_MS)
                check.run()
            }
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }
}
