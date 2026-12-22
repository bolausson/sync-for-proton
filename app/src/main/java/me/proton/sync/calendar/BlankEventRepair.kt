package me.proton.sync.calendar

import android.content.ContentProviderClient
import android.provider.CalendarContract
import me.proton.sync.SyncLog

/**
 * The one-time repair of events a missing key left blank (2.2.9): CalendarSyncAdapter.runBlankEventRepair, once per account.
 *
 * Until 2.2.9 an event whose encrypted parts did not decrypt was written without its title, description, location and
 * guests (or as "[Encrypted Event]" when nothing decrypted), recorded as synced and never downloaded again: its stored
 * modify time kept every later sync, a manual one included, from looking at it. Proton's post-quantum opt-in did that to
 * every new or changed event of a phone signed in before it, from the app's next restart on (tested 2026-12-18). Signing in
 * again did not repair them. The repair finds the clean rows of the account's synced events that have no title or the
 * placeholder, sets their stored modify time to 0 and clears their calendars' cursors, so the next download re-applies
 * them from Proton through the normal path. An event that is untitled on Proton too is applied once more, which changes
 * nothing. The stored modify time of the listing is cleared too, so a calendar whose range takes the windowed listing
 * (it decides by that time) downloads them as well.
 *
 * A row with an unsent edit is taken too. Under 2.2.8 its upload was refused while the calendar's keys did not open, so it
 * waited, blank, and with the keys back it would go up and replace Proton's title, description and location. The download
 * runs before the upload, and a server copy newer than a dirty row goes to the collision guard (EventConflictGuard):
 * a reminder or colour edit keeps its dirty flag over Proton's titled copy, any other edit is held and the user is asked,
 * and a held row is never uploaded. Since 2.2.10 such a row's upload also waits until a download has re-applied it, and
 * the download fetches it by id when its own fetch missed it, on every sync (RepairHold, B-113): before, a row outside a
 * custom range, or one whose request failed, went up blank or stale all the same. A reminder or colour edit, or an
 * answer to an invitation, is kept itself then, not only its dirty flag (PendingPersonalPart); a row Proton has not
 * changed since the phone's copy goes up as it is instead of behind a prompt (RepairHold.unchangedOnProton); and a new
 * occurrence a calendar app made from a blank or stale series takes the series' restored fields (RepairHold.copiedFields).
 *
 * The provider is only read here; the adapter writes the app's own database. Non-suspend, for the ART limits.
 */
internal object BlankEventRepair {
    private const val TAG = "CalendarSync"
    private const val CHUNK = 400

    /** The title CalendarDecryptor gives an event none of whose parts decrypted. */
    const val PLACEHOLDER_TITLE = "[Encrypted Event]"

    /** One row of the phone's calendar as the repair reads it. */
    class Row(val title: String?, val dirty: Boolean, val deleted: Boolean)

    /** Whether a synced row is one a missing key left blank: not deleted, and no title or the placeholder. */
    fun isBlank(row: Row): Boolean =
        !row.deleted && (row.title.isNullOrBlank() || row.title.trim() == PLACEHOLDER_TITLE)

    /**
     * Whether the repair downloads [row] again: on an account with a post-quantum user key ([postQuantum]) every row not
     * being deleted, elsewhere only the blank ones ([isBlank]). On such an account 2.2.8 also left rows stale: an update
     * whose encrypted part did not decrypt kept the row's old title, description and location (the mapper writes those
     * only when present) while its modify time moved on, so a title test misses them.
     */
    fun takes(row: Row, postQuantum: Boolean): Boolean = if (postQuantum) !row.deleted else isBlank(row)

    /** The rows of [ids] by id, or null when the provider could not be read (the repair is then tried at the next sync). */
    fun readRows(provider: ContentProviderClient, ids: List<Long>): Map<Long, Row>? {
        val projection = arrayOf(
            CalendarContract.Events._ID,
            CalendarContract.Events.TITLE,
            CalendarContract.Events.DIRTY,
            CalendarContract.Events.DELETED
        )
        val out = HashMap<Long, Row>()
        for (chunk in ids.distinct().chunked(CHUNK)) {
            val selection = "${CalendarContract.Events._ID} IN (${chunk.joinToString(",") { "?" }})"
            val cursor = try {
                provider.query(CalendarContract.Events.CONTENT_URI, projection, selection, chunk.map { it.toString() }.toTypedArray(), null)
            } catch (e: Exception) {
                SyncLog.w(TAG, "Blank-event repair: could not read events: ${e.message}")
                null
            } ?: return null
            cursor.use { c ->
                while (c.moveToNext()) {
                    out[c.getLong(0)] = Row(
                        title = if (c.isNull(1)) null else c.getString(1),
                        dirty = !c.isNull(2) && c.getInt(2) != 0,
                        deleted = !c.isNull(3) && c.getInt(3) != 0
                    )
                }
            }
        }
        return out
    }
}
