package me.proton.sync.backup

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream

/**
 * The file a copy of the phone's contacts or events is saved in (PhoneCopyFile, 2.2.10): it stays as a copy, and as nothing
 * else, and an earlier copy the user agreed to replace goes only for a better one.
 */
class PhoneCopyFileTest {

    /** A document of the save dialog, new and empty, or an earlier copy ([holds]), and what was done with it, in order. */
    private class Document(private val holds: String = "", private val closeFails: IOException? = null) : ByteArrayOutputStream() {
        val steps = ArrayList<String>()
        private var opened = false

        fun open(): OutputStream {
            opened = true
            steps += "opened"
            return this
        }

        override fun close() {
            steps += "closed"
            closeFails?.let { throw it }
        }

        /** As the document's provider would: with [always], or only when nothing is in it. */
        fun remove(always: Boolean) {
            steps += if (always || (!opened && holds.isEmpty())) "removed" else "left"
        }

        /** What another app finds in it now. */
        val content: String? get() = if ("removed" in steps) null else if (opened) toString() else holds
    }

    private fun save(
        document: Document, open: () -> OutputStream? = document::open, fill: (OutputStream) -> Unit = { it.write("BEGIN:VCARD".toByteArray()) },
        write: suspend () -> PhoneCopyWriter.Written,
    ) = runBlocking { PhoneCopyFile.save(write, open, begun = { document.steps += "noted" }, fill, document::remove) }

    /** What [block] throws. */
    private inline fun thrownBy(block: () -> Unit): Throwable = try {
        block()
        throw AssertionError("nothing was thrown")
    } catch (e: Exception) {
        e
    }

    @Test
    fun `a copy is made first and then written into the document, also one that some items are missing from`() {
        for (failed in listOf(0, 3)) for (holds in listOf("", "an earlier copy")) {
            val document = Document(holds)
            val written = save(document) {
                assertEquals("the document is not touched until the copy is whole", emptyList<String>(), document.steps)
                PhoneCopyWriter.Written(12, failed)
            }
            assertEquals(12 to failed, written.written to written.failed)
            assertEquals("BEGIN:VCARD", document.content)
            // What the next start removes, should Android end the app now, is noted once the document is no longer what it was.
            assertEquals(listOf("opened", "noted", "closed"), document.steps)
        }
    }

    @Test
    fun `with nothing to save the empty document goes, an earlier copy stays, and the caller hears how many could not be`() {
        for (failed in listOf(0, 7)) {
            val empty = Document()
            val written = save(empty) { PhoneCopyWriter.Written(0, failed) }
            assertEquals(0 to failed, written.written to written.failed)
            assertEquals(null, empty.content)
            val earlier = Document("an earlier copy")
            save(earlier) { PhoneCopyWriter.Written(0, failed) }
            assertEquals("an earlier copy", earlier.content)
        }
    }

    @Test
    fun `a phone that cannot be read costs no earlier copy, and the reason goes on`() {
        for (reason in listOf(IOException("write failed: ENOSPC"), SecurityException("no permission"), CancellationException("the scope ended"))) {
            val earlier = Document("an earlier copy")
            assertSame(reason, thrownBy { save(earlier) { throw reason } })
            assertEquals("an earlier copy", earlier.content)
            val new = Document()
            assertSame(reason, thrownBy { save(new) { throw reason } })
            assertEquals("the save dialog's empty file is no copy", null, new.content)
        }
    }

    @Test
    fun `a document that does not open is an earlier copy still, or empty`() {
        val denied = SecurityException("the provider is offline")
        for (open in listOf<() -> OutputStream?>({ throw denied }, { null })) {
            val earlier = Document("an earlier copy")
            thrownBy { save(earlier, open) { PhoneCopyWriter.Written(12, 0) } }
            assertEquals("an earlier copy", earlier.content)
            val new = Document()
            val thrown = thrownBy { save(new, open) { PhoneCopyWriter.Written(12, 0) } }
            assertTrue(thrown.toString(), thrown === denied || thrown.message == "the file does not open")
            assertEquals(null, new.content)
        }
    }

    @Test
    fun `one that was begun and not finished is removed, whatever it held`() {
        val full = IOException("the provider's disk is full")
        for (holds in listOf("", "an earlier copy")) {
            val cut = Document(holds)
            assertSame(full, thrownBy { save(cut, fill = { it.write(1); throw full }) { PhoneCopyWriter.Written(12, 0) } })
            assertEquals(listOf("opened", "noted", "closed", "removed"), cut.steps)
            // A provider can refuse the last bytes as late as when it closes.
            val refused = Document(holds, closeFails = full)
            assertSame(full, thrownBy { save(refused) { PhoneCopyWriter.Written(12, 0) } })
            assertEquals(null, refused.content)
        }
    }

    private val source = File("src/main/java/me/proton/sync/backup/PhoneCopyFile.kt").readText().replace("\r\n", "\n")

    private fun squash(text: String) = text.replace(Regex("(?s)/\\*.*?\\*/"), " ").replace(Regex("(?m)(^|\\s)//.*$"), " ").replace(Regex("\\s+"), " ")

    @Test
    fun `what Android ends the app over is removed at the next start, and the screen can say so`() {
        val save = squash(source.substringAfter("suspend fun save(context: Context, document: Uri, kind: Kind): Saved {").substringBefore("\n    }\n"))
        // On disk before anything is done with the document, with a permission that outlives the app; gone when it is settled.
        val steps = listOf(
            "takePersistableUriPermission(document, MODES)", "putString(KEY_FILE, \"\$document\")", ".commit()",
            "open = { context.contentResolver.openOutputStream(document, \"wt\") },",
            "begun = { prefs.edit().putBoolean(KEY_BEGUN, true).commit() },",
            "} finally { copy.delete() prefs.edit().remove(KEY_FILE).remove(KEY_KIND).remove(KEY_BEGUN).commit()",
            "releasePersistableUriPermission(document, MODES)",
        ).map { save.indexOf(it) }
        assertTrue("$steps: $save", steps.all { it >= 0 } && steps == steps.sorted())
        val clean = squash(source.substringAfter("fun cleanUp(context: Context) {").substringBefore("\n    }\n"))
        assertTrue(clean, clean.trim().startsWith("val prefs = prefs(context) val document = prefs.getString(KEY_FILE, null) ?: return "))
        assertTrue(clean, clean.contains("putStringSet(KEY_UNFINISHED, unfinished(prefs) + ") && clean.contains("remove(context, uri, begun)"))
        // At every start: in the recovery state, and in a normal one, before the state's preferences go.
        val app = squash(File("src/main/java/me/proton/sync/ProtonSyncApp.kt").readText().replace("\r\n", "\n"))
        assertTrue(app.contains("me.proton.sync.backup.PhoneCopyFile.cleanUp(this) me.proton.sync.recovery.RecoveryNotice.over(this)"))
        assertEquals(2, Regex("PhoneCopyFile\\.cleanUp\\(this\\)").findAll(app).count())
    }

    @Test
    fun `one that was not begun goes only when it is empty, and its name is not logged`() {
        val remove = squash(source.substringAfter("private fun remove(context: Context, document: Uri, begun: Boolean) {"))
        assertTrue(remove, remove.contains(
            "!begun && !PickedExportFile.mayRemove(PickedExportFile.sizeOf(resolver, document)) -> \"stays as it was, with what it holds\" " +
                "DocumentsContract.deleteDocument(resolver, document) -> \"is removed again\""
        ))
        assertFalse("an unknown size may be a good copy's", PickedExportFile.mayRemove(null))
        // Neither the file's name nor the provider's text, which can hold it, goes into the log.
        for (line in Regex("SyncLog\\.[diwe]\\((.*)\\)").findAll(source).map { it.value }) {
            assertFalse(line, line.contains("message") || line.contains("\$document") || line.contains("\$uri"))
        }
    }
}
