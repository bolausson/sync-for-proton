package me.proton.sync.contacts

import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Event
import android.provider.ContactsContract.CommonDataKinds.Nickname
import android.provider.ContactsContract.CommonDataKinds.Note
import android.provider.ContactsContract.CommonDataKinds.Organization
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.Relation
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.ContactsContract.CommonDataKinds.StructuredPostal
import me.proton.sync.contacts.FakePhone.Companion.job
import me.proton.sync.contacts.FakePhone.Companion.name
import me.proton.sync.contacts.filter.Condition
import me.proton.sync.contacts.filter.ContactFilterSession
import me.proton.sync.contacts.filter.FilterRule
import me.proton.sync.contacts.filter.FilterRuleSet
import me.proton.sync.contacts.filter.RuleAction
import me.proton.sync.contacts.filter.RuleDirection
import me.proton.sync.contacts.filter.RuleField
import me.proton.sync.contacts.filter.RuleOp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.random.Random

/**
 * A contact whose sync record an upload of 2.2.9 left ahead of Proton's time (the phone's clock ran ahead) is looked at once
 * more, as an edit made on Proton since may be hidden behind that record (2.2.10, round 10). Its card settles which it is:
 * the phone holds all Proton has, and keeps its rows, which can hold what 2.2.9 never sent and a download would delete (round
 * 8's last finding); or Proton has something the phone lacks, and the contact counts as changed there (R10-REV-9). Through
 * the upload's own steps (ProtonFieldForms.holdsAll, [FakePhone]). Made-up values only.
 */
class HoldsAllTest {

    /** A contact made on the phone that holds everything 2.2.9 sent wrongly or not at all. */
    private fun phoneOnly() = FakePhone().apply {
        name("Sample", "Person")
        job("Acme Samples", "Engineer")
        job("Beta Samples", "Manager")
        add(Organization.CONTENT_ITEM_TYPE, Organization.DEPARTMENT to "Tests")
        add(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME to "Al")
        add(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME to "Bert")
        add(
            StructuredPostal.CONTENT_ITEM_TYPE, StructuredPostal.POBOX to "PO Box 5", StructuredPostal.NEIGHBORHOOD to "Rear building",
            StructuredPostal.STREET to "Main Street 1", StructuredPostal.CITY to "Sampletown", StructuredPostal.TYPE to StructuredPostal.TYPE_CUSTOM,
            StructuredPostal.LABEL to "Workshop"
        )
        add(Relation.CONTENT_ITEM_TYPE, Relation.NAME to "Sample Mentor", Relation.TYPE to Relation.TYPE_CUSTOM, Relation.LABEL to "Mentor")
        add(Phone.CONTENT_ITEM_TYPE, Phone.NUMBER to "+1 (202) 555-0100", Phone.TYPE to Phone.TYPE_CUSTOM, Phone.LABEL to "Reception")
        add(Phone.CONTENT_ITEM_TYPE, Phone.NUMBER to "+12025550101", Phone.TYPE to Phone.TYPE_WORK_MOBILE)
        add(Email.CONTENT_ITEM_TYPE, Email.ADDRESS to "Sample@Example.test", Email.TYPE to Email.TYPE_CUSTOM, Email.LABEL to "School")
        add(Email.CONTENT_ITEM_TYPE, Email.ADDRESS to "admin@server")
        add(Note.CONTENT_ITEM_TYPE, Note.NOTE to "Meet at the station by the clock. Ring twice, the bell is old and does not always sound. ")
        add(Event.CONTENT_ITEM_TYPE, Event.START_DATE to "1990-02-15", Event.TYPE to Event.TYPE_BIRTHDAY)
        add(Event.CONTENT_ITEM_TYPE, Event.START_DATE to "2001-06-30", Event.TYPE to Event.TYPE_CUSTOM, Event.LABEL to "Graduation")
        add(PhoneFields.SIP_ROW, *PhoneFields.sipColumns("one@example.test").toList().toTypedArray())
        photo = byteArrayOf(1, 2, 3)
    }

    private fun FakePhone.held() = rows.map { "${it.mimeType} ${it.columns.filterValues { value -> !value.isNullOrEmpty() }.toSortedMap()}" }

    /** [proton] with the line that starts with [property] made [line], or with [line] beside the others. */
    private fun ProtonCopy.with(line: String, property: String? = null): ProtonCopy {
        val lines = lines().toMutableList()
        if (property == null) lines += line else lines[lines.indexOfFirst { it.startsWith(property) }] = line
        return ProtonCopy.of(*lines.toTypedArray(), fn = card.formattedName.value)
    }

    @Test
    fun `what only the phone has is no change on Proton, and stays where a download would have deleted it`() {
        val phone = phoneOnly()
        val proton = phone.uploadBy229()
        // 2.2.9 left these out, or sent them as something else.
        assertEquals(listOf("ORG:Tests"), proton.lines("ORG"))
        assertEquals(listOf("NICKNAME:Bert"), proton.lines("NICKNAME"))
        assertNull(proton.card.addresses.single().poBox)
        assertEquals(listOf("reception"), proton.card.telephoneNumbers.first().parameters.types.toList())
        assertTrue(phone.holdsAll(proton))
        val before = phone.held()
        phone.look(proton)
        assertEquals("the in-place repair adds, it takes nothing", before, phone.held())
        // The download that went before it, for the record alone, did not.
        val downloaded = phoneOnly().apply { download(proton) }
        assertNotEquals(before.sorted(), downloaded.held().sorted())
        assertEquals(listOf<String?>(null), downloaded.column(StructuredPostal.CONTENT_ITEM_TYPE, StructuredPostal.POBOX))
        assertEquals(listOf("Bert"), downloaded.column(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME))
        // And what 2.2.9 did not send goes up with the next edit.
        phone.add(Note.CONTENT_ITEM_TYPE, Note.NOTE to "Fixture edit")
        assertEquals("PO Box 5", phone.upload(proton).card.addresses.single().poBox)
    }

    @Test
    fun `whatever Proton has that the phone lacks is a change made there`() {
        val phone = phoneOnly()
        val proton = phone.uploadBy229()
        for ((line, instead) in listOf(
            "TEL;TYPE=cell:+12025550199" to null, "TEL;TYPE=reception:+12025550199" to "TEL;TYPE=reception", "EMAIL:new@example.test" to null,
            "NOTE:Another note" to null, "NOTE:Meet at the harbour." to "NOTE", "URL:https://example.test/new" to null,
            "ORG:Gamma Samples" to "ORG", "ORG:Tests;Second unit" to "ORG", "TITLE:Director" to "TITLE:Engineer", "ROLE:Sampler" to null,
            "NICKNAME:Bertie" to "NICKNAME", "RELATED;TYPE=spouse:Sample Spouse" to null, "BDAY:19900216" to "BDAY",
            "ANNIVERSARY:20100601" to null, "X-SIP:two@example.test" to "X-SIP", "X-ABDATE:2002-06-30" to "X-ABDATE", "N:Person;Samuel;;;" to "N",
            "ADR;TYPE=home:;;Second Street 2;Sampletown;;;" to null, "ADR;TYPE=workshop:;;Main Street 1;Othertown;;;" to "ADR",
            "PHOTO;PREF=1:data:image/jpeg;base64,/9j/" to "PHOTO",
        )) assertFalse("$line instead of $instead", phone.holdsAll(proton.with(line, instead)))
        // A display name changed in web, and one added there in front of the phone's.
        assertFalse(phone.holdsAll(ProtonCopy.of(*proton.lines().toTypedArray(), fn = "Sample Q. Person")))
        assertTrue("the copy the lines are put on", phone.holdsAll(ProtonCopy.of(*proton.lines().toTypedArray())))
    }

    @Test
    fun `what the phone never shows of Proton's, or shows as Proton has it, is none`() {
        val phone = phoneOnly()
        val proton = phone.uploadBy229()
        for ((line, instead) in listOf(
            // Beside those a download writes: an upload keeps them (ShownFields).
            "TITLE:Third title" to null, "ORG:Gamma Samples" to null, "NICKNAME:Bertie" to null, "NICKNAME:Bert,Bertie" to "NICKNAME",
            // Another program's field, and one the phone shows alike.
            "X-SOCIALPROFILE;TYPE=example:https://example.test/profile" to null, "BDAY;VALUE=text:1990-02-15" to "BDAY",
            // A type says nothing: 2.2.9 sent many of the phone's as none.
            "TEL;TYPE=home:+1-202-555-0101" to "TEL:",
        )) assertTrue("$line instead of $instead", phone.holdsAll(proton.with(line, instead)))
        // Android has no column for a further street line; and a second SIP address goes into the phone's rows in place, as no
        // download up to 2.2.9 wrote it.
        val address = FakePhone().apply {
            add(StructuredPostal.CONTENT_ITEM_TYPE, StructuredPostal.STREET to "Main Street 1", StructuredPostal.CITY to "Sampletown", StructuredPostal.TYPE to StructuredPostal.TYPE_HOME)
            add(PhoneFields.SIP_ROW, *PhoneFields.sipColumns("one@example.test").toList().toTypedArray())
        }
        val here = address.uploadBy229()
        assertTrue(address.holdsAll(here.with("ADR;TYPE=home:;;Main Street 1,Second floor;Sampletown;;;", "ADR")))
        assertTrue(address.holdsAll(here.with("ADR;TYPE=home:PO Box 7;;Main Street 1;Sampletown;;;", "ADR")))
        val more = here.with("X-SIP:two@example.test")
        assertTrue(address.holdsAll(more))
        address.look(more)
        assertEquals(listOf("one@example.test", "two@example.test"), address.column(PhoneFields.SIP_ROW, "data1"))
        // Deleted there: nothing the phone lacks, and nothing tells it from what 2.2.9 never sent.
        assertTrue(phone.holdsAll(ProtonCopy.of(*proton.lines().filterNot { it.startsWith("NOTE") }.toTypedArray())))
    }

    @Test
    fun `rows an older download left short count as whole, as the repair makes them`() {
        val proton = ProtonCopy.of(
            "TEL;TYPE=Reception:+12025550100", "TEL;VALUE=uri;TYPE=cell:tel:+1-202-555-0102", "ADR;TYPE=Workshop:PO Box 7;Building B;Long Street 12;Sampletown;;12345;Sampleland",
            "NOTE:Meet at the ", " station by the clock.", "X-SIP:one@example.test", "X-SIP:two@example.test", "BDAY:19900215T000000Z", "TITLE:One", "TITLE:Two",
        )
        val phone = FakePhone().apply {
            downloadBy229(proton)
            // 2.2.7's empty number, and the birthday 2.2.0 dropped.
            edit(Phone.CONTENT_ITEM_TYPE, Phone.NUMBER to null) { it[Phone.NUMBER] == "+1-202-555-0102" }
            delete(Event.CONTENT_ITEM_TYPE)
            dirty = false
        }
        assertTrue(phone.holdsAll(proton))
        assertTrue(FakePhone().apply { download(proton) }.holdsAll(proton))
        assertFalse(phone.holdsAll(proton.with("TEL:+12025550199")))
    }

    @Test
    fun `a name Android shortened, split or put elsewhere is Proton's all the same`() {
        // Proton's display name is more than its parts, and the phone's is made of these (serverDisplayNameToRestore).
        val long = ProtonCopy.of("N:Person;Sample;;;", fn = "Sample Person Exampleton")
        val shortened = FakePhone().apply { name("Sample", "Person"); dirty = false; recordedFn = "Sample Person Exampleton" }
        assertTrue(shortened.holdsAll(long))
        assertFalse("renamed on Proton", shortened.holdsAll(ProtonCopy.of("N:Person;Simple;;;", fn = "Simple Person Exampleton")))
        // No structured name on Proton: the provider split the address and joined it without its dot (isAndroidsOwnDerivation).
        val address = ProtonCopy.of("NOTE:Kept", fn = "app@example.com")
        val split = FakePhone().apply {
            add(
                StructuredName.CONTENT_ITEM_TYPE, StructuredName.GIVEN_NAME to "app@example", StructuredName.FAMILY_NAME to "com",
                StructuredName.DISPLAY_NAME to "app@example com"
            )
            add(Note.CONTENT_ITEM_TYPE, Note.NOTE to "Kept")
            recordedFn = "app@example.com"
        }
        assertTrue(split.holdsAll(address))
        assertFalse(split.holdsAll(ProtonCopy.of("NOTE:Kept", fn = "other@example.com")))
        // The display name where the name mode put it.
        for (mode in ContactNameMode.entries) {
            assertTrue("$mode", FakePhone(mode).apply { downloadBy229(address) }.holdsAll(address))
            assertFalse("$mode", FakePhone(mode).apply { downloadBy229(address) }.holdsAll(ProtonCopy.of("NOTE:Kept", fn = "other@example.com")))
        }
    }

    @Test
    fun `Proton's other display names stay with their contact, and so do the numbers that reached the phone empty`() {
        // Proton web's order: the preferred name first, the phone's own among the others (B-100).
        val card = "FN;PREF=1:Sample Person\r\nFN;PREF=2:Other Name"
        val proton = ProtonCopy("BEGIN:VCARD\r\nVERSION:4.0\r\n$card\r\nUID:proton-web-1234\r\nEND:VCARD", "BEGIN:VCARD\r\nVERSION:4.0\r\nNOTE:Kept\r\nEND:VCARD")
        for (shown in listOf("Sample Person", "Other Name")) {
            // 2.2.7 showed the least preferred one, and its record says so.
            val phone = FakePhone().apply {
                download(proton)
                edit(StructuredName.CONTENT_ITEM_TYPE, StructuredName.DISPLAY_NAME to shown)
                recordedFn = shown
                dirty = false
            }
            assertTrue(shown, phone.holdsAll(proton))
            assertFalse(shown, phone.holdsAll(ProtonCopy(proton.signed, proton.encrypted.replace("NOTE:Kept", "NOTE:Changed"))))
        }
        val gone = ProtonCopy.of("TEL;VALUE=uri;TYPE=cell:tel:+1-202-555-0102", "TEL;TYPE=home:+12025550100")
        val phone = FakePhone().apply {
            downloadBy229(gone)
            edit(Phone.CONTENT_ITEM_TYPE, Phone.NUMBER to null) { it[Phone.NUMBER] == "+1-202-555-0102" }
            dirty = false
        }
        assertTrue(phone.holdsAll(gone))
        phone.delete(Phone.CONTENT_ITEM_TYPE) { it[Phone.NUMBER] == null }
        assertFalse("a number without a row is one the phone lacks", phone.holdsAll(gone))
    }

    @Test
    fun `an edit one of the user's rules held back is no change made on Proton, and the rows stay (R13-CON-3)`() {
        // "Don't sync, To Proton" for a note that contains "private", as the reviewers' replay had it.
        val rules = FilterRuleSet(rules = listOf(FilterRule(
            "r", "n", action = RuleAction.EXCLUDE, direction = RuleDirection.UPLOAD,
            conditions = listOf(Condition(RuleField.NOTE, RuleOp.CONTAINS, values = listOf("private")))
        )))
        val session = ContactFilterSession.forTest(emptySet(), rules)
        // Synced under 2.2.9 on a phone whose clock ran ahead, so its record is ahead of Proton's time; then its note was changed,
        // which the rule kept from Proton, and the contact is clean.
        val proton = ProtonCopy.of("TEL:+12025550111", "NOTE:Hello")
        fun edited(change: FakePhone.() -> Unit) = FakePhone().apply { downloadBy229(proton); change(); dirty = false }
        val held = edited { edit(Note.CONTENT_ITEM_TYPE, Note.NOTE to "private: the code is 1234") }
        // Proton's "Hello" is not on the phone: the look took that for a change on Proton and wrote Proton's copy over the rows.
        assertFalse(held.holdsAll(proton))
        assertTrue(session.keepsFromProton(held.card()))
        assertEquals(ContactsRunNotes.Look.KEPT, ContactsRunNotes.Look.of(held.holdsAll(proton)) { session.keepsFromProton(held.card()) })
        // Without such a rule, or with one that does not match the phone's copy, it is a change made on Proton, as before.
        val noRule = ContactFilterSession.forTest(emptySet())
        assertEquals(ContactsRunNotes.Look.LACKS, ContactsRunNotes.Look.of(held.holdsAll(proton)) { noRule.keepsFromProton(held.card()) })
        val other = edited { edit(Note.CONTENT_ITEM_TYPE, Note.NOTE to "Hello again") }
        assertEquals(ContactsRunNotes.Look.LACKS, ContactsRunNotes.Look.of(other.holdsAll(proton)) { session.keepsFromProton(other.card()) })
        // An edit that adds only: the phone holds all Proton has, and nothing asks the rules.
        val added = edited { add(Note.CONTENT_ITEM_TYPE, Note.NOTE to "private: more") }
        assertEquals(ContactsRunNotes.Look.HOLDS_ALL, ContactsRunNotes.Look.of(added.holdsAll(proton)) { error("not asked") })
        // Judged as the upload judges it, after the steps on its name and before Proton's fields go on it; uncounted, as nothing
        // of it goes up in this run.
        val holds = body("private fun phoneHoldsAll(")
        assertTrue(holds, holds.indexOf("val sent = VCard(upload)") in 0 until holds.indexOf("ProtonFieldForms.holdsAll(upload, server,"))
        assertTrue(holds, holds.contains("return ContactsRunNotes.Look.of(holdsAll) { keptByRule(sent, existing, filterSession) }"))
        val kept = body("private fun keptByRule(")
        assertTrue(kept, kept.contains(
            "if (filterSession == null) { return if (StartOverContacts.holdsEdits(me.proton.sync.contacts.filter.ContactFilterStore.load(context, mapping.accountName))) null else false } " +
                "stripInventedName(card, mapping) preserveServerDisplayName(card, mapping) return filterSession.keepsFromProton(card)"
        ))
        // Where the rules cannot be judged this run (no session for want of the groups) and one can hold an edit back, nothing is
        // settled: neither the rows nor the record, which would hide a change made on Proton for good (review of R13-CON-3).
        assertEquals(ContactsRunNotes.Look.UNJUDGED, ContactsRunNotes.Look.of(held.holdsAll(proton)) { null })
        assertEquals(ContactsRunNotes.Look.HOLDS_ALL, ContactsRunNotes.Look.of(added.holdsAll(proton)) { null })
        val look = body("private suspend fun lookAgain(")
        val unjudged = look.indexOf("if (look == ContactsRunNotes.Look.UNJUDGED) { activeConflictIds += contactMeta.id runNotes?.lookedAgain(look) return null }")
        assertTrue(look, unjudged in 0 until look.indexOf("contactSyncDao."))
        assertTrue(body("private suspend fun applyFetchedContact(").contains("filterSession, activeConflictIds) ?: return ContactStep.HELD_FOR_RULES"))
        assertTrue(File("src/main/java/me/proton/sync/contacts/ContactsSyncAdapter.kt").readText().contains("HELD_FOR_RULES(recordsGroups = false, settlesNameLayout = false)"))
        val upload = body("private suspend fun uploadModifiedContact(")
        assertTrue(upload, upload.contains("?.also { built -> stripInventedName(built, mapping) } ?.also { built -> preserveServerDisplayName(built, mapping) }"))
        assertTrue(File("src/main/java/me/proton/sync/contacts/filter/ContactFilterSession.kt").readText().replace(Regex("\\s+"), " ").contains(
            "fun keepsFromProton(vCard: VCard): Boolean = applies && resolve(evaluator.evaluate(VCardContactView(vCard), RuleDirection.UPLOAD)) == RuleAction.EXCLUDE"
        ))
    }

    @Test
    fun `over many contacts, only a change a download would show counts as one`() {
        var changed = 0
        for (seed in 0 until 600) {
            val random = Random(seed)
            // A contact as either download left it, uploaded by 2.2.9 since, as the record ahead says.
            val first = ProtonCopy.of(*UntouchedFieldsTest.MadeUp(random).lines().toTypedArray())
            val phone = FakePhone().apply {
                if (random.nextBoolean()) downloadBy229(first) else download(first)
                if (random.nextBoolean()) job("Company typed", "Title typed")
                if (random.nextBoolean()) add(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME to "Typed")
            }
            val proton = phone.uploadBy229()
            assertTrue("contact $seed", phone.holdsAll(proton))
            // One of its lines changed in web, or one added.
            val lines = proton.lines().filter { line -> CHANGED.keys.any { line.startsWith(it) } }
            val line = lines.randomOrNull(random) ?: continue
            val kind = CHANGED.keys.first { line.startsWith(it) }
            val other = kind + ":" + CHANGED.getValue(kind)
            val now = ProtonCopy.of(*(if (random.nextBoolean()) proton.lines() + other else proton.lines().map { if (it === line) other else it }).toTypedArray())
            val shown = PhoneFields.rowsOf(now.card, ContactNameMode.ANDROID).any { row -> row.columns.values.any { MARKER in it.toString() } }
            if (phone.holdsAll(now)) {
                // Then no download is missed: the change is one it would not have written, or one the repair writes in place
                // (a second SIP address, which 2.2.9 never wrote).
                phone.look(now)
                val there = phone.rows.any { row -> row.columns.values.any { MARKER in it.orEmpty() } }
                assertEquals("contact $seed, $other", shown, there)
            } else {
                assertTrue("contact $seed, $other", shown)
                changed++
            }
        }
        assertTrue("$changed changes", changed > 150)
    }

    private companion object {
        const val MARKER = "9876"

        /** The kinds of line changed at random, each with a value of its own that holds [MARKER]. */
        val CHANGED = mapOf(
            "TEL" to "+99$MARKER", "URL" to "https://example.test/$MARKER", "NOTE" to "Note $MARKER", "TITLE" to "Title $MARKER", "ROLE" to "Role $MARKER",
            "ORG" to "Company $MARKER", "NICKNAME" to "Nick$MARKER", "RELATED" to "Relation $MARKER", "X-SIP" to "$MARKER@example.test",
            "ADR" to ";;Street $MARKER;Sampletown;;1234;Sampleland",
        )
    }

    // ---- Where it is wired --------------------------------------------------------------------------------------------

    private val adapter = File("src/main/java/me/proton/sync/contacts/ContactsSyncAdapter.kt").readText().replace("\r\n", "\n")

    private fun body(signature: String): String {
        assertTrue(signature, adapter.contains(signature))
        return adapter.substringAfter(signature).substringBefore("\n    }\n").lines().filterNot { it.trim().startsWith("//") }
            .joinToString(" ").replace(Regex("\\s+"), " ")
    }

    @Test
    fun `the card settles the record before anything goes by it, and rows are written only for more than the record`() {
        val route = body("internal fun routeHeader(")
        assertTrue(route, route.contains("if (recordAhead) tally.aheadOfProton[contactMeta.id] = !filterStale && !rewritten"))
        val one = body("private suspend fun applyFetchedContact(")
        val settled = one.indexOf("else lookAgain(account, parentAccountName, provider, contactMeta, card, existing, nameMode, filterSession, activeConflictIds)")
        val held = one.indexOf("val held = recordWithoutWriting( parentAccountName, contactMeta, card.vCard, mapping,")
        val kept = one.indexOf("if (runNotes?.onlyRecordedAhead(contactMeta.id) == true && mapping?.lastModified == contactMeta.modifyTime) return ContactStep.LEFT")
        val write = one.indexOf("writeFetchedContact( account, parentAccountName, provider, syncResult, contactMeta, card.vCard, mapping,")
        assertTrue(one, settled in 0 until held && held < kept && kept < write)
        val look = body("private suspend fun lookAgain(")
        // Held by the phone: its rows are made whole in place, never written over, and the record is Proton's.
        val all = look.substringAfter("if (look == ContactsRunNotes.Look.HOLDS_ALL) {").substringBefore("} else if (look == ContactsRunNotes.Look.KEPT) {")
        assertTrue(all, all.contains("LegacyPhoneCopies.repairWithNames(PhoneCopyStore(provider, account), row, card.vCard, trimmed) { contactSyncDao.upsert(it) } " +
            "?.let { LegacyPhoneCopies.recorded(row, card.vCard, trimmed) } ?: row"))
        assertTrue(all, all.contains("whole.copy(lastModified = contactMeta.modifyTime)"))
        // Kept from Proton by one of the user's rules: the rows as they are, the record Proton's (R13-CON-3).
        val byRule = look.substringAfter("} else if (look == ContactsRunNotes.Look.KEPT) {").substringBefore("} else {")
        assertEquals("row.copy(lastModified = contactMeta.modifyTime).withNamesOf(card.vCard)", byRule.trim())
        // Lacked: changed on Proton for this run, too large for the phone or edited there meanwhile, and for the next ones.
        val lacks = look.substringAfter("} else if (look == ContactsRunNotes.Look.KEPT) {").substringAfter("} else {")
        assertTrue(lacks, lacks.contains("activeConflictIds += contactMeta.id row.copy(lastModified = ContactRecordTimes.behind(contactMeta.modifyTime))"))
        assertTrue(look, look.contains("contactSyncDao.upsert(settled)"))
        // Its rows cannot be read: nothing is known, and the next sync looks again.
        assertTrue(body("private fun phoneHoldsAll(").contains("if (phone.rows == null || upload == null) throw android.os.RemoteException("))
        // The counts, once per run; no name, no value.
        assertTrue(body("private suspend fun applyFetchedContacts(").contains("runNotes?.aheadSummary()?.let { SyncLog.i(TAG, it) }"))
    }

    @Test
    fun `a contact recorded ahead whose card nothing opens is not fetched again at every sync (R10-REV-9)`() {
        val one = body("private suspend fun applyFetchedContact(")
        assertTrue(one, one.contains("val card = decodeFetchedCard(parentAccountName, contactDetail) ?: return leaveUnread(parentAccountName, contactMeta)"))
        assertTrue(one, one.contains("ContactStep.RETRY_FOR_KEY else leaveUnread(parentAccountName, contactMeta)"))
        val leave = body("private suspend fun leaveUnread(")
        assertTrue(leave, leave.contains("if (runNotes?.recordedAhead(contactMeta.id) == true) try {"))
        assertTrue(leave, leave.contains("contactSyncDao.upsert(it.copy(lastModified = contactMeta.modifyTime))"))
        // With a key missing the record stays, and the next sync, with the key back, looks again.
        assertFalse(body("private fun noteUndecryptableContact(").contains("leaveUnread"))
    }

    @Test
    fun `a contact that lacks something reads as changed on Proton from then on, and one that holds all as unchanged`() {
        val proton = 2_000L
        val behind = ContactRecordTimes.behind(proton)
        // The header pass's own test, and the hold's: a contact too large for the phone is held, not taken for current.
        assertTrue(behind < proton)
        assertFalse(ContactRecordTimes.aheadOfProton(behind, proton))
        assertFalse(ContactRecordTimes.aheadOfProton(proton, proton))
        val large = body("private suspend fun handleTooLargeContact(")
        assertTrue(large, large.contains("if (onPhone && existing != null && existing.lastModified >= contactMeta.modifyTime) {"))
        // Two notes: which contacts were looked at, and whether for that alone.
        val notes = ContactsRunNotes(emptyList(), ahead = mapOf("c1" to true, "c2" to false))
        assertEquals(listOf(true, true, false), listOf("c1", "c2", "c3").map { notes.recordedAhead(it) })
        assertEquals(listOf(true, false, false), listOf("c1", "c2", "c3").map { notes.onlyRecordedAhead(it) })
        assertNull(notes.aheadSummary())
        notes.lookedAgain(ContactsRunNotes.Look.HOLDS_ALL); notes.lookedAgain(ContactsRunNotes.Look.HOLDS_ALL); notes.lookedAgain(ContactsRunNotes.Look.LACKS)
        assertEquals(2 to 1, notes.aheadHeld to notes.aheadLacking)
        assertEquals(
            "Of the contacts recorded ahead of Proton's time, 2 hold all Proton has and keep their rows on the phone, 1 lack something and are taken as changed on Proton",
            notes.aheadSummary()
        )
        notes.lookedAgain(ContactsRunNotes.Look.KEPT)
        assertEquals(
            "Of the contacts recorded ahead of Proton's time, 2 hold all Proton has and keep their rows on the phone, 1 keep theirs for an edit one of the user's rules holds back, 1 lack something and are taken as changed on Proton",
            notes.aheadSummary()
        )
        notes.lookedAgain(ContactsRunNotes.Look.UNJUDGED)
        assertEquals(
            "Of the contacts recorded ahead of Proton's time, 2 hold all Proton has and keep their rows on the phone, 1 keep theirs for an edit one of the user's rules holds back, 1 wait for a sync that can judge the user's rules, 1 lack something and are taken as changed on Proton",
            notes.aheadSummary()
        )
    }
}
