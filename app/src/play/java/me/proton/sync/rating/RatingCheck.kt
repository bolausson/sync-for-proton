package me.proton.sync.rating

import android.app.Activity
import android.content.SharedPreferences
import com.google.android.gms.tasks.Task
import com.google.android.play.core.review.ReviewException
import com.google.android.play.core.review.ReviewManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import me.proton.sync.SyncPreferences
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * One look whether Google Play is to be asked for its rating card, and the request (2.2.15, B-112; [RatingRequester] says why and by which rules).
 * A request is Google's two calls: the first fetches what the card needs and shows nothing, the second may show the card. Only the second
 * counts as one of the [RatingRules.MOST_REQUESTS], and is noted before it is made: Google Play never says whether the card appeared.
 *
 * [state]: what [RatingRules] decides by, of now. [calm]: whether the screen is still in front with nothing over it, no sync runs and no question of
 * the app waits. It has to be so for [calmMs] in a row, so a dialog just closed is not followed by the card, and is asked again after Google's
 * first answer, which can take seconds. [google]: Google's library, or a debug build's stand-in.
 */
internal class RatingCheck(
    private val prefs: SharedPreferences,
    private val state: () -> RatingRules.State,
    private val google: () -> ReviewManager,
    private val log: (String) -> Unit,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val timeoutMs: Long = TIMEOUT_MS,
    private val calmMs: Long = CALM_MS,
    private val lookMs: Long = LOOK_MS,
    private val looks: Int = LOOKS,
) {
    private val running = AtomicBoolean(false)

    /** Whether [calm] held for [calmMs] in a row within [looks] looks, [lookMs] apart. */
    private suspend fun staysCalm(calm: () -> Boolean): Boolean {
        var calmFor = 0L
        repeat(looks) {
            if (!calm()) calmFor = 0L
            else if (calmFor >= calmMs) return true
            else calmFor += lookMs
            delay(lookMs)
        }
        return false
    }

    private fun due(force: Boolean) = force || try {
        RatingRules.whyNot(state(), nowMs()) == null
    } catch (e: Exception) {
        log("Google Play was not asked for its rating card: the app's state could not be read (${e.javaClass.simpleName})")
        false
    }

    /** Never throws but for a cancelled coroutine, and never asks twice at a time. [force]: a debug command's, whatever the rules say. */
    suspend fun run(activity: Activity, calm: () -> Boolean, force: Boolean = false) {
        // The wait is outside [running]: a screen that left and came back at once waits anew while its former wait still ends.
        if (!due(force) || !staysCalm(calm) || !due(force)) return
        if (!running.compareAndSet(false, true)) return
        try {
            prefs.edit().putLong(SyncPreferences.KEY_RATING_LAST_TRY, nowMs()).apply()
            val manager = google()
            val info = withTimeout(timeoutMs) { manager.requestReviewFlow().answer() }
            if (!calm()) {
                log("Google Play was not asked for its rating card: the screen was left or busy by then")
                return
            }
            val requests = prefs.getInt(SyncPreferences.KEY_RATING_REQUESTS, 0) + 1
            prefs.edit().putInt(SyncPreferences.KEY_RATING_REQUESTS, requests).putLong(SyncPreferences.KEY_RATING_LAST_REQUEST, nowMs()).apply()
            manager.launchReviewFlow(activity, info)
            log("Google Play was asked to offer its rating card (request $requests of ${RatingRules.MOST_REQUESTS}); whether it did, it never says")
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            log("Google Play was not asked for its rating card (no answer)")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("Google Play was not asked for its rating card (${if (e is ReviewException) "error ${e.errorCode}" else e.javaClass.simpleName})")
        } finally {
            running.set(false)
        }
    }

    private suspend fun <T> Task<T>.answer(): T = suspendCancellableCoroutine { waiting ->
        addOnCompleteListener(HERE) { task ->
            if (task.isSuccessful) waiting.resume(task.result)
            else waiting.resumeWithException(task.exception ?: IllegalStateException("no answer"))
        }
    }

    companion object {
        /** How long the screen has to be calm in a row, how often that is looked at, and how many times before this opening of it is given up. */
        const val CALM_MS = 5_000L
        const val LOOK_MS = 500L
        const val LOOKS = 120

        /** How long Google's first answer may take. */
        const val TIMEOUT_MS = 20_000L

        /** Runs a listener where the library calls it: it only wakes the coroutine. */
        private val HERE = Executor { it.run() }
    }
}
