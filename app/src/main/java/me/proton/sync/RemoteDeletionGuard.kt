package me.proton.sync

import android.content.Context
import android.content.SharedPreferences
import androidx.preference.PreferenceManager

/**
 * Confirm-before-delete guard for the **server → local** direction.
 *
 * When items vanish from Proton (contacts, or calendar events), removing them locally is
 * normally correct — but a *transient / partial* server response could wrongly wipe local
 * data, and silently skipping (the pre-v1.5.11 behaviour) leaves the user unable to remove
 * genuinely-deleted items. So for a *suspiciously large* shrink this guard HOLDS the local
 * deletion and asks the user via a notification:
 *  - **Delete from phone** → approve; the held deletions are carried out.
 *  - **Keep on phone**     → remember those ids as *kept*; never delete them, never re-prompt —
 *                            until they reappear on Proton (then they're pruned from *kept*).
 *
 * Not asked: an event of a read-only external calendar that Proton re-imported under a new id and that is on the phone
 * again under that id with its row's content to the letter, so nothing is lost (`replacedByNewCopies` in the calendar
 * package). Still asked when that row holds something of the user's or was moved there from a deleted calendar
 * (`planServerDeletions`).
 *
 * Parameterised by [type] ([TYPE_CONTACTS] / [TYPE_CALENDAR]) so both sync adapters share it.
 * State lives in SharedPreferences (survives process death). All mutations are synchronized
 * because the calendar adapter deletes per-calendar across parallel coroutines.
 *
 * Since 2.2.10 (related to B-020) "Delete from phone" confirms exactly the ids the question held ([approve],
 * [confirmedIds]), and each stays confirmed until the phone has removed it or it no longer needs removing: back on
 * Proton ([pruneConfirmed]), its row or mapping gone, or the paths that wipe the local data ([forgetHolds]). Until 2.2.9
 * the answer was one flag over the held set, cleared after the next run whatever happened: a removal the phone could not
 * carry out (a provider error) lost its answer, and when ten or more failed and they were still half the mappings the
 * same removals were asked about again; the flag also left later deletions waiting, neither removed nor asked about,
 * while it stood. A confirmed removal is removed without asking again; everything else is judged on its own
 * ([planRemovals], the calendar's planServerDeletions). Its failures count B-018's strikes: the first three fail their
 * run, and from the third on the lasting notice names the item (ContactRemovalFailures for contacts,
 * calendar.EventRemovalFailures for events). That is B-018's give-up, of the failed runs: the removal stays confirmed,
 * is still tried at every sync, and is never asked about again, since asking again could not make the phone remove it.
 * A contact filter removal, which has no lasting notice, gives its confirmation up at its third failure instead
 * (contacts.filter.FilterRemovalFailures), so the question tells the user that the contact is still on the phone. An
 * answer given before 2.2.10 (the flag) becomes confirmed ids at the next sync ([adoptLegacyApproval]).
 */
object RemoteDeletionGuard {

    const val TYPE_CONTACTS = "contacts"
    const val TYPE_CALENDAR = "calendar"

    /**
     * Contacts a **filter rule** would remove from the phone while they remain on Proton.
     *
     * A separate type rather than a reuse of [TYPE_CONTACTS], because the two differ in every
     * respect that matters here. The pending and kept sets are pruned against ids still present on
     * the server, and a filter-excluded contact is *always* on the server, so sharing the type
     * would erase the pending set before the user could answer and let the kept set evaporate and
     * re-prompt for ever. [isSuspicious] is also deliberately not consulted for this type: its
     * ten-item, fifty-percent threshold exists to catch a server glitch, whereas here the
     * destructive input is a rule the user typed, so every removal is confirmed however small.
     *
     * Sharing the type would also mean approving a server deletion silently approved a filter
     * removal, since the pending and approved keys are per type.
     */
    const val TYPE_CONTACTS_FILTER = "contacts_filter"

    /** Below this many deletions we don't prompt — removing a handful is normal user activity. */
    const val ABS_MIN = 10
    const val FRACTION = 0.5

    private val lock = Any()

    private fun countKey(t: String, a: String) = "remote_del_count_${t}_$a"
    private fun pendingKey(t: String, a: String) = "remote_del_pending_${t}_$a"
    /** Until 2.2.9 the answer "Delete from phone"; since 2.2.10 only an answer given before the update ([adoptLegacyApproval]). */
    private fun approvedKey(t: String, a: String) = "remote_del_approved_${t}_$a"
    private fun keptKey(t: String, a: String) = "remote_del_kept_${t}_$a"
    private fun rekeyedKey(a: String) = "remote_del_rekeyed_${TYPE_CALENDAR}_$a"
    /** The ids "Delete from phone" confirmed that the phone has not removed yet (2.2.10, [confirmedIds]). */
    private fun confirmedKey(t: String, a: String) = "remote_del_confirmed_${t}_$a"

    /**
     * The prefixes of this guard's per-account keys, each followed by nothing but the account name: every kind above of
     * every type, and [rekeyedKey]. An account rename moves the keys by them (SyncPreferences.renamedAccountKey, 2.2.10,
     * review finding R7-ACC-REV-1); an account's removal drops them through the guard itself ([forgetAllHolds],
     * [forgetAllKept]), so they are not in SyncPreferences.ACCOUNT_SCOPED_PREFIXES. "remote_del_pending_contacts_" also
     * begins the filter type's key, "remote_del_pending_contacts_filter_<account>": read with the longer prefix first, as
     * SyncPreferences.accountNamesOfKey reads contact_name_mode_reapply_.
     */
    internal val ACCOUNT_KEY_PREFIXES: List<String> =
        listOf(TYPE_CONTACTS, TYPE_CALENDAR, TYPE_CONTACTS_FILTER).flatMap { t ->
            listOf(countKey(t, ""), pendingKey(t, ""), approvedKey(t, ""), keptKey(t, ""), confirmedKey(t, ""))
        } + rekeyedKey("")

    private fun prefs(c: Context) = PreferenceManager.getDefaultSharedPreferences(c)

    /** A shrink large enough to be a likely glitch rather than genuine intent. */
    fun isSuspicious(deleteCount: Int, serverCount: Int, mappingCount: Int): Boolean {
        if (deleteCount == 0) return false
        if (serverCount == 0 && mappingCount > 0) return true          // everything vanished from the server
        return deleteCount >= ABS_MIN && deleteCount >= mappingCount * FRACTION
    }

    /** What one pass does with the items gone from Proton ([planRemovals]): [remove] now, [hold] for the question. */
    data class RemovalPlan(val remove: Set<String>, val hold: Set<String>)

    /**
     * One contacts pass's decision (2.2.10), pure so every case is tested without a phone. [gone]: the mapped items Proton
     * no longer lists, with a row on the phone and not kept; [confirmed]: those "Delete from phone" confirmed
     * ([confirmedIds]); [held]: the question waiting ([pendingIds]); [serverCount] and [mappingCount]: what Proton lists
     * and what the phone had mapped.
     *
     * A confirmed item is removed without asking again. The others are judged on their own, against the items the user
     * did not already give up (the mappings less the confirmed ones), as the bulk deletion's other direction judges them
     * (calendar.BulkDeletionGuard.planCalendar): held when they look like a glitch, else removed, but for those a question
     * waits for, which stay held until it is answered, as the calendar's planServerDeletions keeps them. Until 2.2.9 a
     * held contact went without the answer once the shrink stopped looking suspicious (more contacts mapped, or some of
     * the vanished ones back), and the flag of an answer left every deletion it did not cover waiting.
     */
    fun planRemovals(
        gone: Collection<String>,
        confirmed: Set<String>,
        held: Set<String>,
        serverCount: Int,
        mappingCount: Int
    ): RemovalPlan {
        val sure = gone.filterTo(LinkedHashSet()) { it in confirmed }
        val others = gone.filterTo(LinkedHashSet()) { it !in sure }
        return when {
            others.isEmpty() -> RemovalPlan(sure, emptySet())
            isSuspicious(others.size, serverCount, mappingCount - sure.size) -> RemovalPlan(sure, others)
            else -> {
                val stillAsked = others.filterTo(LinkedHashSet()) { it in held }
                RemovalPlan(sure + (others - stillAsked), stillAsked)
            }
        }
    }

    /**
     * Whether an answer "Delete from phone" given before 2.2.10 waits for its sync ([adoptLegacyApproval]): no question
     * waits then. Since 2.2.10 an answer leaves no flag; it confirms the held ids ([approve]).
     */
    fun isApproved(c: Context, t: String, a: String): Boolean =
        prefs(c).getBoolean(approvedKey(t, a), false)

    /**
     * The ids "Delete from phone" confirmed for [t] of [a] that the phone has not removed yet (2.2.10): removed without
     * asking again, until each is removed or no longer needs removing.
     */
    fun confirmedIds(c: Context, t: String, a: String): Set<String> = confirmedIds(prefs(c), t, a)

    internal fun confirmedIds(p: SharedPreferences, t: String, a: String): Set<String> =
        p.getStringSet(confirmedKey(t, a), emptySet())?.toSet() ?: emptySet()

    fun keptIds(c: Context, t: String, a: String): Set<String> = keptIds(prefs(c), t, a)

    internal fun keptIds(p: SharedPreferences, t: String, a: String): Set<String> =
        p.getStringSet(keptKey(t, a), emptySet())?.toSet() ?: emptySet()

    fun pendingIds(c: Context, t: String, a: String): Set<String> = pendingIds(prefs(c), t, a)

    internal fun pendingIds(p: SharedPreferences, t: String, a: String): Set<String> =
        p.getStringSet(pendingKey(t, a), emptySet())?.toSet() ?: emptySet()

    /**
     * The ids of [t] for [a] that Proton no longer lists while the deletion rules keep their rows on this phone: the
     * question waits for them ([pendingIds]), the user kept them ([keptIds]), or their confirmed removal is not carried out
     * yet ([confirmedIds]). For the calendar's upload (2.2.10, review findings RV-CAL-GONE-EDIT and RV-1 of the round-2
     * merge): an edit of such an event that Proton answers not found is skipped with no strike
     * (CalendarSyncAdapter.skipEditOfDeletedEvent), and its rows keep no full re-sync record open
     * (calendar.FullResyncCalendar.uploadTook).
     */
    fun unappliedIds(c: Context, t: String, a: String): Set<String> = unappliedIds(prefs(c), t, a)

    internal fun unappliedIds(p: SharedPreferences, t: String, a: String): Set<String> =
        pendingIds(p, t, a) + keptIds(p, t, a) + confirmedIds(p, t, a)

    fun pendingCount(c: Context, t: String, a: String): Int = pendingCount(prefs(c), t, a)

    /**
     * How many deletions of [t] wait to be settled for [a]: the question's held ids ([pendingCount]) and, since 2.2.10,
     * the confirmed ones whose removal is not given up yet (never tried, or failed fewer than three times; for the
     * calendar EventRemovalFailures counts them, anything else counts every confirmed one). While any waits, no calendar
     * takes its unchanged-skip (CalendarSyncAdapter.syncCalendarEvents), so each checks its events against Proton's list
     * before the confirmed ones are removed; one given up no longer holds the skip back, and is still tried at every sync.
     */
    fun unsettledCount(c: Context, t: String, a: String): Int = unsettledCount(prefs(c), t, a)

    internal fun unsettledCount(p: SharedPreferences, t: String, a: String): Int {
        val confirmed = confirmedIds(p, t, a)
        val active = if (t != TYPE_CALENDAR || confirmed.isEmpty()) confirmed.size
        else me.proton.sync.calendar.EventRemovalFailures.notGivenUp(p, a, confirmed).size
        return pendingCount(p, t, a) + active
    }

    internal fun pendingCount(p: SharedPreferences, t: String, a: String): Int = p.getInt(countKey(t, a), 0)

    /**
     * Thread-safe: union [ids] into the held-pending set (calendars hold concurrently). Never an id already answered
     * (2.2.10): one confirmed or kept while a pass that read the question before the answer ran is not held again.
     */
    fun addPending(c: Context, t: String, a: String, ids: Set<String>) = addPending(prefs(c), t, a, ids)

    internal fun addPending(p: SharedPreferences, t: String, a: String, ids: Set<String>) = synchronized(lock) {
        val fresh = ids - confirmedIds(p, t, a) - keptIds(p, t, a)
        if (fresh.isEmpty()) return
        val cur = pendingIds(p, t, a) + fresh
        p.edit().putStringSet(pendingKey(t, a), cur).putInt(countKey(t, a), cur.size).apply()
    }

    /**
     * The prompt for [t] of [a] as the question is stored now: posted with the count of the held ids while any waits, else
     * taken down (2.2.10, related to B-020). Every pass that holds ([addPending]) posts through this: [addPending] holds
     * no id answered meanwhile, so a pass that posted the count it had planned with brought the prompt back after an
     * answer given while it ran, with nothing behind it, and both its buttons were ignored ("nothing is waiting").
     * Returns the count posted, 0 when the prompt was taken down.
     */
    fun promptStoredQuestion(c: Context, t: String, a: String): Int {
        val n = pendingCount(c, t, a)
        if (n > 0) SyncNotificationHelper.showRemoteDeletionPrompt(c, a, t, n) else SyncNotificationHelper.cancelRemoteDeletionPrompt(c, a, t)
        return n
    }

    /**
     * User tapped "Delete from phone": the held ids are confirmed ([confirmedIds]) and the question is answered; the next
     * sync removes them, and those it cannot remove stay confirmed (2.2.10). Returns how many the answer covered.
     */
    fun approve(c: Context, t: String, a: String): Int = approve(prefs(c), t, a)

    internal fun approve(p: SharedPreferences, t: String, a: String): Int = synchronized(lock) { confirmPending(p, t, a) }

    /** The held ids made confirmed ones, and the question (with a flag from before 2.2.10) gone. Under the lock. */
    private fun confirmPending(p: SharedPreferences, t: String, a: String): Int {
        val pending = pendingIds(p, t, a)
        val e = p.edit()
        if (pending.isNotEmpty()) e.putStringSet(confirmedKey(t, a), confirmedIds(p, t, a) + pending)
        e.remove(pendingKey(t, a)).remove(countKey(t, a)).remove(approvedKey(t, a)).apply()
        return pending.size
    }

    /**
     * An answer "Delete from phone" given before 2.2.10, a flag over the held ids that the next sync cleared after its run
     * whatever happened: the held ids become confirmed ones, as an answer given now makes them. Called as a sync starts
     * to read the question; nothing is written when no such answer waits.
     */
    fun adoptLegacyApproval(c: Context, t: String, a: String) = adoptLegacyApproval(prefs(c), t, a)

    internal fun adoptLegacyApproval(p: SharedPreferences, t: String, a: String) = synchronized(lock) {
        if (p.getBoolean(approvedKey(t, a), false)) confirmPending(p, t, a)
    }

    /**
     * [approve] or [keep], only while the held ids are exactly [expected], the ones a question showed (B-107): a sync can
     * hold more between the question and the answer, and the answer must not reach those. False, and nothing written,
     * otherwise.
     */
    fun answerIfUnchanged(c: Context, t: String, a: String, expected: Set<String>, delete: Boolean): Boolean =
        answerIfUnchanged(prefs(c), t, a, expected, delete)

    internal fun answerIfUnchanged(p: SharedPreferences, t: String, a: String, expected: Set<String>, delete: Boolean): Boolean =
        synchronized(lock) {
            if (pendingIds(p, t, a) != expected || p.getBoolean(approvedKey(t, a), false)) return false
            if (delete) confirmPending(p, t, a) else keep(p, t, a)
            true
        }

    /**
     * The end of one removal pass (2.2.10): of the confirmed ids it read as it started ([seen]), only those whose removal
     * failed and is still to be tried ([stillPending]) stay confirmed; the others were removed or no longer need removing.
     * Written against what is stored now, so an id confirmed while the pass ran stays as it is.
     */
    fun settleConfirmed(c: Context, t: String, a: String, seen: Set<String>, stillPending: Set<String>) =
        settleConfirmed(prefs(c), t, a, seen, stillPending)

    internal fun settleConfirmed(p: SharedPreferences, t: String, a: String, seen: Set<String>, stillPending: Set<String>) =
        synchronized(lock) {
            if (seen.isEmpty()) return
            val cur = confirmedIds(p, t, a)
            val next = cur.filterTo(LinkedHashSet()) { it !in seen || it in stillPending }
            if (next.size == cur.size) return
            val e = p.edit()
            if (next.isEmpty()) e.remove(confirmedKey(t, a)) else e.putStringSet(confirmedKey(t, a), next)
            e.apply()
        }

    /** User tapped "Keep on phone": move pending ids into the kept set; stop deleting + prompting. */
    fun keep(c: Context, t: String, a: String) = keep(prefs(c), t, a)

    internal fun keep(p: SharedPreferences, t: String, a: String) = synchronized(lock) {
        val pending = p.getStringSet(pendingKey(t, a), emptySet()) ?: emptySet()
        val kept = (p.getStringSet(keptKey(t, a), emptySet())?.toMutableSet() ?: mutableSetOf())
        kept.addAll(pending)
        p.edit()
            .putStringSet(keptKey(t, a), kept)
            .remove(pendingKey(t, a)).remove(countKey(t, a)).remove(approvedKey(t, a))
            .apply()
    }

    /**
     * Whether [key] is one of the preferences holding [t]'s question and answers for [a] (the waiting ids, their count,
     * the Delete answer, the kept ids), for a screen that shows them (B-107). Exact keys only: "remote_del_pending_contacts_"
     * is also a prefix of the filter type's key.
     */
    fun isStateKey(key: String, t: String, a: String): Boolean =
        key == pendingKey(t, a) || key == countKey(t, a) || key == approvedKey(t, a) || key == keptKey(t, a)

    /**
     * "Ask again" (B-107): drop [ids] from the kept set, so the next evaluation of the rules asks about them once more.
     * Only those ids: a Keep given meanwhile stays. Returns how many of them were kept.
     */
    fun forgetKept(c: Context, t: String, a: String, ids: Set<String>): Int = forgetKept(prefs(c), t, a, ids)

    /** [forgetKept] on [p] itself, so the rule can be tested without a Context. */
    internal fun forgetKept(p: SharedPreferences, t: String, a: String, ids: Set<String>): Int = synchronized(lock) {
        val cur = p.getStringSet(keptKey(t, a), emptySet())?.toSet() ?: emptySet()
        val gone = cur.intersect(ids)
        if (gone.isEmpty()) return 0
        val remaining = cur - gone
        val e = p.edit()
        if (remaining.isEmpty()) e.remove(keptKey(t, a)) else e.putStringSet(keptKey(t, a), remaining)
        e.apply()
        gone.size
    }

    /**
     * No question is left to ask (or there's nothing to do): clear pending + approved. The removals "Delete from phone"
     * confirmed stay ([confirmedIds]): only their removal settles them ([settleConfirmed]).
     */
    fun clearPending(c: Context, t: String, a: String) = clearPending(prefs(c), t, a)

    internal fun clearPending(p: SharedPreferences, t: String, a: String) = synchronized(lock) {
        p.edit()
            .remove(pendingKey(t, a)).remove(countKey(t, a)).remove(approvedKey(t, a))
            .apply()
    }

    /**
     * The local rows this account's holds were about are gone, so the question is void: drop the held set and
     * take the prompt down. For every path that wipes local data behind the guard's back, which is sync being
     * switched off, a forced Remote-to-Local resync, a backup import, and the account being removed.
     *
     * The KEPT set is deliberately left alone. It records a decision the user made ("keep this on the phone"),
     * it holds no count and posts nothing, and since 2.2.8 a kept contact whose phone row went (a Remote-to-Local
     * resync, contacts switched off and on, a backup import) comes back (B-107): dropping it would throw the
     * decision away. Only the account's removal drops it ([forgetAllKept]).
     *
     * For the calendar, the bulk-deletion question about events deleted on the phone goes too, with the deletions
     * confirmed for Proton (BulkDeletionGuard.forget, B-020, 2.2.10): it is about the same event mappings, which these
     * paths wipe, and a confirmation kept since 2.2.10 must not reach the events the next download maps again under the
     * same Proton ids. And the collision prompts of its events, with the "Keep mine" answers not carried out yet
     * (EventConflictGuard.forgetAll; 2.2.10, with review finding R9CAL-REV-6), as the contacts' go
     * (contacts.ContactConflictPrompts.forgetRemovedCopies): the edits they ask about are gone with the rows. The next calendar
     * sync drops them too, but with calendar sync switched off none comes, and an answer to a prompt left up asked for a
     * calendar sync, which brought every removed event back.
     *
     * Since 2.2.10 the removals "Delete from phone" confirmed go as well ([confirmedIds]), for the same reason, and so do
     * the failures counted for removals the phone could not carry out, with their lasting notice (B-018: contacts and,
     * since 2.2.10, events; the filter removals' counts): they are about the rows these paths remove, and with the
     * calendar or contacts sync switched off no later sync would settle them, so the notice stayed up for good. For the
     * same reason the counts of the uploads Proton did not take go with their notices (2.2.10, review finding R2-CNP-4 of
     * the round-2 merge): the contact edits (contacts.ContactEditRefusals) and the deletions made on the phone that Proton
     * refused (contacts.ContactDeletionFailures, calendar.EventDeletionFailures), all of them about rows these paths
     * remove, and the event uploads (calendar.EventUploadRefusals) but those of the new events made on the phone, which
     * these paths spare: their counts stay, and the next upload names them again. And the two lasting notices about what
     * Proton has that the phone could not bring down (2.2.10, review finding RV-DOWNLOAD-NOTICE of the round-2 merge),
     * which no sync settled once its type was switched off either: the calendar's events the download gave up on
     * (calendar.EventDownloadFailures, B-017), whose counts stay (they name Proton's calendars and events, which the next
     * download tries again, and a calendar no longer synced loses its own), so the next calendar sync posts the notice
     * again only while it is still true; and the contacts too large for this phone (contacts.ContactDownloadHolds), whose
     * holds go, as a Remote to Local re-sync's do, so the next contacts sync tries each once more and names those still
     * too large.
     */
    fun forgetHolds(c: Context, t: String, a: String) {
        clearPending(c, t, a)
        prefs(c).edit().remove(confirmedKey(t, a)).apply()
        // The re-keyed marks name local mappings, which every path that calls this wipes.
        if (t == TYPE_CALENDAR) prefs(c).edit().remove(rekeyedKey(a)).apply()
        SyncNotificationHelper.cancelRemoteDeletionPrompt(c, a, t)
        if (t == TYPE_CALENDAR) {
            me.proton.sync.calendar.BulkDeletionGuard.forget(c, a)
            SyncNotificationHelper.cancelBulkDeletionPrompt(c, a)
            for (event in me.proton.sync.calendar.EventConflictGuard.forgetAll(c, a)) SyncNotificationHelper.cancelEventConflict(c, a, event)
        }
        forgetRemovalFailures(c, t, a)
    }

    /** The removal failures [forgetHolds] drops for [t], those of the uploads Proton did not take, and their lasting notices. */
    private fun forgetRemovalFailures(c: Context, t: String, a: String) {
        val p = prefs(c)
        when (t) {
            TYPE_CALENDAR -> {
                me.proton.sync.calendar.EventRemovalFailures.forgetAll(p, a)
                SyncNotificationHelper.cancelEventRemovalsFailed(c, a)
                me.proton.sync.calendar.EventDeletionFailures.forgetAll(p, a)
                SyncNotificationHelper.cancelEventDeletionsRefused(c, a)
                val uploads = me.proton.sync.calendar.EventUploadRefusals.strikesOf(p, a).keys
                me.proton.sync.calendar.EventUploadRefusals.keepOnPhone(p, a, eventRowsOnPhone(c, uploads))
                SyncNotificationHelper.cancelEventUploadsRefused(c, a)
                me.proton.sync.calendar.EventDownloadFailures.forgetNoticed(p, a)
                SyncNotificationHelper.cancelEventDownloadsFailed(c, a)
            }
            TYPE_CONTACTS -> {
                me.proton.sync.contacts.ContactRemovalFailures.forgetAll(p, a)
                SyncNotificationHelper.cancelContactRemovalsFailed(c, a)
                me.proton.sync.contacts.ContactDeletionFailures.forgetAll(p, a)
                SyncNotificationHelper.cancelContactDeletionsRefused(c, a)
                me.proton.sync.contacts.ContactEditRefusals.forgetAll(p, a)
                SyncNotificationHelper.cancelContactEditsRefused(c, a)
                me.proton.sync.contacts.ContactDownloadHolds.clear(p, a)
                SyncNotificationHelper.cancelContactsTooLarge(c, a)
                me.proton.sync.contacts.ContactReadFailures.forgetNoticed(p, a)
                SyncNotificationHelper.cancelContactsUnread(c, a)
            }
            TYPE_CONTACTS_FILTER -> me.proton.sync.contacts.filter.FilterRemovalFailures.forgetAll(p, a)
        }
    }

    /**
     * Of the event rows [ids], those still on the phone after a path took the account's calendar data off it
     * ([forgetRemovalFailures]): the new events made on the phone, which every such path spares. Null when they cannot be
     * read. No read for no ids (an account's removal has dropped its counts before it gets here).
     */
    private fun eventRowsOnPhone(c: Context, ids: Set<Long>): Set<Long>? {
        if (ids.isEmpty()) return emptySet()
        return try {
            val found = HashSet<Long>()
            for (chunk in ids.chunked(400)) {
                val cursor = c.contentResolver.query(
                    android.provider.CalendarContract.Events.CONTENT_URI,
                    arrayOf(android.provider.CalendarContract.Events._ID),
                    "${android.provider.CalendarContract.Events._ID} IN (${chunk.joinToString(",") { "?" }})",
                    chunk.map { it.toString() }.toTypedArray(),
                    null
                ) ?: return null
                cursor.use { while (it.moveToNext()) found.add(it.getLong(0)) }
            }
            found
        } catch (e: Exception) {
            SyncLog.w("RemoteDeletion", "Could not read which events are still on the phone (${e.javaClass.simpleName}); every upload count goes")
            null
        }
    }

    /**
     * Event ids moved onto another calendar by a re-key: a calendar deleted on Proton and one created or subscribed
     * again under the same name, a read-only feed's too (every re-key is marked). They may be the user's own events,
     * gone from Proton, so they always reach the question, also when the new calendar is a subscribed feed with a copy
     * of the same content; the external replacement never takes them (`planServerDeletions` in the calendar package).
     * Kept until their mappings are gone ([keepOnlyRekeyed]).
     */
    fun rekeyedIds(c: Context, a: String): Set<String> = rekeyedIds(prefs(c), a)

    internal fun rekeyedIds(p: SharedPreferences, a: String): Set<String> =
        p.getStringSet(rekeyedKey(a), emptySet())?.toSet() ?: emptySet()

    /**
     * Record [ids] as re-keyed (see [rekeyedIds]). Written through (commit) before the caller moves the mappings in
     * Room: with apply() a crash right after the move could lose the marks, and the next sync would replace the moved
     * events like a feed's without asking.
     */
    fun markRekeyed(c: Context, a: String, ids: Set<String>) = markRekeyed(prefs(c), a, ids)

    internal fun markRekeyed(p: SharedPreferences, a: String, ids: Set<String>) {
        if (ids.isEmpty()) return
        synchronized(lock) { p.edit().putStringSet(rekeyedKey(a), rekeyedIds(p, a) + ids).commit() }
    }

    /** Keep only the re-keyed ids that still have a mapping with a row ([stillMapped]); the rest were dealt with. */
    fun keepOnlyRekeyed(c: Context, a: String, stillMapped: Set<String>) = keepOnlyRekeyed(prefs(c), a, stillMapped)

    internal fun keepOnlyRekeyed(p: SharedPreferences, a: String, stillMapped: Set<String>) = synchronized(lock) {
        val cur = rekeyedIds(p, a)
        if (cur.isEmpty()) return
        val remaining = cur.filter { it in stillMapped }.toSet()
        if (remaining.size == cur.size) return
        val e = p.edit()
        if (remaining.isEmpty()) e.remove(rekeyedKey(a)) else e.putStringSet(rekeyedKey(a), remaining)
        e.apply()
    }

    /** Every type, for a path that wipes an account wholesale. */
    fun forgetAllHolds(c: Context, a: String) {
        for (t in listOf(TYPE_CALENDAR, TYPE_CONTACTS, TYPE_CONTACTS_FILTER)) forgetHolds(c, t, a)
    }

    /**
     * The removed account's Keep answers of every type (B-107): since 2.2.8 a kept contact with no phone row is
     * downloaded whatever the rules say, so an account added again under the same name inherited them otherwise.
     */
    fun forgetAllKept(c: Context, a: String) = synchronized(lock) {
        val e = prefs(c).edit()
        for (t in listOf(TYPE_CALENDAR, TYPE_CONTACTS, TYPE_CONTACTS_FILTER)) e.remove(keptKey(t, a))
        e.apply()
    }

    /** Drop *pending* ids that are present again on the server (the item came back — don't delete it). */
    fun prunePending(c: Context, t: String, a: String, presentIds: Set<String>) =
        pruneSet(c, pendingKey(t, a), countKey(t, a), presentIds)

    /** Drop *kept* ids that are present again on the server (resume normal sync for them). */
    fun pruneKept(c: Context, t: String, a: String, presentIds: Set<String>) =
        pruneSet(c, keptKey(t, a), null, presentIds)

    /**
     * Drop confirmed ids that are present again on the server (2.2.10): the item came back, so the answer given about its
     * deletion no longer stands, and one deleted on Proton later is judged, and asked about, again.
     */
    fun pruneConfirmed(c: Context, t: String, a: String, presentIds: Set<String>) =
        pruneSet(c, confirmedKey(t, a), null, presentIds)

    /**
     * Drop held [ids] that were dealt with without the question: an external calendar's events that Proton re-imported
     * under new ids, whose old copies were removed from the phone at once (`replacedByNewCopies`). The approved flag goes
     * with the last held id, because it was given for those ids only and must not approve a later hold the user never saw.
     */
    fun forgetPending(c: Context, t: String, a: String, ids: Set<String>) = forgetPending(prefs(c), t, a, ids)

    /** [forgetPending] on [p] itself, so the rule can be tested without a Context. */
    internal fun forgetPending(p: SharedPreferences, t: String, a: String, ids: Set<String>) = synchronized(lock) {
        val cur = p.getStringSet(pendingKey(t, a), emptySet()) ?: return
        if (cur.none { it in ids }) return
        val remaining = cur.filter { it !in ids }.toSet()
        val e = p.edit()
        if (remaining.isEmpty()) {
            e.remove(pendingKey(t, a)).remove(countKey(t, a)).remove(approvedKey(t, a))
        } else {
            e.putStringSet(pendingKey(t, a), remaining).putInt(countKey(t, a), remaining.size)
        }
        e.apply()
    }

    private fun pruneSet(c: Context, setKey: String, countKey: String?, presentIds: Set<String>) =
        pruneSet(prefs(c), setKey, countKey, presentIds)

    private fun pruneSet(p: SharedPreferences, setKey: String, countKey: String?, presentIds: Set<String>) = synchronized(lock) {
        val cur = p.getStringSet(setKey, emptySet()) ?: return
        if (cur.isEmpty() || presentIds.isEmpty()) return
        val remaining = cur.filter { it !in presentIds }.toSet()
        if (remaining.size != cur.size) {
            val e = p.edit().putStringSet(setKey, remaining)
            if (countKey != null) e.putInt(countKey, remaining.size)
            e.apply()
        }
    }

    /** [pruneConfirmed] on [p] itself, so the rule can be tested without a Context. */
    internal fun pruneConfirmed(p: SharedPreferences, t: String, a: String, presentIds: Set<String>) =
        pruneSet(p, confirmedKey(t, a), null, presentIds)

    /** [prunePending] on [p] itself, for the tests. */
    internal fun prunePending(p: SharedPreferences, t: String, a: String, presentIds: Set<String>) =
        pruneSet(p, pendingKey(t, a), countKey(t, a), presentIds)

    /** [pruneKept] on [p] itself, for the tests. */
    internal fun pruneKept(p: SharedPreferences, t: String, a: String, presentIds: Set<String>) =
        pruneSet(p, keptKey(t, a), null, presentIds)
}
