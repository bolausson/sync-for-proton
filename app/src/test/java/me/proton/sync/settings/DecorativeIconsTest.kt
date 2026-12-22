package me.proton.sync.settings

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Document
import org.w3c.dom.Element

/**
 * An icon beside a text that says what it shows is decorative, as Android's accessibility guidance has it
 * (importantForAccessibility "no"): TalkBack reads the text, once. Until 2.2.10 the overview's status icon was described
 * as "Everything's synced", the title's first state, and nothing changed it, so TalkBack said "Everything's synced" in
 * the warning states too (B-123); and the overview's counts, tiles and first-run cards, the sign-in screen's reassurance
 * line and the subscription card described their icons with the very label beside them, which TalkBack read twice.
 */
class DecorativeIconsTest {

    private companion object {
        const val NS = "http://schemas.android.com/apk/res/android"
        val IMAGES = setOf("ImageView", "ImageButton")

        /** How far up from an icon a text counts as beside it: the card, tile or row it sits in. */
        const val LEVELS = 3
    }

    private fun parse(file: File): Document =
        DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(file)

    private fun parse(xml: String): Document =
        DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder()
            .parse(xml.byteInputStream())

    private fun elements(doc: Document): List<Element> =
        doc.getElementsByTagName("*").let { list -> (0 until list.length).map { list.item(it) as Element } }

    private fun descendants(e: Element): List<Element> =
        e.getElementsByTagName("*").let { list -> (0 until list.length).map { list.item(it) as Element } }

    /** The icons of [doc] whose spoken name is a text shown beside them, as "id-or-description: text". */
    private fun repeated(doc: Document): List<String> = elements(doc)
        .filter { it.tagName in IMAGES && it.getAttributeNS(NS, "contentDescription").let { d -> d.isNotEmpty() && d != "@null" } }
        .mapNotNull { icon ->
            val description = icon.getAttributeNS(NS, "contentDescription")
            var around: Element? = icon
            repeat(LEVELS) { around = (around?.parentNode as? Element) ?: around }
            val beside = descendants(around!!).filter { it !== icon && it.getAttributeNS(NS, "text") == description }
            if (beside.isEmpty()) null else "${icon.getAttributeNS(NS, "id").ifEmpty { "(no id)" }}: $description"
        }

    private val layouts = File("src/main/res/layout").listFiles().orEmpty().filter { it.name.endsWith(".xml") }

    @Test
    fun `no icon is named by the text beside it`() {
        val found = layouts.flatMap { file -> repeated(parse(file)).map { "${file.name} $it" } }
        assertEquals(emptyList<String>(), found)
        // Icons that do say something of their own keep their names: the log viewer's buttons, the rule list's arrows.
        val named = layouts.sumOf { file ->
            elements(parse(file)).count { it.tagName in IMAGES && it.getAttributeNS(NS, "contentDescription").startsWith("@string/") }
        }
        assertTrue("only $named named icons", named >= 8)
    }

    @Test
    fun `the check finds an icon named by its label, and passes one that is decorative`() {
        val made = """
            <LinearLayout xmlns:android="$NS">
                <LinearLayout>
                    <ImageView android:id="@+id/named" android:contentDescription="@string/x" />
                    <TextView android:text="@string/x" />
                </LinearLayout>
                <LinearLayout>
                    <ImageView android:id="@+id/decorative" android:importantForAccessibility="no" />
                    <TextView android:text="@string/y" />
                </LinearLayout>
                <LinearLayout>
                    <ImageView android:id="@+id/own" android:contentDescription="@string/z" />
                    <TextView android:text="@string/y" />
                </LinearLayout>
            </LinearLayout>
        """.trimIndent()
        assertEquals(listOf("@+id/named: @string/x"), repeated(parse(made)))
    }

    /**
     * The account card's arrow is decorative and its header says the state (2.2.10): its state description ("Expanded",
     * "Collapsed") and its click label ("Double-tap to collapse"), set wherever the arrow turns. Until then the arrow
     * was named "Expand" in both states, so TalkBack read an open card as one to expand.
     */
    @Test
    fun `the account card's header says whether it is open, the arrow is decorative`() {
        val doc = parse(File("src/main/res/layout/settings_account_card.xml"))
        val arrow = elements(doc).single { it.getAttributeNS(NS, "id") == "@+id/expand_icon" }
        assertEquals("no", arrow.getAttributeNS(NS, "importantForAccessibility"))
        assertFalse(arrow.hasAttributeNS(NS, "contentDescription"))
        assertEquals("@+id/account_header", (arrow.parentNode as Element).getAttributeNS(NS, "id"))
        val activity = File("src/main/java/me/proton/sync/settings/SyncSettingsActivity.kt").readText().replace("\r\n", "\n")
        val describe = activity.substringAfter("private fun showCardExpanded(").substringBefore("\n    }\n")
        assertTrue(describe, describe.contains("ViewCompat.setStateDescription(header, getString(if (expanded) R.string.label_state_expanded else R.string.label_state_collapsed))"))
        assertTrue(describe, describe.contains("AccessibilityActionCompat.ACTION_CLICK,\n            getString(if (expanded) R.string.label_collapse else R.string.label_expand), null,"))
        // At the card's build and at each tap, before the arrow turns.
        val cards = activity.substringAfter("// --- Expand/collapse:").substringBefore("// --- Advanced disclosure")
        assertTrue(cards, cards.contains("cardBinding.expandIcon.rotation = if (expanded) 180f else 0f\n            showCardExpanded(cardBinding.accountHeader, expanded)"))
        assertTrue(cards, cards.contains("expanded = !expanded\n                showCardExpanded(cardBinding.accountHeader, expanded)"))
        assertEquals(2, Regex("showCardExpanded\\(").findAll(cards).count())
        // No code names the arrow.
        assertFalse(activity.contains("expandIcon.contentDescription"))
    }

    @Test
    fun `the overview's status icon is decorative in every state, the title beside it saying the state`() {
        val doc = parse(File("src/main/res/layout/activity_settings.xml"))
        val icon = elements(doc).single { it.getAttributeNS(NS, "id") == "@+id/hero_status_icon" }
        assertEquals("no", icon.getAttributeNS(NS, "importantForAccessibility"))
        assertFalse(icon.hasAttributeNS(NS, "contentDescription"))
        // Beside it, the title, which updateHeroStatus sets in each of its five states (SoftHyphenStringsTest).
        val row = icon.parentNode.parentNode as Element
        assertTrue(descendants(row).any { it.getAttributeNS(NS, "id") == "@+id/hero_title" })
        // And no code gives the icon, or the subscription card's, a spoken name of its own.
        val sources = listOf("main", "direct", "play", "debug")
            .flatMap { set -> File("src/$set/java").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
        assertTrue(sources.size > 100)
        val naming = sources.filter { f ->
            f.readText().let { it.contains("heroStatusIcon.contentDescription") || it.contains("iconSubscription.contentDescription") }
        }
        assertEquals(emptyList<File>(), naming)
        val activity = File("src/main/java/me/proton/sync/settings/SyncSettingsActivity.kt").readText()
        val hero = activity.substringAfter("private fun updateHeroStatus(").substringBefore("\n    private fun showHeroWarning(")
        assertTrue(hero, hero.contains("binding.heroTitle.setText(R.string.sfp_hero_ok)"))
        val warning = activity.substringAfter("private fun showHeroWarning(").substringBefore("\n    }\n")
        assertTrue(warning, warning.contains("binding.heroTitle.setText(title)"))
    }
}
