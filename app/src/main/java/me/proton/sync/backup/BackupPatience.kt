package me.proton.sync.backup

import kotlinx.coroutines.delay
import me.proton.sync.SyncLog
import me.proton.sync.api.SessionRefusals
import me.proton.sync.calendar.hasErrorCode
import retrofit2.Response
import java.io.IOException

/**
 * How a backup asks Proton (2.2.12): a request that fails for a reason that passes, no connection, a timeout, too many requests, a fault of Proton's
 * servers, is asked again after a pause, by every request of the run together. Until then each item was asked for once: a phone that left the Wi-Fi during a
 * backup lost a third of the calendar from it in seconds, and the user read that "some items couldn't be read" (the owner's S23, 2026-12-23).
 *
 * It gives up once nothing has worked for [maxFailingMs], and from then on asks once until something works again, so a run without any connection ends soon; and
 * on a single request after [SERVER_TRIES] answers of the server's own or [NETWORK_TRIES] failures of the network, while others work. After [endsAfterMs] every
 * request is asked once, and [GRACE_MS] later none any more if something is missing already: the schedule has nine minutes, and a run cut off there has nothing
 * to show for them. Once nothing at all has worked for
 * [NO_ANSWER_MS], nothing is asked any more: a connection that carries nothing took a time-out for every single event.
 */
internal class BackupPatience(
    private val maxFailingMs: Long = 2 * 60_000L,
    /** Stands still while the phone sleeps, as [delay] does: a night asleep is no outage. */
    private val now: () -> Long = android.os.SystemClock::uptimeMillis,
    private val pause: suspend (Long) -> Unit = { delay(it) },
    private val endsAfterMs: Long = Long.MAX_VALUE,
    /** Whether WorkManager stopped the run: it starts another one, and this one must not go on beside it. */
    private val stopped: () -> Boolean = { false },
    /** No other try follows: when the time is over, what was read is written, also where nothing failed. */
    private val lastTry: Boolean = false,
    /** Whether the refresh of an account's session got no answer since a time (wall clock): the 401 it leaves says nothing about the session. */
    private val refreshUnanswered: (String, Long) -> Boolean = { account, since -> SessionRefusals.unansweredSince(account, since) != null },
) {
    private val began = now()
    @Volatile private var failingSince: Long? = null
    @Volatile private var lastFailure = 0L
    @Volatile private var gaveUp = false

    /** The account whose requests are asked. */
    @Volatile var account: String? = null

    /** Whether a request failed in the end for a reason that passes: the same backup can be whole a little later. */
    @Volatile var leftSomething = false
        private set

    /** Whether it was the network, or Proton as a whole, rather than single items its servers never deliver: those are missing a little later too. */
    @Volatile var leftToNetwork = false
        private set

    /** The answer to [call], or its last failure thrown, once asking again no longer helps. Any other exception than one of the network is thrown at once. */
    suspend fun <T> ask(call: suspend () -> Response<T>): Response<T> {
        var tries = 0
        var answers = 0
        while (true) {
            goOn()
            val started = now()
            val startedAt = System.currentTimeMillis()
            if (started - began - GRACE_MS >= endsAfterMs && (leftSomething || failingSince != null || lastTry)) {
                leftSomething = true
                leftToNetwork = true
                throw IOException("The time of this run is over")
            }
            if (failingSince?.let { started - it >= NO_ANSWER_MS && started - lastFailure <= STALE_MS } == true) {
                leftSomething = true
                leftToNetwork = true
                throw IOException("No answer for ${NO_ANSWER_MS / 60_000} minutes")
            }
            var failure: IOException? = null
            val response = try {
                call()
            } catch (e: IOException) {
                failure = e
                null
            }
            if (response != null && !passes(response.code()) && !(response.code() == 401 && account?.let { refreshUnanswered(it, startedAt) } == true)) {
                worked()
                return response
            }
            tries++
            if (response != null) answers++
            failed(started)
            if (gaveUp || tries >= NETWORK_TRIES || answers >= SERVER_TRIES) {
                leftSomething = true
                if (gaveUp || response == null || response.code() < 500) leftToNetwork = true
                return response ?: throw failure!!
            }
            if (tries == 1) SyncLog.d(TAG, "A request of the backup failed (${failure?.javaClass?.simpleName ?: "HTTP ${response?.code()}"}); asking again")
            pause(PAUSES_MS[minOf(tries, PAUSES_MS.size) - 1])
        }
    }

    /**
     * [work] until it works, for what is no single request; again after a pause while [passing] says of its failure (null: it threw nothing) that it may pass, by the rules
     * of [ask]. Throws its last failure.
     */
    suspend fun untilItWorks(passing: (Exception?) -> Boolean, work: suspend () -> Unit) {
        var tries = 0
        while (true) {
            goOn()
            val started = now()
            var failure: Exception? = null
            try {
                work()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = e
            }
            if (!passing(failure)) {
                if (failure != null) throw failure
                return // no word on the network: the keys may have been at hand
            }
            failed(started)
            if (gaveUp || ++tries >= NETWORK_TRIES) {
                leftSomething = true
                leftToNetwork = true
                if (failure != null) throw failure
                return
            }
            pause(PAUSES_MS[minOf(tries, PAUSES_MS.size) - 1])
        }
    }

    /** Ends a run WorkManager has stopped; asked before every request and before anything is written. */
    fun goOn() {
        if (stopped()) throw kotlinx.coroutines.CancellationException("The backup was stopped")
    }

    private fun worked() {
        failingSince = null
        gaveUp = false
    }

    /** A try begun at [started] failed: part of the outage under way, or the start of one when the last failure lies further back than any pause. */
    private fun failed(started: Long) {
        val since = failingSince?.takeIf { started - lastFailure <= STALE_MS } ?: now().also { failingSince = it; gaveUp = false }
        lastFailure = now()
        if (now() - since >= maxFailingMs || now() - began >= endsAfterMs) gaveUp = true
    }

    companion object {
        private const val TAG = "BackupExporter"
        const val SERVER_TRIES = 4
        const val NETWORK_TRIES = 9
        private const val GRACE_MS = 150_000L
        private const val NO_ANSWER_MS = 10 * 60_000L
        private const val STALE_MS = 45_000L // longer than the longest pause
        val PAUSES_MS = longArrayOf(2_000, 4_000, 8_000, 15_000, 30_000)

        /** Whether an answer with [code] is worth asking again: a timeout, too many requests, a fault of the server's. */
        fun passes(code: Int): Boolean = code == 408 || code == 429 || code >= 500

        /** Whether [answer] says that the item no longer exists on Proton, by Proton's own code: a plain 404 may be a gateway's, and then of every item. */
        fun isGone(answer: Response<*>): Boolean = !answer.isSuccessful && answer.errorBody()?.string()?.let { hasErrorCode(it, 2501) } == true
    }
}
