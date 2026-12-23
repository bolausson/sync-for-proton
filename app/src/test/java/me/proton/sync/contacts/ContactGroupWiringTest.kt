package me.proton.sync.contacts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Where B-111's links (ContactGroupLinks, ContactGroupRows) are wired into the contacts sync (2.2.10), read from the
 * sources as the other wiring tests do. The decisions themselves are tested in ContactGroupLinksTest.
 */
class ContactGroupWiringTest {

    private fun source(path: String) = File("src/main/java/me/proton/sync/contacts/$path").readText().replace("\r\n", "\n")

    private val adapter: String by lazy { source("ContactsSyncAdapter.kt") }

    private fun code(text: String): String =
        text.lines()
            .filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
            .joinToString("\n") { it.substringBefore(" // ") }

    private fun squash(text: String): String = text.replace(Regex("\\s+"), " ")

    private fun body(signature: String, text: String = adapter): String {
        assertTrue("$signature not found", text.contains(signature))
        return squash(code(text.substringAfter(signature).substringBefore("\n    }\n")))
    }

    @Test
    fun `groups are linked by id at the start, and removed only after the contact listing, before the mappings are read`() {
        val perform = body("private suspend fun performContactsSync(")
        assertTrue(perform, perform.contains("val contactLabels = syncContactLabels(parentAccountName, account, provider)"))
        // No run's trigger decides whose side a group takes (B-092): the open Remote-to-Local re-sync's record does, per group.
        assertFalse(perform, perform.contains("ManualForceRemoteToLocal"))
        val removal = perform.indexOf("removeGroupsGoneFromProton(account, parentAccountName, provider, contactLabels, allContacts)")
        assertTrue(perform, removal > perform.indexOf("val allContacts = fetchAllContacts(parentAccountName)"))
        assertTrue(perform, removal > perform.indexOf("if (allContacts == null) {"))
        assertTrue(perform, removal < perform.indexOf("val existingMappings = contactSyncDao.getAllByAccount(parentAccountName)"))
        assertTrue(perform, perform.contains("val uploadGroups = prepareUploadLabels(parentAccountName, contactLabels)"))

        val sync = body("private suspend fun syncContactLabels(")
        assertTrue(sync, sync.contains("val groups = ContactGroupRows.read(provider, account) ?: run {"))
        assertTrue(sync, sync.contains(
            "val takesProtons = FullResyncContacts.groupsTakingProtons( groups, FullResyncRuns.open(context, accountName, FullResyncRecord.TYPE_CONTACTS, TAG) )"
        ))
        assertTrue(sync, sync.contains(
            "val plan = ContactGroupLinks.plan( labels.map { ContactGroupLinks.Label(it.id, it.name, it.color) }, groups ) { it.rowId in takesProtons }"
        ))
        // Never found by name in the provider any more (findOrCreateGroup), and never deleted by name on Proton.
        assertFalse(code(adapter).contains("findOrCreateGroup("))
        assertFalse(code(adapter).contains("markContactsDirtyForDeletedGroups("))
        val upload = body("private suspend fun prepareUploadLabels(")
        assertFalse(upload, upload.contains("deleteContactLabel") || upload.contains("DIRTY"))
    }

    @Test
    fun `a removal waits for the listing's word, and the members of an older version's group are fetched again`() {
        val remove = body("private suspend fun removeGroupsGoneFromProton(")
        assertTrue(remove, remove.contains(
            "if (!labels.fetched || (labels.gone.isEmpty() && labels.legacyStale.isEmpty() && labels.legacyTombstones.isEmpty())) return"
        ))
        assertTrue(remove, remove.contains("val listed = allContacts.flatMapTo(HashSet()) { it.labelIds.orEmpty() }"))
        assertTrue(remove, remove.contains("labelsAgree = labels.names.keys.containsAll(listed)"))
        // Fetched again until written with every group (ContactGroupLinks.STALE_GROUPS), not by a modify time set back,
        // which a download that could not write every group used up.
        assertTrue(remove, remove.contains(
            "if (contactSyncDao.setServerLabels(parentAccountName, id, ContactGroupLinks.STALE_GROUPS) > 0) refetch++"
        ))
        assertFalse(remove, remove.contains("lastModified = 0L"))
        assertTrue(remove, remove.contains("labels.staleGroupRows += outcome.stillThere"))
        val plan = body("private fun removalPlan(")
        assertTrue(plan, plan.contains("if (!ContactGroupLinks.removableGone(g.labelId, listed, looksEmpty)) {"))
        assertTrue(plan, plan.contains("ContactGroupRows.removeLinked(provider, account, g.rowId, g.labelId)"))
        // An older version's groups wait for the listing as a whole; then no edited member holds them (review F5).
        assertTrue(plan, plan.contains(
            "val edited = ContactGroupRows.editedRows(provider, account) ?.takeIf { ContactGroupLinks.removableLegacy(looksEmpty, labelsAgree, editsCarried = true) }"
        ))
        assertTrue(plan, plan.contains("for (rowId in labels.legacyStale) removeLegacyGroup(account, provider, rowId, edited, labels.groupRowIds, labelsOf, out)"))
        assertTrue(plan, plan.contains("for (t in labels.legacyTombstones) purgeLegacyTombstone(account, provider, t, edited, labels.groupRowIds, labelsOf, out)"))
    }

    @Test
    fun `an older version's group goes only after its edited members got their Proton groups, and the others are fetched again`() {
        val legacy = body("private fun removeLegacyGroup(")
        val carry = legacy.indexOf("carryEdits(account, provider, inGroup, edited, links, labelsOf, null)")
        val remove = legacy.indexOf("ContactGroupRows.removeLegacy(provider, account, rowId)")
        assertTrue(legacy, carry >= 0 && remove > carry)
        assertTrue(legacy, legacy.contains("if (inGroup == null || edited == null || carried == null) { out.held++ out.stillThere += rowId return }"))
        assertTrue(legacy, legacy.contains("out.refetch += inGroup - edited"))
        assertTrue(legacy, legacy.contains("} else { out.stillThere += rowId }"))

        val carryEdits = body("private fun carryEdits(")
        assertTrue(carryEdits, carryEdits.contains("if (raw !in edited || labelIds.isNullOrEmpty()) continue"))
        assertTrue(carryEdits, carryEdits.contains("val memberOf = ContactGroupRows.groupsOf(provider, account, raw) ?: return null"))
        assertTrue(carryEdits, carryEdits.contains("val add = ContactGroupLinks.groupsToAdd(labelIds, links, memberOf, only)"))
        assertTrue(carryEdits, carryEdits.contains("if (!ContactGroupRows.addMemberships(provider, account, raw, add)) return null"))
        // Plain functions, off the suspend ones, for the ART limits.
        for (name in listOf("removalPlan", "removeLegacyGroup", "purgeLegacyTombstone", "carryEdits")) {
            assertFalse(name, adapter.contains("suspend fun $name("))
        }
    }

    @Test
    fun `an older version's tombstone is never sent to Proton, and its contacts are brought into the label's group first`() {
        val tomb = body("private fun purgeLegacyTombstone(")
        assertFalse(tomb, tomb.contains("deleteContactLabel") || tomb.contains("apiClient"))
        assertTrue(tomb, tomb.contains("val strays = t.labelId?.let { ContactGroupLinks.strays(it, labelsOf, inLabelGroup) }.orEmpty() - inGroup"))
        val members = tomb.indexOf("carryEdits(account, provider, inGroup, edited, links, labelsOf, null)")
        val strays = tomb.indexOf("carryEdits(account, provider, strays, edited, links, labelsOf, t.labelId)")
        val purge = tomb.indexOf("ContactGroupRows.purge(provider, account, t.rowId)")
        assertTrue(tomb, members >= 0 && strays > members && purge > strays)
        assertTrue(tomb, tomb.contains("if (carried == null) { out.held++ return }"))
        assertTrue(tomb, tomb.contains("out.refetch += (inGroup + strays) - edited"))
        // Only the linked tombstones' deletions are sent, and only by their id.
        val sync = body("private suspend fun syncContactLabels(")
        assertTrue(sync, sync.contains("sendGroupDeletions(accountName, account, provider, plan.protonDeletes, names, groupless)"))
        assertTrue(sync, sync.contains("return ContactLabels(links, names, fetched = true, groupless, plan.gone, plan.legacyStale, plan.legacyTombstones, phoneGroups = groups)"))
    }

    @Test
    fun `an older version's group still on the phone is left out of the uploads, so no label of its old name comes back`() {
        // Carried in objects the large functions hold already (ContactLabels, UploadGroups), so none of them gains a
        // variable kept across its suspension points (the ART and coroutine limits).
        val perform = body("private suspend fun performContactsSync(")
        assertTrue(perform, perform.contains("removeGroupsGoneFromProton(account, parentAccountName, provider, contactLabels, allContacts)"))
        assertFalse(perform, perform.contains("staleGroupRows"))
        assertTrue(perform, perform.contains(
            "uploadDirtyContacts(account, parentAccountName, provider, syncResult, activeConflictIds + waiting, uploadGroups, filterSession)"
        ))
        val prepare = body("private suspend fun prepareUploadLabels(")
        assertEquals(prepare, 2, Regex(Regex.escape("UploadGroups(existingLabelNames, labels.staleGroupRows, ")).findAll(prepare).count())
        // Unread at the sync's start, a linked group may have another name on Proton by now: sent under the old one the contact would
        // leave it there, or go into a second one made for it. It waits (check of the full review's fixes).
        assertTrue(prepare, prepare.contains("own.filter { (name, id) -> list.none { it.id == id && it.name == name } }.keys"))
        assertTrue(prepare, prepare.contains("return UploadGroups(existingLabelNames, labels.staleGroupRows, if (labels.fetched) emptySet() else own.keys)"))
        // Or renamed in web between the two reads.
        assertTrue(prepare, prepare.contains("if (labels.fetched) labels.names.entries.associate { (id, name) -> name to id }"))
        val make = body("private suspend fun createMissingLabels(")
        assertTrue(make, make.indexOf("if (vCard.categories?.values.orEmpty().any { it in groups.unsure }) throw ServerCardUnavailable(") in 0 until make.indexOf("apiClient.createContactLabel("))
        assertTrue(body("private suspend fun uploadDirtyContacts(").contains(
            "filterSession, uploadGroups, pendingCreates, refusedCreates, tally, dirtyContacts.size )"
        ))
        assertTrue(body("private suspend fun uploadModifiedContact(").contains(
            "val vCard = buildVCardFromAndroid(provider, rawContactId, account, tally.phone, uploadGroups.staleGroupRows)"
        ))
        assertTrue(body("private fun buildVCardFromAndroid(").contains("val groupTitle = resolveGroupTitle(provider, groupRowId, staleGroupRows)"))
        assertTrue(body("private fun resolveGroupTitle(").contains(
            "if (groupRowId in staleGroupRows) null else ContactGroupRows.categoryName(provider, groupRowId)"
        ))
        // An upload's new label is linked to a group made on the phone only, never to one this app made (DIRTY = 0).
        val rows = squash(source("ContactGroupRows.kt"))
        assertTrue(rows, rows.contains(
            "\"\$OWN_GROUPS AND \${Groups.DELETED} = 0 AND \${Groups.SOURCE_ID} IS NULL AND \${Groups.DIRTY} = 1 AND \${Groups.TITLE} = ?\""
        ))
    }

    @Test
    fun `the phone's deletions and new names go to Proton by id, and Proton's name comes back on a refusal`() {
        val deletes = body("private suspend fun sendGroupDeletions(")
        assertTrue(deletes, deletes.contains("apiClient.deleteContactLabel(accountName, d.labelId)"))
        assertTrue(deletes, deletes.contains("if (answer.first != 200 && answer.first != 404 && answer.second != 2501) {"))
        assertTrue(deletes, deletes.indexOf("ContactGroupRows.purge(provider, account, d.rowId)") > deletes.indexOf("names.remove(d.labelId)"))
        val renames = body("private suspend fun sendGroupRenames(")
        assertTrue(renames, renames.contains(
            "apiClient.updateContactLabel(accountName, r.label.id, UpdateLabelRequest(name = r.newName, color = color))"
        ))
        // A passing answer (a human verification too, since 2.2.10) sends the name again next sync; only a refusal takes
        // Proton's name back.
        assertTrue(renames, renames.contains("if (!sent && ContactUploadRefusals.isTransient(code, answer.second)) {"))
        assertTrue(renames, renames.contains(
            "val record = ContactGroupLinks.Record(r.rowId, r.label.id, name, retitle = !sent, expectTitle = r.newName)"
        ))
    }

    @Test
    fun `a group made on the phone is linked when its label is made, and uploads name groups as Proton has them`() {
        val modified = body("private suspend fun uploadModifiedContact(")
        assertTrue(modified, modified.contains("createMissingLabels(parentAccountName, account, provider, vCard, uploadGroups, tally.phone)"))
        val create = body("private suspend fun createMissingLabels(")
        assertTrue(create, create.contains("ContactGroupRows.linkMadeOnPhone(provider, account, catName, labelId)"))
        // Ids in the log, never a group's name (and Proton's Error, which can quote it, is left out).
        assertFalse(create, create.contains("'\$catName'"))
        assertTrue(create, create.contains("ProtonApiError.describe(body, withError = false)"))
        // A plan without contact groups (Code 2027, 2.2.10): no other label asked for in that sync.
        assertTrue(create, create.contains("groups.labelsRefused = true"))
        val title = body("private fun resolveGroupTitle(")
        assertTrue(title, title.contains("ContactGroupRows.categoryName(provider, groupRowId)"))
        // A name that cannot be read makes the edit wait; left out, the contact left the group on Proton (full review of 2.2.12).
        val name = java.io.File("src/main/java/me/proton/sync/contacts/ContactGroupRows.kt").readText().substringAfter("fun categoryName(provider")
        assertTrue(name, name.contains("throw android.os.RemoteException(") && name.contains("?: throw IllegalStateException("))
        assertTrue(ContactUploadRefusals.isPassingThrow(android.os.RemoteException("x")))
    }

    @Test
    fun `every group write goes through the account's Groups directory as the sync adapter, with its checks`() {
        val rows = source("ContactGroupRows.kt")
        assertFalse(rows, code(rows).contains("withAppendedId"))
        assertTrue(rows, rows.contains("private fun groups(account: Account) = SyncUtils.asCallerSyncAdapter(Groups.CONTENT_URI, account)"))
        for (write in listOf("provider.update(", "provider.insert(", "provider.delete(")) {
            for (part in rows.split(write).drop(1)) {
                assertTrue(write + part.take(80), part.trimStart().startsWith("groups(account)"))
            }
        }
        assertTrue(rows, squash(rows).contains("\"\${Groups._ID} = ? AND \${Groups.DELETED} = 0 AND \${Groups.SOURCE_ID} = ?\""))
        assertTrue(rows, squash(rows).contains(
            "\"\${Groups._ID} = ? AND \${Groups.DELETED} = 0 AND \${Groups.SOURCE_ID} IS NULL AND \${Groups.DIRTY} = 0\""
        ))
        // Groups of Android or a contacts app are never read, so never touched.
        assertTrue(rows, rows.contains("\"IFNULL(\${Groups.SYSTEM_ID}, '') = '' AND IFNULL(\${Groups.GROUP_IS_READ_ONLY}, 0) = 0 AND \" +"))
        // One contact taken out of one group (2.2.11), nothing else of it.
        assertTrue(rows, squash(rows).contains(
            "ContentProviderOperation.newDelete(memberships(account)) .withSelection( " +
                "\"\${Data.MIMETYPE} = ? AND \${Data.RAW_CONTACT_ID} = ? AND \${GroupMembership.GROUP_ROW_ID} = ?\", " +
                "arrayOf(GroupMembership.CONTENT_ITEM_TYPE, rawContactId.toString(), groupRowId.toString()) )"
        ))
        // The other membership write: through the Data directory as the account's sync adapter (the raw contact keeps its
        // DIRTY flag), for rows read as the account's own.
        assertTrue(rows, rows.contains("private fun memberships(account: Account) = SyncUtils.asCallerSyncAdapter(Data.CONTENT_URI, account)"))
        assertEquals(rows, 2, Regex(Regex.escape("ContentProviderOperation.new")).findAll(rows).count())
        assertTrue(rows, rows.contains("ContentProviderOperation.newInsert(memberships(account))"))
        assertTrue(rows, squash(rows).contains(
            "\"\${RawContacts.ACCOUNT_NAME} = ? AND \${RawContacts.ACCOUNT_TYPE} = ? AND \${RawContacts.DIRTY} = 1 AND \${RawContacts.DELETED} = 0\""
        ))
    }

    @Test
    fun `a download that does not know every group of a contact leaves its memberships as they are`() {
        val mapper = File("src/main/java/me/proton/sync/contacts/ContactsMapper.kt").readText()
        assertTrue(mapper.contains("val managed = if (androidGroupIds == null) MANAGED_MIMETYPES_BUT_GROUPS else MANAGED_MIMETYPES"))
        assertTrue(mapper.contains("MANAGED_MIMETYPES.filter { it != GroupMembership.CONTENT_ITEM_TYPE }.toTypedArray()"))
        assertTrue(mapper.contains("for (groupId in androidGroupIds.orEmpty()) {"))
        val apply = body("private suspend fun applyFetchedContact(")
        assertTrue(apply, apply.contains(
            "val memberships = ContactGroupLinks.memberships( contactMeta.labelIds, contactLabels.groupRowIds, contactLabels.fetched, contactLabels.groupless )"
        ))
        val write = body("private suspend fun writeFetchedContact(")
        assertTrue(write, write.contains(
            "val groupsWritten = ContactGroupLinks.membershipWrite( memberships, contactMeta.labelIds, newRow = target == NEW_ROW, recorded = existing?.serverLabels )"
        ))
        assertEquals(1, Regex(Regex.escape("ContactsMapper.writeContact(")).findAll(code(adapter)).count())
    }
}
