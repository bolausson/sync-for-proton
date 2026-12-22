package me.proton.sync.calendar

import android.provider.CalendarContract
import me.proton.sync.calendar.ClearedFields.PartList
import me.proton.sync.crypto.CalendarDecryptor
import net.fortuna.ical4j.data.CalendarBuilder
import net.fortuna.ical4j.model.Property
import net.fortuna.ical4j.model.component.VEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.StringReader

/**
 * 2.2.10 (B-036, and the stale exclusions of a series): what the download may empty on the phone. A title, description or
 * location cleared on Proton, a rule Proton dropped and the EXDATEs it removed stayed on the phone until 2.2.10, because a
 * property missing from the merged copy could also mean a part that did not decrypt; the three attempts of July 2026 lost
 * data in review for exactly that. Now a column is emptied only when Proton's copy proves its property gone: every part
 * read, both shared cards there, and no part naming it. RDATE and EXRULE also need Proton's copy to be their source (review
 * finding CTS-1): no upload sends the phone's, so in a calendar the phone writes to they go only when Proton's last copy
 * held them, and a row that repeats by the phone's own extra dates keeps its exclusions and its length.
 */
class ClearedFieldsTest {

    @Before
    fun relaxLikeTheApp() {
        System.setProperty("ical4j.parsing.relaxed", "true")
        System.setProperty("ical4j.unfolding.relaxed", "true")
        System.setProperty("ical4j.compatibility.outlook", "true")
    }

    private val title = CalendarContract.Events.TITLE
    private val description = CalendarContract.Events.DESCRIPTION
    private val location = CalendarContract.Events.EVENT_LOCATION
    private val rrule = CalendarContract.Events.RRULE
    private val rdate = CalendarContract.Events.RDATE
    private val exdate = CalendarContract.Events.EXDATE
    private val exrule = CalendarContract.Events.EXRULE
    private val dtend = CalendarContract.Events.DTEND
    private val duration = CalendarContract.Events.DURATION

    private val uid = "uid-1@example.test"

    private fun card(vararg lines: String) =
        (listOf("BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//Example//Test//EN", "BEGIN:VEVENT", "UID:$uid", "DTSTAMP:20261201T090000Z") +
            lines + listOf("END:VEVENT", "END:VCALENDAR")).joinToString("\r\n")

    /** Proton web's signed shared card (SHARED_SIGNED_FIELDS) of a one-off event. */
    private val signed = card("DTSTART:20261215T100000Z", "DTEND:20261215T110000Z", "SEQUENCE:0")

    /** Its encrypted shared card (SHARED_ENCRYPTED_FIELDS) with a title alone: description and location were cleared. */
    private val encrypted = card("SUMMARY:Planning")

    /** A readout of [parts]: (list, Type, text or null when it gave none), as CalendarDecryptor.decryptEvent hands them. */
    private fun readout(vararg parts: Triple<PartList, Int, String?>): ClearedFields.Proof {
        val r = ClearedFields.Readout()
        for ((list, type, text) in parts) r.add(list, type, text)
        return r.proof()
    }

    private fun shared(type: Int, text: String?) = Triple(PartList.SHARED, type, text)

    /** [proof] for a row of a subscribed or holiday calendar, whose feed is the only source of every property. */
    private fun feed(proof: ClearedFields.Proof) = ClearedFields.forRow(proof, readOnlyFeed = true, lastCopy = null) { error("never read") }

    /**
     * [proof] for a row of a calendar the phone writes to (a personal or an editable shared one, a guest's copy too), whose
     * last copy from Proton is [lastCopy] and which holds an RDATE or not ([rowRdate], null: could not be read).
     */
    private fun personal(proof: ClearedFields.Proof, rowRdate: Boolean? = false, lastCopy: EventCarryOver.Lines? = null) =
        ClearedFields.forRow(proof, readOnlyFeed = false, lastCopy = lastCopy) { rowRdate }

    // ---- Whether Proton's copy is whole --------------------------------------------------------------------------------

    @Test
    fun `a copy is whole only when every part gave text and both shared cards are there`() {
        fun part(list: PartList, type: Int, read: Boolean = true) = ClearedFields.Part(list, type, read)
        // Proton web's layout: shared signed and encrypted, the calendar's signed card, the guests' encrypted card.
        assertTrue(ClearedFields.whole(listOf(
            part(PartList.SHARED, 2), part(PartList.SHARED, 3), part(PartList.CALENDAR, 2), part(PartList.ATTENDEES, 3)
        )))
        // A subscribed calendar's single clear card holds everything (calendar manifest section 1f).
        assertTrue(ClearedFields.whole(listOf(part(PartList.SHARED, 0))))
        // Any part that gave no text: an encrypted one that did not decrypt, or a Type this app does not know.
        assertFalse(ClearedFields.whole(listOf(part(PartList.SHARED, 2), part(PartList.SHARED, 3, read = false))))
        assertFalse(ClearedFields.whole(listOf(part(PartList.SHARED, 2), part(PartList.SHARED, 3), part(PartList.ATTENDEES, 3, read = false))))
        assertFalse(ClearedFields.whole(listOf(part(PartList.SHARED, 2), part(PartList.SHARED, 3), part(PartList.SHARED, 4, read = false))))
        assertFalse(ClearedFields.whole(listOf(part(PartList.SHARED, 0), part(PartList.CALENDAR, 3, read = false))))
        // A copy without the card that holds the text, or without the one that holds the times and the rule.
        assertFalse(ClearedFields.whole(listOf(part(PartList.SHARED, 2), part(PartList.CALENDAR, 3))))
        assertFalse(ClearedFields.whole(listOf(part(PartList.SHARED, 3), part(PartList.CALENDAR, 2))))
        // A clear card in an encrypted slot alone ("BEGIN:" in a Type 1 or 3 card, seen on some feeds) holds no structure.
        assertFalse(ClearedFields.whole(listOf(part(PartList.SHARED, 1))))
        // No parts at all: the "[Encrypted Event]" copy of an event that came without any.
        assertFalse(ClearedFields.whole(emptyList()))
    }

    // ---- What the parts name -------------------------------------------------------------------------------------------

    @Test
    fun `the names are the event's own properties, unfolded, in any spelling, never a component's inside it`() {
        val text = card(
            "SUMMARY:Plan",
            "LOCA",
            " TION:Room 4",
            "x-pm-conference-url;X-PM-PASSWORD=1:https://example.test/m",
            "BEGIN:VALARM", "ACTION:DISPLAY", "DESCRIPTION:Reminder", "TRIGGER:-PT15M", "END:VALARM",
            "BEGIN:VTIMEZONE", "TZID:Europe/Berlin", "BEGIN:STANDARD", "RRULE:FREQ=YEARLY", "END:STANDARD", "END:VTIMEZONE",
            "summary:Lower case"
        )
        val names = ClearedFields.propertyNames(text)
        assertTrue(names.toString(), names.containsAll(listOf("UID", "DTSTAMP", "SUMMARY", "LOCATION", "X-PM-CONFERENCE-URL")))
        // A VALARM's DESCRIPTION and a VTIMEZONE's RRULE are no event property.
        assertFalse(names.toString(), "DESCRIPTION" in names)
        assertFalse(names.toString(), "RRULE" in names)
        assertFalse(names.toString(), "TRIGGER" in names || "TZID" in names || "BEGIN" in names || "END" in names)
        // A stray line of an old description with raw line breaks counts too: a name too many only keeps a column.
        assertTrue(ClearedFields.propertyNames("DESCRIPTION:Trip\r\nLocation: Hall 2\r\n").contains("LOCATION"))
        // A line that is no property is skipped.
        assertEquals(setOf("SUMMARY"), ClearedFields.propertyNames("SUMMARY:x\r\nno colon here\r\n: empty name\r\nUmlaut\u00e4:y"))
    }

    @Test
    fun `a property is gone only from a whole copy that names it nowhere`() {
        val proof = readout(shared(2, signed), shared(3, encrypted))
        assertTrue(proof.whole)
        assertTrue(proof.gone("DESCRIPTION"))
        assertTrue(proof.gone("location"))
        assertFalse(proof.gone("SUMMARY"))
        assertFalse(proof.gone("DTSTART"))
        // A copy missing its encrypted card proves nothing, though DESCRIPTION is nowhere in what came.
        val half = readout(shared(2, signed), shared(3, null))
        assertFalse(half.whole)
        assertFalse(half.gone("DESCRIPTION"))
        assertFalse(ClearedFields.NONE.gone("DESCRIPTION"))
        // A part that names the property keeps it, whichever list it came in.
        assertFalse(readout(shared(2, signed), shared(3, encrypted), Triple(PartList.CALENDAR, 2, card("EXDATE:20261222T100000Z")))
            .gone("EXDATE"))
    }

    // ---- What a write empties ------------------------------------------------------------------------------------------

    @Test
    fun `a whole copy empties the text and series columns the write leaves out, and only those`() {
        val proof = readout(shared(2, signed), shared(3, encrypted))
        // A subscribed calendar's row, the write setting the title and the one-off's end: the description, location, rule,
        // dates and exclusions go, and the DURATION a series left (Android allows one of DTEND and DURATION).
        assertEquals(
            listOf(description, location, rrule, rdate, exdate, exrule, duration),
            ClearedFields.toClear(setOf(title, dtend), feed(proof))
        )
        // A row of a calendar the phone writes to, without extra dates: the same but the RDATE and EXRULE, which no upload
        // sends, so Proton's copy lacking them proves nothing (CTS-1).
        assertEquals(
            listOf(description, location, rrule, exdate, duration),
            ClearedFields.toClear(setOf(title, dtend), personal(proof, rowRdate = false))
        )
        // Nothing the write sets is emptied.
        assertEquals(
            listOf(rdate, exrule),
            ClearedFields.toClear(
                setOf(title, description, location, rrule, exdate, duration), feed(wholeWith("DESCRIPTION", "LOCATION", "RRULE", "EXDATE"))
            )
        )
        assertEquals(
            emptyList<String>(),
            ClearedFields.toClear(
                setOf(title, description, location, rrule, exdate, duration), personal(wholeWith("DESCRIPTION", "LOCATION", "RRULE", "EXDATE"))
            )
        )
        // A copy that is not whole empties nothing.
        assertEquals(emptyList<String>(), ClearedFields.toClear(setOf(dtend), readout(shared(2, signed), shared(3, null))))
        assertEquals(emptyList<String>(), ClearedFields.toClear(setOf(dtend), ClearedFields.NONE))
    }

    /** A whole copy whose parts name [names] (and UID, DTSTAMP, DTSTART). */
    private fun wholeWith(vararg names: String) =
        ClearedFields.Proof(true, setOf("UID", "DTSTAMP", "DTSTART") + names.toSet())

    @Test
    fun `a property a part names keeps its column even when ical4j lost it`() {
        // LOCATION is in a part, but the write does not set the column (the merge stitched the line away, say): kept.
        val proof = wholeWith("SUMMARY", "LOCATION")
        val cleared = ClearedFields.toClear(setOf(title, dtend), proof)
        assertFalse(cleared.toString(), location in cleared)
        assertTrue(cleared.toString(), description in cleared)
        // The same for the rule: a series whose RRULE ical4j lost keeps its rule and its DURATION.
        val series = ClearedFields.toClear(setOf(title, dtend), wholeWith("SUMMARY", "RRULE"))
        assertFalse(series.toString(), rrule in series || duration in series)
    }

    @Test
    fun `DURATION goes only when the row stops repeating and is written with its end`() {
        val oneOff = personal(wholeWith("SUMMARY"), rowRdate = false)
        assertTrue(duration in ClearedFields.toClear(setOf(title, dtend), oneOff))
        assertTrue(duration in ClearedFields.toClear(setOf(title, dtend), feed(wholeWith("SUMMARY"))))
        // A row that goes on repeating by extra dates only the phone holds keeps it (CTS-1), and so does one not read:
        // nulled, AOSP's clean-up would drop the DTEND the write sets too and leave the series no length at all.
        assertFalse(duration in ClearedFields.toClear(setOf(title, dtend), personal(wholeWith("SUMMARY"), rowRdate = true)))
        assertFalse(duration in ClearedFields.toClear(setOf(title, dtend), personal(wholeWith("SUMMARY"), rowRdate = null)))
        // A series keeps it: the write sets it.
        assertFalse(duration in ClearedFields.toClear(setOf(title, rrule, duration), wholeWith("SUMMARY", "RRULE")))
        // A series of RDATEs alone too, whose RRULE column is emptied.
        val rdates = ClearedFields.toClear(setOf(title, rdate, duration), wholeWith("SUMMARY", "RDATE"))
        assertTrue(rdates.toString(), rrule in rdates)
        assertFalse(rdates.toString(), duration in rdates)
        // Without an end written (an event without a start), the DURATION is the row's only length: kept.
        assertFalse(duration in ClearedFields.toClear(setOf(title), oneOff))
        // And a DURATION the write sets is never emptied.
        assertFalse(duration in ClearedFields.toClear(setOf(title, dtend, duration), oneOff))
    }

    @Test
    fun `stale placeholders go only when Proton's copy proves no EXDATE, or no series`() {
        assertTrue(ClearedFields.exclusionsGone(wholeWith("SUMMARY", "RRULE")))
        // A single event on Proton: the series ended and its exclusions go, unless the row repeats by extra dates of the
        // phone's own (CTS-1), or might: a row not read counts as holding them.
        for (names in listOf(arrayOf("SUMMARY", "EXDATE"), arrayOf("SUMMARY"))) {
            val label = names.joinToString()
            assertTrue(label, ClearedFields.exclusionsGone(feed(wholeWith(*names))))
            assertTrue(label, ClearedFields.exclusionsGone(personal(wholeWith(*names), rowRdate = false)))
            assertFalse(label, ClearedFields.exclusionsGone(personal(wholeWith(*names), rowRdate = true)))
            assertFalse(label, ClearedFields.exclusionsGone(personal(wholeWith(*names), rowRdate = null)))
        }
        assertFalse(ClearedFields.exclusionsGone(wholeWith("SUMMARY", "RRULE", "EXDATE")))
        assertFalse(ClearedFields.exclusionsGone(wholeWith("SUMMARY", "RDATE", "EXDATE")))
        assertFalse(ClearedFields.exclusionsGone(ClearedFields.Proof(false, setOf("SUMMARY"))))
        assertFalse(ClearedFields.exclusionsGone(ClearedFields.NONE))
    }

    // ---- Down the download's own path ----------------------------------------------------------------------------------

    /** The columns the mapper sets for [vEvent] among those this decides on, as CalendarMapper.buildEventValues sets them. */
    private fun written(vEvent: VEvent): Set<String> {
        val out = HashSet<String>()
        if (vEvent.summary != null) out.add(title)
        if (vEvent.description != null) out.add(description)
        if (vEvent.location != null) out.add(location)
        val series = vEvent.getProperty<Property>("RRULE") != null || vEvent.getProperty<Property>("RDATE") != null
        if (vEvent.getProperty<Property>("RRULE") != null) out.add(rrule)
        if (vEvent.getProperty<Property>("RDATE") != null) out.add(rdate)
        if (!vEvent.getProperties<Property>("EXDATE").isNullOrEmpty()) out.add(exdate)
        if (vEvent.getProperty<Property>("EXRULE") != null) out.add(exrule)
        out.add(if (series) duration else dtend)
        return out
    }

    private fun download(vararg parts: Triple<PartList, Int, String?>): Pair<VEvent, ClearedFields.Proof> {
        val texts = parts.mapNotNull { it.third }
        val vEvent = CalendarBuilder().build(StringReader(CalendarDecryptor.mergeParts(texts, uid)))
            .getComponents<VEvent>("VEVENT").first()
        return vEvent to readout(*parts)
    }

    @Test
    fun `cleared on Proton web, emptied on the phone`() {
        val (vEvent, proof) = download(shared(2, signed), shared(3, encrypted))
        assertEquals("Planning", vEvent.summary.value)
        assertNull(vEvent.description)
        val cleared = ClearedFields.toClear(written(vEvent), proof)
        assertTrue(cleared.toString(), cleared.containsAll(listOf(description, location)))
        assertFalse(cleared.toString(), title in cleared)
        // Every title, description and location cleared: Proton web stores no SUMMARY then (modelToGeneralProperties).
        val (blank, blankProof) = download(shared(2, signed), shared(3, card()))
        assertTrue(ClearedFields.toClear(written(blank), blankProof).containsAll(listOf(title, description, location)))
    }

    @Test
    fun `a part that did not decrypt never empties what it holds`() {
        // The calendar has no keys (a subscribed one whose keys Proton did not give): its encrypted card is dropped, and
        // the merged copy parses without a title. The 2.2.9 rule throws only for a calendar with keys.
        val (vEvent, proof) = download(shared(2, signed), shared(3, null))
        assertNull(vEvent.summary)
        assertEquals(emptyList<String>(), ClearedFields.toClear(written(vEvent), proof))
        // The guests' card alone failing is enough: the copy is not Proton's whole one.
        val (guests, guestsProof) = download(shared(2, signed), shared(3, encrypted), Triple(PartList.ATTENDEES, 3, null))
        assertEquals(emptyList<String>(), ClearedFields.toClear(written(guests), guestsProof))
    }

    @Test
    fun `a series Proton made single, or stripped of its EXDATEs, loses them on the phone`() {
        val seriesSigned = card("DTSTART:20261215T100000Z", "DTEND:20261215T110000Z", "RRULE:FREQ=WEEKLY")
        // Proton web's save of a whole series drops every EXDATE (getSaveEventActions.ts): the EXDATE column goes.
        val (series, seriesProof) = download(shared(2, seriesSigned), shared(3, encrypted))
        val fromSeries = ClearedFields.toClear(written(series), seriesProof)
        assertTrue(fromSeries.toString(), exdate in fromSeries)
        assertFalse(fromSeries.toString(), rrule in fromSeries || duration in fromSeries)
        assertTrue(ClearedFields.exclusionsGone(seriesProof))
        // Made a single event ("Does not repeat"): the rule goes, and so do its exclusions and the series' DURATION. The
        // row holds no extra dates, which are a feed's or the phone's own (CTS-1).
        val (single, singleProof) = download(shared(2, signed), shared(3, encrypted))
        val fromSingle = ClearedFields.toClear(written(single), personal(singleProof, rowRdate = false))
        assertTrue(fromSingle.toString(), fromSingle.containsAll(listOf(rrule, exdate, duration)))
        assertFalse(fromSingle.toString(), rdate in fromSingle)
        assertTrue(ClearedFields.exclusionsGone(personal(singleProof, rowRdate = false)))
        // A feed made it a single event: its extra dates go too.
        assertTrue(ClearedFields.toClear(written(single), feed(singleProof)).containsAll(listOf(rrule, rdate, exdate, duration)))
        // A guest's exclusion lives in the calendar's signed card alone (WebClients getCalendarSignedPartWithExdate): kept.
        val (guest, guestProof) = download(
            shared(2, seriesSigned), shared(3, encrypted), Triple(PartList.CALENDAR, 2, card("EXDATE:20261222T100000Z"))
        )
        assertFalse(exdate in ClearedFields.toClear(written(guest), guestProof))
        assertFalse(ClearedFields.exclusionsGone(guestProof))
    }

    @Test
    fun `a subscribed calendar's clear card proves what its feed dropped`() {
        val feedCard = card("DTSTART:20261215T100000Z", "DTEND:20261215T110000Z", "SUMMARY:Match")
        val (vEvent, proof) = download(shared(0, feedCard))
        assertTrue(proof.whole)
        val cleared = ClearedFields.toClear(written(vEvent), feed(proof))
        assertTrue(cleared.toString(), cleared.containsAll(listOf(description, location)))
        assertFalse(cleared.toString(), title in cleared)
    }

    // ---- What the phone may hold alone (review finding CTS-1) ----------------------------------------------------------

    @Test
    fun `a series the phone made of extra dates keeps them, its exclusions and its length, when Proton holds a single event`() {
        // A calendar app wrote the event with RDATEs (an .ics import, a calendar copied over); the create sent its start and
        // end alone (buildIcalParts writes no RDATE or EXRULE), so Proton holds a single event. Renamed on Proton web, its
        // whole copy names no RDATE, which says nothing about the phone's.
        val (vEvent, raw) = download(shared(2, signed), shared(3, encrypted))
        val proof = personal(raw, rowRdate = true)
        assertTrue(proof.phoneSeries)
        val cleared = ClearedFields.toClear(written(vEvent), proof)
        assertFalse(cleared.toString(), rdate in cleared || exrule in cleared)
        // It goes on repeating: its DURATION stays, and so do its exclusions, in the column and as cancelled rows.
        assertFalse(cleared.toString(), duration in cleared || exdate in cleared)
        assertFalse(ClearedFields.exclusionsGone(proof))
        assertEquals(CalendarMapper.PlaceholderWork.NONE, CalendarMapper.placeholderWork(
            isSeries = false, hasExdates = false, rowExisted = true, isOverride = false,
            exclusionsGone = ClearedFields.exclusionsGone(proof)
        ))
        // The text Proton cleared still goes.
        assertTrue(cleared.toString(), cleared.containsAll(listOf(description, location)))
        // A row that could not be read counts as holding them.
        assertEquals(cleared, ClearedFields.toClear(written(vEvent), personal(raw, rowRdate = null)))
    }

    @Test
    fun `a subscribed calendar's feed that dropped its extra dates empties them, with the length and the exclusions`() {
        // Nothing on the phone goes up to a feed: what it no longer holds is gone, and the row is never read for it.
        val (vEvent, raw) = download(shared(0, card("DTSTART:20261215T100000Z", "DTEND:20261215T110000Z", "SUMMARY:Match")))
        var read = false
        val proof = ClearedFields.forRow(raw, readOnlyFeed = true, lastCopy = null) { read = true; true }
        val cleared = ClearedFields.toClear(written(vEvent), proof)
        assertTrue(cleared.toString(), cleared.containsAll(listOf(rrule, rdate, exdate, exrule, duration)))
        assertTrue(ClearedFields.exclusionsGone(proof))
        assertFalse(read)
    }

    @Test
    fun `extra dates Proton's last copy held and its new one lacks are emptied in any calendar`() {
        // Proton held an RDATE (another client wrote it into the encrypted card), so the phone's came from Proton, and
        // Proton dropped it: the mapping's carry-over lines (EventCarryOver) keep RDATE and EXRULE as Proton held them.
        val lastCopy = EventCarryOver.Lines(signed = "", encrypted = "CREATED:20261201T090000Z\r\nRDATE:20261222T100000Z\r\n")
        val (vEvent, raw) = download(shared(2, signed), shared(3, encrypted))
        val proof = personal(raw, rowRdate = true, lastCopy = lastCopy)
        assertFalse(proof.phoneSeries)
        val cleared = ClearedFields.toClear(written(vEvent), proof)
        assertTrue(cleared.toString(), cleared.containsAll(listOf(rdate, exdate, duration)))
        // An EXRULE that copy did not hold stays.
        assertFalse(cleared.toString(), exrule in cleared)
        assertTrue(ClearedFields.exclusionsGone(proof))
        // In any spelling, in either card.
        assertEquals(setOf("EXRULE"), ClearedFields.phoneOnly(false, EventCarryOver.Lines("rdate;VALUE=DATE:20261222\r\n", "")))
        assertEquals(
            emptySet<String>(),
            ClearedFields.phoneOnly(false, EventCarryOver.Lines("RDATE:20261222T100000Z\r\n", "EXRULE:FREQ=MONTHLY\r\n"))
        )
        // A last copy not known (a new row, a mapping a version before 2.2.10 wrote) or holding neither keeps both; a feed
        // keeps neither.
        assertEquals(setOf("RDATE", "EXRULE"), ClearedFields.phoneOnly(false, null))
        assertEquals(setOf("RDATE", "EXRULE"), ClearedFields.phoneOnly(false, EventCarryOver.NONE))
        assertEquals(emptySet<String>(), ClearedFields.phoneOnly(true, null))
    }

    @Test
    fun `the row's RDATE is read only when it decides what the write empties`() {
        var reads = 0
        fun read(answer: Boolean?): () -> Boolean? = { reads++; answer }
        // A copy with a rule repeats whatever the row holds; one with extra dates writes them; one not whole proves
        // nothing; a feed's copy is the only source.
        ClearedFields.forRow(wholeWith("SUMMARY", "RRULE"), false, null, read(true))
        ClearedFields.forRow(wholeWith("SUMMARY", "RDATE"), false, null, read(true))
        ClearedFields.forRow(ClearedFields.Proof(false, setOf("SUMMARY")), false, null, read(true))
        ClearedFields.forRow(wholeWith("SUMMARY"), true, null, read(true))
        assertEquals(0, reads)
        // A single event on Proton, in a calendar the phone writes to: read once.
        val single = ClearedFields.forRow(wholeWith("SUMMARY"), false, null, read(false))
        assertEquals(1, reads)
        assertEquals(false, single.rowRdate)
        assertTrue(single.stopsRepeating)
        assertEquals(wholeWith("SUMMARY").names, single.names)
    }

    @Test
    fun `a proof no row placed keeps what the phone may hold alone`() {
        // Safe by default: a caller that does not place the proof (ClearedFields.forRow) empties no RDATE or EXRULE, and a
        // single event's copy then leaves the exclusions and the length a series of the phone's would need.
        val raw = readout(shared(2, signed), shared(3, encrypted))
        assertEquals(setOf("RDATE", "EXRULE"), raw.phoneOnly)
        assertTrue(raw.absent("RDATE"))
        assertFalse(raw.gone("RDATE") || raw.gone("EXRULE"))
        assertEquals(listOf(description, location, rrule), ClearedFields.toClear(setOf(title, dtend), raw))
        assertFalse(ClearedFields.exclusionsGone(raw))
    }

    @Test
    fun `a title the app made up never replaces the phone's on an update`() {
        // No part gave text (a calendar without keys whose parts are all encrypted): CalendarDecryptor's "[Encrypted Event]".
        val none = readout(shared(2, null), shared(3, null))
        assertTrue(none.titleMadeUp)
        assertFalse(none.whole)
        assertTrue(readout().titleMadeUp)
        // One part read: its title, or none, is the event's own.
        assertFalse(readout(shared(0, card("DTSTART:20261215T100000Z")), shared(3, null)).titleMadeUp)
        assertFalse(readout(shared(2, signed), shared(3, encrypted)).titleMadeUp)
        // An external calendar's rebuild: made up only when no clear part had a title.
        assertTrue(ClearedFields.rebuilt(ClearedFields.EXTERNAL_TITLE).titleMadeUp)
        assertFalse(ClearedFields.rebuilt("Match").titleMadeUp)
        assertFalse(ClearedFields.rebuilt(null).titleMadeUp)
        // A rebuilt copy proves nothing gone, made-up title or not.
        assertFalse(ClearedFields.rebuilt(ClearedFields.EXTERNAL_TITLE).whole)
        assertEquals(emptyList<String>(), ClearedFields.toClear(setOf(dtend), ClearedFields.rebuilt("Match")))
        assertFalse(ClearedFields.NONE.titleMadeUp)
    }

    // ---- Where it is wired ---------------------------------------------------------------------------------------------

    private fun source(path: String) = File(path).readText().replace("\r\n", "\n")
    private val adapter by lazy { source("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt") }
    private val mapper by lazy { source("src/main/java/me/proton/sync/calendar/CalendarMapper.kt") }
    private val decryptor by lazy { source("src/main/java/me/proton/sync/crypto/CalendarDecryptor.kt") }

    private fun squash(text: String): String = text.lines()
        .filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
        .joinToString("\n") { it.substringBefore(" // ") }
        .replace(Regex("\\s+"), " ")

    private fun body(text: String, signature: String): String {
        assertTrue("$signature not found", text.contains(signature))
        return text.substringAfter(signature).substringBefore("\n    }\n")
    }

    @Test
    fun `the decryptor hands every part of every list to the readout, given text or not`() {
        val decrypt = squash(body(decryptor, "internal fun decryptEvent("))
        assertTrue(decrypt, decrypt.contains("readout: ClearedFields.Readout? = null"))
        assertTrue(decrypt, decrypt.contains("if (data != null) iCalParts.add(data) readout?.add(list, part.type, data) }"))
        for (list in listOf("SHARED", "CALENDAR", "PERSONAL", "ATTENDEES")) {
            assertTrue(list, decrypt.contains("take(ClearedFields.PartList.$list, part,"))
        }
        // 2.2.9's rule stands: a calendar with keys still never hands back an event missing an encrypted part.
        assertTrue(decrypt, decrypt.contains("if (undecrypted > 0 && calendarKeys.isNotEmpty()) {"))
    }

    @Test
    fun `the download proves nothing with a rebuilt copy, and hands its proof to the mapper and the placeholders`() {
        val parse = squash(body(adapter, "private fun decryptAndParseVEvent("))
        assertTrue(parse, parse.contains("var readout: ClearedFields.Readout? = ClearedFields.Readout()"))
        assertTrue(parse, parse.contains("calendarDecryptor.decryptEvent( account.name, event, calKeys, calPassphrases, sharedParts, readout )"))
        // The external calendar's rebuild from its clear parts, and the API's times standing in for text that did not parse.
        assertTrue(parse, parse.contains("iCalString = buildExternalEventICal(event) sharedParts.clear() readout = null"))
        assertTrue(parse, parse.contains(
            "proof = if (parsed.rebuilt || readout == null) ClearedFields.rebuilt(vEvent.summary?.value) else readout.proof()"
        ))
        assertTrue(squash(body(adapter, "private fun buildExternalEventICal(")).contains(
            "if (!foundSummary) { sb.append(\"SUMMARY:\${ClearedFields.EXTERNAL_TITLE}\${cr}\") }"
        ))
        assertTrue(squash(body(adapter, "private fun parseEventICal(")).contains(
            "return ParsedICal(CalendarBuilder().build(StringReader(fallback)), fallback, rebuilt = true)"
        ))
        val write = squash(body(adapter, "private fun writeFetchedEventRows("))
        assertTrue(write, write.contains("times = downloaded.times, goneOnProton = proof, keptExdates = kept.values, rowExpansion = rowExpansion )"))
        assertTrue(write, write.contains("exclusionsGone = ClearedFields.exclusionsGone(proof) )"))
        // Placed for the row before the write it decides (CTS-1): a feed's, what the last copy held, and the row's RDATE
        // read only when it decides.
        val placed = "val proof = ClearedFields.forRow(downloaded.proof, readOnlyFeed = calInfo.type != 0, " +
            "lastCopy = existing?.let { EventCarryOver.of(it) }) { effectiveExistingId?.let { hasRdate(provider, it) } }"
        assertTrue(write, write.contains(placed))
        assertTrue(write, write.indexOf(placed) < write.indexOf("CalendarMapper.mapToAndroidOps("))
        assertFalse(write, write.contains("goneOnProton = downloaded.proof") || write.contains("exclusionsGone(downloaded.proof)"))
        assertTrue(squash(body(adapter, "private suspend fun applyFetchedEvents(")).contains(
            "existing = existing )"
        ))
        // An unreadable row is not known, which counts as holding an RDATE.
        assertTrue(squash(body(adapter, "private fun hasRdate(")).contains(
            "?.use { c -> if (c.moveToFirst()) !c.getString(0).isNullOrBlank() else null } } catch (e: Exception) { null"
        ))
        // The repair's question whether Proton changed an event reads the columns as the download leaves them (B-113),
        // with the proof placed for the row in the same way, its RDATE as read now.
        val stamps = squash(body(adapter, "private fun stampsUnchangedReset("))
        assertTrue(stamps, stamps.contains(
            "CalendarMapper.sharedValuesAsWritten(vEvent, androidCalId, event.id, account.name, downloaded.times, current, proof)"
        ))
        assertTrue(stamps, stamps.contains(
            "val proof = ClearedFields.forRow(downloaded.proof, readOnlyFeed = calInfo.type != 0, lastCopy = EventCarryOver.of(existing)) { " +
                "!current.getOrNull(EventConflictGuard.COLUMN_RDATE).isNullOrBlank() }"
        ))
    }

    @Test
    fun `the mapper empties only an update's columns, through the one rule`() {
        val ops = squash(body(mapper, "internal fun mapToAndroidOps("))
        val update = ops.substringAfter("if (existingEventId != null) {").substringBefore("} else { val values = buildEventValues(")
        assertTrue(update, update.contains(
            "hasAttendees, selfStatus, protonEventColor, attendeeDataTrustworthy, preserveDirty, times) val emptied = emptyGone(values, goneOnProton)"
        ))
        // A new row starts empty: nothing to clear.
        assertEquals(ops, 1, Regex(Regex.escape("emptyGone(")).findAll(ops).count())
        val written = squash(body(mapper, "internal fun sharedValuesAsWritten("))
        assertTrue(written, written.contains("emptyGone(values, goneOnProton)"))
        assertFalse(written, written.contains("column in text"))
        val empty = squash(body(mapper, "private fun emptyGone("))
        // A made-up title is taken out before anything is decided: the row keeps its own.
        assertTrue(empty, empty.contains(
            "if (proof.titleMadeUp) values.remove(CalendarContract.Events.TITLE) val columns = ClearedFields.toClear(values.keySet(), proof)"
        ))
        assertTrue(empty, empty.contains(
            "val columns = ClearedFields.toClear(values.keySet(), proof) for (column in columns) values.putNull(column)"
        ))
        // Never the colour: an API field, no part of the copy.
        assertFalse(source("src/main/java/me/proton/sync/calendar/ClearedFields.kt").contains("EVENT_COLOR"))
    }

    @Test
    fun `the stale fixture is a debug verb that writes made-up text as the download does, never over an unsent edit`() {
        val activity = source("src/main/java/me/proton/sync/settings/SyncSettingsActivity.kt")
        assertTrue(activity.contains(
            "\"window_fixture\", \"download_fault\", \"stale_fixture\", \"event_instances\" -> debugCalendarDownloadFixture(command, account, intent, tag)"
        ))
        val fixture = squash(body(source("src/main/java/me/proton/sync/calendar/CalendarDownloadDebug.kt"), "suspend fun staleFixture("))
        // An unsent deletion too (review finding R7-CALDL-REV-4).
        assertTrue(fixture, fixture.contains("if (row.dirty || row.deleted) {"))
        assertTrue(fixture, fixture.contains("values[CalendarContract.Events.DIRTY] = 0"))
        // With the row's whole expansion set (EventExpansion, 2.2.10).
        assertTrue(fixture, fixture.contains(
            "if (EventExpansion.update(provider, account, eventId) { set -> if (EventExpansion.isDeleted(set)) null else values } == 0) {"
        ))
        assertTrue(fixture, fixture.contains("dao.setSyncTag(account.name, listOf(mapping.protonEventId), EventRetimePlanner.RETIME_TAG)"))
        // CTS-1's device check: a single event made a series of extra dates, its own start first (B-016), never a series.
        assertTrue(fixture, fixture.contains("\"rdate\" -> { if (row.series || override || start == null) {"))
        assertTrue(fixture, fixture.contains("values[CalendarContract.Events.RDATE] = (listOf(start, start + week, start + 2 * week)"))
        // The debug script is not part of the public source, whose build check runs these tests from app/ alone.
        val script = File("../tools/debug/sync-debug.sh")
        Assume.assumeTrue("no debug script in this source tree", script.exists())
        val text = script.readText()
        assertTrue(text.contains("\n  stale-fixture)\n"))
        assertTrue(text.contains("--es debug_command stale_fixture "))
        assertTrue(text.contains("case \"$4\" in text|exclusion|rule|rdate|show) ;; *) usage ;; esac"))
    }
}
