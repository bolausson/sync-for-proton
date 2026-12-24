package me.proton.sync.contacts

import android.provider.ContactsContract.CommonDataKinds.Event
import android.provider.ContactsContract.CommonDataKinds.Im
import android.provider.ContactsContract.CommonDataKinds.Nickname
import android.provider.ContactsContract.CommonDataKinds.Note
import android.provider.ContactsContract.CommonDataKinds.Organization
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.Relation
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.ContactsContract.CommonDataKinds.StructuredPostal
import android.provider.ContactsContract.CommonDataKinds.Website
import me.proton.sync.contacts.FakePhone.Companion.job
import me.proton.sync.contacts.FakePhone.Companion.name
import me.proton.sync.contacts.StartOverContacts.Content
import me.proton.sync.contacts.filter.Condition
import me.proton.sync.contacts.filter.FilterEvaluator
import me.proton.sync.contacts.filter.FilterRule
import me.proton.sync.contacts.filter.FilterRuleSet
import me.proton.sync.contacts.filter.RuleAction
import me.proton.sync.contacts.filter.RuleDirection
import me.proton.sync.contacts.filter.RuleField
import me.proton.sync.contacts.filter.RuleOp
import me.proton.sync.contacts.filter.VCardContactView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.random.Random

/**
 * The first contacts syncs after a start-over (2.2.10): an old copy of a contact goes only once its new one from Proton is
 * on the phone, so a contact that is only on the phone stays. All names and numbers here are made up.
 */
class StartOverContactsTest {

    private fun contact(name: String?, numbers: List<String> = emptyList(), addresses: List<String> = emptyList()) = Content(
        StartOverContacts.words(name), numbers.map(StartOverContacts::number).toSet(), addresses.map { it.trim().lowercase() }.toSet()
    )

    private val ann = contact("Ann Example", listOf("+44 7700 900123"), listOf("ann@example.org"))
    private val bert = contact("Bert Example", listOf("+44 7700 900456"))

    @Test
    fun `a contact that came down again goes, one that did not stays`() {
        val old = mapOf(1L to ann, 2L to bert, 3L to contact("Kept On The Phone", listOf("0170 1")))
        assertEquals(mapOf(1L to 11L, 2L to 12L), StartOverContacts.copies(old, mapOf(11L to ann, 12L to bert)))
        // Proton's list came down short, or not at all: the rest stays.
        assertEquals(mapOf(2L to 12L), StartOverContacts.copies(old, mapOf(12L to bert)))
        assertEquals(emptyMap<Long, Long>(), StartOverContacts.copies(old, emptyMap()))
    }

    @Test
    fun `nothing the phone alone knows goes with an old copy`() {
        // Proton's copy lacks a number or an address the phone has: it may be another person of that name, or the kept one.
        for (less in listOf(
            contact("Ann Example", listOf("+44 7700 900123")), contact("Ann Example", emptyList(), listOf("ann@example.org")),
            contact("Ann Example"), contact("Ann", listOf("+44 7700 900123"), listOf("ann@example.org")),
        )) {
            assertEquals(less.toString(), emptyMap<Long, Long>(), StartOverContacts.copies(mapOf(1L to ann), mapOf(11L to less)))
        }
        // One Proton added to since is the same contact, changed there: the new copy has everything.
        val more = contact("Ann Example", listOf("+44 7700 900123", "0170 2"), listOf("ann@example.org", "ann@example.com"))
        assertEquals(mapOf(1L to 11L), StartOverContacts.copies(mapOf(1L to ann), mapOf(11L to more)))
        // A bare name is no part of a contact that can be called: the note or the birthday it stands for would go.
        assertEquals(emptyMap<Long, Long>(), StartOverContacts.copies(mapOf(1L to contact("Ann Example")), mapOf(11L to ann)))
        assertEquals(mapOf(1L to 11L), StartOverContacts.copies(mapOf(1L to contact("Ann Example")), mapOf(11L to contact("Example, Ann"))))
        // A contact told by nothing at all stays, whatever came down.
        assertEquals(emptyMap<Long, Long>(), StartOverContacts.copies(mapOf(1L to contact(null)), mapOf(11L to contact(" "))))
    }

    @Test
    fun `each new copy answers for one old contact, the same one first`() {
        // Two alike on the phone, one of them deleted on Proton and kept here: one stays.
        assertEquals(mapOf(1L to 11L), StartOverContacts.copies(mapOf(1L to bert, 2L to bert), mapOf(11L to bert)))
        assertEquals(mapOf(1L to 11L, 2L to 12L), StartOverContacts.copies(mapOf(1L to bert, 2L to bert), mapOf(11L to bert, 12L to bert)))
        // The one that has more could take the smaller one's copy: the equal ones find each other first.
        val more = contact("Bert Example", listOf("+44 7700 900456", "0170 3"))
        assertEquals(mapOf(2L to 11L, 1L to 12L), StartOverContacts.copies(mapOf(1L to bert, 2L to more), mapOf(11L to more, 12L to bert)))
    }

    @Test
    fun `a copy that has answered for one old contact answers for no other at a later sync (review finding CON2-2)`() {
        // Two alike on the phone, one of them deleted on Proton and kept here ("Keep on phone"): at the first sync Proton's copy
        // answers for one, and the other stays. The next sync asked again, with that one alone: the same copy answered for it
        // too, and a contact that was only on this phone went.
        val first = StartOverContacts.pairs(mapOf(1L to bert, 2L to bert), mapOf(11L to bert), made = emptyMap())
        assertEquals(mapOf(1L to 11L), first)
        assertEquals(emptyMap<Long, Long>(), StartOverContacts.pairs(mapOf(2L to bert), mapOf(11L to bert), made = emptyMap(), answered = first))
        // One that came down since is a copy as any other.
        assertEquals(mapOf(2L to 12L), StartOverContacts.pairs(mapOf(2L to bert), mapOf(11L to bert, 12L to bert), made = emptyMap(), answered = first))
        // The old contact it answered for could not be removed, and is still there: it is its copy still, and nobody else's.
        assertEquals(mapOf(1L to 11L), StartOverContacts.pairs(mapOf(1L to bert, 2L to bert), mapOf(11L to bert), made = emptyMap(), answered = first))
    }

    @Test
    fun `names are told by their words and numbers by their digits`() {
        assertEquals(StartOverContacts.words("Dr. Ann-Marie  EXAMPLE"), StartOverContacts.words("example, ann marie dr"))
        assertEquals(setOf("\u00FCmit", "\u00F8rsted"), StartOverContacts.words("\u00DCmit \u00D8rsted"))
        assertEquals(emptySet<String>(), StartOverContacts.words(" ... "))
        assertEquals(StartOverContacts.number("+44 (7700) 900-123"), StartOverContacts.number("+447700900123"))
        assertEquals("reception", StartOverContacts.number(" Reception "))
    }

    @Test
    fun `what a contact is told by is never printed`() {
        val text = ann.toString()
        assertEquals("Content(name=2, numbers=1, addresses=1)", text)
        for (own in listOf("ann", "900123", "example.org")) assertFalse(own, text.lowercase().contains(own))
    }

    private var nextRow = 1L

    private fun data(mimeType: String, vararg columns: Pair<String, String?>) = DataRow(nextRow++, mimeType, columns.toMap())

    @Suppress("DEPRECATION")
    private fun messenger(name: String?, protocol: Int = Im.PROTOCOL_JABBER) =
        data(Im.CONTENT_ITEM_TYPE, Im.DATA to name, Im.PROTOCOL to "$protocol", Im.CUSTOM_PROTOCOL to null)

    @Test
    fun `what no sync sends goes along to the new copy`() {
        // Typed in the phone's contacts app, offered there for this address book (res/xml/contacts.xml), and never sent.
        val jabber = messenger("ann@jabber.example")
        val icq = messenger("12345", Im.PROTOCOL_ICQ)
        assertEquals(listOf(jabber, icq), StartOverContacts.toCarry(listOf(jabber, icq), copy = emptyList()))
        assertEquals("not a second time", listOf(icq), StartOverContacts.toCarry(listOf(jabber, icq), listOf(messenger(" Ann@Jabber.example "))))
        assertEquals("the same name of another service", listOf(jabber), StartOverContacts.toCarry(listOf(jabber), listOf(messenger("ann@jabber.example", Im.PROTOCOL_ICQ))))
        assertEquals("one without a name holds nothing", emptyList<DataRow>(), StartOverContacts.toCarry(listOf(messenger(" "), messenger(null)), emptyList()))
        // What a contacts app or the phone's maker keeps with a contact: not where the new one has its own already.
        val maker = listOf(data("vnd.example.cursor.item/mood", "data1" to "sunny"), data("vnd.example.cursor.item/mood", "data1" to "mild"))
        assertEquals(maker, StartOverContacts.toCarry(maker, listOf(messenger("ann@jabber.example"))))
        assertEquals(emptyList<DataRow>(), StartOverContacts.toCarry(maker, listOf(data("vnd.example.cursor.item/mood", "data1" to "fair"))))
        // Everything a sync writes comes from Proton. Samsung's portrait too, which goes up beside the photo.
        assertTrue(ContactsMapper.SYNCED_MIMETYPES.containsAll(listOf(Note.CONTENT_ITEM_TYPE, ContactsMapper.SAMSUNG_PROFILE_CARD_MIMETYPE)))
        @Suppress("DEPRECATION")
        assertFalse(Im.CONTENT_ITEM_TYPE in ContactsMapper.SYNCED_MIMETYPES)
    }

    @Test
    fun `a group is on this phone alone until Proton has it`() {
        fun group(sourceId: String? = null, deleted: Boolean = false, dirty: Boolean = true) =
            ContactGroupLinks.PhoneGroup(7, "Choir", sourceId, null, deleted, dirty)
        assertTrue("made here, and refused by Proton on a plan without contact groups", group().onlyOnPhone)
        assertFalse(group(sourceId = "label").onlyOnPhone)
        assertFalse(group(deleted = true).onlyOnPhone)
        assertFalse("made by the app for a label, not linked yet", group(dirty = false).onlyOnPhone)
    }

    private fun rule(action: RuleAction, direction: RuleDirection, enabled: Boolean = true) =
        FilterRule("r", "n", enabled, action, direction, conditions = listOf(Condition(RuleField.NOTE, RuleOp.CONTAINS, values = listOf("x"))))

    @Test
    fun `only a rule that keeps contacts from Proton can hide an edit`() {
        for (direction in listOf(RuleDirection.UPLOAD, RuleDirection.BOTH)) {
            assertTrue(StartOverContacts.holdsEdits(FilterRuleSet(rules = listOf(rule(RuleAction.SYNC, direction), rule(RuleAction.EXCLUDE, direction)))))
        }
        for (rules in listOf(
            FilterRuleSet.EMPTY, FilterRuleSet(defaultAction = RuleAction.EXCLUDE), FilterRuleSet(rules = listOf(rule(RuleAction.SYNC, RuleDirection.BOTH))),
            FilterRuleSet(rules = listOf(rule(RuleAction.EXCLUDE, RuleDirection.DOWNLOAD))), FilterRuleSet(rules = listOf(rule(RuleAction.EXCLUDE, RuleDirection.BOTH, enabled = false))),
        )) assertFalse("$rules", StartOverContacts.holdsEdits(rules))
    }

    @Test
    fun `a contact that says more than its copy stays, another spelling is the same`() {
        fun says(vararg rows: DataRow) = StartOverContacts.says(rows.toList())
        fun note(text: String) = data(Note.CONTENT_ITEM_TYPE, Note.NOTE to text)
        fun day(date: String) = data(Event.CONTENT_ITEM_TYPE, Event.START_DATE to date)
        val home = data(
            StructuredPostal.CONTENT_ITEM_TYPE, StructuredPostal.FORMATTED_ADDRESS to "1 Sample Street\nSampleton 12345",
            StructuredPostal.STREET to "1 Sample Street", StructuredPostal.CITY to "Sampleton", StructuredPostal.POSTCODE to "12345",
        )
        val site = data(Website.CONTENT_ITEM_TYPE, Website.URL to "https://example.org/ann")
        val old = says(note("Call evenings"), home, day("1990-02-15"), day("--06-01"), site)
        // As an older version of the app wrote them, or Proton web, and with something added there since.
        val written = data(StructuredPostal.CONTENT_ITEM_TYPE, StructuredPostal.STREET to "1, sample street", StructuredPostal.CITY to "SAMPLETON", StructuredPostal.POSTCODE to "12345", StructuredPostal.POBOX to "PO 9")
        val copy = says(note("call, evenings!\nor mornings"), written, day("19900215"), day("--0601"), data(Website.CONTENT_ITEM_TYPE, Website.URL to "HTTPS://example.org/ann/"))
        assertTrue(StartOverContacts.saysAll(copy, old))
        assertTrue("a contact that says nothing", StartOverContacts.saysAll(emptyMap(), says()))
        assertTrue("an emptied note", StartOverContacts.saysAll(emptyMap(), says(note(" "))))
        assertFalse("a note of an emoji alone", StartOverContacts.saysAll(emptyMap(), says(note("\uD83C\uDF82"))))
        // Proton's old note, or none of it: the edit a rule held back is on the phone alone.
        for (less in listOf(
            says(note("Call mornings"), written, day("19900215"), day("--0601"), site), says(note("Call evenings"), day("19900215"), day("--0601"), site),
            says(note("Call evenings"), written, day("19900216"), day("--0601"), site), says(note("Call evenings"), written, day("19900215"), day("--0601")),
        )) assertFalse("$less", StartOverContacts.saysAll(less, old))
    }

    // ---- What a rule may have kept from Proton (R13-CON-1) ---------------------------------------------------------------

    /**
     * Whether the contact on [old] may go once [copy] came down, one of the user's rules being able to hold an edit back: with
     * what 2.2.9 never sent on the copy ([UnsentDetails]), as withAllTheySay asks.
     */
    private fun mayGo(old: FakePhone, copy: FakePhone): Boolean {
        val name = StartOverContacts.contentOf(copy.rows).letters
        return StartOverContacts.copySaysAll(old.rows, UnsentDetails.of(old.rows, copy.rows, name).on(copy.rows), name)
    }

    @Test
    fun `a contact in step with Proton says nothing its new copy does not, whichever version wrote it, in each name mode`() {
        for (seed in 0 until 300) {
            val random = Random(seed)
            val proton = ProtonCopy.of(*UntouchedFieldsTest.MadeUp(random).lines().toTypedArray())
            for (mode in ContactNameMode.entries) for (copyMode in ContactNameMode.entries) {
                val copy = FakePhone(copyMode).apply { download(proton) }
                // As a download of 2.2.9 left it (text cut where web folded it right after a space), or of this version.
                for (old in listOf(FakePhone(mode).apply { downloadBy229(proton) }, FakePhone(mode).apply { download(proton) })) {
                    assertTrue("contact $seed, $mode, $copyMode", mayGo(old, copy))
                }
            }
        }
        // What only 2.2.9 left out is on the copy by then, and keeps no second one, with a rule either.
        val typed = FakePhone().apply {
            name("Sample", "Person")
            add(Phone.CONTENT_ITEM_TYPE, Phone.NUMBER to "+12025550111", Phone.TYPE to Phone.TYPE_WORK_MOBILE)
            add(StructuredPostal.CONTENT_ITEM_TYPE, StructuredPostal.STREET to "Way 5", StructuredPostal.POBOX to "PO Box 9", StructuredPostal.NEIGHBORHOOD to "Apt 4", StructuredPostal.TYPE to StructuredPostal.TYPE_HOME)
            job("First Firm", "Engineer")
            job("Second Firm", "Manager")
            add(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME to "Nick One")
            add(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME to "Nick Two")
            add(Relation.CONTENT_ITEM_TYPE, Relation.NAME to "Kin Person", Relation.TYPE to Relation.TYPE_CUSTOM, Relation.LABEL to "Mentor")
        }
        // A relation's label without a letter or a digit, in step with Proton (review finding CON-A-6: it stayed twice for good).
        val heart = ProtonCopy.of("TEL:+12025550111", "RELATED;TYPE=\u2665:Kin Person")
        assertTrue(mayGo(FakePhone().apply { download(heart) }, FakePhone().apply { download(heart) }))
        val copy = FakePhone().apply { download(typed.uploadBy229()) }
        assertFalse(StartOverContacts.copySaysAll(typed.rows, copy.rows, "sampleperson"))
        assertTrue(mayGo(typed, copy))
    }

    @Test
    fun `where a rule can hold an edit back, one of a job, a nickname or a relation keeps the old copy too`() {
        val proton = ProtonCopy.of(
            "TEL:+12025550111", "ORG:Firm;Unit", "TITLE:Engineer", "ROLE:Tests", "NICKNAME:Nick", "RELATED;TYPE=spouse:Kin Person",
            // Folded right after a space: 2.2.9 wrote "thestation", which is no edit.
            "NOTE:Meet at the ", " station by the clock.",
        )
        val copy = FakePhone().apply { download(proton) }
        for (old in listOf(FakePhone().apply { download(proton) }, FakePhone().apply { downloadBy229(proton) })) assertTrue(mayGo(old, copy))
        assertEquals(listOf("Meet at thestation by the clock."), FakePhone().apply { downloadBy229(proton) }.column(Note.CONTENT_ITEM_TYPE, Note.NOTE))
        for ((what, change) in listOf<Pair<String, FakePhone.() -> Unit>>(
            "title" to { edit(Organization.CONTENT_ITEM_TYPE, Organization.TITLE to "Director") },
            "company" to { edit(Organization.CONTENT_ITEM_TYPE, Organization.COMPANY to "Other Firm") },
            "role" to { edit(Organization.CONTENT_ITEM_TYPE, Organization.JOB_DESCRIPTION to "Builds") },
            "nickname" to { edit(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME to "Nicky") },
            // A word of the contact's name is no nickname the copy has for that (review of R13-CON-1).
            "nickname that is part of the name" to { edit(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME to "Person") },
            "relation's name" to { edit(Relation.CONTENT_ITEM_TYPE, Relation.NAME to "Other Person") },
            "relation's type" to { edit(Relation.CONTENT_ITEM_TYPE, Relation.TYPE to Relation.TYPE_FRIEND) },
            "relation's label of a symbol" to { edit(Relation.CONTENT_ITEM_TYPE, Relation.TYPE to Relation.TYPE_CUSTOM, Relation.LABEL to "\u2665") },
            "note" to { edit(Note.CONTENT_ITEM_TYPE, Note.NOTE to "Meet at the harbour.") },
        )) assertFalse(what, mayGo(FakePhone().apply { download(proton); change() }, copy))
    }

    // ---- Every old copy finds its new one (R13-CON-4) ------------------------------------------------------------------

    /** Whether the contact on [old] finds [copy] as its copy from Proton, by what the start-over reads of each. */
    private fun finds(old: FakePhone, copy: FakePhone) =
        StartOverContacts.copies(mapOf(1L to StartOverContacts.contentOf(old.rows)), mapOf(11L to StartOverContacts.contentOf(copy.rows))) == mapOf(1L to 11L)

    /** A contact on Proton whose display name [fn] can be folded (a line break and a space in it), with [lines] beside it. */
    private fun named(fn: String, vararg lines: String) = ProtonCopy(
        "BEGIN:VCARD\r\nVERSION:4.0\r\nFN:$fn\r\nUID:proton-web-1234\r\nEND:VCARD",
        (listOf("BEGIN:VCARD", "VERSION:4.0") + lines + "END:VCARD").joinToString("\r\n")
    )

    @Test
    fun `a name 2-2-9 cut where web folded it right after a space finds its copy (R13-CON-4)`() {
        for (fn in listOf(
            "Sample Institute for the Support of Gardens and Stations xxxxxxxxxxxxxx \r\n North Office",
            "\u0410\u043B\u0435\u043A\u0441\u0430\u043D\u0434\u0440\u0430 \u041A\u043E\u043D\u0441\u0442\u0430\u043D\u0442\u0438\u043D\u043E\u0432\u043D\u0430 \r\n \u041F\u0440\u0435\u043E\u0431\u0440\u0430\u0436\u0435\u043D\u0441\u043A\u0430\u044F",
        )) {
            val proton = named(fn, "TEL;TYPE=cell:+12025550111", "NOTE:Sample")
            for (mode in ContactNameMode.entries) for (copyMode in ContactNameMode.entries) {
                val old = FakePhone(mode).apply { downloadBy229(proton) }
                val copy = FakePhone(copyMode).apply { download(proton) }
                // 2.2.9 wrote the name without the space at the fold; its words are not the copy's, its letters are.
                assertFalse("$mode, $copyMode", StartOverContacts.contentOf(old.rows).name == StartOverContacts.contentOf(copy.rows).name)
                assertTrue("$mode, $copyMode", finds(old, copy))
                // A name the Nickname mode put in the nickname row is no nickname of its own, cut or not.
                assertTrue("$mode, $copyMode", mayGo(old, copy))
            }
        }
        // The letters alone are not enough: the copy must have every number and address of the old one.
        val proton = named("Sample Institute for the Support of Gardens and Stations xxxxxxxxxxxxxx \r\n North Office", "TEL:+12025550111")
        val old = FakePhone().apply { downloadBy229(proton); add(Phone.CONTENT_ITEM_TYPE, Phone.NUMBER to "+12025550199") }
        assertFalse(finds(old, FakePhone().apply { download(proton) }))
    }

    @Test
    fun `a contact finds its copy whichever name mode wrote either, one with only a name too (R13-CON-4)`() {
        for (proton in listOf(
            // Only a display name and an address: in the Nickname mode its name is in the nickname row, and it can be called by
            // nothing, so it was told by nothing at all.
            ProtonCopy.of("ADR;TYPE=home:;;Way 5;City;;;", "NOTE:Order by phone", fn = "Sample Restaurant"),
            ProtonCopy.of("EMAIL:sample@example.test", fn = "sample@example.test"),
            ProtonCopy.of("TEL;TYPE=work:+12025550111", fn = "Sample Works"),
            ProtonCopy.of("N:Person;Sample;;;", "TEL:+12025550111"),
            ProtonCopy.of("NICKNAME:Sam", "EMAIL:sample@example.test", fn = "Sample Person"),
        )) {
            for (oldMode in ContactNameMode.entries) for (copyMode in ContactNameMode.entries) {
                val copy = FakePhone(copyMode).apply { download(proton) }
                for (old in listOf(FakePhone(oldMode).apply { downloadBy229(proton) }, FakePhone(oldMode).apply { download(proton) })) {
                    assertTrue("${proton.card.formattedName.value}, $oldMode, $copyMode", finds(old, copy))
                    assertTrue("${proton.card.formattedName.value}, $oldMode, $copyMode", mayGo(old, copy))
                }
            }
        }
        // A nickname beside a name is no name.
        val both = StartOverContacts.contentOf(FakePhone().apply { download(ProtonCopy.of("NICKNAME:Sam", fn = "Sample Person")) }.rows)
        assertEquals(setOf("sample", "person"), both.name)
    }

    @Test
    fun `over many contacts, each finds its copy, whichever version and name mode wrote either`() {
        for (seed in 0 until 200) {
            val random = Random(seed)
            val proton = ProtonCopy.of(*UntouchedFieldsTest.MadeUp(random).lines().toTypedArray())
            val oldMode = ContactNameMode.entries.random(random)
            val copyMode = ContactNameMode.entries.random(random)
            val old = FakePhone(oldMode).apply { if (random.nextBoolean()) downloadBy229(proton) else download(proton) }
            val copy = FakePhone(copyMode).apply { download(proton) }
            assertTrue("contact $seed, $oldMode, $copyMode", finds(old, copy))
        }
    }

    @Test
    fun `the start-over reads a contact's name, nickname, numbers and addresses`() {
        val read = code("contacts/StartOverContacts.kt").substringAfter("private fun read(").substringBefore("/** The kinds of row")
        assertTrue(read, read.contains("rows(provider, account, \"IN\", TOLD_BY, arrayOf(Data.DATA1)).mapValues { contentOf(it.value) }"))
        assertTrue(code("contacts/StartOverContacts.kt").contains(
            "private val TOLD_BY = listOf(StructuredName.CONTENT_ITEM_TYPE, Nickname.CONTENT_ITEM_TYPE, Phone.CONTENT_ITEM_TYPE, Email.CONTENT_ITEM_TYPE)"
        ))
    }

    // ---- A contact made on this phone (R13-CON-2) ----------------------------------------------------------------------

    /** The reviewers' rule: "Don't sync, To Proton" for a note that contains "private". */
    private val privateNotes = FilterRuleSet(rules = listOf(FilterRule(
        "r", "n", action = RuleAction.EXCLUDE, direction = RuleDirection.UPLOAD,
        conditions = listOf(Condition(RuleField.NOTE, RuleOp.CONTAINS, values = listOf("private")))
    )))

    @Test
    fun `a contact made here whose copy changed on Proton since is left to the comparison, not written over (R13-CON-2)`() {
        // Made on this phone and sent, edited and sent again: Proton's copy changed since its create, by this phone's uploads.
        val phone = FakePhone().apply {
            name("Sample", "Person")
            add(Phone.CONTENT_ITEM_TYPE, Phone.NUMBER to "+12025550111", Phone.TYPE to Phone.TYPE_MOBILE)
        }
        var proton = phone.create()
        phone.add(Note.CONTENT_ITEM_TYPE, Note.NOTE to "a note")
        proton = phone.upload(proton)
        // Then the rule held an edit back, which left the row clean.
        phone.edit(Note.CONTENT_ITEM_TYPE, Note.NOTE to "private: the code is 1234")
        phone.job("Private Firm", null)
        assertEquals(RuleAction.EXCLUDE, (FilterEvaluator(privateNotes).evaluate(VCardContactView(phone.card()), RuleDirection.UPLOAD) as FilterEvaluator.Verdict.Decided).action)
        phone.dirty = false
        // Linked by its UID at its create time, the first sync after the start-over wrote Proton's copy over the row.
        assertFalse(StartOverContacts.linksByUid(startOver = true, clean = !phone.dirty, changedSinceCreate = true))
        // Left unlinked, Proton's copy comes down beside it, and with the rule the comparison keeps both.
        val copy = FakePhone().apply { download(proton) }
        assertEquals(listOf("a note"), copy.column(Note.CONTENT_ITEM_TYPE, Note.NOTE))
        assertTrue(StartOverContacts.holdsEdits(privateNotes))
        assertFalse(mayGo(phone, copy))
        // Linked as before: without a start-over (a reply lost), with an edit or a deletion waiting (asked about, not sent as
        // a second contact), and unchanged on Proton since its create (recorded at Proton's time, the rows kept).
        assertTrue(StartOverContacts.linksByUid(startOver = false, clean = true, changedSinceCreate = true))
        assertTrue(StartOverContacts.linksByUid(startOver = true, clean = false, changedSinceCreate = true))
        assertTrue(StartOverContacts.linksByUid(startOver = true, clean = true, changedSinceCreate = false))
    }

    @Test
    fun `a contact made here finds the copy of its UID, whatever was changed on Proton since (review of R13-CON-2)`() {
        val old = contact("Sample Person", listOf("+12025550111"))
        // Renamed there, its number changed or deleted: by its content it found none, and was there twice for good.
        for (now in listOf(contact("Samuel Person", listOf("+12025550111")), contact("Sample Person", listOf("+12025550112")), contact("Sample Person"))) {
            assertEquals(emptyMap<Long, Long>(), StartOverContacts.copies(mapOf(1L to old), mapOf(11L to now)))
            assertEquals(mapOf(1L to 11L), StartOverContacts.pairs(mapOf(1L to old), mapOf(11L to now), made = mapOf(1L to 11L)))
            // With a rule that can hold an edit back, what the old one is told by has to be on the copy.
            assertFalse(StartOverContacts.tells(now, old))
        }
        // A copy the user has deleted on the phone meanwhile, one of two entries of one person as it looked then, is none: the
        // old contact went too, and the deletion took the contact off Proton (review finding CON-B-1).
        assertEquals(emptyMap<Long, Long>(), StartOverContacts.pairs(mapOf(1L to old), emptyMap(), made = mapOf(1L to 11L)))
        // That copy is no other contact's, and the others find theirs as before.
        assertEquals(
            mapOf(1L to 12L, 2L to 11L),
            StartOverContacts.pairs(mapOf(1L to bert, 2L to bert, 3L to bert), mapOf(11L to bert, 12L to bert), made = mapOf(1L to 12L))
        )
        assertTrue(StartOverContacts.tells(contact("Person, Sample", listOf("+12025550111", "0170 2")), old))
        assertTrue("told by nothing", StartOverContacts.tells(null, contact(null)) && StartOverContacts.tells(old, null))
        assertFalse(StartOverContacts.tells(null, old))
        // Which contact came down for which UID, by this run's own list.
        val notes = ContactsRunNotes(listOf(header("c1", "urn:uuid:1"), header("c2", "proton-web-2"), header("c3", "urn:uuid:3")))
        assertEquals(mapOf("c1" to "urn:uuid:1", "c3" to "urn:uuid:3"), notes.listedWith(setOf("urn:uuid:1", "urn:uuid:3", "urn:uuid:4")))
        val byUid = code("contacts/ContactsSyncAdapter.kt").substringAfter("private fun copiesByUid(").substringBefore("private suspend fun handleTooLargeContact(")
        assertTrue(byUid, byUid.contains("val made = pendingCreates(account, provider)") && byUid.contains("runNotes?.listedWith(made.keys).orEmpty()"))
        assertTrue(byUid, byUid.contains("val copy = rawIds[protonId] ?: continue if (copy != own) copies[own] = copy"))
    }

    private fun header(id: String, uid: String) = me.proton.sync.api.models.ContactMeta(id = id, name = "Sample", uid = uid, size = 1, createTime = 1, modifyTime = 2, labelIds = null)

    @Test
    fun `the link by UID asks the start-over first, and only a clean row is kept apart`() {
        val adopt = code("contacts/ContactsSyncAdapter.kt").substringAfter("private suspend fun adoptPendingCreates(").substringBefore("private class PendingCreate(")
        assertTrue(adopt, adopt.contains("val startOver = prefs.getBoolean(SyncPreferences.startOverContactsKey(parentAccountName), false)"))
        assertTrue(adopt, adopt.contains(
            "val created = header.modifyTime - header.createTime <= createTolerance " +
                "if (!StartOverContacts.linksByUid(startOver, row.clean, changedSinceCreate = !created)) continue contactSyncDao.upsert("
        ))
        assertTrue(adopt, adopt.contains("lastModified = if (created) header.modifyTime else header.createTime"))
        val pending = code("contacts/ContactsSyncAdapter.kt").substringAfter("private fun pendingCreates(").substringBefore("/**")
        assertTrue(pending, pending.contains("arrayOf(ContactsContract.RawContacts._ID, ContactsContract.RawContacts.SYNC1, ContactsContract.RawContacts.DIRTY)"))
        assertTrue(pending, pending.contains("pending[uid] = PendingCreate(c.getLong(0), c.getInt(2) == 0)"))
    }

    private fun code(path: String): String = File("src/main/java/me/proton/sync/$path").readText().replace("\r\n", "\n")
        .replace(Regex("(?s)/\\*.*?\\*/"), " ").replace(Regex("(?m)(^|\\s)//.*$"), " ").replace(Regex("\\s+"), " ")

    @Test
    fun `the orphan sweep asks after its own exemptions and before it removes anything`() {
        val sweep = code("contacts/ContactsSyncAdapter.kt").substringAfter("private suspend fun sweepOrphanedLocalContacts(")
        val ids = sweep.indexOf(
            "val unmappedIds = allLocalIds.filter { it !in mappedAndroidIds && it !in keptLocalIds && it !in refusedIds } " +
                ".let { StartOverContacts.mayGo(context, provider, account, parentAccountName, it, mappedAndroidIds) { copiesByUid(account, provider, mappings) } }"
        )
        assertTrue(ids in 0 until sweep.indexOf("removeRawContact(provider, account, id, onlyClean = true)"))
    }

    @Test
    fun `without Proton's groups a sync after a start-over ends before it downloads anything, and Android tries again`() {
        for (marked in listOf(true, false)) for (read in listOf(true, false)) {
            assertEquals(marked && !read, StartOverContacts.waitsForGroups(marked, groupsRead = read, anyInGroup = true))
        }
        // An account none of whose contacts is in a group loses nothing by going on, and does not wait (last check, CON-E-2).
        assertFalse(StartOverContacts.waitsForGroups(marked = true, groupsRead = false, anyInGroup = false))
        val perform = code("contacts/ContactsSyncAdapter.kt").substringAfter("private suspend fun performContactsSync(").substringBefore("private suspend fun resignLegacyCards(")
        // After the contact list, which fails the same way when the connection, Proton or the session is why, with the reason the
        // user is told (CON-E-1), and before anything of it is applied.
        val wait = "if (StartOverContacts.waitsForGroups(context, parentAccountName, contactLabels.fetched) { allContacts.any { !it.labelIds.isNullOrEmpty() } }) {"
        assertTrue(perform, perform.contains(wait))
        val ends = perform.substringAfter(wait).substringBefore(" } ")
        assertTrue(ends, ends.contains("syncResult.stats.numIoExceptions++ SyncUtils.recordSwallowedFailure(\"contacts\", parentAccountName, \"Failed to fetch contacts from server\") return"))
        assertTrue(perform, perform.indexOf("val allContacts = fetchAllContacts(parentAccountName) if (allContacts == null) {") in 0 until perform.indexOf(wait))
        assertTrue(perform, perform.indexOf(wait) < perform.indexOf("removeGroupsGoneFromProton("))
        assertTrue(code("contacts/StartOverContacts.kt").contains(
            "getBoolean(SyncPreferences.startOverContactsKey(parentAccountName), false) && waitsForGroups(marked = true, groupsRead, anyInGroup())"
        ))
    }

    @Test
    fun `without a mark every orphan goes as before, and with one it goes only with everything taken along`() {
        val code = code("contacts/StartOverContacts.kt")
        val mayGo = code.substringAfter("fun mayGo(").substringBefore("private fun read(")
        assertTrue(mayGo, mayGo.contains("if (!prefs.getBoolean(key, false)) return unmapped "))
        // Not comparable: all stay. The mark goes only when no contact of before stays.
        assertTrue(mayGo, mayGo.contains("} catch (e: Exception) {") && mayGo.contains("return emptyList()"))
        assertTrue(mayGo, mayGo.contains(
            "if (go.size == unmapped.size) prefs.edit().remove(key).remove(answeredKey).apply() " +
                "else if (go.isNotEmpty()) prefs.edit().putStringSet(answeredKey, (answered + go).mapTo(HashSet()) { (old, copy) -> \"\$old:\$copy\" }).apply()"
        ))
        assertEquals(mapOf(1L to 11L, 2L to 12L), StartOverContacts.answeredFrom(setOf("1:11", "2:12", "", "x:3", "4", "5:6:7")))
        assertEquals(emptyMap<Long, Long>(), StartOverContacts.answeredFrom(null))
        // A contact made here is told by its UID first; what no upload up to 2.2.9 sent goes along (R13-CON-1), and only a rule
        // that can hold an edit back keeps an old copy for what it says.
        assertTrue(mayGo, mayGo.contains(
            "val before = unmapped.toHashSet() val made = byUid().filter { (old, copy) -> old in before && copy in mapped } " +
                "val found = pairs(contents.filterKeys(before::contains), contents.filterKeys(mapped::contains), made, answered) " +
                "val own = OwnRows(provider, account) " +
                "withAllTheySay(provider, account, found, contents, holdsEdits(ContactFilterStore.load(context, parentAccountName))) " +
                ".filter { (old, copy) -> own.carry(old, copy.id, copy.unsent) && carryOver(provider, account, old, copy.id) }.mapValues { it.value.id }"
        ))
        val said = code.substringAfter("private fun withAllTheySay(").substringBefore("fun tells(")
        assertTrue(said, said.contains("val rows = rows(provider, account, \"IN\", COMPARED, COMPARED_BY)"))
        assertTrue(said, said.contains(
            "val unsent = UnsentDetails.of(rows[old].orEmpty(), rows[copy].orEmpty(), name) " +
                "if (rules && !(tells(contents[copy], contents[old]) && copySaysAll(rows[old].orEmpty(), unsent.on(rows[copy].orEmpty()), name))) continue"
        ))
        assertTrue("every kind and column asked for is read", code.contains("private val COMPARED = (ALL.keys + UnsentDetails.KINDS).toList()") &&
            code.contains("private val COMPARED_BY = (ALL.values.flatten().filter { it != RELATION_TYPE } + UnsentDetails.COLUMNS).distinct().toTypedArray()"))
        // Written as the sync adapter, whole and in one go; an old contact whose rows could not be taken along stays.
        val carry1 = code.substringAfter("fun carry(old: Long, copy: Long, unsent: UnsentDetails.Details): Boolean = try {").substringBefore("private fun change(")
        assertTrue(carry1, carry1.contains("(toCarry(rows[old].orEmpty(), rows[copy].orEmpty()) + unsent.rows).mapTo(ArrayList()) { insert(it.id, copy) }"))
        assertTrue(carry1, carry1.contains("unsent.changes.mapTo(ops) { (id, values) -> change(id, values) } " +
            "if (unsent.written.isNotEmpty()) shown(copy, unsent.written)?.let { ops += it } if (ops.isNotEmpty()) provider.applyBatch(ops)") && carry1.endsWith("false } "))
        // With the record of what the phone shows, in the same batch (2.2.13).
        assertTrue(code.contains(".withValue(RawContacts.SYNC3, record.withRows(written).text()).withExpectedCount(1).build()"))
        // No edit of the phone's: sent at once, contacts nobody had edited lost their groups on Proton where those could not be read.
        assertFalse(code, code.contains("DIRTY"))
        assertTrue(code.contains("newUpdate(SyncUtils.asCallerSyncAdapter(ContentUris.withAppendedId(Data.CONTENT_URI, id), account)) " +
            ".apply { values.forEach { (column, value) -> withValue(column, value) } }.withExpectedCount(1).build()"))
        assertTrue(code.contains("newInsert(SyncUtils.asCallerSyncAdapter(Data.CONTENT_URI, account)).withValue(Data.RAW_CONTACT_ID, copy)"))
        assertTrue(code.contains("ContactGroupRows.addMemberships(provider, account, copy, groups)"))
        assertTrue("its image too", code.contains("Cursor.FIELD_TYPE_BLOB -> row.withValue(column, c.getBlob(i))"))
        // A favourite, a ringtone and calls sent to voicemail are the phone's own; written as the sync adapter, no edit to send.
        val carry = code.substringAfter("private fun carryOver(")
        for (column in listOf("STARRED", "CUSTOM_RINGTONE", "SEND_TO_VOICEMAIL")) assertEquals(column, 2, Regex("RawContacts\\.$column").findAll(carry).count())
        assertTrue(carry, carry.contains("SyncUtils.asCallerSyncAdapter(RawContacts.CONTENT_URI, account), copy), values"))
        assertFalse(code.contains("provider.delete"))
    }
}
