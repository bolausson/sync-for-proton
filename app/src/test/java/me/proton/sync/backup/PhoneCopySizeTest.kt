package me.proton.sync.backup

import kotlinx.coroutines.runBlocking
import me.proton.sync.backup.PhoneCopySize.Photos
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

/** How large the files of the phone's copy get (PhoneCopySize, 2.2.10): no larger than Proton web takes, where that can be. */
class PhoneCopySizeTest {

    /** Writes [contacts] with a photo each, whose size by its longest side is about a camera's; which photos were tried. */
    private fun write(contacts: Int, tried: MutableList<Photos>): Long = runBlocking {
        PhoneCopySize.fitting { photos, limit ->
            tried += photos
            val size = when (photos) {
                Photos.AS_THEY_ARE -> 125_000
                Photos.LARGE -> 60_000
                Photos.MEDIUM -> 18_000
                Photos.SMALL -> 6_000
            }
            var written = 0L
            val out = PhoneCopySize.Limited(object : java.io.OutputStream() {
                override fun write(b: Int) { written++ }
                override fun write(b: ByteArray, off: Int, len: Int) { written += len }
            }, limit)
            val card = ByteArray(size)
            repeat(contacts) { out.write(card) }
            written
        }
    }

    @Test
    fun `the photos are as large as Proton allows for the whole file`() {
        val limit = PhoneCopySize.PROTON_MAX_BYTES
        for ((contacts, photos) in listOf(80 to Photos.AS_THEY_ARE, 150 to Photos.LARGE, 400 to Photos.MEDIUM, 1700 to Photos.SMALL)) {
            val tried = ArrayList<Photos>()
            assertTrue("$contacts contacts", write(contacts, tried) <= limit)
            assertEquals("$contacts contacts", Photos.values().take(photos.ordinal + 1), tried)
        }
        // With the smallest photos it is what it is, and the screen says so.
        val tried = ArrayList<Photos>()
        val bytes = write(3000, tried)
        assertEquals(3000L * 6_000, bytes)
        assertTrue(PhoneCopySize.tooLargeForProton(bytes, 3000, events = false))
        assertEquals(listOf(null, 512, 256, 128), Photos.values().map { it.longestSide })
    }

    @Test
    fun `it stops before the limit is passed, and any other failure is the phone's`() {
        val out = ByteArrayOutputStream()
        val limited = PhoneCopySize.Limited(out, 10)
        limited.write(ByteArray(9))
        limited.write(1)
        for (more in listOf({ limited.write(1) }, { limited.write(ByteArray(5), 0, 1) })) {
            assertTrue(try { more(); false } catch (_: PhoneCopySize.TooLarge) { true })
        }
        assertEquals(10, out.size())
        val full = IOException("ENOSPC")
        var tries = 0
        val thrown = try { runBlocking { PhoneCopySize.fitting<Unit> { _, _ -> tries++; throw full } }; null } catch (e: IOException) { e }
        assertSame(full, thrown)
        assertEquals("no second try with smaller photos", 1, tries)
    }

    @Test
    fun `Proton takes 10 MB, and 15000 events`() {
        // WebClients shared/lib/contacts/constants.ts and shared/lib/calendar/constants.ts: 10 * 1024 ** 2, and 15000.
        assertFalse(PhoneCopySize.tooLargeForProton(10L * 1024 * 1024, 20_000, events = false))
        assertTrue(PhoneCopySize.tooLargeForProton(10L * 1024 * 1024 + 1, 1, events = false))
        assertFalse(PhoneCopySize.tooLargeForProton(1, 15_000, events = true))
        assertTrue(PhoneCopySize.tooLargeForProton(1, 15_001, events = true))
    }

    @Test
    fun `a smaller photo is taken only where it is one, and Samsung's portrait stays out`() {
        val writer = File("src/main/java/me/proton/sync/backup/PhoneCopyWriter.kt").readText().replace(Regex("(?m)^\\s*//.*$"), "").replace(Regex("\\s+"), " ")
        assertTrue(writer, writer.contains(
            "val longest = photos.longestSide ?: return image(row, trouble) if (row.photoKind == ShownFields.Kind.PORTRAIT) return null " +
                "val full = image(row, trouble) ?: return null val small = ContactsMapper.scaledJpeg(full, longest) " +
                "return if (small != null && small.size < full.size) small else full"
        ))
    }
}
