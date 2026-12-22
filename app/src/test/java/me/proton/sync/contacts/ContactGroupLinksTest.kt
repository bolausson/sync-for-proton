package me.proton.sync.contacts

import me.proton.sync.contacts.ContactGroupLinks.Label
import me.proton.sync.contacts.ContactGroupLinks.NameStep
import me.proton.sync.contacts.ContactGroupLinks.PhoneGroup
import me.proton.sync.contacts.ContactsSyncAdapter.Companion.GroupDrift
import me.proton.sync.contacts.ContactsSyncAdapter.Companion.groupDrift
import me.proton.sync.contacts.ContactsSyncAdapter.Companion.labelKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B-111 (2.2.10): the phone's contact groups are linked to Proton's labels by id (Groups.SOURCE_ID), so a group deleted
 * in Proton web leaves the phone, a group made on the phone and not on Proton yet stays, and names go both ways. Through
 * 2.2.9 groups were matched by name alone (findOrCreateGroup), which also deleted on Proton a label made in Proton web
 * under the name of a group deleted on the phone, at every sync. Made-up names and ids only.
 */
class ContactGroupLinksTest {

    private val friends = Label("L1", "Friends", "#1A2B3C")
    private val work = Label("L2", "Work", "#3C2B1A")

    private fun linked(rowId: Long, label: Label, title: String = label.name, synced: String? = label.name, dirty: Boolean = false) =
        PhoneGroup(rowId, title, label.id, synced, deleted = false, dirty = dirty)

    private fun legacy(rowId: Long, title: String, dirty: Boolean = false, deleted: Boolean = false, visible: Boolean = true) =
        PhoneGroup(rowId, title, sourceId = null, syncedName = null, deleted = deleted, dirty = dirty, visible = visible)

    // ---- Links ---------------------------------------------------------------------------------------------------------

    @Test
    fun `a linked group stays linked by its id, whatever the names say`() {
        val plan = ContactGroupLinks.plan(listOf(friends, work), listOf(linked(5, friends), linked(6, work)), remoteWins = false)
        assertEquals(mapOf("L1" to 5L, "L2" to 6L), plan.links)
        assertTrue(plan.records.isEmpty() && plan.renames.isEmpty() && plan.create.isEmpty() && plan.gone.isEmpty())
        assertTrue(plan.purge.isEmpty() && plan.protonDeletes.isEmpty() && plan.legacyStale.isEmpty())
    }

    @Test
    fun `a group of an older version is linked by its exact name, once, and a label without a group gets one`() {
        val plan = ContactGroupLinks.plan(
            listOf(friends, work, Label("L3", "Gym", null)),
            listOf(legacy(5, "Friends"), legacy(6, "friends", dirty = true), legacy(7, "Friends")),
            remoteWins = false
        )
        assertEquals(5L, plan.links["L1"])
        assertEquals(listOf(ContactGroupLinks.Record(5, "L1", "Friends", retitle = false, expectTitle = "Friends")), plan.records)
        // A name only alike (case), made on the phone, or a second group of the same name, is neither linked nor removed.
        assertEquals(listOf("L2", "L3"), plan.create.map { it.id })
        assertTrue(plan.legacyStale.isEmpty())
        // One this app made (clean) whose name no label has exactly, though, is what a rename on Proton left behind.
        val caseRenamed = ContactGroupLinks.plan(listOf(friends), listOf(legacy(5, "Friends"), legacy(6, "friends")), remoteWins = false)
        assertEquals(listOf(6L), caseRenamed.legacyStale)
    }

    @Test
    fun `a label linked already is not linked a second time by name`() {
        val plan = ContactGroupLinks.plan(listOf(friends), listOf(linked(5, friends), legacy(9, "Friends")), remoteWins = false)
        assertEquals(mapOf("L1" to 5L), plan.links)
        assertTrue(plan.records.isEmpty() && plan.create.isEmpty())
        // Not removed either: a label of its name exists.
        assertTrue(plan.legacyStale.isEmpty())
    }

    @Test
    fun `a system label's name gets no phone group, and a phone group is never linked to one`() {
        val starred = Label("L9", "Starred", "#000000")
        val plan = ContactGroupLinks.plan(listOf(starred), listOf(legacy(5, "Starred", dirty = true)), remoteWins = false)
        assertTrue(plan.create.isEmpty())
        assertTrue(plan.links.isEmpty())
        assertFalse(ContactGroupLinks.usableName("Inbox"))
        assertFalse(ContactGroupLinks.usableName(" "))
        assertTrue(ContactGroupLinks.usableName("Friends"))
    }

    // ---- Names -----------------------------------------------------------------------------------------------------------

    @Test
    fun `a name changed on one side goes to the other, and on both sides Proton's wins`() {
        assertEquals(NameStep.IN_STEP, ContactGroupLinks.nameStep("Friends", "Friends", "Friends", remoteWins = false))
        // Renamed in Proton web: the phone takes it.
        assertEquals(NameStep.TAKE_PROTONS, ContactGroupLinks.nameStep("Friends", "Friends", "Pals", remoteWins = false))
        // Renamed on the phone: sent to Proton.
        assertEquals(NameStep.SEND_PHONES, ContactGroupLinks.nameStep("Pals", "Friends", "Friends", remoteWins = false))
        // Both: Proton's.
        assertEquals(NameStep.TAKE_PROTONS, ContactGroupLinks.nameStep("Mates", "Friends", "Pals", remoteWins = false))
        // A forced Remote-to-Local resync takes Proton's.
        assertEquals(NameStep.TAKE_PROTONS, ContactGroupLinks.nameStep("Pals", "Friends", "Friends", remoteWins = true))
        // A blank name or a system label's name is never sent.
        assertEquals(NameStep.TAKE_PROTONS, ContactGroupLinks.nameStep("Spam", "Friends", "Friends", remoteWins = false))
        assertEquals(NameStep.TAKE_PROTONS, ContactGroupLinks.nameStep("", "Friends", "Friends", remoteWins = false))
        // No record yet (a link from before it): the phone's name counts as the last one.
        assertEquals(NameStep.TAKE_PROTONS, ContactGroupLinks.nameStep("Friends", null, "Pals", remoteWins = false))
    }

    @Test
    fun `the plan carries each name step out, keeping the group linked meanwhile`() {
        val pals = Label("L1", "Pals", "#1A2B3C")
        val plan = ContactGroupLinks.plan(
            listOf(pals, work),
            listOf(linked(5, pals, title = "Friends", synced = "Friends"), linked(6, work, title = "Jobs", synced = "Work")),
            remoteWins = false
        )
        assertEquals(mapOf("L1" to 5L, "L2" to 6L), plan.links)
        assertEquals(listOf(ContactGroupLinks.Record(5, "L1", "Pals", retitle = true, expectTitle = "Friends")), plan.records)
        assertEquals(listOf(ContactGroupLinks.PushRename(6, work, "Jobs")), plan.renames)
        // A link whose record lags behind its name is brought up to date without a new title.
        val catchUp = ContactGroupLinks.plan(listOf(work), listOf(linked(6, work, synced = null)), remoteWins = false)
        assertEquals(listOf(ContactGroupLinks.Record(6, "L2", "Work", retitle = false, expectTitle = "Work")), catchUp.records)
    }

    // ---- Deletions ----------------------------------------------------------------------------------------------------------

    @Test
    fun `a group deleted in Proton web is to leave the phone, and one made on the phone is never`() {
        val plan = ContactGroupLinks.plan(
            listOf(work),
            listOf(linked(5, friends), legacy(7, "Holiday plans", dirty = true)),
            remoteWins = false
        )
        assertEquals(listOf(ContactGroupLinks.Gone(5, "L1")), plan.gone)
        // Made on the phone (dirty), its label not made yet: left alone.
        assertTrue(plan.legacyStale.isEmpty())
        assertEquals(listOf("L2"), plan.create.map { it.id })
    }

    @Test
    fun `a group deleted on the phone deletes its label on Proton, by its id`() {
        val tombstone = PhoneGroup(5, "Friends", "L1", "Friends", deleted = true, dirty = true)
        val plan = ContactGroupLinks.plan(listOf(friends), listOf(tombstone), remoteWins = false)
        assertEquals(listOf(ContactGroupLinks.ProtonDelete("L1", 5, "Friends")), plan.protonDeletes)
        // No new group for that label while its deletion is on its way.
        assertTrue(plan.create.isEmpty())
        assertTrue(plan.links.isEmpty())
    }

    @Test
    fun `the label of a deleted group's name made later in Proton web is not deleted, and the tombstone goes`() {
        // The 2.2.9 trap: a tombstone matched a new label of its name and deleted it at every sync.
        val oldTombstone = PhoneGroup(5, "Friends", "L0", "Friends", deleted = true, dirty = true)
        val plan = ContactGroupLinks.plan(listOf(friends), listOf(oldTombstone), remoteWins = false)
        assertTrue(plan.protonDeletes.isEmpty())
        assertEquals(listOf(5L), plan.purge)
        assertEquals(listOf("L1"), plan.create.map { it.id })
    }

    @Test
    fun `an older version's tombstone is never sent, goes after the listing, and the label of its name gets its group back`() {
        // Review F1: through 2.2.9 no tombstone was ever removed, and nothing tells a deletion sent long ago from one
        // 2.2.9 held back (it sent none while no live group was left) or a label made again under that name. Matched by
        // name, the first 2.2.10 sync deleted on Proton, for good, groups the user had gone on using there.
        val pending = legacy(5, "Friends", dirty = true, deleted = true)
        val old = legacy(6, "Archive of 2020", dirty = true, deleted = true)
        val plan = ContactGroupLinks.plan(listOf(friends), listOf(pending, old), remoteWins = false)
        assertTrue(plan.protonDeletes.isEmpty())
        assertTrue(plan.purge.isEmpty())
        assertEquals(
            listOf(ContactGroupLinks.LegacyTombstone(5, "L1"), ContactGroupLinks.LegacyTombstone(6, null)),
            plan.legacyTombstones
        )
        // The label keeps its place on the phone: a group is made for it, which its contacts are brought into.
        assertEquals(listOf("L1"), plan.create.map { it.id })
        assertTrue(plan.links.isEmpty())
    }

    @Test
    fun `a live group of the same name takes the label, and the older tombstone goes after the listing`() {
        val plan = ContactGroupLinks.plan(
            listOf(friends), listOf(legacy(5, "Friends", dirty = true, deleted = true), legacy(8, "Friends")), remoteWins = false
        )
        assertEquals(mapOf("L1" to 8L), plan.links)
        assertTrue(plan.protonDeletes.isEmpty() && plan.purge.isEmpty() && plan.create.isEmpty())
        // Review F2: 2.2.9 wrote the label's downloads into the older row (findOrCreateGroup took it first): they are
        // brought into the live group before that row goes, so it names the label still.
        assertEquals(listOf(ContactGroupLinks.LegacyTombstone(5, "L1")), plan.legacyTombstones)
    }

    @Test
    fun `an older version's tombstone names no label whose deletion is on its way, nor a system label`() {
        val linkedTombstone = PhoneGroup(4, "Friends", "L1", "Friends", deleted = true, dirty = true)
        val plan = ContactGroupLinks.plan(
            listOf(friends, Label("L9", "Starred", null)),
            listOf(linkedTombstone, legacy(5, "Friends", dirty = true, deleted = true), legacy(6, "Starred", dirty = true, deleted = true)),
            remoteWins = false
        )
        assertEquals(listOf(ContactGroupLinks.ProtonDelete("L1", 4, "Friends")), plan.protonDeletes)
        assertEquals(
            listOf(ContactGroupLinks.LegacyTombstone(5, null), ContactGroupLinks.LegacyTombstone(6, null)),
            plan.legacyTombstones
        )
        assertTrue(plan.create.isEmpty())
    }

    @Test
    fun `a forced Remote-to-Local resync brings a group deleted or renamed on the phone back from Proton`() {
        val tombstone = PhoneGroup(5, "Friends", "L1", "Friends", deleted = true, dirty = true)
        val renamed = linked(6, work, title = "Jobs", synced = "Work")
        val plan = ContactGroupLinks.plan(listOf(friends, work), listOf(tombstone, renamed), remoteWins = true)
        assertTrue(plan.protonDeletes.isEmpty() && plan.renames.isEmpty())
        assertEquals(listOf(5L), plan.purge)
        assertEquals(listOf("L1"), plan.create.map { it.id })
        assertEquals(listOf(ContactGroupLinks.Record(6, "L2", "Work", retitle = true, expectTitle = "Jobs")), plan.records)
        // An older version's tombstone is not sent either, and its label keeps its group.
        val legacyTombstone = ContactGroupLinks.plan(listOf(friends), listOf(legacy(5, "Friends", dirty = true, deleted = true)), true)
        assertTrue(legacyTombstone.protonDeletes.isEmpty() && legacyTombstone.purge.isEmpty())
        assertEquals(listOf(ContactGroupLinks.LegacyTombstone(5, "L1")), legacyTombstone.legacyTombstones)
        assertEquals(listOf("L1"), legacyTombstone.create.map { it.id })
    }

    @Test
    fun `a Remote-to-Local re-sync takes Proton's side only for the groups its preparation saw as they still are`() {
        // B-092 (2.2.10): per group, from the re-sync's record (FullResyncContacts.groupsTakingProtons). A group deleted or
        // renamed on the phone after the press is the user's change and goes to Proton as in any sync.
        val tombstoneBefore = PhoneGroup(5, "Friends", "L1", "Friends", deleted = true, dirty = true)
        val renamedBefore = linked(6, work, title = "Jobs", synced = "Work")
        val family = Label("L3", "Family", "#AABBCC")
        val tombstoneAfter = PhoneGroup(7, "Family", "L3", "Family", deleted = true, dirty = true)
        val record = me.proton.sync.FullResyncRecord.Record(
            me.proton.sync.SyncPreferences.FORCED_RESYNC_REMOTE_TO_LOCAL, "aaaaaaaaaaaaaaaa", 0, 0, 1,
            FullResyncContacts.groupSnapshot(listOf(tombstoneBefore, renamedBefore, linked(7, family)))
        )
        val groups = listOf(tombstoneBefore, renamedBefore, tombstoneAfter)
        val takes = FullResyncContacts.groupsTakingProtons(groups, record)
        assertEquals(setOf(5L, 6L), takes)
        val plan = ContactGroupLinks.plan(listOf(friends, work, family), groups) { it.rowId in takes }
        assertEquals(listOf(5L), plan.purge)
        assertEquals(listOf(ContactGroupLinks.ProtonDelete("L3", 7, "Family")), plan.protonDeletes)
        assertTrue(plan.renames.isEmpty())
        assertEquals(listOf(ContactGroupLinks.Record(6, "L2", "Work", retitle = true, expectTitle = "Jobs")), plan.records)
        // Renamed again after the press: the phone's new name goes to Proton.
        val renamedAgain = linked(6, work, title = "Jobs 2", synced = "Work")
        val again = ContactGroupLinks.plan(listOf(work), listOf(renamedAgain)) { it.rowId in FullResyncContacts.groupsTakingProtons(listOf(renamedAgain), record) }
        assertEquals(listOf(ContactGroupLinks.PushRename(6, work, "Jobs 2")), again.renames)
    }

    @Test
    fun `a group gone on both sides just goes`() {
        val plan = ContactGroupLinks.plan(emptyList(), listOf(PhoneGroup(5, "Friends", "L1", "Friends", deleted = true, dirty = true)), false)
        assertEquals(listOf(5L), plan.purge)
        assertTrue(plan.gone.isEmpty() && plan.protonDeletes.isEmpty())
    }

    // ---- Groups an older version left behind ---------------------------------------------------------------------------------

    @Test
    fun `a group this app made whose name no label has is left behind by Proton, and only that`() {
        val labels = listOf(friends)
        // Made by the app (clean, visible), no label of its name: a group Proton web deleted or renamed before 2.2.10.
        assertTrue(ContactGroupLinks.legacyStale(legacy(5, "Old name"), labels))
        // Made or changed on the phone, hidden, linked, deleted, or a label has its name: not.
        assertFalse(ContactGroupLinks.legacyStale(legacy(5, "Old name", dirty = true), labels))
        assertFalse(ContactGroupLinks.legacyStale(legacy(5, "Old name", visible = false), labels))
        assertFalse(ContactGroupLinks.legacyStale(legacy(5, "Old name", deleted = true), labels))
        assertFalse(ContactGroupLinks.legacyStale(linked(5, Label("L7", "Old name", null)), labels))
        assertFalse(ContactGroupLinks.legacyStale(legacy(5, "Friends"), labels))
        val plan = ContactGroupLinks.plan(labels, listOf(legacy(5, "Old name"), legacy(6, "Friends")), remoteWins = false)
        assertEquals(listOf(5L), plan.legacyStale)
        assertEquals(mapOf("L1" to 6L), plan.links)
    }

    @Test
    fun `a group goes from the phone only when the contact listing agrees`() {
        // Proton's contacts still list the label: a label read that left it out, the group stays.
        assertFalse(ContactGroupLinks.removableGone("L1", listedLabelIds = setOf("L1", "L2"), looksEmpty = false))
        assertTrue(ContactGroupLinks.removableGone("L1", listedLabelIds = setOf("L2"), looksEmpty = false))
        // Proton lists no contact while the phone has synced ones: held, as RemoteDeletionGuard holds the contacts.
        assertFalse(ContactGroupLinks.removableGone("L1", listedLabelIds = emptySet(), looksEmpty = true))
        // An older version's group, known by its name alone: also only while the labels read name every group the
        // listing names, and once each contact of it with an unsent edit has its Proton groups on the phone.
        assertTrue(ContactGroupLinks.removableLegacy(looksEmpty = false, labelsAgree = true, editsCarried = true))
        assertFalse(ContactGroupLinks.removableLegacy(looksEmpty = false, labelsAgree = false, editsCarried = true))
        assertFalse(ContactGroupLinks.removableLegacy(looksEmpty = false, labelsAgree = true, editsCarried = false))
        assertFalse(ContactGroupLinks.removableLegacy(looksEmpty = true, labelsAgree = true, editsCarried = true))
    }

    // ---- Contacts of a group an older version left ------------------------------------------------------------------------

    @Test
    fun `a contact with an unsent edit gets the groups Proton has for it, added only, so its upload keeps them`() {
        // Review F5: Proton web renamed "Work" to "Office" (L2) under 2.2.9; the phone kept the member in the old group
        // (row 30) and made an empty "Office" (row 12). Held for its edit, the old group was named by the upload, which
        // made a "Work" label again and took the contact out of "Office" on Proton.
        val links = mapOf("L1" to 11L, "L2" to 12L)
        assertEquals(listOf(12L), ContactGroupLinks.groupsToAdd(listOf("L1", "L2"), links, memberOf = setOf(11L, 30L)))
        // Nothing is taken away: a group the contact is in on the phone alone stays, and the old group goes with its row.
        assertEquals(emptyList<Long>(), ContactGroupLinks.groupsToAdd(listOf("L1"), links, memberOf = setOf(11L, 77L)))
        // A label without a phone group this sync (a system name, a group not made), none listed, or repeats: nothing.
        assertEquals(listOf(12L), ContactGroupLinks.groupsToAdd(listOf("L9", "L2", "L2"), links, memberOf = emptySet()))
        assertEquals(emptyList<Long>(), ContactGroupLinks.groupsToAdd(null, links, memberOf = emptySet()))
        // Brought into one group alone: the label of a deleted row's name, for a contact that was not in that row.
        assertEquals(listOf(12L), ContactGroupLinks.groupsToAdd(listOf("L1", "L2"), links, memberOf = emptySet(), only = "L2"))
        assertEquals(emptyList<Long>(), ContactGroupLinks.groupsToAdd(listOf("L1"), links, memberOf = emptySet(), only = "L2"))
    }

    @Test
    fun `the contacts a group deleted under an older version took out of a label that stayed are found by the label`() {
        // Android takes the memberships with a deleted group, and their records still list the label, so drift (B-110)
        // never fetches them: the group the label gets again would stay empty while Proton has them in it.
        val labelsOf = mapOf(1L to listOf("L1", "L2"), 2L to listOf("L2"), 3L to listOf("L1"), 4L to null)
        assertEquals(setOf(1L, 3L), ContactGroupLinks.strays("L1", labelsOf, inGroup = emptySet()))
        assertEquals(setOf(3L), ContactGroupLinks.strays("L1", labelsOf, inGroup = setOf(1L)))
        assertEquals(emptySet<Long>(), ContactGroupLinks.strays("L7", labelsOf, inGroup = emptySet()))
    }

    @Test
    fun `a contact whose groups such a removal left behind is fetched again until written with every group`() {
        // Never a label key: those hold Proton's ids (letters, digits, '-', '_' and '=') joined by commas.
        val key = labelKey(listOf("aB-_=09", "Zz=="))
        assertFalse(ContactGroupLinks.STALE_GROUPS.all { it.isLetterOrDigit() || it in "-_=," })
        // Different from whatever Proton lists, so drift fetches it (B-110), but not over an unsent edit: its upload
        // carries the groups instead.
        assertEquals(GroupDrift.FETCH, groupDrift(key, ContactGroupLinks.STALE_GROUPS, edited = false))
        assertEquals(GroupDrift.FETCH, groupDrift(labelKey(null), ContactGroupLinks.STALE_GROUPS, edited = false))
        assertEquals(GroupDrift.NONE, groupDrift(key, ContactGroupLinks.STALE_GROUPS, edited = true))
        // A download that could not write every group keeps the mark, so the next sync fetches it again.
        val unknown = ContactGroupLinks.memberships(listOf("L1", "L2"), mapOf("L1" to 11L), labelsRead = true, groupless = emptySet())
        assertEquals(
            null to ContactGroupLinks.STALE_GROUPS,
            ContactGroupLinks.membershipWrite(unknown, listOf("L1", "L2"), newRow = false, recorded = ContactGroupLinks.STALE_GROUPS)
        )
    }

    // ---- What an upload names --------------------------------------------------------------------------------------------------

    @Test
    fun `an upload names a linked group as Proton has it until a new phone name reached Proton`() {
        assertEquals("Friends", ContactGroupLinks.categoryName("Pals", "L1", "Friends"))
        assertEquals("Pals", ContactGroupLinks.categoryName("Pals", "L1", "Pals"))
        // Not linked (made on the phone, or an older version's): its own name.
        assertEquals("Holiday plans", ContactGroupLinks.categoryName("Holiday plans", null, null))
        assertEquals("Pals", ContactGroupLinks.categoryName("Pals", "L1", null))
    }

    // ---- Memberships a download writes -----------------------------------------------------------------------------------------

    @Test
    fun `a contact whose groups all have a phone group is written into them, in Proton's order`() {
        val m = ContactGroupLinks.memberships(listOf("L3", "L1"), mapOf("L1" to 11L, "L2" to 12L, "L3" to 13L), labelsRead = true, groupless = emptySet())
        assertTrue(m.known)
        assertEquals(listOf(13L, 11L), m.groupRowIds)
        assertEquals(listOf(13L, 11L) to "L1,L3", ContactGroupLinks.membershipWrite(m, listOf("L3", "L1"), newRow = false, recorded = "L1"))
        // A label with no phone group by design (a system name, a group deleted on the phone) does not stand in the way.
        val withSystem = ContactGroupLinks.memberships(listOf("L1", "L9"), mapOf("L1" to 11L), labelsRead = true, groupless = setOf("L9"))
        assertTrue(withSystem.known)
        assertEquals(listOf(11L), withSystem.groupRowIds)
        // No groups, and a label listed twice passed on as it came.
        assertTrue(ContactGroupLinks.memberships(null, mapOf("L1" to 11L), true, emptySet()).let { it.known && it.groupRowIds.isEmpty() })
        assertEquals(listOf(11L, 11L), ContactGroupLinks.memberships(listOf("L1", "L1"), mapOf("L1" to 11L), true, emptySet()).groupRowIds)
    }

    @Test
    fun `a contact one of whose groups has no phone group this sync keeps the groups it has`() {
        // Through 2.2.9 it lost every group on the phone, the record said Proton's list, and its next upload took the groups
        // off Proton too: the suspect of "all my groups are suddenly empty".
        val unknown = ContactGroupLinks.memberships(listOf("L1", "L2"), mapOf("L1" to 11L), labelsRead = true, groupless = emptySet())
        assertFalse(unknown.known)
        assertEquals(null to "L1,L2", ContactGroupLinks.membershipWrite(unknown, listOf("L1", "L2"), newRow = false, recorded = "L1,L2"))
        assertEquals(null to null, ContactGroupLinks.membershipWrite(unknown, listOf("L1", "L2"), newRow = false, recorded = null))
        // A new row: the groups at hand, recorded as just those, so a later sync with every group adds the rest (B-110).
        assertEquals(listOf(11L) to "L1", ContactGroupLinks.membershipWrite(unknown, listOf("L1", "L2"), newRow = true, recorded = null))
        // The labels could not be read at all: nothing at hand.
        val unread = ContactGroupLinks.memberships(listOf("L1"), emptyMap(), labelsRead = false, groupless = emptySet())
        assertFalse(unread.known)
        assertEquals(null to "L1", ContactGroupLinks.membershipWrite(unread, listOf("L1"), newRow = false, recorded = "L1"))
        assertEquals(emptyList<Long>() to "", ContactGroupLinks.membershipWrite(unread, listOf("L1"), newRow = true, recorded = null))
        // Unread labels and a contact Proton lists in no group: known all the same, written as in none.
        val none = ContactGroupLinks.memberships(emptyList(), emptyMap(), labelsRead = false, groupless = emptySet())
        assertTrue(none.known)
        assertEquals(emptyList<Long>() to "", ContactGroupLinks.membershipWrite(none, emptyList(), newRow = false, recorded = "L1"))
    }
}
