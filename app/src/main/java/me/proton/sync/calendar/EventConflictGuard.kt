package me.proton.sync.calendar

import android.content.ContentProviderClient
import android.content.Context
import android.provider.CalendarContract
import androidx.preference.PreferenceManager
import me.proton.sync.SyncLog
import java.security.MessageDigest

/**
 * Collision handling for events changed on BOTH sides since the last sync.
 *
 * The problem this exists for: the download phase runs before the upload phase and
 * `CalendarMapper.buildEventValues` writes `Events.DIRTY = 0`, so when the server also changed an
 * event the user had edited locally, the local edit was overwritten and its dirty flag cleared
 * before it was ever sent. Silently, with no prompt and no log line.
 *
 * The design mirrors [me.proton.sync.RemoteDeletionGuard], which already handles the equivalent
 * "server deleted things, ask before applying" decision: the conflicting item is HELD, the rest of
 * the sync proceeds normally, and a notification lets the user choose. Sync is never blocked
 * globally. A sync adapter cannot wait on user input, and one unanswered prompt must not be able to
 * freeze every calendar on the account.
 *
 * ## Not every dirty event is a collision
 *
 * Android sets `Events.DIRTY = 1` on the parent row when a REMINDER or ATTENDEE child row changes,
 * not just when the event itself is edited. Since v1.6.25 reminders and colour are this member's
 * personal part and travel via `PUT .../events/{id}/personal`, which does not touch shared event
 * data at all, so "user added a reminder" and "server changed the title" are not in conflict: both
 * can be applied. Only a change to a SHARED field is a real collision.
 *
 * Telling those apart needs a baseline, which is what `shared_fingerprint` on the mapping row is.
 * Comparing the local row against the REMOTE one cannot do it: when the server changed the title,
 * local and remote differ whether or not the user touched it.
 *
 * An organiser's guest list is shared too, and the fingerprint leaves the attendee rows out (this
 * member's own answer lives there). Since 2.2.10 it has a baseline of its own, `guest_fingerprint`
 * (GuestBaseline): a guest added or removed on the phone makes a change that left the shared fields
 * alone a collision as well, where the download used to write Proton's guest list over it.
 */
object EventConflictGuard {

    private const val TAG = "ConflictGuard"
    private val lock = Any()

    /**
     * ASCII unit separator (0x1F), used to join fields before hashing. It cannot occur in calendar
     * text, so "ab" + "c" and "a" + "bc" can never collide into the same fingerprint. Built from
     * its code point rather than written as an escape so the source stays plain ASCII.
     */
    private val FIELD_SEPARATOR: Char = 31.toChar()

    private fun prefs(c: Context) = PreferenceManager.getDefaultSharedPreferences(c)
    private fun heldKey(accountName: String) = "conflict_held_$accountName"

    /**
     * The [held] events still on the phone ([mapped]) whose question is not [showing]: to be asked again. None where Android shows
     * none of the app's questions ([canShow] false), or their calendars would be read whole at every sync for nothing. Pure.
     */
    fun toAskAgain(held: Set<String>, mapped: Set<String>, canShow: Boolean, showing: (String) -> Boolean): Set<String> =
        if (!canShow) emptySet() else held.filterTo(HashSet()) { it in mapped && !showing(it) }

    /** Proton event ids currently awaiting a user decision on this account. */
    fun heldIds(c: Context, accountName: String): Set<String> =
        prefs(c).getStringSet(heldKey(accountName), emptySet()) ?: emptySet()

    fun isHeld(c: Context, accountName: String, protonEventId: String): Boolean =
        protonEventId in heldIds(c, accountName)

    fun hold(c: Context, accountName: String, protonEventId: String) = synchronized(lock) {
        val updated = heldIds(c, accountName).toMutableSet().apply { add(protonEventId) }
        prefs(c).edit().putStringSet(heldKey(accountName), updated).apply()
    }

    fun release(c: Context, accountName: String, protonEventId: String) = synchronized(lock) {
        val updated = heldIds(c, accountName).toMutableSet().apply { remove(protonEventId) }
        prefs(c).edit().putStringSet(heldKey(accountName), updated).apply()
    }

    private fun restoreKey(accountName: String) = "calendar_restore_answers_$accountName"

    /** The held events deleted on the phone that are to come back from Proton (CalendarSyncAdapter.restoreAnswered). */
    fun restoreIds(c: Context, accountName: String): Set<String> = prefs(c).getStringSet(restoreKey(accountName), null).orEmpty()

    /** "Use Proton's" about an event deleted on the phone: noted while it is still held, for the next sync; false once its deletion goes up. */
    fun chooseRestore(c: Context, accountName: String, protonEventId: String): Boolean = synchronized(lock) {
        if (!isHeld(c, accountName, protonEventId)) return@synchronized false
        prefs(c).edit().putStringSet(restoreKey(accountName), restoreIds(c, accountName) + protonEventId).commit()
    }

    /** Ends the hold of an event whose deletion goes up now, unless the user chose Proton's version of it ([chooseRestore]): then false. */
    fun releaseForDeletion(c: Context, accountName: String, protonEventId: String): Boolean = synchronized(lock) {
        if (protonEventId in restoreIds(c, accountName)) return@synchronized false
        release(c, accountName, protonEventId)
        true
    }

    /** The event is coming back, or is no longer deleted: the answer and the hold end. */
    fun restored(c: Context, accountName: String, protonEventId: String) = synchronized(lock) {
        prefs(c).edit().putStringSet(restoreKey(accountName), (restoreIds(c, accountName) - protonEventId).ifEmpty { null }).apply()
        release(c, accountName, protonEventId)
    }

    private fun comingBackKey(accountName: String) = "calendar_coming_back_$accountName"

    /** The events of [restoreIds] taken off the phone and not downloaded again yet, each with its calendar's Proton id. */
    fun comingBack(c: Context, accountName: String): Map<String, String> =
        prefs(c).getStringSet(comingBackKey(accountName), null).orEmpty().associate { it.substringBefore(' ') to it.substringAfter(' ') }

    fun comingBack(c: Context, accountName: String, protonEventId: String, calendarId: String): Boolean = synchronized(lock) {
        prefs(c).edit().putStringSet(comingBackKey(accountName), prefs(c).getStringSet(comingBackKey(accountName), null).orEmpty() + "$protonEventId $calendarId").commit()
    }

    fun isBack(c: Context, accountName: String, protonEventId: String) = synchronized(lock) {
        val left = prefs(c).getStringSet(comingBackKey(accountName), null).orEmpty().filterTo(HashSet()) { it.substringBefore(' ') != protonEventId }
        prefs(c).edit().putStringSet(comingBackKey(accountName), left.ifEmpty { null }).apply()
    }

    /** The calendars whose questions were answered with Proton's version since a run looked last, by account; kept in this process alone. */
    private val answered = HashMap<String, MutableSet<String>>()

    fun noteAnswered(accountName: String, calendarId: String) { synchronized(lock) { answered.getOrPut(accountName) { HashSet() }.add(calendarId) } }

    fun takeAnswered(accountName: String): Set<String> = synchronized(lock) { answered.remove(accountName).orEmpty() }

    private fun localWinsKey(accountName: String) = "conflict_local_wins_$accountName"

    /**
     * Events the user resolved with "Keep mine" and whose local version has not been uploaded yet.
     *
     * Releasing the hold is NOT enough on its own. The download phase runs before the upload phase,
     * so the next sync would re-run the collision check, find the same disagreement, and re-hold the
     * event before the upload ever got a turn: "Keep mine" could never win, on any calendar. This
     * set tells the download to leave the event alone until the upload has pushed it, at which point
     * [clearLocalWins] retires the marker and normal two-way syncing resumes.
     *
     * The answer is about that one edit, so the marker goes with it however it ends (2.2.10, review finding R9CAL-REV-6):
     * taken by Proton, given up or refused for good (CalendarSyncAdapter.retireKeepMine), or gone some other way, which the
     * sweep at the start of every sync finds (CalendarSyncAdapter.sweepSettledKeepMine). Until then only an upload Proton took
     * retired it: one Proton rejected three times left it behind, and the next collision of that event, weeks later, was
     * decided for the phone's version without a question.
     */
    fun isLocalWins(c: Context, accountName: String, protonEventId: String): Boolean =
        protonEventId in (prefs(c).getStringSet(localWinsKey(accountName), emptySet()) ?: emptySet())

    fun markLocalWins(c: Context, accountName: String, protonEventId: String) = synchronized(lock) {
        val current = prefs(c).getStringSet(localWinsKey(accountName), emptySet()) ?: emptySet()
        prefs(c).edit().putStringSet(localWinsKey(accountName), current + protonEventId).apply()
    }

    fun clearLocalWins(c: Context, accountName: String, protonEventId: String) = clearLocalWins(c, accountName, setOf(protonEventId))

    /** The "Keep mine" markers of [protonEventIds] retired; nothing is written when none of them has one. */
    fun clearLocalWins(c: Context, accountName: String, protonEventIds: Set<String>) = synchronized(lock) {
        val current = prefs(c).getStringSet(localWinsKey(accountName), emptySet()) ?: emptySet()
        val left = current - protonEventIds
        if (left.size != current.size) prefs(c).edit().putStringSet(localWinsKey(accountName), left).apply()
    }

    /**
     * Of the events with a "Keep mine" marker ([marked]), those whose marker is for nothing any more: no local row of
     * theirs has an unsent edit. [rowOf] is the row each one's mapping names, [unsent] which of those rows are live and
     * dirty. An event without a mapping has no row the marker could protect. Pure.
     */
    fun settledLocalWins(marked: Set<String>, rowOf: Map<String, Long>, unsent: Set<Long>): Set<String> =
        marked.filterTo(HashSet()) { id -> rowOf[id]?.let { it in unsent } != true }

    /**
     * What "Keep Proton's" writes into the row of event [protonEventId], by column, in one update (EventConflictReceiver): its
     * DIRTY flag cleared, and where the row holds no Proton id ([syncId], its _SYNC_ID as read; a blank one counts as none) and
     * is the one the event's mapping names ([mapped]) that id again (2.2.10, review finding R13-UI-1). The upload takes the id off an edited occurrence cancelled on the phone before
     * its series' update goes, and an upload that did not finish leaves it off (CancelledSingleEdits). With the flag alone
     * cleared the row was clean, cancelled and without an id, one of the download's placeholders by every test: the series' next
     * download deleted it, and the deletion pass then deleted on Proton the version the user had just chosen to keep. A row
     * that holds an id keeps the one it has.
     *
     * A row cancelled on the phone ([status], its STATUS as read) is confirmed again: that deletion is what the user dropped.
     * The download that follows writes Proton's STATUS over it, but a copy without one, as this app's own edits of single
     * occurrences are, left the row cancelled: hidden on this phone, and there for everybody else. Pure.
     */
    fun droppedEdit(syncId: String?, status: String?, protonEventId: String, mapped: Boolean): Map<String, Any?> = buildMap {
        put(CalendarContract.Events.DIRTY, 0)
        if (!mapped) return@buildMap
        if (syncId.isNullOrBlank()) put(CalendarContract.Events._SYNC_ID, protonEventId)
        if (status == CalendarContract.Events.STATUS_CANCELED.toString()) put(CalendarContract.Events.STATUS, CalendarContract.Events.STATUS_CONFIRMED)
    }

    /**
     * Forget everything this account was waiting on, and return the ids so their prompts can be
     * taken down.
     *
     * For an account that is being removed. The preference keys are account-scoped, so re-adding the
     * same address later inherited the old holds: events blocked from syncing in either direction by
     * a question asked of a previous installation of that account, about local rows that no longer
     * exist. Nothing on the phone or on Proton is touched.
     */
    fun forgetAll(c: Context, accountName: String): Set<String> = synchronized(lock) {
        val held = heldIds(c, accountName)
        prefs(c).edit().remove(heldKey(accountName)).remove(localWinsKey(accountName)).remove(restoreKey(accountName)).remove(comingBackKey(accountName)).apply()
        held
    }

    /**
     * Drop holds for events that no longer exist, so a deleted event cannot leave a permanent
     * pending decision behind, and return the ids dropped so the caller can take their
     * notifications down.
     */
    fun prune(c: Context, accountName: String, presentIds: Set<String>): Set<String> = synchronized(lock) {
        val current = heldIds(c, accountName)
        val kept = current.intersect(presentIds)
        if (kept.size == current.size) return@synchronized emptySet()
        val dropped = current - kept
        val localWins = prefs(c).getStringSet(localWinsKey(accountName), emptySet()) ?: emptySet()
        prefs(c).edit()
            .putStringSet(heldKey(accountName), kept)
            // The same event's "Keep mine" marker goes with it: nothing of that event can be uploaded any more, so it
            // would suppress the download's check if the id were ever seen again.
            .putStringSet(localWinsKey(accountName), localWins - dropped)
            .putStringSet(restoreKey(accountName), (restoreIds(c, accountName) - dropped).ifEmpty { null })
            .apply()
        dropped
    }

    /**
     * Fingerprint of the SHARED fields of a local event row: everything that belongs to the event
     * itself rather than to this member.
     *
     * Deliberately EXCLUDES `EVENT_COLOR` (per-member), reminders and attendees (child rows, and
     * reminders are per-member too), and `DIRTY`/`_SYNC_ID` (bookkeeping). Including any of those
     * would make a personal-part edit look like a collision, which is the exact false positive this
     * whole mechanism exists to avoid.
     *
     * Returns null when the row cannot be read, which callers must treat as "unknown".
     */
    fun fingerprintLocalRow(provider: ContentProviderClient, androidEventId: Long): String? =
        readSharedValues(provider, androidEventId)?.let { fingerprintOf(it) }

    /**
     * The row's [SHARED_COLUMNS] values as a cursor's getString returns them, or null when the row cannot be
     * read. One read serves both the fingerprint and the record of the time columns (UploadTimes.SyncedTimes).
     */
    fun readSharedValues(provider: ContentProviderClient, androidEventId: Long): List<String?>? {
        return try {
            provider.query(
                CalendarContract.Events.CONTENT_URI,
                SHARED_COLUMNS,
                "${CalendarContract.Events._ID} = ?",
                arrayOf(androidEventId.toString()),
                null
            )?.use { c ->
                if (!c.moveToFirst()) return null
                List(c.columnCount) { i -> if (c.isNull(i)) null else c.getString(i) }
            }
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not fingerprint event $androidEventId: ${e.message}")
            null
        }
    }

    /**
     * The shared columns the fingerprint covers, in its order. The re-time pass reads these same columns so
     * it can compute a row's fingerprint, and the corrected one, without a second read.
     */
    val SHARED_COLUMNS: Array<String> = arrayOf(
        CalendarContract.Events.TITLE,
        CalendarContract.Events.DESCRIPTION,
        CalendarContract.Events.EVENT_LOCATION,
        CalendarContract.Events.DTSTART,
        CalendarContract.Events.DTEND,
        CalendarContract.Events.DURATION,
        CalendarContract.Events.ALL_DAY,
        CalendarContract.Events.RRULE,
        CalendarContract.Events.RDATE,
        CalendarContract.Events.EXDATE,
        CalendarContract.Events.EVENT_TIMEZONE,
        CalendarContract.Events.STATUS,
        CalendarContract.Events.AVAILABILITY
    )

    /** Indexes into [SHARED_COLUMNS] the re-time pass and the upload's time record read (pinned by a test). */
    const val COLUMN_DTSTART = 3
    const val COLUMN_DTEND = 4
    const val COLUMN_DURATION = 5
    const val COLUMN_ALL_DAY = 6
    const val COLUMN_RRULE = 7
    const val COLUMN_RDATE = 8
    const val COLUMN_EXDATE = 9
    const val COLUMN_EVENT_TIMEZONE = 10

    /**
     * The fingerprint of [SHARED_COLUMNS] values as a cursor's getString returns them (null for SQL NULL).
     * Pure: [fingerprintLocalRow] is this applied to one row read.
     */
    fun fingerprintOf(values: List<String?>): String {
        val parts = StringBuilder()
        for (value in values) {
            // Normalise null and empty to the same token: a provider that stores "" where
            // another stores NULL must not read as a user edit.
            val raw = value ?: ""
            // ASCII unit separator, which cannot occur in calendar text, so "ab" + "c"
            // and "a" + "bc" can never collide into the same fingerprint.
            parts.append(raw.trim()).append(FIELD_SEPARATOR)
        }
        return sha256(parts.toString())
    }

    /**
     * Proton event ids whose local version the user chose to keep ("Keep mine") and that have not been
     * uploaded yet. The re-time pass leaves them alone like held ones.
     */
    fun localWinsIds(c: Context, accountName: String): Set<String> =
        prefs(c).getStringSet(localWinsKey(accountName), emptySet()) ?: emptySet()

    /**
     * Decide what to do with an event that is locally dirty and newer on the server.
     *
     * @param baseline the fingerprint stored at the last successful sync, or null if none
     * @param current  the fingerprint of the local row right now
     */
    fun classify(baseline: String?, current: String?): Resolution = when {
        // Cannot tell: assume the worst and ask, rather than overwrite something irreplaceable.
        // Only reachable for events whose mapping predates the shared_fingerprint column and that
        // have not been written since, so this fades out on its own.
        baseline == null || current == null -> Resolution.CONFLICT
        // Shared fields untouched locally: the dirty flag came from a reminder or colour change,
        // which is this member's personal part and does not collide with anything the server did.
        baseline == current -> Resolution.PERSONAL_ONLY
        else -> Resolution.CONFLICT
    }

    enum class Resolution {
        /**
         * Apply the server's version, keep DIRTY set so the personal part still uploads. Since 2.2.10 the personal part
         * itself stays too: the reminder rows, the colour and this account's own answer are left as the phone has them
         * (PendingPersonalPart, B-113). Before, they were replaced with Proton's and the upload sent those back.
         */
        PERSONAL_ONLY,

        /** Hold the event, write nothing, ask the user. */
        CONFLICT
    }

    private fun sha256(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }
}
