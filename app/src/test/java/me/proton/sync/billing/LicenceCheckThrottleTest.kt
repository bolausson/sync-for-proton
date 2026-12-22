package me.proton.sync.billing

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The direct version's background licence check asks the licence proxy at most about once an hour (B-010, 2.2.10). It
 * asked at every start of the app's process: up to about 96 times a day on a 15-minute sync interval, as the proxy's log
 * showed (4,324 checks from 50 subscriptions in a week).
 */
class LicenceCheckThrottleTest {

    private val now = 1_800_000_000_000L
    private val minute = 60_000L

    @Test
    fun aStartWithinTheHourOfTheLastCheckSkipsIt() {
        assertFalse(LicenceCheckThrottle.isDue(idStored = true, stateKnown = true, lastCheckMs = now - minute, nowMs = now))
        assertFalse(LicenceCheckThrottle.isDue(idStored = true, stateKnown = true, lastCheckMs = now - 59 * minute, nowMs = now))
        assertFalse(LicenceCheckThrottle.isDue(idStored = true, stateKnown = true, lastCheckMs = now, nowMs = now))
    }

    @Test
    fun anHourAfterTheLastCheckItAsksAgain() {
        assertTrue(LicenceCheckThrottle.isDue(idStored = true, stateKnown = true, lastCheckMs = now - 60 * minute, nowMs = now))
        assertTrue(LicenceCheckThrottle.isDue(idStored = true, stateKnown = true, lastCheckMs = now - 61 * minute, nowMs = now))
        assertTrue(LicenceCheckThrottle.isDue(idStored = true, stateKnown = true, lastCheckMs = now - 30L * 24 * 60 * minute, nowMs = now))
    }

    @Test
    fun withoutAStoredAnswerItAlwaysChecks() {
        // No state stored yet: the gate stays closed until a check answers (a first start, a cleared app).
        assertTrue(LicenceCheckThrottle.isDue(idStored = true, stateKnown = false, lastCheckMs = now - minute, nowMs = now))
        // No check recorded: an install updated from 2.2.9 checks once at its first start.
        assertTrue(LicenceCheckThrottle.isDue(idStored = true, stateKnown = true, lastCheckMs = 0L, nowMs = now))
        // No id stored: the check finds that on the phone and asks nobody, so it always runs.
        assertTrue(LicenceCheckThrottle.isDue(idStored = false, stateKnown = true, lastCheckMs = now - minute, nowMs = now))
    }

    @Test
    fun aClockSetBackBeforeTheLastCheckChecks() {
        assertTrue(LicenceCheckThrottle.isDue(idStored = true, stateKnown = true, lastCheckMs = now + 5 * minute, nowMs = now))
    }

    @Test
    fun theIntervalIsAboutAnHour() {
        assertTrue(LicenceCheckThrottle.INTERVAL_MS == 60 * minute)
    }

    @Test
    fun aSettingsOpeningTakesOnlyAnAnswerSecondsOld() {
        // The start's check that just ran for the user's opening (2.2.10): its answer stands for the screen.
        val fresh = LicenceCheckThrottle.SETTINGS_FRESH_MS
        assertFalse(LicenceCheckThrottle.isDue(idStored = true, stateKnown = true, lastCheckMs = now - 1_000, nowMs = now, intervalMs = fresh))
        assertFalse(LicenceCheckThrottle.isDue(idStored = true, stateKnown = true, lastCheckMs = now - 9_999, nowMs = now, intervalMs = fresh))
        // Any later opening checks as before, and so does one without a stored answer or with the clock set back.
        assertTrue(LicenceCheckThrottle.isDue(idStored = true, stateKnown = true, lastCheckMs = now - fresh, nowMs = now, intervalMs = fresh))
        assertTrue(LicenceCheckThrottle.isDue(idStored = true, stateKnown = true, lastCheckMs = now - minute, nowMs = now, intervalMs = fresh))
        assertTrue(LicenceCheckThrottle.isDue(idStored = true, stateKnown = false, lastCheckMs = now - 1_000, nowMs = now, intervalMs = fresh))
        assertTrue(LicenceCheckThrottle.isDue(idStored = false, stateKnown = true, lastCheckMs = now - 1_000, nowMs = now, intervalMs = fresh))
        assertTrue(LicenceCheckThrottle.isDue(idStored = true, stateKnown = true, lastCheckMs = now + 1_000, nowMs = now, intervalMs = fresh))
        assertTrue(fresh < minute)
    }
}
