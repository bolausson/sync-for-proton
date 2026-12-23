package me.proton.sync.settings

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/**
 * The soft hyphens of 2.2.10 (B-032, [SoftHyphens]). Android 12 has no hyphenation patterns for 12 of the app's
 * languages, and no version applies patterns to a word with a hyphen in it, so a long word of a button, a tile or a
 * screen title split between any two letters at a large font size (Polish "Autoprzewijanie", the Finnish tiles at font
 * size 2.0). The translations of those labels carry soft hyphens between syllables instead. They are written as escapes
 * (the repository's rule for invisible characters), sit inside words with two letters or more at each end, stay out of
 * English and out of every string that is not such a label (a label that becomes data strips them, the next test
 * class), and the views that show the labels hyphenate, without which a soft hyphen does nothing. Where the labels are
 * narrowest, every long word of a language Android 12 cannot hyphenate has them. A button whose letter spacing would
 * widen a word at each of them shows them only once a word needs them (SoftHyphenViews, after the item's review). The
 * files are read as in [me.proton.sync.TranslationRegisterTest].
 */
class SoftHyphenStringsTest {

    private companion object {
        const val SHY = '\u00AD'

        /** The labels that may carry soft hyphens: shown by views that hyphenate (buttons, tiles, counts, titles). */
        val LABELS = setOf(
            "backup_btn_export_settings", "backup_btn_import_settings", "backup_data_button", "backup_data_title",
            "backup_decrypt_action", "backup_reminder_enable", "backup_reminder_optout_confirm", "backup_run_now",
            "btn_auto_scroll", "btn_local_to_remote", "btn_open_battery_settings", "btn_reauthenticate",
            "btn_remote_to_local", "btn_send_report", "btn_sync_all_accounts", "btn_sync_all_now", "btn_sync_calendar",
            "btn_sync_contacts", "btn_sync_now", "btn_view_sync_logs", "contact_filter_preview", "contact_filter_save",
            "contact_filters_action_exclude", "contact_filters_add", "contact_filters_templates",
            "link_third_party_licences", "recovery_copy_contacts", "recovery_copy_events", "recovery_setup_button",
            "recovery_try_again", "remote_deletion_delete", "remote_deletion_keep", "sfp_hide_advanced",
            "sfp_show_advanced", "sfp_stat_contacts", "sfp_stat_events", "sfp_sync_all_now", "sfp_tile_backup",
            "sfp_tile_battery", "sfp_tile_logs", "title_sync_logs",
        )

        /**
         * Where the labels are narrowest: a third of the overview's width (the tiles), half of the hero card (the
         * counts), what the log viewer's four icons leave for Auto-scroll, and the buttons that sit two side by side on
         * the contact filter screens.
         */
        val NARROWEST = setOf(
            "sfp_tile_logs", "sfp_tile_backup", "sfp_tile_battery", "sfp_stat_contacts", "sfp_stat_events",
            "btn_auto_scroll", "contact_filters_add", "contact_filters_templates", "contact_filter_preview",
            "contact_filter_save", "remote_deletion_keep", "remote_deletion_delete",
        )

        /**
         * The short labels that hyphenate since 2.2.10, the owner's choice per label (Widget.SyncForProton.Label and
         * LabelHyphenation: the rows' titles and values, the switches' and boxes' labels, headings, the overview's and the
         * empty states' titles, every dialog's title), whose long words carry soft hyphens in some language. A string
         * array or a plural counts by its name. The field names among them are what the rule editor's condition dialog
         * shows on its field button; its spinners, its field picker and its condition rows show them too, without
         * hyphenation, where the soft hyphens do nothing.
         */
        val SHORT_LABELS = setOf(
            "backup_export_title", "backup_import_done_title", "backup_import_title", "backup_include_accounts",
            "backup_reminder_optout_title", "backup_reminder_title", "backup_section_folder", "backup_section_title",
            "backup_test_passphrase_title", "backup_unit_runs", "backup_when_auto_sync_off_label",
            "calendar_future_entries", "calendar_past_entries", "calendar_timeframe_future_title",
            "calendar_timeframe_past_title", "calendar_timeframe_title", "contact_filter_removal_title",
            "contact_filter_tpl_auto_created", "contact_filter_tpl_in_any_group", "contact_filter_tpl_name_and_email",
            "contact_filter_tpl_only_email", "contact_filters_action_sync", "contact_filters_value_all",
            "contact_filters_value_filtered", "contact_filters_value_waiting", "dialog_title_account_name",
            "dialog_title_battery", "dialog_title_calendar_fallback", "dialog_title_choose_plan",
            "dialog_title_contacts_fallback", "dialog_title_display_name", "dialog_title_display_name_recovery",
            "dialog_title_full_resync", "dialog_title_full_resync_all", "dialog_title_future_events",
            "dialog_title_past_events", "dialog_title_sync_failed", "filter_field_email", "filter_field_formatted_name",
            "filter_field_name_suffix", "filter_field_organization", "filter_field_phone", "label_authentication_required",
            "label_background_sync_title", "label_contact_filters", "label_custom_suffix", "label_default_calendar",
            "label_display_name", "label_invite_subject_include_title", "label_language_auto", "label_manual_only",
            "label_name_mode", "label_new_event_holds", "label_new_event_kept", "label_notify_in_progress", "label_off",
            "label_poll_attendee_status", "label_send_email_cancellations", "label_send_email_invites",
            "label_send_email_updates", "label_sync_mode_all", "label_sync_mode_custom", "label_timezone_updates_title",
            "label_trim_old_events", "label_verbose_logging_title", "name_mode_android", "name_mode_family",
            "name_mode_given", "name_mode_nickname", "name_mode_title", "notification_new_event_hold_title",
            "recovery_copy_title", "recovery_setup_question", "recovery_setup_title", "recovery_title",
            "setup_choose_title", "sfp_empty_private_title", "sfp_empty_title", "sfp_hero_awaiting_first_sync",
            "sfp_hero_no_permission", "sfp_hero_nothing_enabled", "sfp_hero_ok", "sfp_hero_sync_off", "sfp_hero_warn", "spp_subscribe_dialog_title",
            "sync_interval_entries", "sync_interval_title", "trim_dialog_title", "trim_value_on", "tz_outdated_title",
        )

        /**
         * The field names the condition dialog's field button can show (VCardContactView.PICKER_FIELDS, through
         * FilterLabels), and its text while none is chosen.
         */
        val FIELD_BUTTON = setOf(
            "filter_field_formatted_name", "filter_field_structured_name", "filter_field_given_name",
            "filter_field_family_name", "filter_field_additional_names", "filter_field_name_prefix",
            "filter_field_name_suffix", "filter_field_phonetic_first", "filter_field_phonetic_middle",
            "filter_field_phonetic_last", "filter_field_nickname", "filter_field_email", "filter_field_phone",
            "filter_field_address_street", "filter_field_address_locality", "filter_field_address_region",
            "filter_field_address_postal_code", "filter_field_address_country", "filter_field_organization",
            "filter_field_title", "filter_field_role", "filter_field_note", "filter_field_url", "filter_field_related",
            "filter_field_birthday", "filter_field_anniversary", "filter_field_custom_date", "filter_field_sip",
            "filter_field_photo", "filter_field_groups", "filter_field_other_content",
            "contact_filter_condition_choose_fields",
        )

        /**
         * Every label that hyphenates since 2.2.10 (and the buttons' labels a dialog takes as its title), by the fewest
         * letters of a word that is wider than the narrowest place the label is shown: Android's font size 2.0, scaled
         * linearly as Android 12 does, on a 360dp phone, beside the longest value of its row (B-032, measured with Roboto:
         * one more than the longest word that fits there, so every word this long does not). Every value beside a title
         * is held to 140dp (160dp for the fall-through), which the titles' numbers count on (LabelHyphenationTest). The
         * field button's names ([FIELD_BUTTON]) are capitals in the platform button's medium weight at 14sp, on a line
         * of about 240dp: the dialog's 95% of the phone's width less its insets, its view's and the button's paddings.
         */
        val WIDE_FROM = mapOf(
            7 to setOf(
                "label_language",
            ),
            8 to setOf(
                "calendar_timeframe_future_title", "calendar_timeframe_past_title", "label_trim_old_events",
            ),
            9 to setOf(
                "contact_filter_condition_field", "contact_filter_condition_fields", "contact_filter_condition_number",
                "contact_filter_condition_op", "contact_filter_condition_value", "label_contact_filters",
                "label_language_auto", "label_name_mode",
            ),
            10 to setOf(
                "contact_filters_empty_title", "contact_filters_fallthrough", "dialog_title_calendar_fallback",
                "dialog_title_contacts_fallback", "label_display_name", "sfp_empty_title", "sync_interval_title",
            ),
            11 to setOf(
                "calendar_future_entries", "calendar_past_entries", "contact_filter_preview",
                "contact_filters_value_all", "contact_filters_value_filtered", "contact_filters_value_waiting",
                "label_days_format", "label_hours_format", "label_manual_only", "label_minutes_format", "label_off",
                "name_mode_android", "name_mode_family", "name_mode_given", "name_mode_nickname", "sync_interval_entries",
                "trim_value_on",
            ),
            12 to setOf(
                "contact_filters_action_exclude", "contact_filters_action_sync",
                // The recovery screen's headline stands where the overview's title does, at its size (2.2.10).
                "recovery_title", "sfp_hero_awaiting_first_sync",
                "sfp_hero_no_permission", "sfp_hero_nothing_enabled", "sfp_hero_ok", "sfp_hero_sync_off", "sfp_hero_warn",
            ),
            13 to setOf(
                "backup_include_calendars_label", "backup_include_contacts_label", "contact_filter_kept_row",
                "label_name_repair",
            ),
            14 to setOf(
                "backup_include_accounts", "label_file_logging_title", "label_subscription",
                "label_timezone_updates_title", "label_verbose_logging_title",
                // The titles of the recovery screen's two cards (2.2.10): 17sp bold on a line of 280dp, fewer letters than fit.
                "recovery_copy_title", "recovery_setup_title", "sfp_empty_private_title",
                "sfp_group_calendar", "sfp_group_contacts", "sfp_login_title",
            ) + FIELD_BUTTON,
            15 to setOf(
                "backup_unit_days", "backup_unit_runs", "contact_filter_condition_negate",
                "label_include_external_calendars", "label_invite_subject_include_title", "label_new_event_holds",
                "label_new_event_kept", "label_notify_in_progress", "label_notify_on_failure",
                "label_poll_attendee_status", "label_send_email_cancellations", "label_send_email_invites",
                "label_send_email_updates", "label_sync_mode_all", "label_sync_mode_custom", "sync_calendar",
                "sync_contacts",
            ),
            16 to setOf(
                "backup_enable_auto", "backup_encrypt_label", "contact_filter_removal_title",
                "label_authentication_required", "remote_deletion_title",
            ),
            17 to setOf(
                "backup_collision_title", "backup_data_title", "backup_decrypt_action", "backup_export_failed_title",
                "backup_export_title", "backup_import_done_title", "backup_import_failed_title",
                "backup_import_passphrase_title", "backup_import_title", "backup_interval_label",
                "backup_reminder_optout_title", "backup_reminder_proton_export", "backup_reminder_title",
                "backup_retention_label", "backup_section_title", "backup_set_passphrase",
                "backup_test_passphrase_title", "backup_when_auto_sync_off_label", "btn_reauthenticate", "btn_remove",
                "btn_sync_all_accounts", "btn_sync_all_now", "btn_sync_calendar", "btn_sync_contacts",
                "calendar_timeframe_title", "contact_filter_preview_title", "contact_filter_tpl_auto_created",
                "contact_filter_tpl_in_any_group", "contact_filter_tpl_name_and_email", "contact_filter_tpl_only_email",
                "contact_filters_templates", "dialog_calibrate_photo_done_title", "dialog_calibrate_photo_title",
                "dialog_title_account_name", "dialog_title_battery", "dialog_title_choose_plan",
                "dialog_title_choose_plan_plain", "dialog_title_display_name", "dialog_title_display_name_recovery",
                "dialog_title_full_resync", "dialog_title_full_resync_all", "dialog_title_future_events",
                "dialog_title_past_events", "dialog_title_remove_account", "dialog_title_sync_failed",
                "label_background_sync_title", "label_custom_suffix", "label_default_calendar",
                "label_log_filter_title", "name_mode_title", "notification_new_event_hold_title",
                "recovery_copy_contacts", "recovery_copy_events", "recovery_setup_button", "recovery_setup_question",
                "recovery_try_again",
                "remove_synced_calendar_title", "remove_synced_contacts_title", "setup_choose_title",
                "spp_manage_dialog_title", "spp_remove_licence_key_title", "spp_subscribe_dialog_title",
                "trim_dialog_title", "tz_outdated_title",
            ),
            19 to setOf(
                "backup_section_contents", "backup_section_encryption", "backup_section_folder",
                "backup_section_schedule",
            ),
            20 to setOf(
                "link_privacy_policy", "link_terms_conditions", "link_third_party_licences",
            ),
        )

        /** The app's languages Android 12 has no hyphenation patterns for (13 brings the first eight, 14 Polish). */
        val NO_PATTERNS_ON_12 = setOf("it", "nl", "cs", "sv", "el", "sk", "lv", "lt", "pl", "ro", "fi", "mt")

        /** A word part this long does not fit the narrowest labels at the largest font sizes without a break point. */
        const val LONG = 9

        /** Material's button text appearance (material 1.14, Base.TextAppearance.MaterialComponents.Button). */
        const val MATERIAL_BUTTON = 0.0892857143f

        /** Material's text appearances a toolbar of the app titles with, by name, and their letter spacing. */
        val MATERIAL_APPEARANCES = mapOf("TextAppearance.MaterialComponents.Headline6" to 0.0125f)

        val ENTRY = Regex("<string name=\"([^\"]+)\"[^>]*>(.*?)</string>", RegexOption.DOT_MATCHES_ALL)
        val PLURALS = Regex("<plurals name=\"([^\"]+)\"[^>]*>(.*?)</plurals>", RegexOption.DOT_MATCHES_ALL)
        val ARRAY = Regex("<string-array name=\"([^\"]+)\"[^>]*>(.*?)</string-array>", RegexOption.DOT_MATCHES_ALL)
        val ITEM = Regex("<item( quantity=\"([^\"]+)\")?[^>]*>(.*?)</item>", RegexOption.DOT_MATCHES_ALL)
        val COMMENT = Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL)
        val ESCAPE = Regex("\\\\u([0-9a-fA-F]{4})")
        val TAG = Regex("<[^>]+>")
    }

    /** Every strings.xml of the app's three source sets, by its folder name (values, values-de, ...) and set. */
    private fun files(): List<Pair<String, File>> =
        listOf("main", "direct", "play").flatMap { set ->
            (File("src/$set/res").listFiles() ?: emptyArray()).filter { it.name.startsWith("values") }.sortedBy { it.name }
                .map { File(it, "strings.xml") }.filter { it.isFile }.map { "$set/${it.parentFile.name}" to it }
        }

    /** [raw] text of a string file: \u escapes, the other backslash escapes and entities decoded. */
    private fun decode(raw: String): String =
        ESCAPE.replace(TAG.replace(raw, "")) { it.groupValues[1].toInt(16).toChar().toString() }
            .replace("\\'", "'").replace("\\\"", "\"").replace("\\n", "\n").replace("\\@", "@").replace("\\?", "?")
            .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'")

    /**
     * The strings of [xml] as (name, text), decoded: each string, each plural's items as name[quantity] and each string
     * array's items as name[index].
     */
    private fun texts(xml: File): List<Pair<String, String>> {
        val text = COMMENT.replace(xml.readText(), "")
        val strings = ENTRY.findAll(text).map { m -> m.groupValues[1] to decode(m.groupValues[2]) }
        val plurals = PLURALS.findAll(text).flatMap { p ->
            ITEM.findAll(p.groupValues[2]).map { "${p.groupValues[1]}[${it.groupValues[2]}]" to decode(it.groupValues[3]) }
        }
        val arrays = ARRAY.findAll(text).flatMap { a ->
            ITEM.findAll(a.groupValues[2]).mapIndexed { i, it -> "${a.groupValues[1]}[$i]" to decode(it.groupValues[3]) }
        }
        return (strings + plurals + arrays).toList()
    }

    /** A plural's or a string array's name without its item. */
    private fun base(name: String) = name.substringBefore('[')

    private fun language(folder: String) = folder.substringAfter("/").removePrefix("values").removePrefix("-").ifEmpty { "en" }

    @Test
    fun `a soft hyphen is written as an escape, never as the invisible character itself`() {
        for ((name, file) in files()) assertFalse("$name holds a raw soft hyphen", file.readText().contains(SHY))
        // And the main translations do carry them, so the checks below cannot pass for want of any.
        val main = files().filter { it.first.startsWith("main/values-") }.sumOf { (_, f) -> texts(f).count { SHY in it.second } }
        assertTrue("only $main soft-hyphenated strings", main >= 100)
    }

    @Test
    fun `every soft hyphen sits inside a word with two letters or more at each end`() {
        val bad = mutableListOf<String>()
        for ((folder, file) in files()) for ((name, text) in texts(file)) {
            text.forEachIndexed { i, c ->
                if (c == SHY && (i == 0 || i == text.lastIndex || !text[i - 1].isLetter() || !text[i + 1].isLetter())) {
                    bad += "$folder $name: a soft hyphen at $i is not between two letters"
                }
            }
            for (part in text.split(Regex("[\\s\\-\u2010]+")).filter { SHY in it }) {
                val pieces = part.split(SHY)
                if (pieces.first().count { it.isLetter() } < 2 || pieces.last().count { it.isLetter() } < 2) {
                    bad += "$folder $name: '${part.replace(SHY, '|')}' leaves fewer than two letters at an end"
                }
            }
        }
        assertEquals(emptyList<String>(), bad)
    }

    @Test
    fun `only the labels of views that hyphenate carry soft hyphens, and English none`() {
        val found = mutableMapOf<String, MutableSet<String>>()
        for ((folder, file) in files()) for ((name, text) in texts(file)) {
            if (SHY in text) found.getOrPut(base(name)) { mutableSetOf() } += folder
        }
        // English has patterns on every version, and a soft hyphen in a string that is not such a label would end up
        // where it does nothing (a dialog message) or in data (a calendar or a rule name).
        assertEquals(emptyMap<String, Set<String>>(), found.filterKeys { it !in LABELS && it !in SHORT_LABELS })
        // So that the check cannot pass on nothing: the short labels have them, plurals and arrays included.
        assertTrue(found.keys.toString(), found.keys.containsAll(listOf("sfp_hero_ok", "sync_interval_entries", "trim_value_on")))
        assertEquals(emptyList<String>(), found.filterValues { folders -> folders.any { language(it) == "en" } }.keys.toList())
    }

    @Test
    fun `where Android 12 has no patterns, every long word of the narrowest labels has break points`() {
        val missing = mutableListOf<String>()
        for ((folder, file) in files()) {
            val lang = language(folder)
            for ((name, text) in texts(file)) {
                if (name !in NARROWEST) continue
                for (word in text.split(Regex("\\s+"))) {
                    val parts = word.split('-', '\u2010')
                    // No version applies its patterns to a word with a hyphen in it: those count in every language.
                    if (lang !in NO_PATTERNS_ON_12 && parts.size == 1) continue
                    for (part in parts) {
                        if (part.count { it.isLetter() } >= LONG && SHY !in part) missing += "$folder $name: '$part'"
                    }
                }
            }
        }
        assertEquals(emptyList<String>(), missing)
    }

    @Test
    fun `where Android 12 has no patterns, every word of a short label too wide for its narrowest place has break points`() {
        // The words of the item's report among them: Polish "zsynchronizowane" (the overview's title), Finnish
        // "sähköpostiperuutuksia" (Send email cancellations), Swedish "Synkroniseringsintervall" (Sync interval).
        val missing = mutableListOf<String>()
        var checked = 0
        for ((folder, file) in files()) {
            val lang = language(folder)
            if (lang == "en") continue
            for ((name, text) in texts(file)) {
                val fewest = WIDE_FROM.entries.firstOrNull { base(name) in it.value }?.key ?: continue
                for (word in text.replace(Regex("%(\\d\\$)?[sd]"), "20").split(Regex("\\s+"))) {
                    val parts = word.trim { !it.isLetterOrDigit() && it != SHY }.split('-', '\u2010')
                    // No version applies its patterns to a word with a hyphen in it: those count in every language.
                    if (lang !in NO_PATTERNS_ON_12 && parts.size == 1) continue
                    for (raw in parts) {
                        val part = raw.trim { !it.isLetterOrDigit() && it != SHY }
                        if (part.count { it.isLetter() } < fewest) continue
                        checked++
                        if (SHY !in part) missing += "$folder $name: '$part'"
                    }
                }
            }
        }
        assertEquals(emptyList<String>(), missing)
        assertTrue("only $checked long words", checked >= 300)
    }

    @Test
    fun `the words the item names break at their syllables`() {
        fun text(lang: String, name: String) =
            texts(File("src/main/res/values-$lang/strings.xml")).single { it.first == name }.second.replace(SHY, '|')
        assertEquals("Au|to|prze|wi|ja|nie", text("pl", "btn_auto_scroll"))
        assertEquals("Synk|ro|noin|ti|lo|ki", text("fi", "sfp_tile_logs"))
        assertEquals("Var|muus|ko|pio", text("fi", "sfp_tile_backup"))
        assertEquals("yh|teys|tie|toa", text("fi", "sfp_stat_contacts"))
        assertEquals("ta|pah|tu|maa", text("fi", "sfp_stat_events"))
        // The labels' (2.2.10): the overview's title, Send email cancellations, Sync interval.
        assertEquals("Wszystko zsyn|chro|ni|zo|wa|ne", text("pl", "sfp_hero_ok"))
        assertEquals("Lähetä säh|kö|pos|ti|pe|ruu|tuk|sia", text("fi", "label_send_email_cancellations"))
        assertEquals("Syn|kro|ni|se|rings|in|ter|vall", text("sv", "sync_interval_title"))
        // The overview's title while nothing is switched on, and while sync is off (the review of B-032): Android 13's
        // break points where they hold, Czech and Slovak "ne|syn|chro" and Lithuanian "ch" whole as round 1 has them.
        assertEquals("Ο συγ|χρο|νι|σμός είναι απε|νερ|γο|ποι|η|μέ|νος", text("el", "sfp_hero_sync_off"))
        assertEquals("Dar niekas ne|sin|chro|ni|zuo|ja|ma", text("lt", "sfp_hero_nothing_enabled"))
        assertEquals("Zatím se nic ne|syn|chro|ni|zu|je", text("cs", "sfp_hero_nothing_enabled"))
        assertEquals("Nic jeszcze nie jest syn|chro|ni|zo|wa|ne", text("pl", "sfp_hero_nothing_enabled"))
        assertEquals("Syn|kro|ni|se|ring|en är avstängd", text("sv", "sfp_hero_sync_off"))
        // The field button's longest names (Finnish has no rules on any version).
        assertEquals("Säh|kö|pos|ti|osoi|te", text("fi", "filter_field_email"))
    }

    @Test
    fun `every state of the overview's title is a label with break points, and the verb lays each one out`() {
        // The review of B-032: two of the title's five states had none (nothing switched on yet; sync off, with no
        // subscription), and the word-breaks verb laid out only the widest state.
        val source = File("src/main/java/me/proton/sync/settings/SyncSettingsActivity.kt").readText()
        val hero = source.substringAfter("private fun updateHeroStatus(").substringBefore("\n    private fun ") +
            source.substringAfter("private fun showHeroNoAccess(").substringBefore("\n    private fun ")
        val titles = (Regex("showHeroWarning\\(R\\.string\\.(\\w+),").findAll(hero) +
            Regex("binding\\.heroTitle\\.setText\\(R\\.string\\.(\\w+)\\)").findAll(hero)).map { it.groupValues[1] }.toSet()
        assertEquals(
            setOf("sfp_hero_ok", "sfp_hero_warn", "sfp_hero_awaiting_first_sync", "sfp_hero_nothing_enabled", "sfp_hero_sync_off", "sfp_hero_no_permission"),
            titles,
        )
        val verb = File("src/main/java/me/proton/sync/settings/WordBreakDebug.kt").readText()
        for (title in titles) {
            assertTrue(title, title in SHORT_LABELS)
            assertEquals(title, 12, WIDE_FROM.entries.single { title in it.value }.key)
            assertTrue(title, verb.contains("R.string.$title"))
        }
        // Each one in the title itself, one at a time, after the layout's own; and every other text of a view the verb
        // sets, the Language row's own name of the language among them.
        assertTrue(verb.contains("others += settings.heroTitle to strings("))
        assertTrue(verb.contains("AppLanguages.name(language)?.let { others += settings.valueLanguage to listOf(it) }"))
        val others = verb.substringAfter("for ((view, texts) in inflated.others) {").substringBefore("view.text = first")
        assertTrue(others, others.contains("view.text = text") && others.contains("layOut(root, width)"))
        assertTrue(others, others.contains("check(view, "))
    }

    @Test
    fun `the field button's names are the field picker's, as FilterLabels names them`() {
        // The rule editor's condition dialog: its field button hyphenates (LabelHyphenation) and shows the names of the
        // fields picked for "has only these fields" (the review of B-032: Finnish "Sähköpostiosoite" is wider than its
        // line at font size 2.0 on a 360dp phone). A platform Button, which spaces no letters: the soft hyphens take no room.
        val labels = File("src/main/java/me/proton/sync/settings/FilterLabels.kt").readText()
        val names = me.proton.sync.contacts.filter.VCardContactView.PICKER_FIELDS.map { field ->
            Regex("RuleField\\.${field.name} -> R\\.string\\.(\\w+)").find(labels)!!.groupValues[1]
        }
        assertEquals(FIELD_BUTTON, names.toSet() + "contact_filter_condition_choose_fields")
        val editor = File("src/main/java/me/proton/sync/settings/ContactFilterRuleEditorActivity.kt").readText()
        assertTrue(editor.contains("val fieldSetButton = Button(this)"))
        assertTrue(editor.contains("LabelHyphenation.set(fieldSetButton)"))
        assertTrue(editor.contains("val choices = VCardContactView.PICKER_FIELDS"))
    }

    @Test
    fun `the views that show these labels hyphenate, which a soft hyphen needs`() {
        val themes = File("src/main/res/values/themes.xml").readText()
        // Every MaterialButton falls back on the theme's materialButtonStyle, which hyphenates (simple: only a word that
        // does not fit a line of its own). The log filter's segments stay on one line with "...", hyphenation off.
        assertTrue(themes.contains("<item name=\"materialButtonStyle\">@style/Widget.SyncForProton.MaterialButton</item>"))
        val button = themes.substringAfter("<style name=\"Widget.SyncForProton.MaterialButton\"").substringBefore("</style>")
        assertTrue(button, button.contains("<item name=\"android:hyphenationFrequency\">normal</item>"))
        assertTrue(button, button.contains("<item name=\"android:breakStrategy\">simple</item>"))
        // The overview's tiles and counts.
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder()
            .parse(File("src/main/res/layout/activity_settings.xml"))
        val ns = "http://schemas.android.com/apk/res/android"
        val views = doc.getElementsByTagName("TextView").let { list -> (0 until list.length).map { list.item(it) as Element } }
        for (name in listOf("sfp_tile_logs", "sfp_tile_backup", "sfp_tile_battery", "sfp_stat_contacts", "sfp_stat_events")) {
            val view = views.single { it.getAttributeNS(ns, "text") == "@string/$name" }
            assertEquals(name, "normal", view.getAttributeNS(ns, "hyphenationFrequency"))
        }
        // The titles: the screens that show them let them wrap (ToolbarTitleTest), and a wrapped title hyphenates.
        assertTrue(File("src/main/java/me/proton/sync/settings/ToolbarTitle.kt").readText()
            .contains("title.hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NORMAL"))
        for ((layout, title) in mapOf(
            "activity_log_viewer.xml" to "title_sync_logs",
            "activity_backup_settings.xml" to "backup_data_title",
            "activity_licences.xml" to "link_third_party_licences",
        )) {
            assertTrue(layout, File("src/main/res/layout/$layout").readText().contains("app:title=\"@string/$title\""))
        }
    }

    /** Every element of [file], in document order. */
    private fun elements(file: File): List<Element> {
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(file)
        val list = doc.getElementsByTagName("*")
        return (0 until list.length).map { list.item(it) as Element }
    }

    /** The app's own styles, by name. */
    private fun styles(): Map<String, Element> =
        listOf("src/main/res/values/themes.xml", "src/main/res/values/styles.xml").flatMap { elements(File(it)) }
            .filter { it.tagName == "style" }.associateBy { it.getAttribute("name") }

    /**
     * [attr] as the app's style [name] or its nearest app style ancestor sets it (an explicit parent, else the name's
     * prefix); null once the chain leaves the app's styles.
     */
    private fun styleValue(styles: Map<String, Element>, name: String, attr: String): String? {
        var style = styles[name]
        while (style != null) {
            val items = (0 until style.childNodes.length).map { style.childNodes.item(it) }.filterIsInstance<Element>()
            items.firstOrNull { it.tagName == "item" && it.getAttribute("name") == attr }?.let { return it.textContent.trim() }
            val explicit = style.getAttribute("parent").removePrefix("@style/")
            style = styles[if (explicit.isNotEmpty()) explicit else style.getAttribute("name").substringBeforeLast('.', "")]
        }
        return null
    }

    /**
     * The letter spacing, in ems, that a layout's [view] draws its text with: its own; a MaterialButton's from its style
     * (the theme's materialButtonStyle without one), else Material's button text appearance; a toolbar title's from its
     * text appearance; a TextView's, a switch's or a box's from its style (a section label's 0.06em), else none.
     */
    private fun letterSpacing(view: Element, styles: Map<String, Element>): Float {
        val android = "http://schemas.android.com/apk/res/android"
        view.getAttributeNS(android, "letterSpacing").takeIf { it.isNotEmpty() }?.let { return it.toFloat() }
        return when (view.tagName) {
            "com.google.android.material.button.MaterialButton" -> {
                val style = view.getAttribute("style").removePrefix("@style/").ifEmpty { "Widget.SyncForProton.MaterialButton" }
                styleValue(styles, style, "android:letterSpacing")?.toFloat() ?: MATERIAL_BUTTON
            }
            "com.google.android.material.appbar.MaterialToolbar" -> {
                val appearance = view.getAttributeNS("http://schemas.android.com/apk/res-auto", "titleTextAppearance")
                    .removePrefix("@style/")
                styleValue(styles, appearance, "android:letterSpacing")?.toFloat()
                    ?: MATERIAL_APPEARANCES.getValue(appearance)
            }
            "TextView", "com.google.android.material.switchmaterial.SwitchMaterial",
            "com.google.android.material.checkbox.MaterialCheckBox" ->
                styleValue(styles, view.getAttribute("style").removePrefix("@style/"), "android:letterSpacing")?.toFloat() ?: 0f
            else -> error("${view.tagName}: no letter spacing known")
        }
    }

    @Test
    fun `a button that spaces its letters shows the soft hyphens only once a word needs them`() {
        // The review of B-032 (2.2.10): Android puts a view's letter spacing after a soft hyphen as after a letter, so in
        // Material's buttons (0.0892857em) each one widened its word at every font size: the Dutch removal question's
        // Ghost buttons read "te le foon". A view that shows one of these labels either spaces its letters the app's way
        // (0.02em or less, or not at all) and shows them as they are, or is a MaterialButton with Material's spacing,
        // which SoftHyphenViews shows without them until a word of the label splits between two letters.
        val styles = styles()
        val android = "http://schemas.android.com/apk/res/android"
        val tracked = mutableSetOf<String>()
        val plain = mutableSetOf<String>()
        for (file in File("src/main/res/layout").listFiles().orEmpty().filter { it.name.endsWith(".xml") }.sortedBy { it.name }) {
            for (view in elements(file)) {
                val text = view.getAttributeNS(android, "text").ifEmpty {
                    view.getAttributeNS("http://schemas.android.com/apk/res-auto", "title")
                }.removePrefix("@string/")
                if (text !in LABELS && text !in SHORT_LABELS) continue
                val where = "${file.name} $text"
                if (SoftHyphens.widens(letterSpacing(view, styles))) {
                    assertEquals(where, "com.google.android.material.button.MaterialButton", view.tagName)
                    tracked += where
                } else {
                    plain += where
                }
            }
        }
        // So that the check cannot pass on nothing: the item's Auto-scroll and the removal question are Material's
        // spacing; the tiles, the counts, the Soft buttons and the titles the app's.
        assertTrue(tracked.toString(), tracked.containsAll(listOf(
            "activity_log_viewer.xml btn_auto_scroll", "activity_contact_filter_rules.xml remote_deletion_keep",
            "activity_contact_filter_rules.xml contact_filters_add", "settings_account_card.xml sfp_show_advanced",
        )))
        assertTrue(plain.toString(), plain.containsAll(listOf(
            "activity_settings.xml sfp_tile_logs", "activity_settings.xml sfp_stat_events",
            "settings_account_card.xml btn_sync_all_now", "activity_log_viewer.xml title_sync_logs",
            "activity_backup_settings.xml backup_data_title", "activity_login.xml btn_view_sync_logs",
            // The short labels (2.2.10): row titles, a heading, the empty state's title.
            "settings_account_card.xml sync_interval_title", "activity_backup_settings.xml backup_section_folder",
            "activity_settings.xml sfp_empty_title",
        )))
        // A section label spaces its letters 0.06em, so none of the strings the section labels show carries soft hyphens
        // (the check above would fail on one): the account card's groups, the overview's sections and the rule editor's.
        val sections = listOf("activity_settings.xml", "settings_account_card.xml", "activity_contact_filter_rule_editor.xml")
            .flatMap { elements(File("src/main/res/layout/$it")) }
            .filter { it.tagName == "TextView" && SoftHyphens.widens(letterSpacing(it, styles)) }
        assertTrue(sections.size.toString(), sections.size >= 10)

        // Every such button gets its check: a screen's once its onCreate is done, an account card's as the settings
        // screen builds it, a dialog's when AppDialogBuilder creates it. Each one checks the spacing itself.
        fun code(path: String) = File("src/main/java/me/proton/sync/$path").readText()
        val app = code("ProtonSyncApp.kt").substringAfter("override fun onCreate() {").substringBefore("\n    }\n")
        assertTrue(app.contains("registerActivityLifecycleCallbacks(me.proton.sync.settings.SoftHyphenViews.screens)"))
        val views = code("settings/SoftHyphenViews.kt")
        assertTrue(views.contains("activity.window?.peekDecorView()?.let(::showWhenNeededIn)"))
        assertTrue(views.contains("if (!SoftHyphens.widens(view.letterSpacing) || view.getTag(R.id.soft_hyphen_label) != null) return"))
        // The frame in which the text changes is skipped, so the next one shows the button laid out with it.
        assertTrue(views.contains("override fun onPreDraw(): Boolean = !settle()"))
        val cards = code("settings/SyncSettingsActivity.kt").substringAfter("private fun buildAccountCards() {")
        val check = cards.indexOf("SoftHyphenViews.showWhenNeededIn(cardBinding.root)")
        assertTrue(check in 0 until cards.indexOf("container.addView(cardBinding.root, container.childCount - 1)"))
        assertTrue(code("settings/AppDialogBuilder.kt").contains(
            "for (which in BUTTONS) dialog.getButton(which)?.let { wrapLabel(it); SoftHyphenViews.showWhenNeeded(it) }"
        ))
        // The debug verbs lay their screens out with the same checks, so they measure what the screens show.
        assertTrue(code("settings/WordBreakDebug.kt").contains("SoftHyphenViews.showWhenNeededIn(root)"))
        assertTrue(code("settings/RuleEditorDebug.kt").contains("SoftHyphenViews.showWhenNeededIn(binding.root)"))

        // Labels that leave the app's views lose them: a notification's actions (drawn by the shade on one line, in its
        // own style) and the copied log's label.
        val notifications = code("SyncNotificationHelper.kt")
        assertTrue(notifications.contains("SoftHyphens.strip(context.getString(R.string.remote_deletion_delete))"))
        assertTrue(notifications.contains("SoftHyphens.strip(context.getString(R.string.remote_deletion_keep))"))
        assertTrue(code("settings/LogViewerActivity.kt").contains("SoftHyphens.strip(getString(R.string.title_sync_logs))"))
        // The recovery screen's headline is its notification's title too (2.2.10).
        assertTrue(code("recovery/RecoveryNotice.kt").contains(".setContentTitle(SoftHyphens.strip(context.getString(R.string.recovery_title)))"))
    }

    @Test
    fun `a label that leaves the app's views loses its soft hyphens`() {
        // A template's title becomes the rule's name, stored, exported and edited; a notification's title is drawn by the
        // shade and read by other apps.
        val rules = File("src/main/java/me/proton/sync/settings/ContactFilterRulesActivity.kt").readText()
        assertTrue(rules.contains("val rule = template.build(SoftHyphens.strip(getString(template.titleRes)))"))
        val notifications = File("src/main/java/me/proton/sync/SyncNotificationHelper.kt").readText()
        val holdTitle = "SoftHyphens.strip(context.getString(R.string.notification_new_event_hold_title))"
        assertEquals(2, notifications.split(holdTitle).size - 1)
        val at = notifications.indexOf("if (isFilter) R.string.contact_filter_removal_title")
        assertTrue(at > 0)
        val removal = notifications.substring(notifications.lastIndexOf(".setContentTitle(", at), at)
        assertTrue(removal, removal.contains("SoftHyphens.strip("))
    }

    @Test
    fun `a new rule's name keeps no soft hyphen from the Add rule label`() {
        // The Add rule button is narrow, so its label has them; the name a new rule starts with is that label, and a
        // name is stored, exported and edited.
        val source = File("src/main/java/me/proton/sync/settings/ContactFilterRulesActivity.kt").readText()
        assertTrue(source.contains("name = SoftHyphens.strip(context.getString(R.string.contact_filters_add)),"))
        assertEquals("Pievienot noteikumu", SoftHyphens.strip("Pie\u00ADvie\u00ADnot no\u00ADtei\u00ADku\u00ADmu"))
        assertEquals("Add rule", SoftHyphens.strip("Add rule"))
    }
}
