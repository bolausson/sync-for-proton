package me.proton.sync.account

import android.content.Context
import androidx.lifecycle.ViewModel
import me.proton.sync.api.HumanVerification
import me.proton.sync.api.ProtonApiClient
import me.proton.sync.api.SessionRevoker
import me.proton.sync.api.SrpAuthHandler
import me.proton.sync.crypto.KeyManager

/**
 * The sign-in screen's progress, kept in memory while Android recreates the screen: the second-factor step, the
 * mailbox-password step and a human verification in progress, whose answer would otherwise arrive at a
 * screen that no longer knows what to retry. LoginActivity handles rotation and size changes itself (configChanges in
 * the manifest), so this covers the changes it does not handle: dark mode, font size, language. Never in saved state:
 * the sign-in result holds the password. Gone when the screen finishes, and with the process.
 */
internal class LoginStepState : ViewModel() {

    /** Set while the second factor is asked for: the sign-in result that waits for it. */
    var pendingLoginResult: SrpAuthHandler.LoginResult? = null

    /** Set while a two-password account's mailbox password is asked for. */
    var pendingMailboxPasswordResult: SrpAuthHandler.LoginResult? = null

    /** The step a verification on screen was asked for, retried once it is answered. */
    var captchaRetry: CaptchaRetry? = null

    /** The request that asked for that verification (SrpAuthHandler.CaptchaRequiredException.target): its answer goes with it. */
    var captchaTarget: HumanVerification.Target? = null

    /**
     * The solved verifications this screen set (HumanVerification.addPending): dropped when the screen finishes or a new
     * sign-in starts, if still unsent.
     */
    val ownPendings: MutableList<HumanVerification.Pending> = mutableListOf()

    /**
     * This screen, as the tag of its sign-in calls: an answer to one of them goes with this screen's retry only, and
     * after the password they go out with the attempt it holds (SignInOwner.session), never the account's own session.
     */
    val signInOwner = HumanVerification.SignInOwner()

    /** The Proton sessions this screen's sign-in creates and replaces ([SignInSessions]); set up by [attach]. */
    var signInSessions: SignInSessions? = null
        private set

    /**
     * Sets up [signInSessions] once, over this screen's tag, the API, the app's preferences and its keys ([appContext], the
     * application context: singletons only, nothing of a screen is kept; [keyManager], the app's, for the keys an abandoned
     * attempt leaves under the name it was typed with, SignInKeyCopies).
     */
    fun attach(appContext: Context, api: ProtonApiClient, keyManager: KeyManager) {
        if (signInSessions != null) return
        signInSessions = SignInSessions(
            owner = signInOwner,
            revoke = { session, why, record -> PendingSessionEnds.end(appContext, api, record, session, why) },
            remember = { PendingSessionEnds.remember(appContext, it) },
            unremember = { PendingSessionEnds.forget(appContext, it) },
            forgetKeys = { typedName -> SignInKeyCopies.drop(appContext, keyManager, typedName, finalName = null, "attempt abandoned") },
        )
    }

    /**
     * True while the second factor is being sent. A screen recreated meanwhile cancels that request, which Proton may
     * already have taken: it starts over at the sign-in instead of showing the code step again, whose next code would go
     * to a session past its second factor.
     */
    var secondFactorInFlight: Boolean = false

    /**
     * The screen finished for good (not a recreation): the solved verifications it set that still wait must not ride
     * along with a later request. Never another screen's: a second sign-in screen that only forwards to settings (the
     * launcher icon, while this one waits for the current second-factor code) dropped the token this one was waiting
     * with. Here rather than in onDestroy, which a recreated instance that forwards to settings reaches only after
     * Android has already cleared this state.
     */
    override fun onCleared() {
        HumanVerification.dropPendings(ownPendings)
        ownPendings.clear()
        // A sign-in that got past the password and never finished: the attempt is let go and its session ended on Proton
        // (the account's own session was never touched), and a copy of the keys it unlocked under the typed name dropped.
        signInSessions?.abandon("the sign-in screen closed before the sign-in finished")
    }
}

/**
 * The step Proton asked a human verification (a CAPTCHA, an emailed or texted code, ...) for, retried once it is
 * answered: the sign-in, the keys read after it (user information, key salts, addresses), or the second factor. Up to
 * 2.2.3 only the sign-in could ask, and a 9001 on the user information call ended the sign-in. Plain classes, never data classes: [UserInfo] holds the sign-in result,
 * password included, and the keys read so far, which a generated toString would print.
 */
internal sealed class CaptchaRetry {
    object SignIn : CaptchaRetry()

    /** The key reads, resumed at the request that asked ([progress]). */
    class UserInfo(
        val loginResult: SrpAuthHandler.LoginResult,
        val unlockPassword: String?,
        val progress: SrpAuthHandler.KeyReadProgress,
    ) : CaptchaRetry()

    class TwoFactor(val accountName: String) : CaptchaRetry()
}
