package me.proton.sync.db

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import me.proton.sync.db.daos.CalendarEventSyncDao
import me.proton.sync.db.daos.CalendarSyncDao
import me.proton.sync.db.daos.ContactSyncDao
import me.proton.sync.db.entities.CalendarEventSyncEntity
import me.proton.sync.db.entities.CalendarSyncEntity
import me.proton.sync.db.entities.ContactSyncEntity

@Database(
    entities = [
        ContactSyncEntity::class,
        CalendarSyncEntity::class,
        CalendarEventSyncEntity::class
    ],
    version = 18,
    exportSchema = false
)
abstract class SyncDatabase : RoomDatabase() {
    abstract fun contactSyncDao(): ContactSyncDao
    abstract fun calendarSyncDao(): CalendarSyncDao
    abstract fun calendarEventSyncDao(): CalendarEventSyncDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE calendar_sync ADD COLUMN last_model_event_id TEXT DEFAULT ''")
            }
        }
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE calendar_event_sync ADD COLUMN sequence INTEGER NOT NULL DEFAULT 0")
            }
        }

        /** Add compound indices for queries that filter on (account_name, android_*_id). */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE INDEX IF NOT EXISTS index_contact_sync_account_name_android_raw_contact_id ON contact_sync (account_name, android_raw_contact_id)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_calendar_sync_account_name_android_calendar_id ON calendar_sync (account_name, android_calendar_id)")
            }
        }

        /**
         * Cache server fields on calendar_event_sync so uploadModifiedEvent can skip the
         * per-event GET /calendar/events/{id} for events the user owns. All columns are
         * nullable; existing rows get null and fall back to the GET on first upload.
         */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE calendar_event_sync ADD COLUMN cached_shared_key_packet TEXT")
                db.execSQL("ALTER TABLE calendar_event_sync ADD COLUMN cached_dtstart_line TEXT")
                db.execSQL("ALTER TABLE calendar_event_sync ADD COLUMN cached_dtend_line TEXT")
                db.execSQL("ALTER TABLE calendar_event_sync ADD COLUMN cached_rrule TEXT")
                db.execSQL("ALTER TABLE calendar_event_sync ADD COLUMN cached_uid TEXT")
                db.execSQL("ALTER TABLE calendar_event_sync ADD COLUMN cached_is_organizer INTEGER")
            }
        }

        /**
         * Wipe cached_shared_key_packet so the next upload of any event re-fetches the
         * server's actual PKESK. v1.3.83…v1.3.109 cached the wrong PKESK on create when
         * an event had Proton attendees: we computed a calendar-key-only PKESK first,
         * then re-wrapped to a fresh session key for the attendees, but cached the
         * pre-rewrap one. The update path then encrypted SEIPDs with a session key the
         * server never stored, breaking decryption in the Proton WebUI.
         */
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("UPDATE calendar_event_sync SET cached_shared_key_packet = NULL")
            }
        }

        /**
         * Persist the override marker cached_recurrence_id on calendar_event_sync. Nullable
         * TEXT: null for recurring masters and standalone events, the RECURRENCE-ID value for
         * single-occurrence overrides. The master-selection DB fallback in syncCalendarEvents
         * requires cached_recurrence_id IS NULL so a RANGE=THISANDFUTURE override (which carries
         * both an RRULE and a RECURRENCE-ID) is no longer mis-selected as the master. Existing
         * rows get null and are re-marked on their next upsert.
         */
        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE calendar_event_sync ADD COLUMN cached_recurrence_id TEXT")
            }
        }

        /**
         * Baseline fingerprint of the event's SHARED fields as of the last successful sync.
         *
         * Needed to tell "the user edited the title" from "the user added a reminder", because
         * Android sets `Events.DIRTY = 1` on the parent row for both. Comparing the current local
         * row against this baseline answers "did the LOCAL side change a shared field", which
         * comparing local against remote cannot: when the remote changed, the two differ either
         * way. Without it, a reminder added locally looks identical to a retitled event and every
         * personal-part change would raise a spurious conflict prompt.
         *
         * Null on existing rows, which the conflict check treats as "no baseline, assume conflict"
         * — the safe direction. Rows get a baseline the first time they are written after upgrade.
         */
        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE calendar_event_sync ADD COLUMN shared_fingerprint TEXT")
            }
        }

        /**
         * Remember what a contact's name looked like on Proton.
         *
         * Android's contacts provider does not store the name it is given, it completes it: hand it
         * a display name and it splits one out of it, so "app@example.com" comes back as
         * given=app@example, family=com. Reading that back on upload wrote a structured name to
         * Proton that nobody had typed, and contacts on real accounts had already acquired one.
         *
         * Both columns are null on existing rows, which every reader treats as "not known, change
         * nothing". They are filled in by a read-only backfill that decrypts but does not write.
         */
        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE contact_sync ADD COLUMN server_fn TEXT")
                db.execSQL("ALTER TABLE contact_sync ADD COLUMN server_has_n INTEGER")
            }
        }

        /**
         * Records the given and family names Proton holds, not merely whether it holds any.
         *
         * server_has_n only guards contacts Proton has NO structured name for. The ones it does
         * have a name for were losing the rest of their display name: Android derives the display
         * name from given and family alone, so "Dr. Max Erik Mustermann" shows as "Max Mustermann"
         * with the title and middle name stored nowhere on the device, and the upload then sends
         * that back as the FN. On real address books such contacts had already diverged
         * this way and would have been truncated on Proton at their next local edit.
         *
         * Comparing against the stored values tells an Android-derived shortening from a name the
         * user actually changed. Null on existing rows until the backfill fills them in.
         */
        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE contact_sync ADD COLUMN server_given TEXT")
                db.execSQL("ALTER TABLE contact_sync ADD COLUMN server_family TEXT")
            }
        }

        /**
         * Record an event's time columns as the last sync left them (calendar_event_sync.cached_times), so the
         * upload can tell a time the user left alone from one they changed, field by field. An untouched time
         * goes back to Proton as Proton's own text: reformatting the stored instant moved events whenever it had
         * been computed with other zone rules than the ones at hand (the online rules failing to load, the
         * switch turned off, a tz data update). Null on existing rows until their next sync write, which every
         * reader treats as "not known".
         */
        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE calendar_event_sync ADD COLUMN cached_times TEXT")
            }
        }

        /**
         * Proton's ORGANIZER line and SharedEventID per event (calendar_event_sync.cached_organizer_line and
         * cached_shared_event_id): the upload keeps Proton's organiser as stored and writes none on an event
         * without guests that has none (Proton's web client refuses to save over a changed organiser), and a
         * deletion's cancellation names the shared event. Null on existing rows until their next sync write,
         * which every reader treats as "not known".
         */
        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE calendar_event_sync ADD COLUMN cached_organizer_line TEXT")
                db.execSQL("ALTER TABLE calendar_event_sync ADD COLUMN cached_shared_event_id TEXT")
            }
        }

        /**
         * Proton's ModifyTime per event (calendar_event_sync.cached_modify_time), for the windowed fetch's MetaDataOnly
         * listing, which carries ModifyTime and no LastEditTime (B-099). Null on existing rows: such an event counts as
         * changed once in that listing, is fetched, and the unchanged gate records its ModifyTime.
         */
        val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE calendar_event_sync ADD COLUMN cached_modify_time INTEGER")
            }
        }

        /** 2.2.8 (B-110): the groups Proton listed for a contact at its last download (ContactSyncEntity.serverLabels). */
        val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE contact_sync ADD COLUMN server_labels TEXT")
            }
        }

        /**
         * 2.2.10 (B-011): the properties of Proton's stored parts the upload does not write itself, per part
         * (calendar_event_sync.cached_signed_extras and cached_encrypted_extras), so an update carries a video meeting
         * and the rest over instead of dropping them. Null on existing rows ("not known"): their next update reads the
         * event from Proton once instead of using the cache.
         */
        val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE calendar_event_sync ADD COLUMN cached_signed_extras TEXT")
                db.execSQL("ALTER TABLE calendar_event_sync ADD COLUMN cached_encrypted_extras TEXT")
            }
        }

        /**
         * 2.2.10: three per-event records of the collision guard and this member's own reminders and colour.
         *  - guest_fingerprint (calendar.GuestBaseline): an organiser's guests as the last sync left them, so a guest added or
         *    removed on the phone is no longer taken for a reminder or colour change when Proton changed the event too (the
         *    download wrote Proton's guest list over it). A column of its own, not part of shared_fingerprint: a changed
         *    fingerprint would have turned every stored baseline into a false collision. Null on existing rows ("not
         *    known"): they behave as before until their next sync write records it.
         *  - reminders_cleared (calendar.ClearedReminders, B-035): this member sent "no reminders" for the event and Proton
         *    has reported no list of its own since, so the download does not put the calendar's defaults back. 0 on
         *    existing rows.
         *  - personal_baseline (calendar.PersonalBaseline, from the review of the invitation's personal part): this member's
         *    reminders and colour as the phone and Proton last agreed on them, so an invitation's upload sends them only for
         *    a change made on the phone and the download brings Proton's changes of them down. Null on existing rows ("not
         *    known"): an answer goes alone, as before, until the next sync records it.
         */
        val MIGRATION_15_16 = object : Migration(15, 16) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE calendar_event_sync ADD COLUMN guest_fingerprint TEXT")
                db.execSQL("ALTER TABLE calendar_event_sync ADD COLUMN reminders_cleared INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE calendar_event_sync ADD COLUMN personal_baseline TEXT")
            }
        }

        /**
         * 2.2.10: what the app last sent Proton of a contact, while no answer to it has come (contact_sync.sent_cards,
         * contacts.SentCards), so that an update whose answer got lost is no longer taken for a change on both sides. Null on
         * existing rows, "nothing out".
         */
        val MIGRATION_16_17 = object : Migration(16, 17) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE contact_sync ADD COLUMN sent_cards TEXT")
            }
        }

        /**
         * 2.2.10, round 11: the updates of an event that went to Proton and whose answer has not come back, as digests
         * (calendar_event_sync.update_sent, calendar.SentUpdate), so the next sync recognises Proton's copy as this phone's own
         * update instead of asking which version to keep. A step of its own, not part of 15 to 16 or of 16 to 17: builds of
         * 2.2.10 with version 16 are on test phones, and the contacts' round 10, which was made beside this one, took 17
         * (review finding R11-REV-6). Null on existing rows: none is waited for.
         */
        val MIGRATION_17_18 = object : Migration(17, 18) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE calendar_event_sync ADD COLUMN update_sent TEXT")
            }
        }
    }
}
