package me.proton.sync.agesignal

import android.app.Activity
import android.content.SharedPreferences
import com.google.android.gms.tasks.Task
import com.google.android.play.agesignals.AgeSignalsAccessRequest
import com.google.android.play.agesignals.AgeSignalsManager
import com.google.android.play.agesignals.AgeSignalsRequest
import com.google.android.play.agesignals.ApplicableAgeFeaturesRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The Google Play version's check for the age signal, at most once a day until the request was made (2.2.10, B-002;
 * [AgeSignalRequester] says what for and what Google's terms allow):
 *  1. Google Play is asked whether sharing the age range is mandatory here, which shows nothing. Where it is not, the
 *     check ends: Google would show its age sharing prompt for the request. That answer is not final. Google reports
 *     California only from January 2027 on, and a phone can move, so a later start looks again.
 *  2. Where it is, access to the signal is requested. Google shows no prompt of its own in such a region. When the age
 *     range is shared, the signal is fetched once, as the request is meant, and the result dropped unread.
 *  3. The request is then done for this install, whatever the answer: only its time is kept ([AgeSignalMarker]).
 * An error of any of these calls, the fetch included (only that one gets the signal the law asks for), or no answer within
 * [timeoutMs], is no request: a later start makes the whole check again. Nothing is kept about how far one got, because a
 * fetch still to make would tell that an age range was shared.
 *
 * The answer never leaves [ask]: not to a preference, a log line, a caller or a server. The lines logged are
 * [AgeSignalRules]', the same for every answer, and an error's is the same whichever call it came from.
 *
 * [google] gives Google's library, or a debug build's stand-in for one check; [screen] waits for a screen of the app,
 * which Google's request needs.
 */
internal class AgeSignalCheck(
    private val prefs: SharedPreferences,
    private val installedMs: () -> Long,
    private val google: () -> AgeSignalsManager,
    private val screen: suspend () -> Activity,
    private val log: (String) -> Unit,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val timeoutMs: Long = TIMEOUT_MS,
) {
    private val running = AtomicBoolean(false)

    /** Whether a check is on its way, which may take up to [timeoutMs]. */
    val isRunning: Boolean get() = running.get()

    /** One check if it is due. Never throws, and never runs twice at a time. */
    suspend fun run() {
        if (!running.compareAndSet(false, true)) return
        try {
            val now = nowMs()
            if (!AgeSignalRules.isDue(AgeSignalMarker.askedMs(prefs), AgeSignalMarker.lastCheckMs(prefs), installedMs(), now)) return
            // Before anything is asked: a check that fails, gets no answer or ends with the process still counts for its day.
            AgeSignalMarker.noteCheck(prefs, now)
            val asked = withTimeout(timeoutMs) { ask(google()) }
            // The check's own time, not the time now: a shared signal takes one call more, which the gap between the two
            // times kept would show.
            if (asked) AgeSignalMarker.noteAsked(prefs, now)
            log(if (asked) AgeSignalRules.LINE_ASKED else AgeSignalRules.LINE_NOT_MANDATORY)
        } catch (e: Throwable) {
            log(AgeSignalRules.lineFailed(e))
        } finally {
            running.set(false)
        }
    }

    /** Asks Google, and tells no more than whether the signal was asked for: false is not mandatory here. */
    private suspend fun ask(google: AgeSignalsManager): Boolean {
        val here = google.getApplicableAgeFeatures(ApplicableAgeFeaturesRequest.builder().build()).answer { it.result }
        if (!AgeSignalRules.isMandatory(here.features())) return false
        val request = AgeSignalsAccessRequest.builder().setActivity(screen()).build()
        val access = google.requestAgeSignalsAccess(request).answer { it.result }
        if (AgeSignalRules.isShared(access.ageSignalsStatus())) {
            // It counts once Google has answered. What it answered is not even taken from the call.
            google.checkAgeSignals(AgeSignalsRequest.builder().build()).answer { }
        }
        return true
    }

    /** Waits for a call to Google's library: what [take] takes from the answered call, or the exception it failed with. */
    private suspend fun <T, R> Task<T>.answer(take: (Task<T>) -> R): R = suspendCancellableCoroutine { waiting ->
        addOnCompleteListener(HERE) { task ->
            if (task.isSuccessful) waiting.resume(take(task))
            else waiting.resumeWithException(task.exception ?: CancellationException("cancelled"))
        }
    }

    companion object {
        /** How long one check waits for Google's answers and for a screen, together. */
        const val TIMEOUT_MS = 60_000L

        /** Runs a listener where the library calls it (its own thread): it only wakes the coroutine. Not the main thread. */
        private val HERE = Executor { it.run() }
    }
}
