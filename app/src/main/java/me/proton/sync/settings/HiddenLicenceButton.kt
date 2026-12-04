package me.proton.sync.settings

import android.app.Activity
import android.app.Application
import android.os.Bundle

/**
 * The subscription card's hidden Remove licence key button (direct version, the owner's request of 2026-12-03, for
 * support: take a subscription id off a phone so that it, or another one, can be entered again). [TAPS] taps on the
 * card's icon or its title, each at most [MAX_GAP_MS] after the one before, show it. It then stays shown until the app
 * is left, through rotations and visits to the app's other screens; once no screen of the app is on display any more
 * (Home, another app, the screen off), it is hidden again and takes [TAPS] taps again.
 *
 * Kept for the process, not for one screen, so that a recreated settings screen still shows it. [lifecycleCallbacks],
 * registered by ProtonSyncApp, tells when the app is left: no started activity, other than one stopped for a rotation.
 */
object HiddenLicenceButton {
    const val TAPS = 10
    const val MAX_GAP_MS = 3_000L

    /** Whether the card shows the button (it still needs a stored id: BillingUi.removeLicenceKeyLabel). */
    @Volatile
    var shown = false
        private set

    private var taps = 0
    private var lastTapMs = 0L
    private var startedActivities = 0

    /**
     * A tap on the card's icon or title at [nowMs] (a monotonic clock). True only for the tap that shows the button: the
     * [TAPS]th in a row, none more than [MAX_GAP_MS] after the one before. Taps while it is shown change nothing.
     */
    @Synchronized
    fun tap(nowMs: Long): Boolean {
        if (shown) return false
        taps = if (taps > 0 && nowMs - lastTapMs in 0..MAX_GAP_MS) taps + 1 else 1
        lastTapMs = nowMs
        if (taps < TAPS) return false
        taps = 0
        shown = true
        return true
    }

    /** The app was left: the button is hidden again, and the taps start over. */
    @Synchronized
    fun reset() {
        shown = false
        taps = 0
        lastTapMs = 0L
    }

    /** The app's started activities, counted to tell when it is left; registered once by ProtonSyncApp. */
    val lifecycleCallbacks: Application.ActivityLifecycleCallbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityStarted(activity: Activity) {
            synchronized(HiddenLicenceButton) { startedActivities++ }
        }

        override fun onActivityStopped(activity: Activity) {
            val none = synchronized(HiddenLicenceButton) {
                startedActivities = (startedActivities - 1).coerceAtLeast(0)
                startedActivities == 0
            }
            // A rotation stops the old screen before the new one starts: that is not leaving the app.
            if (none && !activity.isChangingConfigurations) reset()
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }
}
