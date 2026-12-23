package me.proton.sync.calendar

/**
 * The decisions an upload makes once the server has answered. Pure, so they can be tested
 * without a Context, a ContentProviderClient or android.util.Base64, none of which exist on the JVM.
 *
 * They were written as private methods inside CalendarSyncAdapter and could not be reached by a
 * test at all. They fail SILENTLY when they are wrong, which is the argument for pulling them out:
 * nothing crashes, nothing is logged by the code itself, and the damage only shows up later as an
 * edit that never went up or a server change that never came down. Whether the row's DIRTY flag may
 * go once it is settled is EventAsRead.changedSince's (2.2.10, round 11).
 */

/**
 * The server's own change time for the event an `events/sync` response just wrote (LastEditTime, else ModifyTime, as
 * CalendarEventDetail.changeTime reads a download), or null when the response carried neither.
 *
 * The download decides an event is unchanged with `mapping.lastModified >= event.changeTime`. A
 * download stamps that field with the server's value, so an upload must too. Stamping it with the
 * PHONE's clock compared two different clocks: a phone running ahead of Proton skipped every
 * server-side change to an event it had uploaded, silently, for as long as the skew lasted, because
 * the local stamp was already newer than anything the server would report. A phone running behind
 * merely re-applied its own upload once, which is why only one direction of this was ever noticed.
 *
 * Null leaves the mapping at the last time of Proton's it knew ([uploadStamp]), which costs the next sync one
 * more read of the event, so the shape of the response matters and is worth pinning down in tests. Through 2.2.9
 * null fell back to the phone's clock, which reinstated exactly that bug. Device-verified on 2026-09-21 that
 * Proton does send it: `Stamped the mapping with the server's LastEditTime (1789996039)`.
 *
 * Deliberately tolerant about the NUMBER: gson hands back a Double for a JSON number when the target
 * is `Any`, so reading it as Long only would have thrown away every real response.
 */
@Suppress("UNCHECKED_CAST")
internal fun serverLastEditTime(responseBody: Map<String, Any>?): Long? {
    val responses = responseBody?.get("Responses") as? List<Map<String, Any>> ?: return null
    val eventResp = responses.firstOrNull()?.get("Response") as? Map<String, Any> ?: return null
    val event = eventResp["Event"] as? Map<String, Any> ?: return null
    // The field the download stamps with (CalendarEventDetail.changeTime): LastEditTime, else ModifyTime (B-099).
    return ((event["LastEditTime"] as? Number)?.toLong()?.takeIf { it > 0 } ?: (event["ModifyTime"] as? Number)?.toLong())
        ?.takeIf { it > 0 }
}

/**
 * The stamp an upload leaves on its event's mapping (CalendarEventSyncEntity.lastModified): [answered], Proton's own change
 * time of the event from the answer ([serverLastEditTime]), else the last time of Proton's the mapping held ([recorded], null
 * for an event just created). Never the phone's clock (2.2.10, as a contact's record: contacts.ContactRecordTimes), which was
 * the fallback through 2.2.9: ahead of Proton's it hid every change made to the event on Proton within the lead. A time
 * before Proton's hides nothing: the next sync reads the event once more. Never the repair's mark either
 * (RepairHold.RESET_STAMP), which would hold the event's next edit back until a download had written it.
 */
internal fun uploadStamp(answered: Long?, recorded: Long?): Long =
    answered ?: (recorded ?: 0L).coerceAtLeast(RepairHold.RESET_STAMP + 1)

/** The ModifyTime of the event an events/sync response just wrote, for CalendarEventSyncEntity.cachedModifyTime; null if absent. */
@Suppress("UNCHECKED_CAST")
internal fun serverModifyTime(responseBody: Map<String, Any>?): Long? {
    val responses = responseBody?.get("Responses") as? List<Map<String, Any>> ?: return null
    val eventResp = responses.firstOrNull()?.get("Response") as? Map<String, Any> ?: return null
    val event = eventResp["Event"] as? Map<String, Any> ?: return null
    return (event["ModifyTime"] as? Number)?.toLong()?.takeIf { it > 0 }
}

/**
 * The time an invitation's answer goes up with, in seconds (the UpdateTime of PUT .../attendees/{id}; 2.2.10, round 11): now
 * by Proton's clock ([serverSeconds], the Date of its answer to the read of the event right before; the phone's, [phoneSeconds],
 * should it be missing), and in any case later than the answer Proton has of this guest ([stored], null or 0 for none).
 *
 * Proton stores what it is sent, and a copy of the event that is open elsewhere, a Proton web tab or the organiser's
 * calendar, keeps the answer it has unless another one's time is later (WebClients upsertCalendarEventStoreRecord: "if
 * (oldUpdateTime >= newUpdateTime) return oldAttendee"). Through round 10 the answer carried the phone's clock, as Proton's
 * own Android calendar's does: behind Proton's, a changed answer did not show there; ahead of it, the next answer given on
 * Proton web did not. Web itself sends its server time.
 */
internal fun answerTime(serverSeconds: Long?, phoneSeconds: Long, stored: Long?): Long =
    maxOf(serverSeconds ?: phoneSeconds, (stored ?: 0L) + 1)

/**
 * Whether an invitation's upload sends the phone's answer ([answer], Proton's Attendees[].Status) where Proton has [stored]
 * for this guest (null: not known; 2.2.10, round 11). An invitation goes up for any change of its row, a reminder's too, and
 * its answer went with each. An answer given on Proton web, or in a mail there, does not come down by itself (it moves no
 * LastEditTime), so the phone may still have the invitation unanswered: its "no answer yet" then took the answer back on
 * Proton. No calendar app offers that as an answer, so it is never sent; nor is the answer Proton has already, which would
 * only change its time. An answer that differs goes, as the phone cannot tell which of the two was given last.
 *
 * Unless it can (2.2.12): the phone's answer is the one both sides had at the last sync, and the change going up is another one
 * ([synced], PersonalBaseline.answerIsSynced). Then Proton's was given since, in Proton web say, and a reminder changed on the
 * phone told the organiser the older one again. Also where Proton has none any more: the organiser moved the meeting, or an answer to
 * the whole series in Proton web took back the one to this date.
 */
internal fun answerGoes(answer: Int, stored: Int?, synced: Boolean = false): Boolean =
    answer != PROTON_STATUS_NEEDS_ACTION && answer != stored && (!synced || stored == null)

/**
 * Whether an entry of the windowed fetch's MetaDataOnly listing says the event changed since its mapping was written
 * (B-099). A listing that carries LastEditTime compares it with the mapping's stamp, as the unchanged gate does. One
 * that carries ModifyTime alone (Proton's listings, measured 2026-12-07) compares it with the ModifyTime the mapping last
 * saw, and a mapping that has none yet counts as changed once: the event is fetched, the unchanged gate keeps it as it
 * is unless its LastEditTime moved, and records its ModifyTime. Neither time: changed. A guest's answer moves ModifyTime,
 * so it costs one fetch, never a collision: the gate goes by LastEditTime.
 */
internal fun listingSaysChanged(
    listedLastEditTime: Long,
    listedModifyTime: Long,
    mappingLastModified: Long,
    mappingModifyTime: Long?
): Boolean = when {
    listedLastEditTime > 0 -> mappingLastModified < listedLastEditTime
    listedModifyTime <= 0 -> true
    mappingModifyTime == null -> true
    else -> mappingModifyTime < listedModifyTime
}

