package me.proton.sync.calendar

import android.accounts.Account
import android.content.ContentUris
import android.content.Context
import android.provider.CalendarContract
import androidx.preference.PreferenceManager
import dagger.hilt.android.EntryPointAccessors
import me.proton.sync.SyncLog
import me.proton.sync.SyncPreferences
import me.proton.sync.backup.BackupDependenciesEntryPoint
import me.proton.sync.db.daos.CalendarEventSyncDao
import me.proton.sync.db.daos.CalendarSyncDao

/**
 * Debug builds only: the device checks of what an upload sends (2.2.10), behind SyncSettingsActivity.handleDebugCommand
 * and tools/debug/sync-debug.sh. Never titles, descriptions, addresses or the values Proton's parts hold: ids, states,
 * counts and property names.
 *
 *  - [show] (event-cache, read-only, no network): one synced event's mapping as the upload reads it: whether the repair's
 *    reset waits for a download (RepairHold, B-113), and which of Proton's properties its next update carries over
 *    (EventCarryOver, B-011), by name; whether its RECURRENCE-ID and its shared baseline are recorded (each "recorded" or
 *    "none", never the values; [legacyFixture] clears them); whether the guest baseline is recorded and the phone's
 *    guests still match it (GuestBaseline), the mark of reminders cleared on the phone (ClearedReminders, B-035), the
 *    row's reminder count, and whether this member's reminders and colour as last synced are recorded and still the
 *    phone's (PersonalBaseline), and how many of its updates went to Proton without an answer (SentUpdate).
 *    With "proton" (event_cache_proton) it also reads the event from Proton once and names Proton's own reminder state
 *    for it: none of its own (null, the calendar's defaults), an empty list, or how many; whether it has a colour of its
 *    own and whether it is the phone's; whether its ModifyTime moved since the mapping last saw it; and whether its copy is
 *    one of those updates without an answer.
 *  - [repairFixture] (repair-fixture): one synced event reset as the one-time repair resets it (BlankEventRepair), its
 *    calendar's cursor too, without touching the row: the next sync downloads it again, and an edit of it waits for that.
 *  - [settingsFixture] (settings-fixture): the account's next calendar syncs take every calendar's settings read as failed
 *    (DefaultReminders, B-012): new and changed events wait in both directions; or ask Proton again.
 */
internal object EventCacheDebug {
    private const val TAG = "DebugCommand"

    suspend fun show(context: Context, account: Account, dao: CalendarEventSyncDao, eventId: Long, command: String = "event_cache") {
        val mapping = dao.getByAndroidId(account.name, eventId)
        if (mapping == null) {
            SyncLog.w(TAG, "$command: row $eventId has no mapping on '${account.name}' (never synced, or not this account's)")
            return
        }
        val dirty = rowFlag(context, eventId, CalendarContract.Events.DIRTY)
        val carry = EventCarryOver.of(mapping)
        val waits = RepairHold.waitsForDownload(mapping.lastModified, keepMine = false, answerOnly = mapping.cachedIsOrganizer == 0)
        val deps = EntryPointAccessors.fromApplication(context.applicationContext, BackupDependenciesEntryPoint::class.java)
        SyncLog.i(
            TAG,
            "$command: row $eventId = event ${mapping.protonEventId.take(12)} in calendar ${mapping.protonCalendarId.take(8)}: " +
                "dirty=${dirty ?: "?"} lastModified=${mapping.lastModified}" +
                (if (waits) " (reset by the repair: an edit waits for its download)" else "") +
                " listingTime=${if (mapping.cachedModifyTime == null) "none" else "known"}" +
                " organiser=${mapping.cachedIsOrganizer ?: "?"} keyPacket=${if (mapping.cachedSharedKeyPacket == null) "none" else "cached"}" +
                " recurrenceId=${if (mapping.cachedRecurrenceId.isNullOrBlank()) "none" else "recorded"}" +
                " baseline=${if (mapping.sharedFingerprint == null) "none" else "recorded"}" +
                " carryOver=" + when {
                    carry == null -> "not known (the next update reads the event from Proton)"
                    carry.isEmpty -> "none"
                    else -> "signed[${names(carry.signed)}] encrypted[${names(carry.encrypted)}]"
                } +
                " guests=" + guestState(context, account, mapping.guestFingerprint, eventId, deps.keyManager().getAddressEmails(account.name)) +
                " reminders=${count(context, CalendarContract.Reminders.CONTENT_URI, CalendarContract.Reminders.EVENT_ID, eventId) ?: "?"}" +
                " remindersCleared=${if (mapping.remindersCleared) "yes (Proton's null means none)" else "no"}" +
                " personal=" + PersonalBaseline.describe(mapping.personalBaseline, personalState(context, eventId)) +
                " unanswered=" + SentUpdate.countOf(mapping.updateSent).let { n ->
                    if (n == 0) "none" else "$n (updates whose answer did not arrive: the next one reads Proton's copy first)"
                }
        )
        if (command == "event_cache_proton") {
            val event = try {
                val response = deps.apiClient().getCalendarEvent(account.name, mapping.protonCalendarId, mapping.protonEventId)
                if (!response.isSuccessful) {
                    SyncLog.w(TAG, "$command: Proton answered HTTP ${response.code()} for event ${mapping.protonEventId.take(12)}")
                    return
                }
                response.body()?.event
            } catch (e: Exception) {
                SyncLog.w(TAG, "$command: the event could not be read from Proton: ${e.message}")
                return
            }
            val notifications = event?.notifications
            val phoneColor = personalState(context, eventId)?.color
            SyncLog.i(
                TAG,
                "$command: Proton holds for event ${mapping.protonEventId.take(12)}: " + when {
                    notifications == null -> "no reminders of its own (Notifications null: the calendar's defaults apply)"
                    notifications.isEmpty() -> "an empty reminder list (no reminders)"
                    else -> "${notifications.size} reminder(s) of its own"
                } + ", " + when (PersonalBaseline.colorOf(event?.color)) {
                    null -> "no colour of its own"
                    phoneColor -> "a colour of its own, the one the phone has"
                    else -> "a colour of its own, not the one the phone has"
                } + " (ModifyTime ${if (event != null && event.modifyTime == mapping.cachedModifyTime) "as last seen" else "moved since last seen"})" +
                    when {
                        mapping.updateSent == null || event == null -> ""
                        SentUpdate.isCopyOf(mapping.updateSent, event) -> ", and its copy is an update this phone sent whose answer did not arrive"
                        else -> ", and its copy is none of the updates this phone sent without an answer"
                    }
            )
        }
    }

    /** The row's reminders and colour as PersonalBaseline compares them (2.2.10), or null when they cannot be read. */
    private fun personalState(context: Context, eventId: Long): PersonalBaseline.State? = try {
        // The row's EVENT_COLOR in a one-element list (null for none), or null when the row cannot be read.
        val color = context.contentResolver.query(
            ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId), arrayOf(CalendarContract.Events.EVENT_COLOR),
            null, null, null
        )?.use { c -> if (c.moveToFirst()) listOf(if (c.isNull(0)) null else c.getInt(0)) else null }
        val rows = context.contentResolver.query(
            CalendarContract.Reminders.CONTENT_URI,
            arrayOf(CalendarContract.Reminders.MINUTES, CalendarContract.Reminders.METHOD),
            "${CalendarContract.Reminders.EVENT_ID} = ?", arrayOf(eventId.toString()), null
        )?.use { r -> buildList<Pair<Int, Int>> { while (r.moveToNext()) add(r.getInt(0) to r.getInt(1)) } }
        if (color == null || rows == null) null else PersonalBaseline.state(rows, color[0])
    } catch (e: Exception) {
        null
    }

    /**
     * The guest baseline's state (GuestBaseline, 2.2.10): not recorded, or recorded and whether the phone's guests still
     * match it. Compared with this account's addresses as this process knows them ([addresses]: empty before its first
     * sync, which may count this account's own rows as guests).
     */
    private fun guestState(context: Context, account: Account, baseline: String?, eventId: Long, addresses: Set<String>): String {
        if (baseline == null) return "not recorded (synced before 2.2.10: a change on Proton before the upload asks which version " +
            "to keep unless the phone's guests are the ones Proton lists; or not organised by this account)"
        val emails = try {
            context.contentResolver.query(
                CalendarContract.Attendees.CONTENT_URI, arrayOf(CalendarContract.Attendees.ATTENDEE_EMAIL),
                "${CalendarContract.Attendees.EVENT_ID} = ?", arrayOf(eventId.toString()), null
            )?.use { c -> buildList<String?> { while (c.moveToNext()) add(if (c.isNull(0)) null else c.getString(0)) } }
        } catch (e: Exception) {
            null
        } ?: return "recorded (the phone's guests could not be read)"
        val same = GuestBaseline.of(emails, ownAddresses(addresses, account.name)) == baseline
        return "recorded (" + (if (same) "the phone's guests match it" else "the phone's guests differ from it: a change on " +
            "Proton before the upload asks which version to keep") +
            (if (addresses.isEmpty()) "; this account's addresses are not loaded in this process yet, sync first" else "") + ")"
    }

    private fun count(context: Context, uri: android.net.Uri, eventColumn: String, eventId: Long): Int? = try {
        context.contentResolver.query(uri, arrayOf(eventColumn), "$eventColumn = ?", arrayOf(eventId.toString()), null)
            ?.use { it.count }
    } catch (e: Exception) {
        null
    }

    suspend fun repairFixture(
        context: Context,
        account: Account,
        eventDao: CalendarEventSyncDao,
        calendarDao: CalendarSyncDao,
        eventId: Long
    ) {
        val mapping = eventDao.getByAndroidId(account.name, eventId)
        if (mapping == null) {
            SyncLog.w(TAG, "repair_fixture ignored: row $eventId has no mapping on '${account.name}'")
            return
        }
        eventDao.upsert(mapping.copy(lastModified = RepairHold.RESET_STAMP, cachedModifyTime = null))
        calendarDao.getByProtonId(account.name, mapping.protonCalendarId)?.let {
            if (it.lastModelEventId != null) calendarDao.upsert(it.copy(lastModelEventId = null))
        }
        SyncLog.i(
            TAG,
            "repair_fixture: event ${mapping.protonEventId.take(12)} (row $eventId, dirty=${rowFlag(context, eventId, CalendarContract.Events.DIRTY) ?: "?"}) " +
                "reset as the one-time repair resets it; the next calendar sync of '${account.name}' downloads it again, " +
                "and an edit of it waits for that"
        )
    }

    /**
     * The legacy_fixture verb (2.2.10, debug builds only): the mapping of row [eventId] made like one from before the app
     * cached Proton's IsOrganizer ([mode] organizer: before 1.3.83, which recorded no RECURRENCE-ID either, added in
     * 1.6.13), or recorded the baseline its row is compared with (baseline: last written between 1.6.13 and 1.6.25, its
     * RECURRENCE-ID kept), or a RECURRENCE-ID (recurrence: last written between 1.3.83 and 1.6.13, no baseline either,
     * IsOrganizer kept), or none of the three (both, the default: before 1.3.83). Through the review of round 7 (finding F3)
     * no mode cleared the RECURRENCE-ID, so the phone checks of an old single edit's mapping took the new mappings' way. Each
     * of these modes clears what an update carries over too (EventCarryOver), and the guests and this member's part as last
     * synced (GuestBaseline, PersonalBaseline), which no mapping written before 2.2.10 has: kept, the update of such an event
     * used the cache where a real old mapping has it read the event from Proton (round 9, with review finding R9CAL-REV-2), and
     * a guest edited on the phone was told apart where a real one's is not (review finding R11FIX-REV-1). The row is untouched;
     * the next upload that needs IsOrganizer or the baseline reads the
     * event from Proton once instead (CalendarSyncAdapter.readProtonCopy), and a single edit is told by its row. With [mode]
     * cancelled the row of a single edit is cancelled as 2.2.9 left one instead ([cancelledFixture]). Logs ids only.
     */
    suspend fun legacyFixture(context: Context, account: Account, eventDao: CalendarEventSyncDao, eventId: Long, mode: String?) {
        val mapping = eventDao.getByAndroidId(account.name, eventId)
        if (mapping == null) {
            SyncLog.w(TAG, "legacy_fixture ignored: row $eventId has no mapping on '${account.name}'")
            return
        }
        if (mode == "cancelled") return cancelledFixture(context, account, eventId, mapping.sharedFingerprint != null)
        val organizer = mode != "baseline" && mode != "recurrence"
        val baseline = mode != "organizer"
        val recurrence = mode != "baseline"
        eventDao.upsert(
            mapping.copy(
                cachedIsOrganizer = if (organizer) null else mapping.cachedIsOrganizer,
                cachedRecurrenceId = if (recurrence) null else mapping.cachedRecurrenceId,
                sharedFingerprint = if (baseline) null else mapping.sharedFingerprint,
                cachedSignedExtras = null,
                cachedEncryptedExtras = null,
                guestFingerprint = null,
                personalBaseline = null
            )
        )
        SyncLog.i(
            TAG,
            "legacy_fixture: event ${mapping.protonEventId.take(12)} (row $eventId) now records " +
                (if (organizer) "no IsOrganizer" else "IsOrganizer ${mapping.cachedIsOrganizer ?: "none"}") + ", " +
                (if (recurrence) "no RECURRENCE-ID" else "its RECURRENCE-ID as it was (${if (mapping.cachedRecurrenceId == null) "none" else "one"})") +
                ", " + (if (baseline) "no baseline" else "its baseline") + ", and neither its guests nor anything an update carries " +
                "over, as a mapping from before those were recorded; nothing is sent"
        )
    }

    /**
     * legacy_fixture's cancelled mode (2.2.10, CancelledEditRepair): single edit row [eventId] cancelled as a calendar app
     * cancelled one under 2.2.9, which only sent its date and cleared the row: STATUS_CANCELED written as the sync adapter,
     * DIRTY 0, its mapping (and its baseline, [hasBaseline]) as it was. The account's one-time repair of such rows is armed
     * again, so the next calendar sync's upload takes the row (no baseline: it is not taken). Refused for a row that is no
     * single edit of Proton's (no ORIGINAL_ID, no _SYNC_ID) or that waits for an upload already. Sends nothing, requests
     * no sync. Logs ids only.
     */
    private fun cancelledFixture(context: Context, account: Account, eventId: Long, hasBaseline: Boolean) {
        val resolver = context.contentResolver
        val fit = resolver.query(
            ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId),
            arrayOf(CalendarContract.Events.ORIGINAL_ID, CalendarContract.Events._SYNC_ID, CalendarContract.Events.DIRTY, CalendarContract.Events.DELETED),
            null, null, null
        )?.use { c ->
            c.moveToFirst() && !c.isNull(0) && !c.getString(1).isNullOrBlank() && (c.isNull(2) || c.getInt(2) == 0) && (c.isNull(3) || c.getInt(3) == 0)
        } ?: false
        if (!fit) {
            SyncLog.w(TAG, "legacy_fixture cancelled ignored: row $eventId is no clean, live single edit of Proton's")
            return
        }
        val written = resolver.update(
            me.proton.sync.SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account),
            android.content.ContentValues().apply {
                put(CalendarContract.Events.STATUS, CalendarContract.Events.STATUS_CANCELED)
                put(CalendarContract.Events.DIRTY, 0)
            },
            "${CalendarContract.Events._ID} = ? AND ${CalendarContract.Events.DIRTY} = 0 AND ${CalendarContract.Events.DELETED} = 0",
            arrayOf(eventId.toString())
        )
        PreferenceManager.getDefaultSharedPreferences(context).edit().remove(SyncPreferences.cancelledEditRepairKey(account.name)).apply()
        SyncLog.i(
            TAG,
            "legacy_fixture cancelled: row $eventId " + (if (written > 0) "cancelled as 2.2.9 left one (clean, its record as it was)" else "not written") +
                "; the repair of such rows is armed again for '${account.name}'" +
                if (hasBaseline) "; the next calendar sync hands it to its upload" else ", which leaves it: its record has no baseline"
        )
    }

    fun settingsFixture(context: Context, account: Account, mode: String?) {
        val key = SyncPreferences.debugCalendarSettingsFixtureKey(account.name)
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        when (mode) {
            "fail" -> prefs.edit().putBoolean(key, true).apply()
            "off" -> prefs.edit().remove(key).apply()
            else -> {
                SyncLog.w(TAG, "settings_fixture ignored: give fail or off")
                return
            }
        }
        SyncLog.i(
            TAG,
            "settings_fixture for '${account.name}': " + if (prefs.getBoolean(key, false)) {
                "every calendar's settings read fails (HTTP 503) at the next calendar syncs: new and changed events wait " +
                    "to go up, and new and changed events that inherit the default reminders wait to come down"
            } else "calendar settings are read from Proton again"
        )
    }

    private fun names(lines: String): String =
        EventCarryOver.names(EventCarryOver.Lines(lines, "")).joinToString(",")

    private fun rowFlag(context: Context, eventId: Long, column: String): Int? = try {
        context.contentResolver.query(
            ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId), arrayOf(column), null, null, null
        )?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getInt(0) else null }
    } catch (e: Exception) {
        null
    }
}
