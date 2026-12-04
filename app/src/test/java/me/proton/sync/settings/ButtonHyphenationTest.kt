package me.proton.sync.settings

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/**
 * A word wider than its button or tile breaks at a hyphen instead of between two letters with no mark (2.2.3, the UI
 * text cut backlog). A button's own default, and AppCompat's for a TextView, is no hyphenation, under which not even a
 * hyphen in the word is a break point. The theme gives every MaterialButton hyphenation through its materialButtonStyle,
 * the overview's five tile labels set it themselves, and the account card's Sync all now and Re-authenticate, which
 * split mid-word side by side in many languages, each take a full row.
 */
class ButtonHyphenationTest {

    /** The android: attribute namespace. */
    private val ns = "http://schemas.android.com/apk/res/android"
    private val layouts = File("src/main/res/layout")
    private val styleFiles = listOf("src/main/res/values/themes.xml", "src/main/res/values/styles.xml")

    /** Every element named [tag] in [file], in document order. */
    private fun elements(file: File, tag: String): List<Element> {
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(file)
        val list = doc.getElementsByTagName(tag)
        return (0 until list.length).map { list.item(it) as Element }
    }

    /** The element children of [parent], in order. */
    private fun children(parent: Element): List<Element> =
        (0 until parent.childNodes.length).map { parent.childNodes.item(it) }.filterIsInstance<Element>()

    /** The app's own styles, by name. */
    private fun styles(): Map<String, Element> =
        styleFiles.flatMap { elements(File(it), "style") }.associateBy { it.getAttribute("name") }

    /** The items [style] sets itself, by name, without its parents' ones. */
    private fun items(style: Element): Map<String, String> =
        children(style).filter { it.tagName == "item" }.associate { it.getAttribute("name") to it.textContent.trim() }

    /**
     * [attr] as the app's style [name] or its nearest app style ancestor sets it, following an explicit parent or else
     * the name's prefix. Null once the chain leaves the app's styles: Material and AppCompat set neither line-break
     * attribute on a button, so the theme's materialButtonStyle decides.
     */
    private fun styleValue(styles: Map<String, Element>, name: String, attr: String): String? {
        var style = styles[name]
        while (style != null) {
            items(style)[attr]?.let { return it }
            val explicit = style.getAttribute("parent").removePrefix("@style/")
            val parent = if (explicit.isNotEmpty()) explicit else style.getAttribute("name").substringBeforeLast('.', "")
            style = styles[parent]
        }
        return null
    }

    @Test
    fun `every MaterialButton hyphenates through the theme's default button style`() {
        val styles = styles()
        assertEquals(
            "@style/Widget.SyncForProton.MaterialButton",
            items(styles.getValue("Theme.SyncForProton"))["materialButtonStyle"],
        )
        val default = styles.getValue("Widget.SyncForProton.MaterialButton")
        // Material's own default with only the two line-break attributes added, so no button changes otherwise.
        assertEquals("Widget.MaterialComponents.Button", default.getAttribute("parent"))
        assertEquals(
            mapOf("android:breakStrategy" to "simple", "android:hyphenationFrequency" to "normal"),
            items(default),
        )
    }

    @Test
    fun `a button its toggle group holds to one line does not hyphenate`() {
        // MaterialButtonToggleGroup gives each button one line and an ellipsis, and Android would draw a hyphen after
        // the "..." of a hyphenated last line. The rule editor's groups let their choices wrap instead
        // (ContactFilterRuleEditorActivity.letChoicesWrap, kept by RuleEditorChoicesTest), so they hyphenate as any
        // other button.
        val styles = styles()
        val checked = mutableListOf<String>()
        val files = layouts.listFiles().orEmpty().filter { it.name.endsWith(".xml") }.sortedBy { it.name }
        for (file in files) {
            if (file.name == "activity_contact_filter_rule_editor.xml") continue
            for (group in elements(file, "com.google.android.material.button.MaterialButtonToggleGroup")) {
                for (button in children(group)) {
                    val name = "${file.name} ${button.getAttributeNS(ns, "id")}"
                    val style = button.getAttribute("style").removePrefix("@style/")
                    val own = button.getAttributeNS(ns, "hyphenationFrequency")
                    val hyphenation = if (own.isNotEmpty()) own else styleValue(styles, style, "android:hyphenationFrequency")
                    assertEquals(name, "none", hyphenation)
                    checked += name
                }
            }
        }
        // The log viewer's two filter segments at least, so the check cannot pass on nothing.
        assertTrue(checked.toString(), checked.size >= 2)
    }

    @Test
    fun `the overview's tile labels hyphenate, and a quick tile's wrapped label stays centred`() {
        val labels = elements(File(layouts, "activity_settings.xml"), "TextView")
        for (key in listOf("sfp_stat_contacts", "sfp_stat_events", "sfp_tile_logs", "sfp_tile_backup", "sfp_tile_battery")) {
            val label = labels.single { it.getAttributeNS(ns, "text") == "@string/$key" }
            // simple, not the high_quality of AppCompat's TextView style, which would also hyphenate a word that fits
            // on the next line.
            assertEquals(key, "simple", label.getAttributeNS(ns, "breakStrategy"))
            assertEquals(key, "normal", label.getAttributeNS(ns, "hyphenationFrequency"))
            // A quick tile's label sits under its centred icon; a stat label stays at the start, under its count.
            assertEquals(key, if (key.startsWith("sfp_tile_")) "center" else "", label.getAttributeNS(ns, "textAlignment"))
        }
    }

    @Test
    fun `the account card's Sync all now and Re-authenticate each take a full row`() {
        val card = File(layouts, "settings_account_card.xml")
        val buttons = elements(card, "com.google.android.material.button.MaterialButton").associateBy { it.getAttributeNS(ns, "id") }
        val rows = listOf("btn_sync_now" to "info_btn_sync_now", "btn_reauth" to "info_btn_reauth").map { (id, info) ->
            val button = buttons.getValue("@+id/$id")
            val row = button.parentNode as Element
            assertEquals(id, "LinearLayout", row.tagName)
            assertEquals(id, "horizontal", row.getAttributeNS(ns, "orientation"))
            assertEquals(id, "match_parent", row.getAttributeNS(ns, "layout_width"))
            // The button fills its row next to its own info icon, so both icons line up at the end.
            assertEquals(id, listOf("@+id/$id", "@+id/$info"), children(row).map { it.getAttributeNS(ns, "id") })
            assertEquals(id, "0dp", button.getAttributeNS(ns, "layout_width"))
            assertEquals(id, "1", button.getAttributeNS(ns, "layout_weight"))
            // A start margin would move it off the edge of the other button.
            assertEquals(id, "", button.getAttributeNS(ns, "layout_marginStart"))
            row
        }
        // Re-authenticate's row comes right below, 8dp apart as the app's other stacked buttons.
        val (syncRow, reauthRow) = rows
        val siblings = children(syncRow.parentNode as Element)
        assertEquals(siblings.indexOf(syncRow) + 1, siblings.indexOf(reauthRow))
        assertEquals("8dp", reauthRow.getAttributeNS(ns, "layout_marginTop"))
    }
}
