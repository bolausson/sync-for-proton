package me.proton.sync.api

import me.proton.sync.api.GuestKeyChoice.FLAG_EMAIL_NO_ENCRYPT
import me.proton.sync.api.GuestKeyChoice.FLAG_NOT_COMPROMISED
import me.proton.sync.api.GuestKeyChoice.FLAG_NOT_OBSOLETE
import me.proton.sync.api.GuestKeyChoice.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2.2.10, review finding INV-6: which key a guest's invitation and their copy of a shared event are encrypted to, read
 * from `GET core/v4/keys/all` as Proton's web reads it. The cases follow WebClients' own tests of
 * getPublicKeysEmailHelper (packages/key-transparency/tests/getPublicKeysEmailHelper.test.ts) and of sortApiKeys. The
 * "keys" are made-up strings: [version] reads the version a real key would have from the text.
 */
class GuestKeyChoiceTest {

    private companion object {
        const val ACTIVE = FLAG_NOT_COMPROMISED or FLAG_NOT_OBSOLETE
        const val NO_MAIL = ACTIVE or FLAG_EMAIL_NO_ENCRYPT
    }

    /** What versionOf was asked about, to prove a key from outside Proton is never parsed. */
    private val parsed = mutableListOf<String>()

    private val version: (String) -> Int = { armored ->
        parsed += armored
        when {
            armored.startsWith("V6") -> 6
            armored.startsWith("V4") -> 4
            else -> 0
        }
    }

    /** One key entry as Gson hands it over inside a Map<String, Any>: numbers as Double. */
    private fun key(armored: String, flags: Int = ACTIVE, primary: Int? = 1, source: Int? = 0): Map<String, Any> =
        buildMap {
            put("PublicKey", armored)
            put("Flags", flags.toDouble())
            primary?.let { put("Primary", it.toDouble()) }
            source?.let { put("Source", it.toDouble()) }
        }

    private fun answer(
        address: List<Map<String, Any>>,
        unverified: List<Map<String, Any>>? = null,
        catchAll: List<Map<String, Any>>? = null,
        protonMx: Any? = false
    ): Map<String, Any?> = buildMap {
        put("Code", 1000.0)
        put("Address", mapOf("Keys" to address, "SignedKeyList" to null))
        put("Unverified", unverified?.let { mapOf("Keys" to it) })
        put("CatchAll", catchAll?.let { mapOf("Keys" to it) })
        put("ProtonMX", protonMx)
        put("Warnings", emptyList<String>())
    }

    private fun read(body: Map<String, Any?>): GuestKeyChoice.AllKeys {
        val all = GuestKeyChoice.parse(body, version)
        assertNotNull(all)
        return all!!
    }

    private fun armored(keys: List<GuestKeyChoice.ApiKey>) = keys.map { it.armored }

    // ---- who the guest is, for their email (the web's mail encryption case) ----

    @Test
    fun `a Proton guest's keys that take email are the ones chosen from`() {
        // As the web's test: a mix of a mail-capable key and one that refuses email.
        val guest = GuestKeyChoice.forMail(read(answer(listOf(key("V4-A"), key("V4-B", NO_MAIL)))))
        assertEquals(Kind.PROTON, guest.kind)
        assertEquals(listOf("V4-A"), armored(guest.keys))
        assertFalse(guest.catchAll)
    }

    @Test
    fun `a Proton address with end-to-end encryption off for mail gets its email as an outside guest`() {
        val guest = GuestKeyChoice.forMail(read(answer(listOf(key("V4-A", NO_MAIL)), protonMx = true)))
        assertEquals(Kind.PROTON_NOT_FOR_MAIL, guest.kind)
        assertTrue(guest.keys.isEmpty())
    }

    @Test
    fun `an outside account's own keys do not make a Proton guest, nor do keys published outside Proton`() {
        // An outside address of a Proton account (its keys refuse email, its domain does not receive at Proton), with a
        // WKD key: the web encrypts to the WKD key with PGP/MIME, the app sends it as to any outside guest.
        val outsideAccount = read(answer(listOf(key("V4-A", NO_MAIL)), unverified = listOf(key("V4-WKD", source = 1))))
        assertEquals(Kind.OUTSIDE, GuestKeyChoice.forMail(outsideAccount).kind)
        assertEquals(1, outsideAccount.outsideKeys)
        // An outside guest with WKD keys only.
        val wkd = read(answer(emptyList(), unverified = listOf(key("V6-WKD", source = 1), key("V4-KOO", source = 2))))
        assertEquals(Kind.OUTSIDE, GuestKeyChoice.forMail(wkd).kind)
        assertEquals(2, wkd.outsideKeys)
        // An ordinary outside guest.
        assertEquals(Kind.OUTSIDE, GuestKeyChoice.forMail(read(answer(emptyList()))).kind)
        // A key published outside Proton is never handed to the bridge: up to 2.2.9 the app never parsed one either.
        assertFalse(parsed.toString(), parsed.any { it.contains("WKD") || it.contains("KOO") })
    }

    @Test
    fun `unverified Proton keys, then catch-all keys, make a Proton guest when the address has none`() {
        val unverified = GuestKeyChoice.forMail(read(answer(emptyList(), unverified = listOf(key("V4-U"), key("V4-X", NO_MAIL)))))
        assertEquals(Kind.PROTON, unverified.kind)
        assertEquals(listOf("V4-U"), armored(unverified.keys))
        val catchAll = GuestKeyChoice.forMail(read(answer(emptyList(), catchAll = listOf(key("V4-C")))))
        assertEquals(Kind.PROTON, catchAll.kind)
        assertTrue(catchAll.catchAll)
        assertEquals(listOf("V4-C"), armored(catchAll.keys))
        // The address's own keys come first.
        val both = GuestKeyChoice.forMail(read(answer(listOf(key("V4-A")), unverified = listOf(key("V4-U")), catchAll = listOf(key("V4-C")))))
        assertEquals(listOf("V4-A"), armored(both.keys))
        // Keys refusing email on the address and no Proton MX: the later ways are still looked at, as the web does.
        val fallThrough = GuestKeyChoice.forMail(read(answer(listOf(key("V4-A", NO_MAIL)), catchAll = listOf(key("V4-C")))))
        assertEquals(Kind.PROTON, fallThrough.kind)
        assertEquals(listOf("V4-C"), armored(fallThrough.keys))
    }

    // ---- the second question for a shared event (includeInternalKeysWithE2EEDisabledForMail) ----

    @Test
    fun `for a shared event every key of a Proton address counts, those refusing email included`() {
        assertEquals(listOf("V4-A"), armored(GuestKeyChoice.forSharedEvent(read(answer(listOf(key("V4-A")), protonMx = true))).keys))
        // A mail-capable key and one that is not, Proton MX not set up: still Proton, with both keys.
        val badMx = GuestKeyChoice.forSharedEvent(read(answer(listOf(key("V4-A"), key("V4-B", NO_MAIL)))))
        assertEquals(Kind.PROTON, badMx.kind)
        assertEquals(listOf("V4-A", "V4-B"), armored(badMx.keys))
        // End-to-end encryption off for mail: what this question is asked for.
        val off = GuestKeyChoice.forSharedEvent(read(answer(listOf(key("V4-A", NO_MAIL), key("V6-A", NO_MAIL)), protonMx = 1.0)))
        assertEquals(Kind.PROTON, off.kind)
        assertEquals(listOf("V4-A", "V6-A"), armored(off.keys))
        // An outside account's own keys are ignored here too.
        val outside = read(answer(listOf(key("V4-A", NO_MAIL)), unverified = listOf(key("V4-WKD", source = 1))))
        assertEquals(Kind.OUTSIDE, GuestKeyChoice.forSharedEvent(outside).kind)
    }

    // ---- which key: the web's order ----

    @Test
    fun `a post-quantum guest's email goes to their v6 key, the second question's to their v4 key`() {
        // Proton lists a post-quantum address's v4 key first, both primary (the opt-in of 2026-12-18).
        val keys = GuestKeyChoice.forMail(read(answer(listOf(key("V4-P"), key("V6-P"))))).keys
        assertEquals(listOf("V6-P", "V4-P"), armored(GuestKeyChoice.candidates(keys, preferV6 = true)))
        assertEquals(listOf("V4-P", "V6-P"), armored(GuestKeyChoice.candidates(keys, preferV6 = false)))
        // Listed the other way round: the same choice.
        val swapped = GuestKeyChoice.forMail(read(answer(listOf(key("V6-P"), key("V4-P"))))).keys
        assertEquals(listOf("V6-P", "V4-P"), armored(GuestKeyChoice.candidates(swapped, preferV6 = true)))
    }

    @Test
    fun `a v6 key that is not primary never goes before a primary v4 key`() {
        // WebClients sortApiKeys: "a non-primary v6 key should NOT take precedence over a primary v4 key".
        val keys = read(answer(listOf(key("V6-OLD", primary = 0), key("V4-P"), key("V4-OLD", primary = null)))).address
        assertEquals(listOf("V4-P", "V6-OLD", "V4-OLD"), armored(GuestKeyChoice.candidates(keys, preferV6 = true)))
        assertEquals(listOf("V4-P", "V4-OLD", "V6-OLD"), armored(GuestKeyChoice.candidates(keys, preferV6 = false)))
    }

    @Test
    fun `a compromised or obsolete key is never encrypted to, primary or not`() {
        val keys = read(answer(listOf(
            key("V6-COMPROMISED", FLAG_NOT_OBSOLETE),
            key("V4-OBSOLETE", FLAG_NOT_COMPROMISED),
            key("V4-NOFLAGS", 0),
            key("V4-SPARE", primary = 0)
        ))).address
        // The web's first key would be the spare one here: unusable keys sort after every usable one.
        assertEquals(listOf("V4-SPARE"), armored(GuestKeyChoice.candidates(keys, preferV6 = true)))
        // None usable: the web refuses the guest (PRIMARY_CANNOT_SEND).
        assertTrue(GuestKeyChoice.candidates(keys.take(3), preferV6 = true).isEmpty())
        // Keys with no Flags at all read as 0: neither trusted nor encrypted to, as the web's bit tests read them.
        val noFlags = GuestKeyChoice.parse(mapOf("Address" to mapOf("Keys" to listOf(mapOf("PublicKey" to "V4-N", "Primary" to 1.0)))), version)!!
        assertTrue(GuestKeyChoice.candidates(noFlags.address, preferV6 = true).isEmpty())
    }

    /**
     * WebClients' own case (packages/shared/tests/keys/publicKeys.spec.ts, "sort keys as expected - with v6 keys"), its
     * untrusted keys: the app pins no contact keys, so every key is untrusted to it. The web's order there, with the
     * compromised and obsolete keys after the usable ones, which the app never encrypts to.
     */
    @Test
    fun `the web's own sortApiKeys case gives the web's order`() {
        val keys = read(answer(listOf(
            key("V4-obsoleteCompromised", 0, primary = 0),
            key("V4-notObsoleteCompromised", FLAG_NOT_OBSOLETE, primary = 0),
            key("V4-notObsoleteNotCompromisedPrimary", ACTIVE, primary = 1),
            key("V4-obsoleteNotCompromised", FLAG_NOT_COMPROMISED, primary = 0),
            key("V6-notObsoleteNotCompromisedPrimary", ACTIVE, primary = 1),
            key("V6-notObsoleteNotCompromised", ACTIVE, primary = 0)
        ))).address
        assertEquals(
            listOf("V6-notObsoleteNotCompromisedPrimary", "V4-notObsoleteNotCompromisedPrimary", "V6-notObsoleteNotCompromised"),
            armored(GuestKeyChoice.candidates(keys, preferV6 = true))
        )
        assertEquals(
            listOf("V4-notObsoleteNotCompromisedPrimary", "V6-notObsoleteNotCompromisedPrimary", "V6-notObsoleteNotCompromised"),
            armored(GuestKeyChoice.candidates(keys, preferV6 = false))
        )
    }

    @Test
    fun `keys of equal rank keep the order Proton lists them in`() {
        val keys = read(answer(listOf(key("V4-1"), key("V4-2"), key("V4-3")))).address
        assertEquals(listOf("V4-1", "V4-2", "V4-3"), armored(GuestKeyChoice.candidates(keys, preferV6 = true)))
    }

    // ---- reading the answer ----

    @Test
    fun `a key this phone cannot read is left out and counted, as the web leaves out a key it cannot import`() {
        val all = read(answer(listOf(key("UNREADABLE-A"), key("V4-A")), catchAll = listOf(key("UNREADABLE-C"))))
        assertEquals(listOf("V4-A"), armored(all.address))
        assertTrue(all.catchAll.isEmpty())
        assertEquals(2, all.unreadable)
        // Only unreadable keys on the address: nothing to choose from, and so no Proton guest by the address's keys.
        val none = read(answer(listOf(key("UNREADABLE-A"))))
        assertEquals(Kind.OUTSIDE, GuestKeyChoice.forMail(none).kind)
    }

    @Test
    fun `an answer without the address's keys is not understood`() {
        assertNull(GuestKeyChoice.parse(null, version))
        assertNull(GuestKeyChoice.parse(mapOf("Code" to 1000.0), version))
        assertNull(GuestKeyChoice.parse(mapOf("Address" to mapOf("SignedKeyList" to null)), version))
        assertNull(GuestKeyChoice.parse(mapOf("Address" to "not an object"), version))
        // The older route's shape is not this route's either.
        assertNull(GuestKeyChoice.parse(mapOf("Keys" to listOf(key("V4-A")), "RecipientType" to 1.0), version))
        // Everything but Address may be missing.
        val bare = GuestKeyChoice.parse(mapOf("Address" to mapOf("Keys" to emptyList<Any>())), version)!!
        assertTrue(bare.address.isEmpty() && bare.catchAll.isEmpty() && bare.unverified.isEmpty())
        assertFalse(bare.protonMx)
        assertEquals(0, bare.outsideKeys)
        assertEquals(0, bare.unreadable)
    }

    @Test
    fun `address key entries that all carry no key are not understood either, and an entry without a key is counted`() {
        // Review finding CG-2: a renamed or missing PublicKey. Before, such entries were dropped uncounted, so the answer
        // read as an outside address and the older route was never asked (calendar.GuestKeyLookup asks it for null).
        fun address(vararg keys: Any?) = mapOf("Address" to mapOf("Keys" to keys.toList()), "ProtonMX" to true)
        assertNull(GuestKeyChoice.parse(address(mapOf("Key" to "V4-A", "Flags" to 3.0, "Primary" to 1.0)), version))
        assertNull(GuestKeyChoice.parse(address(mapOf("PublicKey" to " ", "Flags" to 3.0), mapOf("Flags" to 3.0)), version))
        assertNull(GuestKeyChoice.parse(address("V4-A as a bare string", null), version))
        assertTrue(parsed.toString(), parsed.isEmpty())
        // One entry with a key is enough to read the answer: this phone cannot read that key, and both are counted.
        val unreadableToo = GuestKeyChoice.parse(address(mapOf("Flags" to 3.0), key("UNREADABLE-A")), version)!!
        assertTrue(unreadableToo.address.isEmpty())
        assertEquals(2, unreadableToo.unreadable)
        assertEquals(Kind.OUTSIDE, GuestKeyChoice.forMail(unreadableToo).kind)
        // Catch-all entries and Proton's unverified entries without a key are counted as well; an entry published
        // outside Proton is still never read, only counted as such.
        val elsewhere = read(answer(
            emptyList(),
            unverified = listOf(mapOf("Flags" to 3.0, "Source" to 0.0), mapOf("Flags" to 3.0, "Source" to 1.0)),
            catchAll = listOf(mapOf("Flags" to 3.0))
        ))
        assertEquals(2, elsewhere.unreadable)
        assertEquals(1, elsewhere.outsideKeys)
        assertEquals(Kind.OUTSIDE, GuestKeyChoice.forMail(elsewhere).kind)
    }

    @Test
    fun `entries without a key, and Primary and ProtonMX in either JSON form, are read as Proton sends them`() {
        val all = read(answer(
            listOf(mapOf("Flags" to 3.0), mapOf("PublicKey" to "", "Flags" to 3.0), key("V4-A", primary = 0), mapOf("PublicKey" to "V6-B", "Flags" to 3.0, "Primary" to true)),
            protonMx = true
        ))
        assertEquals(listOf("V4-A", "V6-B"), armored(all.address))
        assertEquals(listOf(false, true), all.address.map { it.primary })
        // The two entries without a key are counted, so a warning can name them (review finding CG-2): before, uncounted.
        assertEquals(2, all.unreadable)
        assertTrue(all.protonMx)
        assertTrue(read(answer(emptyList(), protonMx = 1.0)).protonMx)
        assertFalse(read(answer(emptyList(), protonMx = null)).protonMx)
        // An unverified key without a Source is not Proton's: the web's getInternalKeys asks for Source 0 exactly.
        val noSource = read(answer(emptyList(), unverified = listOf(key("V4-U", source = null))))
        assertTrue(noSource.unverified.isEmpty())
        assertEquals(1, noSource.outsideKeys)
    }
}
