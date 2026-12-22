package me.proton.sync.contacts

import ezvcard.VCard
import ezvcard.property.FormattedName
import ezvcard.property.StructuredName
import me.proton.sync.contacts.ContactsSyncAdapter.Companion.GroupDrift
import me.proton.sync.contacts.ContactsSyncAdapter.Companion.groupDrift
import me.proton.sync.contacts.ContactsSyncAdapter.Companion.labelKey
import me.proton.sync.db.entities.ContactSyncEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The test that decides what gets rewritten on somebody's Proton account.
 *
 * A false positive here strips a name a person typed, so the rule is deliberately narrow: it fires
 * only when the display name is an email address and the first and last name put back together
 * spell exactly that address, which is the fingerprint of Android's contacts provider having split
 * it. Everything else is left alone, including cases that merely look similar.
 */
class ContactNameRepairTest {

    private fun card(fn: String?, given: String? = null, family: String? = null,
                     middle: String? = null): VCard {
        val v = VCard()
        if (fn != null) v.formattedName = FormattedName(fn)
        if (given != null || family != null || middle != null) {
            v.structuredName = StructuredName().apply {
                this.given = given
                this.family = family
                if (middle != null) additionalNames.add(middle)
            }
        }
        return v
    }

    /** The shape the provider leaves behind: a domain split off as a surname. */
    @Test
    fun `a surname split off an email address is recognised`() {
        val found = ContactNameRepair.inventedName("id", card("someone@example.com", "someone@example", "com"))
        assertNotNull(found)
        assertEquals("someone@example.com", found!!.displayName)
        assertEquals("com", found.family)
    }

    /** The provider also rebuilds the display name with a space, so that form counts too. */
    @Test
    fun `the space-joined form is recognised`() {
        assertNotNull(ContactNameRepair.inventedName("id", card("app@example com", "app@example", "com")))
    }

    @Test
    fun `a real person is never touched`() {
        assertNull(ContactNameRepair.inventedName("id", card("Jane Doe", "Jane", "Doe")))
    }

    /**
     * The one that matters most. A person whose display name happens to be an address but whose
     * name was typed by hand does not reassemble into it, so it survives.
     */
    @Test
    fun `a typed name on an email-shaped contact is left alone`() {
        assertNull(ContactNameRepair.inventedName("id", card("jane.d@example.com", "Jane", "Doe")))
    }

    @Test
    fun `a contact with no structured name has nothing to repair`() {
        assertNull(ContactNameRepair.inventedName("id", card("app@example.com")))
    }

    @Test
    fun `a display name that is not an address is ignored`() {
        assertNull(ContactNameRepair.inventedName("id", card("Acme Ltd", "Acme", "Ltd")))
    }

    /** A middle name is more than the provider's two-way split, so it is somebody's own doing. */
    @Test
    fun `a middle name disqualifies the match`() {
        assertNull(
            ContactNameRepair.inventedName("id", card("a@example.com", given = "a@example", family = "com", middle = "X"))
        )
    }

    /**
     * The recomposed form, which is what a phone actually holds after the provider has been at it.
     * The repair has to recognise this one or the contacts most in need of it are the ones it skips.
     */
    @Test
    fun `the recomposed display name is recognised as a split`() {
        assertNotNull(
            ContactNameRepair.inventedName("id", card("app@example com", "app@example", "com"))
        )
    }

    @Test
    fun `half a structured name is not the split`() {
        assertNull(ContactNameRepair.inventedName("id", card("a@example.com", given = "a@example")))
        assertNull(ContactNameRepair.inventedName("id", card("a@example.com", family = "com")))
    }

    // ---- The sync record of a repaired contact (2.2.10) ----------------------------------------------------------------

    /** The record of a contact Proton has with the invented name, on the phone unless [raw] is null. */
    private fun record(lastModified: Long, raw: Long? = 7L) = ContactSyncEntity(
        accountName = "names@example.test", protonContactId = "c-1", androidRawContactId = raw, lastModified = lastModified,
        syncTag = "f|S|1|abc", serverFn = "a@example.com", serverHasN = 1, serverGiven = "a@example", serverFamily = "com",
        serverLabels = "g-1",
    )

    @Test
    fun `a repaired contact takes Proton's time of the repair and is written again on the phone`() {
        val after = ContactNameRepair.recordAfterRepair(record(1_500L), "a@example.com", before = 1_500L, after = 2_000L)
        // The next sync lists it at that time: a phone edit made before it is no edit on both sides.
        assertEquals(2_000L, after.lastModified)
        // No structured name on Proton any more, so the upload leaves out the one the phone's rows still hold.
        assertEquals(0, after.serverHasN)
        assertEquals("a@example.com", after.serverFn)
        // Fetched and written again by the next sync, whatever groups Proton lists, unless an edit waits on the phone. By a
        // mark of its own (R10-REV-4): its groups are not out of step, as an older version's group leaves them.
        assertEquals(ContactNameRepair.STALE_NAME, after.serverLabels)
        assertFalse(ContactNameRepair.STALE_NAME.all { it.isLetterOrDigit() || it in "-_=," })
        assertTrue(ContactNameRepair.STALE_NAME != ContactGroupLinks.STALE_GROUPS)
        assertEquals(GroupDrift.FETCH, groupDrift(labelKey(listOf("g-1")), after.serverLabels, edited = false))
        assertEquals(GroupDrift.NONE, groupDrift(labelKey(listOf("g-1")), after.serverLabels, edited = true))
        // Nothing else of the record changes.
        assertEquals(record(1_500L), after.copy(lastModified = 1_500L, serverHasN = 1, serverLabels = "g-1"))
    }

    @Test
    fun `a contact owed its groups as well keeps that mark, which brings it down too`() {
        val owed = record(1_500L).copy(serverLabels = ContactGroupLinks.STALE_GROUPS)
        val after = ContactNameRepair.recordAfterRepair(owed, "a@example.com", before = 1_500L, after = 2_000L)
        assertEquals(ContactGroupLinks.STALE_GROUPS to 2_000L, after.serverLabels to after.lastModified)
    }

    @Test
    fun `an edit's upload keeps the mark, as the phone's rows still hold the name it left out`() {
        val adapter = java.io.File("src/main/java/me/proton/sync/contacts/ContactsSyncAdapter.kt").readText()
        val recorded = adapter.substringAfter("private fun recordAfterUpload(").substringAfter(") = ContactSyncEntity(").substringBefore("\n    )")
        assertTrue(recorded, recorded.contains("serverLabels = mapping.serverLabels.takeIf { it == ContactNameRepair.STALE_NAME }"))
    }

    @Test
    fun `a record behind Proton, one off the phone and an answer without a time keep the next sync's download`() {
        // Behind Proton, or without the answer's time: the record stays before it, so the contact comes down.
        for (kept in listOf(
            ContactNameRepair.recordAfterRepair(record(1_000L), "a@example.com", before = 1_500L, after = 2_000L) to 1_000L,
            ContactNameRepair.recordAfterRepair(record(1_500L), "a@example.com", before = 1_500L, after = null) to 1_500L,
            // Kept off the phone by a rule: judged again, as the card a rule reads has changed.
            ContactNameRepair.recordAfterRepair(record(1_500L, raw = null), "a@example.com", before = 1_500L, after = 2_000L) to 1_500L,
        )) {
            assertEquals(kept.second, kept.first.lastModified)
            assertEquals("g-1", kept.first.serverLabels)
            assertEquals(0, kept.first.serverHasN)
        }
    }
}
