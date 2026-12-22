package me.proton.sync.backup

import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** The loop that writes the phone's copy (PhoneCopyChunks, 2.2.10): a bad item costs only itself, a broken file ends it. */
class PhoneCopyChunksTest {

    private val refused = LinkedHashMap<Long, Exception?>()
    private val reads = ArrayList<Int>()

    private fun copy(
        ids: List<Long>, out: Appendable = StringBuilder(), alive: () -> Unit = {},
        text: (Long, String) -> String = { _, row -> "$row;" }, read: (List<Long>) -> Map<Long, String> = { of -> of.associateWith { "$it" } },
    ) = PhoneCopyChunks.write(ids, { it }, out, { reads += it.size; read(it) }, text, { id, e -> refused[id] = e }, alive)

    @Test
    fun `everything is written in its order, a hundred at a time`() {
        val out = StringBuilder()
        val ids = (1L..250L).toList()
        val count = copy(ids, out)
        assertEquals(250, count.written)
        assertEquals(0, count.failed)
        assertEquals(ids.joinToString("") { "$it;" }, out.toString())
        assertEquals(listOf(100, 100, 50), reads)
        assertEquals(0, copy(emptyList()).written)
    }

    @Test
    fun `an item that cannot be read costs only itself`() {
        val out = StringBuilder()
        val count = copy((1L..100L).toList(), out) { of ->
            if (37L in of) throw IllegalStateException("too large for one answer") else of.associateWith { "$it" }
        }
        assertEquals(99, count.written)
        assertEquals(1, count.failed)
        assertEquals(setOf(37L), refused.keys)
        assertTrue(refused[37L] is IllegalStateException)
        assertEquals((1L..100L).filter { it != 37L }.joinToString("") { "$it;" }, out.toString())
        // Down to it in halves, not one by one.
        assertTrue("${reads.size} reads", reads.size < 20)
    }

    @Test
    fun `an item whose rows are gone or make no text is counted`() {
        val out = StringBuilder()
        val count = copy(listOf(1L, 2L, 3L), out, text = { id, row -> if (id == 2L) throw IllegalArgumentException() else "$row;" }) { mapOf(1L to "1", 2L to "2") }
        assertEquals("1;", out.toString())
        assertEquals(2, count.failed)
        assertTrue(refused[2L] is IllegalArgumentException)
        assertTrue(3L in refused)
        assertNull(refused[3L])
    }

    @Test
    fun `a storage that answers nothing counts every item, once each`() {
        val count = copy((1L..150L).toList()) { throw SecurityException() }
        assertEquals(0, count.written)
        assertEquals(150, count.failed)
        assertEquals(150, refused.size)
    }

    @Test
    fun `a file that cannot be written ends the copy`() {
        val full = object : Appendable {
            override fun append(text: CharSequence?): Appendable = throw IOException("no space left")
            override fun append(text: CharSequence?, start: Int, end: Int): Appendable = append(text)
            override fun append(c: Char): Appendable = append(c.toString())
        }
        assertThrows(IOException::class.java) { copy(listOf(1L, 2L), full) }
        assertTrue(refused.isEmpty())
    }

    @Test
    fun `a cancelled copy stops at the next chunk and at once in one`() {
        var asked = 0
        assertThrows(CancellationException::class.java) { copy((1L..300L).toList(), alive = { if (++asked == 2) throw CancellationException() }) }
        assertEquals(listOf(100), reads)
        assertThrows(CancellationException::class.java) { copy(listOf(1L, 2L)) { throw CancellationException() } }
        assertThrows(CancellationException::class.java) { copy(listOf(1L), text = { _, _ -> throw CancellationException() }) }
        assertTrue(refused.isEmpty())
    }
}
