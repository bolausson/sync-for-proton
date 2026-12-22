package me.proton.sync.settings

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Language row's names (2.2.10, B-032, [AppLanguages]). The row's value hyphenates and is held to 140dp, and two
 * names are wider than that at Android's font size 2.0 in a language Android 12 has no hyphenation rules for: Dutch
 * "Nederlands" (about 148dp in Roboto at 14.5sp x 2) and Slovak "Slovenčina" (about 140dp). They carry soft hyphens at
 * their syllables; the picker lists the names in the order they had before, as they read.
 */
class AppLanguagesTest {

    private val shy = SoftHyphens.CHAR

    @Test
    fun `the picker lists the names in the order they read, the soft hyphens left out`() {
        // As the row listed them before 2.2.10: with the soft hyphens counted, Slovak would have gone after Slovenian.
        assertEquals(
            listOf(
                "da", "de", "et", "en", "es", "fr", "ga", "hr", "it", "lv", "lt", "hu", "mt", "nl", "nb", "pl", "pt", "ro",
                "sk", "sl", "fi", "sv", "cs", "el", "bg",
            ),
            AppLanguages.BY_NAME.map { it.first },
        )
        val read = AppLanguages.BY_NAME.map { SoftHyphens.strip(it.second).lowercase() }
        assertEquals(read.sorted(), read)
    }

    @Test
    fun `only the Dutch and the Slovak name carry soft hyphens, at their syllables`() {
        val marked = AppLanguages.BY_NAME.filter { shy in it.second }.associate { it.first to it.second.replace(shy, '|') }
        assertEquals(mapOf("nl" to "Ne|der|lands", "sk" to "Slo|ven|či|na"), marked)
        assertEquals("Nederlands", SoftHyphens.strip(AppLanguages.name("nl")!!))
        assertEquals("Slovenčina", SoftHyphens.strip(AppLanguages.name("sk")!!))
        assertEquals("Slovenščina", AppLanguages.name("sl"))
        assertNull(AppLanguages.name("ru"))
    }

    @Test
    fun `the soft hyphens are written as escapes`() {
        val source = File("src/main/java/me/proton/sync/settings/AppLanguages.kt").readText()
        assertFalse(source.contains(shy))
        assertTrue(source.contains("\"nl\" to \"Ne\\u00ADder\\u00ADlands\""))
        assertTrue(source.contains(".sortedBy { SoftHyphens.strip(it.second).lowercase() }"))
    }
}
