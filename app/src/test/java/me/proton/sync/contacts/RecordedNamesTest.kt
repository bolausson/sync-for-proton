package me.proton.sync.contacts

import android.provider.ContactsContract.CommonDataKinds.StructuredName
import me.proton.sync.contacts.ContactsSyncAdapter.Companion.withNamesOf
import me.proton.sync.contacts.FakePhone.Companion.addNote
import me.proton.sync.db.entities.ContactSyncEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.random.Random

/**
 * The names a contact's sync record keeps of Proton's card, by which an upload tells the name Android made of Proton's from one
 * the user typed. Versions up to 2.2.9 read a name folded after a space without that space, and left it so on the phone and in
 * the record; the upload reads the one by the other, so the two have to become whole together (2.2.10, R11-NO-ANSWER-NAMES,
 * R11-LOOK-CUT-RECORD). Through the app's own steps ([FakePhone]). Made-up values only.
 */
class RecordedNamesTest {

    /** Proton's copy of a contact of these lines, each folded where it has a "|", as web and ez-vcard fold a long one. */
    private fun proton(fn: String, vararg lines: String, second: String? = null): ProtonCopy {
        fun card(vararg content: String?) = (listOf("BEGIN:VCARD", "VERSION:4.0") + content.filterNotNull() + "END:VCARD").joinToString("\r\n") { it.replace("|", "\r\n ") }
        return ProtonCopy(card("FN:$fn", second?.let { "FN;PREF=2:$it" }, "UID:proton-web-1234"), card(*lines, "NOTE:Kept"))
    }

    /** All a contact's card says of its name. */
    private fun ProtonCopy.names(): String {
        val n = card.structuredName?.let { n -> listOf(n.family, n.given) + n.additionalNames + n.prefixes + n.suffixes }.orEmpty().filter { !it.isNullOrEmpty() }
        return "${card.formattedNames.map { it.value }} $n ${card.nicknames.map { it.values }}"
    }

    private fun FakePhone.shown() = column(StructuredName.CONTENT_ITEM_TYPE, StructuredName.DISPLAY_NAME).singleOrNull()

    /** The display name Android and a contacts app make of the contact's first and last name; null for one without a name row. */
    private fun FakePhone.androids(): String? = rows.firstOrNull { it.mimeType == StructuredName.CONTENT_ITEM_TYPE }?.let { row ->
        listOf(row[StructuredName.GIVEN_NAME], row[StructuredName.FAMILY_NAME]).filter { !it.isNullOrEmpty() }.joinToString(" ")
    }

    /** The phone shows the contact by that one, as it does some for which Proton has a longer name. */
    private fun FakePhone.shorten() {
        edit(StructuredName.CONTENT_ITEM_TYPE, StructuredName.DISPLAY_NAME to androids())
        dirty = false
    }

    private val long = "Customer Support Department of the Sample Company for Garden Furniture and |Tools"
    private val whole = long.replace("|", "")
    private val cut = long.replace(" |", "")

    @Test
    fun `an edit Proton did not take leaves its name as it is once it goes up (R11-NO-ANSWER-NAMES)`() {
        // Without a first or last name on Proton, where the name mode puts the name; a phonetic name puts a name row beside the
        // nickname row. With one, the display name being the two together, or longer and shown shortened.
        val nameless = ContactNameMode.entries.flatMap { mode -> listOf(proton(long) to mode, proton(long, "X-PHONETIC-FIRST-NAME:Kus-tomer") to mode) }
        val named = listOf(
            proton("Sample Person of the Longer |Family Names", "N:of the Longer Family Names;Sample Person;;;"),
            proton("Dr. Sample Erik Person (Customer Support of the Sample Company, Branch |North)", "N:Person;Sample;;;"),
        ).map { it to ContactNameMode.ANDROID }
        for ((copy, mode) in nameless + named) for (shortened in listOf(false, true)) for (taken in listOf(false, true)) {
            if (shortened && copy.card.structuredName == null) continue
            /** The contact once its first edit had no answer, whether Proton took it or not. */
            fun refused() = FakePhone(mode).apply { downloadBy229(copy); if (shortened) shorten(); addNote() }.let { phone ->
                val (after, sent) = phone.send(copy)
                phone.unanswered(sent)
                phone to if (taken) after else copy
            }
            val case = "${copy.names()} $mode, shortened $shortened, taken $taken"
            var (phone, there) = refused()
            assertTrue(case, phone.dirty)
            assertEquals(case, copy.card.formattedName.value, phone.recordedFn)
            assertTrue(case, ContactsMapper.rowsCurrent(phone.mark))
            repeat(2) {
                there = phone.upload(there)
                assertEquals(case, copy.names(), there.names())
                phone.addNote()
            }
            // At first the record kept the cut name beside whole rows, and Proton's name went with the next upload, wherever the
            // phone shows what Android makes of the first and last name.
            val (before, then) = refused()
            before.recordedFn = copy.trimmed!!.formattedName.value
            assertEquals(case, before.androids() != null && before.androids() == before.shown(), copy.names() != before.upload(then).names())
        }
    }

    @Test
    fun `a contact shown by its first and last name keeps Proton's longer name after the look (R11-LOOK-CUT-RECORD)`() {
        val copy = proton("Dr. Sample Erik Person (Customer Support of the Sample Company, Branch |North)", "N:Person;Sample;;;")
        val phone = FakePhone().apply { downloadBy229(copy); shorten() }
        val was = phone.mapping
        val completion = phone.look(copy)
        // No row holds the cut name, so none is written, but the contact is marked: its rows are never read as an older download's.
        assertEquals(0, completion!!.changes)
        assertTrue(ContactsMapper.rowsCurrent(phone.mark))
        assertEquals("Sample Person", phone.shown())
        assertEquals(copy.card.formattedName.value, phone.recordedFn)
        phone.addNote()
        assertEquals(copy.names(), phone.upload(copy).names())
        // By the record as it was, the cut name went over Proton's.
        val before = FakePhone().apply { downloadBy229(copy); shorten(); look(copy); mapping = was; addNote() }
        assertTrue(before.upload(copy).names().contains("BranchNorth"))
        // One the phone shows less of in another field too, which the look marked from the start.
        val more = proton("Dr. Sample Erik Person (Customer Support of the Sample Company, Branch |North)", "N:Person;Sample;;;", "TEL;TYPE=Reception:+12025550100")
        val other = FakePhone().apply { downloadBy229(more); shorten() }
        assertTrue(other.look(more)!!.short)
        other.addNote()
        assertEquals(more.names(), other.upload(more).names())
    }

    @Test
    fun `a display name made of a cut first and last name becomes whole with them, and Proton's own stays`() {
        for (looked in listOf(true, false)) {
            val copy = proton("Sample Company, Branch North", "N:Customer Support for Garden Furniture and |Tools;Sample Branch;;;")
            val phone = FakePhone().apply { downloadBy229(copy); shorten() }
            assertEquals("Sample Branch Customer Support for Garden Furniture andTools", phone.shown())
            if (looked) assertNotNull(phone.look(copy))
            var there = copy
            // Left as it was beside the whole last name, it read as one the user typed from the second edit on.
            repeat(3) {
                phone.addNote()
                there = phone.upload(there)
                assertEquals("looked $looked, edit ${it + 1}", copy.names(), there.names())
                assertEquals("Sample Branch Customer Support for Garden Furniture and Tools", phone.shown())
            }
        }
        // Without a first and last name on Proton the provider splits the display name, and the name it puts together of these has
        // no comma and no dot: Proton's again, as a download writes it.
        for (looked in listOf(true, false)) {
            val copy = proton("Sample Person, Customer Support for Garden Furniture and |Tools Dept.")
            val phone = FakePhone().apply { downloadBy229(copy); shorten() }
            assertEquals("Sample Person Customer Support for Garden Furniture andTools Dept", phone.shown())
            if (looked) assertNotNull(phone.look(copy))
            var there = copy
            repeat(3) {
                phone.addNote()
                there = phone.upload(there)
                assertEquals("looked $looked, edit ${it + 1}", copy.names(), there.names())
                assertEquals(copy.card.formattedName.value, phone.shown())
            }
        }
        // One that is Proton's own, letter for letter, stays as Proton has it.
        val own = proton("Sample Branch andTools", "N:and |Tools;Sample Branch;;;")
        val phone = FakePhone().apply { downloadBy229(own) }
        phone.look(own)
        assertEquals("Sample Branch andTools", phone.shown())
        phone.addNote()
        assertEquals(own.names(), phone.upload(own).names())
    }

    @Test
    fun `a part of the name changed on the phone leaves the others on Proton as they are`() {
        val name = StructuredName.CONTENT_ITEM_TYPE
        for (refused in listOf(false, true)) {
            // The first name, and with it the display name a contacts app makes of the two. The last name was cut.
            val copy = proton("Sample of the Longer Family Names (Branch North)", "N:of the Longer |Family Names;Sample;;;")
            val phone = FakePhone().apply { downloadBy229(copy); edit(name, StructuredName.GIVEN_NAME to "Simple"); shorten(); dirty = true }
            if (refused) phone.unanswered(phone.send(copy).second)
            var there = copy
            repeat(2) {
                there = phone.upload(there)
                assertEquals("refused $refused", listOf("FN:Simple of the Longer Family Names", "N:of the Longer Family Names;Simple;;;"), there.lines("FN", "N"))
                phone.addNote()
            }
            assertEquals("Simple of the Longer Family Names", phone.shown())
            // The title: no part of the display name the phone shows, so Proton's stays.
            val titled = proton("Dr. Sample of the Longer Family Names (Branch North)", "N:of the Longer |Family Names;Sample;;Dr.;")
            val other = FakePhone().apply { downloadBy229(titled); shorten(); edit(name, StructuredName.PREFIX to null) }
            if (refused) other.unanswered(other.send(titled).second)
            assertEquals("refused $refused", titled.lines("FN") + "N:of the Longer Family Names;Sample;;;", other.upload(titled).lines("FN", "N"))
        }
    }

    @Test
    fun `a sync that leaves the phone's rows leaves a name the record has cut, until both are whole`() {
        for (mode in ContactNameMode.entries) {
            // A rule judged again, or a new name mode, while an edit of the contact waits: Proton's card is recorded only.
            val copy = proton(long, "X-PHONETIC-FIRST-NAME:Kus-tomer")
            val phone = FakePhone(mode).apply { downloadBy229(copy); addNote(); judged(copy) }
            assertEquals(cut, phone.recordedFn)
            assertEquals("$mode", copy.names(), phone.upload(copy).names())
            assertEquals(whole, phone.recordedFn)
            // The whole name on record beside a cut one on the phone sent a name nobody had entered.
            val before = FakePhone(mode).apply { downloadBy229(copy); addNote(); recordedFn = whole }
            assertNotEquals("$mode", copy.names(), before.upload(copy).names())
        }
        val card = proton("Sample Person of the Longer |Family Names", "N:of the Longer |Family Names;Sample Person;;;").card
        val none = ContactSyncEntity("a@example.test", "c1", 1L)
        val recorded = none.withNamesOf(card)
        assertEquals(listOf("Sample Person of the Longer Family Names", 1, "Sample Person", "of the Longer Family Names"), recorded.run { listOf(serverFn, serverHasN, serverGiven, serverFamily) })
        assertEquals(recorded, recorded.withNamesOf(card))
        val older = none.copy(serverFn = "Sample Person of the LongerFamily Names", serverGiven = "Sample Person", serverFamily = "of the LongerFamily Names")
        assertEquals(older.copy(serverHasN = 1), older.withNamesOf(card))
        // Another name is another version's of the contact: Proton's now.
        assertEquals(recorded, none.copy(serverFn = "Simple Person", serverGiven = "Simple", serverFamily = "Person").withNamesOf(card))
        val gone = older.withNamesOf(proton("Sample Person").card)
        assertEquals(listOf("Sample Person", 0, null, null), gone.run { listOf(serverFn, serverHasN, serverGiven, serverFamily) })
    }

    @Test
    fun `a name renamed on the phone replaces the one it showed, though the record has that cut`() {
        // Proton's least preferred name, which versions up to 2.2.7 showed.
        val copy = proton("Sample Person", second = long)
        val phone = FakePhone().apply {
            downloadBy229(copy)
            recordedFn = cut
            edit(StructuredName.CONTENT_ITEM_TYPE, StructuredName.GIVEN_NAME to "New", StructuredName.FAMILY_NAME to "Name", StructuredName.DISPLAY_NAME to "New Name")
        }
        assertEquals(listOf("New Name", "Sample Person"), phone.upload(copy).card.formattedNames.map { it.value })
    }

    @Test
    fun `over many made-up contacts no look, no judgement and no lost edit changes a name on Proton`() {
        var cutNames = 0
        var uploads = 0
        for (seed in 0 until 3000) {
            val random = Random(seed)
            fun words(count: IntRange) = List(count.random(random)) { WORDS.random(random) }.joinToString(" ")
            fun folded(line: String, often: Int): String {
                val places = line.indices.filter { it > 0 && line[it - 1] == ' ' }
                return if (places.isEmpty() || random.nextInt(often) > 0) line else places.random(random).let { line.take(it) + "|" + line.drop(it) }
            }
            val given = words(0..3)
            val family = words(1..4)
            val hasName = random.nextInt(3) > 0
            val fn = if (hasName && random.nextBoolean()) "$given $family".trim() else words(3..12)
            val lines = listOfNotNull(
                "N:${folded(family, 2)};$given;;;".takeIf { hasName }, "X-PHONETIC-FIRST-NAME:Sam-pel".takeIf { random.nextInt(4) == 0 },
                "NICKNAME:Nick".takeIf { random.nextInt(5) == 0 }, "TEL;TYPE=Reception:+12025550100".takeIf { random.nextInt(3) == 0 },
            )
            val copy = proton(folded(fn, 2), *lines.toTypedArray(), second = words(2..3).takeIf { random.nextInt(8) == 0 })
            if (copy.trimmed != null) cutNames++
            val phone = FakePhone(ContactNameMode.entries.random(random)).apply { downloadBy229(copy); if (androids() != null && random.nextBoolean()) shorten() }
            var there = copy
            repeat(random.nextInt(2, 6)) { step ->
                if (random.nextInt(3) == 0) phone.look(there) else {
                    phone.addNote()
                    if (random.nextInt(4) == 0) phone.judged(there)
                    val (after, sent) = phone.send(there)
                    val end = random.nextInt(4)
                    if (end > 0) there = after
                    if (end > 1) phone.settle(sent) else phone.unanswered(sent)
                    uploads++
                }
                assertEquals("contact $seed, step $step", copy.names(), there.names())
                // Whole rows, whole names on record: what the next upload reads the one by.
                if (ContactsMapper.rowsCurrent(phone.mark)) {
                    assertTrue("contact $seed, step $step", phone.recordedFn in copy.card.formattedNames.map { it.value })
                    if (hasName) assertEquals("contact $seed, step $step", family, phone.mapping.serverFamily)
                }
            }
        }
        assertTrue("$cutNames contacts with a cut name, $uploads uploads", cutNames > 1500 && uploads > 6000)
    }

    // ---- Where it is wired --------------------------------------------------------------------------------------------

    private val adapter = File("src/main/java/me/proton/sync/contacts/ContactsSyncAdapter.kt").readText().replace("\r\n", "\n")

    private fun body(signature: String): String {
        assertTrue(signature, adapter.contains(signature))
        return adapter.substringAfter(signature).substringBefore("\n    }\n").lines().filterNot { it.trim().startsWith("//") }
            .joinToString(" ").replace(Regex("\\s+"), " ").trim()
    }

    @Test
    fun `the fake phone's steps for the name are the adapter's, line for line`() {
        // Both log, which no JVM test can. One changed here is to be changed in FakePhone.protonsName, which every test uploads by.
        assertEquals(
            "if (mapping?.serverHasN != 0) return val serverFn = mapping.serverFn?.trim()?.takeIf { it.isNotEmpty() } ?: return " +
                "val localFn = vCard.formattedName?.value?.trim() ?: return if (!hasStructuredName(vCard)) return " +
                "val n = vCard.structuredName val rebuilt = listOfNotNull(n?.given, n?.family) .map { it.trim() }.filter { it.isNotEmpty() }.joinToString(\" \") " +
                "if (!isAndroidsOwnDerivation(localFn, serverFn, rebuilt)) return " +
                "SyncLog.d(TAG, \"Not uploading a structured name Android derived for \${mapping.protonContactId}\") vCard.structuredName = null " +
                "val recorded = mapping.serverFn ?: return if (vCard.formattedName?.value != recorded) { " +
                "SyncLog.d(TAG, \"Restoring the display name Android rewrote for \${mapping.protonContactId}\") vCard.setFormattedName(recorded) }",
            body("private fun stripInventedName(vCard: VCard, mapping: ContactSyncEntity?) {")
        )
        assertEquals(
            "if (mapping == null) return val n = vCard.structuredName val restore = serverDisplayNameToRestore( serverHasN = mapping.serverHasN, " +
                "serverFn = mapping.serverFn, serverGiven = mapping.serverGiven, serverFamily = mapping.serverFamily, localFn = vCard.formattedName?.value, " +
                "given = n?.given, family = n?.family, extraParts = if (n == null) emptyList() else n.prefixes + n.suffixes + n.additionalNames, ) ?: return " +
                "SyncLog.d(TAG, \"Keeping Proton's display name for \${mapping.protonContactId}; the phone only holds Android's shortening\") vCard.setFormattedName(restore)",
            body("private fun preserveServerDisplayName(vCard: VCard, mapping: ContactSyncEntity?) {")
        )
        val upload = body("private suspend fun uploadModifiedContact(")
        assertTrue(upload, upload.contains("?.also { built -> stripInventedName(built, mapping) } ?.also { built -> preserveServerDisplayName(built, mapping) }"))
    }

    @Test
    fun `whatever records Proton's card without writing the phone keeps the names by the one rule`() {
        val unwritten = body("private suspend fun recordWithoutWriting(")
        // The backfill, a contact held for a rule's question, and one with an edit waiting.
        assertTrue(unwritten, unwritten.contains("contactSyncDao.upsert(row.withNamesOf(vCard))"))
        assertEquals(unwritten, 3, Regex("withNamesOf\\(vCard\\)").findAll(unwritten).count())
        // The names straight from the card only for one with no row on the phone.
        assertEquals(unwritten, 1, Regex("serverFn = ").findAll(unwritten).count())
        assertTrue(unwritten, unwritten.substringBefore("serverFn = vCard.formattedName?.value").substringAfterLast("ContactSyncEntity(").contains("androidRawContactId = null,"))
        val large = body("private suspend fun handleTooLargeContact(")
        assertTrue(large, large.contains(").withNamesOf(vCard)") && !large.contains("serverFn = "))
        val look = body("private suspend fun lookAgain(")
        assertTrue(look, look.contains("whole.copy(lastModified = contactMeta.modifyTime).withNamesOf(card.vCard)") && !look.contains("serverFn = "))
        assertFalse(adapter.contains("recordedDisplayName(row"))
    }

    private companion object {
        val WORDS = "Customer Support Department of the Sample Company for Garden Furniture and Tools Branch North Office Erik Dr. Test-Works Family Names".split(" ")
    }
}
