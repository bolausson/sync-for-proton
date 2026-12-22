package me.proton.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Every install carries every language the app's Language row offers (2.2.10, B-034). The direct APK always did; the
 * Play bundle does because its language splits are off. With Play's default splits a Play install got only the
 * languages of the phone's own list, and a language picked in the app that the phone does not list could show in
 * English. The row, localeFilters (which keeps every other language's strings out of the build) and locale_config.xml
 * (the list Android 13 and later offer in their own per-app language setting) must name the same 25 languages, or the
 * row offers one that no install has. Read from the build file and the sources, with their comments taken out.
 */
class PlayBundleLanguagesTest {

    private val buildFile = File("build.gradle.kts").readText().replace("\r\n", "\n")

    /** [text] without comment lines and trailing line comments, every run of white space as one space. */
    private fun code(text: String): String = text.lines()
        .filterNot { it.trim().let { t -> t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") } }
        .joinToString(" ") { it.substringBefore(" // ") }
        .split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ")

    @Test
    fun `the Play bundle does not split by language`() {
        assertTrue(code(buildFile).contains("bundle { language { enableSplit = false } }"))
    }

    @Test
    fun `the Language row, localeFilters and locale_config name the same 25 languages`() {
        val filters = Regex("\"([a-z]{2})\"")
            .findAll(code(buildFile).substringAfter("localeFilters += listOf(").substringBefore(")"))
            .map { it.groupValues[1] }.toList()
        val config = Regex("android:name=\"([a-z]{2})\"")
            .findAll(File("src/main/res/xml/locale_config.xml").readText())
            .map { it.groupValues[1] }.toList()
        // The row lists AppLanguages (2.2.10, B-032: there since the word-breaks verb lays its names out too).
        val settings = File("src/main/java/me/proton/sync/settings/SyncSettingsActivity.kt").readText()
        assertTrue(settings.substringAfter("private fun setupLanguageSelector() {").substringBefore("val languageTags")
            .contains("val sortedLanguages = AppLanguages.BY_NAME"))
        val languages = File("src/main/java/me/proton/sync/settings/AppLanguages.kt").readText()
        val row = Regex("\"([a-z]{2})\" to ")
            .findAll(languages.substringAfter("val BY_NAME").substringBefore(").sortedBy"))
            .map { it.groupValues[1] }.toList()

        assertEquals(25, filters.size)
        for (list in listOf(filters, config, row)) assertEquals("no language twice: $list", list.size, list.toSet().size)
        assertEquals(filters.toSet(), config.toSet())
        assertEquals(filters.toSet(), row.toSet())
        // Each of them has its own strings (English is the default set).
        for (tag in filters.filter { it != "en" }) {
            assertTrue("values-$tag", File("src/main/res/values-$tag/strings.xml").exists())
        }
    }
}
