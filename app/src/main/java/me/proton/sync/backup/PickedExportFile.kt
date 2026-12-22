package me.proton.sync.backup

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import me.proton.sync.SyncLog

/**
 * The file a full export's picker created. The picker (ACTION_CREATE_DOCUMENT) creates it, empty, before the app asks
 * for the passphrase, so a passphrase prompt that closed without the export starting left an empty .sppbackup in the
 * chosen folder (Galaxy Note 10+, 2026-12-03). The prompt now has it removed then, but only while it is still empty: the
 * picker also hands back an existing file the user chose to replace, and that one keeps its content.
 *
 * Settled once, on the main thread: by [exportStarted], which keeps the file for the export that writes it, or by
 * [promptClosed], which runs [remove] for a prompt closed any other way (Cancel, Back, a tap outside, the screen going
 * away). [remove] is [removeIfEmpty] on a worker thread.
 */
internal class PickedExportFile(private val remove: () -> Unit) {

    private var settled = false

    /** The export starts and writes the file: it stays, however the prompt closes afterwards. */
    fun exportStarted() {
        settled = true
    }

    /** The prompt closed: the file is removed, unless the export started or the prompt closed already. */
    fun promptClosed() {
        if (settled) return
        settled = true
        remove()
    }

    companion object {
        /** The export flow's own tag, so these lines sit with its others. */
        private const val TAG = "BackupFlow"

        /** Only a size read as 0 allows the removal. An unknown size may be that of a backup the user chose to replace. */
        fun mayRemove(size: Long?): Boolean = size == 0L

        /**
         * Removes the document at [uri] if its size column says 0, and logs one line either way. Blocking (two calls into
         * the document's provider), so never on the main thread. A provider that fails or refuses leaves the file.
         */
        fun removeIfEmpty(resolver: ContentResolver, uri: Uri) {
            try {
                val done = removeIfEmpty(size = { sizeOf(resolver, uri) }, delete = { DocumentsContract.deleteDocument(resolver, uri) })
                SyncLog.i(TAG, "Export cancelled: $done")
            } catch (e: Exception) {
                SyncLog.w(TAG, "Export cancelled: the picked file stays, its provider answered ${e.javaClass.simpleName}")
            }
        }

        /**
         * [removeIfEmpty] with the provider's two calls passed in, so the rule can be tested without Android: [delete] runs
         * only for a [size] of 0. Returns what was done, for the log line.
         */
        internal fun removeIfEmpty(size: () -> Long?, delete: () -> Boolean): String {
            val bytes = size()
            return when {
                !mayRemove(bytes) -> "kept the picked file, " + (if (bytes == null) "whose size is unknown" else "which holds $bytes bytes")
                delete() -> "removed the empty file the picker created"
                else -> "the empty file the picker created was not removed"
            }
        }

        /** The document's size column, null when its provider gives none. */
        internal fun sizeOf(resolver: ContentResolver, uri: Uri): Long? =
            resolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_SIZE), null, null, null)?.use { cursor ->
                val column = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                if (column >= 0 && cursor.moveToFirst() && !cursor.isNull(column)) cursor.getLong(column) else null
            }
    }
}
