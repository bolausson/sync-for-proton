package me.proton.sync.calendar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * An organiser's guest added or removed on the phone is no longer lost when Proton changed the event meanwhile
 * (GuestBaseline, 2.2.10). The shared fingerprint leaves the attendee rows out, so such an edit counted as personal: the
 * download wrote Proton's guest list over it and the upload sent Proton's back. Made-up addresses at example.test only.
 */
class GuestBaselineTest {

    private companion object {
        const val ADAPTER = "src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt"
        val OWN = setOf("me@example.test", "me")
    }

    private val adapter: String by lazy { File(ADAPTER).readText().replace("\r\n", "\n") }

    private fun code(text: String): String =
        text.lines()
            .filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
            .joinToString("\n") { it.substringBefore(" // ") }

    private fun squash(text: String): String = text.replace(Regex("\\s+"), " ")

    private fun body(signature: String): String {
        assertTrue("$signature not found", adapter.contains(signature))
        return squash(code(adapter.substringAfter(signature).substringBefore("\n    }\n")))
    }

    @Test
    fun `the baseline is the guests other than this account's own, whatever their order, case or answers`() {
        val base = GuestBaseline.of(listOf("ann@example.test", "Bob@Example.test", "me@example.test"), OWN)
        // Written back in another order, case and spacing, with the provider's own row for the calendar's owner: the same.
        assertEquals(base, GuestBaseline.of(listOf(" bob@example.test", "me", "ANN@example.test", null, "ann@example.test"), OWN))
        // A guest added or removed is another baseline; so is a guest list emptied.
        assertNotEquals(base, GuestBaseline.of(listOf("ann@example.test", "bob@example.test", "cy@example.test"), OWN))
        assertNotEquals(base, GuestBaseline.of(listOf("ann@example.test"), OWN))
        assertNotEquals(base, GuestBaseline.of(emptyList(), OWN))
        // Rows without an address are no guests (legacy aliases the upload never sends either).
        assertEquals(GuestBaseline.of(emptyList(), OWN), GuestBaseline.of(listOf("Alice", "", null, "me@example.test"), OWN))
    }

    @Test
    fun `only an organiser's event in a calendar the account can write gets a baseline`() {
        assertTrue(GuestBaseline.recorded(organises = true, calendarType = 0))
        assertFalse(GuestBaseline.recorded(organises = false, calendarType = 0))
        // Subscribed (1) and holiday (2) calendars are read-only: nothing of them is ever sent.
        assertFalse(GuestBaseline.recorded(organises = true, calendarType = 1))
        assertFalse(GuestBaseline.recorded(organises = true, calendarType = 2))
    }

    @Test
    fun `a guest edit counts only for an organiser's event with a recorded baseline, and an unreadable list counts as one`() {
        val base = GuestBaseline.of(listOf("ann@example.test"), OWN)
        val added = GuestBaseline.of(listOf("ann@example.test", "bob@example.test"), OWN)
        assertTrue(GuestBaseline.editedOnPhone(base, added, organises = true))
        assertFalse(GuestBaseline.editedOnPhone(base, base, organises = true))
        // An invitation's guests are never sent by its upload: nothing to lose there.
        assertFalse(GuestBaseline.editedOnPhone(base, added, organises = false))
        // Synced before 2.2.10: this knows of no change (areProtons decides then, below).
        assertFalse(GuestBaseline.editedOnPhone(null, added, organises = true))
        assertTrue(GuestBaseline.editedOnPhone(base, null, organises = true))
    }

    // ---- An event whose guests no sync has recorded (review finding R11FIX-REV-1) --------------------------------------------

    private val uid = "made-up-uid@example.test"

    /** The tokens Proton lists for [emails], as this app writes them, or as Proton web does ([canonical]). */
    private fun tokens(vararg emails: String, canonical: Boolean = false): List<String> =
        emails.map { attendeeToken(uid, if (canonical) canonicalizeEmailByGuess(it) else it) }

    /** Whether the phone's attendee rows ([rows]) hold exactly the guests Proton lists by [listed]. */
    private fun protons(rows: List<String?>, listed: Collection<String>?): Boolean =
        GuestBaseline.areProtons(RepairHold.guests(rows, OWN), listed, OWN, listOf(uid))

    @Test
    fun `without a record the phone's guests are Proton's only when both lists name the same ones`() {
        val both = listOf("ann@example.test", "Bob@Example.test")
        assertTrue(protons(both, tokens("bob@example.test", "ann@example.test")))
        assertTrue("no guests on either side", protons(emptyList(), emptyList()))
        // One added on the phone, one removed there, one swapped for another, all of them removed.
        assertFalse(protons(both + "cy@example.test", tokens("ann@example.test", "bob@example.test")))
        assertFalse(protons(listOf("ann@example.test"), tokens("ann@example.test", "bob@example.test")))
        assertFalse(protons(listOf("ann@example.test", "cy@example.test"), tokens("ann@example.test", "bob@example.test")))
        assertFalse(protons(emptyList(), tokens("ann@example.test")))
        assertFalse(protons(listOf("ann@example.test"), emptyList()))
        // A page of Proton's list that could not be read tells nothing, nor does a token no guess gives.
        assertFalse(protons(both, null))
        assertFalse(protons(both, tokens("ann@example.test") + "0123456789abcdef"))
        // The user's own rows count on neither side: the provider's row for the calendar's owner, and the token an older
        // version sent for it.
        assertTrue(protons(both + listOf("me@example.test", "me", null), tokens("ann@example.test", "bob@example.test")))
        assertTrue(protons(both, tokens("ann@example.test", "bob@example.test", "me@example.test")))
        assertFalse(protons(both + "me@example.test", tokens("ann@example.test", "cy@example.test", "me@example.test")))
        // In whichever case the tokens come, and under the UID the mapping recorded as well.
        assertTrue(protons(both, tokens("ann@example.test", "bob@example.test").map { it.uppercase() }))
        assertTrue(
            GuestBaseline.areProtons(setOf("ann@example.test"), tokens("ann@example.test"), OWN, listOf("another-made-up-uid", uid))
        )
    }

    @Test
    fun `a guest Proton web tokenised by the canonical address is found, and never stands for another one`() {
        // Proton web hashes the canonical form: no dots and no +tag in a Gmail address, none of . _ - in one of Proton's.
        val written = listOf("first.last+tag@gmail.com", "a.b_c-d+x@proton.me")
        assertTrue(protons(written, tokens("first.last+tag@gmail.com", "a.b_c-d+x@proton.me", canonical = true)))
        assertFalse(protons(written, tokens("first.last+tag@gmail.com", canonical = true)))
        // name+tag@gmail.com added on the phone beside name@gmail.com: its canonical token is the other guest's own.
        val listed = tokens("name@gmail.com")
        assertTrue(protons(listOf("name@gmail.com"), listed))
        assertFalse(protons(listOf("name@gmail.com", "name+tag@gmail.com"), listed))
        // Two addresses that both lead to one listed guest are two guests on the phone, and one on Proton.
        val one = tokens("guestsample@gmail.com")
        assertFalse(protons(listOf("guest.sample@gmail.com", "guestsample+x@gmail.com"), one))
        assertFalse(protons(listOf("guest.sample@gmail.com", "guestsample+x@gmail.com"), one + tokens("cy@example.test")))
    }

    @Test
    fun `a guest edit makes a personal-only change a collision and leaves the others as they are`() {
        val personal = EventConflictGuard.Resolution.PERSONAL_ONLY
        val conflict = EventConflictGuard.Resolution.CONFLICT
        assertEquals(conflict, GuestBaseline.resolve(personal, guestsEdited = true))
        assertEquals(personal, GuestBaseline.resolve(personal, guestsEdited = false))
        assertEquals(conflict, GuestBaseline.resolve(conflict, guestsEdited = false))
        assertEquals(conflict, GuestBaseline.resolve(conflict, guestsEdited = true))
        // The shared fingerprint itself is untouched: every stored baseline still means what it meant.
        assertEquals(personal, EventConflictGuard.classify("same", "same"))
        assertEquals(conflict, EventConflictGuard.classify(null, "same"))
    }

    @Test
    fun `a reset row whose Proton guests are still the recorded ones goes up with its guest edit instead of a prompt`() {
        val values = listOf<String?>("Title", null, null, "1", "2", null, "0", null, null, null, "UTC", "1", "0")
        val baseline = EventConflictGuard.fingerprintOf(values)
        val proton = setOf("ann@example.test")
        val phone = setOf("ann@example.test", "bob@example.test")
        assertFalse(RepairHold.unchangedOnProton(baseline, values, proton, phone))
        assertTrue(RepairHold.unchangedOnProton(baseline, values, proton, phone, guestsUnchanged = true))
        assertTrue(GuestBaseline.unchangedOnProton(GuestBaseline.of(proton, OWN), GuestBaseline.of(proton.toList(), OWN)))
        assertFalse(GuestBaseline.unchangedOnProton(null, GuestBaseline.of(proton.toList(), OWN)))
        // The shared fields still decide first.
        assertFalse(RepairHold.unchangedOnProton(baseline, values.map { if (it == "Title") "Other" else it }, proton, phone, true))
    }

    // ---- Where it is wired ---------------------------------------------------------------------------------------------

    @Test
    fun `the collision guard reads the guests for a personal-only change and asks as for a title`() {
        val collision = body("private fun classifyLocalCollision(")
        assertTrue(collision, collision.contains(
            "val shared = EventConflictGuard.classify(existing.sharedFingerprint, currentFingerprint) " +
                "when (withGuestEdits(shared, account, provider, event, existing, localRowId)) {"
        ))
        val guests = body("private fun withGuestEdits(")
        // One without a record is a collision unless its guests are Proton's (review finding R11FIX-REV-1).
        assertTrue(guests, guests.contains(
            "if (shared != EventConflictGuard.Resolution.PERSONAL_ONLY || !organises) return shared " +
                "if (existing.guestFingerprint == null) { " +
                "return GuestBaseline.resolve(shared, guestEditNotRecorded(provider, account, event, existing, localRowId)) }"
        ))
        assertTrue(guests, guests.contains(
            "GuestBaseline.editedOnPhone(existing.guestFingerprint, guestBaselineOf(provider, account.name, localRowId), organises)"
        ))
        assertTrue(guests, guests.contains("return GuestBaseline.resolve(shared, edited)"))
        assertTrue(guests, guests.contains("val organises = event.isOrganizer != 0"))
        assertFalse(adapter.contains("suspend fun withGuestEdits(") || adapter.contains("suspend fun guestBaselineOf("))
    }

    @Test
    fun `an event without a record compares its guests with Proton's own list, every page of it`() {
        val check = body("private fun guestEditNotRecorded(")
        // Nothing of a subscribed or holiday calendar is ever sent, so there is no edit to lose and nothing to ask.
        val external = check.indexOf("val external = SyncPreferences.calendarExternalKey(account.name, existing.protonCalendarId)")
        val skipped = check.indexOf("if (PreferenceManager.getDefaultSharedPreferences(context).getBoolean(external, false)) return false")
        assertTrue(check, external >= 0 && skipped > external)
        assertTrue(squash(code(adapter)).contains("RangeTrimRunner.noteCalendarType(prefs, account.name, calendar.id, calendar.type != 0)"))
        // An update without an answer may have brought a guest to Proton whom nobody has invited yet.
        assertTrue(check, check.indexOf("val same = existing.updateSent == null && try {") > skipped)
        assertTrue(check, check.contains("val phone = readAttendeeEmailsOrNull(provider, rowId)?.let { RepairHold.guests(it, own) }"))
        assertTrue(check, check.contains("val listed = serverAttendeesOf(account, existing.protonCalendarId, event)"))
        // Rows, or a page of Proton's list, that could not be read: not known, so the user is asked. No list: no guests there.
        assertTrue(check, check.contains(
            "phone != null && GuestBaseline.areProtons( " +
                "phone, if (listed == null) emptySet() else listed.statusByToken.keys.takeUnless { listed.truncated }, own, " +
                "listOfNotNull(event.uid, existing.cachedUid) )"
        ))
        assertTrue(check, Regex("""\} catch \(e: Exception\) \{ SyncLog\.w\(.*\) false \}""").containsMatchIn(check))
        assertTrue(check, check.trimEnd().endsWith("return !same"))
        assertFalse(adapter.contains("suspend fun guestEditNotRecorded("))
        // Both looks at an edited row, the download's and the upload's, take it: they ask the same function.
        assertTrue(body("private fun changedPersonallyOnly(").contains(
            "return withGuestEdits(shared, account, provider, event, existing, rowId) == EventConflictGuard.Resolution.PERSONAL_ONLY"
        ))
    }

    @Test
    fun `every write and send of an organiser's event records the baseline, and one own set is used everywhere`() {
        val fetched = body("private fun buildFetchedMapping(")
        assertTrue(fetched, fetched.contains(
            "val guests = if (GuestBaseline.recorded(event.isOrganizer != 0, calInfo.type)) { " +
                "guestBaselineOf(provider, account.name, androidEventId) } else null"
        ))
        // Not the ones an app gave the event since the download wrote it (round 11).
        assertTrue(fetched, fetched.contains("guestFingerprint = guests.takeUnless { editedSince },"))
        // What the upload read and sent, never the rows as they are once Proton answered (round 11, EventAsRead).
        assertTrue(body("private fun buildUpdatedMapping(").contains(
            "guestFingerprint = read.guestFingerprint(guestOwnAddresses(existingMapping.accountName)),"
        ))
        assertTrue(body("private fun buildCreatedMapping(").contains(
            "guestFingerprint = read.guestFingerprint(guestOwnAddresses(account.name)),"
        ))
        assertTrue(body("private fun guestBaselineOf(").contains(
            "readAttendeeEmailsOrNull(provider, androidEventId)?.let { GuestBaseline.of(it, guestOwnAddresses(accountName)) }"
        ))
        assertTrue(body("private fun guestOwnAddresses(").contains("ownAddresses(keyManager.getAddressEmails(accountName), accountName)"))
        // An unchanged clean row of an organiser's event without one gets it once; a dirty row never (its guests may be the user's).
        val settle = body("private fun settleUnchangedMapping(")
        assertTrue(settle, settle.contains(
            "if (localId != null && localId !in locallyDirtyIds && existing.guestFingerprint == null && " +
                "GuestBaseline.recorded(event.isOrganizer != 0, calInfo.type) ) { " +
                "guestBaselineOf(provider, account.name, localId)?.takeUnless { editedByAnApp(provider, localId) }?.let { " +
                "runBlocking { calendarEventSyncDao.setGuestFingerprint(account.name, existing.protonEventId, it) }"
        ))
        // A reset row that was not written keeps the baseline last agreed on.
        val stamps = body("private fun stampsUnchangedReset(")
        assertTrue(stamps, stamps.contains(
            "guestsUnchanged = GuestBaseline.unchangedOnProton( existing.guestFingerprint, " +
                "GuestBaseline.of(CalendarMapper.attendeeEmails(vEvent), guestOwnAddresses(account.name)) )"
        ))
        assertTrue(stamps, stamps.contains("guestFingerprint = existing.guestFingerprint ?: fetched.guestFingerprint"))
    }
}
