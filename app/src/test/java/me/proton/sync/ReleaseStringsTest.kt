package me.proton.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The strings 2.0.2 to 2.0.4 added or reworded, and the ones a later release put on screen, exist once in every language,
 * in the main set and in the direct flavour's subscription set, and none of them has an em or en dash. A language without
 * one falls back to English on that screen, which lint reports only as a warning. The keys 2.0.2, 2.0.4 and 2.2.0
 * removed stay removed. The files are read as in
 * [me.proton.sync.billing.ActiveStatusLineTest]; app/build.gradle.kts declares both sets as test inputs, so an
 * edited translation alone re-runs this test.
 */
class ReleaseStringsTest {

    private companion object {
        /** U+2014 and U+2013, written by code point so this source holds neither character. */
        val EM_DASH = Char(0x2014)
        val EN_DASH = Char(0x2013)
    }

    private val mainKeys = listOf(
        // 2.2.10: the recovery screen and its notification (RecoveryActivity, RecoveryNotice).
        "recovery_title", "recovery_notification_text", "recovery_text_lost", "recovery_text_not_answering",
        "recovery_text_incomplete", "recovery_not_affected", "recovery_not_affected_waiting", "recovery_nothing_waiting",
        "recovery_not_on_proton", "recovery_cannot_tell", "recovery_only_here", "recovery_copy_title", "recovery_copy_text",
        "recovery_copy_contacts", "recovery_copy_events", "recovery_saving", "recovery_saved", "recovery_not_saved",
        "recovery_too_large", "recovery_unfinished", "recovery_no_permission", "recovery_setup_title", "recovery_setup_text", "recovery_setup_button", "recovery_setup_question",
        "recovery_setup_uploaded_later", "recovery_setup_contact_twice", "recovery_try_again",
        // 2.2.10: why a birthday entered with its birth year 1958 does not go up (ProtonDates).
        "notification_events_rejected_date",
        // 2.2.15: its heading is neutral, so Proton's own error says whose it is
        "notification_events_rejected_by_proton",
        // B-031: "(no title)" of its own for the rejection notices and the new-event prompt
        "notification_events_rejected_untitled",
        "notification_new_event_hold_untitled",
        // B-107: the contact filter removal question without the notification
        "contact_filters_value_waiting",
        "contact_filter_kept_row",
        "contact_filter_kept_body",
        "contact_filter_kept_ask_again",
        "error_login_verification_refused",
        "error_login_account_disabled",
        "error_login_sso_unsupported",
        "error_login_untrusted_server",
        "error_login_proton_refused",
        "error_login_unexpected",
        "label_subscription_none",
        // B-149: that a subscription is required, on the sign-in screen and in the guide
        "subscription_needed",
        "label_subscription_trial_days",
        "label_subscription_required",
        "setup_choose_saved_inactive",
        "sfp_hero_sync_off",
        "sfp_hero_subtitle_sync_off",
        "label_subscription_suspended_play",
        "info_verbose_logging_body",
        "info_file_logging_body",
        "backup_result_done",
        "backup_result_partial",
        // 2.2.0: the interval row, its info dialog and its picker read "Sync interval".
        "sync_interval_title",
        // 2.2.0: the Default calendar row with its dialogs and toasts, a new event held in a shared calendar (its
        // notification, buttons and info text), and the reworded calendar sync info.
        "label_default_calendar",
        "info_default_calendar_body",
        "default_calendar_connecting",
        "default_calendar_changed",
        "default_calendar_unreachable",
        "default_calendar_refused",
        "default_calendar_none_own",
        "default_calendar_incomplete",
        "notification_new_event_hold_title",
        "notification_new_event_hold_body",
        "notification_new_event_hold_body_unknown_app",
        "action_new_event_move",
        "action_new_event_publish",
        "info_new_event_holds_body",
        "info_sync_calendar_body",
        // 2.2.0: Android's automatic sync switch (the overview line while it is off, the interval and Fallback full
        // sync texts, the Backups switch with its info text and skipped line), and the reworded Remove older events
        // info; info_verbose_logging_body, reworded too, is pinned above.
        "sfp_auto_sync_off",
        "sfp_event_loop_subtitle",
        "info_event_loop_body",
        "info_fallback_full_sync_body",
        "backup_when_auto_sync_off_label",
        "info_backup_when_auto_sync_off_body",
        "backup_last_skipped_auto_sync_off",
        "info_trim_old_events_body",
        // 2.2.0: the four failure texts that say "Tap Sync to try again." while Android retries no failed sync.
        "error_no_internet_tap_sync",
        "error_too_many_requests_tap_sync",
        "error_server_error_tap_sync",
        "error_connection_interrupted_tap_sync",
        // 2.2.0: the lasting notices of the contact and event deletions Proton refused three times in a row.
        "notification_contacts_delete_refused_title",
        "notification_contacts_delete_refused_summary",
        "notification_events_delete_refused_title",
        "notification_events_delete_refused_summary",
        // 2.2.3: the re-sync's progress toasts, shortened to fit a toast's two lines (toast_redownloading and
        // toast_uploading in Estonian only).
        "toast_preparing_resync",
        "toast_redownloading",
        "toast_uploading",
        // 2.2.3: the new-event prompt's notification buttons, one word each; the dialog keeps action_new_event_move,
        // remote_deletion_keep and action_new_event_publish.
        "notification_new_event_hold_move",
        "notification_new_event_hold_keep",
        "notification_new_event_hold_publish",
        // 2.2.4: Proton asking for a human verification during a sync: its notification and the card's reason.
        "notification_verification_title",
        "notification_verification_message",
        "error_verification_required",
        "info_2fa_after_captcha",
        // B-096: the debug log cannot be shared until the phone restarts.
        "error_log_share_restart",
        // 2.2.10: the lasting notices of contact edits and event uploads that could not be saved to Proton at three syncs.
        "notification_contacts_edit_refused_title",
        "notification_contacts_edit_refused_summary",
        "notification_events_upload_refused_title",
        "notification_events_upload_refused_summary",
        // 2.2.10 (B-115): the last-backup line gives the date and the result their own sentences, and a failure the app
        // knows reads as a sentence instead of its code; a run that wrote nothing says why (nothing selected, nothing
        // read, nothing found), and 2.2.9's record of one, which did not, says only that nothing was saved.
        "backup_last_run",
        "backup_last_run_date",
        "backup_result_failed_because",
        "backup_failure_no_accounts",
        "backup_failure_nothing_selected",
        "backup_failure_nothing_read",
        "backup_failure_nothing_found",
        "backup_failure_nothing_saved",
        "backup_failure_no_passphrase",
        "backup_failure_passphrase_unreadable",
        "backup_failure_write_failed",
        "backup_failure_phone_full",
        "backup_failure_timeout",
        // 2.2.10 (B-122): an interval in whole hours the picker does not offer, and the hint of the custom day count,
        // English in every language until then; the custom day count's message, one sentence of its own (it was
        // dialog_message_enter_value around label_days, wrong in ten languages).
        "label_hours_format",
        "hint_custom_days",
        "dialog_message_enter_days",
        // 2.3.3 (B-143): the account page's own way to the full re-sync, until then only a long press.
        "label_full_resync",
        // 2.3.3 (B-145): the setup guide.
        "guide_title", "guide_step", "guide_done", "guide_battery_done", "guide_apps_title", "guide_apps_body", "guide_apps_contacts",
        "guide_apps_calendar", "guide_apps_proton", "guide_open_contacts", "guide_open_calendar", "guide_no_app",
        // 2.2.10: no colon in a new account's name, at the alias prompt or in the Display name rename (KeyManager keeps an
        // account's rings under "<name>:...", AccountIdentity.hasKeySeparator).
        "error_display_name_colon",
        // 2.3.2 (B-045): refusals that trying again does not get past, and what does.
        "error_app_version",
        "error_login_account_refused",
        "error_login_proton_answer",
        "error_login_old_account",
    )

    private val directKeys = listOf(
        "spp_btn_remove_licence_key",
        "spp_remove_licence_key_title",
        "spp_remove_licence_key_message",
        "spp_remove_licence_key_confirm",
        "spp_remove_licence_key_done",
        "spp_btn_enter_subscription_id",
        "spp_subscribe_dialog_title",
        "spp_subscribe_dialog_message",
        "spp_subscribe_activated",
        "spp_subscribe_error_not_found",
        "spp_subscribe_error_wrong_product",
        "spp_subscribe_error_cancelled",
        "spp_subscribe_error_kept_current",
        "spp_subscribe_error_play_order",
        "spp_subscribe_error_transaction_mistyped",
        "spp_subscribe_error_transaction_not_found",
        "spp_subscribe_error_transaction_wrong_product",
        "spp_subscribe_error_transaction_not_ready",
        "spp_subscribe_error_email",
        "spp_subscribe_error_mistyped",
        "spp_subscribe_error_not_an_id",
        "spp_subscribe_error_several_ids",
        "spp_subscribe_error_too_long",
        "spp_manage_note",
    )

    // spp_subscribe_error_transaction said a transaction id was not a subscription id; the dialog takes one now, and
    // the transaction answers have their own keys.
    private val removedKeys = listOf(
        "label_subscription_trial", "spp_subscribe_open_checkout", "spp_subscribe_error_transaction",
        // 2.0.4: three counts in one string; a template with three plurals replaces each.
        "backup_result_success", "backup_result_incomplete",
        // 2.2.0: the event loop is gone; the interval row reads sync_interval_title.
        "label_event_loop_interval", "dialog_title_event_loop_interval",
        // 2.2.0, before release: a skipped scheduled backup has a line of its own (backup_last_skipped_auto_sync_off)
        // instead of a result that took the last backup's place.
        "backup_result_skipped_auto_sync_off",
        // 2.2.10 (B-122): a day count of 0 reads as 1 day (SyncPreferences.calendarRangeDays), no longer "All"; and the
        // custom value dialog takes days only, no interval list offering a custom one. Its message is one sentence of
        // its own, dialog_message_enter_days: "Enter value in %s:" around the word "days" read wrong in ten languages.
        "label_all", "label_minutes", "dialog_message_enter_value", "label_days",
    )

    /** values plus every values-xx that has a strings.xml: English and the 24 translations. */
    private fun languages(sourceSet: String): List<File> =
        File("src/$sourceSet/res").listFiles()!!
            .filter { it.name == "values" || Regex("values-[a-z]{2}").matches(it.name) }
            .map { File(it, "strings.xml") }
            .filter { it.isFile }
            .sortedBy { it.parentFile!!.name }

    private fun label(xml: File) = "${xml.parentFile!!.parentFile!!.parentFile!!.name}/${xml.parentFile!!.name}"

    /**
     * A \u escape, as values-et and other files write some characters: the backslashes before it (group 1) are an even
     * run, so its own backslash is not escaped.
     */
    private val escape = Regex("""(?<!\\)((?:\\\\)*)\\u([0-9a-fA-F]{4})""")

    /** A numeric character reference, decimal or hexadecimal. */
    private val characterReference = Regex("&#(?:([0-9]+)|x([0-9a-fA-F]+));")

    /**
     * [raw] with its numeric character references and then its \u escapes decoded, in the resource compiler's order
     * (the XML parser resolves references before aapt2 reads backslash escapes), so the checks see the text as Android
     * shows it: an escaped dash or space is a dash or space, and a \u after an escaped backslash stays as written.
     */
    private fun decoded(raw: String): String =
        escape.replace(
            characterReference.replace(raw) {
                val (decimal, hex) = it.destructured
                String(Character.toChars(if (hex.isNotEmpty()) hex.toInt(16) else decimal.toInt()))
            }
        ) { it.groupValues[1] + it.groupValues[2].toInt(16).toChar() }

    /**
     * The text of the string or plurals named [key], decoded ([decoded]), or null; fails when the name is declared more
     * than once.
     */
    private fun value(xml: File, key: String): String? {
        val text = xml.readText()
        val declarations = Regex("<(string|plurals) name=\"${Regex.escape(key)}\"").findAll(text).count()
        assertTrue("${label(xml)}: $key is declared $declarations times", declarations <= 1)
        return Regex("<(string|plurals) name=\"${Regex.escape(key)}\"[^>]*>(.*?)</\\1>", RegexOption.DOT_MATCHES_ALL)
            .find(text)?.groupValues?.get(2)?.let { decoded(it) }
    }

    private fun assertComplete(sourceSet: String, keys: List<String>) {
        val files = languages(sourceSet)
        assertEquals(files.joinToString { label(it) }, 25, files.size)
        for (xml in files) {
            for (key in keys) {
                val text = value(xml, key)
                assertNotNull("${label(xml)}: $key is missing", text)
                assertTrue("${label(xml)}: $key is empty", text!!.isNotBlank())
                assertFalse(
                    "${label(xml)}: $key has an em or en dash: $text",
                    text.contains(EM_DASH) || text.contains(EN_DASH),
                )
            }
        }
    }

    @Test
    fun `every language has the main strings, without a dash`() = assertComplete("main", mainKeys)

    @Test
    fun `every language has the direct subscription strings, without a dash`() = assertComplete("direct", directKeys)

    @Test
    fun `every plural form of the trial line shows the day count`() {
        for (xml in languages("main")) {
            val items = Regex("<item quantity=\"(\\w+)\">(.*?)</item>")
                .findAll(value(xml, "label_subscription_trial_days")!!).toList()
            assertTrue("${label(xml)}: no quantities", items.any { it.groupValues[1] == "other" })
            for (item in items) {
                assertTrue("${label(xml)}: ${item.groupValues[1]}: ${item.groupValues[2]}", item.groupValues[2].contains("%1\$d"))
            }
        }
    }

    @Test
    fun `the new-event prompt's notification buttons are one short word in every language`() {
        // Android puts the three on one line and cuts a longer label; Verschieben and Verplaatsen are the longest, 11.
        for (xml in languages("main")) {
            for (key in listOf("notification_new_event_hold_move", "notification_new_event_hold_keep", "notification_new_event_hold_publish")) {
                val text = value(xml, key)!!
                assertFalse("${label(xml)}: $key: $text", text.any { it.isWhitespace() } || text.contains('%'))
                assertTrue("${label(xml)}: $key: $text", text.length <= 11)
            }
        }
    }

    @Test
    fun `no language names the seller or quotes a Manage subscription link Paddle's email does not have`() {
        // Checked against a real Paddle email (2.0.3): "Manage subscription" is a heading there, in the customer's
        // language, over a payment-method link and a cancel link; and the seller's display name is no longer BEO.
        for (xml in languages("direct")) {
            for (key in listOf("spp_subscribe_dialog_message", "spp_manage_note")) {
                val text = value(xml, key)!!
                assertFalse("${label(xml)}: $key names BEO: $text", text.contains("BEO"))
                assertFalse("${label(xml)}: $key quotes Manage subscription: $text", text.contains("Manage subscription"))
            }
            val message = value(xml, "spp_subscribe_dialog_message")!!
            for (kept in listOf("sub_", "txn_", "Paddle", "Google Play")) {
                assertTrue("${label(xml)}: the dialog lost $kept: $message", message.contains(kept))
            }
        }
    }

    /**
     * A quote opened with „ closes with a typographic mark (“ or ”). An unescaped ASCII " is Android's own quoting
     * character: the resource compiler drops it, and the screen showed an opened quote that never closed (15 texts
     * until 2.0.4). \u escapes are read decoded, as values-et writes them.
     */
    @Test
    fun `no quote opened with the low mark closes with an ASCII quote`() {
        val open = Char(0x201E)
        val bad = Regex("$open[^\"“”<]*?(?<!\\\\)\"")
        for (xml in languages("main") + languages("direct")) {
            val text = decoded(xml.readText())
            val found = bad.findAll(text).map { it.value }.toList()
            assertTrue("${label(xml)}: $found", found.isEmpty())
        }
    }

    @Test
    fun `the removed strings stay removed`() {
        for (xml in languages("main") + languages("direct")) {
            val text = xml.readText()
            for (key in removedKeys) {
                assertFalse("${label(xml)}: $key is back", text.contains("name=\"$key\""))
            }
        }
    }
}
