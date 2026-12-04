package me.proton.sync.settings

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/**
 * The rule editor's three choice groups show every label whole in all 25 languages. MaterialButtonToggleGroup.addView
 * (Material 1.14) gives each button one line and "..." after its XML was read, which side by side cut "Both ways" in 21
 * languages and "Don't sync" in 18 (2.2.0 review). Each group is a vertical stack of full-width choices whose rows meet,
 * and the screen lifts the one-line limit in code straight after inflating.
 */
class RuleEditorChoicesTest {

    /** The android: attribute namespace. */
    private val ns = "http://schemas.android.com/apk/res/android"
    private val layout = "src/main/res/layout/activity_contact_filter_rule_editor.xml"
    private val themes = "src/main/res/values/themes.xml"
    private val activity = "src/main/java/me/proton/sync/settings/ContactFilterRuleEditorActivity.kt"

    /** Every element named [tag] in the module's XML file at [path], in document order. */
    private fun elements(path: String, tag: String): List<Element> {
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(File(path))
        val list = doc.getElementsByTagName(tag)
        return (0 until list.length).map { list.item(it) as Element }
    }

    /** A source file of the module, line ends as LF whatever the checkout has. */
    private fun source(path: String) = File(path).readText().replace("\r\n", "\n")

    @Test
    fun `each group is a vertical stack of full-width choices`() {
        val groups = elements(layout, "com.google.android.material.button.MaterialButtonToggleGroup")
        // Exactly these three: a group added later needs the same layout and a place in letChoicesWrap.
        assertEquals(
            listOf("@+id/group_action", "@+id/group_direction", "@+id/group_match"),
            groups.map { it.getAttributeNS(ns, "id") },
        )
        for (group in groups) {
            val id = group.getAttributeNS(ns, "id")
            assertEquals(id, "vertical", group.getAttributeNS(ns, "orientation"))
            val list = group.getElementsByTagName("com.google.android.material.button.MaterialButton")
            val choices = (0 until list.length).map { list.item(it) as Element }
            assertTrue(id, choices.size >= 2)
            for (choice in choices) {
                val name = choice.getAttributeNS(ns, "id")
                assertEquals(name, "@style/Widget.SyncForProton.Button.Ghost.Choice", choice.getAttribute("style"))
                assertEquals(name, "match_parent", choice.getAttributeNS(ns, "layout_width"))
                assertEquals(name, "", choice.getAttributeNS(ns, "layout_weight"))
                // One text size for every choice: the direction labels used to be squeezed to 12sp.
                assertEquals(name, "", choice.getAttributeNS(ns, "textSize"))
                // A vertical group sets its children's margins itself, so a margin on a choice would be lost.
                for (margin in listOf("layout_margin", "layout_marginTop", "layout_marginBottom")) {
                    assertEquals("$name $margin", "", choice.getAttributeNS(ns, margin))
                }
            }
        }
    }

    @Test
    fun `the choices are Ghost buttons without insets, so the rows meet`() {
        val choice = elements(themes, "style").single { it.getAttribute("name") == "Widget.SyncForProton.Button.Ghost.Choice" }
        // No parent of its own: it inherits Ghost by its name (corners, hairline stroke, text, the checked fill).
        assertEquals("", choice.getAttribute("parent"))
        val list = choice.getElementsByTagName("item")
        val items = (0 until list.length).map { list.item(it) as Element }.associate { it.getAttribute("name") to it.textContent.trim() }
        assertEquals("0dp", items["android:insetTop"])
        assertEquals("0dp", items["android:insetBottom"])
        // Without the insets the row itself is the touch target.
        assertEquals("48dp", items["android:minHeight"])
    }

    @Test
    fun `the screen lifts the one-line limit straight after inflating`() {
        val text = source(activity)
        val onCreate = text.substringAfter("override fun onCreate(", "").substringBefore("\n    }\n")
        val shown = onCreate.indexOf("setContentView(binding.root)")
        assertTrue(onCreate, shown >= 0 && onCreate.indexOf("letChoicesWrap(binding)") > shown)
        val lift = text.substringAfter("internal fun letChoicesWrap(", "").substringBefore("\n        }\n")
        for (part in listOf(
            "binding.groupAction", "binding.groupDirection", "binding.groupMatch",
            "maxLines = Int.MAX_VALUE", "ellipsize = null",
        )) {
            assertTrue("letChoicesWrap: $part", lift.contains(part))
        }
    }
}
