package me.proton.sync.settings

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.autofill.AutofillManager
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import me.proton.sync.R
import me.proton.sync.SyncLog
import me.proton.sync.account.CaptchaActivity
import me.proton.sync.account.LoginActivity
import me.proton.sync.account.VerificationPageMessage
import me.proton.sync.api.AuthInterceptor
import me.proton.sync.api.VerificationMethods

/**
 * Debug builds' signin-fixture verb (tools/debug/sync-debug.sh signin-fixture, through
 * SyncSettingsActivity.handleDebugCommand): a sign-in with made-up values whose own calls get canned answers on the
 * phone (AuthInterceptor.debugSignInScript), so nothing reaches Proton and no real account or password is involved.
 *  - session-limit: the sign-in is refused with Code 10406, the device limit, with an Error that holds a made-up
 *    sign-out link (it must not reach the log).
 *  - username-refused: the sign-in is refused with HTTP 422 Code 2001, "Invalid email address", as Proton refuses a
 *    name it does not let the account sign in with (B-046).
 *  - account-refused: the sign-in is refused with HTTP 422 Code 2011, an account that cannot sign in here (B-045).
 *  - app-version: refused with Code 5003, a version of the app Proton no longer takes (B-045).
 *  - old-account: the auth info names auth version 0 and no salt, as for an account whose password was never upgraded; the
 *    sign-in stops there by itself (B-045).
 *  - verify <methods> [<steps>]: Proton asks for a human verification (Code 9001) offering <methods>; the
 *    verification screen, if the sign-in screen opens it, plays <steps> as the page's messages
 *    (CaptchaActivity.debugPageScript, VerificationPageMessage.fixture) instead of loading Proton's page; the retry
 *    is answered as a refused verification (12087), after AuthInterceptor logged which answer it carried.
 *  - verify-twice <methods> [<steps>]: the same, and Proton asks again on the retry, so a second page opens (with the
 *    notice that Proton asks for one more), playing the steps left.
 *  - page <methods>: the same 9001, but the verification screen loads Proton's real page for the made-up challenge
 *    token, to see it as the app shows it (language, theme, embedded layout, its LOADED message). Type nothing there.
 *  - off: disarms both.
 * Opens the sign-in screen through the settings screen's Add account button, types the made-up username and a
 * password made up here, presses Sign in, and logs each message the sign-in screen shows for [WATCH_MS]. Then it closes
 * the screens it opened (the sign-in screen and a verification screen), so no later press or page answer there can
 * send the made-up sign-in to Proton, and disarms.
 */
internal object SignInFixtureDebug {
    private const val TAG = "DebugCommand"
    private const val WAIT_MS = 10_000L
    private const val SETTLE_MS = 700L
    private const val WATCH_MS = 60_000L
    private const val POLL_MS = 500L
    private const val SCRIPT_MS = 5 * 60_000L
    private const val FIXTURE_USERNAME = "sync-fixture@example.com"
    private const val FIXTURE_CHALLENGE = "fixture-hv-token"
    private val METHODS = Regex("[a-z-]{1,32}(,[a-z-]{1,32}){0,9}")

    private val handler = Handler(Looper.getMainLooper())

    /** The run being watched: a new run ends it first, so one run's watch never takes another run's screens. */
    private var current: Watch? = null

    fun run(activity: AppCompatActivity, addAccount: View, intent: Intent) {
        val mode = intent.getStringExtra("mode")
        val methods = intent.getStringExtra("methods")
        val steps = intent.getStringExtra("steps")
        listOf("mode", "methods", "steps").forEach { intent.removeExtra(it) }
        val first: String
        when (mode) {
            "off" -> {
                current?.end("signin_fixture off")
                disarm()
                SyncLog.i(TAG, "signin_fixture off: disarmed")
                return
            }
            "session-limit" -> first = sessionLimitBody()
            "username-refused" -> first = """{"Code":2001,"Error":"Invalid email address"}"""
            "account-refused" -> first = """{"Code":2011,"Error":"Account setup incomplete. Made-up text (signin-fixture)"}"""
            "app-version" -> first = """{"Code":5003,"Error":"This version of the app is no longer supported (signin-fixture)"}"""
            "old-account" -> first = """{"Code":1000,"Version":0,"Modulus":"x","ServerEphemeral":"x","SRPSession":"x"}"""
            "verify", "verify-twice", "page" -> {
                if (methods == null || !METHODS.matches(methods)) {
                    SyncLog.w(TAG, "signin_fixture $mode ignored: methods must be a comma list of method names, not '$methods'")
                    return
                }
                val script = steps?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
                val messages = script.map { step ->
                    VerificationPageMessage.fixture(step) ?: run {
                        SyncLog.w(TAG, "signin_fixture verify ignored: unknown page step '$step'")
                        return
                    }
                }
                if (mode == "page" && messages.isNotEmpty()) {
                    SyncLog.w(TAG, "signin_fixture page ignored: page loads Proton's page and plays no steps")
                    return
                }
                first = verificationBody(methods.split(','))
                // verify plays the fixture's page (even with no steps: then the page stays empty until Back);
                // page leaves the script unset, so the verification screen loads Proton's real page.
                CaptchaActivity.debugPageScript = if (mode != "page") ArrayDeque(messages) else null
            }
            else -> {
                SyncLog.w(TAG, "signin_fixture ignored: mode must be session-limit, username-refused, account-refused, app-version, old-account, verify, verify-twice, page or off, not '$mode'")
                return
            }
        }
        current?.end("a new signin_fixture run started")
        val script = AuthInterceptor.DebugSignInScript(first, System.currentTimeMillis() + SCRIPT_MS, twice = mode == "verify-twice", status = if (mode == "old-account") 200 else 422)
        AuthInterceptor.debugSignInScript = script
        val label = "$mode${methods?.let { " $it" } ?: ""}${steps?.let { " $it" } ?: ""}"
        val watch = Watch(activity.application, label, script, CaptchaActivity.debugPageScript)
        current = watch
        activity.application.registerActivityLifecycleCallbacks(watch)
        handler.postDelayed(watch.timeout, WAIT_MS)
        SyncLog.i(TAG, "signin_fixture ${watch.label}: armed; opening the sign-in screen through Add account")
        addAccount.performClick()
    }

    private fun disarm() {
        AuthInterceptor.debugSignInScript = null
        CaptchaActivity.debugPageScript = null
    }

    /** Disarms what one run armed, and nothing a later run armed meanwhile. */
    private fun disarm(script: AuthInterceptor.DebugSignInScript, page: ArrayDeque<String>?) {
        if (AuthInterceptor.debugSignInScript === script) AuthInterceptor.debugSignInScript = null
        if (page != null && CaptchaActivity.debugPageScript === page) CaptchaActivity.debugPageScript = null
    }

    /** Proton's 10406 shape, with a made-up sign-out link (Proton's own test fixture has the same form). */
    private fun sessionLimitBody(): String = JsonObject().apply {
        addProperty("Code", 10406)
        addProperty(
            "Error",
            "You have reached the maximum number of active sessions. Sign out of an existing session or upgrade your " +
                "plan. <a href=\"https://account.proton.me/lite?action=sign-out#token=fixture.not.a.real.token\">Manage account</a>",
        )
    }.toString()

    /** Proton's 9001 shape for [methods], its page on verify.proton.me with a made-up challenge token. */
    private fun verificationBody(methods: List<String>): String = JsonObject().apply {
        addProperty("Code", 9001)
        addProperty("Error", "Human verification required (signin-fixture)")
        add("Details", JsonObject().apply {
            addProperty("HumanVerificationToken", FIXTURE_CHALLENGE)
            add("HumanVerificationMethods", JsonArray().apply { methods.forEach { add(it) } })
            addProperty(
                "WebUrl",
                "https://${VerificationMethods.VERIFY_HOST}/?methods=${methods.joinToString(",")}&token=$FIXTURE_CHALLENGE",
            )
        })
    }.toString()

    /**
     * Waits for the sign-in screen this verb opens, signs in on it with the made-up values, then follows it (and any
     * screen Android recreates in its place) for [WATCH_MS], logging each message it shows, and disarms.
     */
    private class Watch(
        private val application: Application,
        val label: String,
        private val script: AuthInterceptor.DebugSignInScript,
        private val page: ArrayDeque<String>?,
    ) : Application.ActivityLifecycleCallbacks {
        private var screen: Activity? = null
        /** The verification screen the fixture's sign-in opened, closed with it at the end. */
        private var verification: Activity? = null
        private var signedIn = false
        private var lastShown: String? = null
        private var watchedFor = 0L

        val timeout = Runnable {
            if (!signedIn) end("no sign-in screen opened within ${WAIT_MS / 1000} s")
        }

        /** The press of Sign in once the screen has settled: removed when the run ends first. */
        private val press = Runnable { screen?.let { signIn(it) } }

        private val poll = object : Runnable {
            override fun run() {
                screen?.takeIf { !it.isDestroyed }?.let { shown(it) }
                watchedFor += POLL_MS
                if (watchedFor < WATCH_MS) handler.postDelayed(this, POLL_MS) else end("done watching")
            }
        }

        /**
         * Stops watching, closes the screens this run opened and disarms what it armed. Closed before disarming: a
         * press of Sign in or a page answer on a screen left open would send the made-up sign-in to Proton once the
         * canned answers stop.
         */
        fun end(why: String) {
            handler.removeCallbacks(poll)
            handler.removeCallbacks(timeout)
            handler.removeCallbacks(press)
            application.unregisterActivityLifecycleCallbacks(this)
            listOfNotNull(verification, screen).filter { !it.isFinishing && !it.isDestroyed }.forEach { it.finish() }
            disarm(script, page)
            if (current === this) current = null
            SyncLog.i(TAG, "signin_fixture $label: $why; its screens closed, disarmed")
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
            if (activity is CaptchaActivity && signedIn) {
                verification = activity
                return
            }
            if (activity !is LoginActivity) return
            // The first one opened by Add account, then any that Android recreates in its place (dark mode, language).
            if (screen == null && savedInstanceState == null) screen = activity
            else if (signedIn && savedInstanceState != null) screen = activity
        }

        override fun onActivityResumed(activity: Activity) {
            if (activity !== screen || signedIn) return
            handler.removeCallbacks(timeout)
            signedIn = true
            handler.postDelayed(press, SETTLE_MS)
            handler.postDelayed(poll, SETTLE_MS + POLL_MS)
        }

        private fun signIn(screen: Activity) {
            // Not for a run that ended, nor on a screen that is closing: nothing armed would answer it.
            if (current !== this || screen.isFinishing || screen.isDestroyed) return
            val username = screen.findViewById<EditText>(R.id.input_username)
            val password = screen.findViewById<EditText>(R.id.input_password)
            val button = screen.findViewById<View>(R.id.btn_login)
            if (username == null || password == null || button == null || !button.isEnabled) {
                SyncLog.w(TAG, "signin_fixture $label: not signed in, the screen is not at its first step with its fields usable")
                return
            }
            // Never offered to a password manager: an autofill service (Bitwarden on a test phone) asked to save the
            // made-up account once the screen closed. Out of autofill before typing, and its session cancelled after.
            username.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            password.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            username.setText(FIXTURE_USERNAME)
            // Made up here, never typed by anyone: the canned answers stop the sign-in before any proof is computed.
            password.setText("sfp-fixture-" + java.util.UUID.randomUUID())
            SyncLog.i(TAG, "signin_fixture $label: Sign in pressed with the made-up account")
            button.performClick()
            screen.getSystemService(AutofillManager::class.java)?.cancel()
        }

        /** Logs what [screen] shows when it changed: its message, and which step it is on. */
        private fun shown(screen: Activity) {
            val message = screen.findViewById<TextView>(R.id.text_error)
            val text = message?.takeIf { it.visibility == View.VISIBLE }?.text?.toString()
            fun visible(id: Int) = screen.findViewById<View>(id)?.visibility == View.VISIBLE
            val step = when {
                visible(R.id.totp_fields) -> "code step"
                visible(R.id.mailbox_password_fields) -> "mailbox password step"
                else -> "sign-in step"
            }
            val now = "$step: ${text?.let { "\"$it\"" } ?: "no message"}"
            if (now != lastShown) {
                lastShown = now
                SyncLog.i(TAG, "signin_fixture $label: the sign-in screen shows $now")
            }
        }

        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }
}
