package me.proton.sync.agesignal

import android.app.Activity
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.TaskCompletionSource
import com.google.android.gms.tasks.Tasks
import com.google.android.play.agesignals.AgeSignalsAccessRequest
import com.google.android.play.agesignals.AgeSignalsAccessResult
import com.google.android.play.agesignals.AgeSignalsException
import com.google.android.play.agesignals.AgeSignalsManager
import com.google.android.play.agesignals.AgeSignalsRequest
import com.google.android.play.agesignals.AgeSignalsResult
import com.google.android.play.agesignals.ApplicableAgeFeaturesRequest
import com.google.android.play.agesignals.ApplicableAgeFeaturesResult
import com.google.android.play.agesignals.model.AgeSignalsErrorCode
import com.google.android.play.agesignals.model.AgeSignalsStatus
import com.google.android.play.agesignals.model.ApplicableAgeFeature
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.proton.sync.SyncPreferences
import me.proton.sync.backup.BackupSettings
import me.proton.sync.contacts.FakePrefs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Date
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The Play version's check from "is it due" to "asked", with Google's library types and no Google (2.2.10, B-002): which
 * calls each answer leads to, that a request is made once, that an error of any call is no request, and that nothing of
 * the answer reaches the preferences or the log.
 */
class AgeSignalCheckTest {

    private val day = AgeSignalRules.INTERVAL_MS
    private val installed = 1_796_000_000_000L
    private var now = installed + 3 * day

    private val prefs = FakePrefs()
    private val lines = ArrayList<String>()
    private val screen = Activity()

    private val mandatory = setOf(ApplicableAgeFeature.MANDATORY_SHARING)

    /** Google Play as a check meets it: the answers it is set to, and the calls it got. */
    private inner class Google(
        var features: () -> Task<ApplicableAgeFeaturesResult> = { region() },
        var access: () -> Task<AgeSignalsAccessResult> = { answer(AgeSignalsStatus.SHARED) },
        var signal: () -> Task<AgeSignalsResult> = { Tasks.forResult(Untouchable()) },
    ) : AgeSignalsManager {
        val calls = CopyOnWriteArrayList<String>()

        /** Returns once the check has made the call [name], which it does on another thread. */
        fun awaitCall(name: String) {
            val end = System.nanoTime() + 10_000_000_000L
            while (name !in calls) {
                assertTrue("no $name call: $calls", System.nanoTime() < end)
                Thread.sleep(1)
            }
        }

        override fun getApplicableAgeFeatures(request: ApplicableAgeFeaturesRequest): Task<ApplicableAgeFeaturesResult> {
            calls.add("features")
            return features.invoke()
        }

        override fun requestAgeSignalsAccess(request: AgeSignalsAccessRequest): Task<AgeSignalsAccessResult> {
            assertSame("Google needs a screen of the app", screen, request.activity())
            calls.add("request")
            return access.invoke()
        }

        override fun checkAgeSignals(request: AgeSignalsRequest): Task<AgeSignalsResult> {
            calls.add("signal")
            return signal.invoke()
        }
    }

    /** What was read of an age signal: nothing may be. Noted, not only thrown, since the check catches what a call throws. */
    private val read = ArrayList<String>()

    @After
    fun `nobody read the age signal`() = assertEquals(emptyList<String>(), read)

    private inner class Untouchable : AgeSignalsResult() {
        private fun touched(what: String): Nothing {
            read.add(what)
            throw AssertionError("the age signal was read: $what")
        }
        override fun ageLower(): Int = touched("ageLower")
        override fun ageUpper(): Int = touched("ageUpper")
        override fun ageRangeSource(): Int = touched("ageRangeSource")
        override fun installId(): String = touched("installId")
        override fun significantChangeStatus(): Int = touched("significantChangeStatus")
        override fun significantChangeApprovalDate(): Date = touched("significantChangeApprovalDate")
        override fun toString(): String = touched("toString")
        override fun hashCode(): Int = touched("hashCode")
        override fun equals(other: Any?): Boolean = touched("equals")
    }

    private fun region(set: Set<Int> = mandatory): Task<ApplicableAgeFeaturesResult> =
        Tasks.forResult(ApplicableAgeFeaturesResult.builder().setFeatures(set).build())

    private fun answer(status: Int?): Task<AgeSignalsAccessResult> =
        Tasks.forResult(AgeSignalsAccessResult.builder().setAgeSignalsStatus(status).build())

    private fun <T> error(code: Int): Task<T> = Tasks.forException(AgeSignalsException(code))

    private fun check(google: Google, timeoutMs: Long = 5_000L, openScreen: suspend () -> Activity = { screen }) =
        AgeSignalCheck(prefs, { installed }, { google }, openScreen, { lines.add(it) }, { now }, timeoutMs)

    /** A start of the app. */
    private fun start(google: Google) = runBlocking { check(google).run() }

    private val asked get() = prefs.values[SyncPreferences.KEY_AGE_SIGNAL_ASKED]
    private val lastCheck get() = prefs.values[SyncPreferences.KEY_AGE_SIGNAL_LAST_CHECK]

    @Test
    fun `where the law applies the app asks, and fetches a shared signal once`() {
        val google = Google()
        start(google)
        assertEquals(listOf("features", "request", "signal"), google.calls)
        assertEquals(now, asked)
        assertEquals(listOf(AgeSignalRules.LINE_ASKED), lines)
    }

    @Test
    fun `not shared, or an age to verify first, needs nothing more`() {
        for (status in listOf(AgeSignalsStatus.NOT_SHARED, AgeSignalsStatus.VERIFICATION_REQUIRED, AgeSignalsStatus.UNSPECIFIED, null)) {
            prefs.values.clear()
            lines.clear()
            val google = Google(access = { answer(status) })
            start(google)
            assertEquals("status $status", listOf("features", "request"), google.calls)
            assertEquals("status $status", now, asked)
            assertEquals("status $status", listOf(AgeSignalRules.LINE_ASKED), lines)
        }
    }

    /** What a check leaves, by itself on a new install: its lines, and the preferences. */
    private fun leftBy(google: Google): Pair<List<String>, Map<String, Any?>> {
        prefs.values.clear()
        lines.clear()
        start(google)
        return lines.toList() to prefs.values.toMap()
    }

    @Test
    fun `whatever the answer, the log and what is kept are the same`() {
        // Else either would tell what Google answered. The clock runs on with every call, and a shared signal takes one
        // more than the others: the two times kept must not show that either.
        val began = now
        fun <T> slow(task: Task<T>): Task<T> = task.also { now += 300 }
        val answers = listOf(
            AgeSignalsStatus.SHARED, AgeSignalsStatus.NOT_SHARED, AgeSignalsStatus.VERIFICATION_REQUIRED, AgeSignalsStatus.UNSPECIFIED, null,
        )
        val left = answers.map { status ->
            now = began
            leftBy(Google({ slow(region()) }, { slow(answer(status)) }, { slow(Tasks.forResult(Untouchable())) }))
        }
        val kept = mapOf(SyncPreferences.KEY_AGE_SIGNAL_ASKED to began, SyncPreferences.KEY_AGE_SIGNAL_LAST_CHECK to began)
        assertEquals(setOf(listOf(AgeSignalRules.LINE_ASKED) to kept), left.toSet())
    }

    @Test
    fun `an error leaves the same line and the same preferences whichever call failed`() {
        // The fetch is made only for a shared signal, so an error that could be told to be the fetch's would tell that.
        val left = listOf(
            leftBy(Google(features = { error(AgeSignalsErrorCode.NETWORK_ERROR) })),
            leftBy(Google(access = { error(AgeSignalsErrorCode.NETWORK_ERROR) })),
            leftBy(Google(signal = { error(AgeSignalsErrorCode.NETWORK_ERROR) })),
        )
        val line = AgeSignalRules.lineFailed(AgeSignalsException(AgeSignalsErrorCode.NETWORK_ERROR))
        assertEquals(setOf(listOf(line) to mapOf(SyncPreferences.KEY_AGE_SIGNAL_LAST_CHECK to now)), left.toSet())
    }

    @Test
    fun `a fetch that fails is no request, and the next day asks for everything again`() {
        // Only that call gets the signal the law has the app ask for: with it unanswered the install has not asked.
        val fetches = listOf<Pair<String, () -> Task<AgeSignalsResult>>>(
            "(error -3)" to { error(AgeSignalsErrorCode.NETWORK_ERROR) },
            "(error -8)" to { error(AgeSignalsErrorCode.CLIENT_TRANSIENT_ERROR) },
            "(RemoteException)" to { Tasks.forException(android.os.RemoteException()) },
            "(CancellationException)" to { Tasks.forCanceled() },
            "(IllegalStateException)" to { throw IllegalStateException("the fetch failed") },
            "(no answer)" to { TaskCompletionSource<AgeSignalsResult>().task },
        )
        val all = listOf("features", "request", "signal")
        for ((reason, fetch) in fetches) {
            prefs.values.clear()
            lines.clear()
            val google = Google(signal = fetch)
            // The time limit is short only where it is what ends the check.
            val timeoutMs = if (reason == "(no answer)") 50L else 5_000L
            fun open() = runBlocking { check(google, timeoutMs).run() }
            open()
            assertEquals(reason, all, google.calls)
            assertEquals(reason, null, asked)
            assertEquals(reason, now, lastCheck)
            assertEquals(reason, 1, lines.size)
            assertTrue(lines.single(), lines.single().contains(reason))
            // Not again that day, and at the first start after it every call, since nothing says that a fetch is owed.
            now += day - 1
            open()
            assertEquals(reason, all, google.calls)
            now += 1
            open()
            assertEquals(reason, all + all, google.calls)
            assertEquals(reason, null, asked)
            // Answered at last: done for good.
            google.signal = { Tasks.forResult(Untouchable()) }
            now += day
            start(google)
            assertEquals(reason, now, asked)
            assertEquals(reason, AgeSignalRules.LINE_ASKED, lines.last())
            now += 30 * day
            start(google)
            assertEquals(reason, all + all + all, google.calls)
        }
    }

    @Test
    fun `the request counts only once Google has answered the fetch`() = runBlocking {
        val answer = TaskCompletionSource<AgeSignalsResult>()
        val google = Google(signal = { answer.task })
        val check = check(google)
        val running = launch(Dispatchers.Default) { check.run() }
        google.awaitCall("signal")
        assertTrue(check.isRunning)
        assertEquals("nothing is noted while the fetch is on its way", null, asked)
        assertEquals(emptyList<String>(), lines)
        answer.setResult(Untouchable())
        running.join()
        assertEquals(now, asked)
        assertEquals(listOf(AgeSignalRules.LINE_ASKED), lines)
    }

    @Test
    fun `outside those regions Google is asked for nothing else`() {
        val google = Google(features = { region(emptySet()) })
        start(google)
        assertEquals(listOf("features"), google.calls)
        assertEquals(null, asked)
        assertEquals(now, lastCheck)
        assertEquals(listOf(AgeSignalRules.LINE_NOT_MANDATORY), lines)
    }

    @Test
    fun `an install from before January 2027 asks on its first start after California counts`() {
        val google = Google(features = { region(emptySet()) })
        // Opened several times a day in the last days of 2026: one look a day, no request.
        repeat(4) {
            repeat(3) {
                start(google)
                now += 2 * 60 * 60 * 1000L
            }
            now += day
        }
        assertEquals(List(4) { "features" }, google.calls)
        assertEquals(null, asked)
        // 2027: Google now names the region.
        google.features = { region() }
        google.calls.clear()
        start(google)
        val askedAt = now
        assertEquals(listOf("features", "request", "signal"), google.calls)
        // Done for this install, however long it lives.
        google.calls.clear()
        repeat(40) {
            now += 9 * day
            start(google)
        }
        assertEquals(emptyList<String>(), google.calls)
        assertEquals(askedAt, asked)
    }

    @Test
    fun `an error is no request and is tried again a day later`() {
        val google = Google(features = { error(AgeSignalsErrorCode.PLAY_STORE_NOT_FOUND) })
        start(google)
        assertEquals(null, asked)
        assertEquals(listOf(AgeSignalRules.lineFailed(AgeSignalsException(-2))), lines)
        // The same day: no retry, whatever Google would answer now.
        google.features = { region() }
        now += day - 1
        start(google)
        assertEquals(listOf("features"), google.calls)
        now += 1
        start(google)
        assertEquals(listOf("features", "features", "request", "signal"), google.calls)
        assertEquals(now, asked)
    }

    @Test
    fun `a request that fails is no request either`() {
        val google = Google(access = { error(AgeSignalsErrorCode.APP_NOT_OWNED) })
        start(google)
        assertEquals(listOf("features", "request"), google.calls)
        assertEquals(null, asked)
        assertEquals(now, lastCheck)
        assertEquals(1, lines.size)
        assertTrue(lines.single(), lines.single().contains("(error -9)"))
        google.access = { answer(AgeSignalsStatus.NOT_SHARED) }
        now += day
        start(google)
        assertEquals(now, asked)
    }

    @Test
    fun `whatever the library throws ends in the log, not in a crash`() {
        val throwing = listOf<Google>(
            Google(features = { throw SecurityException("no Play Store for this user") }),
            Google(features = { Tasks.forCanceled() }),
            Google(features = { Tasks.forException(android.os.RemoteException()) }),
            Google(access = { throw NoClassDefFoundError("com/google/android/gms/tasks/Task") }),
        )
        for (google in throwing) {
            prefs.values.clear()
            start(google)
            assertEquals(null, asked)
            assertEquals("counts for its day", now, lastCheck)
        }
        assertEquals(throwing.size, lines.size)
        assertFalse(lines.toString(), lines.any { "Play Store for" in it || "Task" in it })
        // The library cannot even be made.
        prefs.values.clear()
        runBlocking { AgeSignalCheck(prefs, { installed }, { throw LinkageError() }, { screen }, { lines.add(it) }, { now }).run() }
        assertTrue(lines.last(), lines.last().contains("(LinkageError)"))
    }

    @Test
    fun `no answer in time is an error, and the next day asks again`() {
        val never = Google(features = { TaskCompletionSource<ApplicableAgeFeaturesResult>().task })
        val check = check(never, timeoutMs = 500)
        runBlocking { check.run() }
        assertFalse("the next check may run", check.isRunning)
        assertEquals(null, asked)
        assertTrue(lines.single(), lines.single().contains("(no answer)"))
        now += day
        never.features = { region() }
        runBlocking { check.run() }
        assertEquals(now, asked)
    }

    @Test
    fun `without a screen left there is no request`() {
        val google = Google()
        runBlocking { check(google, timeoutMs = 50) { awaitCancellation() }.run() }
        assertEquals(listOf("features"), google.calls)
        assertEquals(null, asked)
    }

    @Test
    fun `a second screen that opens while Google is asked starts nothing`() = runBlocking {
        val answer = TaskCompletionSource<ApplicableAgeFeaturesResult>()
        val google = Google(features = { answer.task })
        val check = check(google)
        val first = launch(Dispatchers.Default) { check.run() }
        google.awaitCall("features")
        assertTrue(check.isRunning)
        // Not even with the day's mark gone, as a debug command would leave it.
        prefs.values.clear()
        check.run()
        assertEquals(listOf("features"), google.calls)
        answer.setResult(ApplicableAgeFeaturesResult.builder().setFeatures(mandatory).build())
        first.join()
        assertEquals(listOf("features", "request", "signal"), google.calls)
        assertFalse(check.isRunning)
    }

    @Test
    fun `only the two times are kept, and a settings backup has neither`() {
        start(Google())
        assertEquals(setOf(SyncPreferences.KEY_AGE_SIGNAL_ASKED, SyncPreferences.KEY_AGE_SIGNAL_LAST_CHECK), prefs.values.keys)
        assertTrue(prefs.values.values.all { it is Long })
        // The export writes the exportable keys only, and an import takes no other: a restored phone asks again.
        assertEquals(emptyMap<String, Any?>(), prefs.values.filterKeys { BackupSettings.isExportable(it) })
        val restored = FakePrefs()
        val editor = restored.edit()
        BackupSettings.writeImported(editor, prefs.values.toMap())
        editor.apply()
        assertEquals(emptyMap<String, Any?>(), restored.values.toMap())
        assertTrue(AgeSignalRules.isDue(AgeSignalMarker.askedMs(restored), AgeSignalMarker.lastCheckMs(restored), installed, now))
    }

    @Test
    fun `the marker reads back what it noted, and forgets it`() {
        assertEquals(0L, AgeSignalMarker.askedMs(prefs))
        assertEquals(0L, AgeSignalMarker.lastCheckMs(prefs))
        AgeSignalMarker.noteCheck(prefs, 5L)
        assertEquals(5L, AgeSignalMarker.lastCheckMs(prefs))
        assertEquals("a check is no request", 0L, AgeSignalMarker.askedMs(prefs))
        AgeSignalMarker.noteAsked(prefs, 7L)
        assertEquals(7L, AgeSignalMarker.askedMs(prefs))
        AgeSignalMarker.forget(prefs)
        assertEquals(emptyMap<String, Any?>(), prefs.values.toMap())
    }
}
