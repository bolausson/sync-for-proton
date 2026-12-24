package me.proton.sync.account

import android.Manifest
import android.accounts.Account
import android.accounts.AccountAuthenticatorResponse
import android.accounts.AccountManager
import android.content.ContentResolver
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.View
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.activity.result.contract.ActivityResultContracts
import dagger.hilt.android.AndroidEntryPoint
import me.proton.sync.ProtonSyncApp
import me.proton.sync.crypto.SecureStorage
import me.proton.sync.api.KeySaltChoice
import me.proton.sync.api.SrpAuthHandler
import me.proton.sync.backup.BackupFlowController
import me.proton.sync.backup.ImportManager
import me.proton.sync.billing.SubscriptionManager
import me.proton.sync.db.SyncDatabase
import me.proton.sync.databinding.ActivityLoginBinding
import me.proton.sync.SyncConstants
import me.proton.sync.SyncLog
import me.proton.sync.SyncPreferences
import me.proton.sync.SyncScheduling
import me.proton.sync.SyncUtils
import me.proton.sync.R
import me.proton.sync.api.HumanVerification
import me.proton.sync.api.VerificationMethods
import me.proton.sync.api.ProtonApiError
import me.proton.sync.recovery.DataRecovery
import me.proton.sync.settings.AppDialogBuilder
import me.proton.sync.settings.SyncSettingsActivity
import javax.inject.Inject
import kotlinx.coroutines.*

/**
 * The setup chooser's positive button: "Start syncing" only when the subscription lets sync start,
 * "Continue" otherwise, because the choice is kept but nothing syncs until a subscription is active.
 */
internal fun setupChooserSaveLabel(syncAllowed: Boolean): Int =
    if (syncAllowed) R.string.setup_choose_save else R.string.btn_continue

@AndroidEntryPoint
class LoginActivity : AppCompatActivity() {

    @Inject lateinit var sessionManager: AccountSessionManager
    @Inject lateinit var srpAuthHandler: SrpAuthHandler
    @Inject lateinit var syncDatabase: SyncDatabase
    @Inject lateinit var subscriptionManager: SubscriptionManager
    @Inject lateinit var keyManager: me.proton.sync.crypto.KeyManager
    @Inject lateinit var apiClient: me.proton.sync.api.ProtonApiClient

    private lateinit var binding: ActivityLoginBinding
    private var accountAuthenticatorResponse: AccountAuthenticatorResponse? = null
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    /** Built in onCreate; drives the first-run "Import accounts & settings" restore. */
    private lateinit var backupController: BackupFlowController

    /** First-run only: true when this is an empty install (no accounts, not add/re-auth). */
    private var allowImport = false

    /**
     * SAF picker for restoring a `.sppbackup` before login. Registered as a property
     * initialiser so it exists before STARTED; the callback delegates to [backupController]
     * (assigned in onCreate, before any user tap can fire this).
     */
    private val importBackupLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null && ::backupController.isInitialized) backupController.startImport(uri) }

    /**
     * The sign-in's progress, in a ViewModel so that it outlives a recreation of this screen ([LoginStepState]): the
     * fields below read and write it there.
     */
    private val steps: LoginStepState by viewModels()

    /** Set while the second factor is asked for. */
    private var pendingLoginResult: SrpAuthHandler.LoginResult?
        get() = steps.pendingLoginResult
        set(value) { steps.pendingLoginResult = value }

    /** The step a verification on screen was asked for ([CaptchaRetry]), retried once it is answered. */
    private var captchaRetry: CaptchaRetry?
        get() = steps.captchaRetry
        set(value) { steps.captchaRetry = value }

    /** The request that asked ([SrpAuthHandler.CaptchaRequiredException.target]): the answer goes with it. */
    private var captchaTarget: HumanVerification.Target?
        get() = steps.captchaTarget
        set(value) { steps.captchaTarget = value }

    /**
     * Set when SRP + 2FA succeeded but the account is in legacy two-password mode and
     * we are now waiting for the user to enter their mailbox password. While non-null,
     * the sign-in button submits the mailbox password instead of restarting login.
     */
    private var pendingMailboxPasswordResult: SrpAuthHandler.LoginResult?
        get() = steps.pendingMailboxPasswordResult
        set(value) { steps.pendingMailboxPasswordResult = value }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        // Already signed in and neither adding an account nor re-authenticating: this screen only opens settings.
        @Suppress("DEPRECATION")
        val authenticatorResponse: AccountAuthenticatorResponse? =
            intent.getParcelableExtra(AccountManager.KEY_ACCOUNT_AUTHENTICATOR_RESPONSE)
        val existingAccounts = AccountManager.get(this).getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE)
        val isAddAccount = authenticatorResponse != null || intent.getBooleanExtra(SyncConstants.EXTRA_ADD_ACCOUNT, false)
        val isReauth = intent.getBooleanExtra(SyncConstants.EXTRA_REAUTH, false)
        val forwardToSettings = existingAccounts.isNotEmpty() && !isAddAccount && !isReauth
        // A restored language that waits (ImportManager.setPendingLanguage) while this screen stays: it replaced the
        // import's screen while the result dialog was up (a rotation), after a restore that brought no account or on
        // the add-account screen. Before super.onCreate, as in SyncSettingsActivity: on 12 and older AppCompat's
        // onCreate takes it in place, on 13 and later Android restarts this screen in it. A screen that opens settings
        // applies it in openSettings instead.
        if (!forwardToSettings) ImportManager.applyPendingLanguage(this)
        super.onCreate(savedInstanceState)
        if (DataRecovery.showsInsteadOf(this)) return
        // The Proton sessions this screen's sign-in creates and replaces (SignInSessions), over the app's singletons.
        steps.attach(applicationContext, apiClient, keyManager)
        binding = ActivityLoginBinding.inflate(layoutInflater)
        setContentView(binding.root)
        // The root takes the system bars and the keyboard as padding, as every screen does. Its one child,
        // login_scroll, then ends above the keyboard and scrolls a focused field into view when the keyboard
        // opens: NestedScrollView does that when its own height changes, and ignores its own padding when it
        // does. The design padding (login_screen_*) is the scrolling content's own, in activity_login.xml.
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }

        accountAuthenticatorResponse = authenticatorResponse

        binding.btnLogin.setOnClickListener { onButtonClick() }

        if (forwardToSettings) {
            openSettings()
            return
        }

        // Re-authenticating an account on this phone: its sign-in name already in the field (B-104). Only on a fresh
        // start: a restored screen keeps what the user typed.
        if (savedInstanceState == null) prefillReauthUsername(existingAccounts)

        // First-run restore: offer to import accounts + settings from a .sppbackup before
        // signing in. Shown whenever there are NO accounts yet (fresh install, or reached
        // via "Connect" from the empty-state after the last account was removed) — hidden
        // only when adding a further account to an existing set, or re-authenticating.
        // Prime use-case: migrating between the Play and direct builds, which are signed
        // with different keys and so can't update over each other.
        allowImport = existingAccounts.isEmpty() && !isReauth
        backupController = BackupFlowController(
            activity = this,
            sessionManager = sessionManager,
            keyManager = keyManager,
            syncDatabase = syncDatabase,
            subscriptionManager = subscriptionManager,
            onImportComplete = {
                // Fired when the "Import done" dialog is dismissed. If accounts now exist,
                // continue to settings; a settings-only restore leaves the user on the
                // login screen (the restored settings apply once they sign in).
                if (!isFinishing && !isDestroyed &&
                    AccountManager.get(this).getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE).isNotEmpty()
                ) {
                    openSettings()
                }
            },
        )
        binding.btnImportSettings.setOnClickListener { me.proton.sync.settings.FileDialogs.open(this, importBackupLauncher, arrayOf("*/*")) }
        binding.importRow.visibility = if (allowImport) View.VISIBLE else View.GONE
        // Not gated on anything: the whole point is that it works when login does not.
        // LogViewerActivity draws what the app has logged since it started (LogBuffer) and needs no account.
        binding.btnViewLogs.setOnClickListener {
            startActivity(Intent(this, me.proton.sync.settings.LogViewerActivity::class.java))
        }

        // A screen Android recreated (a change it does not handle itself: dark mode, font size, language) shows the step
        // it was on: the second factor or the mailbox password, kept in LoginStepState. A verification that was on screen
        // delivers its answer to this new screen, which still knows what to retry.
        restoreStep()

        // Request runtime permissions for contacts and calendar
        requestSyncPermissions()
    }

    /**
     * Settings in place of this screen, which finishes. A restored language that waits
     * (ImportManager.applyPendingLanguage: a restore from this screen, or one whose screen a rotation replaced) is
     * applied in between: after the finish, so Android does not restart this screen for it (a restarted sign-in screen
     * would open settings again), and before the start, so settings opens in it (Android takes an app's language when
     * it creates the screen's record). Without one, the usual order.
     *
     * Android 10 and 11 still restart a finishing screen that AppCompat restarts for a new language (12 and later skip
     * it), and that restart opens settings again from onCreate. So settings is started with CLEAR_TOP and SINGLE_TOP:
     * a second start reaches the settings screen already open (onNewIntent, which ignores a plain intent) instead of
     * stacking another one.
     *
     * ACTION_MAIN says that the app's icon led there, not a notification or a sign-in (rating.RatingRequest, 2.2.15).
     */
    private fun openSettings() {
        val settings = Intent(this, SyncSettingsActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .setAction(Intent.ACTION_MAIN)
        if (ImportManager.hasPendingLanguage(this)) {
            finish()
            ImportManager.applyPendingLanguage(this)
            startActivity(settings)
        } else {
            startActivity(settings)
            finish()
        }
    }

    private fun requestSyncPermissions() {
        val needed = mutableListOf<String>()
        val perms = mutableListOf(
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.WRITE_CONTACTS,
            Manifest.permission.READ_CALENDAR,
            Manifest.permission.WRITE_CALENDAR
        )
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        for (p in perms) {
            if (ContextCompat.checkSelfPermission(this, p) != PackageManager.PERMISSION_GRANTED) {
                needed.add(p)
            }
        }
        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), PERMISSION_REQUEST_CODE)
        }
    }

    /** Shows the step [steps] holds: the second factor, the mailbox password, or (nothing held) the sign-in fields. */
    private fun restoreStep() {
        when {
            // Recreated while the second factor was being sent (LoginStepState.secondFactorInFlight): start over.
            steps.secondFactorInFlight -> {
                steps.secondFactorInFlight = false
                resetToLogin(null)
            }
            pendingMailboxPasswordResult != null -> showMailboxPasswordInput()
            pendingLoginResult != null -> show2FAInput()
        }
    }

    private fun onButtonClick() {
        when {
            pendingMailboxPasswordResult != null -> submitMailboxPassword()
            pendingLoginResult != null -> submitTwoFactor()
            else -> performLogin()
        }
    }

    /** [afterVerification]: the retry of a sign-in Proton asked a verification for, whose solved token is pending. */
    private fun performLogin(afterVerification: Boolean = false) {
        val username = binding.inputUsername.text?.toString()?.trim() ?: ""
        val password = binding.inputPassword.text?.toString() ?: ""

        // A new sign-in starts without an answer solved for an earlier one and never sent (one whose step failed
        // before it reached the request the answer was for).
        if (!afterVerification) dropOwnPendings()

        if (username.isEmpty() || password.isEmpty()) {
            showError(getString(R.string.error_empty_credentials))
            return
        }

        // This sign-in's calls name the typed username, and its key rings (KeyManager) and verification marks are kept
        // under it until it finishes (its session is held by this screen only, SignInOwner). If an account of that name
        // was added with another sign-in, its key rings would be replaced by these and it would sign and encrypt with the
        // other Proton account's keys (AccountIdentity). Refuse before anything is sent.
        if (AccountIdentity.takenByOtherSignIn(storedUsernames(), username, username)) {
            SyncLog.w("LoginActivity", "Sign-in refused: an account with another sign-in is already named like the typed username")
            showError(getString(R.string.error_login_name_taken, username))
            return
        }

        setLoading(true)
        clearError()

        val created = java.util.concurrent.atomic.AtomicReference<AccountSession?>(null)
        scope.launch {
            // Set once finishLogin owns the screen. It fetches the keys in a coroutine of its own and resets
            // the controls on every way out; resetting them here as well re-enabled Sign in during that fetch,
            // and a second tap started a second sign-in whose tokens were stored over the first one's.
            var handedOff = false
            try {
                // A screen recreated while the sign-in runs cancels this coroutine, and a session Proton has just
                // created would be dropped with the result: it is ended unless it reached holdSession (finally below).
                val result = withContext(Dispatchers.IO) {
                    srpAuthHandler.login(username, password, steps.signInOwner).also { created.set(it.session) }
                }

                // Held by this screen for the sign-in's next calls (SignInOwner.session), never stored under the account:
                // the session it replaces (a re-authentication's) stays the account's until this sign-in finishes, and is
                // ended on Proton then; this one is ended if the sign-in does not finish.
                holdSession(result.session)
                created.set(null)

                SyncLog.d("LoginActivity", "Login result: requires2FA=${result.requires2FA}")
                if (result.requires2FA) {
                    pendingLoginResult = result
                    show2FAInput()
                } else {
                    SyncLog.d("LoginActivity", "Skipping 2FA, going straight to finishLogin")
                    finishLogin(result)
                    handedOff = true
                }
            } catch (e: SrpAuthHandler.CaptchaRequiredException) {
                launchCaptcha(e, CaptchaRetry.SignIn, "sign-in")
            } catch (e: SrpAuthHandler.Fido2OnlyException) {
                showError(getString(R.string.error_fido2_not_supported))
            } catch (e: SrpAuthHandler.AuthException) {
                // SrpAuthHandler has logged the status, Code and Error; the screen shows a
                // translated message chosen by those fields, never the exception's English text.
                SyncLog.i("LoginActivity", "Sign-in failed: ${SignInErrors.kindOf(e)}")
                showError(SignInErrors.message(this@LoginActivity, e))
            } catch (e: Exception) {
                SyncLog.e("LoginActivity", "Login error", e)
                showError(SignInErrors.message(this@LoginActivity, e))
            } finally {
                if (!handedOff) setLoading(false)
                created.getAndSet(null)?.let {
                    PendingSessionEnds.endRecorded(applicationContext, apiClient, it, "a sign-in the screen's recreation cancelled")
                }
            }
        }
    }

    private fun submitTwoFactor() {
        val totpCode = binding.inputTotp.text?.toString()?.trim() ?: ""
        val loginResult = pendingLoginResult

        if (totpCode.isEmpty() || totpCode.length != 6) {
            showError(getString(R.string.error_invalid_totp))
            return
        }

        if (loginResult == null) {
            showError(getString(R.string.error_login_failed))
            return
        }

        setLoading(true)
        clearError()

        scope.launch {
            // A verification Proton asks for here is answered on this screen; the call carries the screen's tag, so it
            // never marks the account for its syncs (AuthInterceptor).
            steps.secondFactorInFlight = true
            try {
                withContext(Dispatchers.IO) {
                    srpAuthHandler.submit2fa(loginResult.session, totpCode, steps.signInOwner)
                }
                pendingLoginResult = null
                // Don't setLoading(false) — finishLogin keeps the spinner
                finishLogin(loginResult)
                return@launch
            } catch (e: SrpAuthHandler.CaptchaRequiredException) {
                // Once the verification is answered, the screen asks for the current code, which goes with the answer.
                launchCaptcha(e, CaptchaRetry.TwoFactor(loginResult.session.accountName), "second factor")
            } catch (e: SrpAuthHandler.TwoFactorRejectedException) {
                // Proton rejected the code itself (Code 8002). Explicit rather than falling
                // through to the generic handler, which reaches the same string only by
                // accident of ordering, and says what the user can act on instead of a status.
                showError(getString(R.string.error_2fa_failed))
            } catch (e: SrpAuthHandler.AuthException) {
                if (SignInErrors.isSessionExpired(e)) {
                    resetToLogin(getString(R.string.error_session_expired))
                } else if (e.protonCode == ProtonApiError.CODE_TOKEN_INVALID ||
                    e.protonCode == ProtonApiError.CODE_SESSION_LIMIT_REACHED
                ) {
                    // Proton refused the verification sent with the code, or the account is at its device limit: either
                    // message asks to sign in again (a new code cannot help), so the screen goes back to the sign-in.
                    resetToLogin(SignInErrors.message(this@LoginActivity, e))
                } else {
                    showError(SignInErrors.message(this@LoginActivity, e, twoFactor = true))
                }
            } catch (e: CancellationException) {
                throw e // a recreation: the recreated screen reads secondFactorInFlight (restoreStep)
            } catch (e: Exception) {
                if (SignInErrors.isSessionExpired(e)) {
                    resetToLogin(getString(R.string.error_session_expired))
                } else {
                    showError(SignInErrors.message(this@LoginActivity, e, twoFactor = true))
                }
            } finally {
                // Not when a recreation cancelled the request: the recreated screen reads the mark (restoreStep).
                if (isActive) steps.secondFactorInFlight = false
            }
            setLoading(false)
        }
    }

    /**
     * After SRP + optional 2FA: fetch user keys, unlock key ring, finalize account.
     *
     * Branches on [AccountSession.passwordMode]:
     *  - `1` (single-password mode): the SRP login password also unlocks the keys, so
     *    `fetchAndUnlockUserKeys` is called immediately with `loginResult.password`.
     *  - `2` (legacy two-password mode): the SRP password will NOT unlock the keys.
     *    Show a separate mailbox-password prompt; on submit we re-call this method
     *    via [submitMailboxPassword] using the entered mailbox password.
     */
    private fun finishLogin(
        loginResult: SrpAuthHandler.LoginResult,
        unlockPassword: String? = null,
        progress: SrpAuthHandler.KeyReadProgress = SrpAuthHandler.KeyReadProgress(),
    ) {
        if (loginResult.session.passwordMode == 2 && unlockPassword == null) {
            // Two-password account, no mailbox password yet — prompt the user and wait.
            SyncLog.i("LoginActivity", "Two-password mode detected for ${loginResult.session.accountName}, prompting for mailbox password")
            pendingMailboxPasswordResult = loginResult
            setLoading(false)
            showMailboxPasswordInput()
            return
        }

        val effectivePassword = unlockPassword ?: loginResult.password
        setLoading(true)

        scope.launch {
            // Proton can ask for a human verification on this sign-in's own calls: answered on this screen; they carry
            // the screen's tag, so they never mark the account for its syncs (AuthInterceptor).
            try {
                val finalSession = withContext(Dispatchers.IO) {
                    srpAuthHandler.fetchAndUnlockUserKeys(loginResult.session, effectivePassword, progress, steps.signInOwner)
                }
                HumanVerification.clear(finalSession.accountName)
                dropOwnPendings()
                SyncLog.d("LoginActivity", "Login complete with keys for ${finalSession.accountName}")
                setLoading(false)
                val existing = resolveExistingAccount(finalSession)
                // A very old account: nothing is stored unless the user agrees (2.2.12, StorePasswordDialog), once per account on this phone.
                when {
                    !KeySaltChoice.storesTypedPassword(finalSession) || agreedToStore(existing) -> goOnWithKeys(finalSession, existing)
                    // Android's secure storage does not work now: the password itself is never stored without it.
                    !SecureStorage.works() -> declineToStore(finalSession, getString(R.string.error_store_password_unsafe))
                    else -> {
                        SyncLog.i("LoginActivity", "The user key of ${finalSession.accountName} has no salt; asking before the typed password is stored")
                        // The account read again at the answer: it can be removed in Android's settings while the question is open.
                        StorePasswordDialog.show(this@LoginActivity, store = { goOnWithKeys(finalSession, resolveExistingAccount(finalSession)) }) { declineToStore(finalSession, null) }
                    }
                }
            } catch (e: SrpAuthHandler.CaptchaRequiredException) {
                // Proton asked for a verification while the keys were read (user information, key salts or addresses),
                // right after the password was accepted: answer it and read them on (the session stays; no password is
                // asked for again).
                setLoading(false)
                launchCaptcha(e, CaptchaRetry.UserInfo(loginResult, unlockPassword, progress), "keys")
            } catch (e: SrpAuthHandler.KeyUnlockException) {
                // Wrong passphrase — for two-password mode, re-prompt; otherwise reset to login.
                setLoading(false)
                if (isPostQuantumKeyFailure(e)) {
                    // Not a password problem at all, so re-prompting would send the user round a
                    // loop that cannot succeed. Say what actually happened instead.
                    SyncLog.e("LoginActivity", "Key unlock failed: account uses post-quantum (v6) keys", e)
                    resetToLogin(getString(R.string.error_pqc_keys_unsupported))
                } else if (loginResult.session.passwordMode == 2) {
                    showError(getString(R.string.error_mailbox_password_wrong))
                    pendingMailboxPasswordResult = loginResult
                    showMailboxPasswordInput()
                } else {
                    SyncLog.w("LoginActivity", "Key unlock failed in single-password mode", e)
                    resetToLogin(getString(R.string.error_unlock_failed))
                }
            } catch (e: CancellationException) {
                // A recreation cancelled this read (dark mode, font size, language): the recreated screen goes on with the
                // shared step, and nothing here may reset it (a late reset ended the newer attempt that screen held).
                // A screen closed meanwhile let the attempt go (LoginStepState.onCleared) while its keys were still being
                // unlocked, which cannot be stopped: what the read put under the typed name after that is dropped now that
                // it has ended (2.2.10, review finding R6-1). Not while the attempt is held (a recreation).
                SignInKeyCopies.dropAfterCancelledReads(applicationContext, keyManager, steps.signInOwner.session, loginResult.session)
                throw e
            } catch (e: Exception) {
                // Before either reset: after 2FA or the mailbox password, nothing else re-enables the
                // controls, and the screen kept spinning with every field disabled.
                setLoading(false)
                if (SignInErrors.isSessionExpired(e)) {
                    resetToLogin(getString(R.string.error_session_expired))
                    return@launch
                }
                SyncLog.w("LoginActivity", "Key fetch failed (non-unlock error)", e)
                // Not "check your credentials": the password was already accepted, and this is a
                // user-info or network failure after it.
                resetToLogin(SignInErrors.message(this@LoginActivity, e))
            }
        }
    }

    /** The keys are open: signs [existing], an account of this phone, in again, or asks a new one's name. */
    private fun goOnWithKeys(session: AccountSession, existing: String?) {
        if (existing != null) onReauthComplete(session, existing) else showAliasDialog(session)
    }

    /** Whether [existing], an account of this phone, has its typed password stored already: its user agreed when it signed in before. */
    private fun agreedToStore(existing: String?): Boolean =
        existing != null && sessionManager.getPersistedSession(existing)?.let { KeySaltChoice.storesTypedPassword(it) } == true

    /**
     * The password a sign-in would have to store is not stored: back to the first step, with [message] if any, the attempt's session ended on Proton
     * and what was typed gone. Its keys go too when an account of this phone has the typed name, which resetToLogin takes for that account's own
     * (SignInKeyCopies): that account could not have opened them itself.
     */
    private fun declineToStore(session: AccountSession, message: String?) {
        SyncLog.i("LoginActivity", "The typed password is not stored; the sign-in ends")
        resetToLogin(message)
        binding.inputPassword.text?.clear()
        SyncUtils.forgetKeys(keyManager, session.accountName)
    }

    /**
     * Holds [session], a sign-in's own, in this screen for its next calls ([SignInSessions.hold]; only the screen's tag
     * if that is not set up, which [onCreate] always does first).
     */
    private fun holdSession(session: AccountSession) {
        val sessions = steps.signInSessions
        if (sessions != null) sessions.hold(session) else steps.signInOwner.hold(session)
    }

    /**
     * Answers [e], a 9001 on [retry]'s step: opens Proton's verification page when it offers a method the page completes
     * (VerificationMethods.decide), whose answer then goes with the request that asked ([e]'s target), retried by
     * [retry]'s step (see [onActivityResult]). Otherwise says why the sign-in cannot go on ([stopVerification]). An
     * answer solved for another request of this sign-in and not sent yet keeps waiting: a retry that runs the whole
     * sign-in again sends each answer with its own request.
     */
    private fun launchCaptcha(e: SrpAuthHandler.CaptchaRequiredException, retry: CaptchaRetry, step: String) {
        val methods = VerificationMethods.normalize(e.methods)
        val where = "$step: ${e.target.method} ${e.target.pathSuffix}"
        when (val decision = VerificationMethods.decide(methods, e.webUrl, e.token)) {
            is VerificationMethods.Decision.OpenPage -> {
                // Host only. The URL carries ?token=<HumanVerificationToken>, a bearer credential
                // for this login attempt, and this log is one users are asked to send to support.
                // Logging the full URL would hand that credential to whoever reads the log.
                SyncLog.i(
                    "LoginActivity",
                    "Human verification required ($where), opening Proton's verification page on " +
                        (runCatching { android.net.Uri.parse(decision.url).host }.getOrNull() ?: "(unknown host)") +
                        ": methods=[${VerificationMethods.printable(methods)}]"
                )
                captchaRetry = retry
                captchaTarget = e.target
                val intent = android.content.Intent(this, CaptchaActivity::class.java)
                intent.putExtra(CaptchaActivity.EXTRA_VERIFY_URL, decision.url)
                intent.putExtra(CaptchaActivity.EXTRA_TOKEN, e.token)
                // This sign-in already gave an answer: the page says Proton asks for one more, not that one failed.
                intent.putExtra(CaptchaActivity.EXTRA_AGAIN, steps.ownPendings.isNotEmpty())
                @Suppress("DEPRECATION")
                startActivityForResult(intent, CAPTCHA_REQUEST_CODE)
            }
            VerificationMethods.Decision.SessionApprovalOnly ->
                stopVerification(retry, where, methods, "only an approval on another device was offered",
                    getString(R.string.error_verification_session_approval))
            VerificationMethods.Decision.Unsupported -> {
                // Only what stopped the page goes in brackets (payment, or the methods it does not complete), never a
                // method the app shows; nothing when Proton sent no page at all.
                val blocking = VerificationMethods.blocking(methods, e.webUrl, e.token)
                stopVerification(retry, where, methods,
                    if (blocking.isEmpty()) "no verification page was sent" else "no method the page completes",
                    getString(R.string.error_verification_unsupported) +
                        (if (blocking.isEmpty()) "" else " (" + VerificationMethods.printable(blocking) + ")"))
            }
        }
    }

    /**
     * A 9001 the app cannot answer: [message] on the screen. After the sign-in step itself the session is past the
     * password (a second factor or the keys were asked for next) and the same request would only be asked again, so
     * the screen starts over at the sign-in. (A cancelled verification does so only while the keys are read; at the
     * second factor it keeps the code step, where a new code can be tried.)
     */
    private fun stopVerification(retry: CaptchaRetry, where: String, methods: List<String>, why: String, message: String) {
        SyncLog.w("LoginActivity", "Human verification required ($where) but not shown: $why; methods=[${VerificationMethods.printable(methods)}]")
        setLoading(false)
        if (retry is CaptchaRetry.SignIn) showError(message) else resetToLogin(message)
    }

    private fun showMailboxPasswordInput() {
        binding.loginFields.visibility = View.GONE
        binding.totpFields.visibility = View.GONE
        binding.mailboxPasswordFields.visibility = View.VISIBLE
        binding.importRow.visibility = View.GONE
        binding.btnLogin.text = getString(R.string.btn_unlock)
        binding.inputMailboxPassword.requestFocus()
    }

    private fun submitMailboxPassword() {
        val mailboxPassword = binding.inputMailboxPassword.text?.toString() ?: ""
        val loginResult = pendingMailboxPasswordResult

        if (mailboxPassword.isEmpty()) {
            showError(getString(R.string.error_mailbox_password_empty))
            return
        }

        if (loginResult == null) {
            showError(getString(R.string.error_login_failed))
            return
        }

        clearError()
        SyncLog.i("LoginActivity", "Mailbox password submitted for ${loginResult.session.accountName}, attempting key unlock")
        // Consume the pending state so the button routes correctly while we work.
        pendingMailboxPasswordResult = null
        finishLogin(loginResult, unlockPassword = mailboxPassword)
    }

    /**
     * True when key unlock failed because a key uses an OpenPGP algorithm the parser does not know.
     *
     * Proton's opt-in post-quantum protection (rolled out 2026) issues OpenPGP **v6** keys using
     * the RFC 9980 composite algorithms, whose IDs start at 30. When keys went through
     * BouncyCastle's OpenPGP layer, which defines none of those IDs, such a key ring failed to
     * PARSE, long before any passphrase was tried, as
     * `IOException: unknown signature key algorithm: 30` from `SignaturePacket.parseV6`.
     *
     * Keys now go through GopenPGP, which reads v6 keys, and key selection prefers a key GopenPGP
     * can parse (KeyManager.canParseKey). So this is a fallback that is not expected to match on
     * the current key path. It is kept so that such a failure, should one still occur, is not
     * reported as a wrong password.
     *
     * Matched on the message rather than the algorithm number so that the other composite IDs
     * (30-34 signatures, 35-36 KEM) are covered as Proton widens the rollout. Deliberately narrow:
     * a genuinely wrong passphrase throws from the decryption path with a different message and
     * must keep its existing handling.
     */
    private fun isPostQuantumKeyFailure(e: Throwable): Boolean {
        var current: Throwable? = e
        var depth = 0
        while (current != null && depth < 6) {
            val msg = current.message?.lowercase().orEmpty()
            if ("unknown signature key algorithm" in msg || "unknown public key algorithm" in msg ||
                "unknown pgp public key algorithm" in msg
            ) {
                return true
            }
            current = current.cause
            depth++
        }
        return false
    }

    /**
     * The account this sign-in re-authenticates, or null if it genuinely adds a new one.
     *
     * The test used to be `EXTRA_REAUTH && EXTRA_ACCOUNT_NAME != null`, and only one of the three
     * places that start a re-authentication ever set that boolean. The session-expired
     * notification, which is how nearly every re-authentication actually begins, set
     * EXTRA_ADD_ACCOUNT instead, and the authenticator's `getAuthToken` set neither. Both fell
     * through to the new-account path, so the user was asked to name an account they already had,
     * and accepting the offered default would have created a second account beside the first while
     * the first stayed signed out.
     *
     * The flag is no longer trusted on its own. An account already on the phone is decisive
     * whether or not the caller said so, which also means a caller added later cannot reintroduce
     * this by forgetting. Matching falls back to `proton_username` because the account name is
     * only ever whatever the user typed at setup and may have been renamed since, while the Proton
     * username is what they just signed in with.
     */
    private fun resolveExistingAccount(session: AccountSession): String? {
        val am = AccountManager.get(this)
        val accounts = am.getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE)
        if (accounts.isEmpty()) return null
        // The name extra says which account the CALLER had in mind. It does not say who just
        // signed in, and those can differ: the session-expired notification names one account
        // while the password manager fills another, or the user simply picks the wrong one. Taken
        // on trust, onReauthComplete would then store the signed-in account's tokens and keys onto
        // the named account's row - one Proton identity wearing another's name, syncing the wrong
        // person's calendar. So the named account is accepted only when it IS the identity that
        // signed in; a mismatch falls through to the username scan below rather than being trusted.
        // An account predating proton_username has none to compare, and is accepted as before.
        // "alice" and "alice@proton.me" count as the same identifier (AccountIdentity.canonical).
        fun isSameIdentity(account: android.accounts.Account): Boolean {
            val username = am.getUserData(account, "proton_username") ?: return true
            return AccountIdentity.sameSignIn(username, session.accountName)
        }
        intent.getStringExtra(EXTRA_ACCOUNT_NAME)?.let { named ->
            accounts.firstOrNull { it.name == named && isSameIdentity(it) }?.let { return it.name }
        }
        return accounts.firstOrNull {
            val username = am.getUserData(it, "proton_username")
            username != null && AccountIdentity.sameSignIn(username, session.accountName)
        }?.name
    }

    /**
     * The sign-in name of the account this screen re-authenticates ([EXTRA_ACCOUNT_NAME], which the account card's
     * Re-authenticate and the sign-in notification name), in the name field, with the cursor in the password field: the
     * proton_username it was added with, else its name when that is an address (the name setup offers), else nothing,
     * as a name the user chose says nothing about the sign-in. The field stays editable; resolveExistingAccount still
     * decides which account a sign-in belongs to.
     */
    private fun prefillReauthUsername(accounts: Array<android.accounts.Account>) {
        val named = intent.getStringExtra(EXTRA_ACCOUNT_NAME) ?: return
        val account = accounts.firstOrNull { it.name == named } ?: return
        val stored = AccountManager.get(this).getUserData(account, "proton_username")?.takeIf { it.isNotBlank() }
        val username = stored ?: account.name.takeIf { it.contains('@') }
        if (username == null) {
            SyncLog.i("LoginActivity", "Re-authentication: no sign-in name known for this account; the field stays empty")
            return
        }
        binding.inputUsername.setText(username)
        binding.inputPassword.requestFocus()
        SyncLog.i("LoginActivity", "Re-authentication: sign-in name filled in from " +
            (if (stored != null) "the one it was added with" else "the account's name"))
    }

    /** Each account on this phone by name, with the proton_username it was added with (null if it predates that). */
    private fun storedUsernames(): Map<String, String?> {
        val am = AccountManager.get(this)
        return am.getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE)
            .associate { it.name to am.getUserData(it, "proton_username") }
    }

    /**
     * Asks what to call the new account. [prefill] and [refusal] are set when the previous answer was refused: another
     * account already has that name, or it holds a colon (AccountIdentity.hasKeySeparator, 2.2.10).
     */
    private fun showAliasDialog(session: AccountSession, prefill: String? = null, refusal: String? = null) {
        val defaultName = if (session.accountName.contains("@")) {
            session.accountName
        } else {
            "${session.accountName}@proton.me"
        }

        val input = android.widget.EditText(this).apply {
            setText(prefill ?: defaultName)
            hint = defaultName
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PERSON_NAME
            setSelection(text.length)
        }
        val container = android.widget.FrameLayout(this).apply {
            val dp = (24 * resources.displayMetrics.density).toInt()
            setPadding(dp, (8 * resources.displayMetrics.density).toInt(), dp, 0)
            addView(input)
        }

        val message = getString(R.string.dialog_message_account_name)
        AppDialogBuilder(this)
            .setTitle(getString(R.string.dialog_title_account_name))
            .setMessage(if (refusal == null) message else refusal + "\n\n" + message)
            .setView(container)
            .setCancelable(false)
            .setPositiveButton(getString(R.string.btn_continue)) { _, _ ->
                val chosenName = input.text.toString().trim().ifEmpty { defaultName }
                // No colon in a new account's name (2.2.10): KeyManager keeps an account's rings under "<name>:...", where
                // a name with a colon reads as another account's (AccountIdentity.hasKeySeparator). Ask again.
                if (AccountIdentity.hasKeySeparator(chosenName)) {
                    showAliasDialog(session, prefill = chosenName, refusal = getString(R.string.error_display_name_colon))
                    return@setPositiveButton
                }
                // This dialog is only reached when no account on the phone is this sign-in
                // (resolveExistingAccount), so an account already called chosenName belongs to
                // another one, and onLoginComplete would provision this session over it. Ask again.
                if (AccountIdentity.takenByOtherSignIn(storedUsernames(), chosenName, session.accountName) ||
                    me.proton.sync.SyncUtils.isAddressBookOfAnother(android.accounts.AccountManager.get(this), chosenName, chosenName)
                ) {
                    showAliasDialog(session, prefill = chosenName, refusal = getString(R.string.error_account_name_taken, chosenName))
                    return@setPositiveButton
                }
                // Mark the name as user-chosen so the v1.3.97+ recovery prompt
                // skips this account.
                androidx.preference.PreferenceManager.getDefaultSharedPreferences(this)
                    .edit()
                    .putBoolean(SyncPreferences.displayNameUserChosenKey(chosenName), true)
                    .putBoolean(SyncPreferences.displayNameRecoveryOfferedKey(chosenName), true)
                    .apply()
                onLoginComplete(session, chosenName)
            }
            .show()
    }

    private fun onLoginComplete(session: AccountSession, displayName: String) {
        // Only an attempt this screen still holds is finished (2.2.5): one it let go meanwhile was ended on Proton, and
        // storing it would replace the account's working session with a dead one, and then end the working one too.
        if (steps.signInOwner.session?.uid != session.uid) {
            SyncLog.w("LoginActivity", "The sign-in's session was let go before it finished; starting over")
            resetToLogin(getString(R.string.error_session_expired))
            return
        }
        val protonUsername = session.accountName

        // The attempt with its keys and mailbox password, under the chosen name (a sign-in's own session is never
        // refreshed, so its tokens are the ones Proton gave it).
        val displaySession = session.copy(accountName = displayName)

        // Whether this sign-in ADDS an account or merely re-authenticates one that already
        // exists. It has to be read before provisioning, which creates the account, and it decides
        // everything below: a re-authentication must not be treated as a new setup.
        val isNewAccount = AccountManager.get(this)
            .getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE)
            .none { it.name == displayName }
        // The session an existing account of that name had STORED (one signing in again under its name), read before it
        // is replaced: ended on Proton after provisioning (SignInSessions.finish), never the new session. A new account
        // has none.
        val previous = if (isNewAccount) null else sessionManager.getPersistedSession(displayName)
        val previousRecord = steps.signInSessions?.recordReplaced(previous)
        // A new account's name starts with no keys in memory, as a renamed account's new name does
        // (ProtonSyncApp.renameParentAccount): no account has it, so keys held under it belong to none (a sign-in typed
        // with that name and abandoned, before the accounts listener's sweep came), and the account would start with them
        // in its ring. Never the typed name's, this sign-in's own (2.2.10, review finding R6-1; SignInKeyCopies).
        if (isNewAccount) SignInKeyCopies.dropUnderNewName(this, keyManager, displayName, protonUsername)

        // Provision the parent + address-book accounts, persist the session, enable sync,
        // and fire an immediate sync. Shared verbatim with backup import so the two paths
        // can never drift (see AccountProvisioner).
        me.proton.sync.backup.AccountProvisioner.provision(
            context = this,
            sessionManager = sessionManager,
            finalSession = displaySession,
            protonUsername = protonUsername,
            // For a NEW account both are false on purpose: nothing is copied to the phone until
            // the chooser below has an answer, because the app used to start pulling every contact
            // and every calendar the moment an account was added. A re-authentication is the
            // opposite situation. The account is already set up, the user already chose what to
            // sync, and the only reason they are here is that the session expired, so it keeps its
            // settings and syncs straight away.
            requestInitialSync = !isNewAccount,
            enableSync = false,
        )
        // The keys this sign-in unlocked under the name it was typed with, now that the account (called otherwise) has its
        // session: its syncs unlock their own from it. Unless an account here has that name (SignInKeyCopies).
        SignInKeyCopies.drop(this, keyManager, protonUsername, displayName, "sign-in finished")
        steps.signInSessions?.finish(displaySession, previous, previousRecord)

        val result = Bundle().apply {
            putString(AccountManager.KEY_ACCOUNT_NAME, displayName)
            putString(AccountManager.KEY_ACCOUNT_TYPE, ProtonSyncApp.ACCOUNT_TYPE)
        }
        android.widget.Toast.makeText(this, getString(R.string.toast_signed_in_as, displayName), android.widget.Toast.LENGTH_LONG).show()
        accountAuthenticatorResponse?.onResult(result)
        setResult(RESULT_OK)

        val goToSettings = {
            // Open settings instead of just closing
            startActivity(android.content.Intent(this, SyncSettingsActivity::class.java))
            finish()
        }
        // Only a new account is asked. Showing the chooser after a re-authentication asked somebody
        // to decide something they had already decided, on an account that was syncing perfectly
        // well a moment earlier, and reads as though signing in again had reset the whole thing.
        if (isNewAccount) askWhatToSync(displayName, goToSettings) else goToSettings()
    }

    /**
     * Asks which of the two sync types this account should use, before either has run.
     *
     * Both start unticked. That is the point: the first sync is now something the user chose rather
     * than something they discover afterwards, and somebody who only wants contacts never sees a
     * calendar appear on their phone. Dismissing without choosing leaves both off, which is safe,
     * recoverable, and clearly explained by the settings screen they land on next.
     *
     * Without an active subscription the button reads "Continue" instead of "Start syncing", and a
     * choice is followed by a message, closed with OK before the settings open, saying sync starts
     * once a subscription is active: the choice is kept, but the subscription gate stops every sync
     * until then.
     */
    private fun askWhatToSync(displayName: String, then: () -> Unit) {
        val account = android.accounts.Account(displayName, ProtonSyncApp.ACCOUNT_TYPE)
        val abAccount = android.accounts.Account(displayName, ProtonSyncApp.ACCOUNT_TYPE_ADDRESS_BOOK)
        val labels = arrayOf(getString(R.string.sync_contacts), getString(R.string.sync_calendar))
        val picked = booleanArrayOf(false, false)
        val syncAllowed = subscriptionManager.isSyncAllowed()
        AppDialogBuilder(this)
            .setTitle(R.string.setup_choose_title)
            .setMultiChoiceItems(labels, picked) { _, which, isChecked -> picked[which] = isChecked }
            .setCancelable(false)
            .setNeutralButton(R.string.setup_choose_none) { _, _ -> then() }
            .setPositiveButton(setupChooserSaveLabel(syncAllowed)) { _, _ ->
                if (picked[0]) {
                    me.proton.sync.backup.AccountProvisioner
                        .enableSyncFor(this, abAccount, SyncConstants.AUTHORITY_CONTACTS, displayName)
                }
                if (picked[1]) {
                    me.proton.sync.backup.AccountProvisioner
                        .enableSyncFor(this, account, SyncConstants.AUTHORITY_CALENDAR, displayName)
                }
                SyncLog.i(
                    "UserAction",
                    "Setup chooser for '$displayName': contacts=${picked[0]} calendar=${picked[1]}, " +
                        "subscription ${if (syncAllowed) "active" else "inactive"}"
                )
                if (!syncAllowed && (picked[0] || picked[1])) {
                    AppDialogBuilder.showMessage(this, R.string.setup_choose_saved_inactive, onClosed = then)
                } else {
                    then()
                }
            }
            .show()
    }

    private fun requestBatteryOptimizationExemption() {
        try {
            val pm = getSystemService(android.os.PowerManager::class.java)
            if (pm != null && !pm.isIgnoringBatteryOptimizations(packageName)) {
                val intent = android.content.Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = android.net.Uri.parse("package:$packageName")
                }
                startActivity(intent)
            }
        } catch (e: Exception) {
            SyncLog.w("LoginActivity", "Could not request battery optimization exemption: ${e.message}")
        }
    }

    private fun show2FAInput() {
        binding.loginFields.visibility = View.GONE
        binding.totpFields.visibility = View.VISIBLE
        binding.importRow.visibility = View.GONE
        binding.btnLogin.text = getString(R.string.btn_verify)
        binding.inputTotp.requestFocus()
    }

    private fun setLoading(loading: Boolean) {
        binding.progressBar.visibility = if (loading) View.VISIBLE else View.GONE
        binding.btnLogin.isEnabled = !loading
        binding.btnImportSettings.isEnabled = !loading
        binding.inputUsername.isEnabled = !loading
        binding.inputPassword.isEnabled = !loading
        binding.inputTotp.isEnabled = !loading
        binding.inputMailboxPassword.isEnabled = !loading
    }

    /**
     * Re-authentication completed — update the existing account's session without creating a new one.
     */
    private fun onReauthComplete(session: AccountSession, existingAccountName: String) {
        // Only an attempt this screen still holds is finished (2.2.5): one it let go meanwhile was ended on Proton, and
        // storing it would replace the account's working session with a dead one, and then end the working one too.
        if (steps.signInOwner.session?.uid != session.uid) {
            SyncLog.w("LoginActivity", "The sign-in's session was let go before it finished; starting over")
            resetToLogin(getString(R.string.error_session_expired))
            return
        }
        val account = Account(existingAccountName, ProtonSyncApp.ACCOUNT_TYPE)
        val accountManager = AccountManager.get(this)
        // The attempt with its keys and mailbox password, under the account's name (a sign-in's own session is never
        // refreshed, so its tokens are the ones Proton gave it).
        val updatedSession = session.copy(accountName = existingAccountName)
        // The session the account had STORED until now (the sign-in held its own in this screen only), read and recorded
        // before it is replaced: ended on Proton below (SignInSessions.finish), never the new one.
        val previous = sessionManager.getPersistedSession(existingAccountName)
        val previousRecord = steps.signInSessions?.recordReplaced(previous)
        sessionManager.storeSession(account, updatedSession)
        // The keys this sign-in unlocked under the name it was typed with, typed other than the account's name (a bare
        // username for its address): the account's syncs unlock their own from the session just stored. Unless an account
        // here has that name (SignInKeyCopies); a re-authentication changes no account, so the accounts listener's sweep
        // never came for them.
        SignInKeyCopies.drop(this, keyManager, session.accountName, existingAccountName, "re-authentication finished")
        // Only now, with the new session stored: a sync of the old one that failed meanwhile and paused the account or
        // asked it to sign in again is answered here, and one that fails later sees the old session replaced and stays
        // quiet (SyncUtils.savePostSyncResult). Cleared before the store, such a failure put both back after the sign-in.
        SyncUtils.clearSyncPause(this, existingAccountName)
        HumanVerification.clear(existingAccountName)
        // And the refusal of the old session's refresh token (B-023, 2.2.10): the new session has its own.
        me.proton.sync.api.SessionRefusals.clear(existingAccountName)
        // A "sign in again" notification of this account (session expired, keys locked, verification required) is
        // answered now, whichever way the user came here: the card's Re-authenticate leaves it up otherwise.
        SyncUtils.clearVerificationFailures(this, existingAccountName)
        ProtonSyncApp.cancelReLoginNotification(this, existingAccountName)
        steps.signInSessions?.finish(updatedSession, previous, previousRecord)

        SyncLog.i("LoginActivity", "Re-authentication complete, keys unlocked")

        // Trigger sync, as the user's own: with Android's automatic sync off it still runs, and is not retried
        // in the background if it fails
        val syncExtras = SyncScheduling.userSyncExtras(this, existingAccountName)
        val abAccount = Account(SyncUtils.addressBookAccountName(accountManager, account), ProtonSyncApp.ACCOUNT_TYPE_ADDRESS_BOOK)
        ContentResolver.requestSync(abAccount, SyncConstants.AUTHORITY_CONTACTS, syncExtras)
        ContentResolver.requestSync(account, SyncConstants.AUTHORITY_CALENDAR, syncExtras)

        android.widget.Toast.makeText(this, getString(R.string.toast_reauth_success), android.widget.Toast.LENGTH_LONG).show()
        startActivity(android.content.Intent(this, SyncSettingsActivity::class.java))
        finish()
    }

    /** Like [showError], for the next step's instruction rather than a failure: in the regular text colour. */
    private fun showInfo(message: String) {
        showError(message)
        binding.textError.setTextColor(ContextCompat.getColor(this, R.color.sfp_text_secondary))
    }

    private fun showError(message: String) {
        binding.textError.setTextColor(ContextCompat.getColor(this, R.color.sfp_danger))
        binding.textError.text = message
        binding.textError.visibility = View.VISIBLE
        // Under Sign in the message can sit behind the keyboard, or below the screen's edge at large font sizes:
        // scroll it into view once it is laid out (posted, so it runs after the layout this change asks for).
        val error = binding.textError
        error.post { error.requestRectangleOnScreen(android.graphics.Rect(0, 0, error.width, error.height), false) }
    }

    private fun clearError() {
        binding.textError.visibility = View.GONE
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != CAPTCHA_REQUEST_CODE) return
        val retry = captchaRetry
        val target = captchaTarget
        captchaRetry = null
        captchaTarget = null
        val captchaToken = data?.getStringExtra(CaptchaActivity.RESULT_TOKEN)
        // The method the page reported: the token's type for Proton. The verification screen returns only these.
        val tokenType = VerificationMethods.acceptedTokenType(data?.getStringExtra(CaptchaActivity.RESULT_TOKEN_TYPE))
        if (retry == null || target == null) {
            // The step to retry is gone: Android ended the app while the verification page was up (the user left to
            // read an emailed or texted code), and the sign-in's state lived in memory only. The verification screen
            // restored in the new process closes at once (CaptchaActivity); the sign-in starts over, and says why.
            SyncLog.w("LoginActivity", "A verification result arrived for a sign-in this screen no longer knows (the app was restarted); starting over")
            setLoading(false)
            resetToLogin(getString(R.string.error_signin_interrupted))
            return
        }
        if (resultCode != RESULT_OK || captchaToken == null || tokenType == null) {
            setLoading(false)
            if (retry is CaptchaRetry.UserInfo) {
                // The password (and any second factor or mailbox password) was already accepted and spent: the step
                // shown cannot be submitted again, so the screen starts over at the sign-in, consistently.
                resetToLogin(getString(R.string.error_captcha_cancelled))
            } else {
                showError(getString(R.string.error_captcha_cancelled))
            }
            return
        }
        // The answer goes with the request that asked, retried by its step, and with no other (HumanVerification).
        when (retry) {
            is CaptchaRetry.SignIn -> {
                SyncLog.i("LoginActivity", "Verification answered ($tokenType), retrying login")
                setPending(HumanVerification.solved(captchaToken, tokenType, target, accountName = null, owner = steps.signInOwner))
                performLogin(afterVerification = true)
            }
            is CaptchaRetry.UserInfo -> {
                SyncLog.i("LoginActivity", "Verification answered ($tokenType), reading the keys on from where Proton asked")
                setPending(HumanVerification.solved(captchaToken, tokenType, target, retry.loginResult.session.accountName, owner = steps.signInOwner))
                finishLogin(retry.loginResult, retry.unlockPassword, retry.progress)
            }
            is CaptchaRetry.TwoFactor -> {
                // The code typed before the verification may have expired while it was answered, and Proton refusing it
                // would use the answer up: the answer waits for the next code instead, which the user enters now.
                SyncLog.i("LoginActivity", "Verification answered ($tokenType), asking for the current second-factor code")
                setPending(HumanVerification.solved(captchaToken, tokenType, target, retry.accountName, owner = steps.signInOwner))
                setLoading(false)
                binding.inputTotp.text?.clear()
                show2FAInput()
                showInfo(getString(R.string.info_2fa_after_captcha))
            }
        }
    }

    /** Hands [solved] to the next request it answers (AuthInterceptor), as this screen's own ([LoginStepState.ownPendings]). */
    private fun setPending(solved: HumanVerification.Pending) {
        HumanVerification.addPending(solved)
        steps.ownPendings += solved
    }

    /** Drops the answers this screen set that still wait ([LoginStepState.ownPendings]): a new sign-in, or one finished. */
    private fun dropOwnPendings() {
        HumanVerification.dropPendings(steps.ownPendings)
        steps.ownPendings.clear()
    }

    override fun onDestroy() {
        super.onDestroy()
        // An answer this screen set and never sent is dropped when the screen finishes for good, in
        // LoginStepState.onCleared: there, whichever instance finishes it (one recreated into forwarding to settings too).
        scope.cancel()
    }

    /**
     * Back to the sign-in fields, with [message] shown (none: no message). An attempt past the password is over: it is
     * let go and its session ended on Proton ([SignInSessions.abandon]); the account's own session was never touched.
     */
    private fun resetToLogin(message: String?) {
        steps.signInSessions?.abandon("a sign-in attempt that went back to the first step")
        pendingLoginResult = null
        pendingMailboxPasswordResult = null
        binding.totpFields.visibility = View.GONE
        binding.mailboxPasswordFields.visibility = View.GONE
        binding.loginFields.visibility = View.VISIBLE
        binding.importRow.visibility = if (allowImport) View.VISIBLE else View.GONE
        binding.btnLogin.text = getString(R.string.btn_sign_in)
        binding.inputTotp.text?.clear()
        binding.inputMailboxPassword.text?.clear()
        if (message != null) showError(message) else clearError()
    }

    companion object {
        const val EXTRA_ACCOUNT_NAME = "extra_account_name"
        private const val CAPTCHA_REQUEST_CODE = 2001
        private const val PERMISSION_REQUEST_CODE = 1001
    }
}
