package me.proton.sync.settings

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.EditText
import androidx.activity.ComponentActivity
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import me.proton.sync.R
import me.proton.sync.SyncLog
import me.proton.sync.account.AccountSession
import me.proton.sync.account.LoginActivity
import me.proton.sync.account.LoginStepState
import me.proton.sync.api.SrpAuthHandler

/**
 * Debug builds' signin-screen verb (tools/debug/sync-debug.sh signin-screen, through
 * SyncSettingsActivity.handleDebugCommand): the settings screen's Add account button, pressed through its own listener,
 * opens the sign-in screen. A step then acts on that new screen from outside, through its views, so LoginActivity has no
 * debug code: keyboard focuses the password field and opens the keyboard, as a tap on the field does; error empties the
 * password field and presses Sign in, which stops at its own "enter username and password" message before any network
 * call; twofactor puts a made-up second-factor step into the screen's kept progress (LoginStepState) and recreates the
 * screen, as a dark-mode or font-size change does, then for [WATCH_MS] logs every recreation of the sign-in screen and
 * the step it shows after it (a rotation must log none: the screen handles it itself). Never types anything, presses
 * Sign in only on a sign-in screen this verb opened, at its first step (no code or mailbox password asked for), with the
 * password field empty, and keeps Verify switched off on the made-up step, so a tap cannot send a typed code either.
 * Logs focus and visibility only.
 */
internal object SignInScreenDebug {
    private const val TAG = "DebugCommand"
    /** How long the step waits for the sign-in screen to open. */
    private const val WAIT_MS = 10_000L
    /** Time for the screen to take the window focus, and then for the keyboard to come up. */
    private const val SETTLE_MS = 700L
    /** How long twofactor watches the sign-in screen's recreations. */
    private const val WATCH_MS = 60_000L
    /** The made-up account of the twofactor step. */
    private const val FIXTURE_ACCOUNT = "sync-fixture@example.com"

    private val handler = Handler(Looper.getMainLooper())

    /** Takes the step (keyboard, error, twofactor, or none) off [intent], arms it, and presses [addAccount]. */
    fun open(activity: AppCompatActivity, addAccount: View, intent: Intent) {
        val step = intent.getStringExtra("step")
        intent.removeExtra("step")
        if (step != null && step != "keyboard" && step != "error" && step != "twofactor" && step != "oldkey") {
            SyncLog.w(TAG, "signin_screen ignored: step must be keyboard, error, twofactor or oldkey, not '$step'")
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
            // The question of an account whose key has no salt; either button only logs and closes it.
            "oldkey" -> {
                me.proton.sync.account.StorePasswordDialog.show(
                    screen, store = { SyncLog.i(TAG, "signin_screen oldkey: Store pressed") }, cancel = { SyncLog.i(TAG, "signin_screen oldkey: Cancel pressed") }
                )
                SyncLog.i(TAG, "signin_screen oldkey: the question is shown")
            }
            "twofactor" -> {
                // Made up: no request was made for it, and none is sent, since Verify is never pressed.
                val state = ViewModelProvider(screen as ComponentActivity)[LoginStepState::class.java]
                state.pendingLoginResult = SrpAuthHandler.LoginResult(
                    session = AccountSession(FIXTURE_ACCOUNT, accessToken = "fixture", refreshToken = "fixture", uid = "fixture"),
                    requires2FA = true,
                    password = "fixture",
                )
                val watch = Recreations(screen.application)
                screen.application.registerActivityLifecycleCallbacks(watch)
                handler.postDelayed(watch, WATCH_MS)
                SyncLog.i(TAG, "signin_screen twofactor: a made-up second-factor step kept, recreating the screen; watching ${WATCH_MS / 1000} s")
                signIn.isEnabled = false
                screen.recreate()
            }
        }
    }

    /** Which step [screen] shows: its field groups' visibility. */
    private fun stepShown(screen: Activity): String {
        fun shown(id: Int) = screen.findViewById<View>(id)?.visibility == View.VISIBLE
        return "sign-in fields=${shown(R.id.login_fields)}, code fields=${shown(R.id.totp_fields)}, " +
            "mailbox fields=${shown(R.id.mailbox_password_fields)}"
    }

    /** True when [screen] holds the made-up second-factor step of the twofactor step. */
    private fun holdsFixture(screen: Activity): Boolean =
        ViewModelProvider(screen as ComponentActivity)[LoginStepState::class.java]
            .pendingLoginResult?.session?.accountName == FIXTURE_ACCOUNT

    /**
     * Logs every recreation of the sign-in screen (created again with its saved state) and the step it then shows. Verify
     * goes off only on the screen that holds the made-up step, and when the watch ends that step is removed and its screen
     * closed, so no later recreation brings it back with Verify on.
     */
    private class Recreations(private val application: Application) : Application.ActivityLifecycleCallbacks, Runnable {
        private var count = 0
        private val recreated = HashSet<Activity>()
        private var last: java.lang.ref.WeakReference<Activity>? = null

        /** The watch is over: the made-up step goes, with its screen. */
        override fun run() {
            application.unregisterActivityLifecycleCallbacks(this)
            val screen = last?.get()
            if (screen != null && !screen.isFinishing && !screen.isDestroyed && holdsFixture(screen)) {
                ViewModelProvider(screen as ComponentActivity)[LoginStepState::class.java].pendingLoginResult = null
                screen.finish()
            }
            SyncLog.i(TAG, "signin_screen twofactor: watch over, $count recreation(s) of the sign-in screen; made-up step closed")
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
            if (savedInstanceState != null && activity is LoginActivity) recreated.add(activity)
        }

        override fun onActivityResumed(activity: Activity) {
            if (!recreated.remove(activity)) return
            // The made-up step must not send a code typed into it: Verify stays off there (the screen leaves it alone
            // until a sign-in step of its own runs). Any other sign-in screen is left as it is.
            if (holdsFixture(activity)) {
                activity.findViewById<View>(R.id.btn_login)?.isEnabled = false
                last = java.lang.ref.WeakReference(activity)
            }
            count++
            val n = count
            handler.postDelayed({ SyncLog.i(TAG, "signin_screen twofactor: recreation $n, ${stepShown(activity)}") }, SETTLE_MS)
        }

        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) {
            recreated.remove(activity)
        }
    }
}
