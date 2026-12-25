package me.proton.sync.crypto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A key that finishes unlocking while its account is removed goes in no ring (2.2.10, B-120 review F6). Through the first
 * B-120 round any key made the account ring when there was none, so an address or calendar key that finished unlocking
 * after a sign-out made a new ring of the removed account, passed the calendar's "signed out meanwhile" check, and stayed
 * in memory, unwiped, until the app ended; the address signing rings and the user key's slot had no such check at all.
 * Now only the user key's unlock makes the account ring, and every other ring of the account is placed under a lock that
 * KeyManager.clearKeyRing empties it with, after it dropped the account ring, and only while the account ring is there.
 * The bridge cannot run in a JVM test, so this pins the shape of the code.
 *
 * And clearKeyRing drops only the account's own keys (2.2.10, from the round 6 sign-in fixes; AccountKeyNames): every key
 * "<name>:..." went until then, so clearing "work" (its removal, its rename, the accounts listener's sweep of a sign-in
 * typed "work") closed the address and calendar rings of an account called "work:team" too, and clearing "work:cal"
 * closed the calendar rings of "work". Made-up names only.
 */
class KeyRingSignOutTest {

    private val keys = File("src/main/java/me/proton/sync/crypto/KeyManager.kt").readText().replace("\r\n", "\n")

    /** [text] without comment lines, its whitespace runs made one space. */
    private fun code(text: String) = text.lines()
        .filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
        .joinToString(" ").replace(Regex("\\s+"), " ")

    /** The code of the KeyManager function that starts with [signature], up to its closing brace at four spaces. */
    private fun body(signature: String): String {
        assertTrue("$signature not found", keys.contains(signature))
        return code(keys.substringAfter(signature).substringBefore("\n    }\n"))
    }

    @Test
    fun `only the user key's unlock makes the account ring, and a key added meanwhile to a ring a sign-out took is not marked`() {
        val add = body("private fun addKeyToGoRing(")
        assertTrue(add, add.contains("kind: String, mayCreate: Boolean = false): Boolean {"))
        assertTrue(add, add.contains("if (existing == null && !mayCreate) {"))
        assertTrue(add, add.substringAfter("if (existing == null && !mayCreate) {").substringBefore("}").contains("return false"))
        // clearKeyRing takes no lock there: a mark set while it ran is taken back, the key reported as not in a ring.
        assertTrue(add, add.contains(
            "val now = goKeyRings[accountName] if (now == null || (existing != null && now !== existing)) { goRingKeysAdded.remove(mark)"
        ))
        val all = code(keys)
        assertEquals(all, 1, Regex("mayCreate = true").findAll(all).count())
        assertTrue(body("fun unlockUserKeyWithMailboxPassword(").contains(
            "addKeyToGoRing(accountName, armoredPrivateKey, String(mailboxPassword), \"user\", mayCreate = true)"
        ))
        // The other kinds go into a ring that is there.
        assertTrue(all, all.contains("addKeyToGoRing(accountName, addressKey.privateKey, passphrase, \"address\")"))
        assertTrue(all, all.contains("addKeyToGoRing(accountName, armoredCalendarKey, passphrase, \"calendar\")"))
    }

    @Test
    fun `every other ring of an account is placed under its lock and only while the account ring is there`() {
        // The user key's write ring, at the unlock and when the key cards are written with changes.
        val unlock = body("fun unlockUserKeyWithMailboxPassword(")
        assertTrue(unlock, unlock.contains(
            "val kept = synchronized(goUserRings) { if (goKeyRings.containsKey(accountName) && !goUserRings.containsKey(accountName)) " +
                "{ goUserRings[accountName] = opened"
        ))
        assertTrue(unlock, unlock.contains("if (!kept) opened.close()"))
        val writes = body("fun useUserKeyForWrites(")
        assertTrue(writes, writes.contains(
            "val placed = synchronized(goUserRings) { goKeyRings.containsKey(accountName).also { open -> if (open) { " +
                "replaced = goUserRings[accountName] goUserRings[accountName] = ring"
        ))
        assertTrue(writes, writes.contains("if (!placed) { ring.close()"))
        // The address signing rings and their slots.
        val address = body("fun unlockAddressKeysWithMailboxPassword(")
        assertTrue(address, address.contains("val placed = synchronized(goAddressRings) { if (!goKeyRings.containsKey(accountName)) { false } else {"))
        val placedBlock = address.substringAfter("val placed = synchronized(goAddressRings) {").substringBefore("if (!placed) {")
        for (install in listOf(
            "goAddressSigningRingsByKey[ringKey] = built", "goAddressRings[slot] = signingRing", "goAddressEncryptionRings[slot] = signingRing",
            "goAddressEmails.getOrPut(accountName)", "val defaultSlot = accountSlot(accountName)", "goAddressRings[defaultSlot] = signingRing"
        )) {
            assertTrue(install, placedBlock.contains(install))
        }
        // The contact card check ring (review F8) and the calendar rings, as before.
        assertTrue(body("private fun addCardCheckKey(").contains("synchronized(goCardCheckRings) { if (!goKeyRings.containsKey(accountName)"))
        val calendar = body("fun unlockCalendarKey(")
        assertTrue(calendar, calendar.contains("synchronized(goCalendarRings) { if (!goKeyRings.containsKey(accountName)) {"))
        // Nowhere else is any of them written.
        val all = code(keys)
        for ((write, count) in listOf(
            "goUserRings[accountName] = " to 2, "goAddressSigningRingsByKey[ringKey] = " to 1, "goAddressRings[slot] = " to 1,
            "goAddressRings[defaultSlot] = " to 1, "goAddressEncryptionRings[slot] = " to 1, "goCardCheckRings[accountName] = " to 1,
            "goCalendarRings.put(" to 1
        )) {
            assertEquals(write, count, Regex(Regex.escape(write)).findAll(all).count())
        }
    }

    @Test
    fun `the write ring a new primary user key replaces is closed, after the lock, and only once it is out of the slot`() {
        // KEY-WRITE-RING-LEAK (the third B-120 review): it was left to the garbage collector, which frees a key without
        // wiping it, and nothing else held it, so not even a sign-out wiped it. The bridge defers the wipe while an
        // operation runs on the ring (B-113), so closing it is safe.
        val writes = body("fun useUserKeyForWrites(")
        assertTrue(writes, writes.contains("var replaced: bridge.KeyRing? = null"))
        val placed = writes.indexOf("val placed = synchronized(goUserRings) {")
        val discarded = writes.indexOf("if (!placed) { ring.close()")
        val closed = writes.indexOf("replaced?.close()")
        assertTrue(writes, placed in 0 until discarded && discarded < closed)
        // Taken out under the lock, closed outside it, so no lock is held while the bridge is called.
        val lockBody = writes.substring(placed, writes.indexOf("if (!placed) {"))
        assertFalse(lockBody, lockBody.contains(".close()"))
        assertEquals(writes, 1, Regex(Regex.escape("replaced?.close()")).findAll(writes).count())
        // The unlock fills only an empty slot, so it replaces nothing; the ring it opened only to check is closed.
        val unlock = body("fun unlockUserKeyWithMailboxPassword(")
        assertTrue(unlock, unlock.contains("!goUserRings.containsKey(accountName)"))
        assertTrue(unlock, unlock.contains("if (!kept) opened.close()"))
    }

    @Test
    fun `a sign-out drops the account ring first, then empties each part under the lock its installs take`() {
        val clear = body("fun clearKeyRing(accountName: String) {")
        val own = "AccountKeyNames.owns(it, accountName, AccountKeyNames.Shape"
        val order = listOf(
            "goKeyRings.remove(accountName)?.close()",
            "synchronized(goUserRings) { goUserRings.remove(accountName)?.close() goUserRingKeys.remove(accountName) }",
            "synchronized(goCardCheckRings) { goCardCheckRings.remove(accountName)?.close() goKeysWithNewUserId.remove(accountName) val others = otherAccountNames(accountName) " +
                "goCardCheckKeysAdded.removeAll { $own.MARK, others) } }",
            "synchronized(goAddressRings) { val others = otherAccountNames(accountName) goAddressEmails.remove(accountName) goDecryptOnlyAddressKeys.remove(accountName)",
            "synchronized(goCalendarRings) { val others = otherAccountNames(accountName)",
            "val others = otherAccountNames(accountName) goRingKeysAdded.removeAll { $own.MARK, others) }",
        ).map { part -> clear.indexOf(part).also { assertTrue("$part in $clear", it >= 0) } }
        assertEquals(order.sorted(), order)
        // The address claims go with the address rings, under their lock.
        val address = clear.substringAfter("synchronized(goAddressRings) {").substringBefore("addressRings.forEach { it.close() }")
        assertTrue(address, address.contains("goAddressSigningRingsAdded.removeAll { $own.ADDRESS_KEY, others) }"))
        // And clearAll drops the card check rings too.
        val all = body("fun clearAll() {")
        assertTrue(all, all.contains("goCardCheckRings.values.forEach { it.close() }"))
        assertTrue(all, all.contains("goCardCheckRings.clear(); goCardCheckKeysAdded.clear() goKeysWithNewUserId.clear(); addressKeysNotSigned.clear(); goDecryptOnlyAddressKeys.clear()"))
        assertFalse(all, all.contains("synchronized("))
    }

    // ---- Only the account's own keys (AccountKeyNames) ----

    private val names = AccountKeyNames
    private val mark = AccountKeyNames.Shape.MARK
    private val slot = AccountKeyNames.Shape.ACCOUNT_OR_ADDRESS
    private val ownCopies = AccountKeyNames.Shape.ADDRESS
    private val addressKey = AccountKeyNames.Shape.ADDRESS_KEY
    private val calendar = AccountKeyNames.Shape.CALENDAR

    @Test
    fun `clearing an account leaves the keys of one whose name starts with its own and a colon`() {
        // The round 7 case: "work" and "work:team"; every key of "work:team" starts with "work:".
        val others = setOf("work:team")
        for ((key, shape) in listOf(
            "work:team:-1234" to mark, "work:team:" to slot, "work:team:me@example.test" to slot,
            "work:team:me@example.test" to ownCopies, "work:team:me@example.test:5678" to addressKey,
            "work:team:cal:madeUpCalendarId==" to calendar,
        )) {
            assertFalse("$key ($shape) is not work's", names.owns(key, "work", shape, others))
            assertTrue("$key ($shape) is work:team's", names.owns(key, "work:team", shape, setOf("work")))
        }
        // And "work" keeps losing its own, whatever the other is called.
        for ((key, shape) in listOf(
            "work:-1234" to mark, "work:" to slot, "work:me@example.test" to slot, "work:me@example.test" to ownCopies,
            "work:me@example.test:5678" to addressKey, "work:cal:madeUpCalendarId==" to calendar,
        )) {
            assertTrue("$key ($shape) is work's", names.owns(key, "work", shape, others))
            assertFalse("$key ($shape) is not work:team's", names.owns(key, "work:team", shape, setOf("work")))
        }
    }

    @Test
    fun `clearing an account named with a colon leaves the keys of the account its name starts with`() {
        // "work:cal": the calendar rings of "work" ("work:cal:<id>") start with "work:cal:".
        assertFalse(names.owns("work:cal:madeUpCalendarId==", "work:cal", calendar, setOf("work")))
        assertTrue(names.owns("work:cal:cal:madeUpCalendarId==", "work:cal", calendar, setOf("work")))
        assertTrue(names.owns("work:cal:madeUpCalendarId==", "work", calendar, setOf("work:cal")))
        // "work:-1234": a mark of "work" is that name, and stays "work"'s.
        assertFalse(names.owns("work:-1234", "work:-1234", mark, setOf("work")))
        assertTrue(names.owns("work:-1234", "work", mark, setOf("work:-1234")))
        assertTrue(names.owns("work:-1234:-1234", "work:-1234", mark, setOf("work")))
    }

    @Test
    fun `without a name holding a colon every key of the name and a colon is the account's, as before`() {
        val others = setOf("workshop", "my work", "Work")
        for ((key, shape) in listOf(
            "work:1" to mark, "work:" to slot, "work:a@example.test" to slot, "work:a@example.test" to ownCopies,
            "work:null:-9" to addressKey, "work:cal:id_with-dash==" to calendar,
        )) {
            assertTrue("$key ($shape)", names.owns(key, "work", shape, others))
            assertEquals(key, "work", names.ownerOf(key, shape, others + "work"))
        }
        // A key of no shape this app writes still goes with the name it starts with.
        assertTrue(names.owns("work:something:else:entirely", "work", calendar, others))
        // Another account's keys never.
        assertFalse(names.owns("workshop:cal:x", "work", calendar, others))
        assertFalse(names.owns("Work:1", "work", mark, others))
        // The bare name is no key this rule clears (the maps keyed by it alone are cleared by the exact name), not even the
        // account-level signing slot since review finding R7-ACC-REV-3: "work:".
        assertFalse(names.owns("work", "work", mark, others))
        assertFalse(names.owns("work", "work", slot, others))
        assertTrue(names.owns("work:", "work", slot, others))
        assertEquals(null, names.ownerOf("other:1", mark, setOf("work")))
    }

    @Test
    fun `an address slot is never another account's account-level slot`() {
        // Review finding R7-ACC-REV-3: the account-level slot was the bare name until then, so the address b@x of an account
        // "a" signed from "a:b@x", the account-level slot of an account called "a:b@x". The two took the slot from each
        // other, and clearing one closed a ring the other still signed with (an account-level ring left closed while
        // hasAddressKeys said the keys were there, or a's own ring for b@x, which a's claim kept from being built again).
        // The account-level slot is the name and a colon now, which no address slot can be.
        val both = setOf("a", "a:b@x")
        assertEquals("a", names.ownerOf("a:b@x", slot, both))
        assertEquals("a:b@x", names.ownerOf("a:b@x:", slot, both))
        assertEquals("a", names.ownerOf("a:", slot, both))
        assertEquals("a:b@x", names.ownerOf("a:b@x:c@y", slot, both))
        assertTrue(names.owns("a:b@x", "a", slot, setOf("a:b@x")))
        assertFalse(names.owns("a:b@x:", "a", slot, setOf("a:b@x")))
        assertTrue(names.owns("a:b@x:", "a:b@x", slot, setOf("a")))
        assertFalse(names.owns("a:b@x", "a:b@x", slot, setOf("a")))
        // Its other rings are told apart by their shape.
        assertEquals("a", names.ownerOf("a:b@x:42", addressKey, both))
        assertEquals("a:b@x", names.ownerOf("a:b@x:c@y:42", addressKey, both))
        // KeyManager writes and reads the account-level slot through accountSlot only, and never under the bare name.
        assertTrue(keys.contains("private fun accountSlot(accountName: String): String = \"\$accountName:\""))
        val all = code(keys)
        assertFalse(all, all.contains("goAddressRings[accountName]"))
        assertFalse(all, all.contains("goAddressRings.containsKey(accountName)"))
        assertEquals(all, 3, Regex(Regex.escape("goAddressRings[accountSlot(accountName)]")).findAll(all).count())
        assertTrue(all, all.contains("fun hasAddressKeys(accountName: String): Boolean = goAddressRings.containsKey(accountSlot(accountName))"))
    }

    @Test
    fun `calendar key bookkeeping forgets only the account's own`() {
        val s = CalendarKeySelection()
        s.recordUnlocked("work:1111", "work:cal:C1", isPrimary = true, tookRing = true)
        s.recordUnlocked("work:team:2222", "work:team:cal:C2", isPrimary = true, tookRing = true)
        s.clearAccount("work", setOf("work:team"))
        assertFalse(s.isSettled("work:1111", "work:cal:C1", isPrimary = true, slotHasRing = true))
        assertTrue(s.isSettled("work:team:2222", "work:team:cal:C2", isPrimary = true, slotHasRing = true))
        // The other way round: the account named with a colon leaves the calendar of the one its name starts with.
        val t = CalendarKeySelection()
        t.recordUnlocked("work:3333", "work:cal:C3", isPrimary = true, tookRing = true)
        t.clearAccount("work:cal", setOf("work"))
        assertTrue(t.isSettled("work:3333", "work:cal:C3", isPrimary = true, slotHasRing = true))
    }

    @Test
    fun `every key filter of a sign-out goes by the owner rule, with the names read under its lock`() {
        val clear = body("fun clearKeyRing(accountName: String) {")
        assertFalse(clear, clear.contains("startsWith("))
        for ((map, shape) in listOf(
            "goCardCheckKeysAdded.removeAll" to "MARK", "goAddressRings.keys.filter" to "ACCOUNT_OR_ADDRESS",
            "goAddressSigningRingsByKey.keys.filter" to "ADDRESS_KEY", "goAddressEncryptionRings.keys.filter" to "ADDRESS",
            "goAddressSigningRingsAdded.removeAll" to "ADDRESS_KEY", "goCalendarRings.keys.filter" to "CALENDAR",
            "goRingKeysAdded.removeAll" to "MARK",
            // 2.2.12 (B-028)
            "goAddressKeyParts.keys.removeAll" to "ADDRESS_KEY", "refusedCalendarKeys.keys.removeAll" to "CALENDAR", "readingCalendarKeys.keys.removeAll" to "MARK",
        )) {
            assertTrue("$map by $shape", clear.contains("$map { AccountKeyNames.owns(it, accountName, AccountKeyNames.Shape.$shape, others) }"))
        }
        assertTrue(clear, clear.contains("calendarKeySelection.clearAccount(accountName, others)"))
        assertTrue(clear, clear.contains("goUnusableAddresses.remove(accountName)"))
        val all = body("fun clearAll(")
        for (map in listOf("goAddressKeyParts", "goUnusableAddresses", "refusedCalendarKeys", "readingCalendarKeys")) assertTrue(map, all.contains("$map.clear()"))
        assertEquals(clear, 4, Regex(Regex.escape("val others = otherAccountNames(accountName)")).findAll(clear).count())
        assertTrue(body("private fun otherAccountNames(").contains("Set<String> = accountNames() - accountName"))
        // The calendar passphrase check takes the account's own address keys only.
        val check = body("private fun checkPassphraseSignature(")
        assertTrue(check, check.contains("val others = otherAccountNames(accountName) val addressRings = goAddressSigningRingsByKey.entries " +
            ".filter { AccountKeyNames.owns(it.key, accountName, AccountKeyNames.Shape.ADDRESS_KEY, others) }.map { it.value }"))
        // No other filter of the maps by a bare prefix in KeyManager, nor in the calendar key bookkeeping.
        assertFalse(code(keys).contains("startsWith(\"\$accountName:\")"))
        val selection = File("src/main/java/me/proton/sync/crypto/CalendarKeySelection.kt").readText()
        assertFalse(selection, code(selection).contains("startsWith("))
    }
}
