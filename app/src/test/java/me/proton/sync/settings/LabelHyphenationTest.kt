package me.proton.sync.settings

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/**
 * The short labels hyphenate, the owner's choice per label (2.2.10, B-032), and paragraphs and messages keep wrapping as
 * before. AppCompat's TextView style keeps hyphenation off, and then a word wider than its line splits between two
 * letters with no mark: German "Synchronisierungsintervall" beside a row's value, Polish "zsynchr|onizowane" in the
 * overview's title at Android's font size 2.0. Every text view of every layout is either such a label, which hyphenates
 * through its style (Widget.SyncForProton.Label, the section labels' styles) or its own attributes (the overview's
 * tiles, 2.2.3), or one of [LEFT_OUT], which does not. A new text view has to be put on one side. MaterialButtons
 * hyphenate through the theme (ButtonHyphenationTest); fields and text-less switches have nothing to break.
 */
class LabelHyphenationTest {

    private companion object {
        const val NS = "http://schemas.android.com/apk/res/android"

        /** The text views a layout shows; a MaterialButton, a field or a switch without a text of its own is none. */
        val TEXT_VIEWS = setOf(
            "TextView",
            "com.google.android.material.switchmaterial.SwitchMaterial",
            "com.google.android.material.checkbox.MaterialCheckBox",
            "CheckBox",
            "RadioButton",
        )

        /**
         * The text views that keep TextView's own line breaking, by layout and their id or text: paragraphs, sentences
         * and messages (the owner: "Paragraphs and messages keep wrapping exactly as today"), the user's own data (a
         * name, an address, a calendar or rule name, a folder: no language's syllables), numbers, and the licences,
         * a legal text no hyphen may be added to.
         */
        val LEFT_OUT = mapOf(
            "activity_backup_settings.xml" to setOf(
                "@string/backup_data_intro", "@+id/text_backup_folder", "@string/backup_encrypt_explainer",
                "@+id/text_passphrase_status", "@+id/text_last_backup", "@+id/text_backup_skipped",
                "@string/backup_restore_hint",
            ),
            "activity_contact_filter_rules.xml" to setOf("@+id/removal_question_body", "@+id/empty_body", "@+id/value_kept"),
            // The line count is a measurement, placed by LogViewerActivity.placeLogCount.
            "activity_log_viewer.xml" to setOf("@+id/text_log_count", "@string/label_share_sends_full_log"),
            "activity_login.xml" to setOf(
                "@string/sfp_login_subtitle", "@+id/text_subscription_needed", "@string/label_2fa_prompt", "@string/label_mailbox_password_prompt",
                "@+id/text_error", "@string/sfp_login_reassurance", "@string/sfp_login_import_hint", "@string/version_label",
            ),
            "activity_settings.xml" to setOf(
                "@+id/text_subscription_row",
                "@+id/hero_subtitle", "@+id/text_auto_sync_off",
                "@string/sfp_timezone_updates_summary", "@+id/text_timezone_data_outdated", "@+id/text_log_folder",
                "@string/footer_link_separator", "@+id/text_version", "@+id/text_sync_all_hint",
                "@string/sfp_empty_subtitle", "@string/sfp_empty_contacts_desc", "@string/sfp_empty_calendar_desc",
                "@string/sfp_empty_private_desc", "@string/sfp_login_import_hint", "@string/sfp_empty_disclaimer",
            ),
            "activity_recovery.xml" to setOf(
                "@+id/text_reason", "@+id/text_not_affected", "@+id/text_facts", "@string/recovery_copy_text",
                "@+id/text_saved_contacts", "@+id/text_saved_events", "@string/recovery_setup_text",
            ),
            "dialog_range_trim.xml" to setOf("@+id/trim_intro", "@+id/trim_note"),
            // The rule's name is the user's, held to three lines with "...": a hyphen would follow the "...".
            "item_contact_filter_rule.xml" to setOf("@+id/text_position", "@+id/text_name", "@+id/text_summary"),
            "item_licence_code.xml" to setOf("(root)"),
            "item_licence_heading.xml" to setOf("(root)"),
            "item_licence_row.xml" to setOf(
                "@+id/text_name", "@+id/text_version", "@+id/text_licence", "@+id/text_build", "@+id/text_more",
            ),
            "item_licence_text.xml" to setOf("(root)"),
            "item_range_trim_calendar.xml" to setOf("@+id/trim_name", "@+id/trim_count"),
            "settings_account_card.xml" to setOf(
                "@+id/value_alias", "@+id/value_default_calendar", "@string/sfp_event_loop_subtitle",
                "@+id/text_contacts_last_sync", "@+id/text_contacts_last_fail", "@+id/text_calendar_last_sync",
                "@+id/text_calendar_last_fail",
            ),
            // The setup guide (B-145): running text, and an account's name.
            "activity_setup_guide.xml" to setOf(
                "@+id/text_guide_step", "@+id/text_guide_what", "@+id/text_guide_subscription", "@+id/text_guide_no_subscription", "@+id/text_guide_battery",
                "@+id/text_guide_apps", "@+id/text_guide_no_access", "@+id/text_guide_contacts", "@string/guide_apps_calendar", "@string/guide_apps_proton",
            ),
            "item_guide_account.xml" to setOf("@+id/guide_account_name"),
            // The overview's card of an account (B-143): names, and the dates of its last syncs.
            "settings_overview_card.xml" to setOf(
                "@+id/avatar_letter", "@+id/account_name", "@+id/account_proton_username", "@+id/overview_contacts_state",
                "@+id/overview_calendar_state",
            ),
            "settings_subscription_card.xml" to setOf("@+id/text_subscription_status", "@+id/text_subscription_note"),
        )
    }

    private val layouts =
        File("src/main/res/layout").listFiles().orEmpty().filter { it.name.endsWith(".xml") }.sortedBy { it.name }

    /** Every element of [file], in document order. */
    private fun elements(file: File): List<Element> {
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(file)
        val list = doc.getElementsByTagName("*")
        return (0 until list.length).map { list.item(it) as Element }
    }

    /** The app's own styles, by name. */
    private val styles: Map<String, Element> =
        listOf("src/main/res/values/themes.xml", "src/main/res/values/styles.xml").flatMap { elements(File(it)) }
            .filter { it.tagName == "style" }.associateBy { it.getAttribute("name") }

    /** [attr] as [view] sets it, or its style or that style's nearest app style ancestor (its parent, else its prefix). */
    private fun value(view: Element, attr: String): String? {
        view.getAttributeNS(NS, attr).takeIf { it.isNotEmpty() }?.let { return it }
        var style = styles[view.getAttribute("style").removePrefix("@style/")]
        while (style != null) {
            val items = (0 until style.childNodes.length).map { style.childNodes.item(it) }.filterIsInstance<Element>()
            val item = items.firstOrNull { it.tagName == "item" && it.getAttribute("name") == "android:$attr" }
            if (item != null) return item.textContent.trim()
            val parent = if (style.hasAttribute("parent")) style.getAttribute("parent").removePrefix("@style/")
            else style.getAttribute("name").substringBeforeLast('.', "")
            style = styles[parent]
        }
        return null
    }

    private fun hyphenates(view: Element) =
        value(view, "hyphenationFrequency") == "normal" && value(view, "breakStrategy") == "simple"

    /** How [LEFT_OUT] names [view]: its id, else its text, else (root) for the layout's own root. */
    private fun key(view: Element): String = view.getAttributeNS(NS, "id").ifEmpty {
        view.getAttributeNS(NS, "text").ifEmpty { if (view.parentNode.parentNode == null) "(root)" else "?" }
    }

    /** Every text view of every layout, as (layout, key, element). */
    private fun textViews(): List<Triple<String, String, Element>> = layouts.flatMap { file ->
        elements(file).filter { it.tagName in TEXT_VIEWS }
            // A switch, a box or a radio button without a text of its own has nothing to break.
            .filter { it.tagName == "TextView" || it.getAttributeNS(NS, "text").isNotEmpty() }
            .map { Triple(file.name, key(it), it) }
    }

    @Test
    fun `every text view of the layouts is a label that hyphenates or one of those left out, which do not`() {
        val wrong = mutableListOf<String>()
        var labels = 0
        for ((layout, key, view) in textViews()) {
            val leftOut = key in LEFT_OUT[layout].orEmpty()
            when {
                leftOut && hyphenates(view) -> wrong += "$layout $key: left out, but hyphenates"
                !leftOut && !hyphenates(view) -> wrong += "$layout $key: a label that does not hyphenate, or one left out?"
                !leftOut -> labels++
            }
        }
        assertEquals(emptyList<String>(), wrong)
        // Every name in LEFT_OUT is a text view of its layout, so the list cannot hold stale names.
        val present = textViews().map { (layout, key, _) -> "$layout $key" }.toSet()
        val stale = LEFT_OUT.flatMap { (layout, keys) -> keys.map { "$layout $it" } }.filter { it !in present }
        assertEquals(emptyList<String>(), stale)
        // The account card alone has over thirty; so that the check cannot pass on nothing.
        assertTrue("only $labels labels", labels >= 70)
    }

    @Test
    fun `the labels the item names hyphenate`() {
        val views = textViews().associate { (layout, key, view) -> "$layout $key" to view }
        for (name in listOf(
            "activity_settings.xml @+id/hero_title",
            "activity_settings.xml @string/sfp_empty_title",
            "activity_settings.xml @+id/link_terms_conditions",
            "settings_account_card.xml @string/sync_interval_title",
            "settings_account_card.xml @string/label_send_email_cancellations",
            "settings_account_card.xml @+id/value_event_loop",
            "settings_account_card.xml @string/calendar_timeframe_past_title",
            "settings_account_card.xml @string/sfp_group_email_attendees",
            "activity_contact_filter_rules.xml @string/contact_filters_empty_title",
            "activity_contact_filter_rules.xml @+id/value_fallthrough",
            "activity_backup_settings.xml @+id/switch_encrypt",
            "activity_backup_settings.xml @+id/check_contacts",
            "activity_contact_filter_rule_editor.xml @string/contact_filter_edit_action",
        )) {
            assertTrue(name, hyphenates(views.getValue(name)))
        }
    }

    @Test
    fun `the Maltese interval subtitle, a paragraph left out, has no word wider than its line at the largest font size`() {
        // A paragraph keeps its wrapping (the owner's choice), so a word wider than its line splits between two letters:
        // Maltese "s-sinkronizzazzjoni" (17 letters after its hyphen) did beside the interval's value at font size 2.0 on
        // a 1080 px phone (the word-breaks verb, 2026-12-19). The sentence says it with the verb, as the German does
        // ("solange Android automatisch synchronisiert"), and keeps its words to 14 letters: Lithuanian
        // "sinchronizavimas" (16) fits there. "awtomatikament" (14 letters but wide ones) would have split too.
        val maltese = File("src/main/res/values-mt/strings.xml").readText()
        val text = Regex("<string name=\"sfp_event_loop_subtitle\">(.*?)</string>").find(maltese)!!.groupValues[1]
        assertEquals("Kemm-il darba tfittex bidliet remoti dment li Android jissinkronizza b\\'mod awtomatiku", text)
        val longest = text.split(Regex("[\\s\\-'\\\\]+")).maxOf { word -> word.count { it.isLetter() } }
        assertTrue("$longest letters", longest <= 14)
    }

    @Test
    fun `every value beside a row's title is held to a width, which leaves the title room`() {
        // The review of B-032: the Sync interval row's value was not, and "Manual only" at the largest font sizes left the
        // title beside it a column narrower than a syllable. The titles' soft hyphens count on these widths
        // (SoftHyphenStringsTest.WIDE_FROM); a value that wraps keeps to the row's end, as a single line does. Not values
        // beside a title: the filter list's kept count, and the default calendar's name, shown under its title.
        val values = textViews()
            .filter { (_, key, _) -> key.startsWith("@+id/value_") }
            .filter { (_, key, _) -> key != "@+id/value_kept" && key != "@+id/value_default_calendar" }
        val wrong = values.filter { (_, key, view) ->
            val cap = if (key == "@+id/value_fallthrough") "160dp" else "140dp"
            view.getAttributeNS(NS, "maxWidth") != cap || view.getAttributeNS(NS, "gravity") != "end"
        }.map { (layout, key, _) -> "$layout $key" }
        assertEquals(emptyList<String>(), wrong)
        val names = values.map { (layout, key, _) -> "$layout $key" }
        assertTrue(names.toString(), names.size >= 11 && "settings_account_card.xml @+id/value_event_loop" in names)
    }

    @Test
    fun `no label that hyphenates is held to one line with an ellipsis`() {
        // Android would draw a hyphen after the "..." of a hyphenated last line (themes.xml, the Segment style).
        val cut = textViews().filter { (layout, key, _) -> key !in LEFT_OUT[layout].orEmpty() }.filter { (_, _, view) ->
            value(view, "ellipsize") != null || value(view, "singleLine") == "true" || value(view, "maxLines") != null ||
                value(view, "lines") != null
        }.map { (layout, key, _) -> "$layout $key" }
        assertEquals(emptyList<String>(), cut)
    }

    @Test
    fun `the label style sets only the two line-break attributes`() {
        // Every other attribute still comes from the view's own default style, so nothing else changes.
        val label = styles.getValue("Widget.SyncForProton.Label")
        assertEquals("", label.getAttribute("parent"))
        assertTrue(label.hasAttribute("parent"))
        val items = (0 until label.childNodes.length).map { label.childNodes.item(it) }.filterIsInstance<Element>()
            .associate { it.getAttribute("name") to it.textContent.trim() }
        assertEquals(mapOf("android:breakStrategy" to "simple", "android:hyphenationFrequency" to "normal"), items)
    }

    @Test
    fun `the labels the app makes in code hyphenate the same way`() {
        fun code(path: String) = File("src/main/java/me/proton/sync/$path").readText()
        val helper = code("settings/LabelHyphenation.kt")
        assertTrue(helper.contains("view.breakStrategy = LineBreaker.BREAK_STRATEGY_SIMPLE"))
        assertTrue(helper.contains("view.hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NORMAL"))
        // Every dialog's title, before AppDialogBuilder lets a title it would cut wrap.
        val dialogs = code("settings/AppDialogBuilder.kt")
        val title = dialogs.substringAfter("dialog.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)").substringBefore("\n")
        assertTrue(title, title.contains("{ LabelHyphenation.set(it); showWholeTitle(it) }"))
        /** The block that follows [start] in [source], up to its first closing brace. */
        fun block(source: String, start: String) = source.substringAfter(start).substringBefore("}")
        // The rule editor's condition dialog: its headings, its box and its field button.
        val editor = code("settings/ContactFilterRuleEditorActivity.kt")
        assertTrue(editor.contains("LabelHyphenation.set(fieldSetButton)"))
        assertTrue(block(editor, "val negateBox = CheckBox(this).apply {").contains("LabelHyphenation.set(this)"))
        assertTrue(block(editor, "private fun sectionLabel(text: String)").contains("LabelHyphenation.set(this)"))
        // The settings export's "Include accounts" box.
        val export = code("backup/BackupFlowController.kt")
        assertTrue(block(export, "val checkbox = MaterialCheckBox(activity).apply {").contains("LabelHyphenation.set(this)"))
    }
}
