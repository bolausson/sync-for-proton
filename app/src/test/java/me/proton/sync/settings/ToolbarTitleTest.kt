package me.proton.sync.settings

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/**
 * Every screen title in a toolbar shows whole (2.2.3). Toolbar holds its title to one line with "...", which on a
 * 360dp-wide phone cut Hungarian and Finnish "Third-party licences" at the default font size; at 1.3 the Estonian and
 * Romanian ones and Bulgarian "Edit rule", on Android 10 to 13 Bulgarian "Third-party licences" and Slovak "Sync log"
 * too; and at Android 14's largest sizes a title of every screen with a back arrow. Those screens give the toolbar room
 * to grow (wrap_content and the style Widget.SyncForProton.Toolbar) and let the title take a second line
 * ([ToolbarTitle.letWrap]) once it is set.
 */
class ToolbarTitleTest {

    /** The android: and app: attribute namespaces. */
    private val ns = "http://schemas.android.com/apk/res/android"
    private val app = "http://schemas.android.com/apk/res-auto"
    private val toolbarTag = "com.google.android.material.appbar.MaterialToolbar"
    private val layouts = File("src/main/res/layout")
    private val themes = File("src/main/res/values/themes.xml")
    private val helper = "src/main/java/me/proton/sync/settings/ToolbarTitle.kt"

    /** Each layout whose toolbar title can be cut, with the screen that shows it. */
    private val wrapping = mapOf(
        "activity_licences.xml" to "LicencesActivity",
        "activity_contact_filter_rules.xml" to "ContactFilterRulesActivity",
        "activity_contact_filter_rule_editor.xml" to "ContactFilterRuleEditorActivity",
        "activity_log_viewer.xml" to "LogViewerActivity",
        "activity_backup_settings.xml" to "BackupSettingsActivity",
        // Two short words in no need of it; no back arrow, as Back leaves the app (2.2.10).
        "activity_recovery.xml" to "RecoveryActivity",
    )

    /** Every element named [tag] in the XML file [file], in document order. */
    private fun elements(file: File, tag: String): List<Element> {
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(file)
        val list = doc.getElementsByTagName(tag)
        return (0 until list.length).map { list.item(it) as Element }
    }

    /** A source file of the module, line ends as LF whatever the checkout has. */
    private fun source(path: String) = File(path).readText().replace("\r\n", "\n")

    @Test
    fun `every toolbar but the settings one can grow`() {
        val withToolbar = layouts.listFiles()!!.filter { it.name.endsWith(".xml") && elements(it, toolbarTag).isNotEmpty() }
        // A new screen with a toolbar belongs here, with a call to ToolbarTitle.letWrap, unless its titles are measured
        // and, like the settings screen's, cannot be cut.
        assertEquals(wrapping.keys + "activity_settings.xml", withToolbar.map { it.name }.toSet())
        for (name in wrapping.keys) {
            val toolbar = elements(File(layouts, name), toolbarTag).single()
            assertEquals(name, "@style/Widget.SyncForProton.Toolbar", toolbar.getAttribute("style"))
            assertEquals(name, "wrap_content", toolbar.getAttributeNS(ns, "layout_height"))
        }
    }

    @Test
    fun `the toolbar keeps the usual height and arrow until a title takes a second line`() {
        val style = elements(themes, "style").single { it.getAttribute("name") == "Widget.SyncForProton.Toolbar" }
        assertEquals("Widget.MaterialComponents.Toolbar", style.getAttribute("parent"))
        val list = style.getElementsByTagName("item")
        val items = (0 until list.length).map { list.item(it) as Element }.associate { it.getAttribute("name") to it.textContent.trim() }
        // The height the layouts used to fix (56dp, 48dp in landscape) is now the least the bar takes.
        assertEquals("?attr/actionBarSize", items["android:minHeight"])
        // Material's 56dp would make the back arrow, and with it a landscape bar, taller.
        assertEquals("?attr/actionBarSize", items["maxButtonHeight"])
        assertEquals("center_vertical", items["buttonGravity"])
    }

    @Test
    fun `each of those screens lets its title wrap once the title is set`() {
        for ((layout, activity) in wrapping) {
            val text = source("src/main/java/me/proton/sync/settings/$activity.kt")
            val onCreate = text.substringAfter("override fun onCreate(", "").substringBefore("\n    }\n")
            val shown = onCreate.indexOf("setContentView(binding.root)")
            val wrap = onCreate.indexOf("ToolbarTitle.letWrap(binding.toolbar)")
            assertTrue(activity, shown >= 0 && wrap > shown)
            // Toolbar creates the title's view with the first title: one the layout leaves out is set in code first.
            val toolbar = elements(File(layouts, layout), toolbarTag).single()
            if (toolbar.getAttributeNS(app, "title").isEmpty()) {
                val titled = onCreate.indexOf("binding.toolbar.title =")
                assertTrue(activity, titled in 0 until wrap)
            }
        }
    }

    @Test
    fun `the title takes two balanced lines, and its margins count in the bar`() {
        val wrap = source(helper).substringAfter("fun letWrap(", "")
        for (part in listOf(
            "isSingleLine = false", "maxLines = MAX_LINES", "BREAK_STRATEGY_BALANCED", "HYPHENATION_FREQUENCY_NORMAL",
            "toolbar.titleMarginTop = 0", "toolbar.titleMarginBottom = 0",
        )) {
            assertTrue("letWrap: $part", wrap.contains(part))
        }
        assertEquals(2, ToolbarTitle.MAX_LINES)
    }

    @Test
    fun `the settings title stays one short word`() {
        // Why the settings screen keeps the plain toolbar: it has no back arrow, and its widest title (Spanish
        // "Configuración", German "Einstellungen", Swedish "Inställningar", 13 characters) is 210dp at Android 14's
        // largest font size, where a 320dp-wide screen leaves it 296dp.
        val titles = File("src/main/res").listFiles()!!.filter { it.name.startsWith("values") }
            .map { File(it, "strings.xml") }.filter { it.exists() }
            .mapNotNull { file ->
                elements(file, "string").singleOrNull { it.getAttribute("name") == "settings_title" }
                    ?.let { file.parentFile!!.name to it.textContent.trim() }
            }
        assertEquals(25, titles.size)
        for ((folder, title) in titles) {
            assertTrue(
                "$folder settings_title \"$title\": a title of two words or over 13 characters needs measuring, " +
                    "or ToolbarTitle.letWrap on the settings screen too",
                title.none { it.isWhitespace() } && title.length <= 13,
            )
        }
    }
}
