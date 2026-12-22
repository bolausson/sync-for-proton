package me.proton.sync.backup

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.provider.DocumentsContract
import me.proton.sync.SyncLog
import java.io.File
import java.io.IOException
import java.io.OutputStream

/**
 * The file a copy of the phone's contacts or events is saved in (PhoneCopyWriter, 2.2.10): the document the user named in
 * the system's save dialog, which has made it, empty, or found it there and had the user agree to replace it. A file that
 * is no copy would be taken for one on the day it is needed, and one that takes the place of a good copy must be better:
 *  - The copy is made in a file of the app's own first (in its cache). Only when it is whole does the document get it. So a
 *    phone that cannot be read, or has nothing to save, leaves an earlier copy as it was, and an empty document goes.
 *  - A document this wrote into and could not finish is removed. So is one Android ended the app over (the user swiped it
 *    away, say): its address is kept on disk while it is written, the next start removes it ([cleanUp]), and the recovery
 *    screen says that there is no copy ([unfinished]).
 */
internal object PhoneCopyFile {

    private const val TAG = "PhoneCopy"

    /** What a file holds. [key]: its name on disk, for one that was not finished. */
    enum class Kind(val key: String) { CONTACTS("contacts"), EVENTS("events") }

    /** What is in a saved file, and whether it is larger than Proton takes ([PhoneCopySize]). */
    class Saved(val written: Int, val failed: Int, val tooLargeForProton: Boolean)

    /** The preferences of the recovery state (recovery.RecoveryNotice), gone with it. */
    const val PREFS = "data_recovery"

    /** The document being written, of which [Kind], and whether anything of it was written yet. */
    private const val KEY_FILE = "copy_file"
    private const val KEY_KIND = "copy_kind"
    private const val KEY_BEGUN = "copy_begun"

    /** The [Kind]s whose last copy was not finished. */
    private const val KEY_UNFINISHED = "copy_unfinished"

    /** The app's own file of a copy, in this directory of its cache. */
    private const val DIRECTORY = "phone_copy"

    /** Writes the contacts, or the events, into [file], the contacts with their photos as large as Proton allows. */
    suspend fun write(writer: PhoneCopyWriter, kind: Kind, file: File): PhoneCopyWriter.Written = when (kind) {
        Kind.CONTACTS -> PhoneCopySize.fitting { photos, limit ->
            file.outputStream().use { writer.writeContacts(PhoneCopySize.Limited(it, limit), photos) }
        }
        Kind.EVENTS -> file.outputStream().use { writer.writeEvents(it) }
    }

    /**
     * Saves a copy of the phone's contacts or events in [document]. Returns how many are in it, none where there was nothing
     * to save, and throws what kept it from being a copy. Calls the document's provider, so never on the main thread, and
     * one at a time (settings.RecoveryWork).
     */
    suspend fun save(context: Context, document: Uri, kind: Kind): Saved {
        // It may be the very document the last one was cut short in. Not for ever: its provider may not answer.
        cleaning?.join(CLEAN_UP_MS)
        val prefs = prefs(context)
        val copy = File(File(context.cacheDir, DIRECTORY).apply { mkdirs() }, kind.key)
        // The permission the save dialog gave would end with the app, and with it the way to remove a broken file.
        val kept = permission(context) { takePersistableUriPermission(document, MODES) }
        prefs.edit().putString(KEY_FILE, "$document").putString(KEY_KIND, kind.key).remove(KEY_BEGUN)
            .putStringSet(KEY_UNFINISHED, unfinished(prefs) - kind.key).commit()
        try {
            val written = save(
                write = { write(PhoneCopyWriter(context), kind, copy) },
                // "wt": a file the user replaces is emptied first, or the end of a longer one would stay.
                open = { context.contentResolver.openOutputStream(document, "wt") },
                begun = { prefs.edit().putBoolean(KEY_BEGUN, true).commit() },
                fill = { out -> copy.inputStream().use { it.copyTo(out) } },
                remove = { begun -> remove(context, document, begun) },
            )
            return Saved(written.written, written.failed, PhoneCopySize.tooLargeForProton(copy.length(), written.written, kind == Kind.EVENTS))
        } finally {
            copy.delete()
            prefs.edit().remove(KEY_FILE).remove(KEY_KIND).remove(KEY_BEGUN).commit()
            if (kept) permission(context) { releasePersistableUriPermission(document, MODES) }
        }
    }

    /**
     * [save] with the calls to Android passed in, so that the rule is tested without it: [write] makes the copy, [open]
     * opens the document, which empties it, [begun] notes that it is no longer what it was, [fill] writes the copy into it,
     * and [remove] takes it away where it is no copy, with whether it was opened: one that was not may be a good copy still.
     */
    internal suspend fun save(
        write: suspend () -> PhoneCopyWriter.Written,
        open: () -> OutputStream?,
        begun: () -> Unit,
        fill: (OutputStream) -> Unit,
        remove: (begun: Boolean) -> Unit,
    ): PhoneCopyWriter.Written {
        var opened = false
        var isCopy = false
        try {
            val written = write()
            if (written.written > 0) {
                // Closed before it counts: a provider can refuse the last bytes as late as that.
                (open() ?: throw IOException("the file does not open")).use {
                    opened = true
                    begun()
                    fill(it)
                }
                isCopy = true
            }
            return written
        } finally {
            if (!isCopy) remove(opened)
        }
    }

    /**
     * At every start of the app: what a copy left that Android ended the app over goes, the app's own file and the document
     * (one not begun only when it is empty), and the screen can say so ([unfinished]). Nothing else, and mostly nothing: one
     * look at the preferences. The document's provider is called off the main thread.
     */
    fun cleanUp(context: Context) {
        val prefs = prefs(context)
        val document = prefs.getString(KEY_FILE, null) ?: return
        val begun = prefs.getBoolean(KEY_BEGUN, false)
        prefs.edit().remove(KEY_FILE).remove(KEY_KIND).remove(KEY_BEGUN)
            .putStringSet(KEY_UNFINISHED, unfinished(prefs) + listOfNotNull(prefs.getString(KEY_KIND, null))).commit()
        SyncLog.w(TAG, "The app ended while a copy of the phone's ${prefs.getStringSet(KEY_UNFINISHED, null)?.joinToString()} was saved: there is none")
        File(context.cacheDir, DIRECTORY).deleteRecursively()
        cleaning = Thread({
            val uri = Uri.parse(document)
            remove(context, uri, begun)
            permission(context) { releasePersistableUriPermission(uri, MODES) }
        }, "phone-copy-clean-up").apply { start() }
    }

    /** What [cleanUp] still does at this start of the app, and how long the next copy waits for it. */
    @Volatile
    private var cleaning: Thread? = null
    private const val CLEAN_UP_MS = 10_000L

    /** Which kinds' last copy was not finished ([cleanUp]), until another one of the kind is saved. */
    fun unfinished(context: Context): Set<Kind> = unfinished(prefs(context)).let { keys -> Kind.values().filterTo(HashSet()) { it.key in keys } }

    private fun unfinished(prefs: SharedPreferences): Set<String> = prefs.getStringSet(KEY_UNFINISHED, null).orEmpty()

    private fun prefs(context: Context): SharedPreferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private const val MODES = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

    /** Not every provider gives a permission that lasts: false then, and the document stays if Android ends the app. */
    private fun permission(context: Context, change: android.content.ContentResolver.() -> Unit): Boolean = try {
        context.contentResolver.change()
        true
    } catch (e: Exception) {
        SyncLog.d(TAG, "The permission for a picked file does not last: ${e.javaClass.simpleName}")
        false
    }

    /**
     * Removes [document], which is no copy: one that was written into ([begun]) whatever is in it, any other only when it is
     * empty, as the save dialog made it. Not every provider removes a file, and one that fails costs nothing but this: the
     * user reads that nothing was saved.
     */
    private fun remove(context: Context, document: Uri, begun: Boolean) {
        val resolver = context.contentResolver
        val done = try {
            when {
                !begun && !PickedExportFile.mayRemove(PickedExportFile.sizeOf(resolver, document)) -> "stays as it was, with what it holds"
                DocumentsContract.deleteDocument(resolver, document) -> "is removed again"
                else -> "stays: its provider did not remove it"
            }
        } catch (e: Exception) {
            "stays: ${e.javaClass.simpleName}"
        }
        SyncLog.i(TAG, "The file of a copy that was not made $done")
    }
}
