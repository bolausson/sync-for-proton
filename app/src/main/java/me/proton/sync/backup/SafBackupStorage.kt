package me.proton.sync.backup

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import androidx.preference.PreferenceManager
import me.proton.sync.LogNames
import me.proton.sync.SyncLog
import me.proton.sync.SyncPreferences
import java.io.OutputStream

/**
 * Thin wrapper over a persisted Storage Access Framework *tree* URI — the
 * user-chosen folder the data-backup feature writes into.
 *
 * Unlike the single-file SAF used by the `.sppbackup` export (CreateDocument,
 * one-shot grant), this persists a *tree* permission via
 * [android.content.ContentResolver.takePersistableUriPermission] so a background
 * [BackupScheduleWorker] can create subfolders + files unattended, surviving reboot
 * and process death. SAF exposes no validity API, so [hasValidPermission] re-checks
 * the live persisted grants and every write path catches SecurityException.
 */
object SafBackupStorage {

    private const val TAG = "SafBackup"

    /** Run folder / encrypted-run file name prefix (timestamped, lexicographically sortable). */
    const val RUN_PREFIX = "proton-backup-"

    const val ICS_MIME = "text/calendar"
    const val VCF_MIME = "text/x-vcard"
    const val GPG_MIME = "application/pgp-encrypted"

    private fun prefs(context: Context) = PreferenceManager.getDefaultSharedPreferences(context)

    fun savedTreeUri(context: Context): Uri? =
        prefs(context).getString(SyncPreferences.KEY_BACKUP_FOLDER_URI, null)?.let { Uri.parse(it) }

    /** Persist the freshly-picked tree URI + write grant, and remember it in prefs. */
    fun persist(context: Context, uri: Uri) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        context.contentResolver.takePersistableUriPermission(uri, flags)
        prefs(context).edit().putString(SyncPreferences.KEY_BACKUP_FOLDER_URI, uri.toString()).apply()
    }

    /** True only if a folder is set AND we still hold a live write grant for it. */
    fun hasValidPermission(context: Context): Boolean {
        val uri = savedTreeUri(context) ?: return false
        return context.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isWritePermission }
    }

    /** Best-effort human label for the chosen folder (decoded document-id tail). */
    fun displayPath(context: Context): String? {
        val uri = savedTreeUri(context) ?: return null
        val docId = try { DocumentsContract.getTreeDocumentId(uri) } catch (_: Exception) { null }
        return docId?.substringAfterLast(':')?.ifBlank { docId } ?: uri.lastPathSegment ?: uri.toString()
    }

    private fun rootDir(context: Context): DocumentFile? =
        savedTreeUri(context)?.let { DocumentFile.fromTreeUri(context, it) }

    /** Create (replacing any same-named) a child run directory. Null on failure. */
    fun createRunDir(context: Context, name: String): DocumentFile? {
        val root = rootDir(context) ?: return null
        root.findFile(name)?.delete()
        return root.createDirectory(name)
    }

    /** Write a single child file at the tree root (used for an encrypted single-file run). */
    fun writeRootFile(context: Context, name: String, mime: String, content: (OutputStream) -> Unit): Boolean {
        val root = rootDir(context) ?: return false
        root.findFile(name)?.delete()
        return writeFile(root, name, mime, opener(context), content)
    }

    private fun opener(context: Context): (DocumentFile) -> OutputStream? = { context.contentResolver.openOutputStream(it.uri, "wt") }

    /** A file [name] in [dir] with what [content] writes, or none: whatever ends the writing, a part of it never stays. */
    internal fun writeFile(
        dir: DocumentFile, name: String, mime: String, open: (DocumentFile) -> OutputStream?, content: (OutputStream) -> Unit,
    ): Boolean {
        var file: DocumentFile? = null
        var whole = false
        try {
            // SAF providers derive the extension from `mime` and append it to the display
            // name. Pass the *base* name (no extension) so providers that append
            // unconditionally (e.g. Samsung's) produce "X.gpg", not "X.gpg.gpg".
            val baseName = name.substringBeforeLast('.', name)
            file = dir.createFile(mime, baseName) ?: return false
            whole = open(file)?.use { content(it); it.flush(); true } ?: false
        } catch (e: BackupSpool.Failed) {
            throw e // not the folder's fault, and said as that
        } catch (e: SecurityException) {
            SyncLog.e(TAG, writeFailedLine("Permission lost writing", name, e))
        } catch (e: Exception) {
            SyncLog.e(TAG, writeFailedLine("Failed writing", name, e))
        } finally {
            // Don't leave a zero-byte/partial orphan if the stream couldn't open or write.
            if (!whole) try { file?.delete() } catch (_: Exception) {}
        }
        return whole
    }

    /**
     * The line for a file [name] that could not be written ([what] happened, [e] why). A calendar's file is named after the
     * calendar, so its name, and the exception's message that can quote its path, only with Verbose logging (LogNames;
     * 2.2.10, review finding F4 of B-117); the other files' names say nothing about the user.
     */
    internal fun writeFailedLine(what: String, name: String, e: Exception): String {
        if (!name.endsWith(".ics")) return "$what $name: ${e.javaClass.simpleName} ${e.message}"
        val detail = if (LogNames.shown()) "${e.javaClass.simpleName} ${e.message}" else e.javaClass.simpleName
        return "$what a calendar's file${LogNames.named(name)}: $detail"
    }

    private fun mimeFor(fileName: String): String = when {
        fileName.endsWith(".vcf") -> VCF_MIME
        fileName.endsWith(".ics") -> ICS_MIME
        fileName.endsWith(".gpg") -> GPG_MIME
        else -> "application/octet-stream"
    }

    /**
     * Create [runDirName] under the tree root and write into it what [files] hands over: the path and the content of each file,
     * one after the other. A path of the form `"<subdir>/<name>"` is placed in a created subdirectory (e.g. one per account);
     * a bare name lands at the run-dir root. Returns true only if every file wrote, and there was one.
     */
    fun writeRun(context: Context, runDirName: String, files: (put: (path: String, content: (OutputStream) -> Unit) -> Unit) -> Unit): Boolean {
        val dir = createRunDir(context, runDirName) ?: return false
        return writeInto(dir, opener(context), files)
    }

    internal fun writeInto(
        dir: DocumentFile, open: (DocumentFile) -> OutputStream?, files: (put: (path: String, content: (OutputStream) -> Unit) -> Unit) -> Unit,
    ): Boolean {
        val subdirs = HashMap<String, DocumentFile>()
        var written = 0
        var allOk = true
        var ended = false
        try {
            files { path, content ->
                if (!allOk) return@files
                val slash = path.indexOf('/')
                val sub = if (slash >= 0) path.substring(0, slash) else ""
                val fileName = if (slash >= 0) path.substring(slash + 1) else path
                // If a subdirectory can't be created, fail the run — never silently dump the file
                // at the run root (that would corrupt the per-account structure).
                val targetDir: DocumentFile? =
                    if (sub.isEmpty()) dir
                    else subdirs[sub] ?: dir.createDirectory(sub)?.also { subdirs[sub] = it }
                if (targetDir != null && writeFile(targetDir, fileName, mimeFor(fileName), open, content)) written++ else allOk = false
            }
            ended = true
        } finally {
            // All-or-nothing: don't leave a partial run on disk. A partial run would consume a
            // retention slot and could cause a good older backup to be pruned.
            if (!ended || !allOk || written == 0) try { dir.delete() } catch (_: Exception) {}
        }
        return allOk && written > 0
    }

    /** What the name of a run ends in that could not read everything (2.2.12), before a file's extension. */
    const val INCOMPLETE_SUFFIX = "-incomplete"

    /**
     * Which of the runs [names] go when [keep] are to stay, after a [complete] run or an incomplete one ([INCOMPLETE_SUFFIX]): the last [keep] of either
     * kind stay, and beside them the last [keep] complete ones, after an incomplete run every complete one. So an incomplete run deletes no complete one
     * (2.2.12): a cause that stayed, the same event that cannot be read every week, had pushed the complete ones out one by one. And whoever has only
     * incomplete ones for weeks still has as many to go back to as they chose. Runs of 2.2.11 and older carry no mark and count as complete.
     */
    internal fun toPrune(names: List<String>, keep: Int, complete: Boolean): List<String> {
        val runs = names.filter { it.startsWith(RUN_PREFIX) }.sorted()
        val whole = runs.filterNot { it.substringBefore('.').contains(INCOMPLETE_SUFFIX) }
        val stay = (runs.takeLast(keep) + if (complete) whole.takeLast(keep) else whole).toSet()
        return runs.filterNot { it in stay }
    }

    /** Delete the backup runs [toPrune] names: timestamped subfolders (unencrypted) and `proton-backup-*.gpg` files (encrypted). */
    fun pruneOldRuns(context: Context, keep: Int, complete: Boolean) {
        val root = rootDir(context) ?: return
        val files = root.listFiles().toList()
        val old = toPrune(files.mapNotNull { it.name }, keep, complete).toSet()
        for (run in files) {
            val name = run.name // read before the deletion: a deleted one has none
            if (name in old && run.delete()) SyncLog.i(TAG, "Pruned old backup $name")
        }
    }

    /** [name], a run's file or folder, as an incomplete one is named: the mark before a file's extension. Null when it carries the mark. */
    internal fun incompleteName(name: String): String? =
        if (name.substringBefore('.').contains(INCOMPLETE_SUFFIX)) null
        else name.substringBefore('.') + INCOMPLETE_SUFFIX + name.removePrefix(name.substringBefore('.'))

    /** Names the run [runName] incomplete: the app ended while it was written, so half of it may be all there is. Nothing is deleted. */
    fun markIncomplete(context: Context, runName: String) {
        val run = rootDir(context)?.listFiles()?.firstOrNull { it.name?.substringBefore('.') == runName } ?: return
        val marked = incompleteName(run.name ?: return) ?: return
        val done = try { run.renameTo(marked) } catch (e: Exception) { false }
        SyncLog.i(TAG, "The app ended while $runName was written; ${if (done) "it is named incomplete now" else "it could not be renamed"}")
    }
}
