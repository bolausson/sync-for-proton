package me.proton.sync.calendar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.File

/**
 * A guest's own deletion of one occurrence of a repeating event it was invited to (2.2.10, GuestExclusions). Through the
 * second round of 2.2.10 it never reached Proton and did not last on the phone: the upload sent the series' answer
 * again, the cancelled row then looked like a placeholder of the download's, and the organiser's next change purged it
 * and emptied the EXDATE column, so the occurrence showed again. Proton keeps no guest's exclusion of a plain occurrence
 * (web offers a guest only "delete all" for one), so the phone keeps it; a single edit of a Proton-to-Proton invitation
 * goes up as Proton web deletes it (attendee_delete_single_edit with the series' calendar card). Made-up ids, zones and
 * times only.
 */
class GuestExclusionsTest {

    private companion object {
        const val ADAPTER = "src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt"
        const val MAPPER = "src/main/java/me/proton/sync/calendar/CalendarMapper.kt"
        const val RETIME = "src/main/java/me/proton/sync/calendar/EventRetimePass.kt"
        const val API = "src/main/java/me/proton/sync/api/ProtonApiClient.kt"
        const val SETTINGS = "src/main/java/me/proton/sync/settings/SyncSettingsActivity.kt"
        const val SCRIPT = "../tools/debug/sync-debug.sh"

        /** 2026-12-15T09:00:00Z: 10:00 in Berlin. */
        const val NINE_UTC = 1_797_325_200_000L
        /** 2026-12-15T00:00:00Z: the day an all-day occurrence starts. */
        const val MIDNIGHT = 1_797_292_800_000L
        const val CR = "\r\n"
    }

    private val adapter: String by lazy { File(ADAPTER).readText().replace("\r\n", "\n") }

    /** [text] without KDoc, block comment lines and line comments. */
    private fun code(text: String): String =
        text.lines()
            .filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
            .joinToString("\n") { it.substringBefore(" // ") }

    private fun squash(text: String): String = text.replace(Regex("\\s+"), " ")

    /** The code of the function that starts with [signature] in [text], up to its closing brace at four spaces, squashed. */
    private fun body(signature: String, text: String = adapter): String {
        assertTrue("$signature not found", text.contains(signature))
        return squash(code(text.substringAfter(signature).substringBefore("\n    }\n")))
    }

    private fun pending(id: Long, instance: Long, syncId: String? = null, marked: Boolean = false, allDay: Boolean = false) =
        GuestExclusions.Pending(id, instance, allDay, syncId, marked)

    // ---- Who is a guest ----

    @Test
    fun `a guest's copy is one Proton says this account does not organise, and its single edits are told by their row`() {
        assertTrue(GuestExclusions.isGuestCopy(0))
        assertFalse(GuestExclusions.isGuestCopy(1))
        // Not known (a mapping from before IsOrganizer was cached): no; the upload reads Proton's copy first (withKnownOrganizer).
        assertFalse(GuestExclusions.isGuestCopy(null))
        assertTrue(GuestExclusions.isGuestSingleEdit(0, singleEdit = true))
        assertFalse(GuestExclusions.isGuestSingleEdit(0, singleEdit = false))
        assertFalse(GuestExclusions.isGuestSingleEdit(1, singleEdit = true))
        assertFalse(GuestExclusions.isGuestSingleEdit(null, singleEdit = true))
        // A single edit by its row first, an exception row, then by its mapping's RECURRENCE-ID (review finding F3 of round 7):
        // a mapping last written before 1.6.13 records none, and such an edit took a plain event's way.
        assertTrue("ORIGINAL_ID", GuestExclusions.isSingleEdit(7L, null, null))
        assertTrue("ORIGINAL_SYNC_ID alone (the provider found no series row to link)", GuestExclusions.isSingleEdit(null, "made-up-series", null))
        assertTrue(
            "an override the download could not link to its series: its mapping alone tells",
            GuestExclusions.isSingleEdit(null, null, "RECURRENCE-ID;TZID=Europe/Berlin:20261215T100000")
        )
        assertTrue("an old mapping of an exception row", GuestExclusions.isSingleEdit(7L, "made-up-series", null))
        assertFalse("a series or a single event", GuestExclusions.isSingleEdit(null, null, null))
        assertFalse("blank values tell nothing", GuestExclusions.isSingleEdit(null, " ", " "))
    }

    @Test
    fun `a deleted event's record that says too little has Proton's copy read first`() {
        // CalendarSyncAdapter.deletedRowMapping. IsOrganizer not recorded (before 1.3.83): a single edit's way depends on
        // it, and so does the cancellation, asked only where it decides.
        var asked = 0
        val mails = { asked++; true }
        val quiet = { asked++; false }
        assertTrue(GuestExclusions.deletionReadsCopy(null, singleEdit = true, recurrenceIdRecorded = false, baselineRecorded = false, mayMail = quiet))
        assertEquals("a single edit reads without asking", 0, asked)
        assertTrue(GuestExclusions.deletionReadsCopy(null, false, false, false, mails))
        assertFalse(GuestExclusions.deletionReadsCopy(null, false, true, true, quiet))
        // Recorded: as it is, but for this account's own event that is no single edit by its row, whose record says
        // neither a RECURRENCE-ID nor a baseline (before 1.6.25): a single edit the download could not link to its series
        // is told by Proton's copy alone, and its cancellation must not name the series' UID alone (review finding F3 of
        // round 7).
        assertTrue(GuestExclusions.deletionReadsCopy(1, false, false, false, mails))
        assertFalse("nobody to mail", GuestExclusions.deletionReadsCopy(1, false, false, false, quiet))
        asked = 0
        for (args in listOf(
            Triple(true, false, false), // a single edit by its row: its way is known
            Triple(false, true, false), // its RECURRENCE-ID recorded
            Triple(false, false, true), // a record since 1.6.25: its missing RECURRENCE-ID says it has none
        )) {
            assertFalse("$args", GuestExclusions.deletionReadsCopy(1, args.first, args.second, args.third, mails))
        }
        assertFalse("an invitation's mails nobody", GuestExclusions.deletionReadsCopy(0, false, false, false, mails))
        assertFalse(GuestExclusions.deletionReadsCopy(0, true, false, false, mails))
        assertEquals("never asked where it decides nothing", 0, asked)
    }

    // ---- What the phone keeps ----

    @Test
    fun `a deleted plain occurrence is the guest's own unless the series' column excludes it already`() {
        val held = GuestExclusions.instantsOf("20261208T100000,20261222T100000", "Europe/Berlin")
        val mine = pending(1, NINE_UTC)
        // A placeholder of Proton's own exclusion that the phone marked as changed (Samsung, a Local to Remote re-sync).
        val echo = pending(2, NINE_UTC - 7 * 86_400_000L)
        // Marked at an earlier sync: kept whatever the column holds.
        val kept = pending(3, NINE_UTC + 7 * 86_400_000L, marked = true)
        // A single edit goes its own way.
        val edit = pending(4, NINE_UTC + 14 * 86_400_000L, syncId = "edit-id")
        assertEquals(listOf(1L, 3L), GuestExclusions.ownOf(listOf(mine, echo, kept, edit), held).map { it.id })
        assertTrue(GuestExclusions.ownOf(emptyList(), held).isEmpty())
        assertTrue(edit.onProton)
        assertFalse(mine.onProton)
        assertFalse(pending(5, 0, syncId = "").onProton)
    }

    @Test
    fun `the column's values are read as Android keeps the occurrences`() {
        val berlin = GuestExclusions.instantsOf("20261215T100000", "Europe/Berlin")
        assertEquals(setOf(NINE_UTC), berlin)
        // A UTC value, whatever the zone; an all-day date at its UTC midnight.
        assertEquals(setOf(NINE_UTC, MIDNIGHT), GuestExclusions.instantsOf("20261215T090000Z, 20261215", "America/New_York"))
        // A zone java.time does not know reads a local value as UTC; nonsense names no occurrence.
        assertEquals(setOf(NINE_UTC), GuestExclusions.instantsOf("20261215T090000", "Not/AZone"))
        assertTrue(GuestExclusions.instantsOf("TZID=x:1,20261399,,", "UTC").isEmpty())
        assertTrue(GuestExclusions.instantsOf(null, "UTC").isEmpty())
        // A wall time that occurs twice: the later instant, as the provider expands the series and the download writes the
        // placeholder (2026-10-25 02:30 in Berlin is 00:30Z, then 01:30Z).
        assertEquals(setOf(java.time.Instant.parse("2026-10-25T01:30:00Z").toEpochMilli()), GuestExclusions.instantsOf("20261025T023000", "Europe/Berlin"))
        // A wall time that does not occur (2026-03-29 02:30 in Berlin): moved forward by the gap, 01:30Z.
        assertEquals(setOf(java.time.Instant.parse("2026-03-29T01:30:00Z").toEpochMilli()), GuestExclusions.instantsOf("20261329T023000,20260329T023000", "Europe/Berlin"))
        // An all-day series: every value names the date written in it, at its UTC midnight.
        assertEquals(setOf(MIDNIGHT), GuestExclusions.instantsOf("20261215T090000Z", "UTC", allDay = true))
        assertEquals(setOf(MIDNIGHT), GuestExclusions.instantsOf("20261215, 20261215T000000", "UTC", allDay = true))
    }

    /**
     * What the upload counts as held must be exactly what the download wrote: its placeholders' ORIGINAL_INSTANCE_TIME
     * (DownloadTimes.exdateInstants) from the column it wrote (exdateColumn), in the series' zone (eventTimezone).
     * Otherwise a placeholder the phone marked as changed counts as the guest's own exclusion, and stays when the organiser
     * restores the occurrence.
     */
    @Test
    fun `the held occurrences are the ones the download's placeholders stand for`() {
        System.setProperty("ical4j.parsing.relaxed", "true")
        fun times(vararg lines: String): EventTimeColumns {
            val text = (listOf("BEGIN:VCALENDAR", "VERSION:2.0", "BEGIN:VEVENT", "UID:t") + lines + listOf("END:VEVENT", "END:VCALENDAR"))
                .joinToString(CR)
            return DownloadTimes.compute(RawEventTimes.scan(text)!!, ZoneRulesLookup.PHONE, java.time.ZoneId.of("Europe/Berlin"))
        }
        val cases = listOf(
            // Zoned, a fall-back overlap among them (2026-10-25 02:30 occurs twice in Berlin) and a spring-forward gap.
            times(
                "DTSTART;TZID=Europe/Berlin:20260301T023000", "DTEND;TZID=Europe/Berlin:20260301T033000", "RRULE:FREQ=WEEKLY",
                "EXDATE;TZID=Europe/Berlin:20261025T023000,20260329T023000", "EXDATE;TZID=Europe/Berlin:20261215T023000"
            ),
            times(
                "DTSTART;TZID=America/New_York:20261101T013000", "DURATION:PT1H", "RRULE:FREQ=DAILY",
                "EXDATE;TZID=America/New_York:20261101T013000"
            ),
            // UTC.
            times("DTSTART:20261201T090000Z", "DTEND:20261201T100000Z", "RRULE:FREQ=WEEKLY", "EXDATE:20261215T090000Z,20261222T090000Z"),
            // All-day, also with a value given as a time (B-016's case: its own date).
            times(
                "DTSTART;VALUE=DATE:20261201", "DTEND;VALUE=DATE:20261202", "RRULE:FREQ=DAILY",
                "EXDATE;VALUE=DATE:20261215,20261216", "EXDATE;TZID=Europe/Berlin:20261217T000000", "EXDATE:20261218T230000Z"
            ),
        )
        for (t in cases) {
            assertTrue(t.exdateInstants.isNotEmpty())
            assertEquals(t.exdateColumn, t.exdateInstants.toSet(), GuestExclusions.instantsOf(t.exdateColumn, t.eventTimezone!!, t.allDay))
        }
    }

    @Test
    fun `the write-back adds only what the column lacks, and says when there is nothing to write`() {
        assertEquals("20261208T100000,20261215T100000", GuestExclusions.columnWith("20261208T100000", listOf("20261215T100000")))
        assertEquals("20261215T100000", GuestExclusions.columnWith(null, listOf("20261215T100000", "20261215T100000", " ")))
        assertNull(GuestExclusions.columnWith("20261208T100000, 20261215T100000", listOf("20261215T100000")))
        assertNull(GuestExclusions.columnWith("", emptyList()))
    }

    @Test
    fun `the download keeps the guest's own values with Proton's, also where Proton's copy excludes nothing`() {
        // Proton's copy has exclusions of its own: both, Proton's first, each once.
        assertEquals("20261208T100000,20261215T100000", GuestExclusions.merged("20261208T100000", listOf("20261215T100000", "20261208T100000")))
        // Proton's copy proves none (the organiser's whole-series save dropped them): the guest's own stay.
        assertEquals("20261215T100000", GuestExclusions.merged(null, listOf("20261215T100000")))
        assertNull(GuestExclusions.merged(null, emptyList()))
        assertEquals(listOf("a", "b"), GuestExclusions.values(" a,, b ,"))
    }

    @Test
    fun `a stale exclusion's date leaves the column a copy missing a part does not write (review finding CAL-DL-3)`() {
        // The guest's kept deletion of the 10:00 occurrence on 2026-12-15 (Berlin), and Proton's own exclusion a week later.
        val stale = listOf(GuestExclusions.Kept(31L, NINE_UTC, false))
        val column = "20261215T100000,20261222T100000"
        assertEquals("20261222T100000", GuestExclusions.columnWithout(column, stale, "Europe/Berlin", false))
        // A value written in UTC for the same instant names it too; one of another instant stays.
        assertEquals("20261222T100000", GuestExclusions.columnWithout("20261215T090000Z,20261222T100000", stale, "Europe/Berlin", false))
        // Nothing goes: the column itself, as read.
        val untouched = "20261222T100000, 20261229T100000"
        assertTrue(untouched === GuestExclusions.columnWithout(untouched, stale, "Europe/Berlin", false))
        // None left: NULL.
        assertNull(GuestExclusions.columnWithout("20261215T100000", stale, "Europe/Berlin", false))
        // An all-day series: its date.
        val day = listOf(GuestExclusions.Kept(32L, MIDNIGHT, true))
        assertEquals("20261216", GuestExclusions.columnWithout("20261215,20261216", day, "UTC", true))
        // No column, or nothing stale: as it is.
        assertNull(GuestExclusions.columnWithout(null, stale, "Europe/Berlin", false))
        assertEquals(column, GuestExclusions.columnWithout(column, emptyList(), "Europe/Berlin", false))
        // The text the download writes for it in a zone java.time does not know (the UTC form) goes as well.
        assertEquals("20261222T100000", GuestExclusions.columnWithout("20261215T090000Z,20261222T100000", stale, "Made/Up_Zone", false))
    }

    // ---- A single edit, as Proton web deletes it ----

    private val sharedSigned = "BEGIN:VCALENDAR${CR}VERSION:2.0${CR}PRODID:-//Proton AG//WebCalendar//EN${CR}BEGIN:VEVENT${CR}" +
        "UID:series-uid@example.test${CR}DTSTAMP:20261101T080000Z${CR}DTSTART;TZID=Europe/Berlin:20261201T100000${CR}" +
        "DTEND;TZID=Europe/Berlin:20261201T110000${CR}RRULE:FREQ=WEEKLY${CR}EXDATE;TZID=Europe/Berlin:20261208T100000${CR}" +
        "ORGANIZER;CN=Organiser:mailto:organiser@example.test${CR}SEQUENCE:2${CR}END:VEVENT${CR}END:VCALENDAR"

    @Test
    fun `the card is the series' calendar card as web reads it, with the occurrence excluded in its DTSTART's form`() {
        // The guest's own calendar card: its EXDATE list stands for the organiser's (readCalendarEvent's merge), and so do
        // its DTSTAMP, STATUS and TRANSP.
        val calendarSigned = "BEGIN:VCALENDAR${CR}VERSION:2.0${CR}BEGIN:VEVENT${CR}UID:series-uid@example.test${CR}" +
            "DTSTAMP:20261102T080000Z${CR}EXDATE;TZID=Europe/Berlin:20261222T100000${CR}STATUS:CONFIRMED${CR}" +
            "TRANSP:TRANSPARENT${CR}END:VEVENT${CR}END:VCALENDAR"
        val card = GuestExclusions.attendeeCard("PRODID:-//Test//EN", "series-uid@example.test", sharedSigned, calendarSigned, NINE_UTC, "20261219T120000Z")
        assertEquals(
            "BEGIN:VCALENDAR${CR}PRODID:-//Test//EN${CR}VERSION:2.0${CR}BEGIN:VEVENT${CR}UID:series-uid@example.test${CR}" +
                "DTSTAMP:20261102T080000Z${CR}EXDATE;TZID=Europe/Berlin:20261222T100000${CR}" +
                "EXDATE;TZID=Europe/Berlin:20261215T100000${CR}STATUS:CONFIRMED${CR}TRANSP:TRANSPARENT${CR}" +
                "END:VEVENT${CR}END:VCALENDAR",
            card
        )
        // Without a calendar card of its own: the shared card's EXDATE and DTSTAMP, no STATUS or TRANSP (web picks none).
        val sharedOnly = GuestExclusions.attendeeCard("PRODID:-//Test//EN", "series-uid@example.test", sharedSigned, null, NINE_UTC, "20261219T120000Z")!!
        assertTrue(sharedOnly, sharedOnly.contains("DTSTAMP:20261101T080000Z${CR}EXDATE;TZID=Europe/Berlin:20261208T100000${CR}EXDATE;TZID=Europe/Berlin:20261215T100000${CR}END:VEVENT"))
        // Nothing of the shared card's other properties goes into the calendar card.
        for (absent in listOf("DTSTART", "RRULE", "ORGANIZER", "SEQUENCE", "DTEND")) assertFalse(absent, sharedOnly.contains(absent))
        // An occurrence the series excludes already is not excluded twice (deleteSingleRecurrence).
        val twice = GuestExclusions.attendeeCard("PRODID:x", "u", sharedSigned, null, NINE_UTC - 7 * 86_400_000L, "20261219T120000Z")!!
        assertEquals(1, Regex("EXDATE").findAll(twice).count())
        // No DTSTART to write the exclusion in: no card.
        assertNull(GuestExclusions.attendeeCard("PRODID:x", "u", "BEGIN:VEVENT${CR}UID:u${CR}END:VEVENT", null, NINE_UTC, "20261219T120000Z"))
        assertNull(GuestExclusions.attendeeCard("PRODID:x", "u", null, null, NINE_UTC, "20261219T120000Z"))
    }

    @Test
    fun `the card reads unfolded lines of the event only, and stamps now where neither card has a DTSTAMP`() {
        val folded = "BEGIN:VEVENT${CR}UID:u${CR}DTSTART;TZID=Europe/Ber${CR} lin:20261201T100000${CR}BEGIN:VALARM${CR}" +
            "EXDATE:20261229T090000Z${CR}END:VALARM${CR}END:VEVENT"
        val card = GuestExclusions.attendeeCard("PRODID:x", "u", folded, null, NINE_UTC, "20261219T120000Z")!!
        assertTrue(card, card.contains("DTSTAMP:20261219T120000Z${CR}EXDATE;TZID=Europe/Berlin:20261215T100000${CR}END:VEVENT"))
        assertFalse(card, card.contains("20261229"))
    }

    @Test
    fun `the exclusion takes the series' DTSTART form`() {
        assertEquals("EXDATE;TZID=Europe/Berlin:20261215T100000", GuestExclusions.exdateLineFor("DTSTART;TZID=Europe/Berlin:20261201T100000", NINE_UTC))
        assertEquals("EXDATE;VALUE=DATE:20261215", GuestExclusions.exdateLineFor("DTSTART;VALUE=DATE:20261201", MIDNIGHT))
        assertEquals("EXDATE;VALUE=DATE:20261215", GuestExclusions.exdateLineFor("DTSTART:20261201", MIDNIGHT))
        assertEquals("EXDATE:20261215T090000Z", GuestExclusions.exdateLineFor("DTSTART:20261201T090000Z", NINE_UTC))
        // A TZID java.time does not know, and a floating time: the UTC time, which Proton reads exactly.
        assertEquals("EXDATE:20261215T090000Z", GuestExclusions.exdateLineFor("DTSTART;TZID=Not/AZone:20261201T100000", NINE_UTC))
        assertEquals("EXDATE:20261215T090000Z", GuestExclusions.exdateLineFor("DTSTART:20261201T100000", NINE_UTC))
    }

    @Test
    fun `Proton's answer to the deletion is read as for other uploads`() {
        assertEquals(GuestExclusions.EditVerdict.TAKEN, GuestExclusions.editVerdict(200, 1000))
        assertEquals(GuestExclusions.EditVerdict.TAKEN, GuestExclusions.editVerdict(200, null))
        assertEquals(GuestExclusions.EditVerdict.REJECTED, GuestExclusions.editVerdict(200, 2001))
        for (passing in listOf(401, 408, 429, 500, 503)) assertEquals("$passing", GuestExclusions.EditVerdict.RETRY, GuestExclusions.editVerdict(passing, null))
        assertEquals(GuestExclusions.EditVerdict.RETRY, GuestExclusions.editVerdict(422, me.proton.sync.api.ProtonApiError.CODE_HUMAN_VERIFICATION))
        assertEquals(GuestExclusions.EditVerdict.GONE, GuestExclusions.editVerdict(422, 2501))
        assertEquals(GuestExclusions.EditVerdict.REFUSED, GuestExclusions.editVerdict(422, 2011))
        assertEquals(GuestExclusions.EditVerdict.REFUSED, GuestExclusions.editVerdict(400, 2026))
        assertEquals(GuestExclusions.EditVerdict.REJECTED, GuestExclusions.editVerdict(400, 2001))
        assertEquals(GuestExclusions.EditVerdict.REJECTED, GuestExclusions.editVerdict(404, null))
    }

    @Test
    fun `a single edit counts as cancelled on the phone only when its row differs from the last sync's`() {
        assertTrue(GuestExclusions.cancelledOnPhone("now", "then"))
        // Proton's own cancelled edit the phone marked as changed: as last synced.
        assertFalse(GuestExclusions.cancelledOnPhone("same", "same"))
        assertFalse(GuestExclusions.cancelledOnPhone(null, "then"))
        assertFalse(GuestExclusions.cancelledOnPhone("now", null))
        // Without a baseline (a mapping last written before 1.6.25), Proton's copy tells where it was read (2.2.10).
        assertTrue(GuestExclusions.cancelledOnPhone("now", null, cancelledOnProton = false))
        assertFalse(GuestExclusions.cancelledOnPhone("now", null, cancelledOnProton = true))
        // With one, the copy changes nothing.
        assertFalse(GuestExclusions.cancelledOnPhone("same", "same", cancelledOnProton = false))
        assertTrue(GuestExclusions.cancelledOnPhone("now", "then", cancelledOnProton = true))
    }

    // ---- The upload ----

    @Test
    fun `a guest's series sends nothing for its deleted occurrences, and waits behind a collision prompt`() {
        val parent = body("private suspend fun uploadCancelledOccurrenceParent(")
        val before = parent.indexOf("val before = beforeParentUpload(account, provider, parentId, mappingBefore, syncResult)")
        val set = parent.indexOf("val (exdates, exdateTz) = collectCancelledExdates(provider, parentId)")
        val sent = parent.indexOf(
            "val outcome = before ?: if (!parentUpdateGoes(provider, parentId, exdates.size, guest)) UploadOutcome.DONE else uploadModifiedEvent("
        )
        // Who organises the series is read from Proton where its mapping records none (2.2.10, CancelledSingleEditsTest).
        assertTrue(parent, parent.indexOf("val mappingBefore = withKnownOrganizer(account, parentId, syncResult)") in 0 until before)
        assertTrue(parent, before > 0 && set > before && sent > set)
        // The EXDATE line only where the series goes up as the organiser's (not for a guest's copy, nor while it waits).
        val goes = body("private fun parentUpdateGoes(")
        assertTrue(goes, goes.contains("if (!guest) SyncLog.i(TAG, CancelledExdates.uploadLine(parentId, dates, goes))"))
        assertTrue(parent, parent.contains(
            "if (guest) { keepGuestExclusions(account, provider, parentId, uploadContext, mappingBefore, outcome, before == null, " +
                "suppressAttendeeEmails, syncResult) } else {"
        ))
        // The organiser's write-back stays in the other branch.
        assertTrue(parent, parent.indexOf("val resyncRestamp = if (suppressAttendeeEmails)") > parent.indexOf("} else {"))
        val gate = body("private fun beforeParentUpload(")
        val held = gate.indexOf("if (EventConflictGuard.isHeld(context, account.name, protonId)) {")
        // Its waiting occurrences keep no open Local to Remote full re-sync's record (review finding F1 of round 7).
        val counted = gate.indexOf(
            "synchronized(syncResult.stats) { syncResult.stats.numSkippedEntries++ } " +
                "heldForAnswer(account) { waitingOccurrences(provider, parentId) } return UploadOutcome.RETRY }"
        )
        val unknown = gate.indexOf("if (mapping.cachedIsOrganizer == null) return UploadOutcome.RETRY")
        val guest = gate.indexOf("if (GuestExclusions.isGuestCopy(mapping.cachedIsOrganizer)) return if (!isRowDirty(provider, parentId)) UploadOutcome.DONE else null")
        assertTrue(gate, held > 0 && counted > held && unknown > counted && guest > unknown)
        // An organiser's single edit the phone cancelled is no part of it: its deletion goes before any series' upload
        // (CancelledSingleEditsTest), never from here.
        assertTrue(gate, gate.trim().endsWith("return null"))
        for (never in listOf("syncCalendarEvents", "readPending", "uploadContext", "organiserEditCancelled")) assertFalse(never, gate.contains(never))
        assertFalse(adapter.contains("organiserEditCancelled"))
        // Only after Proton took the series' own upload, if it had one: any other outcome keeps every row waiting.
        val keep = body("private fun keepGuestExclusions(")
        assertTrue(keep, keep.contains("if (series == null || outcome != UploadOutcome.DONE) return outcome"))
        // The log says whether the series' own change went up in the same call.
        assertTrue(keep, keep.contains("(if (ownSent) \"the series' own change went up apart from them\" else \"nothing else sent\")"))
        // Unreadable counts as dirty: the series' own upload is never skipped for want of a read.
        assertTrue(body("private fun isRowDirty(").contains("?: true } catch (e: Exception) { true"))
    }

    @Test
    fun `the deleted occurrences are kept on the phone, nobody is emailed and no answer goes`() {
        val keep = body("private fun keepGuestExclusions(")
        assertTrue(keep, keep.contains("val held = GuestExclusions.instantsOf(row.column, zone, row.allDay)"))
        val own = keep.indexOf("val own = GuestExclusions.ownOf(pending, held)")
        val mark = keep.indexOf("GuestExclusions.mark(provider, account, own.filter { !it.marked }.map { it.id })")
        val write = keep.indexOf("writeGuestColumn(account, provider, parentId, row.column, added, suppressAttendeeEmails)")
        assertTrue(keep, own > 0 && mark > own && write > mark)
        assertTrue(keep, keep.contains("if (row.deleted) return UploadOutcome.DONE"))
        assertTrue(keep, keep.contains("return UploadOutcome.DONE"))
        // Only what the column lacks is written; a single edit Proton took counts as excluded too.
        assertTrue(keep, keep.contains("val added = excluded.filter { it.instance !in held }"))
        assertTrue(keep, keep.contains("if (guestEditCancelled(account, provider, uploadContext, series, edit, syncResult)) excluded.add(edit)"))
        // No path of a guest's deletion emails anybody, answers the invitation or uploads the series.
        for (fn in listOf(
            "private fun keepGuestExclusions(", "private fun guestEditCancelled(", "private fun sendGuestEditDeletion(",
            "private fun guestEditDeleted(", "private fun excludeOccurrence(", "private fun writeGuestColumn(",
            "private fun restoreCancelledEdit(", "private fun settleEditDeletion(", "private suspend fun guestEditDeletedLocked("
        )) {
            val text = body(fn)
            for (never in listOf("inviteSender", "sendDeletionCancellations", "uploadAttendeeRsvp", "updateAttendeeStatus", "syncCalendarEvents", "uploadModifiedEvent")) {
                assertFalse("$fn calls $never", text.contains(never))
            }
        }
        // The write-back is the app's own: the series' baseline follows it, and a prepared re-sync row stays the re-sync's.
        val column = body("private fun writeGuestColumn(")
        assertTrue(column, column.contains("if (GuestExclusions.columnWith(column, added) == null) return false"))
        // With the row's whole expansion set, as it reads it then and only while the row still holds it (EventExpansion).
        assertTrue(column, column.contains(
            "val written = EventExpansion.update(provider, account, seriesId) { row -> " +
                "GuestExclusions.columnWith(row[CalendarContract.Events.EXDATE], added)?.let { mapOf(CalendarContract.Events.EXDATE to it) } }"
        ))
        assertTrue(column, column.indexOf("if (written == 0) return false") > column.indexOf("val written = EventExpansion.update("))
        assertFalse(column, column.contains("provider.update("))
        assertTrue(column, column.contains("if (resyncRestamp != null) restampOwnWrite(provider, account, seriesId, resyncRestamp, \"its deleted occurrences written into it\")"))
        // From the row as it was before the write, with the dates in it, and only where that was the recorded version: an edit
        // of the series' own, there already or saved since, never passes for what both sides have (round 11).
        assertTrue(column, column.indexOf("val before = EventConflictGuard.readSharedValues(provider, seriesId)") in
            0 until column.indexOf("val written = EventExpansion.update("))
        assertTrue(column, column.contains(
            "val recorded = before != null && if (mapping?.sharedFingerprint == null) !isRowDirty(provider, seriesId) " +
                "else EventConflictGuard.fingerprintOf(before) == mapping.sharedFingerprint val written = "
        ))
        assertTrue(column, column.contains("if (mapping != null && before != null && recorded) {"))
        assertTrue(column, column.contains("mapping.copy(sharedFingerprint = now.fingerprint, cachedTimes = now.times)"))
        assertFalse(column, column.contains("rowBaseline("))
    }

    @Test
    fun `a cancelled single edit settles by its own deletion, whatever its series' outcome`() {
        val settle = body("private fun settleCancelledOccurrence(")
        assertTrue(settle, settle.trim().startsWith("provider: ContentProviderClient, account: Account, rowId: Long, parentId: Long, outcome: UploadOutcome? ) { editSettles.remove(rowId)?.let { own ->"))
        val edit = body("private fun guestEditCancelled(")
        // What the mapping does not record (IsOrganizer, the baseline) is read from Proton's copy first (2.2.10); not read,
        // the row stays pending; gone, the deletion pass decides.
        // Its row is a single edit (a pending exception row of Proton's): its mapping's RECURRENCE-ID, which one last written
        // before 1.6.13 lacks, decides nothing (review finding F3 of round 7).
        val copy = edit.indexOf(
            "val copy = if (stored.cachedIsOrganizer != null && stored.sharedFingerprint != null) null " +
                "else readProtonCopy(account, stored, edit.id, syncResult)"
        )
        val unread = edit.indexOf("if (copy != null && copy.mapping == null) { if (!copy.gone) editSettles[edit.id] = CancelledRowAction.KEEP_PENDING return false }")
        assertTrue(edit, copy >= 0 && unread > copy && edit.indexOf("val mapping = copy?.mapping ?: stored") > unread)
        val guest = edit.indexOf("if (!GuestExclusions.isGuestSingleEdit(mapping.cachedIsOrganizer, singleEdit = true)) return false")
        val phone = edit.indexOf(
            "if (!GuestExclusions.cancelledOnPhone(EventConflictGuard.fingerprintLocalRow(provider, edit.id), mapping.sharedFingerprint, copy?.cancelled)) return false"
        )
        val held = edit.indexOf("if (EventConflictGuard.isHeld(context, account.name, mapping.protonEventId)) { editSettles[edit.id] = CancelledRowAction.KEEP_PENDING return false }")
        val send = edit.indexOf("sendGuestEditDeletion(")
        val settled = edit.indexOf("return settleEditDeletion(account, provider, edit.id, mapping, answer, syncResult)")
        assertTrue(edit, guest > 0 && phone > guest && held > phone && send > held && settled > send)
        // Taken or gone: the mapping goes, the row is unlinked and becomes the guest's own exclusion (marked), which the phone
        // keeps whatever Proton's copy holds later, and settles now.
        val by = body("private fun settleEditDeletion(")
        assertTrue(by, by.contains("putNull(CalendarContract.Events._SYNC_ID) put(GuestExclusions.MARK_COLUMN, GuestExclusions.MARK)"))
        assertTrue(by, by.contains("editSettles[rowId] = when (answer.verdict) {"))
        assertTrue(by, by.contains("}, null, null ) CancelledRowAction.CLEAR_DIRTY }"))
        // Only a guest's: an organiser's single edit goes as a deleted row's (CancelledSingleEditsTest).
        assertFalse(by, by.contains("guest"))
        assertTrue(body("private fun excludeOccurrence(").contains("put(CalendarContract.Events.DIRTY, 0) put(GuestExclusions.MARK_COLUMN, GuestExclusions.MARK)"))
        // Strikes as for a refused deletion, the restore at the third; a passing failure waits; a refusal over HTTP that is
        // tried again fails the run with Proton's status, as a deleted row's does.
        assertTrue(by, by.contains("bumpDeleteRejectionStrike(strikeKey, mapping.protonEventId, SyncOpResult(answer.code, answer.error))"))
        assertTrue(by, by.contains("if (answer.http !in 200..299) reportDeletionNotTaken(account, syncResult, rowId, answer.http, answer.code)"))
        assertTrue(by, by.contains("GuestExclusions.EditVerdict.RETRY -> CancelledRowAction.KEEP_PENDING"))
        // Refused for good, the occurrence is shown again: a copy of Proton's without a STATUS left it hidden for good.
        assertEquals(by, 2, by.split("syncResult) CancelledRowAction.RESTORE").size - 1)
        assertTrue(body("private fun settleCancelledOccurrence(").contains("clearCancelledRow(provider, account, rowId, shown = own == CancelledRowAction.RESTORE)"))
        val restore = body("private fun restoreCancelledEdit(")
        assertTrue(restore, restore.contains(
            "calendarEventSyncDao.upsert(mapping.copy(lastModified = 0, cachedModifyTime = null, updateSent = null)) " +
                "resetCalendarCursor(account, mapping.protonCalendarId)"
        ))
    }

    @Test
    fun `a single edit goes as Proton web deletes it, and only for a Proton-to-Proton invitation of this account's`() {
        val send = body("private fun sendGuestEditDeletion(")
        assertTrue(send, send.contains("if (!ownsCalendar(account, uploadContext.calInfo)) return null"))
        // The read of the guest's card and its PUT go together, one deletion of a series at a time.
        val oneAtATime = send.indexOf("synchronized(guestEditLocks.computeIfAbsent(account.name + \"\\n\" + seriesProtonId) { Any() }) {")
        assertTrue(send, oneAtATime > 0 && oneAtATime < send.indexOf("apiClient.getCalendarEvent(") && send.indexOf("apiClient.getCalendarEvent(") < send.indexOf("apiClient.attendeeDeleteSingleEdit("))
        assertTrue(send, send.contains("if (series.isOrganizer != 0 || series.isProtonProtonInvite != 1) {"))
        assertTrue(send, send.contains("sharedSigned = series.sharedEvents.firstOrNull { it.type == 2 }?.data, calendarSigned = series.calendarEvents.firstOrNull { it.type == 2 }?.data"))
        assertTrue(send, send.contains("\"CalendarEventContent\" to listOf(mapOf(\"Type\" to 2, \"Data\" to card, \"Signature\" to keyManager.sign(account.name, email, card)))"))
        assertTrue(send, send.contains("apiClient.attendeeDeleteSingleEdit(account.name, calendarId, editProtonId, body)"))
        assertTrue(send, send.contains("val verdict = GuestExclusions.editVerdict(response.code(), code)"))
        // Signed with this account's own member of the calendar, as web's getMemberAndAddress picks it.
        assertTrue(send, send.contains("val email = ownMember(uploadContext.calInfo.members, keyManager.getAddressEmails(account.name))?.email ?: return null"))
        val api = squash(File(API).readText())
        assertTrue(api, api.contains(
            "@PUT(\"calendar/v1/{calendarId}/events/{eventId}/attendee_delete_single_edit\") suspend fun attendeeDeleteSingleEdit( " +
                "@Tag accountName: String, @Path(\"calendarId\") calendarId: String, @Path(\"eventId\") eventId: String, @Body body: okhttp3.RequestBody ): Response<Map<String, Any>>"
        ))
        // A deleted single edit's tombstone takes that way before the plain deletion, which follows when nothing went.
        val deleted = body("private suspend fun uploadDeletedRow(")
        val guestWay = deleted.indexOf("if (GuestExclusions.isGuestSingleEdit(mapping.cachedIsOrganizer, isSingleEdit(row, mapping)) && guestEditDeletedLocked(account, provider, row, mapping, uploadContext, parentExdateLocks, suppressAttendeeEmails, syncResult) ) return")
        assertTrue(deleted, guestWay > 0 && guestWay < deleted.indexOf("apiClient.syncCalendarEvents("))
        // Under its series' row lock, the one the series' own upload and its cancelled occurrences take.
        val locked = body("private suspend fun guestEditDeletedLocked(")
        assertTrue(locked, locked.contains("val seriesId = row.originalId ?: row.originalSyncId?.takeIf { it.isNotBlank() }?.let { calendarEventSyncDao.getByProtonId(account.name, it)?.androidEventId }"))
        assertTrue(locked, locked.contains("return parentExdateLocks.computeIfAbsent(seriesId) { Mutex() }.withLock { guestEditDeleted("))
        val run = squash(code(adapter.substringAfter("private suspend fun uploadDirtyRows(").substringBefore("\n    }\n")))
        assertTrue(run, run.contains("calendarContexts = calendarContexts, parentExdateLocks = parentExdateLocks, suppressAttendeeEmails = quiet,"))
        val tomb = body("private fun guestEditDeleted(")
        assertTrue(tomb, tomb.contains("GuestExclusions.EditVerdict.REFUSED -> runBlocking { restoreRefusedDelete(account, provider, mapping, row.androidEventId, deleteRefusalReason(), syncResult) }"))
        assertTrue(tomb, tomb.contains("removeTombstone(provider, account, row.androidEventId) excludeOccurrence("))
        assertTrue(tomb, tomb.contains("if (answer.http !in 200..299) reportDeletionNotTaken(account, syncResult, row.androidEventId, answer.http, answer.code)"))
    }

    // ---- The download ----

    @Test
    fun `the download keeps the guest's own rows and values, and writes no placeholder next to them`() {
        val write = body("private fun writeFetchedEventRows(")
        val kept = write.indexOf("val kept = keptGuestExclusions(provider, androidCalId, effectiveExistingId, event, vEvent, downloaded.times)")
        assertTrue(write, kept > 0 && kept < write.indexOf("CalendarMapper.mapToAndroidOps("))
        assertTrue(write, write.contains("goneOnProton = proof, keptExdates = kept.values, rowExpansion = rowExpansion )"))
        assertTrue(write, write.contains("val purged = purgeExdatePlaceholders(provider, account, androidCalId, event.id, keepOwn = CalendarMapper.isSeries(vEvent))"))
        assertTrue(write, write.contains("vEvent, account, androidCalId, androidEventId, event.id, downloaded.times, skip = kept.instants"))
        val keptFn = body("private fun keptGuestExclusions(")
        assertTrue(keptFn, keptFn.contains("if (event.isOrganizer != 0 || !CalendarMapper.isSeries(vEvent)) return noKeptExclusions"))
        // A new row: the marked rows the bulk-deletion restore kept, by the series' Proton id alone (review finding CAL-DL-2).
        assertTrue(keptFn, keptFn.contains("val kept = GuestExclusions.readKept(provider, androidCalId, rowId ?: -1L, event.id) ?: run {"))
        assertTrue(body("private fun purgeExdatePlaceholders(").contains("PlaceholderPurge.selection(androidCalId, masterProtonId, keepOwn, tracked)"))
        val (own, ownArgs) = PlaceholderPurge.selection(5L, "made-up-series", keepOwn = true, tracked = emptySet())
        assertTrue(own, own.endsWith(" AND (${GuestExclusions.MARK_COLUMN} IS NULL OR ${GuestExclusions.MARK_COLUMN} != ?)"))
        assertEquals(GuestExclusions.MARK, ownArgs.last())
        assertFalse(PlaceholderPurge.selection(5L, "made-up-series", keepOwn = false, tracked = emptySet()).first.contains(GuestExclusions.MARK_COLUMN))
        // The deletion pass's purge after a series vanished takes them too (no keepOwn there).
        assertTrue(body("private fun purgeAfterDelete(").contains("purgeExdatePlaceholders(provider, account, androidCalId, protonId)"))
        val mapper = squash(code(File(MAPPER).readText()))
        assertTrue(mapper, mapper.contains(
            "if (keptExdates.isNotEmpty() && values.containsKey(CalendarContract.Events.EXDATE)) { values.put(CalendarContract.Events.EXDATE, " +
                "GuestExclusions.merged(values.getAsString(CalendarContract.Events.EXDATE), keptExdates)) }"
        ))
        // After the columns Proton's copy proves gone were emptied, so an emptied column takes them.
        assertTrue(mapper, mapper.indexOf("if (keptExdates.isNotEmpty()") > mapper.indexOf("val emptied = emptyGone(values, goneOnProton)"))
        // A new row takes them too: a series the bulk-deletion restore downloads again over the rows it kept (CAL-DL-2).
        val insert = mapper.substringAfter("hasAttendees, selfStatus, protonEventColor, times = times)")
            .substringBefore("addReminderOps(ops, vEvent, account, backReference = 0")
        assertTrue(insert, insert.contains(
            "if (keptExdates.isNotEmpty()) { values.put(CalendarContract.Events.EXDATE, " +
                "GuestExclusions.merged(values.getAsString(CalendarContract.Events.EXDATE), keptExdates)) } ops.add("
        ))
        assertTrue(mapper, mapper.contains("for (millis in instants) { if (millis in skip) continue"))
    }

    @Test
    fun `the duplicate sweep keeps the guest's own row, and the re-time pass never takes it for a placeholder`() {
        // StackedPlaceholdersTest has the rule; here the wiring.
        val sweep = body("private fun sweepDuplicateLocalRows(")
        assertTrue(sweep, sweep.contains("marked = c.getString(mark) == GuestExclusions.MARK"))
        assertTrue(sweep, sweep.contains("val stacked = sweepStackedPlaceholders(provider, account, rows, mappedIds, toDelete, calLogName)"))
        assertFalse(StackedPlaceholders.isPlaceholder(OrphanPlaceholders.Row(1, null, "series", 2, 2, false, 1_000L, marked = true), emptySet()))
        val retime = squash(code(File(RETIME).readText()))
        assertTrue(retime, retime.contains(
            "\${CalendarContract.Events.ORIGINAL_SYNC_ID} IS NOT NULL AND \" + \"(\${GuestExclusions.MARK_COLUMN} IS NULL OR \${GuestExclusions.MARK_COLUMN} != ?)\", " +
                "arrayOf(calendarId.toString(), CalendarContract.Events.STATUS_CANCELED.toString(), GuestExclusions.MARK)"
        ))
    }

    @Test
    fun `the mark is a sync-adapter column no other part of the app writes`() {
        assertEquals("sync_data9", GuestExclusions.MARK_COLUMN)
        // SYNC_DATA10 holds a full re-sync's stamp (ResyncFingerprint): never the same column.
        assertFalse(GuestExclusions.MARK_COLUMN == ResyncFingerprint.STAMP_COLUMN)
        val main = File("src/main/java/me/proton/sync").walkTopDown().filter { it.isFile && it.name.endsWith(".kt") }
        val writers = main.filter { it.readText().contains("SYNC_DATA9") }.map { it.name }.toList()
        assertEquals(listOf("GuestExclusions.kt"), writers)
    }

    @Test
    fun `the debug verb is read-only and wired`() {
        val settings = File(SETTINGS).readText().replace("\r\n", "\n")
        assertTrue(squash(settings).contains("\"guest_exclusions\" -> { lifecycleScope.launch(Dispatchers.IO) { try { GuestExclusionsDebug.show(applicationContext, account, syncDatabase.calendarEventSyncDao())"))
        val debug = File("src/main/java/me/proton/sync/calendar/GuestExclusionsDebug.kt").readText()
        for (never in listOf(".update(", ".insert(", ".delete(", "apiClient", "GuestExclusions.mark(")) assertFalse(never, debug.contains(never))
        // Its single edits by their row, then their mapping (review finding F3 of round 7).
        assertTrue(debug, debug.contains("CalendarContract.Events.ORIGINAL_ID, CalendarContract.Events.ORIGINAL_SYNC_ID"))
        assertTrue(debug, debug.contains("if (GuestExclusions.isSingleEdit(row[9]?.toLongOrNull(), row[10], m.cachedRecurrenceId)) {"))
        // The debug script is not part of the public source, whose build check runs these tests from app/ alone.
        val script = File(SCRIPT)
        Assume.assumeTrue("no debug script in this source tree", script.exists())
        assertTrue(script.readText().contains("--es debug_command guest_exclusions --es account \"\$(dq \"\$2\")\" --es section calendar"))
    }

    /** An answer to "only this event" of an invited series went up as an event of the user's own (2.2.13, B-137). */
    @Test
    fun `one date of an invited series changed on the phone never becomes an event of one's own`() {
        assertTrue(GuestExclusions.isOnlyOnPhone(0))
        assertFalse(GuestExclusions.isOnlyOnPhone(1))
        assertFalse(GuestExclusions.isOnlyOnPhone(null))
        assertTrue("its invitation is gone from Proton by now", GuestExclusions.isOnlyOnPhone(null, strangersLeftover = true))
        assertFalse("the user's own series", GuestExclusions.isOnlyOnPhone(1, strangersLeftover = true))
        val adapter = java.io.File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText().replace(Regex("\\s+"), " ")
        val upload = adapter.substringAfter("private suspend fun uploadModifiedEvent(").substringBefore("private fun giveUpForItsDate(")
        val kept = upload.indexOf("if (existingMapping == null && GuestExclusions.isOnlyOnPhone( seriesMapping?.cachedIsOrganizer, seriesMapping == null && isStrangersLeftover(")
        assertTrue(upload, kept in 0 until upload.indexOf("return uploadCreateEvent("))
    }
}
