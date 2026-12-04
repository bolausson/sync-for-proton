package me.proton.sync.backup

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.proton.sync.SyncLog

/**
 * Debug builds' backup-export-cancel verb (tools/debug/sync-debug.sh backup-export-cancel, through
 * SyncSettingsActivity.handleDebugCommand): a full export's passphrase prompt ([BackupFlowController.promptExportPassphrase])
 * for a probe file this verb creates in the backup folder, empty as the picker leaves a new file (empty) or holding a
 * few bytes as a backup the user chose to replace does (kept), then closed the way a user can close it: its Cancel
 * (cancel), Back (back), a tap outside, which cancels the dialog (outside), or the screen recreated, as a rotation does
 * (destroy). After [CHECK_AFTER_MS] it logs whether the file is still there, against what [PickedExportFile] should have
 * left, and removes the probe. The prompt's own line comes under BackupFlow ("Export cancelled: ..."). Never exports,
 * never reads or writes a backup of the user's, and sends nothing. The probe's address comes from the backup folder's
 * lasting grant, not from the picker, so the end of the picker's grant for one file with its screen is not tested here.
 */
internal object ExportCancelDebug {
    private const val TAG = "DebugCommand"
    private const val PROBE_NAME = "export-cancel-probe.sppbackup"
    private const val CHECK_AFTER_MS = 1_500L
    private val CLOSES = listOf("cancel", "back", "outside", "destroy")

    /** Takes the verb's extras off [intent] (probe = empty | kept, close = cancel | back | outside | destroy) and runs it. */
    fun run(activity: AppCompatActivity, flow: BackupFlowController, intent: Intent) {
        val probe = intent.getStringExtra("probe") ?: "empty"
        val close = intent.getStringExtra("close") ?: "cancel"
        intent.removeExtra("probe")
        intent.removeExtra("close")
        if ((probe != "empty" && probe != "kept") || close !in CLOSES) {
            SyncLog.w(TAG, "backup_export_cancel ignored: give empty or kept, then cancel, back, outside or destroy")
            return
        }
        val tree = SafBackupStorage.savedTreeUri(activity)
        if (tree == null || !SafBackupStorage.hasValidPermission(activity)) {
            SyncLog.w(TAG, "backup_export_cancel ignored: no backup folder with a write grant (choose one under Backups first)")
            return
        }
        val app = activity.applicationContext
        activity.lifecycleScope.launch {
            val uri = withContext(Dispatchers.IO) { createProbe(app.contentResolver, tree, kept = probe == "kept") }
            if (uri == null) {
                SyncLog.w(TAG, "backup_export_cancel: the probe file could not be made in the backup folder")
                return@launch
            }
            val dialog = flow.promptExportPassphrase(uri)
            SyncLog.i(TAG, "backup_export_cancel: the passphrase prompt is up for a probe file that is $probe; closing it: $close")
            when (close) {
                "cancel" -> dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.performClick()
                "back" -> dialog.onBackPressedDispatcher.onBackPressed()
                "outside" -> dialog.cancel()
                "destroy" -> activity.recreate()
            }
            // Not in the screen's scope: destroy ends that scope.
            CoroutineScope(Dispatchers.IO).launch { checkProbe(app, uri, probe, close) }
        }
    }

    /** The probe document in the backup folder's top level; for [kept], with a few bytes in it. Null on any failure. */
    private fun createProbe(resolver: ContentResolver, tree: Uri, kept: Boolean): Uri? = try {
        val folder = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        DocumentsContract.createDocument(resolver, folder, BackupFormat.MIME, PROBE_NAME)?.also { uri ->
            if (kept) resolver.openOutputStream(uri, "wt")?.use { it.write("probe\n".toByteArray()) }
        }
    } catch (e: Exception) {
        SyncLog.w(TAG, "backup_export_cancel: the backup folder's provider answered ${e.javaClass.simpleName}")
        null
    }

    /** After [CHECK_AFTER_MS]: whether the probe at [uri] is still there, against what it should be, then its removal. */
    private suspend fun checkProbe(context: Context, uri: Uri, probe: String, close: String) {
        delay(CHECK_AFTER_MS)
        val there = DocumentFile.fromSingleUri(context, uri)?.exists() == true
        val expected = probe == "kept"
        SyncLog.i(
            TAG,
            "backup_export_cancel: after $close the $probe probe file is " + (if (there) "still there" else "gone") +
                if (there == expected) " (as it should be)" else " (WRONG: it should be ${if (expected) "kept" else "gone"})",
        )
        if (!there) return
        try {
            DocumentsContract.deleteDocument(context.contentResolver, uri)
            SyncLog.i(TAG, "backup_export_cancel: probe file removed")
        } catch (e: Exception) {
            SyncLog.w(TAG, "backup_export_cancel: the probe file stays ($PROBE_NAME): ${e.javaClass.simpleName}")
        }
    }
}
