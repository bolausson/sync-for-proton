package me.proton.sync.settings

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.EditText
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import me.proton.sync.R
import me.proton.sync.SyncLog
import me.proton.sync.account.LoginActivity

/**
 * Debug builds' signin-screen verb (tools/debug/sync-debug.sh signin-screen, through
 * SyncSettingsActivity.handleDebugCommand): the settings screen's Add account button, pressed through its own listener,
 * opens the sign-in screen. A step then acts on that new screen from outside, through its views, so LoginActivity has no
 * debug code: keyboard focuses the password field and opens the keyboard, as a tap on the field does; error empties the
 * password field and presses Sign in, which stops at its own "enter username and password" message before any network
 * call. Never types anything, and presses Sign in only on a sign-in screen this verb opened, at its first step (no code
 * or mailbox password asked for), with the password field empty. Logs focus and visibility only.
 */
internal object SignInScreenDebug {
    private const val TAG = "DebugCommand"
    /** How long the step waits for the sign-in screen to open. */
    private const val WAIT_MS = 10_000L
    /** Time for the screen to take the window focus, and then for the keyboard to come up. */
    private const val SETTLE_MS = 700L

    private val handler = Handler(Looper.getMainLooper())

    /** Takes the step (keyboard, error, or none) off [intent], arms it, and presses [addAccount]. */
    fun open(activity: AppCompatActivity, addAccount: View, intent: Intent) {
        val step = intent.getStringExtra("step")
        intent.removeExtra("step")
        if (step != null && step != "keyboard" && step != "error") {
            SyncLog.w(TAG, "signin_screen ignored: step must be keyboard or error, not '$step'")
            return
        }
        if (step != null) {
            val watch = Watch(activity.application, step)
            activity.application.registerActivityLifecycleCallbacks(watch)
            handler.postDelayed(watch, WAIT_MS)
        }
        SyncLog.i(TAG, "signin_screen: opening the sign-in screen through Add account" + if (step != null) ", then $step" else "")
        addAccount.performClick()
    }

    /** Waits for the next sign-in screen created after it was armed, runs [step] on it once, and gives up after [WAIT_MS]. */
    private class Watch(private val application: Application, private val step: String) :
        Application.ActivityLifecycleCallbacks, Runnable {

        private var screen: Activity? = null

        /** The time is up: no sign-in screen of this verb came up. */
        override fun run() {
            application.unregisterActivityLifecycleCallbacks(this)
            SyncLog.w(TAG, "signin_screen $step: no sign-in screen opened within ${WAIT_MS / 1000} s")
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
            if (screen == null && savedInstanceState == null && activity is LoginActivity) screen = activity
        }

        override fun onActivityResumed(activity: Activity) {
            if (activity !== screen) return
            application.unregisterActivityLifecycleCallbacks(this)
            handler.removeCallbacks(this)
            handler.postDelayed({ act(activity, step) }, SETTLE_MS)
        }

        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }

    private fun act(screen: Activity, step: String) {
        if (screen.isFinishing || screen.isDestroyed) {
            SyncLog.w(TAG, "signin_screen $step: the sign-in screen closed first")
            return
        }
        val password = screen.findViewById<EditText>(R.id.input_password)
        val signIn = screen.findViewById<View>(R.id.btn_login)
        val laterStep = listOf(R.id.totp_fields, R.id.mailbox_password_fields)
            .any { screen.findViewById<View>(it)?.visibility == View.VISIBLE }
        if (password == null || signIn == null || laterStep || !password.isEnabled || !signIn.isEnabled) {
            SyncLog.w(TAG, "signin_screen $step: not done, the screen is not at its first step with its fields usable")
            return
        }
        when (step) {
            "keyboard" -> {
                password.requestFocus()
                WindowCompat.getInsetsController(screen.window, password).show(WindowInsetsCompat.Type.ime())
                handler.postDelayed({
                    val shown = ViewCompat.getRootWindowInsets(password)?.isVisible(WindowInsetsCompat.Type.ime())
                    SyncLog.i(
                        TAG,
                        "signin_screen keyboard: password field focused=${password.isFocused}, " +
                            "window focus=${screen.hasWindowFocus()}, keyboard shown=${shown ?: "unknown"}",
                    )
                }, SETTLE_MS)
            }
            "error" -> {
                // Empty, so the press stops at the message: performLogin returns before any call when a field is empty.
                password.setText("")
                signIn.performClick()
                val message = screen.findViewById<View>(R.id.text_error)
                SyncLog.i(
                    TAG,
                    "signin_screen error: Sign in pressed with the password field empty; " +
                        "message shown=${message?.visibility == View.VISIBLE}",
                )
            }
        }
    }
}
