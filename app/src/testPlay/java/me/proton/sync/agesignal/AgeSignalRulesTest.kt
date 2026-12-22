package me.proton.sync.agesignal

import com.google.android.play.agesignals.AgeSignalsException
import com.google.android.play.agesignals.model.AgeSignalsErrorCode
import com.google.android.play.agesignals.model.AgeSignalsStatus
import com.google.android.play.agesignals.model.ApplicableAgeFeature
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** When the Play version looks whether the age signal is due, and what it does with what Google says (2.2.10, B-002). */
class AgeSignalRulesTest {

    private val hour = 60 * 60 * 1000L
    private val day = 24 * hour

    /** 2027-01-02 09:00 UTC, on an install made a month before. */
    private val now = 1_798_880_400_000L
    private val installed = now - 30 * day

    private fun due(asked: Long = 0L, lastCheck: Long = 0L, installedMs: Long = installed, nowMs: Long = now) =
        AgeSignalRules.isDue(asked, lastCheck, installedMs, nowMs)

    @Test
    fun `the first start of an install or of an update checks`() {
        assertTrue(due())
        assertTrue(due(installedMs = now - 1))
        assertTrue("an install from before 2.2.10", due(installedMs = now - 700 * day))
    }

    @Test
    fun `without a request it checks again, at most once a day`() {
        assertEquals(day, AgeSignalRules.INTERVAL_MS)
        assertFalse(due(lastCheck = now))
        assertFalse(due(lastCheck = now - hour))
        assertFalse(due(lastCheck = now - day + 1))
        assertTrue(due(lastCheck = now - day))
        assertTrue(due(lastCheck = now - 20 * day))
    }

    @Test
    fun `once the request was made it never checks again`() {
        assertFalse(due(asked = now, lastCheck = now))
        assertFalse(due(asked = now - 20 * day, lastCheck = now - 20 * day))
        assertFalse(due(asked = installed, lastCheck = 0L))
        // The clock set back since: it was asked all the same.
        assertFalse(due(asked = now + 5 * day, lastCheck = now + 5 * day))
    }

    @Test
    fun `a clock set back before the last check checks at once, and only then`() {
        assertTrue(due(lastCheck = now + hour))
        // That check notes the time it ran at, so the next one waits its day again.
        assertFalse(due(lastCheck = now, nowMs = now + hour))
    }

    @Test
    fun `times copied from an old phone do not count on the new one`() {
        // Android copies none of the app's files to a new phone (NewPhoneTest), but a tool with access of its own may. The
        // app asked on the old phone and is a new install here, which the law wants to ask again.
        val newPhone = now - hour
        assertTrue(due(asked = now - 10 * day, lastCheck = now - 10 * day, installedMs = newPhone))
        assertTrue("checked on the old phone two hours ago", due(lastCheck = now - 2 * hour, installedMs = newPhone))
        // Its own times count as ever.
        assertFalse(due(asked = now - hour, installedMs = newPhone))
        assertFalse(due(asked = now - 10 * day, lastCheck = now, installedMs = newPhone))
    }

    @Test
    fun `a clock before the install itself never makes it ask at every start`() {
        // Installed with the clock years ahead, which was then put right: every time recorded since is before the install.
        val ahead = now + 900 * day
        assertFalse(due(asked = now - day, lastCheck = now - day, installedMs = ahead))
        assertFalse(due(lastCheck = now - hour, installedMs = ahead))
        assertTrue(due(lastCheck = now - day, installedMs = ahead))
        // Once the clock has passed it, one more request, noted after the install, settles it.
        assertTrue(due(asked = now - day, installedMs = ahead, nowMs = ahead + day))
        assertFalse(due(asked = ahead + day, installedMs = ahead, nowMs = ahead + 9 * day))
    }

    @Test
    fun `only Google's mandatory sharing makes the app ask`() {
        assertTrue(AgeSignalRules.isMandatory(setOf(ApplicableAgeFeature.MANDATORY_SHARING)))
        assertTrue(AgeSignalRules.isMandatory(setOf(7, ApplicableAgeFeature.MANDATORY_SHARING)))
        assertFalse("before January 2027, and outside California", AgeSignalRules.isMandatory(emptySet()))
        assertFalse("a feature a later library adds", AgeSignalRules.isMandatory(setOf(2, 7)))
    }

    @Test
    fun `the signal is fetched only when it is shared`() {
        assertTrue(AgeSignalRules.isShared(AgeSignalsStatus.SHARED))
        for (status in listOf(AgeSignalsStatus.NOT_SHARED, AgeSignalsStatus.VERIFICATION_REQUIRED, AgeSignalsStatus.UNSPECIFIED, 99, null)) {
            assertFalse("status $status", AgeSignalRules.isShared(status))
        }
    }

    @Test
    fun `an error is logged by its code or class, never by its text`() {
        assertEquals("error -3", AgeSignalRules.reason(AgeSignalsException(AgeSignalsErrorCode.NETWORK_ERROR)))
        assertEquals("error -2", AgeSignalRules.reason(AgeSignalsException(AgeSignalsErrorCode.PLAY_STORE_NOT_FOUND)))
        assertEquals("SecurityException", AgeSignalRules.reason(SecurityException("a text of its own")))
        val late = try {
            runBlocking { withTimeout(1) { awaitCancellation() } }
        } catch (e: TimeoutCancellationException) {
            e
        }
        assertEquals("no answer", AgeSignalRules.reason(late))
        assertEquals(
            "Google Play was not asked for the age signal (error -6); the next try is a day from now at the earliest",
            AgeSignalRules.lineFailed(AgeSignalsException(AgeSignalsErrorCode.PLAY_STORE_VERSION_OUTDATED)),
        )
    }

    @Test
    fun `the codes its comment explains are the library's`() {
        assertEquals(-2, AgeSignalsErrorCode.PLAY_STORE_NOT_FOUND)
        assertEquals(-3, AgeSignalsErrorCode.NETWORK_ERROR)
        assertEquals(-5, AgeSignalsErrorCode.CANNOT_BIND_TO_SERVICE)
        assertEquals(-6, AgeSignalsErrorCode.PLAY_STORE_VERSION_OUTDATED)
        assertEquals(-9, AgeSignalsErrorCode.APP_NOT_OWNED)
    }
}
