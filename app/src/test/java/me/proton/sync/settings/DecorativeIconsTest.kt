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
     * The account's header on the overview opens its page (B-143): the arrow beside the name is decorative, and the header's
     * click label says what a double-tap does. The buttons with only an icon are named, each with its account's name, since
     * two accounts have two of each.
     */
    @Test
    fun `the overview card's header says what it opens, the arrow is decorative, the icon buttons are named`() {
        val doc = parse(File("src/main/res/layout/settings_overview_card.xml"))
        val arrow = elements(doc).single { it.getAttributeNS(NS, "id") == "@+id/account_open_icon" }
        assertEquals("no", arrow.getAttributeNS(NS, "importantForAccessibility"))
        assertFalse(arrow.hasAttributeNS(NS, "contentDescription"))
        assertEquals("@+id/account_header", (arrow.parentNode as Element).getAttributeNS(NS, "id"))
        val activity = File("src/main/java/me/proton/sync/settings/SyncSettingsActivity.kt").readText().replace("\r\n", "\n")
        val cards = activity.substringAfter("private fun buildAccountCards()").substringBefore("\n    }\n")
        assertTrue(cards.contains("overview.accountHeader.setOnClickListener { showPage(SettingsPage(PageKind.ACCOUNT, account.name)) }"))
        assertTrue(cards.contains("AccessibilityActionCompat.ACTION_CLICK,\n                getString(R.string.btn_open_settings), null,"))
        for (type in listOf("contacts", "calendar")) {
            val button = elements(doc).single { it.getAttributeNS(NS, "id") == "@+id/btn_overview_sync_$type" }
            assertEquals("@string/btn_sync_$type", button.getAttributeNS(NS, "contentDescription"))
            val name = type.replaceFirstChar { it.uppercase() }
            assertTrue(cards.contains("overview.btnOverviewSync$name.contentDescription = \"\${getString(R.string.btn_sync_$type)}, \$displayName\""))
        }
        // The page's name is read when it opens.
        assertTrue(activity.contains("ViewCompat.setAccessibilityPaneTitle(binding.pageScroll, if (now != null) title else null)"))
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
