package me.proton.sync.contacts

import ezvcard.Ezvcard
import ezvcard.VCard
import ezvcard.VCardVersion
import ezvcard.property.Address
import ezvcard.property.Nickname
import ezvcard.property.Organization
import ezvcard.property.StructuredName
import ezvcard.property.Telephone
import me.proton.sync.api.models.ContactCard
import me.proton.sync.crypto.ContactCardSignature.Verdict
import me.proton.sync.crypto.ContactDecryptor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The text a download before 2.2.10 cut on its way to the phone goes back up as Proton has it (the seventh review of
 * 2.2.10, R7C-LEGACY-CUT-VALUES). Until 2.2.10 every merge of a contact's cards trimmed each property's first line before
 * its folds were joined: a value folded right after a space lost that space, one ending in whitespace lost it, and a phone
 * that synced the contact holds it so while Proton's copy has not changed. 2.2.10 reads the cards untrimmed (VCardLinesTest),
 * which stops new damage; here the phone edit's upload gives back what the old reading cut (ContactDecryptor.trimmedReading,
 * ProtonFieldForms.restoreTrimmed). Made-up values only.
 */
class TrimmedReadingTest {

    private companion object {
        const val CRLF = "\r\n"
        const val SIGNED = ContactCard.TYPE_SIGNED
        const val ENCRYPTED = ContactCard.TYPE_ENCRYPTED_AND_SIGNED
    }

    private fun card(vararg lines: String) = (listOf("BEGIN:VCARD", "VERSION:4.0") + lines + "END:VCARD").joinToString(CRLF)

    /** Proton's cards of a contact as web and ez-vcard write them: long values folded right after a space. */
    private val signed = card(
        "FN;PREF=1:Sample Person of the Long Display Name Written for a Fold Right After a ",
        " Space",
        "item1.EMAIL;PREF=1:sample@example.test",
        "UID:proton-web-1234",
    )
    private val encrypted = card(
        "N:Family Name Long Enough for the Fold Which Comes Right After the Space in ",
        " It;Sample;;;",
        "TEL;PREF=1:+12025550100",
        "NOTE:Meet at the ",
        " station by the clock.",
        "item2.ADR;TYPE=home:PO Box 7;Building B;Long Street Name of the Sample Town Written for a Fold ",
        " 12;Sampletown;;12345;Sampleland",
        "TITLE:Head of Sample\u00A0",
        "ROLE:Sampler ",
        "ORG:Sample Company;Unit ",
        "NICKNAME:Sam\u00A0",
        "URL:https://example.test/page ",
    )

    private fun read(vararg texts: Pair<Int, String>) =
        ContactDecryptor.readOf(texts.toList(), texts.map { Verdict.VERIFIED })

    /**
     * The upload a phone edit builds from the rows a download wrote of [card] (ContactsMapper's fields as
     * ContactsSyncAdapter.buildVCardFromAndroid reads them back): what the phone holds of each field and its type.
     */
    private fun phoneUpload(card: VCard): VCard = VCard().apply {
        setFormattedName(card.formattedName.value)
        card.structuredName?.let { n ->
            structuredName = StructuredName().apply {
                family = n.family
                given = n.given
                additionalNames.add(n.additionalNames.joinToString(" "))
                prefixes.add(n.prefixes.joinToString(" "))
                suffixes.add(n.suffixes.joinToString(" "))
            }
        }
        card.emails.forEach { e ->
            addEmail(ezvcard.property.Email(e.value).apply { parameters.types.addAll(ContactFieldTypes.emailTypes(ContactFieldTypes.emailUpTo229(e.parameters.types).type, null)) })
        }
        card.telephoneNumbers.forEach { t ->
            addTelephoneNumber(Telephone(ContactsMapper.phoneNumberOf(t)).apply { parameters.types.addAll(ContactFieldTypes.phoneTypes(ContactFieldTypes.phoneUpTo229(t.parameters.types).type, null)) })
        }
        card.addresses.forEach { a ->
            addAddress(Address().apply {
                streetAddress = a.streetAddress
                locality = a.locality
                region = a.region
                postalCode = a.postalCode
                country = a.country
                parameters.types.addAll(ContactFieldTypes.postalTypes(ContactFieldTypes.postalUpTo229(a.parameters.types).type, null))
            })
        }
        card.organization?.let { o ->
            organization = Organization().apply {
                o.values.firstOrNull()?.let { values.add(it) }
                if (o.values.size > 1) values.add(o.values.drop(1).joinToString(";"))
            }
        }
        card.titles.firstOrNull()?.let { addTitle(it.value) }
        card.roles.firstOrNull()?.let { addRole(it.value) }
        card.notes.forEach { addNote(it.value) }
        card.nickname?.values?.firstOrNull()?.let { nickname = Nickname().apply { values.add(it) } }
        card.urls.forEach { addUrl(it.value) }
    }

    private fun parse(text: String): VCard = Ezvcard.parse(text).first()

    /** What an upload of [vCard] sends, read back as Proton reads it. */
    private fun sent(vCard: VCard): VCard = parse(Ezvcard.write(vCard).version(VCardVersion.V4_0).prodId(false).go())

    /**
     * The merge every version up to 2.2.9 ran (ContactDecryptor.mergeVCards of 2.2.9), for cards that hold no property it
     * keeps one of twice and their display names in PREF order.
     */
    private fun mergeOf229(cards: List<String>): String {
        if (cards.size == 1 && cards.first().lines().count { it.substringBefore(":").substringBefore(";").substringAfter('.').uppercase() == "FN" } < 2) return cards.first()
        val all = mutableListOf<String>()
        var version = "4.0"
        for (card in cards) for (line in card.lines()) {
            if ((line.startsWith(" ") || line.startsWith("\t")) && all.isNotEmpty()) {
                all[all.lastIndex] = all.last() + line.substring(1)
                continue
            }
            val trimmed = line.trim()
            when {
                trimmed.equals("BEGIN:VCARD", ignoreCase = true) || trimmed.equals("END:VCARD", ignoreCase = true) -> {}
                trimmed.startsWith("VERSION:", ignoreCase = true) -> version = trimmed.substringAfter(":")
                trimmed.isNotEmpty() -> all.add(trimmed)
            }
        }
        return (listOf("BEGIN:VCARD", "VERSION:$version") + all + "END:VCARD").joinToString("\n", postfix = "\n")
    }

    @Test
    fun `the reading before 2_2_10 is 2_2_9's merge, each property's first line trimmed`() {
        val trimmed = ContactDecryptor.trimmedReading(listOf(signed, encrypted))
        assertEquals(mergeOf229(listOf(signed, encrypted)), trimmed)
        val old = parse(trimmed)
        assertEquals("Meet at thestation by the clock.", old.notes.single().value)
        assertEquals("Long Street Name of the Sample Town Written for a Fold12", old.addresses.single().streetAddress)
        assertEquals("Head of Sample", old.titles.single().value)
        assertEquals("Sam", old.nickname.values.single())
        // 2.2.10's own reading keeps every character.
        val now = parse(read(SIGNED to signed, ENCRYPTED to encrypted).vCard)
        assertEquals("Meet at the station by the clock.", now.notes.single().value)
        assertEquals("Head of Sample\u00A0", now.titles.single().value)
        // A card taken as it is, then as now: nothing to give back. Nor where no line ends in whitespace.
        val lone = card("FN:Sample Person\u00A0", "item1.EMAIL:sample@example.test")
        assertEquals(lone, ContactDecryptor.trimmedReading(listOf(lone)))
        assertEquals(mergeOf229(listOf(lone)), ContactDecryptor.trimmedReading(listOf(lone)))
        assertNull(read(SIGNED to lone).trimmedVCard())
        assertNull(read(SIGNED to card("FN:Sample Person", "item1.EMAIL:sample@example.test"), ENCRYPTED to card("NOTE:Short")).trimmedVCard())
        assertNotNull(read(SIGNED to signed, ENCRYPTED to encrypted).trimmedVCard())
        // Two display names in the one card went through the merge, and were trimmed with it.
        val twoNames = card("FN;PREF=1:Full\u00A0", "FN;PREF=2:Short")
        assertEquals(mergeOf229(listOf(twoNames)), ContactDecryptor.trimmedReading(listOf(twoNames)))
    }

    @Test
    fun `ez-vcard, which writes this app's uploads, folds a long note right after a space, which the old reading cut`() {
        // The review's probe: the fold falls after the space (ez-vcard moves a fold that falls on whitespace past it), so
        // the old reading's trim took the space at the end of the first line.
        val notes = (1..40).map { n -> (1..30).joinToString(" ") { w -> "word" + "x".repeat((n * w) % 7) } }
        var cut = 0
        for (note in notes) {
            val written = Ezvcard.write(VCard().apply { setFormattedName("Sample Person"); addNote(note) })
                .version(VCardVersion.V4_0).prodId(false).go()
            val firstLine = written.lines().first { it.startsWith("NOTE:") }
            val read = read(SIGNED to card("FN:Sample Person"), ENCRYPTED to written)
            assertEquals(note, parse(read.vCard).notes.single().value)
            if (!firstLine.endsWith(" ")) continue
            cut++
            assertEquals(note.replaceFirst(firstLine.removePrefix("NOTE:"), firstLine.removePrefix("NOTE:").trimEnd()), parse(read.trimmedVCard()!!).notes.single().value)
        }
        assertTrue("$cut of ${notes.size} notes folded after a space", cut > 0)
    }

    @Test
    fun `a phone edit gives back every text the reading before 2_2_10 cut, and the parts and types after it`() {
        val read = read(SIGNED to signed, ENCRYPTED to encrypted)
        val proton = parse(read.vCard)
        val trimmed = parse(read.trimmedVCard()!!)
        // The phone synced the contact before 2.2.10: it holds the cut texts. A note added on it is the only edit.
        val upload = phoneUpload(trimmed).apply { addNote("Fixture edit") }
        assertEquals(9, ProtonFieldForms.restoreTrimmed(upload, proton, trimmed))
        // Then the forms: the typeless address and number, and the postal address's parts the phone has no column for.
        assertEquals(3, ProtonFieldForms.keep(upload, proton, current = false))
        val up = sent(upload)
        assertEquals(proton.formattedName.value, up.formattedName.value)
        assertEquals("Family Name Long Enough for the Fold Which Comes Right After the Space in It", up.structuredName.family)
        assertEquals("Sample", up.structuredName.given)
        assertEquals(listOf("Meet at the station by the clock.", "Fixture edit"), up.notes.map { it.value })
        val address = up.addresses.single()
        assertEquals(listOf("Long Street Name of the Sample Town Written for a Fold 12"), address.streetAddresses)
        assertEquals(listOf("PO Box 7"), address.poBoxes)
        assertEquals(listOf("Building B"), address.extendedAddresses)
        assertEquals(listOf("home"), address.types.map { it.value })
        assertEquals("Head of Sample\u00A0", up.titles.single().value)
        assertEquals("Sampler ", up.roles.single().value)
        assertEquals(listOf("Sample Company", "Unit "), up.organization.values)
        assertEquals(listOf("Sam\u00A0"), up.nickname.values)
        assertEquals("https://example.test/page ", up.urls.single().value)
    }

    @Test
    fun `what the phone holds as Proton has it, changed on the phone, or read from a copy Proton changed since goes up as it is`() {
        val read = read(SIGNED to signed, ENCRYPTED to encrypted)
        val proton = parse(read.vCard)
        val trimmed = parse(read.trimmedVCard()!!)
        // Downloaded by 2.2.10: nothing to give back.
        val fresh = phoneUpload(proton)
        assertEquals(0, ProtonFieldForms.restoreTrimmed(fresh, proton, trimmed))
        assertEquals(proton.notes.single().value, fresh.notes.single().value)
        // Changed on the phone: the phone's.
        val edited = phoneUpload(trimmed).apply {
            notes.single().value = "Meet at the station at noon."
            titles.single().value = "Head of Samples"
        }
        assertEquals(7, ProtonFieldForms.restoreTrimmed(edited, proton, trimmed))
        assertEquals("Meet at the station at noon.", edited.notes.single().value)
        assertEquals("Head of Samples", edited.titles.single().value)
        // Proton's note changed since the phone took it: the phone's old note is no reading of Proton's, and goes up.
        val changed = read(SIGNED to signed, ENCRYPTED to encrypted.replace("NOTE:Meet at the \r\n station by the clock.", "NOTE:Meet at the \r\n library."))
        val phone = phoneUpload(trimmed)
        ProtonFieldForms.restoreTrimmed(phone, parse(changed.vCard), parse(changed.trimmedVCard()!!))
        assertEquals("Meet at thestation by the clock.", phone.notes.single().value)
    }

    @Test
    fun `of two notes the old reading made alike, the phone's stand for Proton's one to one, or for none`() {
        val read = read(SIGNED to card("FN:Sample Person"), ENCRYPTED to card("NOTE:Alike", "NOTE:Alike "))
        val proton = parse(read.vCard)
        val trimmed = parse(read.trimmedVCard()!!)
        assertEquals(listOf("Alike", "Alike"), trimmed.notes.map { it.value })
        // Both on the phone as the old reading wrote them: each goes up as Proton has it.
        val both = VCard().apply { setFormattedName("Sample Person"); addNote("Alike"); addNote("Alike") }
        assertEquals(1, ProtonFieldForms.restoreTrimmed(both, proton, trimmed))
        assertEquals(listOf("Alike", "Alike "), both.notes.map { it.value })
        // One deleted on the phone: which one is left cannot be told, so it goes up as the phone has it.
        val one = VCard().apply { setFormattedName("Sample Person"); addNote("Alike") }
        assertEquals(0, ProtonFieldForms.restoreTrimmed(one, proton, trimmed))
        assertEquals(listOf("Alike"), one.notes.map { it.value })
    }
}
