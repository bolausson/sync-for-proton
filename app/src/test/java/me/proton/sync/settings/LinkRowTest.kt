package me.proton.sync.settings

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/**
 * The settings footer's Privacy Policy and Terms & Conditions links (2.2.10, B-032): side by side and centred while both
 * fit on one line, as before; otherwise one under the other, each centred, the separator hidden. Side by side only, the
 * Bulgarian "Общи условия" was squeezed to a letter a line at Android's font size 2.0 (the S23, 2026-12-19). Pixel
 * figures are made up.
 */
class LinkRowTest {

    private val ns = "http://schemas.android.com/apk/res/android"
    private val row = File("src/main/java/me/proton/sync/settings/LinkRow.kt").readText()

    @Test
    fun `the links stay side by side while they fit on one line`() {
        assertTrue(LinkRow.Arrangement.fitsOnOneLine(listOf(300, 30, 300), 630))
        assertFalse(LinkRow.Arrangement.fitsOnOneLine(listOf(300, 30, 301), 630))
        assertTrue(LinkRow.Arrangement.fitsOnOneLine(emptyList(), 0))
    }

    @Test
    fun `side by side the links are centred together, the first at the start of the reading direction`() {
        // A 1000 px row, links of 300 and 400 px with a 20 px separator: 140 px on either side.
        assertEquals(listOf(140, 440, 460), LinkRow.Arrangement.starts(listOf(300, 20, 400), 1000, rtl = false))
        // Right to left the first link is at the right, as a horizontal LinearLayout puts it.
        assertEquals(listOf(560, 540, 140), LinkRow.Arrangement.starts(listOf(300, 20, 400), 1000, rtl = true))
    }

    @Test
    fun `one under the other, each link is centred on its own line`() {
        assertEquals(350, LinkRow.Arrangement.centred(300, 1000))
        // A link wider than the row (it wraps within it) starts at the row's edge.
        assertEquals(0, LinkRow.Arrangement.centred(1200, 1000))
        // Vertically, side by side: the separator centred on the links' 48dp touch targets.
        assertEquals(40, LinkRow.Arrangement.centred(46, 126))
    }

    @Test
    fun `the footer is a link row of the two links with the separator between them, their ids kept`() {
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder()
            .parse(File("src/main/res/layout/activity_settings.xml"))
        val rows = doc.getElementsByTagName("me.proton.sync.settings.LinkRow")
        assertEquals(1, rows.length)
        val footer = rows.item(0) as Element
        // Its own ViewGroup: no LinearLayout orientation or gravity left over.
        assertEquals("", footer.getAttributeNS(ns, "orientation"))
        assertEquals("", footer.getAttributeNS(ns, "gravity"))
        val children = (0 until footer.childNodes.length).map { footer.childNodes.item(it) }.filterIsInstance<Element>()
        assertEquals(3, children.size)
        assertEquals("@+id/link_privacy_policy", children[0].getAttributeNS(ns, "id"))
        assertEquals("@string/footer_link_separator", children[1].getAttributeNS(ns, "text"))
        assertEquals("no", children[1].getAttributeNS(ns, "importantForAccessibility"))
        assertEquals("@+id/link_terms_conditions", children[2].getAttributeNS(ns, "id"))
        for (link in listOf(children[0], children[2])) {
            // Each link keeps its 48dp touch target and centres its text in it.
            assertEquals("48dp", link.getAttributeNS(ns, "minHeight"))
            assertEquals("center", link.getAttributeNS(ns, "gravity"))
        }
    }

    @Test
    fun `the row decides at each measure and never turns a LinearLayout`() {
        assertTrue(row.contains(") : ViewGroup(context, attrs) {"))
        assertTrue(row.contains("stacked = !Arrangement.fitsOnOneLine(shown.map { it.measuredWidth }, inner)"))
        assertFalse(row.contains("orientation ="))
        // Stacked, a separator is left out of the measure and laid out empty, so it is not drawn.
        assertTrue(row.contains("if (isSeparator(child)) continue"))
        assertTrue(row.contains("child.layout(0, 0, 0, 0)"))
        // A link wider than the row wraps within it, centred.
        assertTrue(row.contains("child.measure(MeasureSpec.makeMeasureSpec(inner, MeasureSpec.AT_MOST), free)"))
    }
}
