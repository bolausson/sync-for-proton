package me.proton.sync.contacts

import me.proton.sync.contacts.ContactsSyncAdapter.Companion.GroupDrift
import me.proton.sync.contacts.ContactsSyncAdapter.Companion.groupDrift
import me.proton.sync.contacts.ContactsSyncAdapter.Companion.labelKey
import me.proton.sync.contacts.ContactsSyncAdapter.Companion.labelsAfterUpload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * B-110: Proton keeps a contact's ModifyTime when it joins or leaves a group (checked 2026-12-10). Each sync compares the
 * groups Proton lists with those recorded at the phone's last take of Proton's copy, never with the phone's rows.
 */
class GroupDriftTest {

    @Test
    fun `the key ignores order and tells no groups from no record`() {
        assertEquals(labelKey(listOf("b", "a")), labelKey(listOf("a", "b")))
        assertEquals("", labelKey(null))
        assertEquals("", labelKey(emptyList()))
    }

    @Test
    fun `no record yet is taken over without a fetch`() =
        assertEquals(GroupDrift.ADOPT, groupDrift(labelKey(listOf("a")), null, edited = false))

    @Test
    fun `the same groups as recorded change nothing`() =
        assertEquals(GroupDrift.NONE, groupDrift(labelKey(listOf("a", "b")), labelKey(listOf("b", "a")), edited = false))

    @Test
    fun `a group joined or left on Proton is fetched`() {
        assertEquals(GroupDrift.FETCH, groupDrift(labelKey(listOf("a", "b")), labelKey(listOf("a")), edited = false))
        assertEquals(GroupDrift.FETCH, groupDrift(labelKey(emptyList()), labelKey(listOf("a")), edited = false))
    }

    @Test
    fun `a contact with an unsent phone edit takes web's group change into its rows before its upload (B-125)`() {
        // Left alone, its upload sent the phone's old groups, and undid the group given or taken in Proton web.
        assertEquals(GroupDrift.MERGE, groupDrift(labelKey(listOf("a", "b")), labelKey(listOf("a")), edited = true))
        assertEquals(GroupDrift.NONE, groupDrift(labelKey(listOf("a")), labelKey(listOf("a")), edited = true))
        // What it had is not known: its groups wait for the download, as before.
        for (mark in listOf(ContactGroupLinks.STALE_GROUPS, ContactNameRepair.STALE_NAME)) assertEquals(GroupDrift.NONE, groupDrift("a", mark, edited = true))
        val drift = File("src/main/java/me/proton/sync/contacts/ContactsSyncAdapter.kt").readText()
            .substringAfter("private suspend fun contactsWithGroupDrift(").substringBefore("\n    }\n").replace(Regex("\\s+"), " ")
        // Rows first, then the record, so a sync that breaks off between does it again. Not while the phone's side wins.
        assertTrue(drift, drift.contains("else if (!phoneWins) when (takeWebsGroups(account, provider, raw, meta.labelIds, mapping.serverLabels, labels, listedNow)) { " +
            "true -> { contactSyncDao.setServerLabels(parentAccountName, meta.id, key); merged++ } false -> unwritten?.add(meta.id)"))
        assertTrue(drift, drift.contains("?.localToRemote == true"))
    }

    @Test
    fun `web's change is what differs from the record, whatever the phone did`() {
        val links = mapOf("a" to 1L, "b" to 2L, "c" to 3L)
        fun change(now: List<String>, recorded: String?, memberOf: Set<Long>, groupless: Set<String> = emptySet()) =
            ContactGroupLinks.websChange(now, recorded, links, groupless, memberOf)
        assertEquals(ContactGroupLinks.WebsChange(listOf(2L), emptyList()), change(listOf("a", "b"), "a", setOf(1L)))
        assertEquals(ContactGroupLinks.WebsChange(emptyList(), listOf(1L)), change(emptyList(), "a", setOf(1L, 3L)))
        // Taken out of a and put into c on the phone, put into b in web: both stay.
        assertEquals(ContactGroupLinks.WebsChange(listOf(2L), emptyList()), change(listOf("a", "b"), "a", setOf(3L)))
        // The same done on both sides.
        assertEquals(ContactGroupLinks.WebsChange(emptyList(), emptyList()), change(listOf("a", "b"), "a", setOf(1L, 2L)))
        assertEquals(ContactGroupLinks.WebsChange(emptyList(), emptyList()), change(listOf("x"), "", emptySet(), groupless = setOf("x")))
        // Out of a group that is gone from the phone too.
        assertEquals(ContactGroupLinks.WebsChange(emptyList(), emptyList()), change(emptyList(), "gone", emptySet()))
        // A group this sync has not on the phone: the next one takes the change.
        assertNull(change(listOf("new"), "", emptySet()))
        // One Proton does not list either (takeWebsGroups) does not keep the real change from being taken.
        assertEquals(ContactGroupLinks.WebsChange(listOf(2L), emptyList()), change(listOf("ghost", "b"), "", emptySet(), groupless = setOf("ghost")))
    }

    @Test
    fun `a group only one address is in stays that address's (B-125)`() {
        val names = mapOf("Friends" to "f", "Work" to "w", "New" to "n")
        fun card(vararg addresses: Pair<String, String?>, groups: List<String>) = ezvcard.VCard().apply {
            for ((address, group) in addresses) addEmail(ezvcard.property.Email(address).also { it.group = group })
            if (groups.isNotEmpty()) categories = ezvcard.property.Categories().apply { values.addAll(groups) }
        }
        fun tied(card: ezvcard.VCard, vararg labels: Pair<String, Set<String>>): Set<String> {
            ContactsSyncAdapter.tieGroups(card, labels.toList(), names)
            return me.proton.sync.contacts.VCardText.of(card.apply { version = ezvcard.VCardVersion.V4_0 }).lines().filter { "CATEGORIES" in it }.toSet()
        }
        val both = arrayOf<Pair<String, String?>>("Ann@example.test" to "item1", "ann@work.example.test" to "item2")
        val friends = arrayOf("ann@example.test" to setOf("f", "w"), "ann@work.example.test" to setOf("w"))
        // Friends holds the first address alone, Work both, New is the phone's.
        assertEquals(setOf("CATEGORIES:Work,New", "item1.CATEGORIES:Friends"), tied(card(*both, groups = listOf("Friends", "Work", "New")), *friends))
        // An address added on the phone comes into the groups every address is in, not into the first one's own.
        assertEquals(setOf("CATEGORIES:Work", "item1.CATEGORIES:Friends"), tied(card(*both, "ann@new.example.test" to null, groups = listOf("Friends", "Work")), *friends))
        // The address of the group gone from the phone, or without a group to tie to: the contact stays in it.
        assertEquals(setOf("CATEGORIES:Friends"), tied(card("ann@work.example.test" to "item2", groups = listOf("Friends")), *friends))
        // That address corrected on the phone: the group goes with it, not to the other one (review of B-125).
        assertEquals(
            setOf("CATEGORIES:Work", "item1.CATEGORIES:Friends"),
            tied(card("ann.b@example.test" to null, "ann@work.example.test" to "item2", groups = listOf("Friends", "Work")), *friends)
        )
        assertEquals(setOf("CATEGORIES:Friends"), tied(card("ann@example.test" to null, "ann@work.example.test" to "item2", groups = listOf("Friends")), *friends))
        assertEquals(setOf("CATEGORIES:Friends"), tied(card("ann@example.test" to "item1", groups = listOf("Friends")), "ann@example.test" to setOf("f")))
        assertEquals(emptySet<String>(), tied(card(*both, groups = emptyList()), *friends))
        val src = File("src/main/java/me/proton/sync/contacts/ContactsSyncAdapter.kt").readText().replace(Regex("\\s+"), " ")
        assertTrue(src.contains("tally.phone) tieGroups(vCard, tally.phone.addressLabels, uploadGroups.labelNames) }"))
        assertTrue(src.contains("phone.addressLabels = detail.contactEmails.orEmpty().map { it.email to it.labelIds.orEmpty().toSet() }"))
    }

    /** Proton's answer to an upload as the untyped converter hands it over, the contact in the groups [labels]. */
    private fun answer(vararg labels: String): Map<*, *> = mapOf("Code" to 1000.0, "Contact" to mapOf("ID" to "c1", "ModifyTime" to 2000.0, "LabelIDs" to labels.toList()))

    @Test
    fun `an upload records the groups Proton's answer lists, where they are the ones it named (R10B-REV-1)`() {
        assertEquals("", labelsAfterUpload(answer()) { it == emptySet<String>() })
        assertEquals("a,b", labelsAfterUpload(answer("b", "a")) { it == setOf("a", "b") })
        // One Proton did not take, or the groups from before the upload: not known, so the next list is taken over as ever.
        assertNull(labelsAfterUpload(answer("a")) { it == setOf("a", "b") })
        assertNull(labelsAfterUpload(answer()) { it == setOf("a") })
        // A new contact's cards say only whether they named any.
        assertEquals("a", labelsAfterUpload(answer("a")) { it.isNotEmpty() == true })
        assertNull(labelsAfterUpload(answer()) { it.isNotEmpty() == true })
        // An answer without them.
        for (none in listOf(null, emptyMap<String, Any>(), mapOf("Contact" to null), mapOf("Contact" to mapOf("ID" to "c1")), mapOf("Contact" to mapOf("LabelIDs" to null)))) {
            assertNull("$none", labelsAfterUpload(none) { true })
        }
    }

    /** One contact's groups on the phone, on Proton and in its sync record, synced as the adapter does it. [records]: uploads record them. */
    private class OneContact(val records: Boolean) {
        var phone = emptySet<String>()
        var proton = emptySet<String>()
        var record: String? = null
        var edited = false

        private fun ids(record: String?) = record.orEmpty().split(',').filter { it.isNotEmpty() }.toSet()

        /** [labelsRead]: the sync could read the labels; [lookedAt]: the contact is fetched for another reason, and nothing is written. */
        fun sync(labelsRead: Boolean = true, lookedAt: Boolean = false) {
            val listed = labelKey(proton.toList())
            when (if (labelsRead) groupDrift(listed, record, edited) else GroupDrift.NONE) {
                GroupDrift.ADOPT -> record = listed
                GroupDrift.FETCH -> { phone = proton; record = listed }
                GroupDrift.MERGE -> { phone = phone + (proton - ids(record)) - (ids(record) - proton); record = listed }
                GroupDrift.NONE -> Unit
            }
            if (lookedAt && (labelsRead || !records)) record = listed
            if (!edited) return
            proton = phone
            record = if (records) labelsAfterUpload(mapOf("Contact" to mapOf("LabelIDs" to proton.toList()))) { it == phone } else null
            edited = false
        }
    }

    @Test
    fun `a group set or left in Proton web right after an upload reaches the phone, and its next edit keeps it (R10B-REV-1)`() {
        for ((had, gets) in listOf(emptySet<String>() to setOf("friends"), setOf("friends") to emptySet(), setOf("work") to setOf("work", "friends"))) {
            fun run(records: Boolean) = OneContact(records).apply {
                phone = had
                edited = true
                sync()
                proton = gets
                sync()
                sync()
                edited = true
                sync()
            }
            assertEquals(gets to gets, run(records = true).let { it.phone to it.proton })
            assertEquals("taken for the phone's by the next sync, and undone by its edit", had to had, run(records = false).let { it.phone to it.proton })
        }
    }

    @Test
    fun `a sync that could not read the labels records no groups for a contact it only looked at (R10B-REV-2)`() {
        fun run(records: Boolean) = OneContact(records).apply {
            record = ""
            proton = setOf("friends")
            sync(labelsRead = false, lookedAt = true)
            sync()
            edited = true
            sync()
        }
        assertEquals(setOf("friends") to setOf("friends"), run(records = true).let { it.phone to it.proton })
        assertEquals(emptySet<String>() to emptySet<String>(), run(records = false).let { it.phone to it.proton })
    }

    @Test
    fun `an update and a create record the groups of their own answers`() {
        val src = File("src/main/java/me/proton/sync/contacts/ContactsSyncAdapter.kt").readText().replace("\r\n", "\n")
        fun squash(text: String) = text.replace(Regex("\\s+"), " ")
        val update = squash(src.substringAfter("private fun recordAfterUpload(").substringBefore("\n    )\n"))
        // The mark of a name still to be taken off the phone goes before them.
        assertTrue(update, update.contains(
            "serverLabels = mapping.serverLabels.takeIf { it == ContactNameRepair.STALE_NAME } ?: labelsAfterUpload(answer) { it == phone.sentLabels }"
        ))
        val create = squash(src.substringAfter("private fun recordAfterCreate(").substringBefore("\n    )\n"))
        assertTrue(create, create.contains("serverLabels = labelsAfterUpload(response) { it.isNotEmpty() == withGroups }"))
        // Which groups an update names: the labels of its CATEGORIES, those this very upload made on Proton among them.
        val upload = squash(src.substringAfter("private suspend fun uploadModifiedContact(").substringBefore("\n    }\n"))
        assertTrue(upload, upload.contains("createMissingLabels(parentAccountName, account, provider, vCard, uploadGroups, tally.phone)"))
        val missing = squash(src.substringAfter("private suspend fun createMissingLabels(").substringBefore("\n    }\n"))
        assertTrue(missing, missing.contains("existingLabelNames[catName] = labelId.orEmpty()"))
        assertTrue(missing, missing.trimEnd().endsWith("phone.sentLabels = vCard.categories?.values.orEmpty().mapNotNullTo(HashSet()) { existingLabelNames[it] }"))
        assertTrue(src.contains("list.forEach { existingLabelNames[it.name] = it.id }"))
        assertTrue(src.contains("labels.names.forEach { (id, name) -> existingLabelNames[name] = id }"))
    }

    @Test
    fun `the check never reads the phone's group rows, and every handled contact records Proton's groups`() {
        val src = File("src/main/java/me/proton/sync/contacts/ContactsSyncAdapter.kt").readText()
        val fn = src.substringAfter("private suspend fun contactsWithGroupDrift(").substringBefore("\n    }\n")
        val flat = fn.replace(Regex("\\s+"), " ")
        // Unread, nothing is taken over, and an edit of a contact whose groups web changed waits, or it would undo that (full review).
        assertTrue(fn, flat.contains("if (!labels.fetched) {") && flat.contains("if (!phoneWins) for (meta in allContacts) {"))
        assertTrue(fn, flat.contains("if (groupDrift(labelKey(meta.labelIds), mapping.serverLabels, edited) == GroupDrift.MERGE) unwritten?.add(meta.id) } return emptySet() }"))
        // So does one whose new group this run has not made yet; one Proton does not list holds nothing.
        assertTrue(fn, flat.contains("null -> unwritten?.add(meta.id)"))
        val take = src.substringAfter("private fun takeWebsGroups(").substringBefore("\n    }\n").replace(Regex("\\s+"), " ")
        assertTrue(take, take.contains("val never = labels.groupless + (if (listedNow == null) emptySet() else labelIds.orEmpty().filter { it !in listedNow })"))
        // While its last update is not settled the record is an old one: the phone's own change would come back as one of web's.
        assertTrue(fn, flat.contains("GroupDrift.MERGE -> if (mapping.sentCards != null && mapping.lastModified < meta.modifyTime && !phoneWins) unwritten?.add(meta.id)"))
        // The phone's own groups are known all the same: a contact in one of them only stays there.
        assertTrue(src.contains("fetched = false, phoneGroups = ContactGroupRows.read(provider, account))"))
        assertTrue(fn, !fn.contains("GroupMembership"))
        // Except a card that did not decrypt for want of a key (2.2.9): the next sync, with the key back, fetches it again.
        // A contact written records them with its own row since 2.2.10, as far as that sync could write its groups
        // (ContactGroupLinks.membershipWrite): the upsert replaces the whole row. And a stopped pass records nothing.
        // Nor does a sync that could not read the labels: it looked for no group change (R10B-REV-2).
        assertTrue(src.contains("if (step.recordsGroups && contactLabels.fetched) recordServerLabels(parentAccountName, contactMeta)"))
        val steps = src.substringAfter("private enum class ContactStep(").substringBefore("\n    }\n")
        // Nor one edited on the phone while it was fetched, nor one a contact rule holds for the user's answer (R10-REV-5):
        // what the download was to bring them stays owed.
        for (step in listOf("WRITTEN(recordsGroups = false", "LEFT(recordsGroups = true", " HELD(recordsGroups = true",
            "RETRY_FOR_KEY(recordsGroups = false", " RETRY(recordsGroups = false", "STOPPED(recordsGroups = false",
            "EDITED(recordsGroups = false", "HELD_FOR_ANSWER(recordsGroups = false")) {
            assertTrue(steps, steps.contains(step))
        }
        val one = src.substringAfter("private suspend fun applyFetchedContact(").substringBefore("\n    }\n")
        assertTrue(one, one.contains("if (noteUndecryptableContact(parentAccountName, contactMeta.id, e, syncResult)) ContactStep.RETRY_FOR_KEY"))
        // Nor one whose write failed because the contacts provider died, or the connection (2.2.10): nothing was written for
        // that group change, so the next sync looks again. A failure of the contact's own is looked at once, as before.
        assertTrue(one.replace(Regex("\\s+"), " "), one.replace(Regex("\\s+"), " ").contains(
            "if (!ContactUploadRefusals.isPassingThrow(e)) return ContactStep.HELD " +
                "runNotes?.downloadFailed(\"A contact from Proton could not be written to this phone\", e) ContactStep.RETRY }"
        ))
        assertTrue(ContactUploadRefusals.isPassingThrow(android.os.DeadObjectException()))
        assertFalse(ContactUploadRefusals.isPassingThrow(IllegalArgumentException("a card that does not read")))
        assertTrue(one, one.contains("if (held != null) return held"))
        val write = src.substringAfter("private suspend fun writeFetchedContact(").substringBefore("\n    }\n")
        assertTrue(write, write.contains("serverLabels = groupsWritten.second"))
        assertTrue(write, write.contains("androidGroupIds = ContactGroupLinks.withPhoneOnly(groupsWritten.first, phoneOnlyGroups) {"))
        assertTrue(src.contains("|| groupsDrifted"))
    }

    @Test
    fun `a contact a rule holds for the user's answer keeps what its phone copy is owed (R10-REV-5)`() {
        val src = File("src/main/java/me/proton/sync/contacts/ContactsSyncAdapter.kt").readText().replace("\r\n", "\n")
        fun squash(text: String) = text.lines().filterNot { it.trim().startsWith("//") }.joinToString(" ").replace(Regex("\\s+"), " ")
        // The header's hold writes the verdict and nothing else: as a whole row it dropped the groups Proton had listed when
        // the phone last took them, or the mark that the repair's name is still on the phone, so the next sync adopted
        // Proton's list as taken.
        val judge = src.substringAfter("private suspend fun judgeHeaderFilter(").substringBefore("\n    }\n")
        val hold = squash(judge.substringAfter("if (excludedNow) {\n").substringBefore("return if (localEditPending)"))
        assertTrue(hold, hold.contains("filterSession.recordPendingRemoval(contactMeta.id, contactMeta.name) contactSyncDao.setSyncTag("))
        assertFalse(hold, hold.contains("upsert("))
        // The card's hold keeps every column it does not take from the card, read fresh: this sync may have recorded its groups.
        val card = squash(src.substringAfter("private suspend fun recordWithoutWriting(").substringBefore("\n    }\n"))
            .substringAfter("filterSession.recordPendingRemoval(contactMeta.id, contactMeta.name)")
        assertTrue(card, card.contains("val row = contactSyncDao.getByProtonId(parentAccountName, contactMeta.id) ?: existing contactSyncDao.upsert( row.copy( syncTag ="))
        val held = card.substringAfter("row.copy(").substringBefore("return ")
        for (column in listOf("lastModified", "serverLabels")) assertFalse(column, held.contains(column))
        assertTrue(card, card.substringAfter("row.copy(").substringAfter("return ").startsWith("ContactStep.HELD_FOR_ANSWER"))
        // Once kept, it is fetched for that: its record still differs from Proton's list, or from any list.
        val owed = labelKey(listOf("a"))
        assertEquals(GroupDrift.FETCH, groupDrift(labelKey(listOf("a", "b")), owed, edited = false))
        assertEquals(GroupDrift.FETCH, groupDrift(owed, ContactNameRepair.STALE_NAME, edited = false))
        // Until then the drift is found at every sync and nothing is fetched: only a contact routed for it is counted.
        val route = squash(src.substringAfter("internal fun routeHeader(").substringBefore("\n    }\n"))
        assertTrue(route, route.contains("if (groupsDrifted) tally.regrouped++"))
        val drift = src.substringAfter("private suspend fun contactsWithGroupDrift(").substringBefore("\n    }\n")
        assertFalse(drift, drift.contains("contact(s) again"))
    }
}
