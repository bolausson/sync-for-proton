package me.proton.sync.settings

import android.app.Activity
import android.content.Intent
import me.proton.sync.R
import me.proton.sync.SyncLog

/**
 * "Send report to developer": the user's mail app with a report and the debug log attached, for the settings screen and,
 * since 2.2.10, the recovery screen ([RecoveryActivity]). It needs neither the sync database nor a session.
 */
internal object SendReport {

    /** Recipient of the "Send report" e-mail: the app's support address, as on its website. */
    private const val REPORT_EMAIL = "support+spp@olausson.de"

    /**
     * Compose a report e-mail with the debug log attached.
     *
     * Delegates to [me.proton.sync.DebugLog], so this produces byte-for-byte what the log
     * viewer produces. It used to run its own `logcat` dump through a second, separately
     * maintained tag allowlist that had drifted from the viewer copy, so the same fault
     * reported from the same phone yielded different evidence depending on which screen the
     * user happened to be on. There is also no longer an "empty log" branch to handle: the
     * log no longer comes from logcat, so a ROM that restricts logcat cannot empty it.
     */
    fun start(activity: Activity) {
        val versionName = try {
            activity.packageManager.getPackageInfo(activity.packageName, 0).versionName
        } catch (_: Exception) { "?" }
        val body = activity.getString(
            R.string.send_report_body_template,
            versionName,
            if (SyncLog.isVerboseEnabled()) "on" else "off",
            android.os.Build.MANUFACTURER,
            android.os.Build.MODEL,
            android.os.Build.VERSION.RELEASE
        )
        // Off the main thread: building the artefact shells out to logcat for the supplementary
        // section, and the mail intent writes it to a file in the app's cache.
        Thread {
            try {
                val intent = me.proton.sync.DebugLog.mailIntent(
                    activity,
                    REPORT_EMAIL,
                    activity.getString(R.string.send_report_subject, versionName),
                    body
                )
                activity.runOnUiThread {
                    activity.startActivity(
                        Intent.createChooser(intent, activity.getString(R.string.send_report_chooser_title))
                    )
                }
            } catch (_: me.proton.sync.DebugLog.NeedsPhoneRestart) {
                // A log that only a phone restart lets through says so, not a mail app that could not open (B-096;
                // DebugLog logs why).
                activity.runOnUiThread { AppDialogBuilder.showMessage(activity, R.string.error_log_share_restart) }
            } catch (e: Exception) {
                SyncLog.w("SyncSettings", "Failed to compose report: ${e.message}")
                // A message (the error's text has any length), or the toast if the screen closed meanwhile.
                activity.runOnUiThread { AppDialogBuilder.showMessage(activity, activity.getString(R.string.toast_send_report_failed, e.message ?: "")) }
            }
        }.apply { isDaemon = true }.start()
    }
}
