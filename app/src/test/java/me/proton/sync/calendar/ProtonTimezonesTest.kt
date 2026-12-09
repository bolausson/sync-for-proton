package me.proton.sync.calendar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ProtonTimezones.resolve] through [ICalUtils.normalizeTimezone], the way every upload calls it.
 *
 * Plain JVM tests have no Android ICU, so these exercise the tables and the zone links alone. On a phone ICU's
 * canonical id is tried first; it only ever adds answers (America/Nuuk, for one, comes back from ICU as
 * America/Godthab and so ends at Atlantic/Stanley, as on the web, where these tests see Proton's
 * America/Scoresbysund entry). The phone's answers are checked with the tz-resolve debug command.
 */
class ProtonTimezonesTest {

    private val zoneIds: List<String> by lazy {
        javaClass.getResource("/tz/android-zone-ids.txt")!!.readText().lines()
    }

    /** The ids Android offers as a device zone (before the "# alternatives" marker). */
    private val deviceZones: List<String> by lazy {
        zoneIds.takeWhile { it != "# alternatives" }.filter { it.isNotBlank() && !it.startsWith("#") }
    }

    /** The older ids Android lists as their alternatives. */
    private val alternativeIds: List<String> by lazy {
        zoneIds.dropWhile { it != "# alternatives" }.drop(1).filter { it.isNotBlank() && !it.startsWith("#") }
    }

    /** The same pairs as the web client's own test ('should return the supported canonical timezone for alias timezones'). */
    @Test
    fun `aliases resolve to the zone the web client resolves them to`() {
        val expected = mapOf(
            "Africa/Bujumbura" to "Africa/Maputo",
            "Africa/Freetown" to "Africa/Abidjan",
            "America/Antigua" to "America/Puerto_Rico",
            "America/Indianapolis" to "America/New_York",
            "Asia/Macao" to "Asia/Macau",
            "Asia/Istanbul" to "Europe/Istanbul",
            "Europe/Skopje" to "Europe/Belgrade",
            "GB-Eire" to "Europe/London",
        )
        for ((tz, zone) in expected) assertEquals(tz, zone, ICalUtils.normalizeTimezone(tz))
    }

    /** The web client's tests of zones its API does not accept yet, and of a deprecated one. */
    @Test
    fun `zones Proton does not accept yet go where the web client sends them`() {
        assertEquals("Pacific/Fakaofo", ICalUtils.normalizeTimezone("Pacific/Kanton"))
        assertEquals("Europe/Kiev", ICalUtils.normalizeTimezone("Europe/Kyiv"))
        assertEquals("America/Ojinaga", ICalUtils.normalizeTimezone("America/Ciudad_Juarez"))
        assertEquals("Australia/Hobart", ICalUtils.normalizeTimezone("Australia/Currie"))
        assertEquals("America/Punta_Arenas", ICalUtils.normalizeTimezone("America/Coyhaique"))
    }

    /**
     * Android's device zone for Slovakia, Croatia and the others is an id that ICU keeps as its own canonical id
     * and that is on none of Proton's tables; before the zone links these went up as UTC.
     */
    @Test
    fun `per-country device zones follow their tz link instead of going up as UTC`() {
        val expected = mapOf(
            "Europe/Bratislava" to "Europe/Prague",
            "Europe/Zagreb" to "Europe/Belgrade",
            "Europe/Ljubljana" to "Europe/Belgrade",
            "Europe/Sarajevo" to "Europe/Belgrade",
            "Europe/Podgorica" to "Europe/Belgrade",
            "Europe/Vaduz" to "Europe/Zurich",
            "Europe/Jersey" to "Europe/London",
            "Asia/Calcutta" to "Asia/Kolkata",
        )
        for ((tz, zone) in expected) assertEquals(tz, zone, ICalUtils.normalizeTimezone(tz))
    }

    @Test
    fun `no zone Android offers as a device zone goes up as UTC`() {
        assertTrue("the list is read", deviceZones.size > 400)
        val utc = deviceZones.filter { ICalUtils.normalizeTimezone(it) == "UTC" }
        assertEquals("device zones that go up as UTC", emptyList<String>(), utc)
    }

    @Test
    fun `no older id Android lists for a device zone goes up as UTC`() {
        assertTrue("the list is read", alternativeIds.size > 100)
        val utc = alternativeIds.filter { ICalUtils.normalizeTimezone(it) == "UTC" }
        assertEquals("alternative ids that go up as UTC", emptyList<String>(), utc)
    }

    /**
     * An alias that Proton's tables do not name gets exactly its target's answer, as the web client gives it
     * (the redirect when the target has one, else the target). For the UTC family (Zulu, GMT0, ...) that answer is
     * UTC: Proton's own table sends Etc/UTC to UTC.
     */
    @Test
    fun `an alias the tables do not name gets its target's answer`() {
        val aliases = ProtonTimezones.TZ_LINKS.filterKeys {
            it !in ProtonTimezones.SUPPORTED && it !in ProtonTimezones.UNSUPPORTED_LINKS
        }
        assertTrue("links are generated", aliases.size > 200)
        val wrong = aliases.mapNotNull { (alias, target) ->
            val webAnswer = ProtonTimezones.UNSUPPORTED_LINKS[target]
                ?: target.takeIf { it in ProtonTimezones.SUPPORTED } ?: "UTC"
            val answer = ProtonTimezones.resolve(alias)
            if (answer == webAnswer) null else "$alias: $answer, the web client $webAnswer"
        }
        assertEquals("aliases answered differently", emptyList<String>(), wrong)
        assertEquals("UTC", ProtonTimezones.resolve("Zulu"))
    }

    /** The UTC family and fixed offsets still collapse to UTC on purpose; the links do not change that. */
    @Test
    fun `the UTC family still goes up as UTC`() {
        for (tz in listOf("UTC", "Etc/UTC", "Etc/UCT", "Zulu", "GMT0", "Etc/GMT+5", "GMT+02:00")) {
            assertEquals(tz, "UTC", ICalUtils.normalizeTimezone(tz))
        }
    }

    /** MST keeps the deliberate override over Proton's list (see ProtonTimezones). */
    @Test
    fun `MST stays Arizona time`() {
        assertEquals("America/Phoenix", ICalUtils.normalizeTimezone("MST"))
    }
}
