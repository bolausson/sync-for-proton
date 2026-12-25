package me.proton.sync.calendar

import me.proton.sync.db.entities.CalendarEventSyncEntity

/**
 * The event mappings a wipe of the phone's calendars left behind (2.3.2, found by the full review).
 *
 * A Remote to Local re-sync, a restore over an existing account and switching a sync off with "Remove" delete the mappings and
 * the rows while a sync may be running. That sync knows the mappings from before: it writes an event Proton changed into the row
 * that is gone, which the provider takes without an error, and the event's mapping back. The next download then found the event
 * unchanged and left it out, and the sync after that took it for one deleted on this phone and deleted it on Proton, below ten
 * events without a question. A wipe takes the calendars' mappings as well, and
 * a calendar without one has not been synced since, so nobody can have deleted an event of it here. A sync still preparing its
 * calendars can record one again meanwhile: while Remote to Local is open, every calendar is looked at.
 */
internal object WipedMappings {

    /** The Proton ids among [mapped], the event mappings of a calendar that has none itself, whose row is not among [rows]. */
    fun leftBehind(mapped: List<CalendarEventSyncEntity>, rows: Set<Long>): List<String> =
        mapped.filter { it.androidEventId != null && it.androidEventId !in rows }.map { it.protonEventId }
}
