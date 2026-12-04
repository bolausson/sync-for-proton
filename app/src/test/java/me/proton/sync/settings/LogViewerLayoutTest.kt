package me.proton.sync.settings

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/**
 * The log viewer's two bars show every control whole (2.2.3). In the bottom bar a long "Auto-scroll" label (Spanish,
 * Bulgarian, Czech and eight more) pushed Save and Share past the right edge even at the default font size: the button
 * was measured before the icons. It now sits in the room the four icons leave, where its label wraps. In the top strip
 * the line count takes what the filter leaves, and moves to a line of its own below the filter where it would need
 * more than two lines there or break a word (LogViewerActivity.placeLogCount), instead of becoming a column of single
 * characters that takes the console's height.
 */
class LogViewerLayoutTest {

    /** The android: attribute namespace. */
    private val ns = "http://schemas.android.com/apk/res/android"
    private val layout = File("src/main/res/layout/activity_log_viewer.xml")

    /** Every element of the layout, in document order. */
    private fun elements(): List<Element> {
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(layout)
        val list = doc.getElementsByTagName("*")
        return (0 until list.length).map { list.item(it) as Element }
    }

    private fun byId(id: String): Element = elements().single { it.getAttributeNS(ns, "id") == "@+id/$id" }

    private fun Element.parent(): Element = parentNode as Element

    /** The element children of this element, in order. */
    private fun Element.children(): List<Element> =
        (0 until childNodes.length).map { childNodes.item(it) }.filterIsInstance<Element>()

    /** A source file of the module, line ends as LF, white space squashed. */
    private fun source(path: String) = File(path).readText().replace("\r\n", "\n").replace(Regex("\\s+"), " ")

    @Test
    fun `the auto-scroll button wraps within the room the four icons leave`() {
        val room = byId("btn_auto_scroll").parent()
        assertEquals("FrameLayout", room.tagName)
        assertEquals("0dp", room.getAttributeNS(ns, "layout_width"))
        assertEquals("1", room.getAttributeNS(ns, "layout_weight"))
        val row = room.parent().children()
        // The weighted room first, the fixed icons after it: LinearLayout measures the icons before it shares out the
        // rest, so they keep their 40dp whatever the label's length.
        assertEquals(
            listOf("", "btn_clear", "btn_copy", "btn_save", "btn_export"),
            row.map { it.getAttributeNS(ns, "id").removePrefix("@+id/") },
        )
        for (icon in row.drop(1)) assertEquals("40dp", icon.getAttributeNS(ns, "layout_width"))
        val button = byId("btn_auto_scroll")
        assertEquals("wrap_content", button.getAttributeNS(ns, "layout_width"))
        assertEquals("wrap_content", button.getAttributeNS(ns, "layout_height"))
        assertEquals("40dp", button.getAttributeNS(ns, "minHeight"))
    }

    @Test
    fun `the line count takes the room the filter leaves and can move below it`() {
        val strip = byId("log_filter_strip")
        assertEquals(listOf("@+id/log_filter_row", "@+id/text_log_count"), strip.children().map { it.getAttributeNS(ns, "id") })
        for (inRow in listOf("group_log_filter", "info_log_filter")) {
            assertEquals(inRow, "@+id/log_filter_row", byId(inRow).parent().getAttributeNS(ns, "id"))
        }
        val count = byId("text_log_count")
        assertEquals("0dp", count.getAttributeNS(ns, "layout_width"))
        assertEquals("1", count.getAttributeNS(ns, "layout_weight"))
        assertEquals("@dimen/log_count_gap", count.getAttributeNS(ns, "layout_marginStart"))

        val activity = source("src/main/java/me/proton/sync/settings/LogViewerActivity.kt")
        // Decided whenever the text changes, and again, before a frame is drawn, when the strip's width does.
        val update = activity.substringAfter("private fun updateCount(fromNewLine: Boolean = false) {", "")
        assertTrue(update, update.substringBefore("}").contains("binding.textLogCount.text = Plurals.text(") &&
            update.substringBefore("}").contains("placeLogCount(fromNewLine)"))
        // Only when the width changed (the check before the listener is added), once (the listener removes itself), and
        // the frame is dropped only when the count moved, so a live resize cannot loop. One pin, so the order holds.
        assertTrue(
            activity.contains(
                "binding.logFilterStrip.addOnLayoutChangeListener { v, left, _, right, _, oldLeft, _, oldRight, _ -> " +
                    "if (right - left == oldRight - oldLeft) return@addOnLayoutChangeListener " +
                    "val observer = v.viewTreeObserver " +
                    "observer.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener { " +
                    "override fun onPreDraw(): Boolean { if (observer.isAlive) observer.removeOnPreDrawListener(this) " +
                    "val before = binding.logFilterStrip.orientation placeLogCount() " +
                    "return binding.logFilterStrip.orientation == before }"
            )
        )
        // A new line only ever moves the count below: the plural shortens the text again in hr, ro and sl.
        assertTrue(activity.substringAfter("private fun onNewRecord(", "").substringBefore("private fun ")
            .contains("updateCount(fromNewLine = true)"))
        val place = activity.substringAfter("private fun placeLogCount(fromNewLine: Boolean = false) {", "")
        assertTrue(place, place.startsWith(" if (fromNewLine && binding.logFilterStrip.orientation == LinearLayout.VERTICAL) return"))
        for (part in listOf(
            "text.split(' ').all { count.paint.measureText(it) <= beside }",
            ".build().lineCount <= 2",
            "strip.orientation = if (below) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL",
        )) {
            assertTrue(part, place.contains(part))
        }
    }
}
