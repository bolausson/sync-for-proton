package me.proton.sync.calendar

import me.proton.sync.SyncConstants

/**
 * The UID an event created on this phone goes up to Proton with (B-033, 2.2.10; the owner, 2026-12-18: "yes").
 *
 * Proton keeps at most [SyncConstants.MAX_UID_LENGTH] (191) characters of a UID, and its own clients cut a longer one to
 * its LAST 191 (WebClients packages/calendar/helper.ts getSupportedUID: `uid.substring(uidLength - 191, uidLength)`, which
 * the importer applies to every event and Proton Mail to every invitation it adds to a calendar). Through 2.2.9 this app
 * kept the FIRST 191 instead, so an event that reached Proton both from this phone and through an import or an invitation
 * of the original was stored under two UIDs, and could show twice. Only UIDs written by other Android apps are that long:
 * the app's own are 46 characters (`<UUID>@proton.me`).
 *
 * Only an event never uploaded before is cut this way. One already on Proton keeps the UID Proton stores for it: its
 * update sends the stored UID (the mapping's cached one, or the event's as Proton answers its read), in every part, the
 * guests' tokens and the update's emails included (CalendarSyncAdapter.attendeeIcsUnder: a row whose write-back after a
 * create by 2.2.9 failed still holds the long UID, which the new cut would make another), and its row holds that UID
 * already otherwise, written back after its create or written by its download, so no cut applies to it. A new occurrence
 * of a series on Proton takes the series' stored UID ([ofOccurrence]). Counted in UTF-16 units, as JavaScript's substring
 * counts them, so the cut is exactly Proton's. Pure, so it is tested without a device.
 */
internal object EventUid {

    /** [uid] as Proton's clients cut it: unchanged up to [SyncConstants.MAX_UID_LENGTH] characters, else its last ones. */
    fun supported(uid: String): String =
        if (uid.length > SyncConstants.MAX_UID_LENGTH) uid.takeLast(SyncConstants.MAX_UID_LENGTH) else uid

    /**
     * The UID a new occurrence goes up with: an occurrence shares its series' UID (RFC 5545), so the UID Proton stores for
     * the series ([seriesStoredUid], its mapping's) when the series is on Proton, else [rowUid], the series row's UID as
     * the upload read it (cut by [supported] when the series is new too, so the two go up under the same UID). Through
     * 2.2.9 the series row's UID alone decided, which is the stored one but for a row whose write-back after its create
     * failed: then an old upload's cut and this one could differ, and the occurrence would not join its series on Proton.
     */
    fun ofOccurrence(rowUid: String, seriesStoredUid: String?): String =
        seriesStoredUid?.takeIf { it.isNotBlank() } ?: rowUid
}
