package me.proton.sync.rating

import android.app.Activity
import android.app.PendingIntent
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.TaskCompletionSource
import com.google.android.gms.tasks.Tasks
import com.google.android.play.core.review.ReviewInfo
import com.google.android.play.core.review.ReviewManager
import kotlinx.coroutines.runBlocking
import me.proton.sync.SyncPreferences
import me.proton.sync.contacts.FakePrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The request itself, with Google's library types and no Google (2.2.15, B-112): what counts as one, and that nothing asks at a wrong moment. */
class RatingCheckTest {

    private val day = 24 * 3_600_000L
    private var now = 1_800_000_000_000L
    private val installed = now - 40 * day
    private val prefs = FakePrefs()
    private val lines = ArrayList<String>()
    private var succeeded = now - 1000

    private inner class Google(var info: () -> Task<ReviewInfo> = { Tasks.forResult(null) }) : ReviewManager {
        val calls = ArrayList<String>()
        override fun requestReviewFlow(): Task<ReviewInfo> { calls += "request"; return info() }
        override fun launchReviewFlow(activity: Activity, info: ReviewInfo): Task<Void> { calls += "launch"; return Tasks.forResult(null) }
    }

    private fun state() = RatingRules.State(
        installed, listOf(RatingRules.Sync(succeeded, 0)), prefs.getInt(SyncPreferences.KEY_RATING_REQUESTS, 0),
        prefs.getLong(SyncPreferences.KEY_RATING_LAST_REQUEST, 0), prefs.getLong(SyncPreferences.KEY_RATING_LAST_TRY, 0)
    )

    private fun run(google: Google, calm: () -> Boolean = { true }, force: Boolean = false, timeoutMs: Long = 5_000) = runBlocking {
        RatingCheck(prefs, ::state, { google }, { lines += it }, { now }, timeoutMs, calmMs = 6, lookMs = 2, looks = 12).run(Activity(), calm, force)
    }

    private val requests get() = prefs.getInt(SyncPreferences.KEY_RATING_REQUESTS, 0)

    /** Google's ReviewInfo cannot be made here, so an answer is what the library's own creator gives. */
    private fun answered(): Task<ReviewInfo> {
        val nothing = PendingIntent::class.java.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        val create = ReviewInfo::class.java.methods.single { it.returnType == ReviewInfo::class.java && it.parameterTypes.firstOrNull() == PendingIntent::class.java }
        return Tasks.forResult(create.invoke(null, nothing, false) as ReviewInfo)
    }

    @Test
    fun `asks once, notes it, and not again for four months`() {
        val google = Google(::answered)
        run(google)
        assertEquals(listOf("request", "launch"), google.calls)
        assertEquals(1, requests)
        assertEquals(now, prefs.getLong(SyncPreferences.KEY_RATING_LAST_REQUEST, 0))
        now += 60 * day; succeeded = now; run(google)
        assertEquals(1, requests)
        for (i in 2..5) { now += 121 * day; succeeded = now; run(google) }
        assertEquals("three in all", 3, requests)
        assertEquals(6, google.calls.size)
        assertTrue(lines.first(), lines.first().contains("request 1 of 3"))
    }

    @Test
    fun `an error or no answer is no request, and the next try is a day off`() {
        val google = Google({ Tasks.forException(IllegalStateException("made up")) })
        run(google); run(google)
        assertEquals(listOf("request"), google.calls)
        assertEquals(0, requests)
        now += day; succeeded = now
        val silent = Google({ TaskCompletionSource<ReviewInfo>().task })
        run(silent, timeoutMs = 30)
        assertEquals(listOf("request"), silent.calls)
        assertEquals(0, requests)
        assertEquals(listOf("Google Play was not asked for its rating card (IllegalStateException)", "Google Play was not asked for its rating card (no answer)"), lines)
    }

    @Test
    fun `nothing at a busy moment`() {
        val google = Google(::answered)
        run(google, calm = { false })
        assertEquals(emptyList<String>(), google.calls)
        assertEquals("no try either: the next calm moment asks", 0L, prefs.getLong(SyncPreferences.KEY_RATING_LAST_TRY, 0))
        // Left while Google answered: four calm looks, 6 ms, and the fifth is the one after the answer.
        var looks = 0
        run(google, calm = { looks++ < 4 })
        assertEquals(listOf("request"), google.calls)
        assertEquals(0, requests)
    }

    /** The battery question at the start, closed after two seconds, was followed by the card three seconds later. */
    @Test
    fun `calm for a while in a row, from when the last dialog closed`() {
        val google = Google(::answered)
        val seen = ArrayList<Boolean>()
        val dialogs = listOf(true, true, false, true, true, true, false)
        run(google, calm = { (dialogs.getOrNull(seen.size) ?: true).also { seen += it } })
        assertEquals(listOf("request", "launch"), google.calls)
        assertEquals("four in a row after the last dialog, and one after Google's answer", dialogs + List(5) { true }, seen)
        // Never calm for long enough: given up, and no try on record.
        prefs.edit().clear().apply()
        var n = 0
        run(google, calm = { n++ % 3 != 0 })
        assertEquals(2, google.calls.size)
        assertEquals(12, n)
        assertEquals(0L, prefs.getLong(SyncPreferences.KEY_RATING_LAST_TRY, 0))
    }

    @Test
    fun `a sync that fails during the wait ends it`() {
        val google = Google(::answered)
        var n = 0
        run(google, calm = { if (++n == 2) succeeded = 0; true })
        assertEquals(emptyList<String>(), google.calls)
    }

    @Test
    fun `a state that cannot be read asks nothing and does not throw`() {
        val google = Google(::answered)
        runBlocking { RatingCheck(prefs, { throw SecurityException("made up") }, { google }, { lines += it }, { now }, calmMs = 0, lookMs = 1).run(Activity(), { true }) }
        assertEquals(emptyList<String>(), google.calls)
        assertTrue(lines.single(), lines.single().endsWith("(SecurityException)"))
    }

    @Test
    fun `a debug command asks whatever the rules say, but not at a busy moment`() {
        succeeded = 0
        val google = Google(::answered)
        run(google); assertEquals(emptyList<String>(), google.calls)
        run(google, calm = { false }, force = true); assertEquals(emptyList<String>(), google.calls)
        run(google, force = true); assertEquals(listOf("request", "launch"), google.calls)
    }
}
