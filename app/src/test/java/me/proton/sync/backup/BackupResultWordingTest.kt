package me.proton.sync.backup

import me.proton.sync.R
import me.proton.sync.SyncPreferences
import me.proton.sync.backup.BackupResultLines.Recorded
import me.proton.sync.backup.BackupResultLines.Words
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Locale

/**
 * B-115: the Backups screen's line read "Last backup: <date>, <result>", a sentence with its capital after a comma
 * ("07:57, Backed up ...", "07:57, Auf den Sicherungsordner ..."), and the result was stored as that sentence, in the
 * app's language on the day of the backup, so after a change of language it stayed in the old one until the next
 * backup. A failure the app knows showed its code ("Backup failed: no_passphrase"), on the screen, after "Back up now"
 * and in the notification. Now a run stores what it did in no language (BackupResultLines.Recorded, encode), the line is
 * worded when it is drawn, in the app's language then, and the date and the result are sentences of their own: "Last
 * backup: <date>. <result>" in all 25 languages. A result 2.2.9 stored is still shown until the next run. The wording is
 * checked against the real strings.xml files, read as Android reads them; the screen, the worker and the exporter are
 * pinned in the app's own sources, comments taken out.
 */
class BackupResultWordingTest {

    private val prefs = StrictPrefs()

    private val done = Recorded.Backed(calendars = 2, events = 340, contacts = 1, incomplete = false)

    /** One of every kind a run records, with the stored form each must have: new codes, no words of any language. */
    private val stored = linkedMapOf(
        done to "done|2|340|1",
        done.copy(incomplete = true) to "partial|2|340|1",
        done.copy(incomplete = true, missing = BackupMissing(0, 335, 2)) to "partial|2|340|1|0|335|2",
        Recorded.Backed(0, 0, 0, incomplete = false) to "done|0|0|0",
        Recorded.SkippedEmpty to "skipped_empty",
        Recorded.FolderLost to "folder_lost",
        Recorded.Failed(BackupFailure.NO_ACCOUNTS) to "failed|no_accounts|",
        Recorded.Failed(BackupFailure.NOTHING_SELECTED) to "failed|nothing_selected|",
        Recorded.Failed(BackupFailure.NOTHING_READ) to "failed|nothing_read|",
        Recorded.Failed(BackupFailure.NOTHING_FOUND) to "failed|nothing_found|",
        // No run of this version records it (it is read from 2.2.9's sentence), but it reads back as itself too.
        Recorded.Failed(BackupFailure.NOTHING_SAVED) to "failed|nothing_to_back_up|",
        Recorded.Failed(BackupFailure.NO_PASSPHRASE) to "failed|no_passphrase|",
        Recorded.Failed(BackupFailure.PASSPHRASE_UNREADABLE) to "failed|passphrase_unreadable|",
        Recorded.Failed(BackupFailure.WRITE_FAILED) to "failed|write_failed|",
        Recorded.Failed(BackupFailure.PHONE_FULL) to "failed|phone_full|",
        Recorded.Failed(BackupFailure.TIMEOUT) to "failed|timeout|",
        Recorded.FailedWith("IOException: Connection reset") to "failed||IOException: Connection reset",
        // The detail comes last: a "|" or a colon in it changes nothing.
        Recorded.FailedWith("IllegalStateException: a|b: c") to "failed||IllegalStateException: a|b: c",
    )

    private fun lines() = BackupResultLines.lines(BackupResultLines.read(prefs), skipping = true) { "at $it" }

    private fun dateOnly(at: Long) = Words.Line(R.string.backup_last_run_date, listOf(Words.Verbatim("at $at")))

    // ---- What a run stores ----

    @Test
    fun `each kind is stored in no language and read back as itself`() {
        for ((recorded, form) in stored) {
            assertEquals("$recorded", form, BackupResultLines.encode(recorded))
            assertEquals(form, recorded, BackupResultLines.decode(form))
            BackupResultLines.recordRun(prefs, recorded, 1_000L)
            assertEquals(form, prefs.getString(SyncPreferences.KEY_BACKUP_LAST_OUTCOME, null))
            assertEquals(BackupResultLines.Stored(1_000L, recorded, null, null), BackupResultLines.read(prefs))
        }
    }

    @Test
    fun `the line gives the date and the result their own sentences, worded when it is drawn`() {
        for (recorded in stored.keys) {
            BackupResultLines.recordRun(prefs, recorded, 1_000L)
            val expected = Words.Line(R.string.backup_last_run, listOf(Words.Verbatim("at 1000"), BackupResultLines.wording(recorded)))
            assertEquals("$recorded", Pair(expected, null), lines())
        }
    }

    @Test
    fun `each kind is worded by its own string, the counts as plurals and a known reason as a sentence of its own`() {
        val counts = listOf(
            Words.Count(R.plurals.backup_count_calendars, 2), Words.Count(R.plurals.backup_count_events, 340),
            Words.Count(R.plurals.backup_count_contacts, 1),
        )
        assertEquals(Words.Line(R.string.backup_result_done, counts), BackupResultLines.wording(done))
        val doneLine = Words.Line(R.string.backup_result_done, counts)
        assertEquals(Words.Line(R.string.backup_result_partial, listOf(doneLine)), BackupResultLines.wording(done.copy(incomplete = true)))
        // How much is missing, where that is known (2.2.12), and only what is.
        assertEquals(
            Words.Line(R.string.backup_result_partial_missing, listOf(doneLine, Words.Row(listOf(Words.Count(R.plurals.backup_count_events, 335))))),
            BackupResultLines.wording(done.copy(incomplete = true, missing = BackupMissing(0, 335, 0))),
        )
        assertEquals(BackupResultLines.wording(done.copy(incomplete = true)), BackupResultLines.wording(done.copy(incomplete = true, missing = BackupMissing(0, 0, 0))))
        assertEquals(Words.Line(R.string.backup_result_skipped), BackupResultLines.wording(Recorded.SkippedEmpty))
        assertEquals(Words.Line(R.string.backup_result_folder_lost), BackupResultLines.wording(Recorded.FolderLost))
        for (reason in BackupFailure.entries) {
            assertEquals(
                Words.Line(R.string.backup_result_failed_because, listOf(Words.Line(reason.text))),
                BackupResultLines.wording(Recorded.Failed(reason)),
            )
        }
        // A thrown exception's detail has no text in any language: shown as it came.
        assertEquals(
            Words.Line(R.string.backup_result_failed, listOf(Words.Verbatim("IOException: Connection reset"))),
            BackupResultLines.wording(Recorded.FailedWith("IOException: Connection reset")),
        )
    }

    /** The codes 2.2.9 stored after "Backup failed: ", and the reason each reads as now. */
    private val codes229 = linkedMapOf(
        "no_accounts" to BackupFailure.NO_ACCOUNTS,
        // 2.2.9's one code for a run that wrote nothing: nothing selected, nothing read or nothing found.
        "nothing_to_back_up" to BackupFailure.NOTHING_SAVED,
        "no_passphrase" to BackupFailure.NO_PASSPHRASE,
        "passphrase_unreadable" to BackupFailure.PASSPHRASE_UNREADABLE,
        "write_failed" to BackupFailure.WRITE_FAILED,
        "timeout" to BackupFailure.TIMEOUT,
    )

    @Test
    fun `every reason the app knows has its own sentence, and the code 2_2_9 showed`() {
        assertEquals(
            listOf(
                "no_accounts", "nothing_selected", "nothing_read", "nothing_found", "nothing_to_back_up", "no_passphrase",
                "passphrase_unreadable", "write_failed", "phone_full", "timeout",
            ),
            BackupFailure.entries.map { it.code },
        )
        // Every code 2.2.9 stored is still read, each as the reason it stood for.
        for ((code, reason) in codes229) assertEquals(code, reason, BackupFailure.of(code))
        assertEquals(BackupFailure.entries.size, BackupFailure.entries.map { it.text }.toSet().size)
        for (reason in BackupFailure.entries) assertEquals(reason, BackupFailure.of(reason.code))
        assertNull(BackupFailure.of(""))
        assertNull(BackupFailure.of("NO_ACCOUNTS"))
    }

    @Test
    fun `every run and outcome records what it did`() {
        val success = BackupDataExporter.Result.Success(1, 2, 340, 1, encrypted = true, incomplete = false)
        assertEquals(done, Recorded.of(success))
        assertEquals(done.copy(incomplete = true), Recorded.of(success.copy(incomplete = true)))
        assertEquals(Recorded.SkippedEmpty, Recorded.of(BackupDataExporter.Result.SkippedEmptyGuard))
        assertEquals(Recorded.FolderLost, Recorded.of(BackupDataExporter.Result.NoFolder))
        for (reason in BackupFailure.entries) {
            assertEquals(Recorded.Failed(reason), Recorded.of(BackupDataExporter.Result.Failure(reason)))
        }
        assertEquals(done, Recorded.of(BackupDataExporter.Outcome.Ran(success)))
        assertEquals(
            Recorded.FailedWith("IllegalStateException: no room"),
            Recorded.of(BackupDataExporter.Outcome.Threw(IllegalStateException("no\n room"))),
        )
        assertEquals(Recorded.FailedWith("OutOfMemoryError"), Recorded.of(BackupDataExporter.Outcome.Threw(OutOfMemoryError())))
    }

    // ---- Values an older version, or nothing this version writes, left ----

    @Test
    fun `a result 2_2_9 stored shows as it is, as the second sentence, until the next run`() {
        val sentence = "Auf den Sicherungsordner kann nicht mehr zugegriffen werden."
        prefs.fake.values[SyncPreferences.KEY_BACKUP_LAST_RUN_MS] = 1_000L
        prefs.fake.values[SyncPreferences.KEY_BACKUP_LAST_RESULT] = " $sentence "
        assertEquals(BackupResultLines.Stored(1_000L, null, sentence, null), BackupResultLines.read(prefs))
        assertEquals(Pair(Words.Line(R.string.backup_last_run, listOf(Words.Verbatim("at 1000"), Words.Verbatim(sentence))), null), lines())
        // The next run records in no language, and the old sentence goes.
        BackupResultLines.recordRun(prefs, done, 2_000L)
        assertFalse(prefs.contains(SyncPreferences.KEY_BACKUP_LAST_RESULT))
        assertEquals(BackupResultLines.Stored(2_000L, done, null, null), BackupResultLines.read(prefs))
    }

    @Test
    fun `a failure 2_2_9 stored with its reason's code is worded again, in the app's language`() {
        val cases = mapOf(
            "Backup failed: no_passphrase" to BackupFailure.NO_PASSPHRASE,
            "Sicherung fehlgeschlagen: timeout" to BackupFailure.TIMEOUT,
            "Échec de la sauvegarde : write_failed" to BackupFailure.WRITE_FAILED,
            // 2.2.9's code for any run that wrote nothing, a first backup whose reads all failed too: it says only that
            // nothing was saved, never that there was nothing to back up (review of B-115).
            " Backup failed: nothing_to_back_up " to BackupFailure.NOTHING_SAVED,
        )
        for ((text, reason) in cases) {
            assertEquals(text, Recorded.Failed(reason), BackupResultLines.legacy(text))
            prefs.fake.values[SyncPreferences.KEY_BACKUP_LAST_RUN_MS] = 1_000L
            prefs.fake.values[SyncPreferences.KEY_BACKUP_LAST_RESULT] = text
            assertEquals(text, BackupResultLines.Stored(1_000L, Recorded.Failed(reason), null, null), BackupResultLines.read(prefs))
        }
        // Everything else 2.2.9 stored stays a sentence to show as it is.
        for (text in listOf(
            "Backup failed: SocketTimeoutException: timeout", "Backup failed: IllegalStateException",
            "Backup failed: some_new_code", "Backed up 2 calendars, 340 events and 1 contact.",
            "Zálohováno: 2 kalendáře, 340 událostí a 1 kontakt.",
            "Skipped: the source returned no data, so the last good backup was kept.", "timeout",
        )) {
            assertNull(text, BackupResultLines.legacy(text))
        }
    }

    @Test
    fun `a value that cannot be read shows the date alone, never itself, and never throws`() {
        val unreadable = listOf(
            "", "done", "done|2|340", "done|2|340|1|9", "done|2|x|1", "done|-1|0|0", "done|2|340|99999999999", "partial||1|1",
            "skipped_empty|1", "folder_lost|", "failed", "failed|", "failed||", "failed|| ", "failed|some_new_code|",
            "DONE|2|340|1", "{\"kind\":\"done\"}", "Backed up 2 calendars, 340 events and 1 contact.",
        )
        for (value in unreadable) {
            assertNull(value, BackupResultLines.decode(value))
            prefs.fake.values[SyncPreferences.KEY_BACKUP_LAST_RUN_MS] = 1_000L
            prefs.fake.values[SyncPreferences.KEY_BACKUP_LAST_OUTCOME] = value
            assertEquals(value, BackupResultLines.Stored(1_000L, null, null, null), BackupResultLines.read(prefs))
            assertEquals(value, Pair(dateOnly(1_000L), null), lines())
        }
        // A reason a later version may add, with a detail: the detail as it came.
        assertEquals(Recorded.FailedWith("SomeException: x"), BackupResultLines.decode("failed|some_new_code|SomeException: x"))
    }

    @Test
    fun `a sentence 2_2_9 recorded after a run of this version wins, being the newer one`() {
        // A run of this version removes the sentence as it records, so both are there only after a version up to 2.2.9,
        // installed over this one (a debuggable install), recorded a run of its own: its date is the one stored, and its
        // result goes with it, whatever this version recorded before.
        val newer = mapOf(
            "Backup failed: write_failed" to Recorded.Failed(BackupFailure.WRITE_FAILED),
            "Sicherung fehlgeschlagen: nothing_to_back_up" to Recorded.Failed(BackupFailure.NOTHING_SAVED),
        )
        for ((sentence, reason) in newer) {
            BackupResultLines.recordRun(prefs, done, 1_000L)
            prefs.fake.values[SyncPreferences.KEY_BACKUP_LAST_RUN_MS] = 2_000L
            prefs.fake.values[SyncPreferences.KEY_BACKUP_LAST_RESULT] = sentence
            assertEquals(sentence, BackupResultLines.Stored(2_000L, reason, null, null), BackupResultLines.read(prefs))
        }
        // One shown as it is.
        val sentence = "Backed up 1 calendar, 2 events and 3 contacts."
        prefs.fake.values[SyncPreferences.KEY_BACKUP_LAST_RESULT] = sentence
        assertEquals(BackupResultLines.Stored(2_000L, null, sentence, null), BackupResultLines.read(prefs))
        assertEquals(Pair(Words.Line(R.string.backup_last_run, listOf(Words.Verbatim("at 2000"), Words.Verbatim(sentence))), null), lines())
        // A blank one, which no version writes: the date alone, not this version's older result.
        prefs.fake.values[SyncPreferences.KEY_BACKUP_LAST_RESULT] = " "
        assertEquals(BackupResultLines.Stored(2_000L, null, null, null), BackupResultLines.read(prefs))
        assertEquals("done|2|340|1", prefs.getString(SyncPreferences.KEY_BACKUP_LAST_OUTCOME, null))
        // This version's next run takes the sentence away, and its own result shows again.
        BackupResultLines.recordRun(prefs, Recorded.FolderLost, 3_000L)
        assertEquals(BackupResultLines.Stored(3_000L, Recorded.FolderLost, null, null), BackupResultLines.read(prefs))
    }

    @Test
    fun `a run with no result stored, or a blank one, shows the date alone`() {
        prefs.fake.values[SyncPreferences.KEY_BACKUP_LAST_RUN_MS] = 1_000L
        assertEquals(Pair(dateOnly(1_000L), null), lines())
        prefs.fake.values[SyncPreferences.KEY_BACKUP_LAST_RESULT] = "  "
        assertEquals(BackupResultLines.Stored(1_000L, null, null, null), BackupResultLines.read(prefs))
        assertEquals(Pair(dateOnly(1_000L), null), lines())
    }

    // ---- The words, as Android reads the string files ----

    /** values plus every values-xx: English and the 24 translations. */
    private fun languages(): List<String> =
        File("src/main/res").listFiles()!!
            .filter { it.name == "values" || Regex("values-[a-z]{2}").matches(it.name) }
            .filter { File(it, "strings.xml").isFile }
            .map { it.name.removePrefix("values").removePrefix("-") }
            .sorted()

    /** One strings.xml ("" for English), its texts unescaped as the resource compiler does for these. */
    private class Strings(val lang: String) {
        private val xml = File(if (lang.isEmpty()) "src/main/res/values/strings.xml" else "src/main/res/values-$lang/strings.xml").readText()

        fun string(name: String): String {
            val found = Regex("<string name=\"${Regex.escape(name)}\">(.*?)</string>", RegexOption.DOT_MATCHES_ALL).findAll(xml).toList()
            assertEquals("values-$lang: $name", 1, found.size)
            return unescape(found.single().groupValues[1])
        }

        fun plural(name: String, quantity: String): String {
            val body = Regex("<plurals name=\"${Regex.escape(name)}\">(.*?)</plurals>", RegexOption.DOT_MATCHES_ALL).find(xml)!!.groupValues[1]
            return unescape(Regex("<item quantity=\"$quantity\">(.*?)</item>").find(body)!!.groupValues[1])
        }

        private fun unescape(raw: String) = Regex("\\\\u([0-9a-fA-F]{4})").replace(raw) { it.groupValues[1].toInt(16).toChar().toString() }
            .replace("\\'", "'").replace("\\\"", "\"").replace("\\n", "\n").replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")
    }

    /** The resource name of [id] in R's [type] class (R.string, R.plurals). */
    private fun nameOf(type: Class<*>, id: Int): String = type.fields.single { it.getInt(null) == id }.name

    /** [words] as Words.text words them on a phone in [strings]' language: a plural's "one" for 1, its "other" else. */
    private fun render(words: Words, strings: Strings): String = when (words) {
        is Words.Line -> {
            val text = strings.string(nameOf(R.string::class.java, words.res))
            if (words.args.isEmpty()) text else String.format(Locale.ROOT, text, *words.args.map { render(it, strings) }.toTypedArray())
        }
        is Words.Count ->
            String.format(Locale.ROOT, strings.plural(nameOf(R.plurals::class.java, words.res), if (words.count == 1) "one" else "other"), words.count)
        is Words.Verbatim -> words.value
        is Words.Row -> words.parts.joinToString(", ") { render(it, strings) }
    }

    private fun renderLine(lang: String, recorded: Recorded?): String {
        prefs.fake.values.clear()
        if (recorded == null) prefs.fake.values[SyncPreferences.KEY_BACKUP_LAST_RUN_MS] = 1_000L
        else BackupResultLines.recordRun(prefs, recorded, 1_000L)
        return render(lines().first, Strings(lang)).replace("at 1000", "2026-11-22 03:00")
    }

    @Test
    fun `the English line reads as two sentences`() {
        val cases = mapOf(
            done to "Last backup: 2026-11-22 03:00. Backed up 2 calendars, 340 events and 1 contact.",
            Recorded.Backed(1, 1, 0, incomplete = false) to "Last backup: 2026-11-22 03:00. Backed up 1 calendar, 1 event and 0 contacts.",
            done.copy(incomplete = true) to "Last backup: 2026-11-22 03:00. Backed up 2 calendars, 340 events and 1 contact. This backup is not complete. Proton could not be reached for " +
                "everything, or something could not be read. No complete backup was deleted for it. Please try again.",
            done.copy(incomplete = true, missing = BackupMissing(1, 335, 1)) to "Last backup: 2026-11-22 03:00. Backed up 2 calendars, 340 events and 1 contact. Not in this backup: 1 calendar, " +
                "335 events, 1 contact. Proton could not be reached for everything, or something could not be read. No complete backup was deleted for it. Please try again.",
            Recorded.FolderLost to "Last backup: 2026-11-22 03:00. Backup folder is no longer accessible.",
            Recorded.Failed(BackupFailure.NO_PASSPHRASE) to
                "Last backup: 2026-11-22 03:00. Backup failed. Encryption is on, but no password is set.",
            Recorded.Failed(BackupFailure.TIMEOUT) to "Last backup: 2026-11-22 03:00. Backup failed. It took too long.",
            Recorded.Failed(BackupFailure.WRITE_FAILED) to
                "Last backup: 2026-11-22 03:00. Backup failed. It could not be saved to the backup folder.",
            // A run that wrote nothing says why (review of B-115).
            Recorded.Failed(BackupFailure.NOTHING_SELECTED) to
                "Last backup: 2026-11-22 03:00. Backup failed. Neither calendars nor contacts are selected.",
            Recorded.Failed(BackupFailure.NOTHING_READ) to
                "Last backup: 2026-11-22 03:00. Backup failed. Nothing could be read from Proton. Please try again.",
            Recorded.Failed(BackupFailure.NOTHING_FOUND) to "Last backup: 2026-11-22 03:00. Backup failed. There was nothing to back up.",
            Recorded.Failed(BackupFailure.NOTHING_SAVED) to "Last backup: 2026-11-22 03:00. Backup failed. No calendars or contacts were saved.",
            Recorded.FailedWith("IOException: Connection reset") to
                "Last backup: 2026-11-22 03:00. Backup failed: IOException: Connection reset",
            null to "Last backup: 2026-11-22 03:00.",
        )
        for ((recorded, line) in cases) assertEquals(line, renderLine("", recorded))
    }

    @Test
    fun `the same record reads in the app's language of the moment`() {
        // B-115's own case, and the one it was seen with: a backup made in English, read in German.
        assertEquals(
            "Letzte Sicherung: 2026-11-22 03:00. Auf den Sicherungsordner kann nicht mehr zugegriffen werden.",
            renderLine("de", Recorded.FolderLost),
        )
        assertEquals("Letzte Sicherung: 2026-11-22 03:00. 2 Kalender, 340 Termine und 1 Kontakt gesichert.", renderLine("de", done))
        assertEquals(
            "Letzte Sicherung: 2026-11-22 03:00. Sicherung fehlgeschlagen. Es hat zu lange gedauert.",
            renderLine("de", Recorded.Failed(BackupFailure.TIMEOUT)),
        )
        assertEquals("Last backup: 2026-11-22 03:00. Backed up 2 calendars, 340 events and 1 contact.", renderLine("", done))
    }

    @Test
    fun `in every language the date ends a sentence and the result follows as its own`() {
        val langs = languages()
        assertEquals(langs.toString(), 25, langs.size)
        val dash = listOf(Char(0x2013), Char(0x2014))
        for (lang in langs) {
            val strings = Strings(lang)
            val run = strings.string("backup_last_run")
            assertTrue("values-$lang: $run", Regex("^[^%]+%1\\\$s\\. %2\\\$s$").matches(run))
            // The same words with the date alone, for a result that cannot be shown.
            assertEquals("values-$lang", run.removeSuffix(" %2\$s"), strings.string("backup_last_run_date"))
            // "Backup failed. <reason>" in the words of "Backup failed: <detail>", which 2.2.9 had too.
            val failed = strings.string("backup_result_failed")
            assertTrue("values-$lang: $failed", Regex("^[^%:]+:\\s*%1\\\$s$").matches(failed))
            assertEquals("values-$lang", failed.substringBefore(':').trimEnd() + ". %1\$s", strings.string("backup_result_failed_because"))
            for (reason in BackupFailure.entries) {
                val text = strings.string(nameOf(R.string::class.java, reason.text))
                assertTrue("values-$lang ${reason.code}: $text", text.first().isUpperCase() && text.endsWith(".") && '%' !in text)
                assertFalse("values-$lang ${reason.code}: $text", dash.any { it in text })
            }
            // 2.2.9's sentence for each of its codes, in this language, is read as the reason it stood for.
            for ((code, reason) in codes229) {
                assertEquals("values-$lang $code", Recorded.Failed(reason), BackupResultLines.legacy(String.format(Locale.ROOT, failed, code)))
            }
            // "Could not be read" keeps the advice of the partial backup's line, word for word.
            assertTrue(
                "values-$lang",
                strings.string("backup_failure_nothing_read").endsWith(" " + strings.string("backup_result_partial").substringAfterLast(". ")),
            )
            // Every record words without a format error, the date and the result as two sentences.
            val prefix = run.substringBefore("%1\$s") + "2026-11-22 03:00. "
            for (recorded in stored.keys) {
                val line = renderLine(lang, recorded)
                assertEquals("values-$lang $recorded", prefix + render(BackupResultLines.wording(recorded), strings), line)
                assertFalse("values-$lang: $line", line.contains("03:00,"))
            }
            assertEquals("values-$lang", prefix.trimEnd(), renderLine(lang, null))
        }
    }

    // ---- Settings backups ----

    @Test
    fun `the line's keys never travel in a settings backup, one made by 2_2_9 or by this version`() {
        val keys = listOf(
            SyncPreferences.KEY_BACKUP_LAST_RUN_MS, SyncPreferences.KEY_BACKUP_LAST_OUTCOME, SyncPreferences.KEY_BACKUP_LAST_RESULT,
            SyncPreferences.KEY_BACKUP_LAST_SKIP_MS,
        )
        // A new literal, not one an older version wrote with another meaning.
        assertEquals("data_backup_last_outcome", SyncPreferences.KEY_BACKUP_LAST_OUTCOME)
        for (key in keys) {
            assertTrue(key, key in SyncPreferences.DEVICE_WIDE_KEYS)
            assertFalse(key, BackupSettings.isExportable(key))
            assertTrue(key, BackupSettings.typesFor(key).isEmpty())
            assertNull(key, BackupSettings.importValue(key, "done|1|1|1"))
        }

        // This version's export, as ExportManager gathers it: the settings, without the line.
        val phone = StrictPrefs()
        phone.fake.values[SyncPreferences.KEY_BACKUP_ENABLED] = true
        phone.fake.values[SyncPreferences.KEY_BACKUP_INTERVAL_DAYS] = "3"
        BackupResultLines.recordRun(phone, Recorded.Failed(BackupFailure.TIMEOUT), 1_000L)
        BackupResultLines.recordSkip(phone, 2_000L)
        val exported = phone.all.filterKeys { BackupSettings.isExportable(it) }
        assertEquals(setOf(SyncPreferences.KEY_BACKUP_ENABLED, SyncPreferences.KEY_BACKUP_INTERVAL_DAYS), exported.keys)
        val current = BackupPayload(exported, emptyList()).toJson().toString()
        // A 2.2.9 export in the same format, with the line's keys put in by hand: no version ever exported them.
        val older = """{"settings":{"data_backup_enabled":true,"data_backup_interval_days":"3",""" +
            """"data_backup_last_result":"Backed up 9 calendars, 9 events and 9 contacts.","data_backup_last_run_ms":5,""" +
            """"data_backup_last_outcome":"done|9|9|9","data_backup_last_skip_ms":6},"accounts":[]}"""

        for (backup in listOf(current, older)) {
            // Restored on a phone with a line of its own, as ImportManager writes the settings.
            val other = StrictPrefs()
            BackupResultLines.recordRun(other, Recorded.FolderLost, 7_000L)
            val line = keys.associateWith { other.fake.values[it] }
            val editor = other.edit()
            val written = BackupSettings.writeImported(editor, BackupPayload.fromJson(JSONObject(backup)).settings)
            editor.apply()
            assertEquals(backup, 2, written.written)
            assertEquals(backup, emptyList<String>(), written.skipped)
            assertTrue(other.getBoolean(SyncPreferences.KEY_BACKUP_ENABLED, false))
            assertEquals("3", other.getString(SyncPreferences.KEY_BACKUP_INTERVAL_DAYS, null))
            assertEquals(backup, line, keys.associateWith { other.fake.values[it] })
            assertEquals(BackupResultLines.Stored(7_000L, Recorded.FolderLost, null, null), BackupResultLines.read(other))
        }
    }

    // ---- The app's own sources ----

    private fun source(path: String) = File("src/main/$path").readText().replace("\r\n", "\n")

    /** [text] without KDoc, block comment lines and line comments. */
    private fun code(text: String): String =
        text.lines().filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
            .joinToString("\n") { it.substringBefore(" // ") }

    private fun squash(text: String) = text.replace(Regex("\\s+"), " ")

    @Test
    fun `a result is worded in one place, and nothing records a sentence`() {
        val files = listOf("src/main", "src/play", "src/direct", "src/debug")
            .flatMap { root -> File(root).walkTopDown().filter { it.isFile && (it.extension == "kt" || it.extension == "java") }.toList() }
        assertTrue("the app's sources are where the test runs (${files.size} files)", files.size > 100)
        val wording = listOf("R.string.backup_result_", "R.plurals.backup_count_", "R.string.backup_failure_", "R.string.backup_last_run")
        val users = files.filter { f -> code(f.readText()).let { text -> wording.any { it in text } } }.map { it.name }.toSet()
        // The recovery screen (2.2.10) and the settings overview (2.3.3) count contacts and events with the same plurals, no
        // backup's result; the word-breaks debug verb lays those screens out.
        val counting = setOf("RecoveryActivity.kt", "SyncSettingsActivity.kt", "WordBreakDebug.kt")
        assertEquals(counting + "BackupResultLines.kt", users)
        for (name in counting) {
            val text = code(files.single { it.name == name }.readText())
            assertEquals(name, listOf("R.plurals.backup_count_"), wording.filter { it in text })
        }
        // Every record is a Recorded, never a text read from the resources.
        for (path in listOf("java/me/proton/sync/backup/BackupScheduleWorker.kt", "java/me/proton/sync/backup/BackupDataExporter.kt")) {
            val text = squash(code(source(path)))
            assertFalse(path, text.contains("record(ctx, ctx.getString(") || text.contains("record(app, summaryOf("))
            assertFalse(path, Regex("record\\((ctx|app|context), \"").containsMatchIn(text))
        }
    }

    @Test
    fun `a failure the app knows reads as its sentence in the notification and after Back up now`() {
        val worker = squash(code(source("java/me/proton/sync/backup/BackupScheduleWorker.kt")))
        assertTrue(
            worker,
            worker.contains(
                "is BackupDataExporter.Result.Failure -> SyncNotificationHelper.showBackupResult( ctx, " +
                    "ctx.getString(R.string.backup_notif_failed_title), ctx.getString(result.reason.text), isAlert = true )"
            )
        )
        assertFalse(worker, worker.contains("result.reason, isAlert"))
        val screen = squash(code(source("java/me/proton/sync/settings/BackupSettingsActivity.kt")))
        val dialog = screen.substringAfter("private fun showBackupResultDialog(result: BackupDataExporter.Result) {").substringBefore("AppDialogBuilder(this)")
        assertTrue(
            dialog,
            dialog.contains(
                "is BackupDataExporter.Result.Success, is BackupDataExporter.Result.Failure -> BackupDataExporter.summaryFor(this, result)"
            )
        )
        assertFalse(dialog, dialog.contains("result.reason"))
        // The exporter fails with a reason, never a code as text.
        val exporter = squash(code(source("java/me/proton/sync/backup/BackupDataExporter.kt")))
        assertTrue(exporter, exporter.contains("data class Failure(val reason: BackupFailure) : Result()"))
        assertFalse(exporter, Regex("Result\\.Failure\\(\\s*\"").containsMatchIn(exporter))
        assertEquals(exporter, 8, Regex("Result\\.Failure\\(").findAll(exporter).count())
        for (reason in listOf("NO_ACCOUNTS", "NOTHING_SELECTED", "WRITE_FAILED")) {
            assertTrue(reason, exporter.contains("return Result.Failure(BackupFailure.$reason)"))
        }
        // NOTHING_SAVED is 2.2.9's code, read from what 2.2.9 stored: no run records it.
        assertFalse(exporter, exporter.contains("NOTHING_SAVED"))
        assertTrue(exporter, exporter.contains("if (hasStoredPassphrase) BackupFailure.PASSPHRASE_UNREADABLE else BackupFailure.NO_PASSPHRASE"))
    }

    @Test
    fun `a run that writes nothing says why, and one with nothing selected asks Proton nothing`() {
        // Review of B-115: a first backup whose reads all failed (the account had to sign in again, Proton was out of
        // reach) said "There was nothing to back up.", and one with both boxes unticked said the source returned no data.
        val exporter = squash(code(source("java/me/proton/sync/backup/BackupDataExporter.kt")))
        val run = exporter.substringAfter("private suspend fun runBackupLocked(runTimestampLabel: String, attempt: Int, patience: BackupPatience): Result {")
            .substringBefore("private fun loadPassphrase(")
        // Nothing selected: the run stops before it unlocks a key or downloads anything.
        val noAccounts = run.indexOf("if (accounts.isEmpty()) return Result.Failure(BackupFailure.NO_ACCOUNTS)")
        val selected = run.indexOf("if (!includeCalendars && !includeContacts) return Result.Failure(BackupFailure.NOTHING_SELECTED)")
        val loop = run.indexOf("for (account in accounts) {")
        val unlock = run.indexOf("unlockPatiently(account, patience)")
        assertTrue(run, noAccounts >= 0 && selected > noAccounts && loop > selected && unlock > loop)
        assertTrue(run, run.indexOf("calBuilder.buildAll(") > loop && run.indexOf("conBuilder.buildVcf(") > loop)
        // A run that read nothing because it could not says so, before the emptiness guard, whose "came back empty" said nothing of
        // the connection (2.2.12); either way the last good backup stays.
        val unread = run.indexOf("if (totalEvents + totalContacts == 0 && incomplete) return Result.Failure(BackupFailure.NOTHING_READ)")
        val guard = run.indexOf("if (totalItems == 0 && lastTotal > 0) {")
        val empty = run.indexOf(
            "if (files.isEmpty()) return Result.Failure(BackupFailure.NOTHING_FOUND)"
        )
        val write = run.indexOf("val runName = ")
        assertTrue(run, unlock < unread && unread < guard && guard < empty && empty < write)
        // Every read that fails makes the run incomplete: keys that did not unlock, a builder that threw (calendars or
        // contacts), a calendar fetch or a contact fetch that failed.
        assertEquals(run, 5, Regex(Regex.escape("incomplete = true")).findAll(run).count())
        assertTrue(run, run.contains("if (calResult.fetchFailed || calResult.skippedCalendars > 0 || calResult.failedEvents > 0) { incomplete = true }"))
        assertTrue(run, run.contains("if (vcf.fetchFailed || vcf.count < vcf.attempted) incomplete = true"))
    }

    @Test
    fun `the logs get the record in no language, so a report from a phone in any language says which reason it was`() {
        // Until 2.2.10 the logged sentence held the reason's code; worded in the app's language, it would hold none.
        // What such a line reads, for a reason and for a backup, a manual run and a scheduled one.
        assertEquals(
            "Manual backup finished: failed|nothing_read|",
            BackupDataExporter.Trigger.MANUAL.finishedLine(Recorded.of(BackupDataExporter.Result.Failure(BackupFailure.NOTHING_READ))),
        )
        assertEquals(
            "Scheduled backup finished: done|2|340|1",
            BackupDataExporter.Trigger.SCHEDULED.finishedLine(
                Recorded.of(BackupDataExporter.Outcome.Ran(BackupDataExporter.Result.Success(1, 2, 340, 1, false, false)))
            ),
        )
        assertEquals("failed||IllegalStateException: boom", BackupResultLines.encode(Recorded.of(BackupDataExporter.Outcome.Threw(IllegalStateException("boom")))))
        // Under the tag of the side that started the run, as its other lines ("Manual backup started").
        assertEquals("BackupSettings", BackupDataExporter.Trigger.MANUAL.tag)
        assertEquals("BackupWorker", BackupDataExporter.Trigger.SCHEDULED.tag)
        val screen = squash(code(source("java/me/proton/sync/settings/BackupSettingsActivity.kt")))
        assertTrue(screen, screen.contains("SyncLog.i(TAG, \"Manual backup started (\$label)\")"))
        assertTrue(screen, screen.contains("private const val TAG = \"BackupSettings\""))
        val worker = squash(code(source("java/me/proton/sync/backup/BackupScheduleWorker.kt")))
        assertTrue(worker, worker.contains("private const val TAG = \"BackupWorker\""))
    }

    @Test
    fun `a run logs that it finished once, where its result is recorded, whatever became of the screen`() {
        // Until 2.2.10 "Back up now" logged it in the screen's own coroutine: closed during the backup, the screen lost
        // the line while the run went on and recorded its result. And a scheduled run that timed out, threw or found no
        // folder logged none. Now the record logs it (BackupDataExporter.record), and nothing else does.
        val files = listOf("src/main", "src/play", "src/direct", "src/debug")
            .flatMap { root -> File(root).walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
        val loggers = files.filter { code(it.readText()).contains("backup finished") }.map { it.name }
        assertEquals(listOf("BackupDataExporter.kt"), loggers)
        val exporter = squash(code(source("java/me/proton/sync/backup/BackupDataExporter.kt")))
        assertEquals(exporter, 1, Regex(Regex.escape("trigger.finishedLine(")).findAll(exporter).count())
        assertTrue(exporter, exporter.contains("\"\$label backup finished: \${BackupResultLines.encode(recorded)}\""))
        val record = exporter.substringAfter("internal fun record(").substringBefore(" }")
        assertTrue(record, record.indexOf("BackupResultLines.recordRun(") < record.indexOf("SyncLog.i(trigger.tag, trigger.finishedLine(recorded))"))
        // Every run records through it (BackupResultLinesTest): "Back up now" in the run the application owns, not the screen's.
        val started = exporter.substringAfter("fun startRecorded(context: Context, label: String): Deferred<Outcome> {")
            .substringBefore("fun summaryOf(")
        assertTrue(started, started.contains("return runScope.async {"))
        assertTrue(started, started.contains("record(app, BackupResultLines.Recorded.of(outcome), Trigger.MANUAL) outcome"))
        val screen = squash(code(source("java/me/proton/sync/settings/BackupSettingsActivity.kt")))
        assertTrue(screen, screen.contains("val run = BackupDataExporter.startRecorded(this, label)"))
    }
}
