package me.proton.sync.db.daos

import androidx.room.*
import me.proton.sync.db.entities.CalendarEventSyncEntity
import me.proton.sync.db.entities.CalendarSyncEntity
import me.proton.sync.db.entities.ContactSyncEntity

@Dao
interface ContactSyncDao {
    @Query("SELECT * FROM contact_sync WHERE account_name = :accountName")
    suspend fun getAllByAccount(accountName: String): List<ContactSyncEntity>

    @Query("SELECT * FROM contact_sync WHERE account_name = :accountName AND proton_contact_id = :protonId")
    suspend fun getByProtonId(accountName: String, protonId: String): ContactSyncEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: ContactSyncEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entities: List<ContactSyncEntity>)

    @Query("SELECT * FROM contact_sync WHERE account_name = :accountName AND android_raw_contact_id = :androidId")
    suspend fun getByAndroidId(accountName: String, androidId: Long): ContactSyncEntity?

    @Query("DELETE FROM contact_sync WHERE account_name = :accountName AND proton_contact_id = :protonId")
    suspend fun deleteByProtonId(accountName: String, protonId: String)

    @Query("DELETE FROM contact_sync WHERE account_name = :accountName")
    suspend fun deleteAllByAccount(accountName: String)

    @Query("DELETE FROM contact_sync WHERE account_name NOT IN (:activeAccounts)")
    suspend fun deleteByAccountNotIn(activeAccounts: Set<String>)

    // OR REPLACE: a rename taken back finds a row a sync wrote under the old name meanwhile (ProtonSyncApp.undoRename).
    @Query("UPDATE OR REPLACE contact_sync SET account_name = :newName WHERE account_name = :oldName")
    suspend fun renameAccount(oldName: String, newName: String): Int

    /**
     * Drop the recorded filter verdict of these contacts, so the next sync judges them again (B-107: an approved removal
     * that left an edited row, and Ask again). At most a few hundred ids per call (SQLite's variable limit).
     */
    @Query("UPDATE contact_sync SET sync_tag = NULL WHERE account_name = :accountName AND proton_contact_id IN (:protonIds)")
    suspend fun clearSyncTags(accountName: String, protonIds: List<String>): Int

    /**
     * The filter verdict of a contact, the rest of its record as it is (R10-REV-5: written as a whole row, a verdict took the
     * columns it did not name, or named from an older read, with it).
     */
    @Query("UPDATE contact_sync SET sync_tag = :tag WHERE account_name = :accountName AND proton_contact_id = :protonId")
    suspend fun setSyncTag(accountName: String, protonId: String, tag: String): Int

    /** The groups Proton listed for a contact when the phone last took Proton's copy (B-110; ContactSyncEntity.serverLabels). */
    @Query("UPDATE contact_sync SET server_labels = :labels WHERE account_name = :accountName AND proton_contact_id = :protonId")
    suspend fun setServerLabels(accountName: String, protonId: String, labels: String?): Int

    /** The time recorded of a contact lowered to [time], one at or before it left as it is (2.2.10, R10B-REV-4). */
    @Query("UPDATE contact_sync SET last_modified = :time WHERE account_name = :accountName AND proton_contact_id = :protonId AND last_modified > :time")
    suspend fun lowerLastModified(accountName: String, protonId: String, time: Long): Int

    /** What is about to be sent Proton of a contact (ContactSyncEntity.sentCards, 2.2.10), null once that is settled. */
    @Query("UPDATE contact_sync SET sent_cards = :note WHERE account_name = :accountName AND proton_contact_id = :protonId")
    suspend fun setSentCards(accountName: String, protonId: String, note: String?): Int

    /** The contacts whose last update has had no answer (ContactSyncEntity.sentCards). */
    @Query("SELECT * FROM contact_sync WHERE account_name = :accountName AND sent_cards IS NOT NULL")
    suspend fun withSentCards(accountName: String): List<ContactSyncEntity>

    /** Drop every recorded EXCLUDE verdict of the account (FilterTag "f|X|..."), so the next sync judges those again. */
    @Query("UPDATE contact_sync SET sync_tag = NULL WHERE account_name = :accountName AND sync_tag LIKE 'f|X|%'")
    suspend fun clearExcludeTags(accountName: String): Int
}

@Dao
interface CalendarSyncDao {
    @Query("SELECT * FROM calendar_sync WHERE account_name = :accountName")
    suspend fun getAllByAccount(accountName: String): List<CalendarSyncEntity>

    @Query("SELECT * FROM calendar_sync WHERE account_name = :accountName AND proton_calendar_id = :protonId")
    suspend fun getByProtonId(accountName: String, protonId: String): CalendarSyncEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: CalendarSyncEntity)

    /** The change counter of a calendar that is still recorded, and nothing else of it (2.3.2, B-039). */
    @Query("UPDATE calendar_sync SET last_model_event_id = :modelEventId WHERE account_name = :accountName AND proton_calendar_id = :protonId")
    suspend fun setModelEventId(accountName: String, protonId: String, modelEventId: String?): Int

    /** All of [entities] in one transaction (calendar.StartOverEvents.linkCalendars, 2.2.10). */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entities: List<CalendarSyncEntity>)

    @Query("DELETE FROM calendar_sync WHERE account_name = :accountName AND proton_calendar_id = :protonId")
    suspend fun deleteByProtonId(accountName: String, protonId: String)

    @Query("DELETE FROM calendar_sync WHERE account_name = :accountName")
    suspend fun deleteAllByAccount(accountName: String)

    @Query("DELETE FROM calendar_sync WHERE account_name NOT IN (:activeAccounts)")
    suspend fun deleteByAccountNotIn(activeAccounts: Set<String>)

    // OR REPLACE: a rename taken back finds a row a sync wrote under the old name meanwhile (ProtonSyncApp.undoRename).
    @Query("UPDATE OR REPLACE calendar_sync SET account_name = :newName WHERE account_name = :oldName")
    suspend fun renameAccount(oldName: String, newName: String): Int
}

@Dao
interface CalendarEventSyncDao {
    @Query("SELECT * FROM calendar_event_sync WHERE account_name = :accountName AND proton_calendar_id = :calendarId")
    suspend fun getAllByCalendar(accountName: String, calendarId: String): List<CalendarEventSyncEntity>

    @Query("SELECT * FROM calendar_event_sync WHERE account_name = :accountName AND proton_event_id = :protonId")
    suspend fun getByProtonId(accountName: String, protonId: String): CalendarEventSyncEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: CalendarEventSyncEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entities: List<CalendarEventSyncEntity>)

    @Query("SELECT * FROM calendar_event_sync WHERE account_name = :accountName AND android_event_id = :androidId")
    suspend fun getByAndroidId(accountName: String, androidId: Long): CalendarEventSyncEntity?

    /** Every mapping that names one of the local rows [androidIds] (at most a few hundred per call: SQLite's variable limit). */
    @Query("SELECT * FROM calendar_event_sync WHERE account_name = :accountName AND android_event_id IN (:androidIds)")
    suspend fun getByAndroidIds(accountName: String, androidIds: List<Long>): List<CalendarEventSyncEntity>

    /** Every Proton id whose mapping names the local row [androidId] (normally one; never trust that it is). */
    @Query("SELECT proton_event_id FROM calendar_event_sync WHERE account_name = :accountName AND android_event_id = :androidId")
    suspend fun protonIdsOfRow(accountName: String, androidId: Long): List<String>

    /** The shared fields' baseline of an event that has none yet (EventConflictGuard.fingerprintOf). */
    @Query("UPDATE calendar_event_sync SET shared_fingerprint = :fingerprint WHERE account_name = :accountName AND proton_event_id = :protonId AND shared_fingerprint IS NULL")
    suspend fun setSharedFingerprint(accountName: String, protonId: String, fingerprint: String): Int

    /**
     * Turn the ModifyTimes of a calendar's events below zero, so a windowed listing fetches each once more (lookAtEveryEventOnce),
     * while the look still tells by them what Proton changed since the last sync. One without (last seen by 2.2.6 or older) gets -1.
     */
    @Query("UPDATE calendar_event_sync SET cached_modify_time = CASE WHEN cached_modify_time IS NULL THEN -1 ELSE -cached_modify_time END WHERE account_name = :accountName AND proton_calendar_id = :calendarId AND (cached_modify_time IS NULL OR cached_modify_time > 0)")
    suspend fun forgetModifyTimes(accountName: String, calendarId: String): Int

    /** Drops the key packets kept for the next update of [accountName]'s events (calendar_event_sync.cached_shared_key_packet); how many there were. */
    @Query("UPDATE calendar_event_sync SET cached_shared_key_packet = NULL WHERE account_name = :accountName AND cached_shared_key_packet IS NOT NULL")
    suspend fun forgetKeyPackets(accountName: String): Int

    /** The ModifyTime a mapping last saw for its event (calendar_event_sync.cached_modify_time), in one statement. */
    @Query("UPDATE calendar_event_sync SET cached_modify_time = :modifyTime WHERE account_name = :accountName AND proton_event_id = :protonId")
    suspend fun setModifyTime(accountName: String, protonId: String, modifyTime: Long): Int

    /**
     * Whether this member's last reminders upload for the event said "no reminders" and Proton has reported no list of its
     * own since (calendar_event_sync.reminders_cleared, calendar.ClearedReminders, B-035, 2.2.10), in one statement.
     */
    @Query("UPDATE calendar_event_sync SET reminders_cleared = :cleared WHERE account_name = :accountName AND proton_event_id = :protonId")
    suspend fun setRemindersCleared(accountName: String, protonId: String, cleared: Boolean): Int

    /** An organiser's guests as the last sync left them (calendar_event_sync.guest_fingerprint, calendar.GuestBaseline, 2.2.10). */
    @Query("UPDATE calendar_event_sync SET guest_fingerprint = :fingerprint WHERE account_name = :accountName AND proton_event_id = :protonId")
    suspend fun setGuestFingerprint(accountName: String, protonId: String, fingerprint: String?): Int

    /**
     * This member's reminders and colour as the phone and Proton last agreed on them (calendar_event_sync.personal_baseline,
     * calendar.PersonalBaseline, 2.2.10), in one statement.
     */
    @Query("UPDATE calendar_event_sync SET personal_baseline = :baseline WHERE account_name = :accountName AND proton_event_id = :protonId")
    suspend fun setPersonalBaseline(accountName: String, protonId: String, baseline: String?): Int

    /**
     * The updates of one event that went to Proton and whose answer has not come back (calendar_event_sync.update_sent,
     * calendar.SentUpdate, 2.2.10, round 11), in one statement, right before an update's request.
     */
    @Query("UPDATE calendar_event_sync SET update_sent = :sent WHERE account_name = :accountName AND proton_event_id = :protonId")
    suspend fun setUpdateSent(accountName: String, protonId: String, sent: String?): Int

    /** Give one mapping another Proton id in one statement (the debug churn-fixture verb). */
    @Query("UPDATE calendar_event_sync SET proton_event_id = :newId WHERE account_name = :accountName AND proton_event_id = :oldId")
    suspend fun renameEvent(accountName: String, oldId: String, newId: String): Int

    /** Delete these mappings in one statement, so a removal batch never leaves half of them (calendar.RangeTrimPass). */
    @Query("DELETE FROM calendar_event_sync WHERE account_name = :accountName AND proton_event_id IN (:protonIds)")
    suspend fun deleteByProtonIds(accountName: String, protonIds: List<String>): Int

    @Query("DELETE FROM calendar_event_sync WHERE account_name = :accountName AND proton_event_id = :protonId")
    suspend fun deleteByProtonId(accountName: String, protonId: String)

    @Query("DELETE FROM calendar_event_sync WHERE account_name = :accountName AND proton_calendar_id = :calendarId")
    suspend fun deleteByCalendar(accountName: String, calendarId: String)

    /**
     * Re-key every event mapping of [oldCalId] onto [newCalId] (same account). Used when a Proton
     * calendar is deleted and re-created under the same name: the new calendar has a new protonId
     * over the reused Android calendar, so its events must follow to the new id — then the per-event
     * RemoteDeletionGuard sees them as "vanished from the (now empty) server calendar" and prompts,
     * instead of the whole Android calendar being silently wiped. Safe because proton_calendar_id is
     * not part of the primary key (account_name, proton_event_id). Returns the number of rows moved.
     */
    @Query("UPDATE calendar_event_sync SET proton_calendar_id = :newCalId WHERE account_name = :accountName AND proton_calendar_id = :oldCalId")
    suspend fun reassignCalendar(accountName: String, oldCalId: String, newCalId: String): Int

    // No query sets last_modified to 0 for the whole account (2.2.10, found with B-113): resetAllLastModified had no
    // caller, and a stored 0 is now the repair's mark (calendar.RepairHold.RESET_STAMP), which holds every edit of that
    // event until a download has re-applied it. One call would have marked every event of the account.

    /** Every mapping of the account that names a local row: what the re-time pass checks. */
    @Query("SELECT * FROM calendar_event_sync WHERE account_name = :accountName AND android_event_id IS NOT NULL")
    suspend fun getAllMappedByAccount(accountName: String): List<CalendarEventSyncEntity>

    /**
     * Set sync_tag on [protonIds] (at most a few hundred per call: SQLite's variable limit). The calendar side
     * sets it here only for the re-time marker (EventRetimePlanner.RETIME_TAG); a download write clears it.
     */
    @Query("UPDATE calendar_event_sync SET sync_tag = :tag WHERE account_name = :accountName AND proton_event_id IN (:protonIds)")
    suspend fun setSyncTag(accountName: String, protonIds: List<String>, tag: String?): Int

    /**
     * One mapping's IsOrganizer as Proton's copy gives it, where none was cached (a mapping from before it was, 2.2.10):
     * the upload read the event once to choose its way (CalendarSyncAdapter.readProtonCopy), as the download caches it.
     */
    @Query("UPDATE calendar_event_sync SET cached_is_organizer = :isOrganizer WHERE account_name = :accountName AND proton_event_id = :protonId AND cached_is_organizer IS NULL")
    suspend fun setIsOrganizer(accountName: String, protonId: String, isOrganizer: Int): Int

    /**
     * One mapping's RECURRENCE-ID line as Proton's copy gives it, where none was recorded (a mapping last written before
     * 1.6.13, which no backfill filled; 2.2.10, review finding F3 of round 7): the upload read the event once for what its
     * record lacks (CalendarSyncAdapter.readProtonCopy), and the line marks the mapping a single edit's from then on.
     */
    @Query("UPDATE calendar_event_sync SET cached_recurrence_id = :recurrenceId WHERE account_name = :accountName AND proton_event_id = :protonId AND cached_recurrence_id IS NULL")
    suspend fun setRecurrenceId(accountName: String, protonId: String, recurrenceId: String): Int

    /** Re-baseline one mapping's shared fingerprint and time record, nothing else (the debug retime-fixture verb). */
    @Query("UPDATE calendar_event_sync SET shared_fingerprint = :fingerprint, cached_times = :cachedTimes WHERE account_name = :accountName AND proton_event_id = :protonId")
    suspend fun setBaseline(accountName: String, protonId: String, fingerprint: String?, cachedTimes: String?): Int

    @Query("SELECT COUNT(*) FROM calendar_event_sync WHERE account_name = :accountName AND sync_tag = :tag")
    suspend fun countWithSyncTag(accountName: String, tag: String): Int

    /**
     * How many of a calendar's mappings carry [lastModified]: whether the one-time repair's reset (RepairHold.RESET_STAMP)
     * waits in a calendar Proton has not changed (CalendarSyncAdapter.applyRepairPendingOnSkip, B-113, 2.2.10).
     */
    @Query(
        "SELECT COUNT(*) FROM calendar_event_sync WHERE account_name = :accountName AND proton_calendar_id = :calendarId " +
            "AND last_modified = :lastModified"
    )
    suspend fun countWithLastModified(accountName: String, calendarId: String, lastModified: Long): Int

    /** The local rows this app downloaded from Proton, so a removal can spare everything else. */
    @Query("SELECT android_event_id FROM calendar_event_sync WHERE account_name = :accountName AND android_event_id IS NOT NULL")
    suspend fun androidEventIdsByAccount(accountName: String): List<Long>

    /** The Proton ids of the events mapped to a local row (calendar.CalendarRunNotes.mappedBefore). */
    @Query("SELECT proton_event_id FROM calendar_event_sync WHERE account_name = :accountName AND android_event_id IS NOT NULL")
    suspend fun mappedEventIdsByAccount(accountName: String): List<String>

    /** The Proton calendars this account's event mappings with a local row name, each once. */
    @Query("SELECT DISTINCT proton_calendar_id FROM calendar_event_sync WHERE account_name = :accountName AND android_event_id IS NOT NULL")
    suspend fun mappedCalendarIdsByAccount(accountName: String): List<String>

    /**
     * Where [protonIds] claim to live on this phone. `android_event_id IS NOT NULL` on purpose: a
     * mapping without one is not something a deletion could act on, which is the same definition both
     * hold sites and the approve pass use. The claim still has to be checked against the provider,
     * because a mapping outlives a row that was removed behind this app's back.
     */
    @Query(
        "SELECT proton_event_id, android_event_id FROM calendar_event_sync WHERE account_name = :accountName " +
            "AND proton_event_id IN (:protonIds) AND android_event_id IS NOT NULL"
    )
    suspend fun mappedRows(accountName: String, protonIds: List<String>): List<MappedRow>

    /** The events of calendar [calendarId] on the phone that no RECURRENCE-ID is recorded of: the series are among them. */
    @Query(
        "SELECT proton_event_id, proton_calendar_id, android_event_id, cached_uid, cached_recurrence_id, cached_rrule IS NOT NULL AS has_rule " +
            "FROM calendar_event_sync WHERE account_name = :accountName AND proton_calendar_id = :calendarId " +
            "AND android_event_id IS NOT NULL AND cached_uid != '' AND cached_recurrence_id IS NULL"
    )
    suspend fun seriesOfCalendar(accountName: String, calendarId: String): List<SeriesMapping>

    /** The events on the phone of each UID a calendar has more than once, a series and its changed occurrences, for calendar.SingleEditLinks. */
    @Query(
        "SELECT proton_event_id, proton_calendar_id, android_event_id, cached_uid, cached_recurrence_id, cached_rrule IS NOT NULL AS has_rule " +
            "FROM calendar_event_sync WHERE account_name = :accountName AND android_event_id IS NOT NULL AND cached_uid IN (SELECT cached_uid FROM " +
            "calendar_event_sync WHERE account_name = :accountName AND cached_uid != '' GROUP BY proton_calendar_id, cached_uid HAVING COUNT(*) > 1)"
    )
    suspend fun seriesMappings(accountName: String): List<SeriesMapping>

    @Query("DELETE FROM calendar_event_sync WHERE account_name = :accountName")
    suspend fun deleteAllByAccount(accountName: String)

    @Query("DELETE FROM calendar_event_sync WHERE account_name NOT IN (:activeAccounts)")
    suspend fun deleteByAccountNotIn(activeAccounts: Set<String>)

    // OR REPLACE: a rename taken back finds a row a sync wrote under the old name meanwhile (ProtonSyncApp.undoRename).
    @Query("UPDATE OR REPLACE calendar_event_sync SET account_name = :newName WHERE account_name = :oldName")
    suspend fun renameAccount(oldName: String, newName: String): Int
}

/** One event mapping's two ids, for checking a Proton id's claim against the provider. */
data class MappedRow(
    @ColumnInfo(name = "proton_event_id") val protonEventId: String,
    @ColumnInfo(name = "android_event_id") val androidEventId: Long
)

/** One event mapping of a series or of a changed occurrence of one (calendar.SingleEditLinks): its ids, its UID and its recorded RECURRENCE-ID. */
data class SeriesMapping(
    @ColumnInfo(name = "proton_event_id") val protonEventId: String,
    @ColumnInfo(name = "proton_calendar_id") val protonCalendarId: String,
    @ColumnInfo(name = "android_event_id") val androidEventId: Long,
    @ColumnInfo(name = "cached_uid") val uid: String,
    @ColumnInfo(name = "cached_recurrence_id") val recurrenceId: String?,
    /** Whether an RRULE is recorded of it; a series of RDATEs alone has none. */
    @ColumnInfo(name = "has_rule") val hasRule: Boolean = false
)
