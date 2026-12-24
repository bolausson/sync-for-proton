package me.proton.sync.backup

import android.provider.CalendarContract.Calendars
import android.provider.ContactsContract.Groups
import android.provider.ContactsContract.RawContacts
import me.proton.sync.RemoteDeletionGuard
import me.proton.sync.contacts.ContactUploadRefusals
import me.proton.sync.contacts.FakePrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.File
import java.io.OutputStream
import java.lang.reflect.Modifier

/**
 * What no JVM test can run of the phone's copy (PhoneCopyWriter, 2.2.10), held in its sources: it reads the phone's
 * contacts and calendar storage and nothing that is gone with the lost key, and changes neither storage.
 */
class PhoneCopyWiringTest {

    private fun source(path: String) = File("src/main/java/me/proton/sync/$path").readText().replace("\r\n", "\n")

    /** Without comments, which name what the code leaves alone. */
    private fun code(path: String) = source(path).replace(Regex("/\\*[\\s\\S]*?\\*/"), "").replace(Regex("(?m)^\\s*//.*$"), "")

    private val files = listOf("Chunks", "Contacts", "Events", "Unsynced", "Writer").map { "backup/PhoneCopy$it.kt" }

    @Test
    fun `the screen calls three functions and reads what they counted`() {
        val members = PhoneCopyWriter::class.java.declaredMethods.filter { Modifier.isPublic(it.modifiers) && !it.isSynthetic && '$' !in it.name }
        assertEquals(setOf("writeContacts", "writeEvents", "unsynced"), members.map { it.name }.toSet())
        assertEquals(OutputStream::class.java, members.first { it.name == "writeEvents" }.parameterTypes.first())
        val written = PhoneCopyWriter.Written(3, 1)
        assertEquals(3 to 1, written.written to written.failed)
        val unsynced = PhoneCopyWriter.Unsynced(contacts = 2, events = 5, onlyHere = true)
        assertEquals(Triple(2, 5, true), Triple(unsynced.contacts, unsynced.events, unsynced.onlyHere))
        val writer = code("backup/PhoneCopyWriter.kt")
        assertTrue(writer.contains("class PhoneCopyWriter(private val context: Context) {"))
        assertTrue(writer.contains("suspend fun unsynced(): Unsynced = withContext(Dispatchers.IO) {"))
        // The screen and the debug verb write the files through one function, and no other.
        for (file in listOf("backup/PhoneCopyDebug.kt", "settings/RecoveryWork.kt")) {
            assertFalse(file, code(file).contains("writeContacts(") || code(file).contains("writeEvents("))
        }
        assertTrue(code("backup/PhoneCopyDebug.kt").contains("PhoneCopyFile.write(writer, kind, file)"))
    }

    @Test
    fun `the contacts and the events are counted each for itself`() {
        // Without the calendar permission, which many who sync contacts alone have declined, the contacts still count.
        val writer = code("backup/PhoneCopyWriter.kt").replace(Regex("\\s+"), " ")
        assertTrue(writer.contains("counted(\"contacts\", ProtonSyncApp.ACCOUNT_TYPE_ADDRESS_BOOK, SyncConstants.AUTHORITY_CONTACTS, ::unsyncedContacts)"))
        assertTrue(writer.contains("counted(\"events\", ProtonSyncApp.ACCOUNT_TYPE, SyncConstants.AUTHORITY_CALENDAR, ::unsyncedEvents)"))
        assertTrue(writer.contains("Unsynced(contacts?.unsent, events?.unsent, onlyHere, noContacts = contacts?.items == 0, noEvents = events?.items == 0)"))
        // One that cannot be read counts as none only where nothing of it is synced, and Android knows the accounts.
        assertTrue(writer.contains("val off = accounts.isNotEmpty() && accounts.none { ContentResolver.getSyncAutomatically(it, authority) }"))
        assertTrue(writer.contains("if (off) PhoneCopyUnsynced.NOTHING else null"))
    }

    @Test
    fun `nothing of it needs the database, a session, a key or the network`() {
        for (file in files) {
            val code = code(file)
            for (gone in listOf(
                "SyncDatabase", "Dao", "me.proton.sync.db", "me.proton.sync.crypto", "me.proton.sync.api", "SecureStorage", "KeyManager",
                "AccountSessionManager", "ApiClient", "EntryPoint", "@Inject", "Retrofit", "OkHttp",
            )) {
                assertFalse("$file: $gone", code.contains(gone))
            }
        }
    }

    @Test
    fun `it writes to neither storage and opens photos for reading`() {
        for (file in files) {
            val code = code(file)
            for (write in listOf(".update(", ".insert(", ".delete(", "applyBatch", "bulkInsert", "asCallerSyncAdapter", "ContentValues", "openOutputStream", "requestSync", ".edit()")) {
                assertFalse("$file: $write", code.contains(write))
            }
        }
        val writer = code("backup/PhoneCopyWriter.kt")
        assertEquals(1, Regex("openAssetFileDescriptor\\([^\\n]*, \"r\"\\)").findAll(writer).count())
        assertEquals(1, writer.split("openAssetFileDescriptor").size - 1)
    }

    @Test
    fun `it reads the live rows of both of the app's account types, and every row for what is not on Proton yet`() {
        val writer = code("backup/PhoneCopyWriter.kt")
        assertTrue(writer.contains("IN ('\${ProtonSyncApp.ACCOUNT_TYPE_ADDRESS_BOOK}', '\${ProtonSyncApp.ACCOUNT_TYPE}')"))
        // One name for the column in the three tables read by it.
        assertEquals(setOf("account_type"), setOf(RawContacts.ACCOUNT_TYPE, Groups.ACCOUNT_TYPE, Calendars.ACCOUNT_TYPE))
        assertTrue(writer.contains("PhoneCopyContacts.COLUMNS, \"\$OURS AND \${RawContacts.DELETED} = 0\""))
        assertTrue(writer.contains("PhoneCopyEvents.COLUMNS, \"\${inCalendars(calendars.keys)} AND \${Events.DELETED} = 0\""))
        assertTrue(writer.contains("rows(RawContacts.CONTENT_URI, PhoneCopyUnsynced.CONTACT_COLUMNS, OURS)"))
        assertTrue(writer.contains("rows(Events.CONTENT_URI, PhoneCopyUnsynced.EVENT_COLUMNS, inCalendars(calendars.keys))"))
        // What no row says: the contacts kept here, the events held here, and what was deleted on Proton and stays here. A
        // storage that gives no answer is no "nothing".
        assertTrue(writer.contains("refused = accounts.flatMapTo(HashSet()) { ContactUploadRefusals.refusedIds(prefs, it) },"))
        assertTrue(writer.contains("byRule = accounts.flatMapTo(HashSet()) { ContactFilterStore.keptLocalIds(context, it) },"))
        assertTrue(writer.contains("held = accounts.flatMap { NewEventHoldStore.snapshot(prefs, it) },"))
        assertTrue(writer.contains("gone = accounts.flatMapTo(HashSet()) { RemoteDeletionGuard.unappliedIds(prefs, RemoteDeletionGuard.TYPE_CONTACTS, it) },"))
        // Of the events, those the user has let go are told from those that stay: the first go at the next sync.
        assertTrue(writer.contains(
            "RemoteDeletionGuard.pendingIds(prefs, RemoteDeletionGuard.TYPE_CALENDAR, it) + RemoteDeletionGuard.keptIds(prefs, RemoteDeletionGuard.TYPE_CALENDAR, it)"
        ))
        assertTrue(writer.contains("leaving = accounts.flatMapTo(HashSet()) { RemoteDeletionGuard.confirmedIds(prefs, RemoteDeletionGuard.TYPE_CALENDAR, it) },"))
        // And the contacts with a messenger entry, or in a group Proton does not have.
        assertTrue(writer.contains("own = contactsWithMore(contacts.mapTo(HashSet()) { it.id }),"))
        assertTrue(writer.contains("if (CalendarRowClaims.keptFor(it[Calendars.CAL_SYNC1]) != null) removed += id"))
        // What is switched off sends nothing, asked of Android as the syncs ask it: for contacts, the address book's account.
        assertTrue(writer.contains("off = books.filter { !ContentResolver.getSyncAutomatically(it, SyncConstants.AUTHORITY_CONTACTS) }.mapTo(HashSet()) { it.name },"))
        assertTrue(writer.contains("!ContentResolver.getSyncAutomatically(Account(it, ProtonSyncApp.ACCOUNT_TYPE), SyncConstants.AUTHORITY_CALENDAR)"))
        for ((adapter, authority) in listOf("contacts/ContactsSyncAdapter.kt" to "CONTACTS", "calendar/CalendarSyncAdapter.kt" to "CALENDAR")) {
            assertTrue(adapter, code(adapter).contains("if (!ContentResolver.getSyncAutomatically(account, SyncConstants.AUTHORITY_$authority)) {"))
        }
        // Contacts whose account Android does not name: their lists cannot be read, and nothing is claimed.
        assertTrue(writer.contains("if (books.isEmpty() && contacts.isNotEmpty()) throw IOException("))
        assertTrue(writer.contains("?: throw IOException("))
    }

    @Test
    fun `the settings' lists are read as the sync writes them`() {
        val prefs = FakePrefs()
        val name = "bob"
        ContactUploadRefusals.markRefused(prefs, name, 41L)
        RemoteDeletionGuard.addPending(prefs, RemoteDeletionGuard.TYPE_CONTACTS, name, setOf("kept"))
        RemoteDeletionGuard.keep(prefs, RemoteDeletionGuard.TYPE_CONTACTS, name)
        RemoteDeletionGuard.addPending(prefs, RemoteDeletionGuard.TYPE_CONTACTS, name, setOf("asked"))
        RemoteDeletionGuard.addPending(prefs, RemoteDeletionGuard.TYPE_CALENDAR, name, setOf("confirmed"))
        RemoteDeletionGuard.approve(prefs, RemoteDeletionGuard.TYPE_CALENDAR, name)
        assertEquals(setOf(41L), ContactUploadRefusals.refusedIds(prefs, name))
        // Kept, asked about, or confirmed and not carried out yet: on this phone, and not on Proton.
        assertEquals(setOf("kept", "asked"), RemoteDeletionGuard.unappliedIds(prefs, RemoteDeletionGuard.TYPE_CONTACTS, name))
        assertEquals(setOf("confirmed"), RemoteDeletionGuard.unappliedIds(prefs, RemoteDeletionGuard.TYPE_CALENDAR, name))
        // A contact a filter rule would take off the phone is still on Proton: another list, which is not asked.
        assertFalse(code("backup/PhoneCopyWriter.kt").contains("TYPE_CONTACTS_FILTER"))
    }

    @Test
    fun `the log gets counts, ids and kinds of failure`() {
        val interpolated = Regex("\\$\\{?([\\w.?]+)")
        val told = Regex("(?:SyncLog\\.[diwe]|trouble\\.with)\\(([\\s\\S]*?)\\)\\n").findAll(code("backup/PhoneCopyWriter.kt") + code("backup/PhoneCopyDebug.kt"))
            .flatMap { line -> interpolated.findAll(line.value).map { it.groupValues[1] } }.toSet()
        for (value in told) {
            assertFalse(value, Regex("title|name$|displayName|address|email|message|text|uid", RegexOption.IGNORE_CASE).containsMatchIn(value.removeSuffix("simpleName")))
        }
        assertTrue(told.toString(), told.size > 5)
    }

    @Test
    fun `the backup writes a single contact the same way`() {
        val builder = source("backup/ContactsBackupBuilder.kt")
        assertTrue(builder.contains("val one = VCardRepair.write(card)"))
        assertTrue(code("backup/PhoneCopyWriter.kt").contains("VCardRepair.write(PhoneCopyContacts.card(contact, rows, groups) { image(it, photos, trouble) })"))
    }

    @Test
    fun `the debug verb is reached through the debug command, and in the script`() {
        val activity = source("settings/SyncSettingsActivity.kt")
        assertTrue(activity.contains("\"phone_copy\" -> {\n                me.proton.sync.backup.PhoneCopyDebug.run(applicationContext, lifecycleScope, intent)\n                return\n"))
        val debug = code("backup/PhoneCopyDebug.kt")
        assertTrue(debug.contains("listOf(\"contacts\", \"events\", \"unsynced\")"))
        assertTrue(debug.contains("context.getExternalFilesDir(\"debug\")"))
        // In the recovery state too, where the settings screen makes room: the state the copy is for.
        assertTrue(File("src/debug/java/me/proton/sync/debug/DebugCommandActivity.kt").readText().contains("command == \"phone_copy\" && DataRecovery.active"))
        // The debug script is not part of the public source, whose build check runs these tests from app/ alone.
        val file = File("../tools/debug/sync-debug.sh")
        Assume.assumeTrue("no debug script in this source tree", file.exists())
        val script = file.readText()
        assertTrue(script.contains("phone-copy [contacts|events|unsynced]"))
        assertTrue(script.contains("contacts|events|unsynced) args+=(--es part \"\$2\") ;;"))
        assertTrue(script.contains("--es debug_command phone_copy \"\${args[@]}\""))
    }
}
