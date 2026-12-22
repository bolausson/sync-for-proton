package me.proton.sync.calendar

import me.proton.sync.db.entities.CalendarEventSyncEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * What an update carries over from Proton's stored parts (EventCarryOver, B-011, 2.2.10): a video meeting's
 * X-PM-CONFERENCE-ID and X-PM-CONFERENCE-URL, CREATED, and every other property Proton web keeps through an edit, each in
 * the part it came from; never what the upload writes itself. Made-up events, links and passwords only.
 */
class EventCarryOverTest {

    private companion object {
        const val ADAPTER = "src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt"
        const val CR = "\r\n"
        const val UID = "event-uid@proton.me"
        const val CONFERENCE_ID = "X-PM-CONFERENCE-ID;X-PM-PROVIDER=2:abc-defg-hij"
        const val CONFERENCE_URL = "X-PM-CONFERENCE-URL;X-PM-PASSWORD=made-up-pass;X-PM-HOST=host@example.test:https://meet.example.test/join/abc-defg-hij"
    }

    private val adapter: String by lazy { File(ADAPTER).readText().replace("\r\n", "\n") }

    private fun code(text: String): String =
        text.lines()
            .filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
            .joinToString("\n") { it.substringBefore(" // ") }

    private fun squash(text: String): String = text.replace(Regex("\\s+"), " ")

    private fun body(signature: String): String {
        assertTrue("$signature not found", adapter.contains(signature))
        return adapter.substringAfter(signature).substringBefore("\n    }\n")
    }

    /** Proton web's signed part of an event with a Proton Meet meeting (getVeventParts: SHARED_SIGNED_FIELDS). */
    private val webSigned = "BEGIN:VCALENDAR${CR}VERSION:2.0${CR}PRODID:-//Proton AG//WebCalendar 5.0//EN${CR}BEGIN:VEVENT${CR}" +
        "UID:$UID${CR}DTSTAMP:20261201T100000Z${CR}DTSTART;TZID=Europe/Berlin:20261210T090000${CR}" +
        "DTEND;TZID=Europe/Berlin:20261210T100000${CR}ORGANIZER;CN=Organiser:mailto:organiser@example.test${CR}" +
        "SEQUENCE:0${CR}$CONFERENCE_ID${CR}END:VEVENT${CR}END:VCALENDAR"

    /** Its encrypted part (SHARED_ENCRYPTED_FIELDS and the rest), with a property only web's "rest" keeps. */
    private val webEncrypted = "BEGIN:VCALENDAR${CR}VERSION:2.0${CR}PRODID:-//Proton AG//WebCalendar 5.0//EN${CR}BEGIN:VEVENT${CR}" +
        "UID:$UID${CR}DTSTAMP:20261201T100000Z${CR}CREATED:20261201T095900Z${CR}SUMMARY:Made-up meeting${CR}" +
        "DESCRIPTION:Join the meeting\\nmade-up text${CR}LOCATION:Room 1${CR}$CONFERENCE_URL${CR}" +
        "CATEGORIES:Work,Made-up${CR}X-MADE-UP-CLIENT:kept${CR}END:VEVENT${CR}END:VCALENDAR"

    @Test
    fun `a video meeting and CREATED are carried over, each in its own part, and nothing the upload writes`() {
        val lines = EventCarryOver.ofParts(listOf(2 to webSigned, 3 to webEncrypted))
        assertEquals("$CONFERENCE_ID$CR", lines.signed)
        assertEquals(
            "CREATED:20261201T095900Z$CR$CONFERENCE_URL${CR}CATEGORIES:Work,Made-up${CR}X-MADE-UP-CLIENT:kept$CR",
            lines.encrypted
        )
        for (written in listOf("UID", "DTSTAMP", "DTSTART", "DTEND", "ORGANIZER", "SEQUENCE", "SUMMARY", "DESCRIPTION", "LOCATION")) {
            assertFalse(written, (lines.signed + lines.encrypted).lines().any { it.startsWith(written) })
        }
        assertEquals(
            listOf("X-PM-CONFERENCE-ID", "CREATED", "X-PM-CONFERENCE-URL", "CATEGORIES", "X-MADE-UP-CLIENT"),
            EventCarryOver.names(lines)
        )
    }

    @Test
    fun `Proton's Android calendar keeps CREATED and LAST-MODIFIED in the signed part, and they stay there`() {
        // ICalUtilsImpl.splitICalendarIntoParts puts both into its sharedPart (the signed one).
        val androidSigned = "BEGIN:VCALENDAR${CR}BEGIN:VEVENT${CR}UID:$UID${CR}CREATED:20261201T095900Z${CR}" +
            "LAST-MODIFIED:20261202T080000Z${CR}DTSTAMP:20261202T080000Z${CR}DTSTART:20261210T080000Z${CR}SEQUENCE:1${CR}" +
            "$CONFERENCE_ID${CR}END:VEVENT${CR}END:VCALENDAR"
        val lines = EventCarryOver.ofParts(listOf(2 to androidSigned))
        assertEquals("CREATED:20261201T095900Z${CR}LAST-MODIFIED:20261202T080000Z$CR$CONFERENCE_ID$CR", lines.signed)
        assertEquals("", lines.encrypted)
    }

    @Test
    fun `what belongs to another part, an API field or a component inside the event is never carried`() {
        val text = "BEGIN:VEVENT${CR}UID:$UID${CR}DURATION:PT1H${CR}RECURRENCE-ID:20261210T080000Z${CR}RRULE:FREQ=WEEKLY${CR}" +
            "EXDATE:20261217T080000Z${CR}STATUS:CONFIRMED${CR}TRANSP:OPAQUE${CR}COMMENT:calendar part${CR}COLOR:#112233${CR}" +
            "ATTENDEE;X-PM-TOKEN=abc:mailto:guest@example.test${CR}X-WR-CALNAME:Made-up${CR}" +
            "BEGIN:VALARM${CR}ACTION:DISPLAY${CR}TRIGGER:-PT15M${CR}X-INSIDE-ALARM:no${CR}END:VALARM${CR}" +
            "URL:https://example.test/made-up${CR}END:VEVENT"
        assertEquals("URL:https://example.test/made-up$CR", EventCarryOver.lines(text))
        // Names are not case-sensitive (RFC 5545 3.1), the component markers neither.
        val lower = "begin:vevent${CR}uid:$UID${CR}begin:valarm${CR}x-inside-alarm:no${CR}end:valarm${CR}" +
            "x-pm-conference-id;x-pm-provider=1:123${CR}summary:no${CR}end:vevent"
        assertEquals("x-pm-conference-id;x-pm-provider=1:123$CR", EventCarryOver.lines(lower))
    }

    @Test
    fun `a stray line of an old description written with raw line breaks is never taken for a property`() {
        // Versions before the escaping fix wrote line breaks raw; a line such as "NOTE: ..." then looks like a property.
        val text = "BEGIN:VEVENT${CR}UID:$UID${CR}DESCRIPTION:first line${CR}NOTE: second line${CR}Flight: LH 123${CR}" +
            "just text${CR}X-PM-CONFERENCE-URL:https://meet.example.test/x${CR}END:VEVENT"
        assertEquals("X-PM-CONFERENCE-URL:https://meet.example.test/x$CR", EventCarryOver.lines(text))
    }

    @Test
    fun `folded lines are read whole and written folded again, and a round trip changes nothing`() {
        val longUrl = "X-PM-CONFERENCE-URL;X-PM-PASSWORD=made-up-pass:https://meet.example.test/join/" + "a".repeat(120)
        val folded = ICalUtils.foldLine(longUrl)
        assertTrue(folded.contains("\r\n "))
        val text = "BEGIN:VEVENT${CR}UID:$UID${CR}$folded${CR}END:VEVENT"
        val lines = EventCarryOver.lines(text)
        assertEquals("$longUrl$CR", lines)
        val rendered = EventCarryOver.render(lines)
        assertEquals("$folded$CR", rendered)
        for (physical in rendered.split("\r\n").filter { it.isNotEmpty() }) {
            assertTrue(physical, physical.toByteArray(Charsets.UTF_8).size <= 75)
        }
        // Read back from the part it went into, it is the same line again.
        assertEquals(lines, EventCarryOver.lines(rendered))
    }

    @Test
    fun `an update's parts hold the carried lines, and Proton then holds exactly them again`() {
        val carried = EventCarryOver.ofParts(listOf(2 to webSigned, 3 to webEncrypted))
        val signed = ICalUtils.sharedStructuralPart(
            prodIdLine = "PRODID:-//BEO//Sync for Proton test//EN$CR", uid = UID, dtStamp = "20261205T100000Z",
            recurrenceIdLine = "", timeBlock = "DTSTART:20261210T080000Z${CR}DTEND:20261210T090000Z$CR", rruleLine = "",
            exdateLine = "", organizerLine = "ORGANIZER;CN=Organiser:mailto:organiser@example.test$CR", sequence = 1,
            extraLines = EventCarryOver.render(carried.signed)
        )
        // SEQUENCE stays last.
        assertTrue(signed, signed.contains("$CONFERENCE_ID${CR}SEQUENCE:1${CR}END:VEVENT"))
        val encrypted = ICalUtils.sharedEncryptedPart(
            "PRODID:-//BEO//Sync for Proton test//EN$CR", UID, "20261205T100000Z", null, "Made-up meeting, moved",
            "Join the meeting", "Room 2", EventCarryOver.render(carried.encrypted)
        )
        assertEquals(1, Regex("CREATED:").findAll(encrypted).count())
        assertTrue(encrypted, encrypted.contains("LOCATION:Room 2$CR"))
        // What the next download reads off these parts is what this update carried, so the cache stays true.
        assertEquals(carried, EventCarryOver.ofParts(listOf(2 to signed, 3 to encrypted)))
    }

    @Test
    fun `nothing extra is written when nothing is carried, so an event without such properties goes up as before`() {
        val before = ICalUtils.sharedEncryptedPart("PRODID:x$CR", UID, "20261205T100000Z", null, "T", "", "")
        assertEquals(before, ICalUtils.sharedEncryptedPart("PRODID:x$CR", UID, "20261205T100000Z", null, "T", "", "", EventCarryOver.render(null)))
        assertEquals(before, ICalUtils.sharedEncryptedPart("PRODID:x$CR", UID, "20261205T100000Z", null, "T", "", "", EventCarryOver.render("")))
    }

    @Test
    fun `a download records its parts' lines, and a read-only calendar's rebuilt event as known to carry none`() {
        // Every shared part that came: the lines, in whichever calendar.
        val parts = listOf(2 to webSigned, 3 to webEncrypted)
        assertEquals(EventCarryOver.ofParts(parts), EventCarryOver.ofDownload(parts, readOnlyCalendar = false))
        assertEquals(EventCarryOver.ofParts(parts), EventCarryOver.ofDownload(parts, readOnlyCalendar = true))
        // A subscribed calendar's event rebuilt from its clear parts (no shared part kept): nothing to carry, as nothing is
        // ever uploaded there, and known, so the re-time pass does not take it for a row a version before 2.2.10 wrote and
        // download it at every run (2.2.10, review finding CTS-2).
        assertEquals(EventCarryOver.NONE, EventCarryOver.ofDownload(emptyList(), readOnlyCalendar = true))
        // A calendar the phone writes to: not known, so the next update reads the event from Proton first, as before.
        assertNull(EventCarryOver.ofDownload(emptyList(), readOnlyCalendar = false))
    }

    @Test
    fun `a new occurrence takes its series' meeting, but not the series' CREATED or LAST-MODIFIED`() {
        val series = EventCarryOver.Lines(
            signed = "LAST-MODIFIED:20261202T080000Z$CR$CONFERENCE_ID$CR",
            encrypted = "CREATED:20261201T095900Z$CR$CONFERENCE_URL$CR"
        )
        val occurrence = EventCarryOver.forOccurrence(series)
        assertEquals("$CONFERENCE_ID$CR", occurrence.signed)
        assertEquals("$CONFERENCE_URL$CR", occurrence.encrypted)
        // After the create Proton holds the create's own CREATED and the taken lines; a new event only its CREATED.
        assertEquals(
            EventCarryOver.Lines("$CONFERENCE_ID$CR", "CREATED:20261205T100000Z$CR$CONFERENCE_URL$CR"),
            EventCarryOver.afterCreate("20261205T100000Z", occurrence)
        )
        assertEquals(EventCarryOver.Lines("", "CREATED:20261205T100000Z$CR"), EventCarryOver.afterCreate("20261205T100000Z", null))
    }

    @Test
    fun `an invitation carries the meeting as web's does, never in a cancellation, and the sender's own CREATED`() {
        val lines = EventCarryOver.ofParts(listOf(2 to webSigned, 3 to webEncrypted))
        val extra = EventCarryOver.forInvitation(lines)
        assertFalse(extra, extra.contains("CREATED:"))
        assertEquals("", EventCarryOver.forInvitation(null))
        val event = CalendarInviteSender.EventInfo(
            uid = UID, summary = "Made-up meeting", description = null, location = null,
            dtStart = 1_790_236_800_000L, dtEnd = 1_790_240_400_000L, timezone = "UTC", allDay = false,
            organizer = "organiser@example.test",
            attendees = listOf(CalendarInviteSender.AttendeeInfo("guest@example.test", "Made-up Guest", "tok")),
            sharedEventId = null, sessionKey = null, sequence = 1, extraLines = extra
        )
        val request = CalendarInviteSender.buildIcs(event, "REQUEST").replace("\r\n ", "")
        val requestLines = request.split("\r\n")
        for (line in listOf(CONFERENCE_ID, CONFERENCE_URL, "CATEGORIES:Work,Made-up", "X-MADE-UP-CLIENT:kept")) {
            assertEquals(line, 1, requestLines.count { it == line })
        }
        assertTrue(request, request.indexOf(CONFERENCE_URL) < request.indexOf("END:VEVENT"))
        val cancel = CalendarInviteSender.buildIcs(event, "CANCEL").replace("\r\n ", "")
        assertFalse(cancel, cancel.contains("X-PM-CONFERENCE") || cancel.contains("X-MADE-UP-CLIENT"))
        // Without lines the invitation is the one it was before 2.2.10.
        assertEquals(
            CalendarInviteSender.buildIcs(event.copy(extraLines = ""), "REQUEST").lines().filterNot { it.startsWith("DTSTAMP") },
            CalendarInviteSender.buildIcs(event.copy(extraLines = EventCarryOver.forInvitation(EventCarryOver.NONE)), "REQUEST")
                .lines().filterNot { it.startsWith("DTSTAMP") }
        )
        // Wired: the update's invitations carry what it carried over, an occurrence's what it took from its series.
        val finish = squash(code(body("private fun finishUpdateSuccess(")))
        assertTrue(finish, finish.contains("existingSharedKeyPacket, EventCarryOver.forInvitation(carryOver) )"))
        assertTrue(squash(code(body("private fun sendUpdateInviteEmails("))).contains(
            "val eventInfo = updateInviteEvent( account, row, parts, organizerInfo, attendees, newSequence, plan, sharedKeyPacket, extraLines ).copy("
        ))
        val inviteEvent = squash(code(adapter.substringAfter("private fun updateInviteEvent(").substringBefore("\n    )\n")))
        assertTrue(inviteEvent, inviteEvent.contains("dtEndText = parts.endText, extraLines = extraLines"))
        assertTrue(squash(code(body("private suspend fun uploadCreateEvent("))).contains(
            "extraLines = EventCarryOver.forInvitation(occurrenceParent.carryOver)"
        ))
        assertTrue(squash(code(body("private fun sendCreateInvites("))).contains("extraLines = event.extraLines, eventId = createdProtonEventId,"))
    }

    @Test
    fun `a mapping knows its lines only when both parts were recorded`() {
        val mapping = CalendarEventSyncEntity(accountName = "made-up", protonCalendarId = "cal", protonEventId = "ev")
        assertNull(EventCarryOver.of(mapping))
        assertNull(EventCarryOver.of(mapping.copy(cachedSignedExtras = "")))
        assertEquals(EventCarryOver.NONE, EventCarryOver.of(mapping.copy(cachedSignedExtras = "", cachedEncryptedExtras = "")))
        assertTrue(EventCarryOver.NONE.isEmpty)
    }

    @Test
    fun `the names are logged, never the values`() {
        val lines = EventCarryOver.ofParts(listOf(2 to webSigned, 3 to webEncrypted))
        for (name in EventCarryOver.names(lines)) {
            assertFalse(name, name.contains("made-up-pass") || name.contains("https") || name.contains(":"))
        }
        val update = squash(code(body("private fun buildUpdateSyncOp(")))
        assertTrue(update, update.contains("EventCarryOver.names(carryOver).joinToString(\", \")"))
        assertFalse(update, Regex("SyncLog\\.[a-z]\\([^)]*carryOver\\.(signed|encrypted)").containsMatchIn(update))
    }

    // ---- Where it is wired ---------------------------------------------------------------------------------------------

    @Test
    fun `the update sends the carried lines in both parts and records what it sent`() {
        val update = squash(code(body("private fun buildUpdateSyncOp(")))
        assertTrue(update, update.contains("sequence = newSequence, extraLines = EventCarryOver.render(carryOver?.signed) )"))
        assertTrue(update, update.contains(
            "ICalUtils.sharedEncryptedPart( prodId, updateUid, nowStamp, null, title, description, location, EventCarryOver.render(carryOver?.encrypted) )"
        ))
        val caller = squash(code(body("private suspend fun uploadUpdateEvent(")))
        // The update op, the mapping it leaves, and its invitations (finishUpdateSuccess).
        assertEquals(caller, 3, Regex(Regex.escape("carryOver = baseline.carryOver")).findAll(caller).count())
        val mapping = squash(code(body("private fun buildUpdatedMapping(")))
        assertTrue(mapping, mapping.contains(
            "cachedSignedExtras = carryOver?.signed.orEmpty(), cachedEncryptedExtras = carryOver?.encrypted.orEmpty()"
        ))
    }

    @Test
    fun `the update reads the event from Proton once while its lines are not known, then from the cache`() {
        val baseline = squash(code(body("private suspend fun resolveUpdateBaseline(")))
        assertTrue(baseline, baseline.contains(
            "organizerLineKnown = existingMapping.cachedOrganizerLine != null, carryOverKnown = EventCarryOver.of(existingMapping) != null,"
        ))
        assertFalse(UpdateCache.usable(1, sharedKeyPacketKnown = true, organizerLineKnown = true, carryOverKnown = false, keepMine = false, recurrenceIdKnown = true, current = true))
        assertTrue(baseline, baseline.contains(
            "carryOver = if (canUseCache) EventCarryOver.of(existingMapping) " +
                "else existingEvent?.takeIf { isOrganizerOnServer == 1 }?.let { serverCarryOver(account, it) }"
        ))
        val server = squash(code(body("private fun serverCarryOver(")))
        assertTrue(server, server.contains("calendarDecryptor.decryptSharedParts(account.name, event)"))
        assertTrue(server, server.contains("return EventCarryOver.ofParts(parts)"))
        assertFalse(adapter.contains("suspend fun serverCarryOver("))
    }

    @Test
    fun `the download and the create record the lines, and a new occurrence takes its series'`() {
        val decrypt = squash(code(body("private fun decryptAndParseVEvent(")))
        // With the readout beside it since B-036 (2.2.10, ClearedFields): what the copy proves gone on Proton.
        assertTrue(decrypt, decrypt.contains("calendarDecryptor.decryptEvent( account.name, event, calKeys, calPassphrases, sharedParts, readout )"))
        // Through ofDownload since 2.2.10's CTS-2: the same lines, and known (none) for a read-only calendar's rebuilt event.
        assertTrue(decrypt, decrypt.contains("carryOver = EventCarryOver.ofDownload(sharedParts, isExternalCalendar),"))
        val fetched = squash(code(body("private fun buildFetchedMapping(")))
        assertTrue(fetched, fetched.contains(
            "cachedSignedExtras = downloaded.carryOver?.signed, cachedEncryptedExtras = downloaded.carryOver?.encrypted"
        ))
        val created = squash(code(body("private fun buildCreatedMapping(")))
        assertTrue(created, created.contains("cachedSignedExtras = carryOver.signed, cachedEncryptedExtras = carryOver.encrypted"))
        val create = squash(code(body("private suspend fun uploadCreateEvent(")))
        assertTrue(create, create.contains("val occurrenceParent = occurrenceParentOf(account, protonCalendarId, androidEventId, originalId)"))
        assertTrue(create, create.contains("inherited = occurrenceParent.carryOver"))
        assertTrue(create, create.contains("carryOver = EventCarryOver.afterCreate(parts.nowStamp, occurrenceParent.carryOver)"))
        val payload = squash(code(body("private fun buildCreatePayload(")))
        assertTrue(payload, payload.contains("sequence = createSequence, extraLines = EventCarryOver.render(inherited?.signed) )"))
        assertTrue(payload, payload.contains("EventCarryOver.render(inherited?.encrypted)"))
        val parent = squash(code(body("private suspend fun occurrenceParentOf(")))
        assertTrue(parent, parent.contains("return OccurrenceParent(parentSeq, parentLines?.let { EventCarryOver.forOccurrence(it) })"))
        val decryptor = squash(code(File("src/main/java/me/proton/sync/crypto/CalendarDecryptor.kt").readText()))
        assertTrue(decryptor, decryptor.contains("if (data != null) sharedParts?.add(part.type to data)"))
    }

    @Test
    fun `the database keeps both parts' lines from version 15 on, null on older rows`() {
        val db = File("src/main/java/me/proton/sync/db/SyncDatabase.kt").readText()
        // Version 15 or later (16 since the second 2.2.10 round), with the 14 to 15 step that adds the columns.
        val version = Regex("version = (\\d+),").find(db)!!.groupValues[1].toInt()
        assertTrue("$version", version >= 15)
        assertTrue(db.contains("val MIGRATION_14_15 = object : Migration(14, 15)"))
        assertTrue(db.contains("ALTER TABLE calendar_event_sync ADD COLUMN cached_signed_extras TEXT"))
        assertTrue(db.contains("ALTER TABLE calendar_event_sync ADD COLUMN cached_encrypted_extras TEXT"))
        assertTrue(File("src/main/java/me/proton/sync/di/AppModule.kt").readText().contains("SyncDatabase.MIGRATION_14_15"))
        val entity = File("src/main/java/me/proton/sync/db/entities/CalendarEventSyncEntity.kt").readText()
        assertTrue(entity.contains("@ColumnInfo(name = \"cached_signed_extras\") val cachedSignedExtras: String? = null"))
        assertTrue(entity.contains("@ColumnInfo(name = \"cached_encrypted_extras\") val cachedEncryptedExtras: String? = null"))
    }
}
