package me.proton.sync.account

import kotlinx.coroutines.runBlocking
import me.proton.sync.account.PendingSessionEnds.MAX_AGE_MS
import me.proton.sync.account.PendingSessionEnds.PREFIX
import me.proton.sync.api.SessionRevoker
import me.proton.sync.api.SessionRevoker.Refresh
import me.proton.sync.api.SessionRevoker.Tokens
import me.proton.sync.contacts.FakePrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The records of sessions still to end on Proton (2.3.2, B-045): one stays, with its newest tokens, until Proton ended the
 * session or no longer knows it, or it was tried past [MAX_AGE_MS]. Each start of the app tries it once. Made-up tokens only.
 */
class PendingSessionEndsTest {

    private val prefs = FakePrefs()
    private var now = 1_800_000_000_000L

    /** The records as one process of the app sees them: a new one for each start. */
    private fun start() = PendingSessionEnds.Records(prefs, now = { now }, seal = { "sealed:$it" }, open = { it.removePrefix("sealed:") }, log = {})

    private fun session(uid: String = "uid-1") = AccountSession(accountName = "a@example.test", accessToken = "access-0", refreshToken = "refresh-0", uid = uid)

    /** A Proton that keeps [live], the one refresh token it takes, and answers every DELETE with [deleteCode] while it is set. */
    private inner class Proton(var deleteCode: Int? = null, var refreshAnswer: Pair<Int, String>? = null) {
        var live = "refresh-0"
        var ended = false
        private var turn = 0

        /** One start of the app: every leftover tried as PendingSessionEnds.end does. */
        fun startTries(records: PendingSessionEnds.Records, stored: Set<String> = emptySet()): Int {
            val left = records.leftovers(stored)
            for (l in left) {
                val outcome = runBlocking {
                    SessionRevoker.revokeNow(
                        accessToken = l.session.accessToken,
                        canRefresh = true,
                        // The recorded access token has always expired; a fresh one is good for its own start.
                        delete = { token ->
                            if (token != "access-$turn" || token == l.session.accessToken) 401 to null
                            else deleteCode?.let { 422 to "{\"Code\":$it}" } ?: (200 to null).also { ended = true }
                        },
                        refresh = {
                            refreshAnswer?.let { (status, body) -> SessionRevoker.refreshed(status, body) }
                                ?: if (l.session.refreshToken != live) SessionRevoker.refreshed(422, """{"Code":10013}""")
                                else { turn++; live = "refresh-$turn"; Refresh.Token(Tokens("access-$turn", live)) }
                        },
                        onRotated = { records.update(l.id, it) },
                    )
                }
                if (outcome.settled || l.lastTry) records.forget(l.id)
            }
            return left.size
        }
    }

    @Test
    fun `an end refused start after start keeps the newest tokens, and goes through once Proton takes it`() {
        start().remember(session())
        val proton = Proton(deleteCode = 9001)
        repeat(6) { assertEquals("start $it", 1, proton.startTries(start())) }
        assertFalse(proton.ended)
        proton.deleteCode = null
        assertEquals(1, proton.startTries(start()))
        assertTrue("the record held the token Proton still takes", proton.ended)
        assertEquals("settled: nothing left", 0, proton.startTries(start()))
    }

    @Test
    fun `a verification or a refused app version at the refresh leaves the record, the refresh token itself refused ends it`() {
        start().remember(session())
        for (code in listOf(9001, 5003)) {
            repeat(4) { assertEquals(1, Proton(refreshAnswer = 422 to "{\"Code\":$code}").startTries(start())) }
        }
        Proton(refreshAnswer = 422 to """{"Code":10013}""").startTries(start())
        assertTrue(prefs.values.isEmpty())
    }

    @Test
    fun `a record past its age gets one last try, the age counted from when it was written`() {
        start().remember(session())
        now += MAX_AGE_MS
        val proton = Proton(deleteCode = 9001)
        assertEquals("the last day still tries, and rotating its tokens makes it no younger", 1, proton.startTries(start()))
        now += 1
        assertEquals("the last try", 1, proton.startTries(start()))
        assertTrue("dropped, though Proton refused it", prefs.values.isEmpty())
    }

    @Test
    fun `an app not opened for longer than the age still ends the session`() {
        start().remember(session(), removal = true)
        now += 3 * MAX_AGE_MS
        val proton = Proton()
        assertEquals(1, proton.startTries(start()))
        assertTrue(proton.ended)
        assertTrue(prefs.values.isEmpty())
    }

    @Test
    fun `a record of an older version starts its age now, whatever its tries`() {
        prefs.values[PREFIX + "old"] = """sealed:{"name":"a@example.test","uid":"uid-1","access":"access-0","refresh":"refresh-0","tries":2,"removal":true}"""
        val left = start().leftovers(emptySet()).single()
        assertTrue(left.removal)
        assertEquals("refresh-0", left.session.refreshToken)
        now += MAX_AGE_MS
        assertFalse(start().leftovers(emptySet()).single().lastTry)
        now += 1
        assertTrue(start().leftovers(emptySet()).single().lastTry)
    }

    @Test
    fun `a clock set back starts the age anew instead of keeping the record for good`() {
        start().remember(session())
        now -= 400L * 24 * 60 * 60 * 1000
        assertFalse(start().leftovers(emptySet()).single().lastTry)
        now += MAX_AGE_MS + 1
        assertTrue(start().leftovers(emptySet()).single().lastTry)
    }

    @Test
    fun `a process never takes a record of its own for a leftover, or two ends would spend one refresh token`() {
        val process = start()
        process.remember(session(), removal = true)
        assertTrue(process.leftovers(emptySet()).isEmpty())
        assertEquals(1, start().leftovers(emptySet()).size)
    }

    @Test
    fun `a session an account stores is never ended, only a removed account's record is kept for it`() {
        val first = start()
        first.remember(session("uid-1"))
        first.remember(session("uid-2"), removal = true)
        assertTrue(start().leftovers(setOf("uid-1", "uid-2")).isEmpty())
        assertEquals("uid-2", start().leftovers(emptySet()).single().session.uid)
        assertNull("nothing to end without an id", first.remember(session("")))
    }

    @Test
    fun `an unreadable record goes, and every write is on disk at once`() {
        prefs.values[PREFIX + "broken"] = "sealed:not json"
        prefs.values["other"] = "stays"
        val records = start()
        assertTrue(records.leftovers(emptySet()).isEmpty())
        assertEquals(setOf("other"), prefs.values.keys)
        val before = prefs.commits
        val id = records.remember(session())!!
        records.update(id, Tokens("access-1", "refresh-1"))
        records.forget(id)
        assertEquals(before + 3, prefs.commits)
        records.update(id, Tokens("access-2", "refresh-2"))
        assertEquals("a settled record is not written back", setOf("other"), prefs.values.keys)
    }
}
