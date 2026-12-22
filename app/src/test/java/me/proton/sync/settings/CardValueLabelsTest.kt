package me.proton.sync.settings

import java.io.File
import me.proton.sync.settings.CardValueLabels.Shown
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The account card's interval and range values (2.2.10, B-122): the picker's entry for a value it offers, and for one it
 * does not (restored from a backup, or set by a debug verb) the value in words of its unit, in the app's language, as
 * the code that acts on the value reads it ([CardValueLabels]). Until 2.2.10 such a value was English in every language
 * ("45 minutes"; "1 hour" and "6 months" for text that is no number) and cut to whole hours or days ("1 hours").
 */
class CardValueLabelsTest {

    private companion object {
        val ITEM = Regex("<item>(.*?)</item>")

        /** The string array [name] of the English strings, as the pickers get it. */
        fun array(name: String, folder: String = "values"): List<String> {
            val xml = File("src/main/res/$folder/strings.xml").readText()
            val body = Regex("<string-array name=\"$name\"[^>]*>(.*?)</string-array>", RegexOption.DOT_MATCHES_ALL)
                .find(xml)!!.groupValues[1]
            return ITEM.findAll(body).map { it.groupValues[1] }.toList()
        }

        val INTERVALS = array("sync_interval_values")
        val PAST = array("calendar_past_values")
        val FUTURE = array("calendar_future_values")

        fun entry(values: List<String>, value: String) = Shown.Entry(values.indexOf(value).also { assertTrue(value, it >= 0) })

        /** [raw] as Android shows it: \u escapes decoded, soft hyphens and the backslash before an apostrophe taken out. */
        fun decode(raw: String): String =
            Regex("\\\\u([0-9a-fA-F]{4})").replace(raw) { it.groupValues[1].toInt(16).toChar().toString() }
                .replace("\u00AD", "").replace("\\'", "'")
    }

    private fun source(path: String) = File("src/main/java/me/proton/sync/$path").readText().replace("\r\n", "\n")

    @Test
    fun `a value the picker offers is its entry`() {
        for (v in INTERVALS) assertEquals(v, entry(INTERVALS, v), CardValueLabels.syncInterval(v, INTERVALS))
        for (v in INTERVALS.filter { it != "-1" }) {
            assertEquals(v, entry(INTERVALS, v), CardValueLabels.fallbackInterval(true, v, INTERVALS))
        }
        for (v in PAST.filter { it != "custom" }) assertEquals(v, entry(PAST, v), CardValueLabels.rangeDays(v, 180, PAST))
        for (v in FUTURE.filter { it != "custom" }) assertEquals(v, entry(FUTURE, v), CardValueLabels.rangeDays(v, 365, FUTURE))
    }

    @Test
    fun `an interval the picker does not offer is in the largest unit that holds it whole`() {
        assertEquals(Shown.Minutes(45), CardValueLabels.syncInterval("2700", INTERVALS))
        // Until 2.2.10 "1 hours" and "1 days": the unit was cut to whole hours or days.
        assertEquals(Shown.Minutes(90), CardValueLabels.syncInterval("5400", INTERVALS))
        assertEquals(Shown.Hours(3), CardValueLabels.syncInterval("10800", INTERVALS))
        assertEquals(Shown.Hours(36), CardValueLabels.syncInterval("129600", INTERVALS))
        assertEquals(Shown.Days(2), CardValueLabels.syncInterval("172800", INTERVALS))
        assertEquals(Shown.Days(7), CardValueLabels.fallbackInterval(true, "604800", INTERVALS))
        // Whole minutes, as the schedulers count them.
        assertEquals(Shown.Minutes(16), CardValueLabels.syncInterval("1000", INTERVALS))
        assertEquals(Shown.Minutes(16), CardValueLabels.fallbackInterval(true, "1000", INTERVALS))
        // As the picker offers it where it does, whatever the seconds after the minute.
        assertEquals(entry(INTERVALS, "3600"), CardValueLabels.syncInterval("3630", INTERVALS))
    }

    @Test
    fun `the sync interval reads as the periodic sync does`() {
        // Text that is no number is the default, 1 hour (SyncUtils.applyPeriodicSync), as before only in English.
        for (v in listOf("abc", "", " 3600", "1.5", null)) assertEquals("$v", entry(INTERVALS, "3600"), CardValueLabels.syncInterval(v, INTERVALS))
        // No period above zero arms no periodic sync: Manual only (until 2.2.10 "0 minutes" for 0).
        for (v in listOf("-1", "-5", "0")) assertEquals(v, entry(INTERVALS, "-1"), CardValueLabels.syncInterval(v, INTERVALS))
        // Android raises a period under 15 minutes to 15 minutes (until 2.2.10 "1 minute", or "0 minutes" under one).
        for (v in listOf("1", "59", "60", "600", "899", "900")) {
            assertEquals(v, entry(INTERVALS, "900"), CardValueLabels.syncInterval(v, INTERVALS))
        }
        assertEquals(Shown.Minutes(16), CardValueLabels.syncInterval("960", INTERVALS))
        // The readers this follows: the default, and Manual only at or below zero, the one rule every reader asks
        // (SyncPreferences.isManualOnlyInterval: nothing armed, no run Android starts by itself, no retry promised).
        val utils = source("SyncUtils.kt")
        assertTrue(utils.contains("SyncPreferences.eventLoopIntervalKey(parentAccountName),\n            SyncConstants.DEFAULT_INITIAL_PERIODIC_SYNC_SECONDS,"))
        assertTrue(utils.contains("internal fun periodicSyncWanted(enabled: Boolean, seconds: Long, syncAllowed: Boolean): Boolean =\n        syncAllowed && enabled && !SyncPreferences.isManualOnlyInterval(seconds)"))
        val labels = source("settings/CardValueLabels.kt")
        assertTrue(labels.contains("stored?.toLongOrNull() ?: SyncConstants.DEFAULT_INITIAL_PERIODIC_SYNC_SECONDS"))
        assertTrue(labels.contains("if (SyncPreferences.isManualOnlyInterval(seconds)) {"))
    }

    @Test
    fun `a Fallback full sync reads as its watchdog does`() {
        // Switched off, a negative interval or one under a minute schedules nothing: Off. Until 2.2.10 a stored -1 with
        // the switch on read "Manual only", and under a minute "0 minutes".
        assertEquals(Shown.Off, CardValueLabels.fallbackInterval(false, "3600", INTERVALS))
        for (v in listOf("-1", "-60", "0", "59")) assertEquals(v, Shown.Off, CardValueLabels.fallbackInterval(true, v, INTERVALS))
        // Text that is no number is the watchdog's default, 12 hours (until 2.2.10 "1 hour").
        for (v in listOf("abc", "", null)) assertEquals("$v", entry(INTERVALS, "43200"), CardValueLabels.fallbackInterval(true, v, INTERVALS))
        // WorkManager runs nothing more often than every 15 minutes.
        for (v in listOf("60", "840", "900")) assertEquals(v, entry(INTERVALS, "900"), CardValueLabels.fallbackInterval(true, v, INTERVALS))
        val worker = source("SyncWorker.kt")
        assertTrue(worker.contains("SyncPreferences.fallbackContactsIntervalKey(accountName), SyncPreferences.DEFAULT_FALLBACK_INTERVAL_SECONDS\n                )?.toLongOrNull() ?: 43200L"))
        assertTrue(worker.contains("scheduleForAccount(context, accountName, \"contacts\", intervalMinutesFor(contactsInterval))"))
        assertTrue(worker.contains("val watchdogInterval = maxOf(userIntervalMinutes + 1, MIN_INTERVAL_MINUTES)"))
        assertEquals("43200", me.proton.sync.SyncPreferences.DEFAULT_FALLBACK_INTERVAL_SECONDS)
    }

    @Test
    fun `a day count reads as the calendar sync does`() {
        // Text that is no number is the row's own default: until 2.2.10 both rows read "6 months", Future's being 1 year.
        assertEquals(entry(PAST, "180"), CardValueLabels.rangeDays("abc", 180, PAST))
        assertEquals(entry(FUTURE, "365"), CardValueLabels.rangeDays("abc", 365, FUTURE))
        assertEquals(entry(FUTURE, "365"), CardValueLabels.rangeDays(null, 365, FUTURE))
        // Any other count is that many days, below 1 one day (SyncPreferences.calendarRangeDays). 0 is no longer All,
        // which 1.4.12 put in a setting of its own (until 2.2.10 the row said "All", and the sync's window began now).
        assertEquals(Shown.Days(14), CardValueLabels.rangeDays("14", 180, PAST))
        assertEquals(Shown.Days(1), CardValueLabels.rangeDays("0", 180, PAST))
        assertEquals(Shown.Days(1), CardValueLabels.rangeDays("-5", 365, FUTURE))
        assertEquals(Shown.Days(400), CardValueLabels.rangeDays("400", 365, FUTURE))
        // Five digits at most, all the custom dialog takes (SyncPreferences.MAX_RANGE_DAYS, 2.2.10).
        assertEquals(Shown.Days(99_999), CardValueLabels.rangeDays("1000000", 180, PAST))
        // A count the picker offers reads as its entry however it is written.
        assertEquals(entry(PAST, "30"), CardValueLabels.rangeDays("030", 180, PAST))
        // The reader this follows, the sync's window's (CalendarSyncAdapter.resolveCalendarFetchPlan).
        val sync = source("calendar/CalendarSyncAdapter.kt")
        for (range in listOf("Past", "Future")) {
            val upper = range.uppercase()
            assertTrue(range, sync.contains("SyncPreferences.calendarRangeDays(\n            prefs.getString(SyncPreferences.calendar${range}DaysKey(account.name), null), SyncPreferences.DEFAULT_${upper}_DAYS\n        )"))
        }
        assertTrue(source("settings/CardValueLabels.kt").contains("val days = SyncPreferences.calendarRangeDays(stored, default)"))
    }

    @Test
    fun `the card's rows word their values through CardValueLabels, never in English of their own`() {
        val activity = source("settings/SyncSettingsActivity.kt")
        for (english in listOf("\"1 hour\"", "\"6 months\"", "\"1 minute\"", "\"1 day\"", " minutes\"", " hours\"", " days\"", "\"e.g. ")) {
            assertFalse(english, activity.contains(english))
        }
        // Each row reads its value against its own picker's values, once, for its words and its picker's choice.
        assertTrue(activity.contains("read = { v -> CardValueLabels.rangeDays(v, SyncPreferences.DEFAULT_PAST_DAYS, pastValues.asList()) },"))
        assertTrue(activity.contains("read = { v -> CardValueLabels.rangeDays(v, SyncPreferences.DEFAULT_FUTURE_DAYS, futureValues.asList()) },"))
        assertTrue(activity.contains("read = { v -> CardValueLabels.syncInterval(v, intervalValues.asList()) },"))
        val bind = activity.substringAfter("private fun bindDropdownPref(").substringBefore("\n    }\n")
        assertTrue(bind, bind.contains("labelView.text = CardValueLabels.text(this, read(value), entries)"))
        // After a choice the row shows what a rebuild shows: a custom 30 days reads "1 month" at once.
        assertTrue(bind, bind.contains("val chosen = SyncPreferences.getStringOrDefault(prefs, prefKey, defaultValue)\n                show(chosen)"))
        val fallback = activity.substringAfter("private fun bindFallbackRow(").substringBefore("\n    }\n")
        assertTrue(fallback, fallback.contains("fun read() = CardValueLabels.fallbackInterval(\n            prefs.getBoolean(enabledKey, false),"))
        assertEquals(2, Regex("labelView.text = CardValueLabels.text\\(this, read\\(\\), entries\\)").findAll(fallback).count())
        assertFalse(activity.contains("private fun formatDaysLabel("))
        assertFalse(activity.contains("private fun formatIntervalLabel("))
        assertFalse(activity.contains("private fun formatFallbackLabel("))
        // The units' plurals, the hours' new in 2.2.10.
        val labels = source("settings/CardValueLabels.kt")
        for (plural in listOf("label_minutes_format", "label_hours_format", "label_days_format")) {
            assertTrue(plural, labels.contains("R.plurals.$plural"))
        }
    }

    @Test
    fun `the Fallback full sync picker has no Manual only`() {
        val entries = array("sync_interval_entries")
        val (names, values) = CardValueLabels.fallbackChoices("Off", entries.toTypedArray(), INTERVALS.toTypedArray())
        assertEquals(listOf("Off") + entries.take(8), names.toList())
        assertEquals(listOf("-1") + INTERVALS.take(8), values.toList())
        // Off is the only choice stored as -1; the interval picker's last, Manual only, is left out.
        assertEquals(listOf("Manual only"), entries.drop(8))
        assertEquals(1, values.count { it == "-1" })
        val activity = source("settings/SyncSettingsActivity.kt")
        assertTrue(activity.contains("val (fallbackOptions, fallbackOptionValues) =\n                CardValueLabels.fallbackChoices(getString(R.string.label_off), intervalEntries, intervalValues)"))
        // Both rows read against the picker's own choices and open it on what they show (bindFallbackRow).
        assertEquals(
            2,
            Regex("dialogTitle = getString\\(R\\.string\\.dialog_title_(contacts|calendar)_fallback\\),\\n\\s*entries = fallbackOptions,\\n\\s*values = fallbackOptionValues,")
                .findAll(activity).count(),
        )
    }

    /**
     * A row's picker opens on the choice the row shows (2.2.10): until then it looked the stored text up among its
     * values, so a stored 3630 the row showed as "1 hour" checked nothing, a stored 0 (Manual only) and 45 (15 minutes)
     * nothing, a Fallback full sync on "abc" (12 hours) or 30 (Off) nothing, and Past events "030" (1 month) Custom.
     */
    @Test
    fun `every picker opens on the choice its row shows`() {
        fun interval(v: String?) = CardValueLabels.checkedIndex(CardValueLabels.syncInterval(v, INTERVALS), INTERVALS)
        assertEquals(INTERVALS.indexOf("3600"), interval("3630"))
        assertEquals(INTERVALS.indexOf("-1"), interval("0"))
        assertEquals(INTERVALS.indexOf("-1"), interval("-1"))
        assertEquals(INTERVALS.indexOf("900"), interval("45"))
        assertEquals(INTERVALS.indexOf("3600"), interval("abc"))
        // A period the picker does not offer: no choice (an interval list has no Custom).
        assertEquals(-1, interval("2700"))
        assertEquals(-1, interval("129600"))

        val (_, fallbackValues) = CardValueLabels.fallbackChoices("Off", array("sync_interval_entries").toTypedArray(), INTERVALS.toTypedArray())
        val values = fallbackValues.toList()
        fun fallback(enabled: Boolean, v: String?) = CardValueLabels.checkedIndex(CardValueLabels.fallbackInterval(enabled, v, values), values)
        assertEquals(values.indexOf("43200"), fallback(true, "abc"))
        assertEquals(values.indexOf("43200"), fallback(true, null))
        assertEquals(0, fallback(true, "30"))
        assertEquals(0, fallback(true, "-1"))
        assertEquals(0, fallback(false, "3600"))
        assertEquals(values.indexOf("3600"), fallback(true, "3600"))
        assertEquals(-1, fallback(true, "5400"))
        // And it shows the picker's own entry for one of its choices.
        assertEquals(Shown.Entry(values.indexOf("7200")), CardValueLabels.fallbackInterval(true, "7200", values))

        fun past(v: String?) = CardValueLabels.checkedIndex(CardValueLabels.rangeDays(v, 180, PAST), PAST)
        assertEquals(PAST.indexOf("30"), past("030"))
        assertEquals(PAST.indexOf("180"), past("abc"))
        assertEquals(PAST.indexOf("custom"), past("14"))
        assertEquals(PAST.indexOf("30"), past("30"))
        fun future(v: String?) = CardValueLabels.checkedIndex(CardValueLabels.rangeDays(v, 365, FUTURE), FUTURE)
        assertEquals(FUTURE.indexOf("365"), future(null))
        assertEquals(FUTURE.indexOf("custom"), future("400"))

        // The dialog checks what it is given; the rows give it their reading.
        val activity = source("settings/SyncSettingsActivity.kt")
        val dialog = activity.substringAfter("private fun showListDialog(").substringBefore("\n    }\n")
        assertTrue(dialog, dialog.contains(".setSingleChoiceItems(entries, checked) { dialog, which ->"))
        assertFalse(dialog, dialog.contains("indexOf("))
        val bind = activity.substringAfter("private fun bindDropdownPref(").substringBefore("\n    }\n")
        assertTrue(bind, bind.contains("CardValueLabels.checkedIndex(read(live), values.asList())"))
        // A choice that reads as the value the picker opened with ("30" for "030") changes nothing: no sync, no offer.
        assertTrue(bind, bind.contains("if (read(chosen) != read(live)) onChangedFrom(live, chosen)"))
        val fallbackRow = activity.substringAfter("private fun bindFallbackRow(").substringBefore("\n    }\n")
        assertTrue(fallbackRow, fallbackRow.contains("CardValueLabels.checkedIndex(read(), values.asList())"))
    }

    @Test
    fun `the custom value dialog takes days only, whatever the account is called`() {
        // Until 2.2.10 a key holding "interval" made it take minutes: an account named so had 14 days stored as 840.
        val activity = source("settings/SyncSettingsActivity.kt")
        val dialog = activity.substringAfter("private fun showCustomValueDialog(").substringBefore("\n    }\n")
        assertFalse(dialog, dialog.contains("interval", ignoreCase = true))
        assertTrue(dialog, dialog.contains("hint = getString(R.string.hint_custom_days, 14)"))
        // One sentence of its own in every language: until 2.2.10 "Enter value in %s:" around the word "days", which
        // read wrong in ten languages ("Wert eingeben in Tage:", "Zadejte hodnotu v dny:").
        assertTrue(dialog, dialog.contains(".setMessage(R.string.dialog_message_enter_days)"))
        assertTrue(dialog, dialog.contains("prefs.edit().putString(prefKey, days.toString()).apply()"))
        // No label of its own any more: the row reads the stored count again (bindDropdownPref).
        assertFalse(dialog, dialog.contains("Plurals."))
        assertTrue(dialog, dialog.contains("onSelected()"))
        // Only the range pickers offer a custom value.
        assertTrue(PAST.contains("custom") && FUTURE.contains("custom"))
        assertFalse(INTERVALS.contains("custom"))
    }

    /**
     * The custom count is 1 to 99999 (SyncPreferences.MAX_RANGE_DAYS, five digits) and OK is off without one (2.2.10):
     * until then any count was stored (a huge one made the removal of older events throw), and OK with none or with 0
     * closed the dialog without a word.
     */
    @Test
    fun `the custom value dialog takes a count of 1 to 99999, OK only with one`() {
        assertEquals(14L, CardValueLabels.customDays("14"))
        assertEquals(30L, CardValueLabels.customDays(" 30 "))
        assertEquals(1L, CardValueLabels.customDays("1"))
        assertEquals(99_999L, CardValueLabels.customDays("99999"))
        for (no in listOf("", " ", "0", "00000", "-5", "1.5", "100000", "abc", null)) assertEquals("$no", null, CardValueLabels.customDays(no))
        val activity = source("settings/SyncSettingsActivity.kt")
        val dialog = activity.substringAfter("private fun showCustomValueDialog(").substringBefore("\n    }\n")
        assertTrue(dialog, dialog.contains("filters = arrayOf(android.text.InputFilter.LengthFilter(SyncPreferences.MAX_RANGE_DAYS.toString().length))"))
        assertTrue(dialog, dialog.contains("val days = CardValueLabels.customDays(input.text) ?: return@setPositiveButton"))
        assertTrue(dialog, dialog.contains("ok.isEnabled = false\n        input.doAfterTextChanged { ok.isEnabled = CardValueLabels.customDays(it) != null }"))
        // The range debug verb takes the same counts.
        val debug = activity.substringAfter("\"range\" -> {").substringBefore("\n            }\n")
        assertTrue(debug, debug.contains("val past = CardValueLabels.customDays(intent.getStringExtra(\"past\"))"))
        assertTrue(debug, debug.contains("val future = CardValueLabels.customDays(intent.getStringExtra(\"future\"))"))
    }

    /**
     * The CLDR category of a whole number [n] in [lang], for the 25 languages of the app (PluralFormsTest lists their
     * categories). Only what the picker's counts need: no fractions, no millions.
     */
    private fun category(lang: String, n: Int): String {
        val m10 = n % 10
        val m100 = n % 100
        return when (lang) {
            "cs", "sk" -> when (n) { 1 -> "one"; in 2..4 -> "few"; else -> "other" }
            "hr" -> when {
                m10 == 1 && m100 != 11 -> "one"
                m10 in 2..4 && m100 !in 12..14 -> "few"
                else -> "other"
            }
            "lt" -> when {
                m10 == 1 && m100 !in 11..19 -> "one"
                m10 in 2..9 && m100 !in 11..19 -> "few"
                else -> "other"
            }
            "lv" -> when {
                m10 == 0 || m100 in 11..19 -> "zero"
                m10 == 1 && m100 != 11 -> "one"
                else -> "other"
            }
            "pl" -> when {
                n == 1 -> "one"
                m10 in 2..4 && m100 !in 12..14 -> "few"
                else -> "many"
            }
            "ro" -> when { n == 1 -> "one"; n == 0 || m100 in 2..19 -> "few"; else -> "other" }
            "sl" -> when (m100) { 1 -> "one"; 2 -> "two"; 3, 4 -> "few"; else -> "other" }
            "ga" -> when (n) { 1 -> "one"; 2 -> "two"; in 3..6 -> "few"; in 7..10 -> "many"; else -> "other" }
            "mt" -> when {
                n == 1 -> "one"
                n == 2 -> "two"
                n == 0 || m100 in 3..10 -> "few"
                m100 in 11..19 -> "many"
                else -> "other"
            }
            "fr", "pt" -> if (n == 0 || n == 1) "one" else "other"
            else -> if (n == 1) "one" else "other"
        }
    }

    @Test
    fun `the minutes and hours plurals word a count as the interval picker does, in every language`() {
        val plurals = Regex("<plurals name=\"([^\"]+)\"[^>]*>(.*?)</plurals>", RegexOption.DOT_MATCHES_ALL)
        val item = Regex("<item quantity=\"(\\w+)\">(.*?)</item>")
        // The picker's minutes and hours, by their count and unit.
        val counts = listOf(15 to "label_minutes_format", 30 to "label_minutes_format") +
            listOf(1, 2, 4, 6, 12, 24).map { it to "label_hours_format" }
        assertEquals(INTERVALS.take(8), listOf("900", "1800", "3600", "7200", "14400", "21600", "43200", "86400"))
        // Maltese writes the picker's own way: "Siegħa 1" and "Sagħtejn" (the dual, with no number), and 11 to 19 with
        // -il ("15-il minuta", "12-il siegħa"), which no plural of its file does ("%d minuta", "%d jum").
        val ownWay = mapOf("mt" to setOf(0, 2, 3, 6))
        val folders = File("src/main/res").listFiles()!!.map { it.name }
            .filter { it == "values" || Regex("values-[a-z]{2}").matches(it) }.sorted()
        assertEquals(25, folders.size)
        var compared = 0
        for (folder in folders) {
            val lang = if (folder == "values") "en" else folder.removePrefix("values-")
            val xml = File("src/main/res/$folder/strings.xml").readText()
            val forms = plurals.findAll(xml).associate { p ->
                p.groupValues[1] to item.findAll(p.groupValues[2]).associate { it.groupValues[1] to it.groupValues[2] }
            }
            val entries = array("sync_interval_entries", folder).map { decode(it) }
            for ((i, pair) in counts.withIndex()) {
                if (i in ownWay[lang].orEmpty()) continue
                val (n, plural) = pair
                val form = decode(forms.getValue(plural).getValue(category(lang, n)))
                assertEquals("$folder $plural $n", entries[i], form.replace("%d", "$n"))
                compared++
            }
        }
        assertEquals(25 * 8 - 4, compared)
    }
}
