package me.proton.sync.agesignal

import android.app.Activity
import kotlinx.coroutines.runBlocking
import me.proton.sync.SyncPreferences
import me.proton.sync.contacts.FakePrefs
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.ZoneOffset

/**
 * The age-signal debug verb (2.2.10, B-002): its fakes, Google's own test class set to each case, take a check down every
 * path on a phone, and show says whether one is due.
 */
class AgeSignalDebugTest {

    private val now = 1_798_880_400_000L
    private val day = AgeSignalRules.INTERVAL_MS

    /** What the log shows for one check answered by [fake]: the calls it made and the check's own line. */
    private fun run(fake: AgeSignalDebug.Fake): Pair<List<String>, FakePrefs> {
        val lines = ArrayList<String>()
        val prefs = FakePrefs()
        runBlocking {
            AgeSignalCheck(
                prefs, { now - day }, { AgeSignalDebug.standIn(fake) { lines.add(it) } }, { Activity() }, { lines.add(it) }, { now },
            ).run()
        }
        return lines.map { it.removePrefix("age_signal fake ${fake.answer}: ").removeSuffix(" called") } to prefs
    }

    @Test
    fun `each fake takes the check down its path`() {
        val network = "Google Play was not asked for the age signal (error -3); the next try is a day from now at the earliest"
        val expected = mapOf(
            AgeSignalDebug.Fake.MANDATORY_SHARED to
                listOf("getApplicableAgeFeatures", "requestAgeSignalsAccess", "checkAgeSignals", AgeSignalRules.LINE_ASKED),
            AgeSignalDebug.Fake.MANDATORY_NOT_SHARED to
                listOf("getApplicableAgeFeatures", "requestAgeSignalsAccess", AgeSignalRules.LINE_ASKED),
            AgeSignalDebug.Fake.VERIFICATION_REQUIRED to
                listOf("getApplicableAgeFeatures", "requestAgeSignalsAccess", AgeSignalRules.LINE_ASKED),
            AgeSignalDebug.Fake.NOT_APPLICABLE to listOf("getApplicableAgeFeatures", AgeSignalRules.LINE_NOT_MANDATORY),
            AgeSignalDebug.Fake.ERROR to listOf("getApplicableAgeFeatures", network),
            AgeSignalDebug.Fake.REQUEST_ERROR to listOf("getApplicableAgeFeatures", "requestAgeSignalsAccess", network),
            AgeSignalDebug.Fake.FETCH_ERROR to
                listOf("getApplicableAgeFeatures", "requestAgeSignalsAccess", "checkAgeSignals", network),
        )
        assertEquals("a path per fake", AgeSignalDebug.Fake.entries.toSet(), expected.keys)
        for ((fake, lines) in expected) {
            val (logged, prefs) = run(fake)
            assertEquals(fake.answer, lines, logged)
            val asked = AgeSignalRules.LINE_ASKED in lines
            assertEquals(fake.answer, if (asked) now else null, prefs.values[SyncPreferences.KEY_AGE_SIGNAL_ASKED])
            assertEquals(fake.answer, now, prefs.values[SyncPreferences.KEY_AGE_SIGNAL_LAST_CHECK])
        }
    }

    @Test
    fun `show says what is stored and whether a check is due`() {
        fun state(asked: Long, lastCheck: Long, installed: Long = now - 30 * day) =
            AgeSignalDebug.state(asked, lastCheck, installed, now, ZoneOffset.UTC)
        assertEquals("asked never; last check never; installed 2026-12-03 09:00:00; due: yes", state(0L, 0L))
        assertEquals(
            "asked never; last check 2027-01-02 08:00:00; installed 2026-12-03 09:00:00; " +
                "due: no, checked within a day; again from 2027-01-03 08:00:00",
            state(0L, now - day / 24),
        )
        assertEquals(
            "asked 2027-01-01 09:00:00; last check 2027-01-01 09:00:00; installed 2026-12-03 09:00:00; due: no, asked",
            state(now - day, now - day),
        )
        assertEquals(
            "asked 2027-01-01 09:00:00 (an earlier install, not counted); last check 2027-01-01 09:00:00 (an earlier install, " +
                "not counted); installed 2027-01-02 08:00:00; due: yes",
            state(now - day, now - day, installed = now - day / 24),
        )
    }
}
