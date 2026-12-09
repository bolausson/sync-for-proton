package me.proton.sync.calendar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** [OrganizerLines]: the ORGANIZER line an upload writes (B-102). Made-up addresses only. */
class OrganizerLinesTest {

    private val own = setOf("owner@example.org", "alias@example.org")
    private val isOwn: (String) -> Boolean = { it.lowercase() in own }

    private fun decide(phone: String, userOwned: Boolean, guests: Boolean, proton: String?) =
        OrganizerLines.decide(phone, userOwned, guests, proton, isOwn)

    @Test
    fun `a personal event gets no organiser, whatever the phone row holds`() {
        // Proton's copy has none: Proton web writes none for an event without guests.
        assertEquals("", decide("owner@example.org", true, false, "").line)
        // A line an older version wrote (no CN) is dropped, which Proton web accepts.
        assertEquals("", decide("owner@example.org", true, false, "ORGANIZER:mailto:owner@example.org").line)
        // Not known: the phone's own organiser stands for Proton's.
        assertEquals("", decide("owner@example.org", true, false, null).line)
    }

    @Test
    fun `an event with guests gets the organiser with a CN`() {
        assertEquals(
            "ORGANIZER;CN=owner@example.org:mailto:owner@example.org",
            decide("owner@example.org", true, true, "").line
        )
        assertEquals(
            "ORGANIZER;CN=owner@example.org:mailto:owner@example.org",
            decide("owner@example.org", true, true, null).line
        )
    }

    @Test
    fun `Proton's own line goes back exactly as stored`() {
        val stored = "ORGANIZER;CN=\"Doe, Jane\":mailto:owner@example.org"
        val d = decide("owner@example.org", true, true, stored)
        assertEquals(stored, d.line)
        assertEquals("owner@example.org", d.organizer)
    }

    @Test
    fun `a stored line without a CN gets one, its address kept`() {
        assertEquals(
            "ORGANIZER;CN=owner@example.org:mailto:owner@example.org",
            decide("owner@example.org", true, true, "ORGANIZER:mailto:owner@example.org").line
        )
        // An empty CN counts as none: Proton web would rebuild it as the address.
        assertEquals(
            "ORGANIZER;CN=owner@example.org;X-ONE=1:mailto:owner@example.org",
            OrganizerLines.withCn("ORGANIZER;CN=\"\";X-ONE=1:mailto:owner@example.org", "owner@example.org")
        )
    }

    @Test
    fun `the organiser never switches between the user's own addresses`() {
        // Proton's organiser is another of the user's addresses than the calendar's: it stays.
        val d = decide("owner@example.org", true, true, "ORGANIZER;CN=Al:mailto:alias@example.org")
        assertEquals("ORGANIZER;CN=Al:mailto:alias@example.org", d.line)
        assertEquals("alias@example.org", d.organizer)
    }

    @Test
    fun `someone else's organiser is kept, also without guests`() {
        val imported = "ORGANIZER;CN=Sam Example:mailto:sam@example.net"
        assertEquals(imported, decide("sam@example.net", false, false, imported).line)
        assertEquals(imported, decide("sam@example.net", false, true, imported).line)
        // Without a CN it gets the address as one.
        assertEquals(
            "ORGANIZER;CN=sam@example.net:mailto:sam@example.net",
            decide("sam@example.net", false, false, "ORGANIZER:mailto:sam@example.net").line
        )
        // Not known: the phone row's organiser (the download wrote Proton's) is written, with a CN.
        assertEquals(
            "ORGANIZER;CN=sam@example.net:mailto:sam@example.net",
            decide("sam@example.net", false, false, null).line
        )
    }

    @Test
    fun `lines are read as content lines`() {
        assertEquals("owner@example.org", OrganizerLines.addressOf("ORGANIZER;CN=\"a:b;c\":MAILTO:owner@example.org"))
        assertEquals("a:b;c", OrganizerLines.cnOf("ORGANIZER;CN=\"a:b;c\":mailto:owner@example.org"))
        assertNull(OrganizerLines.cnOf("ORGANIZER:mailto:owner@example.org"))
        assertNull(OrganizerLines.addressOf("ORGANIZER;CN=x:mailto:"))
        assertNull(OrganizerLines.addressOf("ATTENDEE:mailto:owner@example.org"))
        assertEquals("ORGANIZER;CN=\"Doe, Jane\":mailto:a@example.org", OrganizerLines.build("a@example.org", "Doe, Jane"))
    }
}
