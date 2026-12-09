package me.proton.sync.calendar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** B-099: names Proton's own clients read, with the app's older ones as fallbacks. Made-up ids and addresses. */
class ProtonNamesFallbackTest {

    private fun member(email: String, name: String?, color: String?) =
        mapOf<String, Any?>("Email" to email, "Name" to name, "Color" to color).filterValues { it != null }

    @Test
    fun `a shared calendar is named and coloured after the user's own member`() {
        val body = mapOf<String, Any>(
            "CalendarSettings" to mapOf("Name" to "never read", "Color" to "#000000"),
            "Members" to listOf(member("owner@example.org", "Owner's name", "#111111"), member("Me@Example.org", "My name", "#222222"))
        )
        assertEquals("My name" to "#222222", bootstrapNameAndColor(body, setOf("me@example.org")))
    }

    @Test
    fun `without an own member the first name and colour any member has are taken`() {
        val body = mapOf<String, Any>("Members" to listOf(member("a@example.org", " ", null), member("b@example.org", "B", "#333333")))
        assertEquals("B" to "#333333", bootstrapNameAndColor(body, setOf("me@example.org")))
        assertEquals(null to null, bootstrapNameAndColor(mapOf("Members" to emptyList<Any>()), setOf("me@example.org")))
        assertEquals(null to null, bootstrapNameAndColor(null, emptySet()))
    }

    private fun answer(event: Map<String, Any>) = mapOf<String, Any>("Responses" to listOf(mapOf("Response" to mapOf("Event" to event))))

    @Test
    fun `an upload is stamped with LastEditTime, else ModifyTime, as a download is`() {
        assertEquals(1_700_000_000L, serverLastEditTime(answer(mapOf("LastEditTime" to 1.7e9, "ModifyTime" to 1.8e9))))
        assertEquals(1_800_000_000L, serverLastEditTime(answer(mapOf("ModifyTime" to 1.8e9))))
        assertEquals(1_800_000_000L, serverLastEditTime(answer(mapOf("LastEditTime" to 0.0, "ModifyTime" to 1.8e9))))
        assertNull(serverLastEditTime(answer(mapOf("ID" to "e"))))
        assertEquals(1_800_000_000L, serverModifyTime(answer(mapOf("LastEditTime" to 1.7e9, "ModifyTime" to 1.8e9))))
        assertNull(serverModifyTime(answer(mapOf("LastEditTime" to 1.7e9))))
    }

    @Test
    fun `an event's gate stamp is LastEditTime, ModifyTime only without it`() {
        val gson = com.google.gson.Gson()
        fun detail(times: String) = gson.fromJson(
            """{"ID":"e","CalendarID":"c","CreateTime":1,$times"StartTime":0,"EndTime":0,"FullDay":0,"UID":"u",""" +
                """"IsOrganizer":1,"SharedEvents":[],"CalendarEvents":[]}""",
            me.proton.sync.api.models.CalendarEventDetail::class.java
        )
        // Measured: a guest's answer moved ModifyTime 27 days past LastEditTime; the gate must not see it.
        assertEquals(1_790_010_405L, detail(""""LastEditTime":1790010405,"ModifyTime":1792368801,""").changeTime)
        assertEquals(1_792_368_801L, detail(""""ModifyTime":1792368801,""").changeTime)
        assertEquals(0L, detail("").changeTime)
    }

    /** The windowed fetch's MetaDataOnly listing carries ModifyTime alone (measured 2026-12-07). */
    @Test
    fun `the listing compares ModifyTime with its own stamp`() {
        // A listing with LastEditTime goes by the gate's stamp, as before.
        assertTrue(listingSaysChanged(200, 300, 100, 300))
        assertFalse(listingSaysChanged(100, 300, 100, null))
        // ModifyTime alone: its own stamp.
        assertTrue(listingSaysChanged(0, 300, 100, 200))
        assertFalse(listingSaysChanged(0, 300, 100, 300))
        // Not stamped yet: once.
        assertTrue(listingSaysChanged(0, 300, 100, null))
        // Neither time: changed.
        assertTrue(listingSaysChanged(0, 0, 100, 300))
    }
}
