package me.proton.sync.backup

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import me.proton.sync.Plurals
import me.proton.sync.R
import me.proton.sync.SyncPreferences
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Why a backup run failed, as the app knows it: the exporter's own refusals (BackupDataExporter.Result.Failure) and the
 * scheduled run's time limit (BackupScheduleWorker). Stored by its [code] and worded by [text] in the app's language when
 * shown: on the Backups screen, in the dialog after "Back up now" and in the scheduled run's notification. Up to 2.2.9
 * the code itself was shown ("Backup failed: no_passphrase"), in every language; it is still the text 2.2.9 stored after
 * "Backup failed: ", so such a result is read as its reason ([BackupResultLines.legacy]).
 *
 * A run that has no file to write says why: nothing was selected, something could not be read, or there was nothing.
 * Up to 2.2.9 all three were "nothing_to_back_up", so a first backup whose reads had all failed (the account had to sign
 * in again, Proton was out of reach) said there was nothing to back up. Which of the three such a record was is not
 * known, so it reads as [NOTHING_SAVED].
 */
enum class BackupFailure(val code: String, @StringRes val text: Int) {
    NO_ACCOUNTS("no_accounts", R.string.backup_failure_no_accounts),

    /** Neither "Calendars" nor "Contacts" is ticked: the run stops before it unlocks a key or asks Proton anything. */
    NOTHING_SELECTED("nothing_selected", R.string.backup_failure_nothing_selected),

    /** No file to write, and a read failed: an account's keys did not unlock, or a calendar or contact fetch failed. */
    NOTHING_READ("nothing_read", R.string.backup_failure_nothing_read),

    /** No file to write, every read done: Proton had no calendar and no contact of the types selected. */
    NOTHING_FOUND("nothing_found", R.string.backup_failure_nothing_found),

    /** 2.2.9's code for the three above, so only read from what 2.2.9 stored: no run of this version records it. */
    NOTHING_SAVED("nothing_to_back_up", R.string.backup_failure_nothing_saved),

    NO_PASSPHRASE("no_passphrase", R.string.backup_failure_no_passphrase),
    PASSPHRASE_UNREADABLE("passphrase_unreadable", R.string.backup_failure_passphrase_unreadable),
    WRITE_FAILED("write_failed", R.string.backup_failure_write_failed),

    /** The app's own storage did not hold the backup while it was made ([BackupSpool], 2.3.2); [WRITE_FAILED] is the user's folder. */
    PHONE_FULL("phone_full", R.string.backup_failure_phone_full),
    TIMEOUT("timeout", R.string.backup_failure_timeout);

    companion object {
        /** The reason stored as [code], or null for a code this version does not know. */
        fun of(code: String): BackupFailure? = entries.firstOrNull { it.code == code }
    }
}

/** What a backup left out (2.2.12): whole calendars, and events and contacts one by one. Only where that is all; with a list unread nobody knows (null then). */
data class BackupMissing(val calendars: Int, val events: Int, val contacts: Int) {
    val known: Boolean get() = calendars > 0 || events > 0 || contacts > 0
}

/**
 * The lines under "Back up now" on the Backups screen (BackupSettingsActivity.refreshUi), which the backup-scheduled
 * debug verb logs too, and the only writer of the preferences behind them.
 *
 * "Last backup: <date>. <result>" describes the last run that recorded a result: a backup made by the schedule or by
 * "Back up now", or a run that failed, found no folder or kept the last good backup ([recordRun], through
 * BackupDataExporter.record). The date and the result are sentences of their own: each result is one, with its capital,
 * and until 2.2.10 it followed the date after a comma ("07:57, Backed up ...", B-115). A run records what happened in no
 * language ([Recorded], [encode]): its kind with its counts or its failure's reason, worded only when the line is drawn
 * ([wording]), in the app's language then. Until 2.2.10 the sentence itself was stored, in the app's language on the day
 * of the backup, so after a change of language the line stayed in the old one until the next backup; such a sentence is
 * still shown as it is until then ([Stored.legacyText]), a failure with a known reason worded again ([legacy]).
 *
 * A scheduled backup skipped because Android's automatic sync is off gets a second line, "Scheduled backup skipped on
 * <date>: Android's automatic sync is off" ([recordSkip], through BackupDataExporter.recordSkippedAutoSyncOff), and
 * leaves the first line as it was. Recorded in the first line, the skip replaced the date of the last real backup: after
 * weeks of skips nothing on the screen said how old that backup was, and a skip minutes after a successful "Back up now"
 * replaced its line (owner, 2026-11-22). The next run that records a result removes the skip line, since that run is
 * newer. The write order decides, not the clock, so a clock set back changes nothing.
 *
 * The skip line says Android's automatic sync "is off", so it shows only while that is still why a scheduled backup is
 * skipped ([skipsNow]). With Android's switch turned back on, "Back up even when automatic sync is off" turned on or
 * scheduled backups turned off, the line goes at once; the skip stays recorded, and the line comes back if a scheduled
 * backup would be skipped again before the next run removes it.
 */
internal object BackupResultLines {

    /**
     * What a run recorded, in no language: its kind with what its wording needs. Worded by [wording] when shown, so the
     * line follows the app's language (B-115).
     */
    sealed class Recorded {
        /** A backup written ("done"), or written without some items ([incomplete], "partial"): how many, where that is known ([missing], 2.2.12). */
        data class Backed(val calendars: Int, val events: Int, val contacts: Int, val incomplete: Boolean, val missing: BackupMissing? = null) : Recorded()

        /** The emptiness guard's skip: the source returned no data, so the last good backup was kept. */
        data object SkippedEmpty : Recorded()

        /** The backup folder can no longer be written to. */
        data object FolderLost : Recorded()

        /** A run that failed for a [reason] the app knows. */
        data class Failed(val reason: BackupFailure) : Recorded()

        /**
         * A run that threw: [detail] is the exception's class and message (BackupDataExporter.describe), which no
         * language has a text for, so it is shown as it came.
         */
        data class FailedWith(val detail: String) : Recorded()

        companion object {
            /** What [result] records. */
            fun of(result: BackupDataExporter.Result): Recorded = when (result) {
                is BackupDataExporter.Result.Success ->
                    Backed(result.calendars, result.events, result.contacts, result.incomplete, result.missing.takeIf { result.incomplete })
                BackupDataExporter.Result.SkippedEmptyGuard -> SkippedEmpty
                BackupDataExporter.Result.NoFolder -> FolderLost
                BackupDataExporter.Result.TryAgain -> Failed(BackupFailure.NOTHING_READ) // never recorded: the schedule tries again
                is BackupDataExporter.Result.Failure -> Failed(result.reason)
            }

            /** What [outcome] records, thrown or not. */
            fun of(outcome: BackupDataExporter.Outcome): Recorded = when (outcome) {
                is BackupDataExporter.Outcome.Ran -> of(outcome.result)
                is BackupDataExporter.Outcome.Threw -> FailedWith(BackupDataExporter.describe(outcome.error))
            }
        }
    }

    /** Text worded when shown ([text]), in the app's language then: strings and plurals by their resource, the rest as it is. */
    sealed class Words {
        /** The text in [context]'s language. */
        abstract fun text(context: Context): String

        /** The string [res], its [args] worded first: a line on the screen, or a sentence inside one. */
        data class Line(@StringRes val res: Int, val args: List<Words> = emptyList()) : Words() {
            override fun text(context: Context): String =
                if (args.isEmpty()) context.getString(res) else context.getString(res, *args.map { it.text(context) }.toTypedArray())
        }

        /** The plural [res] for [count], with the number in it, in the forms of the text's language ([Plurals]). */
        data class Count(@PluralsRes val res: Int, val count: Int) : Words() {
            override fun text(context: Context): String = Plurals.text(context, res, count, count)
        }

        /** [parts] in a row, with commas. */
        data class Row(val parts: List<Words>) : Words() {
            override fun text(context: Context): String = parts.joinToString(", ") { it.text(context) }
        }

        /** [value] as it is: a date, a failure's detail as it came, or a result 2.2.9 or older stored as a sentence. */
        data class Verbatim(val value: String) : Words() {
            override fun text(context: Context): String = value
        }
    }

    /**
     * What the stored keys say ([read]): [lastRunMs] null, no run recorded yet; [result] what that run recorded, null
     * when nothing readable is stored, and then [legacyText] the result 2.2.9 or older stored as a sentence, shown as it
     * is until the next run records one; [skippedMs] null, no skip since it.
     */
    data class Stored(val lastRunMs: Long?, val result: Recorded?, val legacyText: String?, val skippedMs: Long?)

    /**
     * A run's [recorded] result at [nowMs]: the first line, in no language ([encode]). The skip line goes, and so does a
     * result 2.2.9 or older stored as a sentence.
     */
    fun recordRun(prefs: SharedPreferences, recorded: Recorded, nowMs: Long) {
        prefs.edit()
            .putLong(SyncPreferences.KEY_BACKUP_LAST_RUN_MS, nowMs)
            .putString(SyncPreferences.KEY_BACKUP_LAST_OUTCOME, encode(recorded))
            .remove(SyncPreferences.KEY_BACKUP_LAST_RESULT)
            .remove(SyncPreferences.KEY_BACKUP_LAST_SKIP_MS)
            .apply()
    }

    /** A scheduled backup skipped at [nowMs] because Android's automatic sync is off: the second line only ([skipsNow]). */
    fun recordSkip(prefs: SharedPreferences, nowMs: Long) {
        prefs.edit().putLong(SyncPreferences.KEY_BACKUP_LAST_SKIP_MS, nowMs).apply()
    }

    /**
     * The stored keys. A sentence 2.2.9 or older stored is read as a failure's reason where it names one ([legacy]), else
     * kept to be shown as it is; with none, a result this version recorded is read by [decode].
     *
     * The sentence wins whenever it is there: [recordRun] removes it as it records, so beside a result of this version it
     * can only be newer, written by a version up to 2.2.9 installed over this one (a debuggable install) that recorded a
     * run of its own. Its run's date is the one stored, so its result is the one that goes with it.
     */
    fun read(prefs: SharedPreferences): Stored {
        val legacyRaw = prefs.getString(SyncPreferences.KEY_BACKUP_LAST_RESULT, null)
        val legacy = legacyRaw?.trim()?.takeIf { it.isNotEmpty() }
        val result = if (legacyRaw != null) legacy?.let { legacy(it) }
        else prefs.getString(SyncPreferences.KEY_BACKUP_LAST_OUTCOME, null)?.let { decode(it) }
        return Stored(
            lastRunMs = prefs.getLong(SyncPreferences.KEY_BACKUP_LAST_RUN_MS, 0L).takeIf { it > 0L },
            result = result,
            legacyText = legacy?.takeIf { result == null },
            skippedMs = prefs.getLong(SyncPreferences.KEY_BACKUP_LAST_SKIP_MS, 0L).takeIf { it > 0L },
        )
    }

    // The kinds as stored (B-115): new codes in a new key, never shown.
    private const val DONE = "done"
    private const val PARTIAL = "partial"
    private const val SKIPPED_EMPTY = "skipped_empty"
    private const val FOLDER_LOST = "folder_lost"
    private const val FAILED = "failed"

    /**
     * [recorded] as stored: its kind, then what its wording needs, separated by "|". "done|2|340|1" and "partial|2|340|1"
     * (calendars, events, contacts; since 2.2.12 "partial|2|340|1|0|12|0" with what is missing of each, where that is known), "skipped_empty", "folder_lost", "failed|<reason>|" for a reason the app knows and
     * "failed||<detail>" for one shown as it came; the detail comes last, so a "|" in it changes nothing.
     */
    fun encode(recorded: Recorded): String = when (recorded) {
        is Recorded.Backed -> listOf(
            if (recorded.incomplete) PARTIAL else DONE, recorded.calendars, recorded.events, recorded.contacts,
        ).plus(recorded.missing?.takeIf { recorded.incomplete && it.known }?.let { listOf(it.calendars, it.events, it.contacts) }.orEmpty()).joinToString("|")
        Recorded.SkippedEmpty -> SKIPPED_EMPTY
        Recorded.FolderLost -> FOLDER_LOST
        is Recorded.Failed -> "$FAILED|${recorded.reason.code}|"
        is Recorded.FailedWith -> "$FAILED||${recorded.detail}"
    }

    /**
     * What [encode] wrote, or null for anything else: a kind or a reason this version does not know (without a detail to
     * show), a count that is not one, an empty value. The line then shows the date alone, never the stored text.
     */
    fun decode(raw: String): Recorded? = when (raw.substringBefore('|')) {
        DONE, PARTIAL -> {
            val parts = raw.split('|')
            val counts = parts.drop(1).mapNotNull { part -> part.toIntOrNull()?.takeIf { it >= 0 } }
            val partial = parts[0] == PARTIAL
            when {
                parts.size == 4 && counts.size == 3 -> Recorded.Backed(counts[0], counts[1], counts[2], incomplete = partial)
                partial && parts.size == 7 && counts.size == 6 ->
                    Recorded.Backed(counts[0], counts[1], counts[2], incomplete = true, BackupMissing(counts[3], counts[4], counts[5]))
                else -> null
            }
        }
        SKIPPED_EMPTY -> Recorded.SkippedEmpty.takeIf { raw == SKIPPED_EMPTY }
        FOLDER_LOST -> Recorded.FolderLost.takeIf { raw == FOLDER_LOST }
        FAILED -> raw.split('|', limit = 3).takeIf { it.size == 3 }?.let { (_, code, detail) ->
            BackupFailure.of(code)?.let { Recorded.Failed(it) }
                ?: detail.trim().takeIf { it.isNotEmpty() }?.let { Recorded.FailedWith(it) }
        }
        else -> null
    }

    /**
     * "Backup failed: <code>" as 2.2.9 and older stored a failure with a known reason, in the language of the day: one
     * colon, then the reason's code, which no language translated. A thrown exception's detail ("Backup failed:
     * SocketTimeoutException: timeout") has a second colon and capitals, and stays a sentence shown as it is.
     */
    private val LEGACY_FAILURE = Regex("^[^:]*:\\s*([a-z_]+)$")

    /** A result 2.2.9 or older stored as [text], read as a failure's reason where it names one the app knows, or null. */
    fun legacy(text: String): Recorded? =
        LEGACY_FAILURE.find(text.trim())?.groupValues?.get(1)?.let { BackupFailure.of(it) }?.let { Recorded.Failed(it) }

    /**
     * What [recorded] says, as a sentence worded when shown: the counts as plurals in the forms of the app's language, a
     * known failure's reason as its own sentence after "Backup failed.", and a thrown exception's detail as it came.
     */
    fun wording(recorded: Recorded): Words.Line = when (recorded) {
        is Recorded.Backed -> {
            val done = Words.Line(R.string.backup_result_done, counts(recorded.calendars, recorded.events, recorded.contacts))
            val missing = recorded.missing?.takeIf { it.known }
            when {
                !recorded.incomplete -> done
                missing == null -> Words.Line(R.string.backup_result_partial, listOf(done))
                else -> Words.Line(
                    R.string.backup_result_partial_missing,
                    listOf(done, Words.Row(counts(missing.calendars, missing.events, missing.contacts).filter { it.count > 0 }))
                )
            }
        }
        Recorded.SkippedEmpty -> Words.Line(R.string.backup_result_skipped)
        Recorded.FolderLost -> Words.Line(R.string.backup_result_folder_lost)
        is Recorded.Failed -> Words.Line(R.string.backup_result_failed_because, listOf(Words.Line(recorded.reason.text)))
        is Recorded.FailedWith -> Words.Line(R.string.backup_result_failed, listOf(Words.Verbatim(recorded.detail)))
    }

    private fun counts(calendars: Int, events: Int, contacts: Int): List<Words.Count> = listOf(
        Words.Count(R.plurals.backup_count_calendars, calendars),
        Words.Count(R.plurals.backup_count_events, events),
        Words.Count(R.plurals.backup_count_contacts, contacts),
    )

    /**
     * Whether a scheduled backup would be skipped now because Android's automatic sync is off, by the worker's own rule
     * (BackupScheduleWorker.runScheduled): scheduled backups on, Android's switch off ([masterSyncOn] false) and "Back
     * up even when automatic sync is off" off. Only then is the skip line's sentence still true.
     */
    fun skipsNow(prefs: SharedPreferences, masterSyncOn: Boolean): Boolean =
        prefs.getBoolean(SyncPreferences.KEY_BACKUP_ENABLED, false) && !BackupScheduleWorker.runsScheduled(
            masterSyncOn,
            prefs.getBoolean(SyncPreferences.KEY_BACKUP_WHEN_AUTO_SYNC_OFF, SyncPreferences.DEFAULT_BACKUP_WHEN_AUTO_SYNC_OFF),
        )

    /**
     * The two lines for [stored]: "Last backup: <date>. <result>", "Last backup: <date>." while no result can be read,
     * or "No backup yet." before any run; and the skip line, or null while no scheduled backup was skipped since that
     * run, or while one would not be skipped now ([skipping] false, from [skipsNow]). Both dates are written by
     * [formatDate].
     */
    fun lines(stored: Stored, skipping: Boolean, formatDate: (Long) -> String = { date(it) }): Pair<Words.Line, Words.Line?> = Pair(
        stored.lastRunMs?.let { lastRun(Words.Verbatim(formatDate(it)), stored) } ?: Words.Line(R.string.backup_last_never),
        stored.skippedMs?.takeIf { skipping }
            ?.let { Words.Line(R.string.backup_last_skipped_auto_sync_off, listOf(Words.Verbatim(formatDate(it)))) },
    )

    /** The last run's line: the [date] and the result, each its own sentence, or the date alone with no readable result. */
    private fun lastRun(date: Words, stored: Stored): Words.Line {
        val result = stored.result?.let { wording(it) } ?: stored.legacyText?.let { Words.Verbatim(it) }
        return if (result == null) Words.Line(R.string.backup_last_run_date, listOf(date))
        else Words.Line(R.string.backup_last_run, listOf(date, result))
    }

    /** The lines the stored keys give now, with Android's automatic sync switch reading [masterSyncOn]. */
    fun of(prefs: SharedPreferences, masterSyncOn: Boolean): Pair<Words.Line, Words.Line?> =
        lines(read(prefs), skipsNow(prefs, masterSyncOn))

    /** A line's date, "2026-11-22 03:00", as "Last backup" has always written it. */
    fun date(ms: Long, locale: Locale = Locale.getDefault(), zone: TimeZone = TimeZone.getDefault()): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm", locale).apply { timeZone = zone }.format(Date(ms))
}
