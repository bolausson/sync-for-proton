package me.proton.sync.calendar

/**
 * Whether Proton's typed event listing (GET calendar/v1/{id}/events with Start, End and Type, CalendarSyncAdapter's
 * windowed fetch) has another page after one that brought [received] events (2.2.10, found while checking B-013 on the
 * test phone).
 *
 * Proton filters each page after paging it, so a page can hold fewer events than the page size while more pages
 * follow: for a 90-day window of the test account the first page of part-day events held 97 of 100 with More: 1, and
 * 14 more pages followed. Its own web client pages by More alone (WebClients
 * applications/calendar/.../eventStore/getPaginatedEvents.ts). Until 2.2.10 the app stopped at the first page shorter
 * than the page size, so a large calendar on a Custom range never listed about half the events in its window, and
 * changes to them on Proton never reached the phone. Without a More field (Proton has always sent it) the page size
 * decides, as before. Pure, so it is tested without a device.
 */
internal object EventListPaging {

    /** Pages of one window and type after which the listing stops anyway, so a More that never ends cannot loop. */
    const val MAX_PAGES = 1000

    /** Whether to ask for the page after [page] (counted from 0), given Proton's [more] and the events [received]. */
    fun hasMore(more: Int?, pageSize: Int, received: Int, page: Int): Boolean {
        if (page + 1 >= MAX_PAGES) return false
        return if (more != null) more == 1 else received >= pageSize
    }

    /**
     * Whether to ask for another page of a calendar's event ids (events/ids, which has no More) after one of [received] ids, [fresh] of them
     * new. Proton's Android export and web's search index go on until a page brings nothing new. A short page ends it here, as it
     * always was the last, unless the calendar holds more events than the ids [soFar] ([total], Proton's own count, null or negative when not known): an
     * id left out would take its event off the phone (2.2.12, B-136).
     */
    fun moreIds(pageSize: Int, received: Int, fresh: Int, soFar: Int, total: Int?): Boolean = when {
        fresh == 0 -> false
        received >= pageSize -> true
        else -> total != null && soFar < total
    }
}
