package me.proton.sync.backup

import kotlinx.coroutines.runBlocking
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Response
import java.io.File
import java.io.IOException

/** A backup asks again when the network fails, where one lost request was one lost event (2.2.12, the owner's S23: 335 events gone from a backup). */
class BackupPatienceTest {

    private var clock = 0L
    private val pauses = mutableListOf<Long>()
    private fun patience() = BackupPatience(now = { clock }, pause = { pauses += it; clock += it }, refreshUnanswered = { _, _ -> false })

    private fun answer(code: Int): Response<String> = if (code == 200) Response.success("ok") else Response.error(code, "".toResponseBody(null))

    @Test
    fun `a request that fails for a while is asked again until it works, and leaves nothing out`() = runBlocking {
        val p = patience()
        var asked = 0
        val r = p.ask { if (++asked < 5) throw IOException("no network") else answer(200) }
        assertTrue(r.isSuccessful)
        assertEquals(5, asked)
        assertEquals(listOf(2_000L, 4_000L, 8_000L, 15_000L), pauses)
        assertFalse(p.leftSomething)
        // Proton's own passing faults the same.
        asked = 0
        assertTrue(p.ask { answer(if (++asked < 3) 503 else 200) }.isSuccessful)
        assertFalse(p.leftSomething)
    }

    @Test
    fun `an answer that stays as it is comes back at once, and another exception is thrown at once`() = runBlocking {
        val p = patience()
        for (code in listOf(400, 401, 403, 404, 422)) assertEquals(code, p.ask { answer(code) }.code())
        try { p.ask<String> { throw IllegalStateException("broken") }; throw AssertionError() } catch (e: IllegalStateException) { }
        assertTrue(pauses.isEmpty())
        assertFalse(p.leftSomething)
    }

    @Test
    fun `without any connection it gives up after two minutes, and asks everything after that once`() = runBlocking {
        val p = patience()
        var asked = 0
        repeat(300) { try { p.ask<String> { asked++; throw IOException("no network") } } catch (e: IOException) { } }
        assertTrue(p.leftSomething)
        assertTrue("$clock", clock in 120_000L..180_000L)
        assertTrue("$asked", asked in 300..310)
        assertTrue(p.ask { answer(200) }.isSuccessful)
    }

    @Test
    fun `one item that always fails does not hold the others up for long`() = runBlocking {
        val p = patience()
        var asked = 0
        assertEquals(500, p.ask { asked++; answer(500) }.code())
        assertEquals(BackupPatience.SERVER_TRIES, asked)
        assertTrue(p.leftSomething)
        assertTrue(p.ask { answer(200) }.isSuccessful)
    }

    @Test
    fun `the keys are asked for again while their reason may pass`() = runBlocking {
        val p = patience()
        var tries = 0
        p.untilItWorks(passing = { it is IOException }) { if (++tries < 3) throw IOException("no network") }
        assertEquals(3, tries)
        assertFalse(p.leftSomething)
        tries = 0
        try { p.untilItWorks(passing = { it is IOException }) { tries++; throw IllegalStateException("signed out") }; throw AssertionError() } catch (e: IllegalStateException) { }
        assertEquals(1, tries)
    }

    @Test
    fun `one that works ends the outage, and a night asleep or an old failure is none`() = runBlocking {
        val p = patience()
        try { p.ask<String> { clock += 60_000; throw IOException("no network") } } catch (e: IOException) { }
        assertTrue(p.ask { answer(200) }.isSuccessful)
        // The connection is back: the next page that times out is asked for again (400 of 1000 events were lost for one).
        var asked = 0
        assertTrue(p.ask { if (++asked < 3) throw IOException("timeout") else answer(200) }.isSuccessful)
        // One event that Proton never delivers, and much later a dropout: no outage of all that time.
        assertEquals(500, p.ask { answer(500) }.code())
        clock += 300_000
        asked = 0
        assertTrue(p.ask { if (++asked < 3) throw IOException("timeout") else answer(200) }.isSuccessful)
        // Failures of the network do not use up the tries an answer of the server's has.
        asked = 0
        assertTrue(p.ask { if (++asked < 4) throw IOException("timeout") else answer(if (asked < 6) 503 else 200) }.isSuccessful)
    }

    @Test
    fun `the schedule's patience ends in time to write, and a stopped run asks nothing more`() = runBlocking {
        val p = BackupPatience(now = { clock }, pause = { clock += it }, endsAfterMs = 300_000)
        // A connection that comes and goes for an hour: from the end on, each request is asked once.
        var asked = 0
        repeat(2_000) { n -> try { p.ask<String> { asked++; clock += 100; if (n % 3 == 0) throw IOException("dropout") else answer(200) } } catch (e: IOException) { } }
        assertTrue("$clock", clock < 540_000L)
        assertTrue(p.leftSomething)
        var stopped = false
        val q = BackupPatience(now = { clock }, pause = { clock += it; stopped = true }, stopped = { stopped })
        asked = 0
        try { q.ask<String> { asked++; throw IOException("no network") }; throw AssertionError() } catch (e: kotlinx.coroutines.CancellationException) { }
        assertEquals(1, asked)
        try { q.goOn(); throw AssertionError() } catch (e: kotlinx.coroutines.CancellationException) { }
    }

    @Test
    fun `a connection that carries nothing ends the run instead of a time-out for every event`() = runBlocking {
        val p = patience()
        var asked = 0
        repeat(3_000) { try { p.ask<String> { asked++; clock += 30_000; throw IOException("timeout") } } catch (e: IOException) { } }
        assertTrue("$asked", asked < 30)
        assertTrue("$clock", clock < 15 * 60_000L)
    }

    @Test
    fun `a 401 whose refresh got no answer may pass, any other says the session has ended`() = runBlocking {
        var unanswered = true
        val p = BackupPatience(now = { clock }, pause = { clock += it }, refreshUnanswered = { who, _ -> unanswered && who == "user@example.test" })
        p.account = "user@example.test"
        var asked = 0
        assertTrue(p.ask { answer(if (++asked < 3) 401 else 200) }.isSuccessful)
        unanswered = false
        asked = 0
        assertEquals(401, p.ask { asked++; answer(401) }.code())
        assertEquals(1, asked)
    }

    @Test
    fun `when the time is over nothing more is asked of a run that lacks something, and a whole one may finish`() = runBlocking {
        fun run() = BackupPatience(now = { clock }, pause = { clock += it }, endsAfterMs = 300_000, refreshUnanswered = { _, _ -> false })
        val slow = run()
        repeat(500) { assertTrue(slow.ask { clock += 1_000; answer(200) }.isSuccessful) }
        assertFalse(slow.leftSomething)
        // But the last try: what was read by then is written, and it says that something is missing.
        clock = 0
        val last = BackupPatience(now = { clock }, pause = { clock += it }, endsAfterMs = 300_000, lastTry = true, refreshUnanswered = { _, _ -> false })
        repeat(500) { try { last.ask { clock += 1_000; answer(200) } } catch (e: IOException) { } }
        assertEquals(450_000L, clock)
        assertTrue(last.leftSomething)
        clock = 0
        val hanging = run()
        var asked = 0
        repeat(500) { try { hanging.ask<String> { asked++; clock += 30_000; throw IOException("timeout") } } catch (e: IOException) { } }
        assertTrue("$clock", clock <= 480_000L)
        assertTrue("$asked", asked < 20)
    }

    @Test
    fun `an unlock with the keys at hand says nothing about the network`() = runBlocking {
        val p = patience()
        repeat(5) { try { p.ask<String> { throw IOException("no network") } } catch (e: IOException) { } }
        assertTrue("$clock", clock in 120_000L..180_000L)
        // The next accounts, their keys still in memory: no further two minutes for each (seen on the Note 10+).
        val over = clock
        repeat(4) {
            p.untilItWorks(passing = { it != null }) { }
            repeat(5) { try { p.ask<String> { throw IOException("no network") } } catch (e: IOException) { } }
        }
        assertEquals(over, clock)
        assertTrue(p.ask { answer(200) }.isSuccessful)
    }

    @Test
    fun `items Proton never delivers are told from a network that failed`() = runBlocking {
        val item = patience()
        item.ask { answer(200) }
        item.ask { answer(500) }
        assertTrue(item.leftSomething && !item.leftToNetwork)
        val network = patience()
        try { network.ask<String> { throw IOException("timeout") } } catch (e: IOException) { }
        assertTrue(network.leftSomething && network.leftToNetwork)
        val busy = patience()
        busy.ask { answer(429) }
        assertTrue(busy.leftToNetwork)
    }

    @Test
    fun `an incomplete backup deletes no complete one, and as many as chosen stay to go back to`() {
        fun run(n: Int, mark: String = "") = "proton-backup-2026-%02d-%02dT030000$mark".format(1 + n / 28, 1 + n % 28)
        fun bad(n: Int) = run(n, SafBackupStorage.INCOMPLETE_SUFFIX)
        // What is left after [kinds] runs one after the other, true for a complete one.
        fun after(start: List<String>, keep: Int, kinds: List<Boolean>): List<String> {
            var there = start
            kinds.forEachIndexed { i, whole ->
                there = there + if (whole) run(100 + i) else bad(100 + i)
                there = there - SafBackupStorage.toPrune(there, keep, whole).toSet()
            }
            return there
        }
        val complete = (1..14).map { run(it) }
        // Ten weeks in which one event could not be read: every complete one is there, and each of the ten.
        assertEquals(complete + (100..109).map { bad(it) }, after(complete, 14, List(10) { false }))
        // Forty of them: the last 14 stay beside the complete ones.
        assertEquals(complete + (126..139).map { bad(it) }, after(complete, 14, List(40) { false }))
        // Nor does one delete when there are more complete ones than the number says: 2.2.11 left one extra, or the user lowered it.
        assertEquals(complete + bad(100), after(complete, 3, listOf(false)))
        // Complete ones alone, as ever; and an incomplete one ages out behind them.
        assertEquals((2..14).map { run(it) } + run(100), after(complete, 14, listOf(true)))
        assertEquals((106..110).map { run(it) }, after(emptyList(), 5, listOf(false) + List(10) { true }))
        // Only incomplete ones: the number, as in 2.2.11.
        assertEquals((105..109).map { bad(it) }, after(emptyList(), 5, List(10) { false }))
        assertEquals(listOf(bad(1) + ".gpg"), SafBackupStorage.toPrune((1..6).map { bad(it) + ".gpg" }, 5, complete = false))
        assertEquals(emptyList<String>(), SafBackupStorage.toPrune(listOf("holiday photos", "notes-incomplete"), 1, complete = true))
        // One the app's end cut off while it was written gets the mark, a file's before its extension.
        assertEquals(bad(1), SafBackupStorage.incompleteName(run(1)))
        assertEquals(bad(1) + ".gpg", SafBackupStorage.incompleteName(run(1) + ".gpg"))
        assertEquals(null, SafBackupStorage.incompleteName(bad(1) + ".gpg"))
        val storage = File("src/main/java/me/proton/sync/backup/SafBackupStorage.kt").readText()
        assertTrue(storage.contains("val old = toPrune(files.mapNotNull { it.name }, keep, complete).toSet()"))
        assertTrue(storage.contains("if (name in old && run.delete())"))
    }

    @Test
    fun `stops by Android do not use up the quiet tries, and the user is told once`() {
        val minute = 60_000L
        val first = 1_000_000_000_000L
        fun tryAt(count: Int, minutes: Long, firstMs: Long = first) = BackupScheduleWorker.attemptOf(count, firstMs, first + minutes * minute)
        // The tries as the backoff spaces them: four quiet ones, and the fifth is the last.
        assertEquals(listOf(0, 1, 2, 3, 4), listOf(0L, 11L, 32L, 73L, 154L).mapIndexed { n, m -> tryAt(n, m) })
        // Stopped on a train again and again: none is the last before its time.
        for (n in 4..20) assertTrue("$n", tryAt(n, n.toLong()) < BackupDataExporter.QUIET_TRIES)
        assertEquals(BackupDataExporter.QUIET_TRIES, tryAt(21, 150))
        // Told once: later ones are no quiet tries, and say no more when they are stopped.
        assertTrue(tryAt(22, 151, firstMs = 0L) > BackupDataExporter.QUIET_TRIES)
        // A clock set back does not keep it quiet for good.
        assertEquals(BackupDataExporter.QUIET_TRIES, tryAt(5, -100_000))
    }

    @Test
    fun `every request of a backup is asked patiently, and only the schedule's last try leaves an incomplete one`() {
        val dir = "src/main/java/me/proton/sync/backup/"
        for (f in listOf("CalendarBackupBuilder.kt", "ContactsBackupBuilder.kt")) {
            val lines = File(dir + f).readText().lines().filter { it.contains("apiClient.get") || it.contains("apiClient.export") }
            assertTrue(f, lines.isNotEmpty() && lines.all { it.contains("patience.ask {") })
        }
        val run = File(dir + "BackupDataExporter.kt").readText().replace(Regex("\\s+"), " ")
        val again = run.indexOf("if (incomplete && patience.leftSomething && attempt < (if (patience.leftToNetwork || unknownMissing || missingCalendars > 0) QUIET_TRIES else 1)) {")
        assertTrue(again in 0 until run.indexOf("SafBackupStorage.writeRun("))
        assertTrue(run.contains("if (incomplete) SafBackupStorage.INCOMPLETE_SUFFIX else \"\""))
        // Counts are told only where they are all that is missing.
        assertTrue(run.contains(".takeUnless { unknownMissing })"))
        for (unread in listOf("if (calResult.fetchFailed) unknownMissing = true", "if (vcf.fetchFailed) unknownMissing = true")) assertTrue(unread, run.contains(unread))
        assertEquals(5, Regex("unknownMissing = true").findAll(run).count())
        val worker = File(dir + "BackupScheduleWorker.kt").readText().replace(Regex("\\s+"), " ")
        assertTrue(worker.contains("runScheduled(applicationContext, attempt, stopped = { isStopped }) == Run.RETRY"))
        assertTrue(run.contains("internal const val QUIET_TRIES = 4 "))
        assertTrue(worker.contains(".setBackoffCriteria(androidx.work.BackoffPolicy.EXPONENTIAL, BACKOFF_MINUTES, TimeUnit.MINUTES)") && worker.contains("BACKOFF_MINUTES = 10L"))
        assertTrue(worker.contains("private const val PATIENT_FOR_MS = 5L * 60L * 1000L"))
        assertTrue(worker.contains("result = BackupDataExporter.from(ctx).runBackup(label, attempt, PATIENT_FOR_MS, stopped)"))
        assertTrue(worker.contains("if (done == BackupDataExporter.Result.TryAgain) return Run.RETRY"))
        // The last try that is cut off says so.
        val cut = worker.substringAfter("if (done == null) {").substringBefore("handleResult(ctx, done)")
        assertTrue(cut, cut.contains("if (attempt < BackupDataExporter.QUIET_TRIES) return Run.RETRY") && cut.substringAfter("return Run.RETRY").contains("tellFailed(ctx, BackupFailure.TIMEOUT)") && cut.contains("return Run.DONE"))
        // One that Android stops every time says so, once.
        val stop = worker.substringAfter("catch (e: kotlinx.coroutines.CancellationException) {").substringBefore("Run.RETRY")
        assertTrue(stop, stop.contains("if (attempt == BackupDataExporter.QUIET_TRIES && prefs.getBoolean(SyncPreferences.KEY_BACKUP_ENABLED, false)) {") && stop.contains("tellFailed(ctx, BackupFailure.NOTHING_READ) prefs.edit().putLong(SyncPreferences.KEY_BACKUP_FIRST_TRY_MS, 0L)"))
        assertTrue(run.indexOf("patience: BackupPatience): Result { patience.goOn()") in 0 until run.indexOf("if (!hasNetwork()) {"))
        assertTrue(run.contains("it.httpCode == 401 && me.proton.sync.api.SessionRefusals.unansweredSince(account.name, since) != null"))
        // Nothing is written by a run cut off or stopped, and the older ones are counted by whether this one is whole.
        val write = run.indexOf("SafBackupStorage.writeRun(")
        assertTrue(run.indexOf("ensureActive() patience.goOn()") in 0 until write)
        assertTrue(run.contains("SafBackupStorage.pruneOldRuns(context, keep, complete = !incomplete)"))
        assertTrue(run.contains("SyncPreferences.DEFAULT_BACKUP_RETENTION) ?.toIntOrNull() ?: 14).coerceAtLeast(1)"))
        val half = run.indexOf("putString(SyncPreferences.KEY_BACKUP_WRITING, runName).commit() SafBackupStorage.writeRun(")
        assertTrue(half in 0 until run.indexOf("prefs.edit().remove(SyncPreferences.KEY_BACKUP_WRITING).commit()"))
        assertTrue(run.indexOf("getString(SyncPreferences.KEY_BACKUP_WRITING, null)?.let { SafBackupStorage.markIncomplete(context, it) }") in 0 until half)
        // The switch counts as it stands when the file is written; the screen can be used meanwhile, and starts no second run behind the first.
        assertTrue(run.indexOf("prefs.getBoolean(SyncPreferences.KEY_BACKUP_ENCRYPTION_ENABLED, false)") > run.indexOf("patience.goOn() val runName"))
        assertTrue(run.contains("lastTry = attempt >= QUIET_TRIES"))
        assertTrue(run.contains("underWay?.takeIf { it.isActive }?.let { return it }") && run.contains("}.also { underWay = it }"))
        // Without a network it says so at once; an account that has to sign in again is nothing to wait for.
        assertTrue(run.contains("if (!hasNetwork()) {"))
        assertTrue(run.contains("BackupPatience.passes(it.httpCode ?: 0)"))
        for (f in listOf("CalendarBackupBuilder.kt" to 6, "ContactsBackupBuilder.kt" to 3, "BackupDataExporter.kt" to 3))
            assertEquals(f.first, f.second, Regex("catch \\(e: kotlinx.coroutines.CancellationException\\) \\{\\s*throw e").findAll(File(dir + f.first).readText()).count())
        val screen = File("src/main/java/me/proton/sync/settings/BackupSettingsActivity.kt").readText()
        assertTrue(screen.contains("val again = incomplete || result == BackupDataExporter.Result.Failure(BackupFailure.NOTHING_READ)"))
        assertTrue(screen.contains("buildProgressDialog(getString(R.string.backup_running), closable = true)"))
        assertTrue(screen.contains("backupUnderWay?.let { it.show(); return }"))
        assertTrue(screen.contains("if (again) setNeutralButton(R.string.btn_retry) { _, _ -> runManualBackup() }"))
    }
}
