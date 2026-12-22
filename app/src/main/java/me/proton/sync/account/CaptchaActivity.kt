package me.proton.sync.account

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.ServiceWorkerClient
import android.webkit.ServiceWorkerController
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.snackbar.Snackbar
import me.proton.sync.R
import me.proton.sync.SyncLog
import me.proton.sync.api.CaptchaHostPolicy
import me.proton.sync.api.VerificationMethods
import me.proton.sync.recovery.DataRecovery
import java.io.ByteArrayInputStream

/**
 * Shows Proton's human verification page (verify.proton.me) in a WebView and returns its answer: the token and its
 * type, the method the user completed (a CAPTCHA, a code sent by email or SMS, or one sent to the account's recovery
 * address or phone). The name stays from when only a CAPTCHA could be answered.
 *
 * Proton's contract for an app that holds the page (2.2.5, B-024; as Proton's Android Mail does it): the page is
 * opened with embed=true (LoginActivity, VerificationMethods.pageUrl), and the app gives it a JavaScript interface
 * named AndroidInterface. The page then sends every message to AndroidInterface.dispatch as a JSON string
 * ([VerificationPageMessage]): the answer, the notifications it no longer shows itself, close and load events. Up to
 * 2.2.4 the screen only caught the CAPTCHA frame's own token message, so an answer by email or SMS never reached the
 * app, and without embed=true the page redeemed a solved CAPTCHA itself before the app's retry used it.
 *
 * Hardened (1.6.18): the WebView is locked to the [CaptchaHostPolicy] allowlist over https only: the Intent URL is
 * re-validated, main-frame navigations and subresource requests are checked (both WebViewClient and the ServiceWorker
 * intercept path), and file and content access are off. The interface acts only while the main frame is still on the
 * page it opened ([VerificationMethods.isVerifyPage]); a link the page opens elsewhere goes to the browser. WebSocket
 * (wss:) handshakes are the one class WebView cannot intercept, but they can only be opened by already-running
 * allowlisted-origin script, so they add no new attack surface.
 *
 * An AppCompatActivity so its texts follow the app's language on Android 12 and older too.
 */
class CaptchaActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "Verification"
        const val EXTRA_VERIFY_URL = "verify_url"
        const val EXTRA_TOKEN = "token"
        const val RESULT_TOKEN = "captcha_token"

        /** The answer's token type: the method the page reported (VerificationMethods.PAGE_COMPLETES). */
        const val RESULT_TOKEN_TYPE = "token_type"

        /** True when this sign-in already gave an answer and Proton asks for one more: a notice says so. */
        const val EXTRA_AGAIN = "again"

        /**
         * Set by the first verification screen of this process. A screen Android recreates from saved state without it
         * belongs to a process that ended (the user left to read an emailed or texted code): the sign-in screen that
         * opened it lost the step to retry with the password, so an answer would only be thrown away. It closes at
         * once, and the sign-in screen says the sign-in was interrupted.
         */
        @Volatile private var createdInThisProcess = false

        /** How long a notification from the page counts as just shown: an ERROR right after it keeps its text. */
        private const val RECENT_NOTICE_MS = 3_000L

        /** Kept through a recreation: this screen plays the debug fixture's page and never loads Proton's. */
        private const val STATE_FIXTURE = "fixture"

        /** How long a notification from the page stays up. */
        private const val NOTIFICATION_MS = 6_000

        /** The debug fixture's pace: one page message every so often. */
        private const val FIXTURE_STEP_MS = 1_500L

        /**
         * The debug build's signin-fixture verify (SignInFixtureDebug): page messages this screen plays, one every
         * [FIXTURE_STEP_MS], instead of loading the page. A screen recreated meanwhile plays on with what is left.
         * Null unless that debug-only fixture set it; release builds have no code that sets it.
         */
        @Volatile var debugPageScript: ArrayDeque<String>? = null
    }

    /**
     * Monotonic start of the verification screen. Elapsed times matter here: the
     * field report that prompted this instrumentation said the puzzle took several
     * minutes and then failed, and without timings a log cannot tell a slow load
     * apart from a user who walked away.
     */
    private var openedAt = 0L

    /** Set once the page hands us an answer, so [onDestroy] can tell answered from abandoned. */
    private var solved = false

    private var webView: WebView? = null

    /** The host of the page this screen opened: the interface acts only while the main frame is on it. */
    private var loadedHost: String? = null

    /** True while this screen plays the debug fixture's page instead of loading Proton's. */
    private var fixture = false

    /** True once the page this screen opened has finished loading: later main-frame links go to the browser. */
    private var pageShown = false

    /** The page's last notification text and when it came, for an ERROR that follows it. */
    private var lastNotice: String? = null
    private var lastNoticeAt = 0L

    private val handler = Handler(Looper.getMainLooper())

    private fun sinceOpened(): String =
        if (openedAt == 0L) "?" else "${(SystemClock.elapsedRealtime() - openedAt) / 1000}s"

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (DataRecovery.showsInsteadOf(this)) return

        val verifyUrl = intent.getStringExtra(EXTRA_VERIFY_URL)
        val token = intent.getStringExtra(EXTRA_TOKEN)

        if (verifyUrl == null || token == null) {
            finish()
            return
        }

        val restarted = savedInstanceState != null && !createdInThisProcess
        createdInThisProcess = true
        if (restarted) {
            SyncLog.w(TAG, "Verification screen restored after the app was restarted; the sign-in has to start over, so it closes")
            setResult(RESULT_CANCELED)
            finish()
            return
        }

        // Never trust the Intent extra: re-validate the URL before creating any
        // WebView. Finishing without RESULT_OK lands in LoginActivity's existing
        // cancelled handling.
        if (!CaptchaHostPolicy.isAllowedUrl(verifyUrl)) {
            SyncLog.w(TAG, "Verification blocked: refusing to load non-allowlisted verification URL")
            finish()
            return
        }

        fixture = savedInstanceState?.getBoolean(STATE_FIXTURE) ?: (debugPageScript != null)
        openedAt = SystemClock.elapsedRealtime()
        loadedHost = Uri.parse(verifyUrl).host
        SyncLog.i(TAG, "Verification screen opened (host=$loadedHost)")

        val webView = WebView(this)
        this.webView = webView
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        // The verify page needs nothing beyond https + JS + DOM storage — turn the
        // rest off so page content cannot reach local files or downgrade to http.
        webView.settings.allowFileAccess = false
        webView.settings.allowContentAccess = false
        @Suppress("DEPRECATION")
        webView.settings.allowFileAccessFromFileURLs = false
        @Suppress("DEPRECATION")
        webView.settings.allowUniversalAccessFromFileURLs = false
        webView.settings.setGeolocationEnabled(false)
        webView.settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        // Practically transparent, as Proton's Android Mail sets it: the embedded page draws no background of its own, so
        // without this its dark theme showed dark fields on the WebView's default white. The screen's own (themed)
        // background shows through instead. Not fully transparent: Android Mail keeps an alpha of 1, which some
        // WebView versions need to draw the page at all.
        webView.setBackgroundColor(Color.argb(1, 255, 255, 255))

        // Service-worker fetches bypass WebViewClient.shouldInterceptRequest, so apply
        // the same allowlist to them (API 24+; the controller is process-global, which
        // is fine — this verification WebView is the app's only WebView).
        try {
            ServiceWorkerController.getInstance().setServiceWorkerClient(object : ServiceWorkerClient() {
                override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? {
                    val url = request.url
                    if (url.scheme?.lowercase() == "https" && CaptchaHostPolicy.isAllowedHost(url.host)) {
                        return null
                    }
                    SyncLog.w(TAG, "Verification blocked service-worker request to ${url.host}")
                    return WebResourceResponse(
                        "text/plain", "utf-8", 403, "Blocked by captcha host allowlist",
                        emptyMap(), ByteArrayInputStream(ByteArray(0))
                    )
                }
            })
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not install service-worker allowlist: ${e.javaClass.simpleName}")
        }

        // Before the page loads: the page decides at start-up, from whether this object exists, to send its messages
        // here (packages/shared/lib/broadcast/broadcast.ts).
        webView.addJavascriptInterface(PageBridge(), "AndroidInterface")

        webView.webViewClient = object : WebViewClient() {
            // Log each allowed host once so a diagnostic log shows exactly what a
            // live challenge loads — field evidence if the allowlist ever needs widening.
            private val seenHosts = mutableSetOf<String>()

            /**
             * Main-frame failure for the current navigation, so [onPageFinished] does not
             * cheerfully report "page loaded" straight after a load error. WebView calls
             * onPageFinished even for a failed page, and a log that says both is worse than
             * one that says neither.
             */
            private var mainFrameError: String? = null

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                mainFrameError = null
            }

            // Main-frame navigations and redirects: stay on allowlisted hosts. Once the page is shown, a link to
            // another host (a help page, Proton's support) opens in the browser, as Proton's Android Mail does, so the
            // verification stays on screen instead of being replaced.
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url ?: return false
                val allowed = url.scheme?.lowercase() == "https" && CaptchaHostPolicy.isAllowedHost(url.host)
                if (!allowed) {
                    SyncLog.w(TAG, "Verification blocked navigation to ${url.scheme}://${url.host}")
                    return true // block
                }
                if (pageShown && request.isForMainFrame && !url.host.equals(loadedHost, ignoreCase = true)) {
                    openInBrowser(url)
                    return true
                }
                return false // allow
            }

            // Every resource load (frames, scripts, XHR, images) — the primary control.
            // Runs on a WebView worker thread; keep it cheap and thread-safe.
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val url = request?.url ?: return null
                val host = url.host
                if (url.scheme?.lowercase() == "https" && CaptchaHostPolicy.isAllowedHost(host)) {
                    if (host != null && synchronized(seenHosts) { seenHosts.add(host) }) {
                        SyncLog.d(TAG, "Verification loading from allowed host: $host")
                    }
                    return null // allow default loading
                }
                SyncLog.w(TAG, "Verification blocked request to ${url.scheme}://$host")
                return WebResourceResponse(
                    "text/plain", "utf-8", 403, "Blocked by captcha host allowlist",
                    emptyMap(), ByteArrayInputStream(ByteArray(0))
                )
            }

            // Load failures were previously invisible: a resource that stalls or 404s
            // produced no log at all, so a challenge that took minutes and then failed
            // left no trace. Requests our own allowlist rejected are skipped here because
            // shouldInterceptRequest already logged them, so anything that reaches these
            // two handlers is a genuine network or Proton-side failure.
            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                super.onReceivedError(view, request, error)
                val url = request?.url ?: return
                if (!CaptchaHostPolicy.isAllowedHost(url.host)) return
                val what = if (request.isForMainFrame) "page" else "resource"
                val detail = "${error?.errorCode}: ${error?.description}"
                if (request.isForMainFrame) mainFrameError = detail
                SyncLog.w(TAG, "Verification $what load failed after ${sinceOpened()}: ${url.host} ($detail)")
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?
            ) {
                super.onReceivedHttpError(view, request, errorResponse)
                val url = request?.url ?: return
                if (!CaptchaHostPolicy.isAllowedHost(url.host)) return
                val what = if (request.isForMainFrame) "page" else "resource"
                SyncLog.w(
                    TAG,
                    "Verification $what HTTP ${errorResponse?.statusCode} from ${url.host} after ${sinceOpened()}"
                )
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                val host = Uri.parse(url).host
                val failure = mainFrameError
                if (failure != null) {
                    SyncLog.w(TAG, "Verification page finished WITH ERROR after ${sinceOpened()} ($host): $failure")
                } else {
                    SyncLog.i(TAG, "Verification page loaded after ${sinceOpened()} ($host)")
                    if (host.equals(loadedHost, ignoreCase = true)) pageShown = true
                }
            }
        }

        setContentView(webView)
        // The content frame takes the system bars and the keyboard as padding, so the page and a notification shown
        // over it (a Snackbar, which sits in that frame) both stay clear of them.
        val content = findViewById<ViewGroup>(android.R.id.content)
        ViewCompat.setOnApplyWindowInsetsListener(content) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }

        // The page in the app's language (language and region) and dark or light, as the app shows itself.
        val shownUrl = VerificationMethods.withPageLook(
            verifyUrl,
            languageTag = VerificationMethods.pageLanguageTag(resources.configuration.locales[0]),
            dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES,
        )
        // Proton asked again within this sign-in (each request gets its own verification): said so, so the second page
        // does not read as the first answer having failed.
        if (savedInstanceState == null && intent.getBooleanExtra(EXTRA_AGAIN, false)) {
            showNotice(getString(R.string.info_verification_again))
        }
        if (fixture) {
            SyncLog.i(TAG, "signin-fixture: would load ${VerificationMethods.withTokenHidden(shownUrl)}; playing the fixture's page instead")
            handler.postDelayed(::playFixtureStep, FIXTURE_STEP_MS)
        } else {
            webView.loadUrl(shownUrl)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_FIXTURE, fixture)
    }

    /**
     * The page's messages arrive here, on a WebView thread: handed to the main thread. Anything else that runs script
     * on the page (a frame of the allowlist) can call it too, which is why [onPageMessage] checks where the main frame
     * is and what the message holds, and why a forged answer only reaches Proton, which refuses it.
     */
    private inner class PageBridge {
        @JavascriptInterface
        fun dispatch(message: String?) {
            if (message == null || message.length > VerificationPageMessage.MAX_CHARS) return
            runOnUiThread { onPageMessage(message) }
        }
    }

    private fun onPageMessage(json: String) {
        if (isFinishing || isDestroyed || solved) return
        if (!fixture && !VerificationMethods.isVerifyPage(webView?.url, loadedHost)) {
            SyncLog.w(TAG, "Verification message ignored: the page is no longer the one this screen opened")
            return
        }
        when (val message = VerificationPageMessage.parse(json)) {
            is VerificationPageMessage.Message.Success -> {
                solved = true
                // The type only: an email or SMS answer holds the address or phone number.
                SyncLog.i(TAG, "Verification answered after ${sinceOpened()}: type=${message.type}")
                val result = Intent()
                result.putExtra(RESULT_TOKEN, message.token)
                result.putExtra(RESULT_TOKEN_TYPE, message.type)
                setResult(RESULT_OK, result)
                finish()
            }
            is VerificationPageMessage.Message.Unusable -> {
                SyncLog.w(TAG, "Verification answer not usable (${message.reason}); the page is shown again to choose another way")
                showNotice(getString(R.string.error_verification_result_unusable))
                if (fixture) SyncLog.i(TAG, "signin-fixture: would reload the page") else webView?.reload()
            }
            is VerificationPageMessage.Message.Notification -> {
                // Its kind only: Proton's text can hold the address or phone number the user typed.
                SyncLog.i(TAG, "Verification page notification (${message.kind}) shown")
                lastNotice = message.text
                lastNoticeAt = SystemClock.elapsedRealtime()
                showNotice(message.text)
            }
            VerificationPageMessage.Message.Close -> {
                SyncLog.i(TAG, "Verification page closed after ${sinceOpened()}")
                setResult(RESULT_CANCELED)
                finish()
            }
            is VerificationPageMessage.Message.Error -> {
                SyncLog.w(TAG, "Verification page could not go on after ${sinceOpened()} (status=${message.status}, code=${message.code}); offering a reload")
                showRetryNotice()
            }
            VerificationPageMessage.Message.Loaded ->
                SyncLog.i(TAG, "Verification page ready after ${sinceOpened()}")
            VerificationPageMessage.Message.Ignored -> Unit
        }
    }

    /** A message over the page: the page leaves its notifications to the app that holds it. */
    private fun showNotice(text: String) {
        val view = webView ?: return
        Snackbar.make(view, text, NOTIFICATION_MS).setTextMaxLines(5).show()
    }

    /**
     * The page could not go on (ERROR): a notice that stays, with Retry, which reloads the page (the page keeps a failed
     * request cached, so only a reload tries again), as Proton's Android Mail offers. Back still cancels. A notification
     * the page sent just before keeps its text in the notice, which would otherwise replace it.
     */
    private fun showRetryNotice() {
        val view = webView ?: return
        val recent = lastNotice?.takeIf { SystemClock.elapsedRealtime() - lastNoticeAt <= RECENT_NOTICE_MS }
        val text = listOfNotNull(recent, getString(R.string.error_verification_page_failed)).joinToString("\n")
        Snackbar.make(view, text, Snackbar.LENGTH_INDEFINITE)
            .setTextMaxLines(6)
            .setAction(R.string.btn_retry) {
                SyncLog.i(TAG, "Verification page reloaded after an error")
                if (fixture) SyncLog.i(TAG, "signin-fixture: would reload the page") else webView?.reload()
            }
            .show()
    }

    /** A link the page opened to another host, in the browser: the verification stays on this screen. */
    private fun openInBrowser(url: Uri) {
        SyncLog.i(TAG, "Verification page link to ${url.host} opened in the browser")
        try {
            startActivity(Intent(Intent.ACTION_VIEW, url).addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (e: ActivityNotFoundException) {
            SyncLog.w(TAG, "No browser to open the verification page's link")
        }
    }

    /** The debug fixture's next page message ([debugPageScript]), then the one after it. */
    private fun playFixtureStep() {
        if (isFinishing || isDestroyed) return
        val step = debugPageScript?.removeFirstOrNull()
        if (step == null) {
            debugPageScript = null
            SyncLog.i(TAG, "signin-fixture: the fixture's page has no more messages")
            return
        }
        SyncLog.i(TAG, "signin-fixture: page message ${VerificationPageMessage.parse(step)}")
        onPageMessage(step)
        if (!isFinishing) handler.postDelayed(::playFixtureStep, FIXTURE_STEP_MS)
    }

    /**
     * Closing without an answer is the most common real-world outcome (back button, or the
     * challenge never completing) and used to leave no trace at all, so a support log
     * showed the screen opening and then simply stopped. Logging the elapsed time here is
     * what separates "gave up after 4 seconds" from "fought it for nine minutes".
     */
    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        if (!solved && openedAt != 0L) {
            // A recreation (dark mode, font size, language) reloads the page in the new screen: not a close.
            if (isChangingConfigurations) SyncLog.i(TAG, "Verification screen recreated after ${sinceOpened()}; the page loads again")
            else SyncLog.w(TAG, "Verification screen closed WITHOUT an answer after ${sinceOpened()}")
        }
        webView?.let {
            (it.parent as? ViewGroup)?.removeView(it)
            it.destroy()
        }
        webView = null
        super.onDestroy()
    }
}
