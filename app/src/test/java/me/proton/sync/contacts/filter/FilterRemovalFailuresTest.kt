package me.proton.sync.contacts.filter

import me.proton.sync.NetworkCause
import me.proton.sync.R
import me.proton.sync.RemoteDeletionGuard
import me.proton.sync.SyncNotificationHelper
import me.proton.sync.SyncPreferences
import me.proton.sync.backup.BackupSettings
import me.proton.sync.contacts.FakePrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 2.2.10, related to B-020: a contact filter removal that "Delete from phone" confirmed and that this phone could not
 * carry out keeps that answer and is tried again at the next sync without asking, until its third failure (B-018's limit)
 * gives it up and the question comes back, this flow's only notice. Until 2.2.10 the answer was spent after its run
 * whatever happened, and the question came back at once. Made-up accounts and ids only.
 */
class FilterRemovalFailuresTest {

    private val account = "filter-a@example.test"

    @Test
    fun `a failed removal stays confirmed twice and is given up at its third failure`() {
        val first = FilterRemovalFailures.outcome(emptyMap(), mapOf("p1" to 11L, "p2" to 12L))
        assertEquals(setOf("p1", "p2"), first.stillConfirmed)
        assertEquals(emptySet<String>(), first.givenUp)
        assertEquals(mapOf(11L to 1, 12L to 1), first.strikes)
        // p2 was removed at the second sync: its count goes with it.
        val second = FilterRemovalFailures.outcome(first.strikes, mapOf("p1" to 11L))
        assertEquals(setOf("p1"), second.stillConfirmed)
        assertEquals(mapOf(11L to 2), second.strikes)
        val third = FilterRemovalFailures.outcome(second.strikes, mapOf("p1" to 11L))
        assertEquals(emptySet<String>(), third.stillConfirmed)
        assertEquals(setOf("p1"), third.givenUp)
        // Its count goes with the give-up, so an answer given to the question that comes back gets three tries again.
        assertEquals(emptyMap<Long, Int>(), third.strikes)
        assertEquals(3, FilterRemovalFailures.GIVE_UP_AT)
    }

    @Test
    fun `the counts are stored per account, written only when they change, and gone with the wipe paths`() {
        val prefs = FakePrefs()
        val key = SyncPreferences.contactFilterRemoveStrikesKey(account)
        FilterRemovalFailures.settle(prefs, account, emptyMap())
        assertTrue(prefs.values.isEmpty())
        FilterRemovalFailures.settle(prefs, account, mapOf("p1" to 11L))
        assertEquals(mapOf(11L to 1), FilterRemovalFailures.counts(prefs, account))
        assertEquals(emptyMap<Long, Int>(), FilterRemovalFailures.counts(prefs, "other@example.test"))
        FilterRemovalFailures.settle(prefs, account, emptyMap())
        assertFalse(prefs.contains(key))
        FilterRemovalFailures.settle(prefs, account, mapOf("p1" to 11L))
        FilterRemovalFailures.forgetAll(prefs, account)
        assertFalse(prefs.contains(key))
        // Raw contact ids of this phone: per account, moved by a rename, never in a backup.
        assertEquals("contact_filter_remove_strikes_$account", key)
        assertEquals(listOf(account), SyncPreferences.accountNamesOfKey(key))
        assertEquals(mapOf(key to account), SyncPreferences.keysOfRemovedAccounts(listOf(key), setOf("other@example.test")))
        assertEquals(key.replace(account, "renamed"), SyncPreferences.renamedAccountKey(key, account, "renamed"))
        assertFalse(BackupSettings.isExportable(key))
    }

    @Test
    fun `the reason names no contact and shows as an unexpected error`() {
        assertEquals("Could not remove a contact from this phone that a contact rule excludes", FilterRemovalFailures.REASON)
        assertEquals(
            R.string.error_unexpected,
            SyncNotificationHelper.friendlyMessageRes(NetworkCause.describe(FilterRemovalFailures.REASON, null)!!, retries = true)
        )
    }

    /** The filter flow, sync after sync, as ContactsSyncAdapter.applyFilterRemovals and settleFilterRemovals run it. */
    private class FilterPhone {
        val p = FakePrefs()
        val t = RemoteDeletionGuard.TYPE_CONTACTS_FILTER
        val a = "filter-a@example.test"
        val rows = mutableMapOf("p1" to 11L, "p2" to 12L)
        var failing: Set<String> = emptySet()
        var failedRuns = 0
        /** An answer the user gives while the next sync runs, after its plan and before it holds what it asks about. */
        var answerDuring: (() -> Unit)? = null
        /** The count the prompt showed after the last sync (RemoteDeletionGuard.promptStoredQuestion), 0 when taken down. */
        var prompt = 0

        /** One sync with both contacts excluded by a rule; returns the contacts the question asks about after it. */
        fun sync(): Set<String> {
            RemoteDeletionGuard.adoptLegacyApproval(p, t, a)
            val confirmed = RemoteDeletionGuard.confirmedIds(p, t, a)
            val plan = planFilterRemovals(RemoteDeletionGuard.pendingIds(p, t, a), rows.keys, rows.keys, confirmed)
            val failed = plan.delete.filter { it in failing }.associateWith { rows.getValue(it) }
            for (id in plan.delete) if (id !in failing) rows.remove(id)
            answerDuring?.invoke()
            answerDuring = null
            val outcome = FilterRemovalFailures.settle(p, a, failed)
            failedRuns += failed.size
            RemoteDeletionGuard.settleConfirmed(p, t, a, confirmed, outcome.stillConfirmed)
            if (plan.clear) {
                RemoteDeletionGuard.clearPending(p, t, a)
                prompt = 0
            } else {
                RemoteDeletionGuard.addPending(p, t, a, plan.ask)
                prompt = RemoteDeletionGuard.pendingCount(p, t, a)
            }
            return RemoteDeletionGuard.pendingIds(p, t, a)
        }
    }

    @Test
    fun `a confirmed removal that fails is tried again without asking, and asked about again after its third failure`() {
        val phone = FilterPhone()
        assertEquals(setOf("p1", "p2"), phone.sync())
        RemoteDeletionGuard.approve(phone.p, phone.t, phone.a)
        phone.failing = setOf("p1")
        // p2 goes; p1 fails, its answer stays: no question at the next syncs, until its third failure.
        assertEquals(emptySet<String>(), phone.sync())
        assertEquals(setOf("p1"), phone.rows.keys)
        assertEquals(emptySet<String>(), phone.sync())
        // The third failure gives the answer up: the question comes back, as it came back at once until 2.2.10.
        assertEquals(emptySet<String>(), phone.sync())
        assertEquals(emptySet<String>(), RemoteDeletionGuard.confirmedIds(phone.p, phone.t, phone.a))
        assertEquals(setOf("p1"), phone.sync())
        assertEquals(3, phone.failedRuns)
        // Answered again: three tries more, and once the provider lets go it is removed and nothing is left.
        RemoteDeletionGuard.approve(phone.p, phone.t, phone.a)
        phone.failing = emptySet()
        assertEquals(emptySet<String>(), phone.sync())
        assertEquals(emptySet<String>(), phone.rows.keys)
        assertEquals(emptyMap<Long, Int>(), FilterRemovalFailures.counts(phone.p, phone.a))
    }

    @Test
    fun `an answer given while a sync runs is not asked about again, and the prompt goes`() {
        val phone = FilterPhone()
        assertEquals(setOf("p1", "p2"), phone.sync())
        assertEquals(2, phone.prompt)
        // "Delete from phone" tapped while the next sync runs, after it planned to ask about both again. It holds nothing
        // the answer covers, and the prompt shows the question as stored: none, so it goes. Posted with the count the sync
        // planned with, it came back with nothing behind it, and both its buttons were ignored ("nothing is waiting").
        phone.answerDuring = { RemoteDeletionGuard.approve(phone.p, phone.t, phone.a) }
        assertEquals(emptySet<String>(), phone.sync())
        assertEquals(0, phone.prompt)
        assertEquals(setOf("p1", "p2"), RemoteDeletionGuard.confirmedIds(phone.p, phone.t, phone.a))
        // The answer stands: the next sync removes both.
        assertEquals(emptySet<String>(), phone.sync())
        assertEquals(emptySet<String>(), phone.rows.keys)
        // "Keep on phone" the same way: kept, never asked about again.
        val kept = FilterPhone()
        kept.sync()
        kept.answerDuring = { RemoteDeletionGuard.keep(kept.p, kept.t, kept.a) }
        kept.sync()
        assertEquals(0, kept.prompt)
        assertEquals(setOf("p1", "p2"), RemoteDeletionGuard.keptIds(kept.p, kept.t, kept.a))
        assertEquals(setOf("p1", "p2"), kept.rows.keys)
    }

    // ---- Where it is wired --------------------------------------------------------------------------------------------

    private val adapter: String by lazy {
        File("src/main/java/me/proton/sync/contacts/ContactsSyncAdapter.kt").readText().replace("\r\n", "\n")
    }

    private fun squash(text: String): String = text.replace(Regex("\\s+"), " ")

    private fun code(text: String): String =
        text.lines()
            .filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
            .joinToString("\n") { it.substringBefore(" // ") }

    private fun body(signature: String): String {
        assertTrue("$signature not found", adapter.contains(signature))
        return squash(code(adapter.substringAfter(signature).substringBefore("\n    }\n")))
    }

    @Test
    fun `the filter removals report their failures and keep the answers of the failed ones`() {
        val apply = body("private suspend fun applyFilterRemovals(")
        for (line in listOf(
            "me.proton.sync.RemoteDeletionGuard.adoptLegacyApproval(context, filterType, parentAccountName)",
            "confirmed = confirmed",
            "removeApprovedFilterContacts(account, parentAccountName, provider, plan.delete, existingMappings)",
            "settleFilterRemovals(parentAccountName, syncResult, confirmed, failed)",
            "forgetFilterConfirmations(parentAccountName)",
        )) assertTrue(line, apply.contains(line))
        assertFalse(apply, apply.contains("isApproved("))
        // The prompt shows the question as stored after the hold: an answer given meanwhile leaves none (2.2.10).
        assertTrue(apply, apply.contains(
            "me.proton.sync.RemoteDeletionGuard.addPending(context, filterType, parentAccountName, plan.ask) " +
                "me.proton.sync.RemoteDeletionGuard.promptStoredQuestion(context, filterType, parentAccountName)"
        ))
        assertFalse(apply, apply.contains("showRemoteDeletionPrompt("))
        val settle = body("private fun settleFilterRemovals(")
        assertTrue(settle, settle.contains("syncResult.stats.numIoExceptions += failed.size"))
        assertTrue(settle, settle.contains(
            "SyncUtils.recordSwallowedFailure(\"contacts\", parentAccountName, me.proton.sync.contacts.filter.FilterRemovalFailures.REASON)"
        ))
        assertTrue(settle, settle.contains("me.proton.sync.RemoteDeletionGuard.settleConfirmed(context, t, parentAccountName, confirmed, outcome.stillConfirmed)"))
        val remove = body("private suspend fun removeApprovedFilterContacts(")
        assertTrue(remove, remove.contains("ContactRemovalFailures.failIfDebugFault(rawId)"))
        assertTrue(remove, remove.contains("me.proton.sync.contacts.filter.FilterRowOutcome.UNMATCHED -> { failed[protonId] = rawId"))
        assertTrue(remove, remove.contains("} catch (e: kotlinx.coroutines.CancellationException) { throw e }"))
        assertTrue(remove, remove.contains("SyncLog.e(TAG, \"Failed to remove filtered contact \$protonId from the phone\", e) failed[protonId] = rawId"))
        // An edited row is no failure: its answer is spent (B-107), and it is judged again after its upload.
        assertTrue(remove, remove.contains("me.proton.sync.contacts.filter.FilterRowOutcome.EDITED -> leftOnPhone += protonId"))
        assertTrue(remove, remove.trimEnd().endsWith("return failed"))
        assertFalse(adapter.contains("suspend fun settleFilterRemovals("))
        // Reached through applyRemovals, after the server deletions: performContactsSync passes no more than before.
        val perform = body("private suspend fun performContactsSync(")
        assertTrue(perform, perform.contains("applyRemovals(account, parentAccountName, provider, syncResult, serverContactIds, existingMappings, removalFailures, filterSession)"))
        assertFalse(perform, perform.contains("applyFilterRemovals("))
        val both = body("private suspend fun applyRemovals(")
        assertTrue(both, both.contains("applyFilterRemovals(account, parentAccountName, provider, filterSession, existingMappings, syncResult)"))
    }

    @Test
    fun `the contacts deleted on Proton are planned by the guard and keep the answers of the failed removals`() {
        val server = body("private suspend fun applyServerDeletions(")
        for (line in listOf(
            "val toDelete = contactsToRemove(parentAccountName, serverContactIds, existingMappings)",
            "val plan = me.proton.sync.RemoteDeletionGuard.planRemovals(",
            "if (protonId !in plan.remove) continue",
            "removalFailures += rawId failed += protonId",
            "me.proton.sync.RemoteDeletionGuard.settleConfirmed(context, gType, parentAccountName, confirmed, failed)",
        )) assertTrue(line, server.contains(line))
        assertFalse(server, server.contains("isApproved("))
        val toRemove = body("private fun contactsToRemove(")
        val adopt = toRemove.indexOf("me.proton.sync.RemoteDeletionGuard.adoptLegacyApproval(context, gType, parentAccountName)")
        assertTrue(toRemove, adopt >= 0 && adopt < toRemove.indexOf("pruneConfirmed(context, gType, parentAccountName, serverContactIds)"))
        // A held contact whose row went leaves the question.
        assertTrue(toRemove, toRemove.contains("val stale = me.proton.sync.RemoteDeletionGuard.pendingIds(context, gType, parentAccountName) - gone.keys"))
        assertTrue(toRemove, toRemove.contains("if (stale.isNotEmpty()) me.proton.sync.RemoteDeletionGuard.forgetPending(context, gType, parentAccountName, stale)"))
        // The question's prompt shows it as stored after the hold, not this sync's count (2.2.10).
        val question = body("private fun settleServerDeletionQuestion(")
        assertTrue(question, question.contains(
            "me.proton.sync.RemoteDeletionGuard.addPending(context, gType, parentAccountName, hold) " +
                "me.proton.sync.RemoteDeletionGuard.promptStoredQuestion(context, gType, parentAccountName)"
        ))
        assertFalse(question, question.contains("showRemoteDeletionPrompt("))
    }
}
