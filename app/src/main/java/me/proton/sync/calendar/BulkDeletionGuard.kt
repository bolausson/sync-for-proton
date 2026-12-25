package me.proton.sync.calendar

import android.content.Context
import android.content.SharedPreferences
import androidx.preference.PreferenceManager

/**
 * Safety guard against the app mass-deleting Proton events when the local Android
 * calendar provider under-reports.
 *
 * `reconcileDeletedEvents` infers "the user deleted this event" purely from the
 * event being absent in the local Android calendar provider. If a calendar's events
 * vanish locally while the Room mappings survive (OS-cleared Calendar storage, an
 * account/calendar-id glitch, a half-restored DB), that inference would delete them
 * ALL on Proton: real, irreversible data loss.
 *
 * This guard intercepts any *suspiciously large* deletion, holds it back (never
 * deletes on Proton automatically), and asks the user via an ongoing notification to
 * either **Keep on Proton** (restore the events on the phone) or **Delete on Proton**
 * (confirm it was intentional). The affected Proton *calendar* ids are kept (so Keep
 * re-downloads just those, not the whole account) and a count for the notification text.
 *
 * Since 2.2.10 (B-020) the Proton event ids the question is about are kept too ([heldIds]), and "Delete on Proton"
 * confirms exactly those ([confirmHeld]): until 2.2.9 the answer was one flag, cleared at the end of the next pass
 * whatever Proton answered, so every deletion Proton refused or that could not be sent (no network, a 5xx, no member
 * of the account's own) was found missing again by the next sync and asked about again if it still looked like a bulk
 * one: up to three times for a refusal, until the third gave it up (DeletionPassRefusals), and at every sync for a
 * network failure. A confirmed deletion now stays confirmed ([confirmedIds]) until Proton takes it, the pass gives it
 * up (its mapping goes in both cases), its row is back on the phone, or its mapping is gone otherwise
 * ([BulkDeletionPass.confirmedToKeep]); a "Keep on Proton" given to a later question about its calendar keeps it
 * confirmed too ([keptByRestore]). The flag also approved deletions nobody was asked about, ones that vanished
 * between the question and the answer: the confirmation now reaches only the ids the question showed, and anything
 * else is judged on its own ([planCalendar]). An answer given to a question that 2.2.9 or older asked, which kept no
 * ids, still approves that question's calendars once ([legacyApproval]), as 2.2.9 would have.
 */
object BulkDeletionGuard {

    /** Below this many deletions we don't guard: deleting a handful of events is normal. */
    const val ABS_MIN = 10

    /** A partial wipe is suspicious when at least this fraction of a calendar's events vanished at once. */
    const val FRACTION = 0.5

    private val lock = Any()

    private fun countKey(account: String) = "bulk_del_pending_count_$account"
    private fun calsKey(account: String) = "bulk_del_pending_cals_$account"
    /** Until 2.2.9 the answer "Delete on Proton"; since 2.2.10 only an answer to a question asked without ids. */
    private fun approvedKey(account: String) = "bulk_del_approved_$account"
    private fun restoreKey(account: String) = "bulk_del_restore_$account"
    private fun heldKey(account: String) = "bulk_del_held_$account"
    private fun confirmedKey(account: String) = "bulk_del_confirmed_$account"

    /**
     * The per-account preference prefixes of this guard, each listed in SyncPreferences.ACCOUNT_SCOPED_PREFIXES since
     * 2.2.10: an account removed in Android's settings left them behind until then, and an account added again under the
     * same name inherited its question. None is a prefix of another.
     */
    internal val ACCOUNT_KEY_PREFIXES: List<String> = listOf(
        "bulk_del_pending_count_", "bulk_del_pending_cals_", "bulk_del_approved_", "bulk_del_restore_",
        "bulk_del_held_", "bulk_del_confirmed_",
    )

    /**
     * True when a calendar's deletion set is large enough to be a likely provider glitch
     * rather than genuine user intent.
     *
     * @param deletedCount mapped events missing from the local provider for this calendar
     * @param localCount   mapped events still on the phone for this calendar ([mappedRowsPresent]). Not every row the
     *                     provider reports: an event that exists only on the phone (held for the user's choice in a
     *                     shared calendar, kept there, or not sent yet) is not one of Proton's, and counting it switched
     *                     the whole-calendar rule off for a calendar whose every synced event had vanished.
     * @param totalMappings events we had previously synced for this calendar
     */
    fun isSuspicious(deletedCount: Int, localCount: Int, totalMappings: Int): Boolean {
        if (deletedCount == 0) return false
        if (localCount == 0 && totalMappings > 0) return true                 // whole calendar vanished locally
        return deletedCount >= ABS_MIN && deletedCount >= totalMappings * FRACTION
    }

    /** How many of [mappedAndroidIds] (a calendar's mapped rows, each counted once) the provider still has ([existingAndroidIds]). */
    fun mappedRowsPresent(mappedAndroidIds: Collection<Long>, existingAndroidIds: Set<Long>): Int =
        mappedAndroidIds.toHashSet().count { it in existingAndroidIds }

    /**
     * The mapped events of a calendar still on the phone and all of them, for [planCalendar]: only those mapped [before] this
     * run's download (null: not known) and the [missing] ones. The pass comes after it, and through 2.3.1 one new event made a
     * calendar whose nine others had vanished look like nine small deletions (2.3.2). Where all that is missing came down in this
     * very run, every one counts, as before. [rows]: the calendar's mappings, event id to row id; [existing]: the rows there are. A
     * row a new event has was handed out again, and is no longer the older one's.
     */
    fun shareOf(rows: Map<String, Long?>, missing: Set<String>, before: Set<String>?, existing: Set<Long>): Pair<Int, Int> {
        val all = before == null || missing.none { it in before }
        val (judged, new) = rows.entries.partition { all || it.key in before.orEmpty() || it.key in missing }
        return mappedRowsPresent(judged.mapNotNull { it.value } - new.mapNotNullTo(HashSet()) { it.value }, existing) to judged.size
    }

    /**
     * What the deletion pass does with one calendar's mapped events whose rows are gone: [send] goes to Proton,
     * [hold] waits for the question, both in the order the pass found them; [confirmed] of [send] go under the user's
     * "Delete on Proton".
     */
    data class CalendarPlan(val send: Set<String>, val hold: Set<String>, val confirmed: Int)

    /**
     * One calendar's plan (B-020, 2.2.10). [missing]: the Proton ids of its mapped events whose rows are gone; [confirmed]:
     * the deletions the user confirmed and that are not settled yet ([confirmedIds]); [approveAll]: an answer to a
     * question asked without ids ([legacyApproval]) covers this calendar; [present]: its mapped rows still on the phone
     * ([mappedRowsPresent]); [total]: its mappings.
     *
     * A confirmed deletion is sent without asking again. The others are judged as before, on their own: held when they
     * look like a bulk deletion, the confirmed ones counted as gone already (the calendar the user kept has [total] less
     * those), else sent with them. Until 2.2.9 a confirmation reached every deletion of the next pass, also one that
     * vanished after the question, and none of the pass after it.
     *
     * [held]: what the question waiting names. It stays held until it is answered or its rows are back, whatever share of the
     * calendar it is by now (2.3.2), as RemoteDeletionGuard.planRemovals keeps it in the other direction. Through 2.3.1 a calendar
     * that grew before the answer (12 of 20 vanished, then five new events) no longer looked like a bulk deletion, and all of
     * it was deleted on Proton unasked. What vanished since joins the question when all of it together looks like one.
     */
    fun planCalendar(
        missing: List<String>, confirmed: Set<String>, approveAll: Boolean, present: Int, total: Int, held: Set<String> = emptySet()
    ): CalendarPlan {
        if (approveAll) return LinkedHashSet(missing).let { CalendarPlan(it, emptySet(), it.size) }
        val sure = missing.filterTo(LinkedHashSet()) { it in confirmed }
        val others = missing.filterTo(LinkedHashSet()) { it !in sure }
        if (others.isEmpty()) return CalendarPlan(sure, emptySet(), sure.size)
        return if (isSuspicious(others.size, present, total - sure.size)) {
            CalendarPlan(sure, others, sure.size)
        } else {
            val stillAsked = others.filterTo(LinkedHashSet()) { it in held }
            CalendarPlan(missing.filterTo(LinkedHashSet()) { it !in stillAsked }, stillAsked, sure.size)
        }
    }

    private fun prefs(context: Context) = PreferenceManager.getDefaultSharedPreferences(context)

    private fun stringSet(p: SharedPreferences, key: String): Set<String> =
        p.getStringSet(key, null)?.toSet() ?: emptySet()

    fun pendingCount(context: Context, account: String): Int =
        prefs(context).getInt(countKey(account), 0)

    /** The Proton event ids the question is about (2.2.10); empty while none waits, and for a question 2.2.9 asked. */
    fun heldIds(context: Context, account: String): Set<String> = heldIds(prefs(context), account)

    internal fun heldIds(p: SharedPreferences, account: String): Set<String> = stringSet(p, heldKey(account))

    /** The Proton calendar ids the question is about: what "Keep on Proton" downloads again. */
    fun heldCalendars(context: Context, account: String): Set<String> = stringSet(prefs(context), calsKey(account))

    /** The deletions the user confirmed with "Delete on Proton" that Proton has not taken and the pass has not given up. */
    fun confirmedIds(context: Context, account: String): Set<String> = confirmedIds(prefs(context), account)

    internal fun confirmedIds(p: SharedPreferences, account: String): Set<String> = stringSet(p, confirmedKey(account))

    /**
     * An answer "Delete on Proton" to a question asked without ids (by 2.2.9 or older, or given to such a question
     * before the update): the question's calendars ([heldCalendars]), whose deletions the next pass sends as 2.2.9's
     * answer let it, and then keeps as confirmed ones; null when there is none, or when it names no calendar (2.2.9
     * always named them).
     */
    fun legacyApproval(context: Context, account: String): Set<String>? = legacyApproval(prefs(context), account)

    internal fun legacyApproval(p: SharedPreferences, account: String): Set<String>? =
        if (p.getBoolean(approvedKey(account), false)) stringSet(p, calsKey(account)).takeIf { it.isNotEmpty() } else null

    /** Whether "Keep on Proton" was answered and the next sync has not downloaded the calendars again yet. */
    fun restoreRequested(context: Context, account: String): Boolean = restoreCalendars(prefs(context), account) != null

    /**
     * The user tapped "Delete on Proton" (BulkDeletionReceiver): the deletions the question showed ([heldIds]) are
     * confirmed, for good until each is settled (B-020, 2.2.10), and the question is answered. A question 2.2.9 or older
     * asked holds no ids: then its calendars are approved once ([legacyApproval]). Returns how many deletions the answer
     * covers; 0 when no question waits.
     */
    fun confirmHeld(context: Context, account: String): Int = confirmHeld(prefs(context), account)

    internal fun confirmHeld(p: SharedPreferences, account: String): Int = synchronized(lock) {
        val held = heldIds(p, account)
        val count = p.getInt(countKey(account), 0)
        val e = p.edit()
        val covered = when {
            held.isNotEmpty() -> {
                e.putStringSet(confirmedKey(account), confirmedIds(p, account) + held)
                // Answered: "Keep on Proton" can no longer be given to it.
                e.remove(calsKey(account))
                held.size
            }
            // The legacy approval reads the question's calendars, so they stay until the pass has used it.
            count > 0 -> {
                e.putBoolean(approvedKey(account), true)
                count
            }
            else -> 0
        }
        e.remove(heldKey(account)).remove(countKey(account)).apply()
        covered
    }

    /** User tapped "Keep on Proton": ask the next sync to re-download the affected calendars. */
    fun requestRestore(context: Context, account: String) = requestRestore(prefs(context), account)

    internal fun requestRestore(p: SharedPreferences, account: String) =
        p.edit().putBoolean(restoreKey(account), true).apply()

    /**
     * The Proton calendar ids a pending restore downloads again, null when none is pending. The request and its question stay until
     * [restoreDone], so a sync cut short in the middle repeats the restore before its deletion pass (2.3.2): until then both
     * were cleared first, and events whose rows had gone while their mappings had not were deleted on Proton, or a
     * calendar the restore had not come to yet. The confirmed deletions stay: the restore keeps those of its calendars
     * ([keptByRestore]).
     */
    fun restoreCalendars(context: Context, account: String): Set<String>? = restoreCalendars(prefs(context), account)

    internal fun restoreCalendars(p: SharedPreferences, account: String): Set<String>? =
        if (p.getBoolean(restoreKey(account), false)) stringSet(p, calsKey(account)) else null

    /** Every calendar of the pending restore is ready to be downloaded again: the request goes, with its question. */
    fun restoreDone(context: Context, account: String) = restoreDone(prefs(context), account)

    internal fun restoreDone(p: SharedPreferences, account: String) = synchronized(lock) {
        p.edit()
            .remove(restoreKey(account))
            .remove(calsKey(account))
            .remove(countKey(account))
            .remove(heldKey(account))
            .apply()
    }

    /**
     * The confirmations of [ids] end, on disk: their rows are back on the phone, and the restore is about to delete those and
     * download them again. Repeated after a cut, it would take the missing rows for the confirmed deletions.
     */
    fun endConfirmations(context: Context, account: String, ids: Set<String>) = endConfirmations(prefs(context), account, ids)

    internal fun endConfirmations(p: SharedPreferences, account: String, ids: Set<String>) {
        synchronized(lock) {
            val confirmed = confirmedIds(p, account)
            if (confirmed.any { it in ids }) p.edit().putStringSet(confirmedKey(account), confirmed - ids).commit()
        }
    }

    /**
     * Which event mappings of a calendar that "Keep on Proton" downloads again
     * (CalendarSyncAdapter.applyBulkDeletionRestore) the restore leaves in place (B-020, 2.2.10): the deletions the user
     * confirmed with "Delete on Proton" ([confirmedIds]) that are still pending, their row gone. A confirmed deletion is
     * sent, never held, so the question that Keep answered did not show it, and Keep must not undo it. Until this the
     * restore wiped those mappings with the rest of the calendar's: its download brought the events back as new rows, and
     * the next pass dropped their confirmations without a word, before Proton took them or the pass gave them up. Kept,
     * they stay off the phone (the download's per-event skip), the deletion pass sends them as confirmed, and the strikes
     * it counted for them stay (DeletionPassRefusals).
     *
     * [rows]: the calendar's event mappings, Proton event id to phone row id; [confirmed]: [confirmedIds]; [liveRows]:
     * which of the rows it is given the phone still has, null when that could not be read, asked only when the calendar
     * has confirmed deletions. One whose row is back is downloaded again with the others, and its confirmation ends as
     * the pass ends it ([BulkDeletionPass.confirmedToKeep]). A failed read keeps them all: each is a deletion the user
     * confirmed.
     */
    internal fun keptByRestore(
        rows: Map<String, Long?>,
        confirmed: Set<String>,
        liveRows: (Set<Long>) -> Set<Long>?
    ): Set<String> {
        val pending = rows.filter { (id, row) -> row != null && id in confirmed }
        if (pending.isEmpty()) return emptySet()
        val live = liveRows(pending.values.filterNotNull().toSet())
        return pending.filter { (_, row) -> live == null || row !in live }.keys.toCollection(LinkedHashSet())
    }

    /**
     * A deletion pass reads the question's state as it starts ([BulkDeletionPass]); [finishPass] writes what it found.
     */
    fun startPass(context: Context, account: String): BulkDeletionPass = startPass(prefs(context), account)

    internal fun startPass(p: SharedPreferences, account: String): BulkDeletionPass = synchronized(lock) {
        val held = heldIds(p, account)
        BulkDeletionPass(
            confirmedIds(p, account), legacyApproval(p, account), held, stringSet(p, calsKey(account)),
            askedWithoutIds = held.isEmpty() && p.getInt(countKey(account), 0) > 0
        )
    }

    /**
     * The end of a deletion pass ([pass]; [stillMapped]: which of its [BulkDeletionPass.confirmedCandidates] still have a
     * mapping with a row): the question is now about what this pass held, with what a calendar it could not read held
     * before, and the confirmed deletions are those still pending. Written against what is stored now, not what the pass
     * read at its start: a "Delete on Proton" given while it ran confirmed ids the pass did not know of, and they are
     * neither dropped nor asked about again. A legacy approval is spent by any pass that ran: one given while the pass
     * ran (to a question 2.2.9 posted) is asked again, the safe way. Returns how many deletions the question is about
     * now: the prompt shows that count, or goes when it is 0.
     */
    fun finishPass(context: Context, account: String, pass: BulkDeletionPass, stillMapped: Set<String>): Int =
        finishPass(prefs(context), account, pass, stillMapped)

    internal fun finishPass(p: SharedPreferences, account: String, pass: BulkDeletionPass, stillMapped: Set<String>): Int =
        synchronized(lock) {
            val keep = pass.confirmedToKeep(stillMapped)
            val confirmed = (confirmedIds(p, account) - pass.confirmedToDrop(keep)) + keep
            val held = pass.heldToKeep() - confirmed
            val e = p.edit()
            if (confirmed.isEmpty()) e.remove(confirmedKey(account)) else e.putStringSet(confirmedKey(account), confirmed)
            if (held.isEmpty()) {
                e.remove(heldKey(account)).remove(countKey(account))
                // The calendars a "Keep on Proton" still waiting for the next sync downloads again stay until it does.
                if (!p.getBoolean(restoreKey(account), false)) e.remove(calsKey(account))
            } else {
                e.putStringSet(heldKey(account), held).putInt(countKey(account), held.size)
                    .putStringSet(calsKey(account), pass.calendarsToKeep())
            }
            e.remove(approvedKey(account))
            e.apply()
            held.size
        }

    /**
     * The mappings the question and the confirmations name are gone, so they are void: everything of [account]'s goes.
     * For every path that wipes the account's event mappings behind the guard's back (RemoteDeletionGuard.forgetHolds
     * for the calendar: its sync switched off, a forced Remote-to-Local resync, a backup import, the account removed).
     * Until 2.2.10 the question stayed up after them, and its answer then reached whatever the next pass found missing;
     * a confirmation kept since 2.2.10 would also outlive them, and Proton's ids come back with the next download.
     */
    fun forget(context: Context, account: String) = forget(prefs(context), account)

    internal fun forget(p: SharedPreferences, account: String) = synchronized(lock) {
        p.edit()
            .remove(countKey(account)).remove(calsKey(account)).remove(approvedKey(account)).remove(restoreKey(account))
            .remove(heldKey(account)).remove(confirmedKey(account))
            .apply()
    }
}

/**
 * One deletion pass's view of the bulk-deletion question (B-020, 2.2.10), built from what was stored as it started
 * ([BulkDeletionGuard.startPass]) and filled calendar by calendar ([plan], [notRead]). Pure: the pass reads the phone
 * and Room, this decides.
 *
 * [confirmed]: the confirmed deletions not settled yet; [legacy]: an answer to a question asked without ids
 * ([BulkDeletionGuard.legacyApproval]); [heldBefore] and [calendarsBefore]: the question as the previous pass left it;
 * [askedWithoutIds]: it is one 2.2.9 or older asked, about whatever is missing in its calendars.
 */
class BulkDeletionPass internal constructor(
    private val confirmed: Set<String>,
    internal val legacy: Set<String>?,
    private val heldBefore: Set<String>,
    private val calendarsBefore: Set<String>,
    private val askedWithoutIds: Boolean = false,
) {
    /** Held by this pass, for the question. */
    val held = LinkedHashSet<String>()

    /** The calendars of [held]. */
    val heldCalendars = LinkedHashSet<String>()

    /** Confirmed deletions (or approved by [legacy]) this pass found missing: pending until Proton takes them. */
    private val confirmedSeen = LinkedHashSet<String>()

    /** The mapped events of the calendars this pass could not read: their question and confirmations stay as they are. */
    private val unread = HashSet<String>()
    private val unreadCalendars = HashSet<String>()

    /**
     * Plan one calendar ([BulkDeletionGuard.planCalendar]) and note what it holds and what it sends under a confirmation.
     */
    fun plan(calendarId: String, missing: List<String>, present: Int, total: Int): BulkDeletionGuard.CalendarPlan {
        val approveAll = legacy != null && calendarId in legacy
        val asked = if (askedWithoutIds && calendarId in calendarsBefore) missing.toSet() else heldBefore
        val plan = BulkDeletionGuard.planCalendar(missing, confirmed, approveAll, present, total, asked)
        if (plan.hold.isNotEmpty()) {
            held.addAll(plan.hold)
            heldCalendars.add(calendarId)
        }
        for (id in plan.send) if (approveAll || id in confirmed) confirmedSeen.add(id)
        return plan
    }

    /** A calendar whose rows could not be read: what was asked and confirmed about [mappedIds] is kept as it was. */
    fun notRead(calendarId: String, mappedIds: Collection<String>) {
        unread.addAll(mappedIds)
        unreadCalendars.add(calendarId)
    }

    /** The confirmed deletions that may still be pending, to be looked up in the mappings. */
    fun confirmedCandidates(): Set<String> = confirmedSeen + confirmed.filter { it in unread }

    /**
     * The confirmed deletions still pending: those this pass found missing or could not look at, whose mapping is still
     * there ([stillMapped]). One Proton took or the pass gave up lost its mapping; one whose row is back, or whose mapping
     * went otherwise, is no longer a deletion.
     */
    internal fun confirmedToKeep(stillMapped: Set<String>): Set<String> =
        confirmedCandidates().filterTo(LinkedHashSet()) { it in stillMapped }

    /** The confirmations this pass saw end: every one it read as it started, but those it keeps. */
    internal fun confirmedToDrop(keep: Set<String>): Set<String> = confirmed - keep

    /** The question after this pass: what it held, and what a calendar it could not read held before. */
    internal fun heldToKeep(): Set<String> = held + heldBefore.filter { it in unread }

    /** The calendars of [heldToKeep]. */
    internal fun calendarsToKeep(): Set<String> = heldCalendars + calendarsBefore.filter { it in unreadCalendars }
}
