package me.proton.sync.calendar

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import me.proton.sync.SyncLog
import me.proton.sync.api.models.CalendarEventDetail
import java.io.File
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * What a run that fetches a whole calendar has fetched so far, so that the next one goes on there when it is cut off (2.3.4,
 * B-146). The events are written to the phone only once the whole calendar is here, because a series has to come before its
 * changed occurrences. A run Android or the phone's maker ended after eight of nine thousand events therefore began at the
 * first one again, and on a phone that ends it every time a large calendar never arrived.
 *
 * The answers are kept as Proton sent them (their contents encrypted) in the app's own folder that no backup copies, for three
 * days after the last of them at most, and are deleted as soon as a run brought the calendar to the phone. [Kept.cursor] is the calendar's counter
 * from before the first of them was fetched: what changed since then is fetched again (CalendarChanges).
 */
internal class CalendarDownloads(private val root: File, private val now: () -> Long = System::currentTimeMillis) {

    class Kept(private val dir: File, val cursor: String, private val now: () -> Long = System::currentTimeMillis) {
        /** The events kept, the newest of each. A part that does not read (the phone went off while it was written) is left out. */
        fun events(): Map<String, CalendarEventDetail> {
            val out = LinkedHashMap<String, CalendarEventDetail>()
            for (part in parts(dir)) try {
                val list: List<CalendarEventDetail>? = GZIPInputStream(part.inputStream()).reader().use { gson.fromJson(it, listType) }
                list?.forEach { out[it.id] = it }
            } catch (e: Exception) {
                SyncLog.w(TAG, "A part of an unfinished calendar download does not read and is fetched again: ${e.javaClass.simpleName}")
            }
            return out
        }

        /** Keeps [events] too. Never fails the run: without them the next one only has more to fetch. */
        fun add(events: List<CalendarEventDetail>) {
            if (events.isEmpty()) return
            try {
                val number = (parts(dir).lastOrNull()?.name?.substringBefore('.')?.toIntOrNull() ?: 0) + 1
                val unfinished = File(dir, "$number.new")
                GZIPOutputStream(unfinished.outputStream()).writer().use { gson.toJson(events, listType, it) }
                if (!unfinished.renameTo(File(dir, "$number$PART"))) unfinished.delete()
                // It goes on: the days it is kept count from now.
                val start = File(dir, "$START.new").apply { writeText("$cursor\n${now()}") }
                if (!start.renameTo(File(dir, START))) start.delete()
            } catch (e: Exception) {
                SyncLog.w(TAG, "Could not keep a part of a calendar download: ${e.javaClass.simpleName}")
            }
        }
    }

    /** What an unfinished run left of the calendar, or null. */
    fun kept(accountName: String, calendarId: String): Kept? = quietly {
        val dir = folder(accountName, calendarId)
        val lines = File(dir, START).takeIf { it.isFile }?.readLines() ?: return@quietly null
        val since = lines.getOrNull(1)?.toLongOrNull()
        if (lines[0].isBlank() || since == null || now() - since !in 0..KEEP_MILLIS) {
            dir.deleteRecursively()
            null
        } else Kept(dir, lines[0], now)
    }

    /** A new download of the calendar, whose counter was [cursor] before it; what an older one left goes. */
    fun begin(accountName: String, calendarId: String, cursor: String): Kept? = quietly {
        val dir = folder(accountName, calendarId)
        dir.deleteRecursively()
        if (!dir.mkdirs()) return@quietly null
        File(dir, START).writeText("$cursor\n${now()}")
        Kept(dir, cursor, now)
    }

    /** The calendar is on the phone, or gone: nothing of it is kept. */
    fun drop(accountName: String, calendarId: String) {
        quietly { folder(accountName, calendarId).takeIf { it.exists() }?.deleteRecursively() }
    }

    /** Nothing is kept of any calendar of the account. */
    fun dropAccount(accountName: String) {
        quietly { File(root, hash(accountName)).takeIf { it.exists() }?.deleteRecursively() }
    }

    /** Nothing is kept of accounts that are not among [accountNames], this app's on the phone. */
    fun dropOthers(accountNames: Collection<String>) {
        val here = accountNames.mapTo(HashSet()) { hash(it) }
        quietly { root.listFiles().orEmpty().filter { it.name !in here }.forEach { it.deleteRecursively() } }
    }

    /** Downloads nobody went on with for [KEEP_MILLIS] go, those of accounts and calendars that are gone among them. */
    fun dropOld() {
        quietly {
            for (account in root.listFiles().orEmpty()) {
                for (calendar in account.listFiles().orEmpty()) {
                    val since = File(calendar, START).takeIf { it.isFile }?.readLines()?.getOrNull(1)?.toLongOrNull()
                    if (since == null || now() - since !in 0..KEEP_MILLIS) calendar.deleteRecursively()
                }
                if (account.listFiles().isNullOrEmpty()) account.delete()
            }
        }
    }

    private fun folder(accountName: String, calendarId: String) = File(File(root, hash(accountName)), hash(calendarId))

    private fun <T> quietly(what: () -> T?): T? = try {
        what()
    } catch (e: Exception) {
        SyncLog.w(TAG, "The folder of unfinished calendar downloads: ${e.javaClass.simpleName}")
        null
    }

    companion object {
        private const val TAG = "CalendarSync"
        private const val START = "start"
        private const val PART = ".gz"
        const val KEEP_MILLIS = 3L * 24 * 3600 * 1000
        /** Calendars of more events are kept: a smaller one is quicker fetched again. Changed by the simulation of whole syncs alone. */
        @Volatile var worthKeeping = 200
        private val gson = Gson()
        private val listType = object : TypeToken<List<CalendarEventDetail>>() {}.type

        private fun parts(dir: File): List<File> =
            dir.listFiles { f -> f.name.endsWith(PART) }.orEmpty().sortedBy { it.name.substringBefore('.').toIntOrNull() ?: 0 }

        /** A folder name that tells neither the account nor the calendar. */
        private fun hash(text: String): String =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).take(16).joinToString("") { "%02x".format(it) }

        /** The app's own, in the folder no backup and no new phone gets (REG-T07); null where the phone gives none. */
        fun of(context: android.content.Context): CalendarDownloads? = try {
            CalendarDownloads(File(context.noBackupFilesDir, "calendar-downloads"))
        } catch (e: Exception) {
            null
        }
    }
}
