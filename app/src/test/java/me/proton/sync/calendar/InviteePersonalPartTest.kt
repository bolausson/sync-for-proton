package me.proton.sync.calendar

import me.proton.sync.api.models.CalendarEventDetail
import me.proton.sync.api.models.EventNotification
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * For an event the user is invited to, the user's own reminders and colour reach Proton (2.2.10, found in the first round's
 * work on the calendar uploads), and only when the user changed them on the phone (the second round's review, F1 and F4):
 * the phone's copy may be older than Proton's, as a change made on Proton web moves only the event's ModifyTime, and Proton's
 * own clients send the personal part with an answer only when they mean to change it (web getChangePartstatActions; Proton's
 * Android calendar, UpdateParticipationStatusUseCase).
 */
class InviteePersonalPartTest {

    private companion object {
        const val ADAPTER = "src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt"
        const val PURPLE = "#8080FF"
        const val FERN = "#3CBB3A"
    }

    private val adapter: String by lazy { File(ADAPTER).readText().replace("\r\n", "\n") }
    private val fifteen = listOf(EventNotification(type = 1, trigger = "-PT15M"))
    private val oneDay = listOf(EventNotification(type = 1, trigger = "-P1D"))
    private val phone15 = PersonalBaseline.State("1:15", null)

    private fun code(text: String): String =
        text.lines()
            .filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
            .joinToString("\n") { it.substringBefore(" // ") }

    private fun squash(text: String): String = text.replace(Regex("\\s+"), " ")

    private fun body(signature: String): String {
        assertTrue("$signature not found", adapter.contains(signature))
        return squash(code(adapter.substringAfter(signature).substringBefore("\n    }\n")))
    }

    /** uploadAttendeeRsvp's body runs at the class's own indent, so it ends where the next declaration starts. */
    private val rsvp: String by lazy {
        val signature = "private suspend fun uploadAttendeeRsvp("
        assertTrue(adapter.contains(signature))
        squash(code(adapter.substringAfter(signature).substringBefore("/** Our answer as the phone has it")))
    }

    @Test
    fun `answer only - nothing changed on the phone sends no personal part, whatever Proton holds`() {
        // The review's scenario: the phone came down with the 15-minute defaults, Proton web then got '1 day before' and a
        // colour; the user only answers. The answer goes alone and Proton keeps both.
        val record = PersonalBaseline.encode(phone15, inherits = true)
        assertNull(InviteePersonalPart.plan(record, phone15, null, null, protonKnown = true, protonNotifications = oneDay, protonColor = FERN))
        // A colour gone from the row (a row from before 1.6.25, or a calendar app that dropped it) is no change (F4).
        val coloured = PersonalBaseline.encode(PersonalBaseline.State("1:15", PURPLE), inherits = true)
        assertNull(InviteePersonalPart.plan(coloured, phone15, null, null, protonKnown = true, protonNotifications = null, protonColor = PURPLE))
        // Not known (synced before 2.2.10), or Proton's copy not read: the answer goes alone, as in 2.2.9.
        assertNull(InviteePersonalPart.plan(null, PersonalBaseline.State("1:30", FERN), listOf(EventNotification(1, "-PT30M")), FERN, true, oneDay, PURPLE))
        assertNull(InviteePersonalPart.plan(record, PersonalBaseline.State("1:30", FERN), listOf(EventNotification(1, "-PT30M")), FERN, false, null, null))
    }

    @Test
    fun `an invitation no Proton client has taken over is taken over first, then the reminder goes (B-126)`() {
        // It comes with a key packet for the address only; the calendar's one is made from it, as Proton web does first.
        assertEquals(InviteePersonalPart.KeyPacket.ADDRESS, InviteePersonalPart.keyPacketOf(shared = null, address = "wcFM"))
        assertEquals(InviteePersonalPart.KeyPacket.ADDRESS, InviteePersonalPart.keyPacketOf(shared = " ", address = "wcFM"))
        assertEquals(InviteePersonalPart.KeyPacket.CALENDAR, InviteePersonalPart.keyPacketOf(shared = "wcFM", address = null))
        assertEquals(InviteePersonalPart.KeyPacket.CALENDAR, InviteePersonalPart.keyPacketOf(shared = "wcFM", address = "wcFM"))
        assertEquals(InviteePersonalPart.KeyPacket.NONE, InviteePersonalPart.keyPacketOf(shared = null, address = ""))
        val send = body("private fun sendInviteePersonalPart(")
        val over = send.indexOf("takeOver = { runBlocking { takeOver(account, protonCalendarId, protonEventId, existingEvent?.addressKeyPacket) } }")
        assertTrue(send, over in 0 until send.indexOf("push = { runBlocking { pushPersonalPart(account, protonCalendarId, protonEventId, push.notifications, push.color) } }"))
        val takeOver = body("private suspend fun takeOver(")
        assertTrue(takeOver, takeOver.contains("keyManager.wrapEventKeyForCalendar(account.name, protonCalendarId, android.util.Base64.decode(addressKeyPacket, android.util.Base64.DEFAULT)) ?: return false"))
        // The packet it sends is the one just made, not the one the invitation came with.
        assertTrue(takeOver, takeOver.contains("apiClient.upgradeEvent( account.name, protonCalendarId, protonEventId, " +
            "me.proton.sync.api.models.UpgradeEventRequest(android.util.Base64.encodeToString(packet, android.util.Base64.NO_WRAP)) )"))
        // A key packet that does not open to the event's own key would make the event unreadable for good: checked before it goes.
        val keys = squash(File("src/main/java/me/proton/sync/crypto/KeyManager.kt").readText().replace("\r\n", "\n").substringAfter("fun wrapEventKeyForCalendar(").substringBefore("\n    }\n"))
        assertTrue(keys, keys.contains("if (!opened.contentEquals(sessionKey.bytes)) {") && keys.contains("return null"))
        assertTrue(File("src/main/java/me/proton/sync/api/ProtonApiClient.kt").readText().contains("@PUT(\"calendar/v1/{calendarId}/events/{eventId}/upgrade\")"))
    }

    @Test
    fun `an invitation without a key packet sends the answer alone, and nobody is told of a refusal`() {
        // Seen on a phone: an invitation from one Proton account to another comes with an AddressKeyPacket, and Proton takes this
        // member's part only once a client of Proton's has put its own key there (PUT .../upgrade): HTTP 422, Code 2000,
        // "Missing SharedKeyPacket". The app told the user, at every change of a reminder, that Proton had refused the event.
        val record = PersonalBaseline.encode(phone15, inherits = true)
        val thirty = listOf(EventNotification(1, "-PT30M"))
        val changed = PersonalBaseline.State("1:30", FERN)
        assertNull(InviteePersonalPart.plan(record, changed, thirty, FERN, protonKnown = true, protonNotifications = null, protonColor = null, takenOver = false))
        // One a client has taken over: as before.
        assertNotNull(InviteePersonalPart.plan(record, changed, thirty, FERN, protonKnown = true, protonNotifications = null, protonColor = null, takenOver = true))
    }

    @Test
    fun `what the phone changed goes as the phone has it, the rest as Proton holds it`() {
        val record = PersonalBaseline.encode(PersonalBaseline.State("1:15", PURPLE), inherits = true)
        val thirty = listOf(EventNotification(1, "-PT30M"))
        // Reminders changed on the phone: its reminders, Proton's colour (never the phone's old one).
        val reminders = InviteePersonalPart.plan(record, PersonalBaseline.State("1:30", PURPLE), thirty, PURPLE, true, oneDay, FERN)
        assertNotNull(reminders)
        assertEquals(thirty, reminders!!.notifications)
        assertEquals(FERN, reminders.color)
        assertTrue(reminders.remindersFromPhone)
        assertFalse(reminders.colorFromPhone)
        // Colour changed on the phone: its colour, Proton's reminders as they are, its defaults (null) included.
        val color = InviteePersonalPart.plan(record, PersonalBaseline.State("1:15", FERN), null, FERN, true, null, PURPLE)!!
        assertNull(color.notifications)
        assertEquals(FERN, color.color)
        assertFalse(color.remindersFromPhone)
        assertTrue(color.colorFromPhone)
        // Proton's own empty list stays an empty list.
        assertEquals(emptyList<EventNotification>(), InviteePersonalPart.plan(record, PersonalBaseline.State("1:15", FERN), null, FERN, true, emptyList(), null)!!.notifications)
        // Reminders removed on the phone go as none; Proton without a colour gets none sent (a blank one neither).
        val cleared = InviteePersonalPart.plan(record, PersonalBaseline.State("", null), emptyList(), null, true, fifteen, " ")!!
        assertEquals(emptyList<EventNotification>(), cleared.notifications)
        assertNull(cleared.color)
        // Proton's colour goes back as the upload sends every colour, one of Proton's 20.
        assertEquals(FERN, InviteePersonalPart.plan(record, PersonalBaseline.State("1:30", PURPLE), thirty, PURPLE, true, null, "#3cbb3a")!!.color)
    }

    // ---- An organiser's update (2.2.12) --------------------------------------------------------------------------------

    private val fortyFive = listOf(EventNotification(type = 1, trigger = "-PT45M"))

    private fun protons(notifications: List<EventNotification>?, color: String? = null): CalendarEventDetail =
        com.google.gson.Gson().let { it.fromJson(it.toJson(mapOf("ID" to "made-up", "Notifications" to notifications, "Color" to color)), CalendarEventDetail::class.java) }

    private fun ofUpdate(
        baseline: String?, phone: PersonalBaseline.State, phoneNotifications: List<EventNotification>?, event: CalendarEventDetail?,
        phoneColor: String? = phone.color, cleared: Boolean = false, unanswered: Boolean = false, phoneWins: Boolean = false
    ) = InviteePersonalPart.ofUpdate(baseline, phone, phoneNotifications, phoneColor, event, cleared, unanswered, phoneWins)

    @Test
    fun `an update keeps the reminders and colour set in Proton web that the phone did not change`() {
        // Outside a Custom range: 45 minutes and a colour set in Proton web, the title changed on the phone, whose row still has
        // the 15 minutes of the last sync.
        val record = PersonalBaseline.encode(PersonalBaseline.State("1:15", PURPLE), inherits = false)
        val phone = PersonalBaseline.State("1:15", PURPLE)
        val title = ofUpdate(record, phone, fifteen, protons(fortyFive, FERN))
        assertEquals(fortyFive, title.notifications)
        assertEquals(FERN, title.color)
        // What the phone changed is the phone's, each part by itself.
        val reminder = ofUpdate(record, PersonalBaseline.State("", PURPLE), emptyList(), protons(fortyFive, FERN))
        assertEquals(emptyList<EventNotification>(), reminder.notifications)
        assertEquals(FERN, reminder.color)
        val colour = ofUpdate(record, PersonalBaseline.State("1:15", FERN), fifteen, protons(fortyFive, PURPLE))
        assertEquals(fortyFive, colour.notifications)
        assertEquals(FERN, colour.color)
        // An event with the calendar's defaults stays one. Where the phone has a list of its own and Proton none, versions up to 1.10.57
        // lost it there: only the phone still has it (review). One set back to the defaults in Proton web looks the same, as through 2.2.11.
        val defaults = PersonalBaseline.encode(PersonalBaseline.State("1:15", PURPLE), inherits = true)
        assertNull(ofUpdate(defaults, phone, fifteen, protons(null)).notifications)
        assertEquals(fifteen, ofUpdate(record, phone, fifteen, protons(null)).notifications)
        // Without one on the phone there is nothing to save: looked at first while the calendar had no defaults, it gets those it has now.
        val empty = PersonalBaseline.encode(PersonalBaseline.State("", null), inherits = false)
        assertNull(ofUpdate(empty, PersonalBaseline.State("", null), emptyList(), protons(null)).notifications)
        assertEquals(emptyList<EventNotification>(), ofUpdate(record, phone, fifteen, protons(emptyList())).notifications)
        // Reminders removed on the phone, for which Proton answers null, stay removed.
        val none = PersonalBaseline.encode(PersonalBaseline.State("", null), inherits = false)
        assertEquals(emptyList<EventNotification>(), ofUpdate(none, PersonalBaseline.State("", null), emptyList(), protons(null), cleared = true).notifications)
    }

    @Test
    fun `an upload that broke off leaves the record, so the next one keeps what was set in Proton web`() {
        val adapter = java.io.File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText().replace(Regex("\\s+"), " ")
        val settle = adapter.substringAfter("private fun settlePushedPersonalPart(").substringBefore("private fun ")
        val leaves = settle.indexOf("if (!saved && !acknowledged) return")
        assertTrue(settle, leaves in 0 until settle.indexOf("recordPersonalBaseline("))
        assertTrue(adapter.contains("personalSaved, acknowledged = updateResult.getOrNull()?.isSuccessful == true)"))
        // The next try, with the record as it was: web's 45 minutes stay; after an update that did reset them the phone's go.
        val record = PersonalBaseline.encode(phone15, inherits = false)
        assertEquals(fortyFive, ofUpdate(record, phone15, fifteen, protons(fortyFive), unanswered = true).notifications)
        assertEquals(fifteen, ofUpdate(record, phone15, fifteen, protons(null), unanswered = true).notifications)
        // One changed on the phone is still told from the record.
        assertEquals(emptyList<EventNotification>(), ofUpdate(record, PersonalBaseline.State("", null), emptyList(), protons(fortyFive), unanswered = true).notifications)
    }

    @Test
    fun `an update sends the phone's own part where nothing tells what it changed, or the user chose the phone's version`() {
        val record = PersonalBaseline.encode(phone15, inherits = false)
        for (push in listOf(
            ofUpdate(record, phone15, fifteen, event = null),
            ofUpdate(null, phone15, fifteen, protons(fortyFive, FERN)),
            ofUpdate(PersonalBaseline.UNSAVED, phone15, fifteen, protons(fortyFive, FERN)),
            ofUpdate(record, phone15, fifteen, protons(fortyFive, FERN), phoneWins = true)
        )) {
            assertEquals(fifteen, push.notifications)
            assertNull(push.color)
            assertTrue(push.remindersFromPhone && push.colorFromPhone)
        }
    }

    @Test
    fun `what an unanswered update of this phone's may have reset goes up from the phone again`() {
        val record = PersonalBaseline.encode(PersonalBaseline.State("1:15", PURPLE), inherits = false)
        val phone = PersonalBaseline.State("1:15", PURPLE)
        // The app ended after the update and before this member's part: Proton has neither now.
        val reset = ofUpdate(record, phone, fifteen, protons(null), unanswered = true)
        assertEquals(fifteen, reset.notifications)
        assertEquals(PURPLE, reset.color)
        // Set in Proton web since: that stays.
        val since = ofUpdate(record, phone, fifteen, protons(fortyFive, FERN), unanswered = true)
        assertEquals(fortyFive, since.notifications)
        assertEquals(FERN, since.color)
    }

    @Test
    fun `Proton's part an update sent back still comes down to the phone`() {
        val record = PersonalBaseline.encode(phone15, inherits = false)
        val push = ofUpdate(record, phone15, fifteen, protons(fortyFive))
        // The record stays the phone's, so the next download sees Proton's as a change and writes it.
        val after = PersonalBaseline.afterPush(record, phone15, push.notifications, saved = true, organiser = true, remindersFromPhone = push.remindersFromPhone)
        assertEquals(fortyFive, PersonalBaseline.refresh(after, phone15, fortyFive, null, inherits = false)!!.reminders)
        // And it looks: the event's ModifyTime counts as moved.
        assertEquals(100L, InviteePersonalPart.modifyTimeAfter(push, answered = 200, recorded = 100))
        assertEquals(1L, InviteePersonalPart.modifyTimeAfter(push, answered = 200, recorded = null))
        val phones = ofUpdate(record, phone15, fifteen, event = null)
        assertEquals(200L, InviteePersonalPart.modifyTimeAfter(phones, answered = 200, recorded = 100))
        assertEquals(100L, InviteePersonalPart.modifyTimeAfter(phones, answered = null, recorded = 100))
    }

    @Test
    fun `the update plans this member's part from the copy it read, before it pushes it`() {
        val update = body("private suspend fun uploadUpdateEvent(")
        val planned = update.indexOf("settleOwnPart(parts, existingMapping, existingEvent)")
        val pushed = update.indexOf("pushPersonalPart(account, protonCalendarId, protonEventId, parts.ownPart.notifications, parts.ownPart.color)")
        assertTrue(update, planned in 0 until pushed)
        val plan = body("private fun settleOwnPart(")
        assertTrue(plan, plan.contains("cleared = mapping.remindersCleared, unanswered = mapping.updateSent != null, phoneWins = parts.phoneWins"))
        assertTrue(update, update.indexOf("parts.phoneWins = phoneWins(account, existingMapping, suppressAttendeeEmails)") in 0 until update.indexOf("return uploadAttendeeRsvp("))
    }

    @Test
    fun `a personal part Proton did not take is reported once the row is settled, and only a change of the phone's goes`() {
        assertTrue(InviteePersonalPart.reportsUnsaved(saved = false, settled = true))
        assertFalse(InviteePersonalPart.reportsUnsaved(saved = false, settled = false))
        assertFalse(InviteePersonalPart.reportsUnsaved(saved = true, settled = true))
        // F4: an answer that changed nothing of the phone's sends nothing, so a failure of it can never be reported.
        val record = PersonalBaseline.encode(PersonalBaseline.State("1:15", null), inherits = true)
        assertNull(InviteePersonalPart.plan(record, PersonalBaseline.State("1:15", null), null, null, true, null, PURPLE))
        val settle = body("private fun settleInviteePersonalPart(")
        assertTrue(settle, settle.contains("if (InviteePersonalPart.reportsUnsaved(saved, settled)) reportUnsavedPersonalPart(account, title)"))
        // The organiser's update reports it as before.
        assertTrue(body("private fun settleUpdateOpResponse(").contains(
            "if (!personalSaved && (parts.ownPart.notifications != null || parts.ownPart.color != null)) reportUnsavedPersonalPart(account, row.title)"
        ))
    }

    // ---- Where it is wired ---------------------------------------------------------------------------------------------

    @Test
    fun `an invitation's upload hands its reminders, colour and mapping to the answer's upload`() {
        val update = body("private suspend fun uploadUpdateEvent(")
        assertTrue(update, update.contains(
            "if (existingSharedKeyPacket == null || isOrganizerOnServer == 0) { return uploadAttendeeRsvp( account = account, " +
                "provider = provider, androidEventId = androidEventId, calInfo = calInfo, protonCalendarId = protonCalendarId, " +
                "protonEventId = protonEventId, existingEvent = existingEvent, parts = parts, mapping = existingMapping, row = row, " +
                // Proton's clock at that read, for the answer's time (answerTime, round 11).
                "serverSeconds = baseline.serverSeconds, noEmails = suppressAttendeeEmails, syncResult = syncResult ) }"
        ))
    }

    @Test
    fun `the answer goes first, then a planned personal part only, before the row is settled`() {
        val answer = rsvp.indexOf("val statusResp = apiClient.updateAttendeeStatus(")
        val plan = rsvp.indexOf("val push = inviteePersonalPush(mapping, parts, existingEvent, protonEventId)")
        val personal = rsvp.indexOf(
            "if (push != null) { val personalSaved = sendInviteePersonalPart(account, protonCalendarId, protonEventId, existingEvent, push, takenOver) " +
                "settleInviteePersonalPart(account, record, parts, push, personalSaved, row.title, settled = !rsvpRetryable) personalTaken = personalSaved "
        )
        val clear = rsvp.indexOf("clearSentEdit(provider, account, androidEventId, row.asRead, EventAsRead.Sends.ANSWER)")
        assertTrue(rsvp, answer in 0 until plan)
        assertTrue(rsvp, plan in 0 until personal)
        assertTrue(rsvp, personal in 0 until clear)
        // Outside the answer's try: an answer that failed or found no attendee of ours still sends the phone's change.
        assertTrue(rsvp, rsvp.indexOf("} catch (e: Exception) { rsvpRetryable = true") in 0 until plan)
        // Exactly one personal part, never one without a plan.
        assertEquals(rsvp, 1, Regex(Regex.escape("= sendInviteePersonalPart(")).findAll(rsvp).count())
        // The dirty flag follows the answer alone: a row kept for its personal part sent the answer again with it, over a newer
        // one given in Proton web meanwhile (second review of B-126).
        assertTrue(rsvp, rsvp.contains("return if (rsvpRetryable) UploadOutcome.RETRY else UploadOutcome.DONE"))
        val planned = body("private fun inviteePersonalPush(")
        assertTrue(planned, planned.contains(
            "InviteePersonalPart.plan( mapping.personalBaseline, parts.personalState, parts.apiNotifications, parts.apiColor, " +
                "protonKnown = existingEvent != null, existingEvent?.notifications, existingEvent?.color, " +
                "takenOver = packet != InviteePersonalPart.KeyPacket.NONE )"
        ))
        for (f in listOf("inviteePersonalPush", "settleInviteePersonalPart", "recordClearedReminders", "recordPersonalBaseline")) {
            assertFalse(f, adapter.contains("suspend fun $f("))
        }
    }

    @Test
    fun `an invitation's upload still never waits for the repair, as it sends nothing of the event`() {
        assertFalse(RepairHold.waitsForDownload(RepairHold.RESET_STAMP, keepMine = false, answerOnly = true))
        assertTrue(RepairHold.waitsForDownload(RepairHold.RESET_STAMP, keepMine = false, answerOnly = false))
    }

    @Test
    fun `a reminder goes to Proton whatever became of the take-over, and the user is told at once where Proton does not take it (review of B-126)`() {
        val steps = mutableListOf<String>()
        fun send(packet: InviteePersonalPart.KeyPacket, over: Boolean, taken: Boolean): Boolean {
            steps.clear()
            return InviteePersonalPart.send(packet, takeOver = { steps += "upgrade"; over }, push = { steps += "personal"; taken })
        }
        // The answer to the take-over was lost, or web did it meanwhile and Proton refuses a second one: the reminder goes all the same.
        assertTrue(send(InviteePersonalPart.KeyPacket.ADDRESS, over = false, taken = true))
        assertEquals(listOf("upgrade", "personal"), steps)
        assertFalse(send(InviteePersonalPart.KeyPacket.ADDRESS, over = false, taken = false))
        assertTrue(send(InviteePersonalPart.KeyPacket.ADDRESS, over = true, taken = true))
        assertEquals(listOf("upgrade", "personal"), steps)
        // One in the calendar already is not taken over again.
        assertTrue(send(InviteePersonalPart.KeyPacket.CALENDAR, over = false, taken = true))
        assertEquals(listOf("personal"), steps)
        // Not taken: the answer is not sent a second time for it, and the user is told now.
        assertTrue(rsvp, rsvp.contains("if (!rsvpRetryable) { clearSentEdit(") && !rsvp.contains("ownPartGivenUp("))
        assertTrue(InviteePersonalPart.reportsUnsaved(saved = false, settled = true))
    }

    @Test
    fun `an answer opens the invitation to the calendar's other members first, as Proton's clients do`() {
        val adapter = java.io.File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText().replace(Regex("\\s+"), " ")
        val answer = adapter.substringAfter("private suspend fun uploadAttendeeRsvp(").substringBefore("private fun inviteePersonalPush(")
        val over = answer.indexOf("takenOver = takeOverForAnswer(account, protonCalendarId, protonEventId, existingEvent)")
        assertTrue(over in 0 until answer.indexOf("apiClient.updateAttendeeStatus("))
        // Only where an answer goes, only one encrypted to the address alone, and not a second time for the reminders.
        assertTrue(over > answer.indexOf("else if (!answerGoes("))
        // Nothing hangs on it: the answer follows whatever it gave, and it never throws.
        assertTrue(answer.substring(over), Regex("^takenOver = takeOverForAnswer\\([^)]*\\) (//[^/]*?)*record = mapping\\.copy\\(personalBaseline = PersonalBaseline\\.underWay\\(mapping\\.personalBaseline\\)\\) \\.also \\{ recordPersonalBaseline\\(account, mapping, it\\.personalBaseline\\) \\} val replies = !noEmails && stored != null && prepareReply\\([^)]*\\) val statusResp = apiClient\\.updateAttendeeStatus\\(").containsMatchIn(answer.substring(over)))
        val takeOver = adapter.substringAfter("private suspend fun takeOver(").substringBefore("/**")
        assertTrue(takeOver, takeOver.contains("} catch (e: Exception) { SyncLog.w(TAG, \"Invitation \$protonEventId could not be taken over into its calendar: \${e.message}\") false }"))
        val before = adapter.substringAfter("private fun takeOverForAnswer(").substringBefore("/**")
        assertTrue(before, before.contains("== InviteePersonalPart.KeyPacket.ADDRESS && runBlocking { takeOver(account, protonCalendarId, protonEventId, event?.addressKeyPacket) }"))
        assertTrue(adapter.contains("if (takenOver) InviteePersonalPart.KeyPacket.CALENDAR else"))
    }

    @Test
    fun `with a series go the dates its organiser changed`() {
        fun event(json: String) = com.google.gson.Gson().fromJson(json, me.proton.sync.api.models.CalendarEventDetail::class.java)
        val listed = listOf(
            event("""{"ID":"series","UID":"u","IsOrganizer":0,"AddressKeyPacket":"p"}"""), event("""{"ID":"closed","UID":"u","IsOrganizer":0,"AddressKeyPacket":"p"}"""),
            event("""{"ID":"open","UID":"u","IsOrganizer":0,"AddressKeyPacket":"p","SharedKeyPacket":"s"}"""), event("""{"ID":"own","UID":"u","IsOrganizer":1,"AddressKeyPacket":"p"}"""),
            event("""{"ID":"another","UID":"v","IsOrganizer":0,"AddressKeyPacket":"p"}"""),
        )
        assertEquals(listOf("closed"), InviteePersonalPart.closedDates(listed[0], listed).map { it.id })
        val adapter = java.io.File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText().replace(Regex("\\s+"), " ")
        val upload = adapter.substringAfter("private suspend fun uploadAttendeeRsvp(").substringBefore("private fun ownAnswerText(")
        // After the answer and the reminders, for either of them.
        val dates = upload.indexOf("takeOverChangedDates(account, protonCalendarId, existingEvent)")
        assertTrue(dates > upload.indexOf("apiClient.updateAttendeeStatus(") && dates > upload.indexOf("= sendInviteePersonalPart("))
        assertTrue(upload.contains("if ((takenOver || personalTaken) && existingEvent != null && InviteePersonalPart.keyPacketOf("))
        val all = adapter.substringAfter("private fun takeOverChangedDates(").substringBefore("/**")
        assertTrue(all, all.contains("if (fields.rrule == null || fields.recurrenceId != null) return"))
        assertTrue(all, all.contains("&& ++failed == 2) return") && all.contains("} catch (e: Exception) { SyncLog.w("))
    }

    @Test
    fun `another member's unanswered invitation is told from an event of one's own that does not open`() {
        fun event(json: String) = com.google.gson.Gson().fromJson(json, me.proton.sync.api.models.CalendarEventDetail::class.java)
        fun members(vararg json: String) = json.map { com.google.gson.Gson().fromJson(it, me.proton.sync.api.models.CalendarMember::class.java) }
        val shared = members("""{"AddressID":"mine","Permissions":96}""")
        val theirs = """{"IsOrganizer":0,"AddressKeyPacket":"p","AddressID":"theirs"}"""
        assertTrue(InviteePersonalPart.isAnotherMembers(event(theirs), shared))
        assertTrue(InviteePersonalPart.isAnotherMembers(event(theirs), members("""{"AddressID":"mine","Permissions":112}""")))
        for (kept in listOf(
            """{"IsOrganizer":0,"AddressKeyPacket":"p","AddressID":"mine"}""", // one's own, whose key is lost
            """{"IsOrganizer":0,"AddressKeyPacket":"p","SharedKeyPacket":"s","AddressID":"theirs"}""", // answered: every member can read it
            """{"IsOrganizer":0,"SharedKeyPacket":"s","AddressID":"theirs"}""",
            """{"IsOrganizer":1,"AddressKeyPacket":"p","AddressID":"theirs"}""",
            """{"IsOrganizer":0,"AddressKeyPacket":"p"}""", "{}",
        )) org.junit.Assert.assertFalse(kept, InviteePersonalPart.isAnotherMembers(event(kept), shared))
        // A calendar of one's own holds the invitations to every address of the account; and without a member, or its address, nothing is known.
        for (own in listOf(members("""{"AddressID":"mine","Permissions":127}"""), members("""{"AddressID":"mine","Permissions":2}"""), emptyList(), members("""{"Permissions":96}"""))) {
            org.junit.Assert.assertFalse("$own", InviteePersonalPart.isAnotherMembers(event(theirs), own))
        }
        // The backup leaves it out without calling itself incomplete, but only while every key of the account is here.
        val backup = java.io.File("src/main/java/me/proton/sync/backup/CalendarBackupBuilder.kt").readText().replace(Regex("\\s+"), " ")
        val told = backup.indexOf("if (e is EventDecryptionIncomplete && !keysIncomplete(accountName) && InviteePersonalPart.isAnotherMembers(ev, cal.members.orEmpty())) {")
        assertTrue(told in 0 until backup.indexOf("failedEvents++ SyncLog.d("))
        assertTrue(java.io.File("src/main/java/me/proton/sync/backup/BackupDataExporter.kt").readText().contains("keyManager::calendarKeyRefused, SyncUtils::keysIncomplete, patience)"))
    }
}
