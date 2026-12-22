package me.proton.sync.settings

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Since 2.2.3 a reason, an error or an instruction is a message with OK ([AppDialogBuilder.showMessage]), not a toast:
 * Android 12 and later cut a toast after two lines, and most of these ran longer than that in some of the app's
 * languages at a larger font size, some already at the default one. Toasts are left to confirmations and progress
 * notes. Source checks, comment lines skipped as in [DialogBuilderSourceTest].
 */
class MessageDialogRuleTest {

    private val sources: List<File> = listOf("src/main/java", "src/direct/java", "src/play/java")
        .map(::File)
        .filter { it.isDirectory }
        .flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }

    /** [file]'s code without its comment lines, on one line with single spaces. */
    private fun code(file: File): String = file.readLines()
        .filterNot { line -> line.trimStart().let { it.startsWith("//") || it.startsWith("*") || it.startsWith("/*") } }
        .joinToString(" ")
        .replace(Regex("\\s+"), " ")

    private fun code(path: String): String = code(File("src/$path"))

    /** Every text a toast showed until 2.2.3 that is a message now (the plurals name_repair_partial included). */
    private val messages = listOf(
        "setup_choose_saved_inactive", "backup_toast_set_passphrase_first", "backup_passphrase_not_set",
        "contact_filter_preview_failed", "contact_filter_needs_condition", "contact_filter_needs_name",
        "contact_filters_saved", "error_session_expired", "default_calendar_unreachable", "default_calendar_refused",
        "toast_log_too_large_to_copy", "toast_export_failed", "error_no_files_app", "trim_read_failed", "name_repair_failed",
        "name_repair_partial", "name_mode_changed", "toast_resync_in_flight", "sync_disabled_no_subscription",
        "toast_resync_skipped", "toast_sync_nothing_enabled", "toast_display_name_blank", "toast_display_name_taken",
        "toast_display_name_renamed", "toast_display_name_failed", "error_display_name_colon", "toast_resync_failed",
        "toast_send_report_failed",
        "spp_manage_error", "spp_manage_unavailable", "spp_manage_no_connection", "spp_no_browser",
        "error_billing_unavailable",
    )

    /** "<file>: <call>" for every toast: Toast.makeText up to its show(), and the direct BillingUi's toast(activity, ...). */
    private fun toastCalls(): List<String> = sources.flatMap { file ->
        val squashed = code(file)
        val made = Regex("""Toast\.makeText\(.*?\.show\(\)""").findAll(squashed).map { it.value }
        val helper = Regex("""\btoast\(activity, [^)]*\)""").findAll(squashed).map { it.value }
        (made + helper).map { "${file.name}: $it" }.toList()
    }

    @Test
    fun `the sources are found`() {
        // Gradle runs unit tests in the module folder; a wrong folder would make the checks below pass on nothing.
        assertTrue("${sources.size} Kotlin files", sources.size > 100)
        assertTrue(toastCalls().joinToString("\n"), toastCalls().size > 10)
    }

    @Test
    fun `no reason, error or instruction is a toast`() {
        val found = toastCalls().filter { call -> messages.any { Regex("""\b$it\b""").containsMatchIn(call) } }
        assertEquals("Show these with AppDialogBuilder.showMessage: a toast cuts them after two lines", "", found.joinToString("\n"))
    }

    @Test
    fun `the message has OK, and a screen finishing or gone gets the toast instead of a crash`() {
        val helper = code("main/java/me/proton/sync/settings/AppDialogBuilder.kt")
        assertTrue(
            helper,
            helper.contains(
                "if (activity.isFinishing || activity.isDestroyed) { " +
                    "Toast.makeText(activity.applicationContext, text, Toast.LENGTH_LONG).show() onClosed?.invoke() return }"
            )
        )
        assertTrue(helper, helper.contains(".setMessage(text) .setPositiveButton(android.R.string.ok, null)"))
        assertTrue(helper, helper.contains(".apply { if (onClosed != null) setOnDismissListener { onClosed() } } .show()"))
        // A string is read through the screen: below Android 13 only an activity's context carries the in-app language.
        assertTrue(helper, helper.contains("showMessage(activity, activity.getText(text), title, onClosed)"))
    }

    @Test
    fun `the setup chooser and the rule editor go on only when their message closes`() {
        val login = code("main/java/me/proton/sync/account/LoginActivity.kt")
        assertTrue(
            login.contains(
                "if (!syncAllowed && (picked[0] || picked[1])) { " +
                    "AppDialogBuilder.showMessage(this, R.string.setup_choose_saved_inactive, onClosed = then) } else { then() }"
            )
        )
        // The rule is stored first; the editor closes with the message, not under it.
        val save = code("main/java/me/proton/sync/settings/ContactFilterRuleEditorActivity.kt").substringAfter("private fun save() {", "")
        val stored = save.indexOf("ContactFilterStore.save(")
        val closed = save.indexOf("AppDialogBuilder.showMessage(this, R.string.contact_filters_saved) { finish() } }")
        assertTrue(save, stored >= 0 && closed > stored)
    }

    @Test
    fun `an answer posted after background work goes through the helper, which knows a screen that is gone`() {
        val viewer = code("main/java/me/proton/sync/settings/LogViewerActivity.kt")
        assertTrue(viewer, viewer.contains("AppDialogBuilder.showMessage(this, R.string.toast_log_too_large_to_copy)"))
        assertTrue(
            viewer,
            viewer.contains("handler.post { AppDialogBuilder.showMessage(this, getString(R.string.toast_export_failed, e.message ?: \"\")) }")
        )
        val activity = code("main/java/me/proton/sync/settings/SyncSettingsActivity.kt")
        // Send report to developer, on the settings screen and the recovery screen (2.2.10).
        val report = code("main/java/me/proton/sync/settings/SendReport.kt")
        assertTrue(
            report,
            report.contains(
                "activity.runOnUiThread { AppDialogBuilder.showMessage(activity, " +
                    "activity.getString(R.string.toast_send_report_failed, e.message ?: \"\")) }"
            )
        )
        assertTrue(activity.contains("private fun sendReport() = SendReport.start(this)"))
        // Both re-sync directions, from a job that outlives the screen.
        val failed = "withContext(Dispatchers.Main) { " +
            "AppDialogBuilder.showMessage(this@SyncSettingsActivity, getString(R.string.toast_resync_failed, e.message ?: \"\")) }"
        assertEquals(2, Regex(Regex.escape(failed)).findAll(activity).count())
    }
}
