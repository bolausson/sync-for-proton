package me.proton.sync.calendar

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Duration
import java.util.stream.Collectors
import java.util.stream.Stream

/** The functions the build puts in the place of Java's newer ones in ical4j (B-141): each does what Java's does, which this JVM has. */
class OlderAndroidTest {

    @Test
    fun `a list that cannot be changed`() {
        val list = Stream.of<Any>("a", "b").collect(OlderAndroid.toUnmodifiableList())
        assertEquals(Stream.of("a", "b").collect(Collectors.toUnmodifiableList()), list)
        @Suppress("UNCHECKED_CAST")
        assertThrows(UnsupportedOperationException::class.java) { (list as MutableList<Any>).add("c") }
    }

    @Test
    fun `an array of the right kind`() {
        for (of in listOf(listOf("a", "b"), emptyList(), linkedSetOf("x"))) {
            val array = OlderAndroid.toArray(of) { size -> @Suppress("UNCHECKED_CAST") (arrayOfNulls<String>(size) as Array<Any?>) }
            assertTrue(array.isArrayOf<String>())
            assertArrayEquals(of.toTypedArray(), array)
        }
    }

    @Test
    fun `the parts of a length of time, a negative one too`() {
        for (seconds in listOf(0L, 59L, 60L, 3599L, 3600L, 90_061L, -1L, -61L, -3600L, -90_061L, Long.MAX_VALUE / 1000)) for (nanos in listOf(0L, 5L)) {
            val length = Duration.ofSeconds(seconds, nanos)
            assertEquals("$length", length.toMinutesPart(), OlderAndroid.toMinutesPart(length))
            assertEquals("$length", length.toSecondsPart(), OlderAndroid.toSecondsPart(length))
        }
    }

    /** The build names them as text, which no compiler checks. */
    @Test
    fun `the build calls what is there`() {
        val build = File("build.gradle.kts").readText()
        assertTrue(build.contains("\"me/proton/sync/calendar/OlderAndroid\""))
        val there = OlderAndroid::class.java.methods.filter { java.lang.reflect.Modifier.isStatic(it.modifiers) }.map { it.name }.toSet()
        assertEquals(setOf("toUnmodifiableList", "toArray", "toMinutesPart", "toSecondsPart"), there)
        for (name in there) assertTrue(name, build.contains("\"$name\""))
        assertTrue(build.contains("variant.instrumentation.transformClassesWith(ForOlderAndroid::class.java, InstrumentationScope.ALL) {}"))
    }
}
