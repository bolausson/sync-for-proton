package me.proton.sync.backup

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A full export whose passphrase prompt was cancelled left the empty file its picker had created (Galaxy Note 10+,
 * 2026-12-03). The prompt now has the file removed when it closes without the export starting, but only while the file
 * is still empty: the picker also hands back an existing backup the user chose to replace, whose content must survive a
 * cancel. The rule and the settling are pure; the prompt's wiring is pinned in BackupFlowController's source, its
 * comment lines taken out.
 */
class PickedExportFileTest {

    @Test
    fun `only a size read as 0 allows the removal`() {
        assertTrue(PickedExportFile.mayRemove(0L))
        // No size from the provider, or none it could give: it may be a backup the user chose to replace.
        assertFalse(PickedExportFile.mayRemove(null))
        assertFalse(PickedExportFile.mayRemove(1L))
        assertFalse(PickedExportFile.mayRemove(4_096L))
        assertFalse(PickedExportFile.mayRemove(-1L))
    }

    @Test
    fun `the provider's delete runs for an empty file only, and the line says what was done`() {
        var deletes = 0
        val removed = PickedExportFile.removeIfEmpty(size = { 0L }, delete = { deletes++; true })
        assertEquals(1, deletes)
        assertEquals("removed the empty file the picker created", removed)

        assertEquals("kept the picked file, which holds 4096 bytes", PickedExportFile.removeIfEmpty(size = { 4_096L }, delete = { deletes++; true }))
        assertEquals("kept the picked file, which holds 2 bytes", PickedExportFile.removeIfEmpty(size = { 2L }, delete = { deletes++; true }))
        assertEquals("kept the picked file, whose size is unknown", PickedExportFile.removeIfEmpty(size = { null }, delete = { deletes++; true }))
        assertEquals(1, deletes)

        // DocumentsContract.deleteDocument answers false instead of throwing only for apps that target below Android 8.
        assertEquals("the empty file the picker created was not removed", PickedExportFile.removeIfEmpty(size = { 0L }, delete = { false }))
    }

    @Test
    fun `a size the provider cannot give deletes nothing`() {
        var deletes = 0
        // Thrown on to removeIfEmpty(resolver, uri), which logs it and leaves the file.
        assertThrows(SecurityException::class.java) {
            PickedExportFile.removeIfEmpty(size = { throw SecurityException("no permission") }, delete = { deletes++; true })
        }
        assertEquals(0, deletes)
    }

    @Test
    fun `a prompt closed without the export starting removes the file, once`() {
        var removals = 0
        val picked = PickedExportFile { removals++ }
        assertEquals(0, removals)
        picked.promptClosed()
        // The screen going away closes the prompt, and the dismiss that follows closes it again.
        picked.promptClosed()
        assertEquals(1, removals)
    }

    @Test
    fun `an export that started keeps the file, however the prompt closes`() {
        var removals = 0
        val picked = PickedExportFile { removals++ }
        picked.exportStarted()
        picked.promptClosed()
        picked.promptClosed()
        assertEquals(0, removals)
    }

    /** [path]'s code without its comment lines, on one line with single spaces. */
    private fun code(path: String): String = File(path).readLines()
        .filterNot { line -> line.trimStart().let { it.startsWith("//") || it.startsWith("*") || it.startsWith("/*") } }
        .joinToString(" ")
        .replace(Regex("\\s+"), " ")

    /** The body of the function that [signature] starts, up to the next private function; "" when it is not there. */
    private fun function(code: String, signature: String): String =
        code.substringAfter(signature, missingDelimiterValue = "").substringBefore("private fun ")

    @Test
    fun `the passphrase prompt settles the picked file however it closes`() {
        val flow = code("src/main/java/me/proton/sync/backup/BackupFlowController.kt")

        // Export pressed with a valid passphrase: the file is kept before the dismiss, then written.
        // Internal and returning the prompt for the debug verb backup-export-cancel, which closes it the ways a user can.
        val prompt = function(flow, "internal fun promptExportPassphrase(uri: Uri): AlertDialog {")
        val started = prompt.indexOf("picked.exportStarted()")
        assertTrue(prompt, started >= 0 && started < prompt.indexOf("dialog.dismiss()"))
        // Only once the passphrase checks have passed: a rejected passphrase keeps the prompt open, and its Cancel must
        // still remove the empty file.
        assertTrue(prompt, prompt.lastIndexOf("return@setOnClickListener") in 0 until started)
        assertTrue(prompt, prompt.indexOf("dialog.dismiss()") < prompt.indexOf("runExport(uri, p1)"))
        assertTrue(prompt, prompt.indexOf("settleWhenClosed(dialog, picked)") in 0 until prompt.indexOf("dialog.show()"))

        val settle = function(flow, "private fun settleWhenClosed(dialog: AlertDialog, picked: PickedExportFile) {")
        // Cancel, Back, a tap outside.
        val dismissed = settle.substringAfter("dialog.setOnDismissListener {", missingDelimiterValue = "").substringBefore("}")
        assertTrue(settle, dismissed.contains("picked.promptClosed()"))
        assertTrue(settle, dismissed.contains("activity.lifecycle.removeObserver(closeOnDestroy)"))
        // The screen going away: the removal starts before the dismiss, whose listener runs only after the destroy.
        val destroyed = settle.substringAfter("if (event == Lifecycle.Event.ON_DESTROY) {", missingDelimiterValue = "").substringBefore("}")
        assertTrue(settle, destroyed.indexOf("picked.promptClosed()") in 0 until destroyed.indexOf("dialog.dismiss()"))
        assertTrue(settle, settle.contains("activity.lifecycle.addObserver(closeOnDestroy)"))

        // Not in the screen's scope, which is cancelled when the screen goes away, one of the times the removal runs.
        val file = function(flow, "private fun pickedExportFile(uri: Uri): PickedExportFile {")
        assertTrue(file, file.contains("CoroutineScope(Dispatchers.IO).launch { PickedExportFile.removeIfEmpty(resolver, uri) }"))
        assertFalse(file, file.contains("lifecycleScope"))
    }

    @Test
    fun `the removal reads the document's size column and deletes through DocumentsContract, catching what the provider throws`() {
        val picked = code("src/main/java/me/proton/sync/backup/PickedExportFile.kt")
        val remove = function(picked, "fun removeIfEmpty(resolver: ContentResolver, uri: Uri) {")
        assertTrue(remove, remove.contains("size = { sizeOf(resolver, uri) }, delete = { DocumentsContract.deleteDocument(resolver, uri) }"))
        assertTrue(remove, remove.contains("} catch (e: Exception) {"))
        val size = function(picked, "internal fun sizeOf(resolver: ContentResolver, uri: Uri): Long? =")
        assertTrue(size, size.contains("arrayOf(DocumentsContract.Document.COLUMN_SIZE)"))
    }
}
