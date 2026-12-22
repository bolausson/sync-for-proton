package me.proton.sync.contacts

import me.proton.sync.FullResyncRecord
import me.proton.sync.SyncPreferences
import me.proton.sync.contacts.ContactGroupLinks.PhoneGroup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What a Remote to Local full re-sync keeps of the phone's contact groups, and which groups take Proton's side under its
 * record (FullResyncContacts, B-092, 2.2.10). Made-up names and ids only.
 */
class FullResyncContactsTest {

    private fun group(rowId: Long, title: String?, sourceId: String? = "L$rowId", deleted: Boolean = false) =
        PhoneGroup(rowId, title, sourceId, syncedName = title, deleted = deleted, dirty = false)

    private fun record(direction: String, groups: Set<String>) =
        FullResyncRecord.Record(direction, "aaaaaaaaaaaaaaaa", 0, 0, FullResyncRecord.LIFETIME_MS, groups)

    @Test
    fun `a linked group is kept by its row and the hash of its title, a deleted one by its row, an unlinked one not at all`() {
        val state = FullResyncContacts.groupState(group(12, "Friends"))!!
        assertTrue(state, Regex("12:[0-9a-f]{8}").matches(state))
        assertTrue("no title in preferences", !state.contains("Friends"))
        assertEquals("12:d", FullResyncContacts.groupState(group(12, "Friends", deleted = true)))
        assertNull(FullResyncContacts.groupState(group(12, "Friends", sourceId = null)))
        assertNotEquals(state, FullResyncContacts.groupState(group(12, "Friends 2")))
        assertEquals(FullResyncContacts.groupState(group(12, null)), FullResyncContacts.groupState(group(12, "")))
        // Every state is one the record can store.
        val stored = FullResyncRecord.Record(SyncPreferences.FORCED_RESYNC_REMOTE_TO_LOCAL, "aaaaaaaaaaaaaaaa", 1, 1, 2,
            FullResyncContacts.groupSnapshot(listOf(group(12, "Friends"), group(13, "Work", deleted = true), group(14, "Local", sourceId = null))))
        assertEquals(2, stored.groups.size)
        assertEquals(stored, FullResyncRecord.decode(FullResyncRecord.encode(stored)))
    }

    @Test
    fun `only an open Remote to Local record takes Proton's side, for the groups still as it saw them`() {
        val before = listOf(group(1, "Friends"), group(2, "Work", deleted = true), group(3, "Family"))
        val snapshot = FullResyncContacts.groupSnapshot(before)
        val now = listOf(group(1, "Friends"), group(2, "Work", deleted = true), group(3, "Family", deleted = true), group(4, "New"))
        assertEquals(setOf(1L, 2L), FullResyncContacts.groupsTakingProtons(now, record(SyncPreferences.FORCED_RESYNC_REMOTE_TO_LOCAL, snapshot)))
        assertEquals(emptySet<Long>(), FullResyncContacts.groupsTakingProtons(now, record(SyncPreferences.FORCED_RESYNC_LOCAL_TO_REMOTE, snapshot)))
        assertEquals(emptySet<Long>(), FullResyncContacts.groupsTakingProtons(now, null))
        assertEquals(emptySet<Long>(), FullResyncContacts.groupsTakingProtons(now, record(SyncPreferences.FORCED_RESYNC_REMOTE_TO_LOCAL, emptySet())))
    }
}
