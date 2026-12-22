package me.proton.sync.contacts

import android.provider.ContactsContract.CommonDataKinds.Nickname
import android.provider.ContactsContract.CommonDataKinds.Note
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.StructuredPostal
import me.proton.sync.api.models.ContactCard
import me.proton.sync.contacts.FakePhone.Companion.addNote
import me.proton.sync.contacts.FakePhone.Companion.job
import me.proton.sync.contacts.FakePhone.Companion.name
import me.proton.sync.db.entities.ContactSyncEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.IOException

/**
 * An update of a contact that Proton took although its answer never came (a connection cut, the app ended): the next sync
 * asked which version to keep of a contact changed on both sides, although both were the same edit (2.2.10, found in round
 * 10). Each update notes what it sends (SentCards), and the next sync looks whether that is what Proton has. The digests,
 * and one contact synced as the adapter does it ([OneContact]); then where it is wired. Made-up values only.
 */
class SentCardsTest {

    private fun card(type: Int, data: String, signature: String?) = ContactCard(type, data, signature)

    private val sent = listOf(
        card(ContactCard.TYPE_CLEARTEXT, "BEGIN:VCARD\r\nCATEGORIES:Friends\r\nEND:VCARD", null),
        card(ContactCard.TYPE_SIGNED, "BEGIN:VCARD\r\nFN:Sample Person\r\nEND:VCARD", "-----BEGIN PGP SIGNATURE-----\n\nAAAA\n-----END PGP SIGNATURE-----"),
        card(ContactCard.TYPE_ENCRYPTED_AND_SIGNED, "-----BEGIN PGP MESSAGE-----\n\nBBBB\n-----END PGP MESSAGE-----\n", "signature two"),
    )

    @Test
    fun `Proton's copy is the one sent whatever its order and line ends, and no other is`() {
        val digest = SentCards.digestOf(sent)
        assertEquals(digest, SentCards.digestOf(sent.reversed()))
        assertEquals(digest, SentCards.digestOf(sent.map { it.copy(data = it.data.replace("\r\n", "\n").trimEnd(), signature = it.signature?.plus("\r\n")) }))
        // The cleartext card alone is not the user's: Proton could write one of its own.
        assertEquals(digest, SentCards.digestOf(sent.drop(1)))
        // Encrypted or signed anew, as any other update is, with the same content too.
        for (i in 1..2) {
            assertNotEquals(digest, SentCards.digestOf(sent.mapIndexed { n, card -> if (n == i) card.copy(signature = "another") else card }))
            assertNotEquals(digest, SentCards.digestOf(sent.filterIndexed { n, _ -> n != i }))
        }
        assertNotEquals(digest, SentCards.digestOf(sent.map { it.copy(data = it.data.replace("Sample Person", "Other Person")) }))
        assertNotEquals(digest, SentCards.digestOf(sent.map { if (it.type == ContactCard.TYPE_SIGNED) it.copy(type = ContactCard.TYPE_ENCRYPTED) else it }))
        // Nothing to know them by: no note, and the contact is asked about as before.
        assertNull(SentCards.digestOf(sent.take(1)))
        assertNull(SentCards.digestOf(listOf(sent[0], card(ContactCard.TYPE_ENCRYPTED, sent[2].data, null))))
        assertNull(SentCards.noteOf(emptyList(), null))
        // The groups it names go with it; a note of an older version has none, which is not "no groups".
        val note = SentCards.read(SentCards.noteOf(sent, null, setOf("work", "friends")))!!
        assertEquals(digest, note.digest); assertEquals("friends,work", note.labels); assertNull(note.shown)
        assertEquals("", SentCards.read(SentCards.noteOf(sent, null, emptySet()))!!.labels)
        assertNull(SentCards.read(SentCards.noteOf(sent, null))!!.labels)
        assertEquals("an older note", "the rest" to null, SentCards.read("$digest the rest")!!.let { it.shown to it.labels })
    }

    /** An armored PGP text of [kind] holding [base64], as [width] wraps it. */
    private fun armored(kind: String, base64: String, width: Int, headers: String = "", checksum: String = "=AbC1", end: String = "\n") =
        (listOf("-----BEGIN PGP $kind-----") + listOf(headers).filter { it.isNotEmpty() } + "" + base64.chunked(width) +
            listOf(checksum).filter { it.isNotEmpty() } + "-----END PGP $kind-----").joinToString(end)

    /**
     * Read from Proton's answer on a phone (2026-12-21) to an edit with a photo: the encrypted card's pieces of 32768 and 768
     * bytes (partial lengths, as the app's PGP library writes them) came back as one of 33536, the signatures as sent.
     */
    @Test
    fun `an encrypted text Proton packs anew is the one sent, by its signature`() {
        val vCard = "BEGIN:VCARD\r\nFN:Sample Person\r\nEND:VCARD"
        fun cards(message: ByteArray, signature: String = "wsBcBAAB".repeat(20)) = listOf(
            card(ContactCard.TYPE_SIGNED, vCard, armored("SIGNATURE", "wsBcBAEB".repeat(20), 64)),
            card(ContactCard.TYPE_ENCRYPTED_AND_SIGNED, armored("MESSAGE", java.util.Base64.getEncoder().encodeToString(message), 64), armored("SIGNATURE", signature, 64)),
        )
        val content = ByteArray(33536) { (it * 31 + it / 251).toByte() }
        // A new-format packet, tag 18: a piece of 2^15 bytes and one of 768 in two octets of length, or all in five octets.
        val sentAs = byteArrayOf(0xD2.toByte(), (224 + 15).toByte()) + content.take(32768) + byteArrayOf((192 + 2).toByte(), 64) + content.drop(32768)
        val cameBack = byteArrayOf(0xD2.toByte(), 0xFF.toByte(), 0, 0, 0x83.toByte(), 0) + content
        assertEquals(SentCards.digestOf(cards(sentAs)), SentCards.digestOf(cards(cameBack)))
        assertNotEquals(SentCards.digestOf(cards(sentAs)), SentCards.digestOf(cards(cameBack, signature = "wsBcBAAC".repeat(20))))
    }

    /**
     * Read from Proton's answer on a phone (2026-12-21): the texts are the ones sent, their lines 60 characters long where the
     * app sends 64. Compared as sent, no lost answer was ever known, and each still brought the question.
     */
    @Test
    fun `an armored text is the one sent however Proton wraps it, and no other is`() {
        val alphabet = ('A'..'Z') + ('a'..'z') + ('0'..'9') + listOf('+', '/')
        // Every length of the last line, padded as Base64 is: also the paddings that get a line of their own.
        for (length in 236..260) {
            val base64 = (0 until length).map { alphabet[(it * 37 + it / 7) % 64] }.joinToString("") + "=".repeat((4 - length % 4) % 4)
            fun cards(width: Int, headers: String = "", checksum: String = "=AbC1", end: String = "\n", text: String = base64) = listOf(
                card(ContactCard.TYPE_SIGNED, "BEGIN:VCARD\r\nFN:Sample Person\r\nEND:VCARD", armored("SIGNATURE", text, width, headers, checksum, end)),
                card(ContactCard.TYPE_ENCRYPTED_AND_SIGNED, armored("MESSAGE", text.reversed().trimStart('=') , width, headers, checksum, end), armored("SIGNATURE", text, width, headers, checksum, end)),
            )
            val digest = SentCards.digestOf(cards(64))
            assertEquals("$length", digest, SentCards.digestOf(cards(60)))
            assertEquals("$length", digest, SentCards.digestOf(cards(60, end = "\r\n")))
            assertEquals("$length", digest, SentCards.digestOf(cards(76, headers = "Version: ProtonMail\nComment: https://proton.me", checksum = "")))
            // One character of another one, or one less, is another text.
            for (at in listOf(0, 59, 63, length - 1)) {
                val other = if (base64[at] == 'A') 'B' else 'A'
                assertNotEquals("$length at $at", digest, SentCards.digestOf(cards(60, text = base64.replaceRange(at, at + 1, "$other"))))
                assertNotEquals("$length without $at", digest, SentCards.digestOf(cards(60, text = base64.removeRange(at, at + 1))))
            }
        }
        // Only a text that is an armored one from its first line to its last; a card's own text counts with its line breaks.
        assertNull(SentCards.body("BEGIN:VCARD\r\nNOTE:-----BEGIN PGP MESSAGE-----\r\nEND:VCARD"))
        assertNull(SentCards.body("-----BEGIN PGP MESSAGE-----"))
        assertNull(SentCards.body(""))
        val vCard = "BEGIN:VCARD\r\nFN:Sample Person\r\nEND:VCARD"
        val signature = armored("SIGNATURE", "A".repeat(100), 64)
        assertNotEquals(
            SentCards.digestOf(listOf(card(ContactCard.TYPE_SIGNED, vCard, signature))),
            SentCards.digestOf(listOf(card(ContactCard.TYPE_SIGNED, vCard.replace("Sample Person", "Sample\r\n  Person"), signature)))
        )
    }

    @Test
    fun `a note keeps the digest and what the phone shows, and nothing of the contact`() {
        val shown = ShownFields.ofDownload(ProtonCopy.of("TITLE:Engineer", "TITLE:Manager", "NICKNAME:Al").card, null, avatar = false, portrait = false)
        val note = SentCards.noteOf(sent, shown)!!
        assertEquals(SentCards.digestOf(sent) to shown.text(), SentCards.read(note)!!.let { it.digest to it.shown })
        assertEquals(shown.text(), ShownFields.read(SentCards.read(note)!!.shown)!!.text())
        for (value in listOf("Sample", "Engineer", "Manager", "Al,", "Friends")) assertFalse(value, note.contains(value))
        // Proton's own content sent back (the one-time re-sign): the digest alone.
        assertEquals(SentCards.digestOf(sent), SentCards.noteOf(sent, null))
        assertNull(SentCards.read(SentCards.noteOf(sent, null))!!.shown)
        assertNull(SentCards.read(null))
        assertNull(SentCards.read(""))
    }

    @Test
    fun `the debug fixture drops one answer of each contact it names, and nothing when it is off`() {
        try {
            SentCards.loseAnswerIfDebug("c1")
            SentCards.debugLosing = setOf("c1", "c2")
            SentCards.loseAnswerIfDebug("c3")
            assertThrows(IOException::class.java) { SentCards.loseAnswerIfDebug("c1") }
            SentCards.loseAnswerIfDebug("c1")
            assertThrows(IOException::class.java) { SentCards.loseAnswerIfDebug("c2") }
            assertNull(SentCards.debugLosing)
        } finally {
            SentCards.debugLosing = null
        }
    }

    // ---- One contact, synced as the adapter does it -------------------------------------------------------------------

    private enum class Outcome { UPLOADED, NO_ANSWER, ASKED, DOWNLOADED, UNCHANGED }

    /** What becomes of an update: its answer comes, gets lost once Proton took it, or it never reaches Proton. */
    private enum class Line { UP, CUT_AFTER, CUT_BEFORE }

    /**
     * One contact on the phone and on Proton: the updates without an answer first (ContactsSyncAdapter.takeLostAnswers), then
     * the header pass (routeHeader), then the upload (sendUpdate, settleUpload). [noted] false: as through 2.2.9. [whole]
     * false: rows of an older version stay as they are until an answer comes, as until R10B-REV-5.
     */
    private class OneContact(val phone: FakePhone, private val noted: Boolean = true, private val whole: Boolean = true) {
        var proton = ProtonCopy.of()
        var modifyTime = 0L
        private var cards = emptyList<ContactCard>()
        var record: ContactSyncEntity by phone::mapping
        var decision: String? = null
        private var clock = 1_000L

        /** Every update is encrypted and signed anew. */
        private fun sealed(copy: ProtonCopy) = listOf(
            ContactCard(ContactCard.TYPE_SIGNED, copy.signed, "signature ${++clock}"),
            ContactCard(ContactCard.TYPE_ENCRYPTED_AND_SIGNED, "sealed ${++clock} " + copy.encrypted, "signature $clock"),
        )

        private fun store(copy: ProtonCopy, sent: List<ContactCard> = sealed(copy)) {
            proton = copy
            cards = sent
            modifyTime = ++clock
        }

        /** Changed in Proton web, by line. */
        fun editOnProton(vararg lines: String) = store(ProtonCopy.of(*lines, fn = proton.card.formattedName.value))

        /** In step: the phone has what Proton has. */
        fun inStep(copy: ProtonCopy) {
            store(copy)
            phone.download(copy)
            record = record.copy(lastModified = modifyTime)
        }

        fun sync(line: Line = Line.UP): Outcome {
            SentCards.read(record.sentCards)?.takeIf { record.lastModified < modifyTime }?.let { note ->
                val took = SentCards.digestOf(cards) == note.digest
                if (took && note.shown != null) phone.record = ShownFields.read(note.shown)
                record = record.copy(lastModified = if (took) modifyTime else record.lastModified, sentCards = null)
            }
            if (record.lastModified < modifyTime) {
                if (phone.dirty) {
                    if (ConflictResolutionReceiver.answerAbout(decision, modifyTime) != ConflictResolutionReceiver.DECISION_LOCAL) return Outcome.ASKED
                } else {
                    phone.download(proton)
                    record = record.copy(lastModified = modifyTime, sentCards = null)
                    return Outcome.DOWNLOADED
                }
            }
            if (!phone.dirty) return Outcome.UNCHANGED
            val (after, copy) = phone.send(proton)
            val sent = sealed(after)
            if (noted) record = record.copy(sentCards = SentCards.noteOf(sent, copy.after))
            if (line != Line.CUT_BEFORE) store(after, sent)
            if (line != Line.UP) {
                if (whole) phone.unanswered(copy)
                return Outcome.NO_ANSWER
            }
            phone.settle(copy)
            decision = null
            record = record.copy(lastModified = modifyTime, sentCards = null)
            return Outcome.UPLOADED
        }

        /** The one-time re-sign of the contact's cards (ContactCardResignPass.resignOne): Proton's own content, signed anew. */
        fun resign(line: Line) {
            val sent = sealed(proton)
            if (noted) record = record.copy(sentCards = SentCards.noteOf(sent, null))
            store(proton, sent)
            if (line == Line.UP) record = record.copy(lastModified = modifyTime, sentCards = null)
        }
    }

    private fun contact(noted: Boolean = true, vararg lines: String = arrayOf("NOTE:First", "TITLE:Engineer", "TITLE:Manager")) =
        OneContact(FakePhone(), noted).apply { inStep(ProtonCopy.of(*lines)) }

    @Test
    fun `an edit whose answer got lost is no change on both sides, and goes up once more`() {
        val contact = contact()
        contact.phone.addNote()
        assertEquals(Outcome.NO_ANSWER, contact.sync(Line.CUT_AFTER))
        assertTrue(contact.phone.dirty)
        // Asked about through 2.2.9, both versions being the same edit.
        assertEquals(Outcome.ASKED, contact(noted = false).run { phone.addNote(); sync(Line.CUT_AFTER); sync() })
        assertEquals(Outcome.UPLOADED, contact.sync())
        assertEquals(listOf("NOTE:First", "NOTE:Fixture edit"), contact.proton.lines("NOTE"))
        assertEquals(listOf("TITLE:Engineer", "TITLE:Manager"), contact.proton.lines("TITLE"))
        assertFalse(contact.phone.dirty)
        assertNull(contact.record.sentCards)
        assertEquals(Outcome.UNCHANGED, contact.sync())
        // The line stays bad: each sync finds the one before it taken.
        contact.phone.addNote()
        repeat(3) { assertEquals(Outcome.NO_ANSWER, contact.sync(Line.CUT_AFTER)) }
        assertEquals(Outcome.UPLOADED, contact.sync())
    }

    @Test
    fun `what the user changed since goes up with it, a deletion of what the lost edit added too`() {
        val contact = contact()
        contact.phone.add(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME to "Al")
        contact.phone.photo = byteArrayOf(1, 2, 3)
        assertEquals(Outcome.NO_ANSWER, contact.sync(Line.CUT_AFTER))
        assertEquals(listOf("NICKNAME:Al"), contact.proton.lines("NICKNAME"))
        contact.phone.delete(Nickname.CONTENT_ITEM_TYPE)
        contact.phone.photo = null
        contact.phone.addNote()
        assertEquals(Outcome.UPLOADED, contact.sync())
        // Without what the lost update was to leave on the phone, both read as Proton's own that the phone never showed.
        assertEquals(emptyList<String>(), contact.proton.lines("NICKNAME", "PHOTO"))
        assertEquals(listOf("NOTE:First", "NOTE:Fixture edit"), contact.proton.lines("NOTE"))
        assertEquals(listOf("TITLE:Engineer", "TITLE:Manager"), contact.proton.lines("TITLE"))
    }

    @Test
    fun `a contact changed on Proton after the lost answer is asked about, and one the edit never reached is not`() {
        val contact = contact()
        contact.phone.addNote()
        contact.sync(Line.CUT_AFTER)
        contact.editOnProton("NOTE:Changed in web")
        assertEquals(Outcome.ASKED, contact.sync())
        assertNull("looked at once", contact.record.sentCards)
        assertEquals(Outcome.ASKED, contact.sync())
        assertEquals(listOf("NOTE:Changed in web"), contact.proton.lines("NOTE"))

        val unreached = contact()
        unreached.phone.addNote()
        assertEquals(Outcome.NO_ANSWER, unreached.sync(Line.CUT_BEFORE))
        assertEquals(Outcome.UPLOADED, unreached.sync())
        // Changed in web while the edit waited to go up again: asked, as ever.
        unreached.phone.addNote()
        unreached.sync(Line.CUT_BEFORE)
        unreached.editOnProton("NOTE:Changed in web")
        assertEquals(Outcome.ASKED, unreached.sync())
    }

    @Test
    fun `Keep mine whose answer got lost is not asked again`() {
        for (noted in listOf(false, true)) {
            val contact = contact(noted)
            contact.phone.addNote()
            contact.editOnProton("NOTE:Changed in web")
            assertEquals(Outcome.ASKED, contact.sync())
            contact.decision = "${ConflictResolutionReceiver.DECISION_LOCAL}:${contact.modifyTime}"
            assertEquals(Outcome.NO_ANSWER, contact.sync(Line.CUT_AFTER))
            // The answer stands for the version it was given about, and Proton has a later one: the phone's own.
            assertEquals(if (noted) Outcome.UPLOADED else Outcome.ASKED, contact.sync())
        }
    }

    @Test
    fun `a contact signed again without an answer keeps what only the phone has`() {
        for (noted in listOf(false, true)) {
            val contact = contact(noted)
            // As 2.2.9 left it: a post office box it never sent, the contact clean.
            contact.phone.job("Acme Samples", null)
            contact.phone.add(StructuredPostal.CONTENT_ITEM_TYPE, StructuredPostal.POBOX to "PO Box 5", StructuredPostal.STREET to "Main Street 1")
            contact.phone.dirty = false
            contact.resign(Line.CUT_AFTER)
            assertEquals(if (noted) Outcome.UNCHANGED else Outcome.DOWNLOADED, contact.sync())
            assertEquals(if (noted) listOf("PO Box 5") else emptyList(), contact.phone.column(StructuredPostal.CONTENT_ITEM_TYPE, StructuredPostal.POBOX))
        }
        // Edited on the phone before the next sync: the edit goes up, nothing is asked.
        val edited = contact()
        edited.resign(Line.CUT_AFTER)
        edited.phone.addNote()
        assertEquals(Outcome.UPLOADED, edited.sync())
    }

    @Test
    fun `rows a version up to 2-2-9 left are made whole though the answer got lost, the edit still waiting`() {
        val proton = ProtonCopy.of("ADR;TYPE=home:PO Box 7;;Long Street 12;Sampletown;;12345;Sampleland", "NOTE:First")
        val contact = contact().apply { inStep(proton); phone.downloadBy229(proton) }
        contact.phone.addNote()
        for (line in listOf(Line.CUT_BEFORE, Line.CUT_AFTER)) {
            assertEquals(Outcome.NO_ANSWER, contact.sync(line))
            assertTrue(contact.phone.dirty)
            assertEquals(listOf<String?>("PO Box 7"), contact.phone.column(StructuredPostal.CONTENT_ITEM_TYPE, StructuredPostal.POBOX))
        }
        assertEquals(Outcome.UPLOADED, contact.sync())
        assertEquals("PO Box 7", contact.proton.card.addresses.single().poBox)
        assertEquals(ContactsMapper.ROWS_VERSION, contact.phone.mark)
        assertEquals(listOf("First", "Fixture edit"), contact.phone.column(Note.CONTENT_ITEM_TYPE, Note.NOTE))
    }

    @Test
    fun `the names on record become whole with them, and its note of what was sent stays (R11-NO-ANSWER-NAMES)`() {
        val fn = "Customer Support Department of the Sample Company for Garden Furniture and Tools"
        for (mode in ContactNameMode.entries) for (lost in listOf(Line.CUT_BEFORE, Line.CUT_AFTER)) {
            val proton = ProtonCopy.of("NOTE:First", fn = fn.replace("and Tools", "and \r\n Tools"))
            val contact = OneContact(FakePhone(mode)).apply { inStep(proton); phone.downloadBy229(proton) }
            assertEquals(fn.replace("and Tools", "andTools"), contact.record.serverFn)
            contact.phone.addNote()
            // More than one bad day, and the user takes back what the edit added.
            repeat(2) {
                assertEquals(Outcome.NO_ANSWER, contact.sync(lost))
                assertEquals("$mode, $lost", fn, contact.record.serverFn)
                assertNotNull("$mode, $lost", contact.record.sentCards)
            }
            contact.phone.delete(Note.CONTENT_ITEM_TYPE) { it[Note.NOTE] == "Fixture edit" }
            assertEquals(Outcome.UPLOADED, contact.sync())
            assertEquals("$mode, $lost", listOf("FN:$fn", "NOTE:First"), contact.proton.lines("FN", "N", "NICKNAME", "NOTE"))
        }
    }

    @Test
    fun `what a lost edit put into rows of an older version can be taken back before the next sync (R10B-REV-5)`() {
        val proton = ProtonCopy.of("ADR;TYPE=home:;;Main Street 1;Sampletown;;;", "TEL:+12025550100", "X-SIP:one@example.test", "NOTE:First")
        val address = StructuredPostal.CONTENT_ITEM_TYPE
        /** The kind of row, what the lost edit puts into it, and how it is taken back. */
        val edits = listOf<Triple<String, FakePhone.() -> Unit, FakePhone.() -> Unit>>(
            Triple("ADR", { edit(address, StructuredPostal.POBOX to "PO Box 5", StructuredPostal.NEIGHBORHOOD to "Rear") }, { edit(address, StructuredPostal.POBOX to null, StructuredPostal.NEIGHBORHOOD to null) }),
            Triple("TEL", { edit(Phone.CONTENT_ITEM_TYPE, Phone.TYPE to Phone.TYPE_CUSTOM, Phone.LABEL to "Nanny") }, { edit(Phone.CONTENT_ITEM_TYPE, Phone.TYPE to Phone.TYPE_OTHER, Phone.LABEL to null) }),
            Triple("X-SIP", { add(PhoneFields.SIP_ROW, *PhoneFields.sipColumns("two@example.test").toList().toTypedArray()) }, { delete(PhoneFields.SIP_ROW) { PhoneFields.sip(it) == "two@example.test" } }),
        )
        for ((property, put, takeBack) in edits) for (whole in listOf(true, false)) {
            val contact = OneContact(FakePhone(), whole = whole).apply { inStep(proton); phone.downloadBy229(proton) }
            contact.phone.put()
            assertEquals(Outcome.NO_ANSWER, contact.sync(Line.CUT_AFTER))
            val lost = contact.proton.lines(property)
            contact.phone.takeBack()
            assertEquals(Outcome.UPLOADED, contact.sync())
            val now = contact.proton.lines(property)
            if (whole) {
                assertFalse(property, now == lost)
                assertTrue("$property $now", now.none { "PO Box" in it || "Rear" in it || "Nanny" in it || "two@" in it })
            } else {
                assertEquals("read as what an older download had left out, it came back on both sides", lost, now)
            }
            assertEquals(property, if (whole) 0 else 1, contact.phone.rows.count { row -> row.columns.values.any { it in setOf("PO Box 5", "Nanny", "two@example.test") } })
        }
    }

    // ---- Where it is wired --------------------------------------------------------------------------------------------

    private fun source(path: String) = File("src/main/java/me/proton/sync/$path").readText().replace("\r\n", "\n")

    private fun code(text: String): String = text.lines().filterNot { line -> line.trim().let { it.startsWith("*") || it.startsWith("/*") || it.startsWith("//") } }
        .joinToString(" ").replace(Regex("\\s+"), " ")

    private fun body(text: String, signature: String): String {
        assertTrue(signature, text.contains(signature))
        return code(text.substringAfter(signature).substringBefore("\n    }\n"))
    }

    @Test
    fun `every edit's update notes what it sends before it goes, and its answer ends the note`() {
        val adapter = source("contacts/ContactsSyncAdapter.kt")
        assertTrue(body(adapter, "private suspend fun uploadModifiedContact(").contains("val response = sendUpdate(provider, account, mapping, cards, tally.phone) if (response.isSuccessful) { contactSyncDao.upsert(recordAfterUpload("))
        val send = body(adapter, "private suspend fun sendUpdate(")
        val noted = send.indexOf("contactSyncDao.setSentCards(mapping.accountName, mapping.protonContactId, SentCards.noteOf(cards, phone.after, phone.sentLabels))")
        val put = send.indexOf("val answer = apiClient.updateContact(mapping.accountName, mapping.protonContactId, UpdateContactRequest(cards = cards))")
        assertTrue(send, noted in 0 until put && put < send.indexOf("SentCards.loseAnswerIfDebug(mapping.protonContactId)"))
        // Whatever kept Proton's answer away, a cut connection or a gateway's error, the rows are made whole (R10B-REV-5), and the
        // names in the record with them, the one read anew that has the note (R11-NO-ANSWER-NAMES): neither without the other.
        assertTrue(send, send.contains("taken = answer.isSuccessful return answer } finally { if (!taken) wholeWithoutAnswer(provider, account, mapping, phone) }"))
        val whole = body(adapter, "private suspend fun wholeWithoutAnswer(")
        assertTrue(whole, whole.contains(
            "withContext(NonCancellable) { try { contactSyncDao.getByProtonId(mapping.accountName, mapping.protonContactId) " +
                "?.let { record -> PhoneCopyStore(provider, account).makeWhole(rawContactId, phone, record) { contactSyncDao.upsert(it) } } " +
                "?.let { runNotes?.sending(rawContactId, it) } } catch (e: Exception) {"
        ))
        val make = body(source("contacts/PhoneCopy.kt"), "suspend fun makeWhole(")
        assertTrue(make, make.contains("val written = LegacyPhoneCopies.withNames(mapping, server, phone.trimmed, store) { try { " +
            "write(rawContactId, emptyList(), completion, marked(completion.shown).apply { if (phone.record != null) remove(RawContacts.SYNC3) }) true }"))
        // An edit made meanwhile stays one the run has not dealt with.
        assertTrue(make, make.contains("return if (written && settled.unchanged) PhoneCopy.digestOf(rows(rawContactId)) else null"))
        assertEquals(1, Regex("apiClient\\.updateContact\\(").findAll(code(adapter)).count())
        // The record its answer makes is a new one, and names no note.
        assertFalse(adapter.substringAfter("private fun recordAfterUpload(").substringBefore("\n    )\n").contains("sentCards"))
        assertFalse(body(adapter, "private suspend fun writeFetchedContact(").contains("sentCards"))
    }

    @Test
    fun `a sync settles the answers it never got before it reads its records`() {
        val adapter = source("contacts/ContactsSyncAdapter.kt")
        val run = body(adapter, "private suspend fun performContactsSync(")
        val listed = run.indexOf("val allContacts = fetchAllContacts(parentAccountName)")
        val settled = run.indexOf("settleLostAnswers(account, parentAccountName, provider, allContacts)")
        assertTrue(run, listed in 0 until settled && settled < run.indexOf("val existingMappings = contactSyncDao.getAllByAccount(parentAccountName)"))
        val settle = body(adapter, "private suspend fun settleLostAnswers(")
        assertTrue(settle, settle.indexOf("adoptPendingCreates(account, parentAccountName, provider, headers)") in 0 until
            settle.indexOf("takeLostAnswers(PhoneCopyStore(provider, account), parentAccountName, headers)"))
        val take = body(adapter, "private suspend fun takeLostAnswers(")
        // Only one Proton lists as changed since its record: the others did not arrive, or were refused, and cost no read.
        assertTrue(take, take.contains("val mapping = unanswered[header.id]?.takeIf { it.lastModified < header.modifyTime } ?: continue"))
        val took = body(adapter, "private suspend fun tookUpdate(")
        assertTrue(took, took.contains("val took = SentCards.digestOf(detail.cards) == note.digest"))
        assertTrue(took, took.contains("if (took && note.shown != null) mapping.androidRawContactId?.let { phone.showing(it, note.shown) }"))
        assertTrue(took, took.contains("contactSyncDao.upsert(mapping.copy(lastModified = if (took) detail.modifyTime else mapping.lastModified, sentCards = null, serverLabels = groups))"))
        // The groups it named are agreed on with it: the phone putting one back would else be undone as a change of web (full review).
        assertTrue(took, took.contains("note.labels == null || mapping.serverLabels == ContactNameRepair.STALE_NAME || !took && listed != note.labels -> mapping.serverLabels detail.contactEmails.isNullOrEmpty() -> null else -> note.labels"))
        // Unread, it stays noted for the next sync: nothing is written before the copy is here.
        assertTrue(took, took.indexOf("return false }") < took.indexOf("contactSyncDao.upsert("))
        val showing = body(source("contacts/PhoneCopy.kt"), "fun showing(rawContactId: Long, shown: String) {")
        assertTrue(showing, showing.contains("write(rawContactId, emptyList(), null, ContentValues().apply { put(RawContacts.SYNC3, shown) })"))
    }

    @Test
    fun `the one-time re-sign notes its updates too, where the phone holds the copy they are made of`() {
        val pass = source("contacts/ContactCardResignPass.kt")
        val one = body(pass, "private suspend fun resignOne(")
        assertTrue(one, one.contains("noteSent(accountName, id, detail.modifyTime, cards) val update = apiClient.updateContact("))
        val note = body(pass, "private suspend fun noteSent(")
        assertTrue(note, note.contains("if (ContactDateRewrite.isCurrent(mapping.lastModified, before)) dao.setSentCards(accountName, id, SentCards.noteOf(cards, shown = null))"))
    }

    @Test
    fun `sync-debug offers the lost answer`() {
        val script = File("../tools/debug/sync-debug.sh")
        assumeTrue("tools/debug/sync-debug.sh is not here (a source snapshot)", script.exists())
        assertTrue(script.readText().contains("|record-ahead|lose-answer|show|clear) ;;"))
        assertTrue(source("contacts/ContactCardFixture.kt").contains("\"lose-answer\" -> loseAnswer(context, account, ab, dao)"))
    }
}
