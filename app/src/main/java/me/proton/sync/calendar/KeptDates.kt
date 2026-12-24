package me.proton.sync.calendar

import android.accounts.Account
import android.content.ContentProviderClient
import android.content.ContentUris
import android.content.ContentValues
import android.provider.CalendarContract
import me.proton.sync.SyncUtils

/**
 * The dates of a series somebody else organises that the user changed on this phone and that stay there alone (GuestExclusions.isOnlyOnPhone,
 * CalendarSyncAdapter.keepGuestsDate), and when they are outdated (2.2.13, B-137). Each row carries a mark, in the sync adapter's column a guest's
 * own exclusion is marked in too (GuestExclusions.MARK_COLUMN), which calendar apps cannot write.
 */
internal object KeptDates {

    const val MARK = "guest_date"

    fun isMark(value: String?): Boolean = value == MARK

    /**
     * The kept dates of [rows], one calendar's, that the organiser's changes have overtaken: the series is gone from the phone (and not among
     * [awaited], whose download is waited for; [series]: the calendar's events, by Proton id), it no longer has an occurrence at that time ([lost],
     * by the rule a guest's own deletions go by, SeriesInstants.occurs), or another row has that date by now, the organiser's own change or
     * deletion of it. Whatever else changed of the series is no reason: one that goes on longer took the user's "No" with it, found in review.
     * Never one edited since (dirty) or on Proton after all ([mapped]). Pure.
     */
    fun pick(rows: List<OrphanPlaceholders.Row>, series: Set<String>, awaited: Set<String>, mapped: Set<Long>, lost: Set<Long>): Set<Long> {
        val others = rows.filter { it.keptAs == null && !it.dirty && !it.originalSyncId.isNullOrEmpty() && it.originalInstance != null }
            .mapTo(HashSet()) { it.originalSyncId to it.originalInstance }
        return rows.filter { row ->
            val of = row.originalSyncId
            row.keptAs != null && !row.dirty && row.syncId.isNullOrEmpty() && row.id !in mapped && !of.isNullOrEmpty() && (
                (of !in series && of !in awaited) || row.id in lost || (of to row.originalInstance) in others
                )
        }.mapTo(LinkedHashSet()) { it.id }
    }

    /** Marks row [rowId], as the sync adapter of [account]. */
    fun mark(provider: ContentProviderClient, account: Account, rowId: Long) {
        val uri = SyncUtils.asCallerSyncAdapter(ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, rowId), account)
        provider.update(uri, ContentValues().apply { put(GuestExclusions.MARK_COLUMN, MARK) }, null, null)
    }

    /** Deletes kept row [rowId] while it is still one and has no unsent edit; whether it went. */
    fun delete(provider: ContentProviderClient, account: Account, rowId: Long): Boolean = provider.delete(
        SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account),
        "${CalendarContract.Events._ID} = ? AND ${CalendarContract.Events.DIRTY} = 0 AND ${CalendarContract.Events._SYNC_ID} IS NULL AND " +
            "${GuestExclusions.MARK_COLUMN} = ?",
        arrayOf(rowId.toString(), MARK)
    ) > 0
}
