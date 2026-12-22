package me.proton.sync.crypto

import ezvcard.Ezvcard
import ezvcard.VCard
import me.proton.sync.api.models.ContactCard
import me.proton.sync.crypto.ContactCardSignature.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * One reading of a card's lines for the key fields and the merge (VCardLines, 2.2.10, the second B-120 review, finding
 * B120-KEYFIELD-LINES). The check of which cards hold pinned keys or encryption settings (ContactCardSignature.hasKeyFields),
 * their removal from a card that failed (withoutKeyFields) and the merge (ContactDecryptor.mergeVCards) each read a card's
 * lines their own way, so a server could slip a KEY or an X-PM-* setting past the check, and a phone edit then signed it.
 * Here every card a server could write that ez-vcard, which reads the text the upload is built on, finds such a field in is
 * one the check finds it in too, and the text an upload is built on holds none of a card that failed. Made-up values only.
 */
class VCardLinesTest {

    private companion object {
        const val CR = "\r"
        const val LF = "\n"
        const val CRLF = CR + LF
        const val KEY = "item1.KEY:data:application/pgp-keys;base64,QUJD"
        const val SIGNED = ContactCard.TYPE_SIGNED
        const val ENCRYPTED = ContactCard.TYPE_ENCRYPTED_AND_SIGNED
    }

    /** The key fields ez-vcard finds in [text]: its KEY properties and its X-PM-* settings among them, by name. */
    private fun keyFieldsOf(text: String): List<String> {
        val card: VCard = Ezvcard.parse(text.replace("base64\\,", "base64,")).first() ?: return emptyList()
        return card.keys.map { "KEY" } +
            card.extendedProperties.map { it.propertyName.uppercase() }.filter { it in ContactCardSignature.KEY_FIELDS }
    }

    /** A verified encrypted card, as an upload's: its lines hold no key field. */
    private val encrypted = "BEGIN:VCARD${CRLF}VERSION:4.0${CRLF}TEL;TYPE=cell:+12025550100${CRLF}NOTE:A note${CRLF}END:VCARD"

    /** Cards a server could write: each holds a key field ez-vcard finds, in a way one of the three readings missed. */
    private val hostile = mapOf(
        // Case a: key lines after lone CRs (the removal split at LF only and kept them, the check and ez-vcard did not).
        "lone CR" to "BEGIN:VCARD${CR}VERSION:4.0${CR}FN:Sample Person${CR}item1.EMAIL:alice@example.test${CR}" +
            "item1.X-PM-ENCRYPT:true${CR}$KEY${CR}END:VCARD",
        // A name split by a fold: ez-vcard reads the name unfolded, the check read the first line only.
        "split name" to "BEGIN:VCARD${CRLF}VERSION:4.0${CRLF}FN:Sample Person${CRLF}item1.K${CRLF} EY:data:application/pgp-keys;base64,QUJD${CRLF}END:VCARD",
        // A fold of a line that is no property: ez-vcard joins it and finds a KEY (group "garbageitem1").
        "fold of a line with no colon" to "BEGIN:VCARD${CRLF}VERSION:4.0${CRLF}FN:Sample Person${CRLF}garbage${CRLF} $KEY${CRLF}END:VCARD",
        // The same with a space at that line's end (group "garbage item1").
        "fold after a trailing space" to "BEGIN:VCARD${CRLF}VERSION:4.0${CRLF}FN:Sample Person${CRLF}garbage ${CRLF} $KEY${CRLF}END:VCARD",
        // A line of an ideographic space only, then a fold: ez-vcard finds a KEY of group "\u3000item1".
        "fold of a whitespace line" to "BEGIN:VCARD${CRLF}VERSION:4.0${CRLF}FN:Sample Person${CRLF}\u3000${CRLF} $KEY${CRLF}END:VCARD",
        // Led by a character that is no fold for vCard: a property for both.
        "no-break space before the name" to "BEGIN:VCARD${CRLF}VERSION:4.0${CRLF}FN:Sample Person${CRLF}\u00A0$KEY${CRLF}END:VCARD",
        "lower case setting" to "BEGIN:VCARD${CRLF}VERSION:4.0${CRLF}FN:Sample Person${CRLF}item1.x-pm-encrypt:true${CRLF}END:VCARD",
    )

    @Test
    fun `every key field ez-vcard finds in a card is one the check finds, and the removal leaves none`() {
        for ((case, text) in hostile) {
            assertTrue("$case: ez-vcard finds none, so the case tests nothing", keyFieldsOf(text).isNotEmpty())
            assertTrue("$case: the check misses what ez-vcard finds", ContactCardSignature.hasKeyFields(text))
            val without = ContactCardSignature.withoutKeyFields(text)
            assertEquals("$case: left in by the removal", emptyList<String>(), keyFieldsOf(without))
            assertFalse("$case: the check still finds one", ContactCardSignature.hasKeyFields(without))
            // Nothing else of the card goes with them.
            assertTrue(case, Ezvcard.parse(without).first().formattedName.value.startsWith("Sample Person"))
        }
    }

    @Test
    fun `a signed card that failed and holds them gives an upload none of them, alone or merged with others (case a)`() {
        for ((case, text) in hostile) {
            for (parts in listOf(listOf(SIGNED to text), listOf(SIGNED to text, ENCRYPTED to encrypted), listOf(ENCRYPTED to encrypted, SIGNED to text))) {
                val verdicts = parts.map { if (it.first == SIGNED) Verdict.NOT_VERIFIED else Verdict.VERIFIED }
                val read = ContactDecryptor.readOf(parts, verdicts)
                assertEquals(case, listOf(SIGNED to Verdict.NOT_VERIFIED), read.keyFieldCards)
                assertEquals(case, ContactCardSignature.KeyFieldsUse.LEAVE_OUT, ContactCardSignature.keyFieldsUse(read.keyFieldCards.map { it.second }, false))
                assertEquals("$case (${parts.size} cards): the upload's text holds a key field", emptyList<String>(), keyFieldsOf(read.vouchedVCard))
                // The rest of the edit stays: the name, and the verified card's number.
                assertTrue(case, Ezvcard.parse(read.vouchedVCard).first().formattedName.value.startsWith("Sample Person"))
                if (parts.size > 1) assertEquals(case, 1, Ezvcard.parse(read.vouchedVCard).first().telephoneNumbers.size)
            }
        }
    }

    @Test
    fun `a fold right after the first card's VERSION is no property for the check, the merge or ez-vcard (case b)`() {
        // The first review's case b: a fold before the first card's first property was a continuation for the check and
        // the removal, and a property of its own for the merge, so the check said no card held a key field (CARRY) and the
        // merge took the KEY. Now it is dropped everywhere, as ez-vcard drops it (it joins it to VERSION).
        val signed = "BEGIN:VCARD${CRLF}VERSION:4.0${CRLF} $KEY${CRLF}FN:Sample Person${CRLF}item1.EMAIL:alice@example.test${CRLF}END:VCARD"
        assertFalse(ContactCardSignature.hasKeyFields(signed))
        for (parts in listOf(listOf(SIGNED to signed), listOf(SIGNED to signed, ENCRYPTED to encrypted))) {
            val read = ContactDecryptor.readOf(parts, parts.map { if (it.first == SIGNED) Verdict.NOT_VERIFIED else Verdict.VERIFIED })
            assertEquals(emptyList<Pair<Int, Verdict>>(), read.keyFieldCards)
            assertEquals(ContactCardSignature.KeyFieldsUse.CARRY, ContactCardSignature.keyFieldsUse(read.keyFieldCards.map { it.second }, false))
            // CARRY: the upload is built on the merged text itself, which holds no KEY.
            assertEquals("${parts.size} cards", emptyList<String>(), keyFieldsOf(read.vCard))
            assertEquals(1, Ezvcard.parse(read.vCard).first().emails.size)
        }
        // The same after BEGIN, or before any line, or after END.
        for (text in listOf(
            "BEGIN:VCARD${CRLF} $KEY${CRLF}VERSION:4.0${CRLF}FN:Sample Person${CRLF}END:VCARD",
            " $KEY${CRLF}BEGIN:VCARD${CRLF}VERSION:4.0${CRLF}FN:Sample Person${CRLF}END:VCARD",
            "BEGIN:VCARD${CRLF}VERSION:4.0${CRLF}FN:Sample Person${CRLF}END:VCARD${CRLF} $KEY",
        )) {
            assertFalse(text, ContactCardSignature.hasKeyFields(text))
            assertEquals(text, emptyList<String>(), keyFieldsOf(ContactDecryptor.mergeVCards(listOf(text, encrypted))))
        }
    }

    @Test
    fun `a fold joins a property of its own card only, never the last property of the card before`() {
        // The merge used to join a fold at the head of a card to whatever property it took last, a verified card's pin say.
        val first = "BEGIN:VCARD${CRLF}VERSION:4.0${CRLF}FN:Sample Person${CRLF}item1.EMAIL:alice@example.test${CRLF}END:VCARD"
        val second = "BEGIN:VCARD${CRLF} ;TYPE=work${CRLF}VERSION:4.0${CRLF}NOTE:A note${CRLF}END:VCARD"
        val merged = Ezvcard.parse(ContactDecryptor.mergeVCards(listOf(first, second))).first()
        assertEquals("alice@example.test", merged.emails.single().value)
        assertEquals(emptyList<Any>(), merged.emails.single().types)
        assertEquals("A note", merged.notes.single().value)
    }

    /** Proton's signed card as every contact has one: its name, its UID and an address with its group. */
    private val signedWithUid =
        "BEGIN:VCARD${CRLF}VERSION:4.0${CRLF}FN:Sample Person${CRLF}UID:proton-web-1234${CRLF}item1.EMAIL;PREF=1:alice@example.test${CRLF}END:VCARD"

    /**
     * The stray UID's drop as it read a card until the third B-120 review: line by line, an empty line ending the UID, so
     * a fold after it stayed (ContactDecryptor.dropUid then).
     */
    private fun uidDroppedLineByLine(text: String): String {
        var dropping = false
        return text.lines().filter { line ->
            if (!line.startsWith(" ") && !line.startsWith("\t")) dropping = line.substringBefore(":").trim().equals("UID", ignoreCase = true)
            !dropping
        }.joinToString(CRLF)
    }

    /**
     * Cards a server could write next to the signed card (a type 1 card needs only the account's public key, and a type 3
     * card whose signature fails reads the same): a UID followed by an empty line and a fold that completes the name of
     * the line before the UID, a pinned key's and an encryption setting's.
     */
    private val strayUidShapes = mapOf(
        "a pinned key" to "BEGIN:VCARD${CRLF}VERSION:4.0${CRLF}item1.KE${CRLF}UID:x${CRLF}${CRLF} Y;PREF=1:data:application/pgp-keys;base64,QUJD${CRLF}" +
            "TEL:+12025550100${CRLF}END:VCARD",
        "an encryption setting" to "BEGIN:VCARD${CRLF}VERSION:4.0${CRLF}item1.X-PM-ENC${CRLF}UID:x${CRLF}${CRLF} RYPT:false${CRLF}" +
            "TEL:+12025550100${CRLF}END:VCARD",
    )

    @Test
    fun `a stray UID takes its fold with it, so no key field reaches an upload the check did not see (CON-UID-FOLD-KEY)`() {
        for ((case, hostile) in strayUidShapes) {
            // The shape tests something: with the UID's line dropped alone, as before, the merge took a key field.
            assertTrue(case, keyFieldsOf(ContactDecryptor.mergeVCards(listOf(signedWithUid, uidDroppedLineByLine(hostile)))).isNotEmpty())
            for ((type, verdict) in listOf(ContactCard.TYPE_ENCRYPTED to null, ENCRYPTED to Verdict.NOT_VERIFIED)) {
                val read = ContactDecryptor.readOf(listOf(SIGNED to signedWithUid, type to hostile), listOf(Verdict.VERIFIED, verdict))
                // Whatever the check found, the text the upload is built on holds no key field it did not see.
                val use = ContactCardSignature.keyFieldsUse(read.keyFieldCards.map { it.second }, false)
                val upload = if (use == ContactCardSignature.KeyFieldsUse.CARRY) read.vCard else read.vouchedVCard
                assertEquals("$case, type $type", emptyList<String>(), keyFieldsOf(upload))
                // The fold goes with the UID, as ez-vcard reads the card alone: no card holds a key field, none is merged,
                // and the rest stays (the signed card's UID, the number).
                assertEquals("$case, type $type", emptyList<String>(), keyFieldsOf(hostile))
                assertEquals("$case, type $type", emptyList<Pair<Int, Verdict>>(), read.keyFieldCards)
                assertEquals("$case, type $type", emptyList<String>(), keyFieldsOf(read.vCard))
                val merged = Ezvcard.parse(read.vCard).first()
                assertEquals(case, "proton-web-1234", merged.uid.value)
                assertEquals(case, 1, merged.telephoneNumbers.size)
                assertEquals(case, "alice@example.test", merged.emails.single().value)
            }
        }
    }

    @Test
    fun `a key field in a card whose stray UID is dropped is one the check finds, and a card that failed gives none (CON-UID-FOLD-KEY)`() {
        // A UID with a fold after an empty line, then a key field of its own: the check reads the card the merge reads.
        val hostile = "BEGIN:VCARD${CRLF}VERSION:4.0${CRLF}UID:x${CRLF}${CRLF} -continued${CRLF}$KEY${CRLF}item1.X-PM-ENCRYPT:false${CRLF}END:VCARD"
        for ((type, verdict) in listOf(ContactCard.TYPE_ENCRYPTED to null, ENCRYPTED to Verdict.NOT_VERIFIED)) {
            val read = ContactDecryptor.readOf(listOf(SIGNED to signedWithUid, type to hostile), listOf(Verdict.VERIFIED, verdict))
            assertEquals("type $type", listOf(type to (verdict ?: Verdict.UNSIGNED)), read.keyFieldCards)
            assertEquals(ContactCardSignature.KeyFieldsUse.LEAVE_OUT, ContactCardSignature.keyFieldsUse(read.keyFieldCards.map { it.second }, false))
            assertEquals("type $type", emptyList<String>(), keyFieldsOf(read.vouchedVCard))
            assertEquals("type $type", listOf("KEY", "X-PM-ENCRYPT"), keyFieldsOf(read.vCard))
            assertEquals("proton-web-1234", Ezvcard.parse(read.vouchedVCard).first().uid.value)
        }
    }

    @Test
    fun `the check, the removal and both merges read the same texts, the stray UIDs dropped first (CON-UID-FOLD-KEY)`() {
        val source = File("src/main/java/me/proton/sync/crypto/ContactDecryptor.kt").readText().replace("\r\n", "\n")
        val readOf = source.substringAfter("internal fun readOf(").substringBefore("\n        }\n")
            .lines().filterNot { it.trim().startsWith("//") }.joinToString(" ").replace(Regex("\\s+"), " ")
        assertTrue(readOf, readOf.contains("val texts = withoutStrayUids(parts) val vCard = mergeVCards(texts)"))
        assertTrue(readOf, readOf.contains("ContactCardSignature.hasKeyFields(texts[it])"))
        assertTrue(readOf, readOf.contains("ContactCardSignature.withoutKeyFields(text)"))
        assertTrue(readOf, readOf.contains("return ReadCards(vCard, keyFieldCards, mergeVCards(vouched), texts)"))
        assertTrue(readOf, readOf.contains("return ReadCards(vCard, keyFieldCards, vCard, texts)"))
        assertEquals(readOf, 1, Regex("withoutStrayUids\\(").findAll(readOf).count())
        assertFalse(readOf, readOf.contains("hasKeyFields(parts"))
        // The drop reads the lines as the check and the merge do.
        val drop = source.substringAfter("private fun dropUid(").substringBefore("\n\n")
        assertTrue(drop, drop.contains("VCardLines.read(vCard).filterNot { isUid(it) }.flatMap { it.raw }.joinToString(\"\\r\\n\")"))
    }

    @Test
    fun `a value is read as ez-vcard reads it, nothing trimmed (2_2_10)`() {
        // Found on a device: a name ending in a no-break space lost it in the merge (Kotlin's trim() takes it), and a value
        // folded right after a space lost that space. Each card's properties merged are ez-vcard's of that card alone.
        val signed = "BEGIN:VCARD${CRLF}VERSION:4.0${CRLF}FN:Sample Person\u00A0${CRLF}item1.EMAIL;PREF=1:alice@example.test${CRLF}END:VCARD"
        val encrypted = "BEGIN:VCARD${CRLF}VERSION:4.0${CRLF}NOTE:A note folded after a ${CRLF} space${CRLF}TITLE:Trailing  ${CRLF}" +
            "ROLE: leading${CRLF}END:VCARD"
        val merged = Ezvcard.parse(ContactDecryptor.mergeVCards(listOf(signed, encrypted))).first()
        val alone = Ezvcard.parse(encrypted).first()
        assertEquals("Sample Person\u00A0", merged.formattedName.value)
        assertEquals("A note folded after a space", merged.notes.single().value)
        assertEquals(alone.notes.single().value, merged.notes.single().value)
        assertEquals("Trailing  ", merged.titles.single().value)
        assertEquals(" leading", merged.roles.single().value)
        assertEquals(alone.roles.single().value, merged.roles.single().value)
        // A VERSION with a space at its end is still a version, and a line of whitespace only is no property.
        val spaced = "BEGIN:VCARD${CRLF}VERSION:4.0 ${CRLF}\u3000${CRLF}FN:Sample${CRLF}END:VCARD"
        val text = ContactDecryptor.mergeVCards(listOf(spaced, encrypted))
        assertTrue(text, text.lines().contains("VERSION:4.0"))
        assertFalse(text, text.lines().any { it.isNotEmpty() && it.isBlank() })
        assertEquals(ezvcard.VCardVersion.V4_0, Ezvcard.parse(text).first().version)
    }

    @Test
    fun `the reading itself`() {
        val lines = VCardLines.read(
            "BEGIN:VCARD${CRLF}VERSION:4.0${CRLF} dropped${CRLF}FN:Sample${CRLF} Person${CRLF}${CRLF}\tagain${CR}NOTE:a${LF}END:VCARD${CRLF} gone"
        )
        assertEquals(
            listOf(VCardLines.Kind.BEGIN, VCardLines.Kind.VERSION, VCardLines.Kind.PROPERTY, VCardLines.Kind.PROPERTY, VCardLines.Kind.END),
            lines.map { it.kind }
        )
        // A fold joins the property before it, the empty lines between them not counting; the merge's unfolding.
        assertEquals(listOf("FN:Sample", " Person", "\tagain"), lines[2].raw)
        assertEquals("FN:SamplePersonagain", lines[2].unfolded)
        // Nothing trimmed: a space before a fold, and a no-break space at a line's end, stay (2.2.10).
        assertEquals("NOTE:a b\u00A0", VCardLines.read("NOTE:a ${CRLF} b\u00A0").single().unfolded)
        assertEquals("FN", lines[2].name)
        assertEquals("NOTE", lines[3].name)
        // A name as it stands, untrimmed and grouped: isKeyField trims it and drops the group.
        assertEquals("garbage item1.KEY", VCardLines.read("garbage ${CRLF} $KEY").single().name)
        assertTrue(ContactCardSignature.isKeyField("garbage item1.KEY"))
        assertEquals(emptyList<VCardLines.Line>(), VCardLines.read(""))
        assertEquals(emptyList<VCardLines.Line>(), VCardLines.read(" a fold of nothing$CRLF$CRLF"))
    }
}
