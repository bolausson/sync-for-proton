package me.proton.sync

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every file of res/xml is named by a manifest, another resource or the code. Until 2.2.10 account_preferences.xml, a
 * ListPreference of one global sync interval, was there since 1.0.117 and named by none (B-124): no authenticator
 * declared it as its accountPreferences, and nothing inflated it.
 */
class XmlResourcesUsedTest {

    private val sets = listOf("main", "direct", "play", "debug")

    @Test
    fun `every xml resource is named by a manifest, a resource or the code`() {
        val xmlDir = File("src/main/res/xml")
        val names = xmlDir.listFiles().orEmpty().filter { it.extension == "xml" }.map { it.nameWithoutExtension }
        assertTrue(names.toString(), names.containsAll(listOf("authenticator", "sync_adapter_calendar", "file_paths")))
        val declarations = sets.map { File("src/$it/AndroidManifest.xml") }.filter { it.isFile } +
            sets.flatMap { set -> File("src/$set/res").walkTopDown().filter { it.isFile && it.extension == "xml" }.toList() }
        val code = sets.flatMap { set ->
            File("src/$set/java").walkTopDown().filter { it.isFile && (it.extension == "kt" || it.extension == "java") }.toList()
        }
        assertTrue("the app's sources are where the test runs (${code.size} files)", code.size > 100)
        val texts = declarations.map { it.readText() }
        val sources = code.map { it.readText() }
        val unused = names.filter { name ->
            texts.none { it.contains("@xml/$name\"") } && sources.none { Regex("R\\.xml\\.$name\\b").containsMatchIn(it) }
        }
        assertEquals(emptyList<String>(), unused)
        assertFalse(File(xmlDir, "account_preferences.xml").exists())
    }
}
