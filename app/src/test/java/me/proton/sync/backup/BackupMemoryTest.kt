package me.proton.sync.backup

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * A backup's size takes no memory (2.3.2, B-047): each of these runs in a JVM with a heap of 64 MB, less than any phone gives the app. As 2.3.1 made
 * them, the first took 273 MB (300 contacts with 100 KB photos, as this app uploads them, a file of 42 MB), and 20,000 events with nothing but
 * short clear texts 195 MB; an encrypted backup held its archive four times more on top.
 */
class BackupMemoryTest {

    @get:Rule val folder = TemporaryFolder()

    private fun probe(vararg args: String): String {
        val java = File(System.getProperty("java.home"), "bin/java").path
        val flags = listOf("-Xmx64m", "-XX:+UseSerialGC") + System.getProperties().stringPropertyNames().filter { it.startsWith("ical4j.") || it.startsWith("net.fortuna.") }.map { "-D$it=${System.getProperty(it)}" }
        val run = ProcessBuilder(listOf(java) + flags + listOf("-cp", System.getProperty("java.class.path"), "me.proton.sync.backup.BackupHeapProbe") + args + folder.root.path)
            .redirectErrorStream(true).start()
        val out = run.inputStream.bufferedReader().readText()
        run.waitFor()
        return out.lines().lastOrNull { it.startsWith("OK") || it == "OOM" } ?: out.take(2000)
    }

    @Test
    fun `contacts with photos`() = assertEquals("OK 300", probe("contacts", "300", "100000").substringBeforeLast(' '))

    @Test
    fun `a calendar of many events`() = assertEquals("OK 8000", probe("calendars", "8000").substringBeforeLast(' '))

    @Test
    fun `an archive, there and back`() = assertEquals("OK 100 ${100L shl 20}", probe("archive", "100"))
}
