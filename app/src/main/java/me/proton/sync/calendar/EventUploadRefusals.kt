package me.proton.sync.calendar

import android.content.SharedPreferences
import me.proton.sync.SyncPreferences
import me.proton.sync.api.ProtonApiError
import me.proton.sync.contacts.ContactDeletionFailures
import me.proton.sync.contacts.ContactUploadRefusals

/**
 * An event created or edited on this phone whose upload did not reach Proton for a reason of that event's own (2.2.10):
 * Proton refused it over HTTP (CalendarSyncAdapter.handleUpdateHttpFailure and the create's failed answer: any status that
 * is not about the connection or the session, [isRefusal], except the read-only calendar's 400 with Code 2011 or 2026,
 * whose upload is given up at once, retireRefusedUpload), Proton refused the read of the event an update is built on
 * (resolveUpdateBaseline), or the upload could not be prepared on the phone (the event's key packet would not open, its
 * content would not encrypt, or the upload threw for a reason that is not the network's, uploadModifiedRow), or it carries
 * occurrences deleted of a series whose newest version this phone cannot take (UpdateCache.NewerCopy.STUCK). Until 2.2.10
 * a refusal failed its sync at every sync for as long as it lasted, with no limit: deletions got strikes in 2.2.0, and an
 * operation Proton rejects inside a 200 stops at three, but not these. A content that would not encrypt cleared the dirty
 * flag instead, so the edit or the new event was never sent again, with a log line only.
 *
 * Each now gets the treatment of an event deleted on this phone whose deletion Proton refuses (EventDeletionFailures,
 * 2.2.0): the row keeps its dirty flag and goes up again at every sync, so the user's edit or new event stays on the phone
 * as it is and is never dropped, and a later change on Proton meets it as a collision, which asks the user, as for any
 * pending edit; each failure counts a strike per Android event id, and only the first [MAX_REPORTED_REFUSALS] fail their
 * run, with the reason recorded (for an answer of Proton its status, which picks the text shown). From the third on, a
 * lasting notice names the event instead ([refusedForGood], [notice]), with Proton's own error where it gave one
 * ([reasonsOf]). Unlike the operation Proton rejects inside a 200 (CalendarSyncAdapter.handleUploadOpRejection), whose
 * third rejection clears the dirty flag since 1.x, nothing is given up on the phone: an HTTP refusal can be about the
 * request rather than the event (an app's fault an update cures, a limit of the account), and kept pending, the edit goes
 * up by itself once Proton takes it. A failure about the connection or the session fails every run it comes in and
 * counts nothing, as before, and so does one of the device (an I/O error, a provider that died:
 * ContactUploadRefusals.isPassingThrow). An answer that the event does not exist ([isGone]) is no refusal for an event
 * Proton deleted that the deletion rules keep on this phone (the question about a large deletion, Keep on phone, a
 * confirmed removal not carried out yet): its edit is skipped with no strike, as an edit of a contact Proton deleted is
 * (CalendarSyncAdapter.skipEditOfDeletedEvent). A failure on the phone that it did not expect ([LocalFailures]) counts only when
 * it is the only upload of its run that failed so ([countsStrike], B-017's rule): one fault that breaks every upload fails
 * each run instead of giving every pending event up to the notice.
 *
 * The strikes are forgotten once the upload reaches Proton, or the upload is given up by the paths that give up
 * ([forget]), and pruned once the row is no longer an upload waiting ([retain]: not dirty any more, or deleted). A later
 * edit of an event refused for good goes up at the next sync like any; refused too, it keeps its place in the notice and
 * fails no sync, as a deletion refused for good does. The
 * uploads run in parallel, so the stored counts are read and written under this object's lock. The notice is posted once,
 * brought up to date while shown, and withdrawn once none is left, by the deletions' own rule
 * (ContactDeletionFailures.noticeOf); what it named is kept ([noticedIds]). Stored per account under event_upload_strikes_,
 * _reasons_ and _noticed_, by Android event id. Pure apart from the preferences, so it is tested without a device.
 */
internal object EventUploadRefusals {

    /** How many syncs one refused upload fails, at most: as many as a refused deletion. */
    const val MAX_REPORTED_REFUSALS = EventDeletionFailures.MAX_REPORTED_REFUSALS

    /**
     * Whether Proton's answer [httpCode] (with its Code [protonCode]) refuses the upload itself, rather than describing
     * the connection or the session (ContactUploadRefusals.isTransient: 401, 408, 429, 5xx and a human verification). The
     * read-only calendar's 400 with 2011 or 2026 is a refusal too, which the caller gives up before it gets here.
     */
    fun isRefusal(httpCode: Int, protonCode: Int?): Boolean = !ContactUploadRefusals.isTransient(httpCode, protonCode)

    /**
     * Whether Proton's answer to an upload of an edit says the event does not exist (2.2.10, review finding
     * RV-CAL-GONE-EDIT of the round-2 merge): the read an update is built on, or the update itself, answered HTTP 404, or
     * 422 with Code 2501, as a download's GET reads it (EventDownloadFailures.isGone); with no [httpCode], an operation
     * Proton rejected inside a 200 with Code 2501. [isRefusal] reads each as a refusal: CalendarSyncAdapter
     * .skipEditOfDeletedEvent asks this first, and skips the edit of an event the deletion rules keep on this phone
     * (RemoteDeletionGuard.unappliedIds) with no strike. Any other event answered so stays a refusal: one the deletion pass
     * never judged (outside the sync window) still reaches the lasting notice.
     */
    fun isGone(httpCode: Int?, protonCode: Int?): Boolean =
        if (httpCode == null) protonCode == EventDownloadFailures.CODE_DOES_NOT_EXIST else EventDownloadFailures.isGone(httpCode, protonCode)

    /**
     * The line the lasting notice gives an event Proton answered [httpCode] with its Code [protonCode] and its Error
     * [protonError]: Proton's own text where it gave one (cleaned, ProtonApiError.clean: one line, no markup), then the
     * status. For the notification only: never logged.
     */
    fun noticeReason(httpCode: Int, protonCode: Int?, protonError: String?): String {
        val detail = "HTTP $httpCode" + (protonCode?.let { ", Proton code $it" } ?: "")
        return ProtonApiError.clean(protonError)?.let { "$it ($detail)" } ?: detail
    }

    /** Whether a failure fails its run: [refusals], this one included ([recordRefusal]), is one of the first three. */
    fun failsRun(refusals: Int): Boolean = refusals in 1..MAX_REPORTED_REFUSALS

    /** One upload of a run that failed on this phone, with no answer of Proton's ([LocalFailures]). */
    class LocalFailure(val androidEventId: Long, val reason: String, val cause: Throwable?)

    /**
     * The uploads of one run that failed on this phone for a reason it did not expect (2.2.10, the review of the refused
     * uploads): an exception that is not the connection's or the device's (ContactUploadRefusals.isPassingThrow), a key
     * packet that does not open, content that does not encrypt. Collected while the uploads run in parallel, the first
     * failure of each row only, and counted once they are all done, by B-017's rule ([countsStrike]).
     */
    class LocalFailures {
        private val byRow = LinkedHashMap<Long, LocalFailure>()

        @Synchronized
        fun add(failure: LocalFailure) {
            byRow.putIfAbsent(failure.androidEventId, failure)
        }

        @Synchronized
        fun all(): List<LocalFailure> = byRow.values.toList()
    }

    /**
     * Whether this run's [failures] on the phone count a strike, as Proton refusing the upload would: only when one row
     * failed so (ContactUploadRefusals.countsLocalFailures, B-017's rule), whose upload would otherwise fail every sync for
     * ever. Two or more fail the run without a strike, every time: one fault that breaks every upload (an answer the app
     * can no longer read, a key ring that does not open) would otherwise give every pending event up to the lasting notice
     * after three runs, with every later sync reporting success.
     */
    fun countsStrike(failures: List<LocalFailure>): Boolean = ContactUploadRefusals.countsLocalFailures(failures.size)

    // ---- Stored per account (the key suffix keeps account renames working) ---------------------------------------

    /**
     * Count one more failure of the upload of [androidEventId] and keep [noticeReason] as the line its notice shows (the
     * latest one; null keeps none), and return how many it has met.
     */
    @Synchronized
    fun recordRefusal(prefs: SharedPreferences, accountName: String, androidEventId: Long, noticeReason: String?): Int {
        val strikesKey = SyncPreferences.eventUploadStrikesKey(accountName)
        val reasonsKey = SyncPreferences.eventUploadReasonsKey(accountName)
        val strikes = ContactUploadRefusals.parseStrikes(prefs.getString(strikesKey, null)).toMutableMap()
        val refusals = (strikes[androidEventId] ?: 0) + 1
        strikes[androidEventId] = refusals
        val reasons = ContactUploadRefusals.parseReasons(prefs.getStringSet(reasonsKey, null)).toMutableMap()
        if (noticeReason.isNullOrBlank()) reasons.remove(androidEventId) else reasons[androidEventId] = noticeReason
        val edit = prefs.edit().putString(strikesKey, ContactUploadRefusals.formatStrikes(strikes))
        if (reasons.isEmpty()) edit.remove(reasonsKey) else edit.putStringSet(reasonsKey, ContactUploadRefusals.formatReasons(reasons))
        edit.apply()
        return refusals
    }

    /** Forget the failures of the upload of [androidEventId]: it reached Proton, or it was given up. */
    @Synchronized
    fun forget(prefs: SharedPreferences, accountName: String, androidEventId: Long) {
        retain(prefs, accountName) { it != androidEventId }
    }

    /** Keep only the failures (and lines) of the uploads [keep] accepts; writes nothing when none goes. */
    @Synchronized
    fun retain(prefs: SharedPreferences, accountName: String, keep: (Long) -> Boolean) {
        val strikesKey = SyncPreferences.eventUploadStrikesKey(accountName)
        val reasonsKey = SyncPreferences.eventUploadReasonsKey(accountName)
        val strikes = ContactUploadRefusals.parseStrikes(prefs.getString(strikesKey, null))
        val reasons = ContactUploadRefusals.parseReasons(prefs.getStringSet(reasonsKey, null))
        val keptStrikes = strikes.filterKeys(keep)
        val keptReasons = reasons.filterKeys(keep)
        if (keptStrikes.size == strikes.size && keptReasons.size == reasons.size) return
        val edit = prefs.edit()
        if (keptStrikes.isEmpty()) edit.remove(strikesKey) else edit.putString(strikesKey, ContactUploadRefusals.formatStrikes(keptStrikes))
        if (keptReasons.isEmpty()) edit.remove(reasonsKey) else edit.putStringSet(reasonsKey, ContactUploadRefusals.formatReasons(keptReasons))
        edit.apply()
    }

    /** How many failures the upload of each row has met (the debug verb, the tests). */
    @Synchronized
    fun strikesOf(prefs: SharedPreferences, accountName: String): Map<Long, Int> =
        ContactUploadRefusals.parseStrikes(prefs.getString(SyncPreferences.eventUploadStrikesKey(accountName), null))

    /**
     * The rows still waiting to go up, of this upload's [rows]: the live ones (a deletion is EventDeletionFailures'), and
     * the parents of live exceptions, whose update carries a cancelled occurrence's EXDATE
     * (CalendarSyncAdapter.uploadCancelledOccurrenceParent) while the parent itself may be clean.
     */
    fun pendingOf(rows: List<DirtyRow>): Set<Long> {
        val pending = HashSet<Long>()
        for (row in rows) {
            if (row.deleted == 1) continue
            pending.add(row.androidEventId)
            row.originalId?.let { pending.add(it) }
        }
        return pending
    }

    // ---- The lasting notice (CalendarSyncAdapter.settleEventUploadRefusals) -------------------------------------

    /**
     * The Android event ids of the uploads that failed [MAX_REPORTED_REFUSALS] times or more: their failures fail no sync
     * any more, so the lasting notice names them, until each reaches Proton ([forget]) or is no longer pending ([retain]).
     */
    @Synchronized
    fun refusedForGood(prefs: SharedPreferences, accountName: String): Set<Long> =
        strikesOf(prefs, accountName).filterValues { it >= MAX_REPORTED_REFUSALS }.keys

    /** The line kept for each event ([recordRefusal]), for the notice only. */
    @Synchronized
    fun reasonsOf(prefs: SharedPreferences, accountName: String): Map<Long, String> =
        ContactUploadRefusals.parseReasons(prefs.getStringSet(SyncPreferences.eventUploadReasonsKey(accountName), null))

    /**
     * What becomes of the lasting notice at the end of an upload: the deletions' rule itself (ContactDeletionFailures
     * .noticeOf), with [noticed] the uploads it named when an upload last settled it ([noticedIds]) and [now] those that
     * failed for good at the end of this one. Posted when one joined, listing all of them; brought up to date when one
     * left while the notice is still up ([shown], asked only then); withdrawn once none is left; otherwise left as it is.
     */
    fun notice(noticed: Set<Long>, now: Set<Long>, shown: () -> Boolean): ContactDeletionFailures.Notice =
        ContactDeletionFailures.noticeOf(noticed, now, shown)

    /** The Android event ids the lasting notice named when an upload last settled it ([rememberNoticed]). */
    fun noticedIds(prefs: SharedPreferences, accountName: String): Set<Long> =
        prefs.getString(SyncPreferences.eventUploadNoticedKey(accountName), null).orEmpty()
            .split(',').mapNotNull { it.trim().toLongOrNull() }.toSet()

    /**
     * Keep [now] as what the notice names, after every upload's [notice], whatever it decided: an upload that left is no
     * longer named, and a notice the user dismissed is not brought back. Writes nothing when that is unchanged.
     */
    fun rememberNoticed(prefs: SharedPreferences, accountName: String, now: Set<Long>) {
        if (noticedIds(prefs, accountName) == now) return
        val key = SyncPreferences.eventUploadNoticedKey(accountName)
        if (now.isEmpty()) prefs.edit().remove(key).apply()
        else prefs.edit().putString(key, now.sorted().joinToString(",")).apply()
    }

    /**
     * Forget what the notice named, so the next upload posts it again: for an account rename, which takes the notice down
     * (its id is built from the account name) while the counts move to the new name (ProtonSyncApp).
     */
    fun forgetNoticed(prefs: SharedPreferences, accountName: String) {
        prefs.edit().remove(SyncPreferences.eventUploadNoticedKey(accountName)).apply()
    }

    /**
     * A path took [accountName]'s calendar data off the phone (RemoteDeletionGuard.forgetHolds: calendar sync switched off
     * with its events removed, a Remote to Local full re-sync, a backup restored over the account; 2.2.10, review finding
     * R2-CNP-4 of the round-2 merge): only the counts of the rows still on the phone ([onPhone]) stay, so a new event made on
     * the phone, which these paths spare, fails no more runs than before, and all go when that could not be read (null: such
     * an event then counts its three again). The Remote to Local re-sync asks before its rows go, so the counts of those
     * stay until the upload of its own sync, which follows at once, drops them as no longer waiting ([retain]). What the
     * notice named goes too, so the next upload posts it again for what is left; the caller takes it down. Kept, the counts
     * outlived the rows, and with calendar sync switched off no upload settled them: the notice named events no longer on
     * the phone and promised retries that never came.
     */
    @Synchronized
    fun keepOnPhone(prefs: SharedPreferences, accountName: String, onPhone: Set<Long>?) {
        retain(prefs, accountName) { onPhone != null && it in onPhone }
        forgetNoticed(prefs, accountName)
    }
}
