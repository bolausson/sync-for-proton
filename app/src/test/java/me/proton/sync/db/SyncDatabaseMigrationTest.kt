package me.proton.sync.db

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.DriverManager

/**
 * The database's versions 16 to 18 (2.2.10): calendar_event_sync gets guest_fingerprint (calendar.GuestBaseline),
 * reminders_cleared (calendar.ClearedReminders, B-035) and personal_baseline (calendar.PersonalBaseline) through
 * MIGRATION_15_16, contact_sync gets sent_cards (contacts.SentCards) through MIGRATION_16_17, and calendar_event_sync
 * update_sent (calendar.SentUpdate, round 11) through MIGRATION_17_18. The last two were made beside each other, each as
 * version 17 (review finding R11-REV-6): both in one step, or one of them lost, and a phone would stop at its first start.
 *
 * A wrong migration does not fail quietly: Room compares every table with what the entities expect when the database
 * opens and throws when one differs, so the app would stop at its first start after the update, for every user. So the
 * migrations run here against a real SQLite: the two tables as each version had them, the same as the ones Room's generated
 * code creates for the entities (build/generated/ksp, SyncDatabase_Impl) without the columns that came later, are migrated,
 * from 15 as an update from a released version does it, from 16 and 17 as a test phone's does; both must then hold exactly
 * the columns Room creates for a fresh one (name, type, NOT NULL, default, key), with an existing row kept and given "not
 * known", "not cleared", "not known" and "nothing sent without an answer".
 */
class SyncDatabaseMigrationTest {

    private companion object {
        const val EVENTS = "calendar_event_sync"
        const val CONTACTS = "contact_sync"
        const val CURRENT = 18

        /** Each column that came with 2.2.10: its table, the version that has it first, and its part of the CREATE TABLE. */
        val ADDED = listOf(
            Triple(EVENTS, 16, ", `guest_fingerprint` TEXT"),
            Triple(EVENTS, 16, ", `reminders_cleared` INTEGER NOT NULL DEFAULT 0"),
            Triple(EVENTS, 16, ", `personal_baseline` TEXT"),
            Triple(CONTACTS, 17, ", `sent_cards` TEXT"),
            Triple(EVENTS, 18, ", `update_sent` TEXT"),
        )
        val STEPS: Map<Int, Migration> = mapOf(
            15 to SyncDatabase.MIGRATION_15_16, 16 to SyncDatabase.MIGRATION_16_17, 17 to SyncDatabase.MIGRATION_17_18
        )
    }

    /** The CREATE TABLE of [table] that Room's generated code runs for the entity as it is now. */
    private fun generatedCreateTable(table: String): String {
        // The newest one: the variant the running test task has just compiled (all variants generate the same schema).
        val impl = File("build/generated/ksp").walkTopDown()
            .filter { it.name == "SyncDatabase_Impl.java" || it.name == "SyncDatabase_Impl.kt" }
            .maxByOrNull { it.lastModified() }
        assertNotNull("Room's generated SyncDatabase_Impl not found under build/generated/ksp", impl)
        val text = impl!!.readText()
        val start = text.indexOf("CREATE TABLE IF NOT EXISTS `$table`")
        assertTrue("no CREATE TABLE of $table in ${impl.path}", start >= 0)
        return text.substring(start, text.indexOf("\")", start))
    }

    /** [table]'s CREATE TABLE as [version] had it: without the columns that came later. */
    private fun createTable(table: String, version: Int): String =
        ADDED.filter { it.first == table && it.second > version }.fold(generatedCreateTable(table)) { sql, (_, _, column) ->
            assertTrue("$column not in $sql", sql.contains(column))
            sql.replace(column, "")
        }

    /** A SupportSQLiteDatabase that runs a migration's statements on [connection] (the only call a migration here makes). */
    private fun asSupportDatabase(connection: Connection): SupportSQLiteDatabase =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SupportSQLiteDatabase::class.java)) { _, method, args ->
            if (method.name == "execSQL" && args?.size == 1) {
                connection.createStatement().use { it.execute(args[0] as String) }
                null
            } else {
                throw UnsupportedOperationException("a migration called ${method.name}")
            }
        } as SupportSQLiteDatabase

    /** PRAGMA table_info as Room's TableInfo reads it: per column its type, NOT NULL, default and key position. */
    private fun columns(connection: Connection, table: String): Map<String, List<Any?>> =
        connection.createStatement().use { st ->
            st.executeQuery("PRAGMA table_info(`$table`)").use { rs ->
                buildMap {
                    while (rs.next()) {
                        put(rs.getString("name"), listOf(rs.getString("type").uppercase(), rs.getInt("notnull"), rs.getString("dflt_value"), rs.getInt("pk")))
                    }
                }
            }
        }

    /** The one row [sql] reads, each column as text. */
    private fun row(connection: Connection, sql: String): List<String?> = connection.createStatement().use { st ->
        st.executeQuery(sql).use { rs ->
            assertTrue(rs.next())
            (1..rs.metaData.columnCount).map { rs.getString(it) }
        }
    }

    /**
     * A database of [version] with one event and one contact in it ([events], [contacts]: more columns of that version, with
     * their values), migrated to the current one as Room does it, step by step: both tables must then be as Room creates them.
     */
    private fun migrated(version: Int, events: Map<String, String> = emptyMap(), contacts: Map<String, String> = emptyMap(), check: (Connection) -> Unit) {
        fun insert(table: String, values: Map<String, String>) = "INSERT INTO $table (${values.keys.joinToString()}) VALUES (${values.values.joinToString()})"
        DriverManager.getConnection("jdbc:sqlite::memory:").use { old ->
            old.createStatement().use { st ->
                st.execute(createTable(EVENTS, version))
                st.execute(createTable(CONTACTS, version))
                st.execute(insert(EVENTS, mapOf(
                    "account_name" to "'made-up@example.test'", "proton_calendar_id" to "'cal'", "proton_event_id" to "'evt'",
                    "android_event_id" to "42", "last_modified" to "5", "shared_fingerprint" to "'abc'"
                ) + events))
                st.execute(insert(CONTACTS, mapOf(
                    "account_name" to "'made-up@example.test'", "proton_contact_id" to "'c-1'", "android_raw_contact_id" to "43",
                    "last_modified" to "6", "server_fn" to "'Sample Person'", "server_labels" to "'g-1'"
                ) + contacts))
            }
            for (from in version until CURRENT) STEPS.getValue(from).migrate(asSupportDatabase(old))
            for (table in listOf(EVENTS, CONTACTS)) {
                val fresh = DriverManager.getConnection("jdbc:sqlite::memory:").use { new ->
                    new.createStatement().use { it.execute(generatedCreateTable(table)) }
                    columns(new, table)
                }
                assertEquals("$table from $version", fresh, columns(old, table))
            }
            // What was there stays.
            assertEquals(listOf("42", "5", "abc"), row(old, "SELECT android_event_id, last_modified, shared_fingerprint FROM $EVENTS"))
            assertEquals(listOf("43", "6", "Sample Person", "g-1"), row(old, "SELECT android_raw_contact_id, last_modified, server_fn, server_labels FROM $CONTACTS"))
            check(old)
        }
    }

    /** The records of version 16, as a test phone holds them. */
    private val records = mapOf("guest_fingerprint" to "'g'", "reminders_cleared" to "1", "personal_baseline" to "'1:15||'")

    @Test
    fun `version 15, as released, migrated to 18 holds exactly the columns Room creates, and what is not known stays so`() {
        migrated(15) { db ->
            // Not known: the collision guard asks unless the phone's guests are the ones Proton lists. Not cleared: the
            // download treats Proton's null as the calendar's defaults, as before. Not known: an invitation's answer goes alone
            // and the download leaves the phone's part, until recorded. No update went without an answer: a change on both
            // sides asks, as before.
            assertEquals(
                listOf(null, "0", null, null),
                row(db, "SELECT guest_fingerprint, reminders_cleared, personal_baseline, update_sent FROM $EVENTS")
            )
            // Nor one of the contact.
            assertNull(row(db, "SELECT sent_cards FROM $CONTACTS").single())
        }
    }

    @Test
    fun `version 16, on the test phones, keeps its three records`() {
        migrated(16, events = records) { db ->
            assertEquals(
                listOf("g", "1", "1:15||", null),
                row(db, "SELECT guest_fingerprint, reminders_cleared, personal_baseline, update_sent FROM $EVENTS")
            )
            assertNull(row(db, "SELECT sent_cards FROM $CONTACTS").single())
        }
    }

    @Test
    fun `version 17, which has the contacts' column alone, gets the events' one and keeps that record`() {
        migrated(17, events = records, contacts = mapOf("sent_cards" to "'made-up digest'")) { db ->
            assertNull(row(db, "SELECT update_sent FROM $EVENTS").single())
            assertEquals("made-up digest", row(db, "SELECT sent_cards FROM $CONTACTS").single())
        }
    }

    @Test
    fun `the database is at 18 and every step from 1 on is written and registered, in order`() {
        val db = File("src/main/java/me/proton/sync/db/SyncDatabase.kt").readText()
        val version = Regex("version = (\\d+),").find(db)!!.groupValues[1].toInt()
        assertEquals(CURRENT, version)
        val steps = Regex("val MIGRATION_(\\d+)_(\\d+) = object : Migration\\((\\d+), (\\d+)\\)").findAll(db).map { m ->
            val (a, b, c, d) = m.destructured
            assertEquals(a, c)
            assertEquals(b, d)
            a.toInt() to b.toInt()
        }.toList()
        assertEquals((1 until version).map { it to it + 1 }, steps)
        val module = File("src/main/java/me/proton/sync/di/AppModule.kt").readText()
        val registered = Regex("SyncDatabase\\.MIGRATION_(\\d+)_(\\d+)").findAll(module).map { m ->
            m.groupValues[1].toInt() to m.groupValues[2].toInt()
        }.toList()
        assertEquals(steps, registered)
        assertTrue(db.contains("ALTER TABLE calendar_event_sync ADD COLUMN guest_fingerprint TEXT"))
        assertTrue(db.contains("ALTER TABLE calendar_event_sync ADD COLUMN reminders_cleared INTEGER NOT NULL DEFAULT 0"))
        assertTrue(db.contains("ALTER TABLE calendar_event_sync ADD COLUMN personal_baseline TEXT"))
        // One each in the two steps made beside each other, never both in one.
        fun step(from: Int) = db.substringAfter("Migration($from, ${from + 1}) {").substringBefore("\n        }\n")
        assertEquals(listOf("ALTER TABLE contact_sync ADD COLUMN sent_cards TEXT"), Regex("ALTER TABLE [^\"]+").findAll(step(16)).map { it.value }.toList())
        assertEquals(listOf("ALTER TABLE calendar_event_sync ADD COLUMN update_sent TEXT"), Regex("ALTER TABLE [^\"]+").findAll(step(17)).map { it.value }.toList())
        val entity = File("src/main/java/me/proton/sync/db/entities/CalendarEventSyncEntity.kt").readText()
        assertTrue(entity.contains("@ColumnInfo(name = \"guest_fingerprint\") val guestFingerprint: String? = null"))
        assertTrue(entity.contains("@ColumnInfo(name = \"reminders_cleared\", defaultValue = \"0\") val remindersCleared: Boolean = false"))
        assertTrue(entity.contains("@ColumnInfo(name = \"personal_baseline\") val personalBaseline: String? = null"))
        assertTrue(entity.contains("@ColumnInfo(name = \"update_sent\") val updateSent: String? = null"))
        assertTrue(db.contains("ALTER TABLE contact_sync ADD COLUMN sent_cards TEXT"))
        val contact = File("src/main/java/me/proton/sync/db/entities/ContactSyncEntity.kt").readText()
        assertTrue(contact.contains("@ColumnInfo(name = \"sent_cards\") val sentCards: String? = null"))
    }
}
