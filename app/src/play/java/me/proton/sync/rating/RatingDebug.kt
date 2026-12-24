package me.proton.sync.rating

import android.content.Context
import android.content.Intent
import androidx.preference.PreferenceManager
import com.google.android.play.core.review.ReviewManager
import com.google.android.play.core.review.testing.FakeReviewManager
import me.proton.sync.SyncLog
import me.proton.sync.SyncPreferences
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Debug builds' rating command (SyncSettingsActivity.handleDebugCommand):
 *  - show logs what the decision goes by and what it would be. It changes nothing.
 *  - reset forgets the requests made, as a new install; the install's age and the syncs still count.
 *  - fake asks Google's own test class once, which shows nothing, whatever the rules say, as long as the screen is calm.
 *  - ask does the same with Google Play itself, which shows its card only for an app it installed, and not each time.
 * Both count as a request and as a try.
 */
internal object RatingDebug {

    private const val TAG = "DebugCommand"

    private val armed = AtomicBoolean(false)

    /** The stand-in a fake command armed, for one request, or null: ask Google. */
    fun takeArmed(context: Context): ReviewManager? = if (armed.getAndSet(false)) FakeReviewManager(context) else null

    fun run(context: Context, intent: Intent, state: RatingRules.State, look: (force: Boolean) -> Unit) {
        val mode = intent.getStringExtra("mode")
        intent.removeExtra("mode")
        val now = System.currentTimeMillis()
        when (mode) {
            "show" -> SyncLog.i(TAG, "rating show: ${describe(state, now)}")
            "reset" -> {
                PreferenceManager.getDefaultSharedPreferences(context).edit()
                    .remove(SyncPreferences.KEY_RATING_REQUESTS).remove(SyncPreferences.KEY_RATING_LAST_REQUEST).remove(SyncPreferences.KEY_RATING_LAST_TRY).apply()
                SyncLog.i(TAG, "rating reset: no request on record any more")
            }
            "fake", "ask" -> {
                armed.set(mode == "fake")
                SyncLog.i(TAG, "rating $mode: asks ${if (mode == "fake") "Google's test class" else "Google Play"} once the screen was calm for ${RatingCheck.CALM_MS / 1000} s")
                look(true)
            }
            else -> SyncLog.w(TAG, "rating ignored: give show, reset, fake or ask")
        }
    }

    /** Ages and counts only, never an account's name. */
    internal fun describe(state: RatingRules.State, nowMs: Long): String {
        fun age(ms: Long) = if (ms <= 0L) "never" else "${(nowMs - ms) / 3_600_000} h ago"
        val syncs = state.syncs.joinToString("; ") { "succeeded ${age(it.succeededMs)}, failed ${age(it.failedMs)}" + if (it.pausedUntilMs > nowMs) ", paused" else "" }
        val stops = (if (state.stopped) "subscription stops syncs; " else "") + (if (state.signIn) "sign-in needed; " else "") + "${state.questions} question(s) waiting; "
        return "installed ${age(state.installedMs)}; syncs: ${syncs.ifEmpty { "none" }}; $stops${state.requests} request(s), last ${age(state.lastRequestMs)}; " +
            "last try ${age(state.lastTryMs)}; ${RatingRules.whyNot(state, nowMs) ?: "due"}"
    }
}
