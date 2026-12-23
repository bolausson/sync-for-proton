package me.proton.sync.contacts

import android.provider.ContactsContract.CommonDataKinds.Note
import android.provider.ContactsContract.CommonDataKinds.Organization
import me.proton.sync.contacts.filter.Combinator
import me.proton.sync.contacts.filter.Condition
import me.proton.sync.contacts.filter.ContactView
import me.proton.sync.contacts.filter.FilterEvaluator
import me.proton.sync.contacts.filter.FilterRule
import me.proton.sync.contacts.filter.FilterRuleSet
import me.proton.sync.contacts.filter.LocalContactView
import me.proton.sync.contacts.filter.RuleAction
import me.proton.sync.contacts.filter.RuleDirection
import me.proton.sync.contacts.filter.RuleField
import me.proton.sync.contacts.filter.RuleOp
import me.proton.sync.contacts.filter.VCardContactView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2.2.12: a company with a group, which Proton web stores as one list with its department, showed as "Acme,Sales" in the
 * phone's company field. Made-up companies only.
 */
class WebOrganizationTest {

    private fun FakePhone.jobs() = rows.filter { it.mimeType == Organization.CONTENT_ITEM_TYPE }.map { it[Organization.COMPANY] to it[Organization.DEPARTMENT] }
    private fun shown(line: String) = FakePhone().apply { download(ProtonCopy.of(line)) }.jobs().single()
    private fun FakePhone.addNote() = add(Note.CONTENT_ITEM_TYPE, Note.NOTE to "Added on the phone")

    /** What the phone has of a company from a download up to 2.2.11: all of it as the company. */
    private fun FakePhone.asBefore(company: String) = edit(Organization.CONTENT_ITEM_TYPE, Organization.COMPANY to company, Organization.DEPARTMENT to null)

    /** 2.2.11's download of [copy]: no note that the company was split, as it was not. */
    private fun FakePhone.downloadBy2211(copy: ProtonCopy, company: String) {
        download(copy)
        asBefore(company)
        record = ShownFields.read(record!!.text().removeSuffix(" c"))
    }

    @Test
    fun `the company and the department of a list each have their field`() {
        assertEquals("Acme" to "Sales", shown("ITEM1.ORG:Acme,Sales"))
        assertEquals("Acme" to "Sales;Lamps", shown("ITEM1.ORG;PREF=1:Acme,Sales,Lamps"))
        // As a phone edit up to 2.2.11 sent it back.
        assertEquals("Acme" to "Sales", shown("ITEM1.ORG:Acme\\,Sales"))
        assertEquals("Acme, Inc." to "Sales", shown("ITEM1.ORG:Acme, Inc.,Sales"))
        assertEquals("1,000 Lamps" to "Sales", shown("ITEM1.ORG:1,000 Lamps,Sales"))
    }

    @Test
    fun `any other company is read as before`() {
        assertEquals("Acme,Sales" to null, shown("ORG:Acme\\,Sales"))
        assertEquals("Acme" to "Sales", shown("ORG:Acme;Sales"))
        assertEquals("Acme" to "Sales, East", shown("ITEM1.ORG:Acme;Sales, East"))
        assertEquals("Acme, Inc." to null, shown("ITEM1.ORG:Acme, Inc."))
        assertEquals("Acme" to null, shown("ITEM1.ORG:Acme"))
    }

    @Test
    fun `an edit that leaves it alone sends it as it did, from rows of this version and of the one before`() {
        val copy = ProtonCopy.of("ITEM1.ORG;PREF=1:Acme,Sales", "ITEM1.X-ABLABEL:Office", "TITLE:Lead")
        // The text web reads as "Acme,Sales": it takes the backslash off.
        val sent = listOf("ITEM1.ORG;PREF=1:Acme\\,Sales")
        val now = FakePhone().apply { download(copy); addNote() }
        val after = now.upload(copy)
        assertEquals(sent, after.lines("ORG"))
        assertEquals(sent, now.apply { addNote() }.upload(after).lines("ORG"))
        val before = FakePhone().apply { downloadBy2211(copy, "Acme,Sales"); addNote() }
        assertEquals("one company, and Proton's", sent, before.upload(copy).lines("ORG"))
        assertTrue(FakePhone().apply { downloadBy2211(copy, "Acme,Sales") }.holdsAll(copy))
        // And from rows of 2.2.9, without a record.
        assertEquals(sent, FakePhone().apply { downloadBy229(copy); asBefore("Acme,Sales"); addNote() }.upload(copy).lines("ORG"))
    }

    @Test
    fun `a text a download up to 2_2_9 cut is not taken for one the user typed`() {
        // Folded right after a space, which those versions lost (review: an edit of anything else sent the cut text).
        val copy = ProtonCopy.of("ITEM2.ORG:Sample Works of Lamps and \r\n Partners,Sales")
        fun phone() = FakePhone().apply { downloadBy229(copy); asBefore("Sample Works of Lamps andPartners,Sales") }
        val sent = phone().apply { addNote() }.upload(copy).lines("ORG")
        assertEquals(listOf("ITEM2.ORG:Sample Works of Lamps and Partners\\,Sales"), sent)
        assertTrue(phone().holdsAll(copy))
    }

    @Test
    fun `changed or deleted on the phone it goes up so, and only once`() {
        val copy = ProtonCopy.of("ITEM1.ORG:Acme,Sales")
        val changed = FakePhone().apply { download(copy); edit(Organization.CONTENT_ITEM_TYPE, Organization.DEPARTMENT to "Lamps") }
        assertEquals(listOf("ORG:Acme;Lamps"), changed.upload(copy).lines("ORG"))
        val retyped = FakePhone().apply { download(copy); asBefore("Acme Two") }
        assertEquals(listOf("ORG:Acme Two"), retyped.upload(copy).lines("ORG"))
        val deleted = FakePhone().apply { download(copy); delete(Organization.CONTENT_ITEM_TYPE) }
        assertEquals(emptyList<String>(), deleted.upload(copy).lines("ORG"))
    }

    @Test
    fun `the filter reads it as the phone's rows are read, and a backup has it in vCard's form`() {
        val card = ProtonCopy.of("ITEM1.ORG:Acme,Sales").card
        assertEquals(listOf("Acme", "Sales"), VCardContactView(card).values(RuleField.ORGANIZATION))
        val local = java.io.File("src/main/java/me/proton/sync/contacts/filter/LocalContactView.kt").readText().replace(Regex("\\s+"), " ")
        assertTrue(local.contains("put(RuleField.ORGANIZATION, value)"))
        assertTrue(local.contains("WebOrganization.asOneText(c.getString(D1), c.getString(D5))?.let { companies.getOrPut(rawId) { mutableListOf() }.add(it) }"))
        assertEquals(listOf("ITEM1.ORG:Acme;Sales"), VCardText.of(WebOrganization.inVCardsForm(card)).lines().filter { "ORG" in it })
    }

    @Test
    fun `a rule made by the one text the phone showed up to 2_2_11 answers the same, an empty department's comma included`() {
        fun matches(view: ContactView, text: String, op: RuleOp = RuleOp.EQUALS): Boolean {
            val rule = FilterRule(
                id = "r1", name = "test", action = RuleAction.EXCLUDE, direction = RuleDirection.BOTH, match = Combinator.ALL,
                conditions = listOf(Condition(RuleField.ORGANIZATION, op, values = listOf(text))),
            )
            val verdict = FilterEvaluator(FilterRuleSet(defaultAction = RuleAction.SYNC, rules = listOf(rule))).evaluate(view, RuleDirection.DOWNLOAD)
            return (verdict as FilterEvaluator.Verdict.Decided).action == RuleAction.EXCLUDE
        }
        /** The card as the sync judges it, and its rows as the dry run does. */
        fun views(line: String): List<ContactView> {
            val copy = ProtonCopy.of(line)
            val (company, department) = FakePhone().apply { download(copy) }.jobs().single()
            val parts = (listOf(company) + department.orEmpty().split(';')).filterNotNull().filter { it.isNotBlank() }
            val row = LocalContactView("a", "Someone", 1L, emptyList(), mapOf(RuleField.ORGANIZATION to parts), listOfNotNull(WebOrganization.asOneText(company, department)))
            return listOf(VCardContactView(copy.card), row)
        }
        for ((line, text) in listOf(
            "ITEM1.ORG:Acme,Sales" to "Acme,Sales", "ITEM1.ORG:Acme," to "Acme,", "ITEM1.ORG:,Sales" to ",Sales", "ITEM1.ORG:Acme,,Sales" to "Acme,,Sales",
        )) for (view in views(line)) {
            assertTrue("$line $view", matches(view, text))
            assertFalse("$line $view", matches(view, text, RuleOp.NOT_EQUALS))
            assertTrue("$line $view", matches(view, text.trim(',').substringBefore(',')))
        }
        for (view in views("ITEM1.ORG:Acme,")) assertEquals(listOf("Acme"), view.values(RuleField.ORGANIZATION))
        for (view in views("ORG:Acme") + views("ITEM1.ORG:Acme")) assertFalse(matches(view, "Acme,"))
    }

    @Test
    fun `a company really written so and put together again on the phone stays together`() {
        val copy = ProtonCopy.of("ITEM1.ORG;PREF=1:Doe,Smith", "TITLE:Lead")
        val phone = FakePhone().apply { download(copy); asBefore("Doe,Smith") }
        val after = phone.upload(copy)
        assertEquals(listOf("ORG:Doe\\,Smith"), after.lines("ORG"))
        // Through a later edit of something else, and the next download, on this phone and on any other.
        assertEquals(listOf("ORG:Doe\\,Smith"), phone.apply { addNote() }.upload(after).lines("ORG"))
        val next = FakePhone().apply { download(after) }
        assertEquals("Doe,Smith" to null, next.jobs().single())
        assertEquals(listOf("ORG:Doe\\,Smith"), next.apply { addNote() }.upload(after).lines("ORG"))
        // In an editor that shows no department (Android's own), the one the row still has is in the text already (third review).
        fun typed(company: String) = FakePhone().apply {
            download(copy); edit(Organization.CONTENT_ITEM_TYPE, Organization.COMPANY to company)
        }.upload(copy).lines("ORG")
        assertEquals(listOf("ORG:Doe\\,Smith"), typed("Doe,Smith"))
        assertEquals("another company keeps its department", listOf("ORG:Doe Two;Smith"), typed("Doe Two"))
    }

    @Test
    fun `the note that a download split the company stays through an edit, and rows of an older version have none`() {
        val copy = ProtonCopy.of("ITEM1.ORG:Doe,Smith")
        // An edit of something else first: the rows are still the parts.
        val phone = FakePhone().apply { download(copy); addNote() }
        val after = phone.upload(copy)
        assertEquals(listOf("ITEM1.ORG:Doe\\,Smith"), after.lines("ORG"))
        assertTrue(phone.record!!.companySplit)
        assertEquals(listOf("ORG:Doe\\,Smith"), phone.apply { asBefore("Doe,Smith") }.upload(after).lines("ORG"))
        // 2.2.11 showed the whole text and noted nothing, nor does an upload of such rows.
        val split = ShownFields.ofDownload(copy.card, null, avatar = false, portrait = false).text()
        assertTrue(split, split.endsWith(" c") && ShownFields.read(split)!!.companySplit)
        val older = FakePhone().apply { downloadBy2211(copy, "Doe,Smith"); addNote() }
        val kept = older.upload(copy)
        assertEquals(listOf("ITEM1.ORG:Doe\\,Smith"), kept.lines("ORG"))
        assertFalse(older.record!!.companySplit)
        assertEquals(listOf("ITEM1.ORG:Doe\\,Smith"), older.apply { addNote() }.upload(kept).lines("ORG"))
        for (line in listOf("ORG:Acme;Sales", "ORG:Doe\\,Smith", "ITEM1.ORG:Acme, Inc.")) {
            assertFalse(line, ShownFields.ofDownload(ProtonCopy.of(line).card, null, avatar = false, portrait = false).companySplit)
        }
    }

    @Test
    fun `after a start-over the company an older version showed as one text is not taken along beside its parts`() {
        val copy = ProtonCopy.of("ITEM1.ORG:Acme,Sales")
        val old = FakePhone().apply { download(copy); asBefore("Acme,Sales") }
        // The last job is the one those versions sent; the others go along where the copy has none like them.
        old.add(Organization.CONTENT_ITEM_TYPE, Organization.COMPANY to "Sample Works")
        val now = FakePhone().apply { download(copy) }
        assertTrue(UnsentDetails.of(old.rows, now.rows, "").rows.isEmpty())
        val other = FakePhone().apply { download(ProtonCopy.of("ORG:Sample Works")) }
        assertEquals(1, UnsentDetails.of(old.rows, other.rows, "").rows.size)
    }
}
