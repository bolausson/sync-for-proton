package me.proton.sync.recovery

import ezvcard.VCard
import me.proton.sync.account.AddressBookMove
import me.proton.sync.backup.IcsSerializer
import me.proton.sync.backup.withPhotosAsImages
import me.proton.sync.contacts.VCardText
import net.fortuna.ical4j.model.component.VEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** B-127: rare faults at the start, in the recovery and in backups. */
class OlderRecoveryFaultsTest {

    private fun source(path: String) = File("src/main/java/me/proton/sync/$path").readText().replace("\r\n", "\n")

    private fun body(path: String, signature: String): String {
        val text = source(path)
        assertEquals(signature, 2, text.split(signature).size)
        return text.substringAfter(signature).substringBefore("\n    }\n").lines().filterNot { it.trim().startsWith("//") }
            .joinToString(" ").replace(Regex("\\s+"), " ")
    }

    @Test
    fun `a conversion ended at its last step leaves a database, and a copy left by one is taken`() {
        val convert = body("db/DatabaseEncryption.kt", "private fun convertInPlace(")
        assertFalse(convert, convert.contains("dbFile.delete()"))
        assertTrue(convert, convert.contains("if (!tmp.renameTo(dbFile)) {"))
        val prepare = body("db/DatabaseEncryption.kt", "fun prepare(context: Context): Prepared {")
        val adopt = prepare.indexOf("if (!dbFile.exists() && !adoptLeftCopy(dbFile, passphrase)) {")
        assertTrue(prepare, adopt > 0)
        // The accounts on the phone are told of a new one, and an adopted copy is no plaintext file to convert.
        assertTrue(prepare, prepare.indexOf("StartOver.markNewDatabase(context)") > adopt)
        assertTrue(prepare, prepare.indexOf("if (!alreadyEncrypted && !isPlaintext(dbFile)) return Prepared(passphrase)") in adopt until prepare.indexOf("convertInPlace("))
        assertTrue(body("db/DatabaseEncryption.kt", "private fun adoptLeftCopy(").contains("it.version > 0 && tableCounts(it).isNotEmpty()"))
    }

    @Test
    fun `cleared storage with an account on the phone is a start-over`() {
        val mark = body("recovery/StartOver.kt", "fun markNewDatabase(")
        assertTrue(mark, mark.contains("if (isFresh(prefs, account.name) || !hasRows(context, account)) continue"))
        for (one in listOf("startOverEventsKey(account.name)", "startOverContactsKey(account.name), true", "openRecords(prefs, account.name)")) assertTrue(one, mark.contains(one))
        // The start-up migration does not rename an account whose settings are gone: that ended in its removal (review of B-127).
        assertTrue(mark, mark.contains(".putBoolean(SyncPreferences.displayNameUserChosenKey(account.name), true)"))
        assertTrue(mark, mark.indexOf("putBoolean(MARKS_OWED, true)") > 0)
        val prepare = body("db/DatabaseEncryption.kt", "fun prepare(context: Context): Prepared {")
        assertTrue(prepare, prepare.contains("StartOver.markIfOwed(context)"))
        val rename = body("ProtonSyncApp.kt", "fun renameParentAccount(")
        assertTrue(rename, rename.contains("if (added != null && am.getAccountsByType(ACCOUNT_TYPE).any { it.name == oldParent.name }) undoRename(am, added, oldParent.name) false"))
        // Noted before the account is there, and as over once the old one is gone, so the next start takes a broken one back.
        val order = listOf(
            "putString(SyncPreferences.KEY_RENAME_UNDER_WAY,", "am.addAccountExplicitly(newParent", "putBoolean(SyncPreferences.KEY_RENAME_CALENDARS_MOVED, true).commit()",
            "moveCalendars(oldParent.name, desired)", "renameAccountInPrefs(oldParent.name, desired, moved = true)", "am.removeAccountExplicitly(oldParent) renameIsOver()"
        ).map { rename.indexOf(it) }
        assertTrue(rename, order.none { it < 0 } && order == order.sorted())
        val undo = body("ProtonSyncApp.kt", "private fun undoRename(")
        // The calendars first: removed with the account it added, their events would read as deleted on the phone. What never moved
        // stays as it is, and where one does not come back the added account stays with it.
        val steps = listOf(
            "(!prefs.getBoolean(SyncPreferences.KEY_RENAME_CALENDARS_MOVED, false) || step(\"the calendars\") { moveCalendars(added.name, oldName) }) &&",
            "contactSyncDao().renameAccount(added.name, oldName) } } &&", "calendarSyncDao().renameAccount(added.name, oldName) } } &&",
            "calendarEventSyncDao().renameAccount(added.name, oldName) } } &&",
            "(!prefs.getBoolean(SyncPreferences.KEY_RENAME_SETTINGS_MOVED, false) || step(\"the settings\") { renameAccountInPrefs(added.name, oldName, moved = false) }) &&",
            "am.setUserData(it, SyncConstants.EXTRA_PARENT_ACCOUNT_NAME, oldName)", "} && step(\"the new account\") { am.removeAccountExplicitly(added) }"
        ).map { undo.indexOf(it) }
        assertTrue(undo, steps.none { it < 0 } && steps == steps.sorted())
        val broken = body("ProtonSyncApp.kt", "private fun finishBrokenRename(")
        assertTrue(broken, broken.contains("if (added != null && accounts.any { it.name == names[0] }) return undoRename(am, added, names[0]) renameIsOver() return true"))
        val start = body("ProtonSyncApp.kt", "private fun migrateParentAccountNames(")
        assertTrue(start, start.indexOf("if (!finishBrokenRename(am)) return") in 0 until start.indexOf("for (oldParent in parents)"))
        assertEquals(3, source("db/daos/SyncDaos.kt").split("UPDATE OR REPLACE ").size - 1)
        // Without the permissions, which clearing the storage takes, nobody knows: more is asked then, and nothing lost.
        assertTrue(source("recovery/StartOver.kt").substringAfter("private fun hasRows(").substringBefore("private fun opensAgain(").contains("catch (e: Exception) {\n        true"))
    }

    @Test
    fun `an address book whose move broke off keeps its contacts (review of B-127)`() {
        assertEquals(AddressBookMove.Step.MOVE, AddressBookMove.next(false, 5))
        // The new one stands there: it was taken for done, and the old one went with its contacts. Now what is left in it moves.
        assertEquals(AddressBookMove.Step.MOVE, AddressBookMove.next(true, 5))
        assertEquals("done but for this", AddressBookMove.Step.REMOVE_OLD, AddressBookMove.next(true, 0))
        assertEquals(AddressBookMove.Step.MOVE, AddressBookMove.next(false, 0))
        // Without the permission nobody knows: nothing is added or removed.
        for (there in listOf(true, false)) assertEquals(AddressBookMove.Step.WAIT, AddressBookMove.next(there, null))
        val move = body("ProtonSyncApp.kt", "private fun moveAddressBook(")
        assertTrue(move, move.contains("AddressBookMove.next(there, rawContactsIn(oldAb))"))
        // An update answers -1, and throws nothing, where the provider ended in it (full review): nothing goes with the old one then,
        // before its settings row is touched.
        val left = move.indexOf("if (rawContactsIn(oldAb) != 0) {")
        assertTrue(move, left > move.indexOf("contentResolver.update( rawUri,") && left < move.indexOf("AccountProvisioner.writeContactsSettings("))
        val app = java.io.File("src/main/java/me/proton/sync/ProtonSyncApp.kt").readText()
        assertEquals("the calendars and the groups", 2, app.split(".also { check(it >= 0) { \"no answer\" } }").size - 1)
        // The mark stays only where the calendars may have moved: not on a phone that has no calendar storage, or no permission for it.
        assertTrue(app.contains("if (e !is IllegalStateException) prefsForHolds.edit().remove(SyncPreferences.KEY_RENAME_CALENDARS_MOVED).commit()"))
        // The groups before the contacts, which would be in none without them, and back with them where the contacts did not move.
        val order = listOf("am.addAccountExplicitly(newAb", "fresh = newAb", "groupsMoved = true val groups = moveGroups(oldAb, desired)", "contentResolver.update( rawUri,", "fresh = null groupsMoved = false", "am.removeAccountExplicitly(oldAb) SyncLog.i(").map { move.indexOf(it) }
        assertTrue(move, order.none { it < 0 } && order == order.sorted())
        assertTrue(move, move.contains("val back = !groupsMoved || try { moveGroups(newAb, oldAb.name); true } catch (_: Exception) { false } if (back) fresh?.let { am.removeAccountExplicitly(it) }"))
        // One of the two gone at once keeps the contacts switch.
        assertTrue(move, move.contains("if (ContentResolver.getSyncAutomatically(oldAb, SyncConstants.AUTHORITY_CONTACTS)) switchContactsOn(newAb, parentName); true } catch (e: Exception) { false } if (!switched) return false return try { am.removeAccountExplicitly(oldAb)"))
        assertTrue("groups of two books that came together", move.contains("if (there) joinTwinGroups(newAb)"))
        assertTrue(body("ProtonSyncApp.kt", "private fun rawContactsIn(").contains("catch (e: Exception) { null"))
    }

    @Test
    fun `two Proton accounts whose names change never share an address book (review of B-127)`() {
        val pass = body("ProtonSyncApp.kt", "private fun moveAddressBooks(")
        assertTrue(pass, pass.indexOf("if (SyncUtils.isAddressBookOfAnother(am, desired, parentName)) {") in 0 until pass.indexOf("if (moveAddressBook(am, oldAb, desired, parentName)) moved = true else failed = true"))
        // Names exchanged: one steps aside, and only then.
        assertTrue(pass, pass.contains("return !failed && moveAddressBook(am, book, generateSequence(book.name + MOVING) { it + MOVING }.first { it !in taken }, parentName)"))
        assertTrue("not aside twice", pass.contains("if (!oldAb.name.endsWith(MOVING)) waiting = oldAb to parentName"))
        // Nobody takes a name another account's address book still has: the rename, its dialog, a sign-in, a restore.
        assertTrue(body("ProtonSyncApp.kt", "fun renameParentAccount(").contains("if (SyncUtils.isAddressBookOfAnother(am, desired, oldParent.name)) {"))
        assertTrue(body("settings/SyncSettingsActivity.kt", "private fun applyDisplayNameRename(").contains("|| SyncUtils.isAddressBookOfAnother(am, newName, account.name)) {"))
        assertTrue(source("account/LoginActivity.kt").contains("isAddressBookOfAnother(android.accounts.AccountManager.get(this), chosenName, chosenName)"))
        assertTrue(source("backup/AccountProvisioner.kt").substringBefore("accountManager.addAccountExplicitly(account, null, null)").contains("check(!SyncUtils.isAddressBookOfAnother(accountManager, displayName, displayName))"))
        assertTrue(source("backup/ImportManager.kt").contains("it.name == displayName && !me.proton.sync.SyncUtils.isAddressBookOfAnother(am, displayName, displayName)"))
        // Found by its link while it still has the old name, for the card's switch too.
        assertTrue(source("SyncUtils.kt").contains("?: if (isAddressBookOfAnother(am, parentAccount.name, parentAccount.name)) parentAccount.name + \" (contacts)\" else parentAccount.name"))
    }

    @Test
    fun `contacts get the groups they lack on the phone, once`() {
        val links = mapOf("friends" to 81L, "work" to 82L)
        fun back(memberOf: Set<Long>, recorded: String? = "friends,work", listed: String? = null, edited: Boolean = false, rules: Boolean = false, unmade: Set<String> = emptySet()) =
            me.proton.sync.contacts.ContactGroupLinks.missingGroups(recorded, listed, links, unmade, memberOf, setOf(81, 82, 90), edited, rules)
        fun lost(memberOf: Set<Long>, recorded: String? = "friends,work", listed: String? = null, edited: Boolean = false, rules: Boolean = false) =
            back(memberOf, recorded, listed, edited, rules)?.add.orEmpty()
        // Its membership names the old group, 80, which went with the old account; or it is gone too.
        assertEquals(setOf(81L, 82L), lost(setOf(80)))
        assertEquals(setOf(80L), back(setOf(80, 82))!!.remove)
        assertEquals(setOf(81L, 82L), lost(emptySet()))
        assertEquals(setOf(82L), lost(setOf(81)))
        assertEquals("nothing lost", null, back(setOf(81, 82, 90)))
        // Taken out of a group on the phone: by an edit that waits, or one a contact rule keeps off Proton (review).
        assertEquals(emptySet<Long>(), lost(emptySet(), edited = true))
        assertEquals(emptySet<Long>(), lost(setOf(81), edited = true))
        assertEquals(emptySet<Long>(), lost(emptySet(), rules = true))
        assertEquals("but not where it names a group that is gone", setOf(81L, 82L), lost(setOf(80), edited = true, rules = true))
        // Straight from 2.2.7 or older, which kept no record: what Proton lists. Put into a group there in web, the phone never heard
        // of it, and the next edit took the contact out again (the owner's 2B, 2026-12-22). Not with an edit waiting, or under a rule.
        assertEquals(setOf(81L), lost(setOf(80), recorded = null, listed = "friends"))
        assertEquals(setOf(81L), lost(emptySet(), recorded = null, listed = "friends"))
        assertEquals(setOf(81L), lost(setOf(82, 90), recorded = null, listed = "friends"))
        assertEquals(emptySet<Long>(), lost(emptySet(), recorded = null, listed = "friends", edited = true))
        assertEquals(emptySet<Long>(), lost(emptySet(), recorded = null, listed = "friends", rules = true))
        // Only added to: a group web took it out of then, or one made on the phone, stays.
        assertEquals(null, back(setOf(82, 90), recorded = null, listed = ""))
        for (none in listOf("", "unknown")) assertEquals(none, emptySet<Long>(), lost(setOf(80), recorded = none, listed = "friends"))
        // A mark in the record's place is none.
        for (mark in listOf("!stale", me.proton.sync.contacts.ContactNameRepair.STALE_NAME)) assertEquals(mark, setOf(81L), lost(setOf(80), recorded = mark, listed = "friends"))
        // A group that could not be made on the phone in this sync: the look is not done yet.
        assertFalse(back(setOf(80), recorded = "friends,new", unmade = setOf("new"))!!.whole)
        assertTrue(back(setOf(80), unmade = setOf("new"))!!.whole)
        val drift = body("contacts/ContactsSyncAdapter.kt", "private suspend fun contactsWithGroupDrift(")
        assertTrue(drift, drift.indexOf("giveBackGroups(account, parentAccountName, provider, existingMappings, allContacts, dirtyRawContactIds, labels, unwritten)") in
            0 until drift.indexOf("if (!labels.fetched) {"))
        val heal = body("contacts/ContactsSyncAdapter.kt", "private fun giveBackGroups(")
        // The look before the upload sees the edited contacts alone, so it does not end it; an edit without its groups waits.
        assertTrue(heal, heal.contains("if (whole && unwritten == null) prefs.edit().putBoolean(key, true).apply()"))
        assertTrue(heal, heal.contains("if (memberOf.any { it !in rows }) unwritten?.add(id)"))
        assertTrue(heal, heal.contains("if (back.whole && ContactGroupRows.changeMemberships(provider, account, raw, back.add.toList(), back.remove.toList(), onlyClean = raw !in edited)) {"))
        // On a phone that marks a contact for a row the sync itself added it would go up as the user's edit (second review).
        assertTrue(heal, heal.contains("if (raw !in edited) phone.settleGroups(raw, before, back.add, back.remove)"))
        // Told by the rows from before the groups were written: an edit saved right after that is none of the sync's own (B-125).
        assertTrue(heal, heal.indexOf("val before = if (raw in edited) null else phone.rows(raw)") in 0 until heal.indexOf("ContactGroupRows.changeMemberships("))
        assertTrue(heal, heal.contains("if (memberships == null || rows == null) { unwritten?.addAll(mappings.keys) return }"))
        assertTrue(heal, heal.contains("val mayDiffer = StartOverContacts.holdsEdits("))
        assertTrue(heal, heal.contains("val listed = headers.associate { it.id to labelKey(it.labelIds) }"))
        assertTrue(heal, heal.contains("val unmade = labels.names.keys - labels.groupRowIds.keys - labels.groupless"))
        assertTrue(heal, heal.contains("var whole = labels.fetched"))
        assertTrue(heal, heal.contains("mapping.serverLabels, listed[id], labels.groupRowIds, unmade, memberOf, rows, edited = raw in edited, mayDiffer = mayDiffer"))
        assertTrue(body("contacts/ContactsSyncAdapter.kt", "private suspend fun prepareForUpload(").contains("if (edited.isEmpty()) return waiting"))
        val join = body("ProtonSyncApp.kt", "private fun joinTwinGroups(")
        assertTrue(join, join.indexOf("put(android.provider.ContactsContract.CommonDataKinds.GroupMembership.GROUP_ROW_ID, kept)") in
            0 until join.indexOf("contentResolver.delete(SyncUtils.asCallerSyncAdapter(groups, book)"))
        assertTrue(body("ProtonSyncApp.kt", "private fun moveAddressBooks(").contains("!= parentName }.mapTo(taken) { it.name }"))
        assertTrue(heal, heal.contains("continue } whole = false unwritten?.add(id)"))
        assertTrue(source("ProtonSyncApp.kt").replace(Regex("\\s+"), " ").contains("SyncUtils.asCallerSyncAdapter(android.provider.ContactsContract.Groups.CONTENT_URI, from), android.content.ContentValues().apply { put(android.provider.ContactsContract.Groups.ACCOUNT_NAME, to) }"))
    }

    @Test
    fun `a calendar backup makes no calendar server write to the guests`() {
        val event = IcsSerializer.parseFaithfully(
            listOf(
                "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//Test//EN", "BEGIN:VEVENT", "UID:a@example.test", "DTSTAMP:20261222T100000Z",
                "DTSTART:20261223T100000Z", "SUMMARY:Sample", "ORGANIZER;CN=Ann:mailto:ann@example.test",
                "ATTENDEE;ROLE=REQ-PARTICIPANT;SCHEDULE-AGENT=SERVER:mailto:ben@example.test", "ATTENDEE:mailto:cat@example.test", "END:VEVENT", "END:VCALENDAR", ""
            ).joinToString("\r\n")
        ).getComponent<VEvent>("VEVENT")
        assertNotNull(event)
        val text = IcsSerializer.serialize("-//Test//EN", "", listOf(event), emptyMap()).replace("\r\n ", "")
        val lines = text.lines().filter { it.startsWith("ORGANIZER") || it.startsWith("ATTENDEE") }
        assertEquals(text, 3, lines.size)
        for (line in lines) assertEquals(line, 1, line.split("SCHEDULE-AGENT=NONE").size - 1)
        assertFalse(text, text.contains("SCHEDULE-AGENT=SERVER"))
        assertTrue(text, lines.any { it.contains("ROLE=REQ-PARTICIPANT") })
    }

    @Test
    fun `a contacts backup holds an imported photo as an image`() {
        val bytes = byteArrayOf(-1, -40, -1, 7, -39, 1, 2, 3)
        val base64 = java.util.Base64.getEncoder().encodeToString(bytes)
        fun card(photo: String): VCard = VCardText.read("BEGIN:VCARD\r\nVERSION:4.0\r\nFN:Sample\r\n$photo\r\nEND:VCARD\r\n")!!
        val written = VCardText.of(withPhotosAsImages(card("PHOTO;ENCODING=b;TYPE=JPEG:$base64")))
        assertTrue(written, written.replace("\r\n ", "").contains("data:image/jpeg;base64"))
        assertEquals(bytes.toList(), VCardText.read(written)!!.photos.single().data.toList())
        // A link stays one.
        assertEquals("https://example.test/a.jpg", withPhotosAsImages(card("PHOTO:https://example.test/a.jpg")).photos.single().url)
    }

    @Test
    fun `a full re-sync the app may not do says so, and a contact kept beside its copy gets a UID of its own`() {
        val screen = source("settings/SyncSettingsActivity.kt")
        assertEquals("both directions", 2, screen.split("if (unpermittedSyncTypes.isNotEmpty()) showUnpermitted()\n").size - 1)
        assertTrue(body("settings/SyncSettingsActivity.kt", "private fun sectionsStillEnabled(").contains("contactsOn && !contactsAllowed"))
        val uid = body("contacts/ContactsSyncAdapter.kt", "private fun pendingCreateUid(")
        assertTrue(uid, uid.contains("owner != null && owner != rawContactId"))
        assertFalse(File("src/main/res/values-mt/strings.xml").readText().contains("it-telefown"))
    }
}
