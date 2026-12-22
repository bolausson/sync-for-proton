package me.proton.sync

import me.proton.sync.api.models.AttendeeComment
import me.proton.sync.api.models.CalendarEventSyncData
import me.proton.sync.api.models.CalendarInfo
import me.proton.sync.api.models.CalendarListResponse
import me.proton.sync.api.models.CalendarMember
import me.proton.sync.api.models.ContactCard
import me.proton.sync.api.models.ContactDetail
import me.proton.sync.api.models.ContactDetailResponse
import me.proton.sync.api.models.ContactEmail
import me.proton.sync.api.models.ContactLabelsResponse
import me.proton.sync.api.models.ContactListResponse
import me.proton.sync.api.models.ContactMeta
import me.proton.sync.api.models.CreateLabelRequest
import me.proton.sync.api.models.EventAttendee
import me.proton.sync.api.models.EventPart
import me.proton.sync.api.models.ProtonAttendeeKeyPacket
import me.proton.sync.api.models.ProtonContactLabel
import me.proton.sync.api.models.RegisteredKey
import me.proton.sync.api.models.SrpAuthRequest
import me.proton.sync.api.models.UpdateLabelRequest
import me.proton.sync.backup.BackupPayload
import me.proton.sync.backup.CalendarBackupBuilder
import me.proton.sync.backup.ContactsBackupBuilder
import me.proton.sync.backup.ImportManager
import me.proton.sync.calendar.CalendarInviteSender
import me.proton.sync.calendar.CalendarPickRules
import me.proton.sync.calendar.CalendarRowLabel
import me.proton.sync.calendar.DefaultCalendarChoices
import me.proton.sync.calendar.DefaultCalendarService
import me.proton.sync.calendar.DirtyRow
import me.proton.sync.calendar.EventCarryOver
import me.proton.sync.calendar.FullResyncCalendar
import me.proton.sync.calendar.InviteRecipients
import me.proton.sync.calendar.LocalGuest
import me.proton.sync.calendar.NewEventHoldRules
import me.proton.sync.calendar.NewEventHolds
import me.proton.sync.calendar.OrganizerLines
import me.proton.sync.calendar.PendingCancellation
import me.proton.sync.calendar.PendingRecipient
import me.proton.sync.calendar.PrimaryCalendarMemory
import me.proton.sync.calendar.PrimaryCalendarPicks
import me.proton.sync.calendar.ResyncFingerprint
import me.proton.sync.contacts.ContactGroupLinks
import me.proton.sync.contacts.ContactNameRepair
import me.proton.sync.contacts.filter.Condition
import me.proton.sync.contacts.filter.ContactFilterPreview
import me.proton.sync.contacts.filter.ContactFilterServerPreview
import me.proton.sync.contacts.filter.FilterRule
import me.proton.sync.contacts.filter.RuleAction
import me.proton.sync.contacts.filter.RuleDirection
import me.proton.sync.contacts.filter.RuleField
import me.proton.sync.contacts.filter.RuleOp
import me.proton.sync.db.entities.CalendarEventSyncEntity
import me.proton.sync.db.entities.CalendarSyncEntity
import me.proton.sync.db.entities.ContactSyncEntity
import me.proton.sync.settings.DefaultCalendarPicker
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * No model prints the personal data it holds (2.2.10, B-117), as no object prints a credential (SecretFieldsTest). A
 * data class's generated toString printed contacts' cleartext vCards, guests' and members' addresses, events' titles and
 * the names users gave calendars and groups, so one of them in a log line, an exception's message or a crash report gave
 * them away; LogRedaction masks addresses in a line, but nothing else, and nothing in an exception or a crash report.
 * Every personal value below is a made-up marker containing "PERSONAL"; the addresses are at example.test.
 */
class PersonalFieldsTest {

    private fun assertNothingPersonal(value: Any) {
        val text = value.toString()
        assertFalse(text, text.contains("PERSONAL"))
    }

    private fun assertShows(value: Any, vararg parts: String) {
        val text = value.toString()
        for (part in parts) assertTrue("$part in $text", text.contains(part))
    }

    /** Equality and hashing are the data class's own: only the text changed, and a personal value still tells two apart. */
    private fun <T : Any> assertDataClassEquality(value: T, copy: T, other: T) {
        assertEquals(value, copy)
        assertEquals(value.hashCode(), copy.hashCode())
        assertNotEquals(value, other)
        assertEquals(value.toString(), copy.toString())
    }

    @Test
    fun `the contact models show ids, sizes and times, never the person`() {
        val card = ContactCard(ContactCard.TYPE_SIGNED, "BEGIN:VCARD\r\nFN:Name PERSONAL\r\nEND:VCARD", "-----SIGNATURE-----")
        assertEquals("ContactCard(type=2, data=<redacted>, signature=<redacted>)", card.toString())
        assertEquals("ContactCard(type=0, data=, signature=null)", ContactCard(0, "", null).toString())
        val email = ContactEmail("ce-1", "Name PERSONAL", "friend-PERSONAL@example.test", listOf("home"), "c-1", listOf("l-1"))
        assertEquals(
            "ContactEmail(id=ce-1, name=<redacted>, email=<redacted>, type=[home], contactId=c-1, labelIds=[l-1])",
            email.toString(),
        )
        val meta = ContactMeta("c-1", "Name PERSONAL", "urn:uuid:1", 120, 10L, 20L, listOf("l-1"))
        assertEquals(
            "ContactMeta(id=c-1, name=<redacted>, uid=urn:uuid:1, size=120, createTime=10, modifyTime=20, labelIds=[l-1])",
            meta.toString(),
        )
        val detail = ContactDetail("c-1", "Name PERSONAL", "urn:uuid:1", 120, 10L, 20L, listOf(card), listOf(email))
        assertNothingPersonal(detail)
        assertShows(detail, "id=c-1", "uid=urn:uuid:1", "ContactCard(type=2", "ContactEmail(id=ce-1")
        assertNothingPersonal(ContactDetailResponse(1000, detail))
        assertNothingPersonal(ContactListResponse(1000, listOf(meta), 1))
        val label = ProtonContactLabel("l-1", "Group PERSONAL", "#7272a7", "Group PERSONAL", 2)
        assertEquals("ProtonContactLabel(id=l-1, name=<redacted>, color=#7272a7, path=<redacted>, type=2)", label.toString())
        assertNothingPersonal(ContactLabelsResponse(1000, listOf(label)))
        assertEquals("CreateLabelRequest(name=<redacted>, color=#7272a7, type=2)", CreateLabelRequest("Group PERSONAL", "#7272a7").toString())
        assertEquals("UpdateLabelRequest(name=<redacted>, color=#7272a7)", UpdateLabelRequest("Group PERSONAL", "#7272a7").toString())
        assertDataClassEquality(meta, meta.copy(), meta.copy(name = "Other PERSONAL"))
        assertDataClassEquality(card, card.copy(), card.copy(data = "BEGIN:VCARD\r\nFN:Other PERSONAL\r\nEND:VCARD"))
    }

    @Test
    fun `the calendar models show ids and flags, never names, addresses, parts or notes`() {
        val member = CalendarMember(
            id = "m-1", email = "member-PERSONAL@example.test", permissions = 127, addressId = "a-1", calendarId = "cal-1",
            color = "#8080FF", display = 1, flags = 1, priority = 2, name = "Calendar PERSONAL",
        )
        assertEquals(
            "CalendarMember(id=m-1, email=<redacted>, permissions=127, addressId=a-1, calendarId=cal-1, color=#8080FF, " +
                "display=1, flags=1, priority=2, name=<redacted>)",
            member.toString(),
        )
        val calendar = CalendarInfo("cal-1", "Calendar PERSONAL", "Notes PERSONAL", "#8080FF", 1, 0, 1, listOf(member))
        assertNothingPersonal(calendar)
        assertShows(calendar, "id=cal-1", "name=<redacted>", "description=<redacted>", "CalendarMember(id=m-1")
        assertTrue(CalendarInfo("cal-2", null, null, null, 1, 0, 1, null).toString().contains("name=null, description=null"))
        assertNothingPersonal(CalendarListResponse(1000, listOf(calendar)))
        val part = EventPart(2, "BEGIN:VCALENDAR\r\nORGANIZER;CN=Name PERSONAL:mailto:org-PERSONAL@example.test\r\n", "sig", "m-1", "org-PERSONAL@example.test")
        assertEquals("EventPart(type=2, data=<redacted>, signature=<redacted>, memberId=m-1, author=<redacted>)", part.toString())
        val comment = AttendeeComment("See you PERSONAL", 0)
        assertEquals("AttendeeComment(message=<redacted>, type=0)", comment.toString())
        assertNothingPersonal(EventAttendee("at-1", "token-1", 3, null, comment))
        val packet = ProtonAttendeeKeyPacket("guest-PERSONAL@example.test", "packet-1")
        assertEquals("ProtonAttendeeKeyPacket(email=<redacted>, addressKeyPacket=packet-1)", packet.toString())
        val body = CalendarEventSyncData(
            sharedEventContent = listOf(part), addedProtonAttendees = listOf(packet),
            removedAttendeeAddresses = listOf("gone-PERSONAL@example.test", "left-PERSONAL@example.test"),
        )
        assertNothingPersonal(body)
        assertShows(body, "removedAttendeeAddresses=2", "EventPart(type=2")
        assertTrue(CalendarEventSyncData().toString().contains("removedAttendeeAddresses=null"))
        assertDataClassEquality(part, part.copy(), part.copy(author = "other-PERSONAL@example.test"))
    }

    @Test
    fun `the sign-in models hide the name a user gave a security key and the sign-in name`() {
        assertEquals("RegisteredKey(name=<redacted>, attestationFormat=packed)", RegisteredKey("Key PERSONAL", "packed").toString())
        val request = SrpAuthRequest("user-PERSONAL@example.test", "ephemeral", "proof", "srp-session-1")
        assertEquals(
            "SrpAuthRequest(username=<redacted>, clientEphemeral=<redacted>, clientProof=<redacted>, srpSession=srp-session-1)",
            request.toString(),
        )
    }

    @Test
    fun `the mappings keep the account and the ids, never names, organisers or carried-over lines`() {
        // The guests' fingerprint is a hash of their addresses alone: hashing a candidate address finds a guest (F3).
        val guests = me.proton.sync.calendar.GuestBaseline.of(listOf("guest-PERSONAL@example.test"), emptySet())
        val event = CalendarEventSyncEntity(
            accountName = "me@example.test", protonCalendarId = "cal-1", protonEventId = "ev-1", androidEventId = 7L,
            cachedOrganizerLine = "ORGANIZER;CN=Name PERSONAL:mailto:org-PERSONAL@example.test",
            cachedSignedExtras = "X-PM-CONFERENCE-ID:PERSONAL\r\n", cachedEncryptedExtras = "X-PM-CONFERENCE-URL:PERSONAL\r\n",
            sharedFingerprint = "shared-1", guestFingerprint = guests,
        )
        assertNothingPersonal(event)
        assertShows(
            event, "accountName=me@example.test", "protonEventId=ev-1", "androidEventId=7", "cachedOrganizerLine=<redacted>",
            "cachedSignedExtras=<redacted>", "cachedEncryptedExtras=<redacted>", "sharedFingerprint=shared-1",
            "guestFingerprint=<redacted>",
        )
        assertFalse(event.toString(), event.toString().contains(guests))
        assertTrue(event.copy(guestFingerprint = null).toString().contains("guestFingerprint=null"))
        val contact = ContactSyncEntity(
            accountName = "me@example.test", protonContactId = "c-1", serverFn = "Name PERSONAL", serverGiven = "Given PERSONAL",
            serverFamily = "Family PERSONAL", serverLabels = "l-1", sentCards = "digest PERSONAL",
        )
        assertNothingPersonal(contact)
        assertShows(contact, "protonContactId=c-1", "serverFn=<redacted>", "serverLabels=l-1", "sentCards=<redacted>")
        assertTrue(contact.copy(sentCards = null).toString().contains("sentCards=null"))
        val calendar = CalendarSyncEntity("me@example.test", "cal-1", 4L, "Calendar PERSONAL", -1, "model-1")
        assertEquals(
            "CalendarSyncEntity(accountName=me@example.test, protonCalendarId=cal-1, androidCalendarId=4, " +
                "displayName=<redacted>, color=-1, lastModelEventId=model-1)",
            calendar.toString(),
        )
        assertDataClassEquality(event, event.copy(), event.copy(cachedOrganizerLine = "ORGANIZER:mailto:other-PERSONAL@example.test"))
        assertDataClassEquality(contact, contact.copy(), contact.copy(serverFn = "Other PERSONAL"))
    }

    @Test
    fun `invitations, cancellations and guests show counts, never addresses, names or titles`() {
        val attendee = CalendarInviteSender.AttendeeInfo("guest-PERSONAL@example.test", "Guest PERSONAL", "token-1")
        assertEquals(
            "AttendeeInfo(email=<redacted>, name=<redacted>, token=token-1, partstat=NEEDS-ACTION, role=REQ-PARTICIPANT)",
            attendee.toString(),
        )
        assertEquals(
            "SendResult(sent=2, failed=1)",
            CalendarInviteSender.SendResult(setOf("a-PERSONAL@example.test", "b-PERSONAL@example.test"), setOf("c-PERSONAL@example.test")).toString(),
        )
        val recipient = PendingRecipient("guest-PERSONAL@example.test", "Guest PERSONAL")
        assertEquals("PendingRecipient(email=<redacted>, name=<redacted>)", recipient.toString())
        val cancellation = PendingCancellation(
            uid = "uid-1", recurrenceIdLine = null, rruleLine = "RRULE:FREQ=DAILY", summary = "Title PERSONAL",
            location = "Place PERSONAL", dtStart = 0L, dtEnd = 3_600_000L, timezone = "Europe/Berlin", allDay = false,
            sequence = 2, organizer = "org-PERSONAL@example.test", organizerName = "Name PERSONAL", recipients = listOf(recipient),
            wholeEvent = true, createdAt = 1L, attempts = 0, nextAttemptAt = 2L, sharedEventId = "shared-1",
        )
        assertNothingPersonal(cancellation)
        assertShows(cancellation, "uid=uid-1", "sequence=2", "summary=<redacted>", "sharedEventId=shared-1", "PendingRecipient(email=<redacted>")
        val recipients = InviteRecipients(
            invitees = setOf("new-PERSONAL@example.test"), updatees = setOf("a-PERSONAL@example.test", "b-PERSONAL@example.test"),
            removed = emptySet(), alreadyReached = setOf("c-PERSONAL@example.test"),
        )
        assertEquals("InviteRecipients(invitees=1, updatees=2, removed=0, alreadyReached=1)", recipients.toString())
        assertEquals(
            "LocalGuest(email=<redacted>, androidStatus=1, own=false, tokens=[t-1])",
            LocalGuest("guest-PERSONAL@example.test", 1, false, listOf("t-1")).toString(),
        )
        assertEquals(
            "Guest(email=<redacted>, type=1, relationship=2)",
            ResyncFingerprint.Guest("guest-PERSONAL@example.test", 1, 2).toString(),
        )
        assertEquals(
            "Decision(line=<redacted>, organizer=<redacted>)",
            OrganizerLines.Decision("ORGANIZER;CN=Name PERSONAL:mailto:org-PERSONAL@example.test", "org-PERSONAL@example.test").toString(),
        )
        assertEquals(
            "Lines(signed=<redacted>, encrypted=)",
            EventCarryOver.Lines("X-PM-CONFERENCE-ID:PERSONAL\r\n", "").toString(),
        )
        assertDataClassEquality(recipients, recipients.copy(), recipients.copy(removed = setOf("gone-PERSONAL@example.test")))
    }

    @Test
    fun `held events, rows and calendar picks never show titles, calendar names, owners or writer apps`() {
        val entry = NewEventHoldRules.Entry(NewEventHoldRules.State.WAITING, 7L, 4L, 100L, "com.example.PERSONAL", "uid-1")
        assertEquals("Entry(state=WAITING, eventId=7, calendarId=4, heldAtMillis=100, writer=<redacted>, uid=uid-1)", entry.toString())
        assertEquals("Hold(writer=<redacted>)", NewEventHoldRules.Verdict.Hold("com.example.PERSONAL").toString())
        assertEquals("Hold(writer=null)", NewEventHoldRules.Verdict.Hold(null).toString())
        assertNothingPersonal(NewEventHoldRules.Row(7L, 4L, false, null, null, null, "uid-1", "com.example.PERSONAL", true))
        assertEquals("MoveRow(id=7, organizer=<redacted>)", NewEventHoldRules.MoveRow(7L, "org-PERSONAL@example.test").toString())
        val target = NewEventHolds.MoveTarget(5L, "Calendar PERSONAL", "owner-PERSONAL@example.test")
        assertEquals("MoveTarget(calendarId=5, name=<redacted>, ownerAccount=<redacted>)", target.toString())
        val prompt = NewEventHolds.Prompt(entry, "Title PERSONAL", "Calendar PERSONAL", 0L, 1L, false, true, target)
        assertNothingPersonal(prompt)
        assertShows(prompt, "Entry(state=WAITING, eventId=7", "title=<redacted>", "calendarName=<redacted>", "canPublish=true")
        assertNothingPersonal(NewEventHolds.CalendarRow(4L, "Calendar PERSONAL", 700, "owner-PERSONAL@example.test"))
        assertNothingPersonal(DirtyRow(7L, 4L, 0, mutators = "com.example.PERSONAL", uid = "uid-1"))
        assertNothingPersonal(FullResyncCalendar.Candidate(7L, true, "com.example.PERSONAL", listOf("Title PERSONAL", null, "Place PERSONAL")))
        assertShows(FullResyncCalendar.Candidate(7L, true, null, listOf("Title PERSONAL", null)), "mutators=null", "shared=2")
        assertEquals(
            "RowState(id=7, stamp=r1:abc, shared=13, deleted=false)",
            ResyncFingerprint.RowState(7L, "r1:abc", List(13) { "Title PERSONAL" }, false).toString(),
        )
        assertNothingPersonal(FullResyncRules.DownloadedRow(7L, false, true, "com.example.PERSONAL", true, "aa", "bb"))
        assertEquals(
            "Record(direction=remote_to_local, id=r1, createdAt=1, readyAt=null, expiresAt=2, groups=2)",
            FullResyncRecord.Record("remote_to_local", "r1", 1L, null, 2L, setOf("10:1a2b3c4d", "11:d")).toString(),
        )
        val row = CalendarPickRules.Row(
            3L, "me@example.test", "com.example", "Calendar PERSONAL", 700, true, CalendarPickRules.Stored.ONE, 1,
            "owner-PERSONAL@example.test",
        )
        assertNothingPersonal(row)
        assertShows(row, "accountName=me@example.test", "displayName=<redacted>", "ownerAccount=<redacted>", "storedPrimary=ONE")
        assertNothingPersonal(CalendarRowLabel.Label("Calendar PERSONAL", "#8080FF", false, false, false))
        assertEquals(
            "Choice(protonCalendarId=cal-1, name=<redacted>, androidCalId=4)",
            DefaultCalendarChoices.Choice("cal-1", "Calendar PERSONAL", 4L).toString(),
        )
        assertEquals(
            "Last(protonCalendarId=cal-1, androidCalId=4, reason=PICKED_HERE, name=<redacted>)",
            PrimaryCalendarMemory.Last("cal-1", 4L, "PICKED_HERE", "Calendar PERSONAL").toString(),
        )
        assertNothingPersonal(PrimaryCalendarPicks.Pick(1L, "cal-1", "Calendar PERSONAL", "PICKED_HERE"))
        assertEquals(
            "Debug(mode=PICK, namePart=<redacted>, fixture=NONE)",
            DefaultCalendarPicker.Debug(DefaultCalendarPicker.Debug.Mode.PICK, "Calendar PERSONAL", DefaultCalendarService.Fixture.NONE).toString(),
        )
        assertDataClassEquality(entry, entry.copy(), entry.copy(writer = "com.example.other"))
    }

    @Test
    fun `contact groups, name repairs, filter rules and previews never show names or typed values`() {
        val label = ContactGroupLinks.Label("l-1", "Group PERSONAL", "#7272a7")
        assertEquals("Label(id=l-1, name=<redacted>, color=#7272a7)", label.toString())
        assertNothingPersonal(ContactGroupLinks.PhoneGroup(9L, "Group PERSONAL", "l-1", "Group PERSONAL", false, false))
        assertNothingPersonal(ContactGroupLinks.Record(9L, "l-1", "Group PERSONAL", true, "Old PERSONAL"))
        assertEquals(
            "PushRename(rowId=9, label=Label(id=l-1, name=<redacted>, color=#7272a7), newName=<redacted>)",
            ContactGroupLinks.PushRename(9L, label, "New PERSONAL").toString(),
        )
        assertEquals("ProtonDelete(labelId=l-1, rowId=9, name=<redacted>)", ContactGroupLinks.ProtonDelete("l-1", 9L, "Group PERSONAL").toString())
        val finding = ContactNameRepair.Finding("c-1", "Name PERSONAL", "Given PERSONAL", "Family PERSONAL")
        assertEquals("Finding(protonId=c-1, displayName=<redacted>, given=<redacted>, family=<redacted>)", finding.toString())
        // The confirmation list reads its own field, not the text.
        assertEquals("Given PERSONAL / Family PERSONAL", finding.inventedName)
        val condition = Condition(RuleField.EMAIL, RuleOp.CONTAINS, values = listOf("PERSONAL@example.test", "Name PERSONAL"))
        assertEquals("Condition(field=EMAIL, op=CONTAINS, negate=false, values=2, refIds=[], number=null)", condition.toString())
        val rule = FilterRule("rule-1", "Rule PERSONAL", true, RuleAction.EXCLUDE, RuleDirection.BOTH, conditions = listOf(condition))
        assertNothingPersonal(rule)
        assertShows(rule, "id=rule-1", "name=<redacted>", "action=EXCLUDE", "values=2")
        assertEquals(
            "Result(total=5, synced=3, removedFromPhone=1, notDownloaded=1, unreadable=0, decrypted=5)",
            ContactFilterServerPreview.Result(5, 3, listOf("Name PERSONAL"), listOf("Other PERSONAL"), 0, 5).toString(),
        )
        assertEquals(
            "Result(total=5, kept=3, removed=2, undecided=0)",
            ContactFilterPreview.Result(5, 3, listOf("Name PERSONAL", "Other PERSONAL"), 0).toString(),
        )
        assertDataClassEquality(rule, rule.copy(), rule.copy(name = "Other PERSONAL"))
    }

    @Test
    fun `a backup's calendars and contacts, and a backup file, show counts only`() {
        assertEquals(
            "CalendarIcs(displayName=<redacted>, fileBaseName=<redacted>, ics=<redacted>, eventCount=12)",
            CalendarBackupBuilder.CalendarIcs("Calendar PERSONAL", "calendar-PERSONAL", "BEGIN:VCALENDAR PERSONAL", 12).toString(),
        )
        assertEquals(
            "VcfResult(vcf=<redacted>, count=3, attempted=3, fetchFailed=false)",
            ContactsBackupBuilder.VcfResult("BEGIN:VCARD\r\nFN:Name PERSONAL\r\nEND:VCARD", 3, 3, false).toString(),
        )
        val raw = JSONObject().put("settings", JSONObject().put("contact_filter_rules_me@example.test", "Rule PERSONAL"))
        val envelope = ImportManager.EnvelopeInfo("2026-12-19T00:00:00Z", "direct", 2210, false, raw)
        assertEquals(
            "EnvelopeInfo(createdAt=2026-12-19T00:00:00Z, sourceFlavor=direct, sourceVersionCode=2210, encrypted=false, raw=<redacted>)",
            envelope.toString(),
        )
        assertNothingPersonal(ImportManager.ReadOutcome.Ok(envelope))
        // The payload's settings hold each account's contact filter rules, with what was typed into them (F2).
        val payload = BackupPayload(
            mapOf("contact_filter_rules_me@example.test" to "[{\"name\":\"Rule PERSONAL\",\"values\":[\"friend-PERSONAL@example.test\"]}]"),
            emptyList(),
        )
        assertNothingPersonal(payload)
        assertShows(payload, "settings=1 entries", "accounts=[]")
    }

    // ---- The rule: which properties hold personal data -------------------------------------------------------------

    /**
     * The last word of a property's name (camelCase) that makes a property personal, whatever comes before it:
     * displayName, organizerName, removedAttendeeAddresses, serverFn, phoneNumber. An id or a key packet ends in another
     * word (addressId, contactEmailIds, addressKeyPacket).
     */
    private val personalWords = setOf(
        "name", "names", "title", "titles", "summary", "description", "location", "email", "emails", "address",
        "addresses", "organizer", "organizers", "attendee", "attendees", "guest", "guests", "recipient", "recipients",
        "invitees", "updatees", "phone", "phones", "note", "notes", "comment", "comments", "message", "author", "owner",
        "username", "given", "family", "fn", "birthday", "nickname", "vcard", "vcf", "ics", "ical", "extras", "number",
        "numbers", "subject",
    )

    /**
     * Words that make a property personal wherever they stand in its name, or two neighbouring words together (plainText,
     * clearText): a card's or an event's text by its format (cardText, icalText, vcardData), a phone number by its kind
     * (telUri, phoneValues), whatever was decrypted (review finding F1 of B-117).
     */
    private val contentWords = setOf(
        "vcard", "vcf", "card", "ical", "ics", "phone", "tel", "cleartext", "plaintext", "decrypted",
    )

    /** Whole names of properties that hold personal data although no word of them says so. */
    private val personalNames = setOf(
        // A contact's card or an event's part: cleartext when only signed.
        "data",
        // An event row's shared columns (EventConflictGuard.SHARED_COLUMNS): title, notes and place among them.
        "shared",
        // A contact filter condition's operands: the names, addresses or groups the user typed.
        "values",
        // ORGANIZER lines (CN and address) and the properties carried over from Proton's parts (a meeting's link).
        "line", "organizerLine", "cachedOrganizerLine", "extraLines", "signed", "encrypted",
        // A title's length and hash, from which a short title is guessed back (CalendarSyncAdapter's duplicate dump).
        "titleKey",
        // The hash of an event's guests' addresses, from which a guest is guessed back by hashing candidate addresses
        // (GuestBaseline; review finding F3 of B-117).
        "guestFingerprint",
        // Part of a calendar's name, a public key (it names its owner), a label's path, hashes of group titles.
        "namePart", "pubKeyArmored", "path", "groups",
        // Guests' addresses and contacts' names, by what happened to them.
        "removed", "alreadyReached", "sent", "failed", "notDownloaded",
        // A contact's birthday or anniversary, as read and as rewritten (ContactDateRewrite).
        "startDate", "old", "new",
        // The address of a calendar's owner (OWNER_ACCOUNT), often someone else's.
        "ownerAccount",
        // The apps that wrote an event, which a line names only with Verbose logging (LogNames).
        "mutators", "writer", "writers",
        // A backup's settings: each account's contact filter rules among them, with the names and addresses typed into
        // their conditions (BackupPayload; review finding F2 of B-117).
        "settings",
    )

    /**
     * Types whose text holds whatever they were given, personal whatever the property's name: raw JSON (org.json's and
     * Gson's), Android's key-value containers, a vCard (ezvcard) and an iCalendar's calendar, components, properties and
     * parameters (ical4j; java.util.Calendar is caught too, a false alarm being cheaper than a miss).
     */
    private val contentTypes = Regex(
        """\b(?:JSONObject|JSONArray|JsonObject|JsonArray|JsonElement|JsonPrimitive|ContentValues|Bundle|VCard\w*|""" +
            """VEvent|VToDo|VAlarm|VJournal|Component|ComponentList|Property|PropertyList|Parameter|ParameterList|""" +
            """Attendee|Organizer|Calendar)\b"""
    )

    /** Types whose text is a number, a flag, or a collection whose own elements' types decide (and Kotlin's text). */
    private val plainTypes = setOf(
        "String", "CharSequence", "Int", "Long", "Short", "Byte", "Boolean", "Double", "Float", "Char", "Number", "Unit",
        "Any", "Nothing", "List", "Set", "Map", "MutableList", "MutableSet", "MutableMap", "Collection", "Iterable",
        "Sequence", "Array", "Pair", "Triple", "ArrayList", "HashMap", "HashSet", "LinkedHashMap", "LinkedHashSet",
        "IntArray", "LongArray", "ByteArray", "BooleanArray", "AtomicBoolean", "AtomicInteger", "AtomicLong",
    )

    /**
     * Whether [type] names a type whose text is neither the app's own (a data class of the app is held by this scan
     * itself) nor a number, a flag or a collection: a library's or the platform's, such as ezvcard's Email or ical4j's
     * Summary, whose text is its value. A type parameter (one capital letter) counts as the app's.
     */
    private fun foreign(type: String): Boolean =
        Regex("""\b[A-Z]\w*""").findAll(type).map { it.value }
            .any { it.length > 1 && it !in plainTypes && it !in DataClassSources.declaredTypes }

    /**
     * An account's name on this phone (the Android account's, or another app's account a calendar row belongs to): every
     * log line names its account by it, LogRedaction masks the address in it, and round 2 kept it in AccountSession's
     * text (SecretFieldsTest).
     */
    private val keptEverywhere = setOf("accountName")

    /** Personal by the rule, but kept in these classes, with why. */
    private val keptIn = mapOf(
        // The backup's account names, by which an import names the account it restores (round 2, SecretFieldsTest).
        "BackupAccount" to setOf("displayName", "protonUsername", "addressBookName"),
        // The log line itself, which SyncLog redacted before the buffer kept it.
        "LogRecord" to setOf("message"),
        // Google Play's title for a plan, not a person's.
        "PlanRow" to setOf("title"),
    )

    private fun words(name: String): List<String> =
        Regex("[A-Z]?[a-z0-9]+|[A-Z]+(?![a-z])").findAll(name).map { it.value.lowercase() }.toList()

    /**
     * Whether [property] of the data class [owner] holds personal data by the rule above: a type that holds whatever it was
     * given, or a personal name (its last word, any of its content words, or the whole of it) on a text property or one
     * of a library's type, whose text is its value.
     */
    private fun personal(owner: String, property: DataClassSources.Property): Boolean {
        if (property.name in keptEverywhere || keptIn[owner]?.contains(property.name) == true) return false
        if (contentTypes.containsMatchIn(property.type)) return true
        val words = words(property.name)
        val named = words.lastOrNull() in personalWords || property.name in personalNames ||
            words.any { it in contentWords } || words.zipWithNext { a, b -> a + b }.any { it in contentWords }
        val text = "String" in property.type || "CharSequence" in property.type
        return named && (text || foreign(property.type))
    }

    @Test
    fun `the rule goes by a property's words, a few whole names and the types that hold anything`() {
        fun p(name: String, type: String = "String", owner: String = "Any") = personal(owner, DataClassSources.Property(name, type))
        for (name in listOf("name", "displayName", "organizerName", "email", "addressEmail", "serverFn", "summary", "location")) {
            assertTrue(name, p(name))
        }
        assertTrue(p("removedAttendeeAddresses", "List<String>?"))
        assertTrue(p("names", "Map<String, String>"))
        assertTrue(p("shared", "List<String?>"))
        assertTrue(p("raw", "JSONObject"))
        assertTrue(p("mutators", "String?"))
        assertTrue(p("guestFingerprint", "String?"))
        assertTrue(p("settings", "Map<String, Any?>"))
        // Review finding F1 of B-117: compound names whose last word says nothing, and the types whose text is their content.
        for (name in listOf("phoneNumber", "cardText", "icalText", "vcardText", "cardData", "plainText", "clearText", "telUri", "decryptedPart")) {
            assertTrue(name, p(name))
        }
        assertTrue(p("card", "VCard"))
        assertTrue(p("event", "VEvent"))
        assertTrue(p("parsed", "net.fortuna.ical4j.model.Calendar?"))
        assertTrue(p("lines", "List<Property>"))
        assertTrue(p("values", "ContentValues"))
        assertTrue(p("extras", "Bundle?"))
        assertTrue(p("body", "JsonObject"))
        assertTrue("a library's type of a personal name", p("email", "Email"))
        assertTrue("a library's type of a personal name", p("organizer", "Organizer?"))
        assertTrue("a library's type of a personal name", p("summary", "net.fortuna.ical4j.model.property.Summary"))
        for (id in listOf("id", "addressId", "contactEmailIds", "addressKeyPacket", "protonCalendarId", "uid", "sharedEventId", "color")) {
            assertFalse(id, p(id))
        }
        assertFalse("not text", p("name", "Int"))
        assertFalse("not text", p("number", "Long?"))
        assertFalse("not text", p("removedFromPhone", "Int"))
        assertFalse("a nested model hides its own", p("attendees", "List<EventAttendee>?"))
        assertFalse("a nested model hides its own", p("settings", "CalendarUserSettings?"))
        assertFalse("a name that says nothing", p("event", "String"))
        assertFalse("kept", p("accountName"))
        assertFalse("kept", p("protonUsername", owner = "BackupAccount"))
        assertTrue("kept only there", p("protonUsername", owner = "SomethingElse"))
    }

    @Test
    fun `every data class holding personal data overrides toString and prints none of it`() {
        assertTrue("${DataClassSources.files.size} Kotlin files", DataClassSources.files.size > 100)
        val holders = ArrayList<String>()
        val missing = ArrayList<String>()
        val ownEquality = ArrayList<String>()
        for (dc in DataClassSources.dataClasses) {
            val fields = dc.properties.filter { personal(dc.name, it) }.map { it.name }
            if (fields.isEmpty()) continue
            holders += dc.label
            val text = dc.toStringText
            val printed = if (text == null) fields else fields.filter { DataClassSources.printsRaw(text, it) }
            if (printed.isNotEmpty()) missing += "${dc.label} $printed"
            // Only the text is the class's own: equality and hashing stay the generated ones.
            if (dc.body.contains("override fun equals(") || dc.body.contains("override fun hashCode(")) ownEquality += dc.label
        }
        // The scan's own check: it finds the classes the tests above read, and some it cannot build (private ones).
        for (expected in listOf(
            "ContactApiModels.kt: ContactMeta", "ContactApiModels.kt: ContactDetail", "ContactApiModels.kt: ContactCard",
            "ContactApiModels.kt: ContactEmail", "ContactApiModels.kt: ProtonContactLabel", "CalendarApiModels.kt: CalendarInfo",
            "CalendarApiModels.kt: CalendarMember", "CalendarApiModels.kt: EventPart", "CalendarApiModels.kt: AttendeeComment",
            "CalendarApiModels.kt: CalendarEventSyncData", "CalendarApiModels.kt: ProtonAttendeeKeyPacket",
            "AuthApiModels.kt: RegisteredKey", "AuthApiModels.kt: SrpAuthRequest", "AuthApiModels.kt: UserInfo",
            "CalendarEventSyncEntity.kt: CalendarEventSyncEntity", "ContactSyncEntity.kt: ContactSyncEntity",
            "CalendarSyncEntity.kt: CalendarSyncEntity", "CalendarInviteSender.kt: AttendeeInfo",
            "CalendarInviteSender.kt: EventInfo", "CalendarInviteSender.kt: ResolvedRecipient", "CalendarMapper.kt: MappedAttendee",
            "CalendarSyncAdapter.kt: AttendeeInfo", "CalendarSyncAdapter.kt: EventCacheFields", "CalendarSyncAdapter.kt: Row",
            "ContactsSyncAdapter.kt: ContactLabels", "ContactFilterPreviewUi.kt: Outcome", "SyncSettingsActivity.kt: CalRow",
            "ImportManager.kt: EnvelopeInfo", "ContactDateRewrite.kt: EventRow", "FullResyncRecord.kt: Record",
            "BackupModels.kt: BackupPayload",
        )) {
            assertTrue("$expected not found among $holders", expected in holders)
        }
        // Every class a property is kept in still exists, and still holds it.
        for ((owner, names) in keptIn) {
            val dc = DataClassSources.dataClasses.firstOrNull { it.name == owner }
            assertTrue("$owner gone: drop it from keptIn", dc != null)
            for (name in names) assertTrue("$owner.$name gone: drop it from keptIn", dc!!.properties.any { it.name == name })
        }
        assertEquals(
            "Override toString, each personal value as SecretFields.shown gives it, a collection of them as its size",
            "", missing.joinToString("\n"),
        )
        assertEquals("Equality and hashing stay the data class's own", "", ownEquality.joinToString("\n"))
    }
}
