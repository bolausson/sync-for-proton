package me.proton.sync.contacts

import me.proton.sync.crypto.VCardLines
import ezvcard.Ezvcard
import ezvcard.VCard
import ezvcard.VCardDataType
import ezvcard.io.ParseContext
import ezvcard.io.scribe.CategoriesScribe
import ezvcard.io.scribe.EmailScribe
import ezvcard.io.scribe.GenderScribe
import ezvcard.io.scribe.NicknameScribe
import ezvcard.io.scribe.RelatedScribe
import ezvcard.io.scribe.StringPropertyScribe
import ezvcard.io.scribe.TelephoneScribe
import ezvcard.io.scribe.VCardPropertyScribe
import ezvcard.io.text.WriteContext
import ezvcard.parameter.VCardParameters
import ezvcard.property.Categories
import ezvcard.property.Email
import ezvcard.property.FormattedName
import ezvcard.property.Gender
import ezvcard.property.Nickname
import ezvcard.property.Note
import ezvcard.property.Related
import ezvcard.property.Role
import ezvcard.property.Telephone
import ezvcard.property.TextProperty
import ezvcard.property.Title
import ezvcard.property.Url
import ezvcard.property.VCardProperty

/**
 * A contact as vCard text: Proton's copy as every reader of the app reads it ([read]), and a contact as every writer of the
 * app writes one ([of]): an upload, the name repair, a backup (2.2.10, the eighth review of 2.2.10, R8C-REV-2). A double
 * quote, a line break or a caret in a parameter is written the way RFC 6868 gives them (^', ^n, ^^), which ez-vcard and web's
 * ICAL.js read back. Without that ez-vcard refuses to write a card with one of the first two, and a parameter can hold what a
 * user typed: the label of a number, a relation or a date (Best "friend"). Such an upload never went up, and such a contact
 * was left out of a backup; and as ez-vcard reads the escapes always, a card that came with one could not be written again.
 *
 * And as web reads it (2.2.10, the review of rounds 8 and 10): Proton web reads a contact with ICAL.js 1.5, which does not
 * read all that ez-vcard writes, though both are valid vCard:
 *  - a text with the escapes web takes off again ([escaped], WIRE-1), where a phone edit that never touched the field put
 *    backslashes into it in web;
 *  - several TYPE values one of which holds ':' or ';' as web writes them, in one pair of quotes (TYPE="WORK,Direct: desk"), before
 *    any other parameter ([typesAsWeb], WIRE-2): of TYPE=WORK,"Direct: desk" web takes the ':' for the start of the value, and
 *    showed another number, address or email address, which its next save stored;
 *  - no `pref` among the TYPE values of a field with a PREF, which ez-vcard makes PREF=1 (WIRE-3): web keeps that word from an
 *    import (TYPE="INTERNET,HOME,pref"), and the third address went up as a first one, so web listed them in another order.
 */
internal object VCardText {

    /**
     * Proton's copy of a contact, [text] being its cards as the merge gives them (ContactDecryptor), null when it holds none. The
     * one reading for the download, an edit's upload, the one-time look, the filter's dry run, the name repair and a backup
     * (2.2.10): an address Proton web keeps as one list has its parts for each of them ([WebAddress]).
     */
    fun read(text: String): VCard? = Ezvcard.parse(groupedAsWeb(text.replace(ESCAPED_BASE64, "base64,")))
        .register(WebAddress.scribe).register(GenderAsWritten).register(ListedName.scribe).first()

    /**
     * [text] with what ez-vcard cannot tell of a property with a group (2.2.11, B-125): web writes a backslash in the text of one as
     * it is (`ITEM3.NOTE:C:\temp`), and ez-vcard takes it for an escape and drops it, so the phone's next edit deleted it on Proton.
     * Doubled, but where it begins an escape every version of this app wrote there (\\ \, \; \n), or a file it was imported from:
     * Google writes `item1.URL:http\://...`, and web keeps it so. An address is marked as one of a
     * group, for [WebAddress].
     */
    private fun groupedAsWeb(text: String): String {
        val lines = VCardLines.read(text)
        fun nameOf(line: VCardLines.Line) = if (line.kind == VCardLines.Kind.PROPERTY && '.' in line.name) line.name.substringAfter('.').uppercase() else ""
        if (lines.none { line -> nameOf(line).let { it == "ADR" || it in GROUPED_TEXTS && line.raw.any { raw -> '\\' in raw } } }) return text
        return lines.joinToString("\r\n", postfix = "\r\n") { line ->
            val name = nameOf(line)
            if (name == "ADR") return@joinToString line.name + WebAddress.GROUPED + line.unfolded.substring(line.name.length)
            val value = if (name in GROUPED_TEXTS) valueAt(line.unfolded) else null
            if (value == null) line.raw.joinToString("\r\n")
            else line.unfolded.substring(0, value) + LONE_BACKSLASH.replace(line.unfolded.substring(value)) { found ->
                if (found.value.last() in "\\,;:nN" && found.value.length == 2) found.value else "\\" + found.value
            }
        }
    }

    /** Where the value of the unfolded [line] starts: after its first ':' outside quotes. */
    private fun valueAt(line: String): Int? {
        var quoted = false
        line.forEachIndexed { i, c -> if (c == '"') quoted = !quoted else if (c == ':' && !quoted) return i + 1 }
        return null
    }

    /** The properties whose text [escaped] writes for one with a group. */
    private val GROUPED_TEXTS = setOf("FN", "NOTE", "TITLE", "ROLE", "URL", "EMAIL", "TEL", "RELATED")

    /** A backslash with the character after it, if any. */
    private val LONE_BACKSLASH = Regex("\\\\.?", RegexOption.DOT_MATCHES_ALL)

    /**
     * GENDER as it stands: Proton web's field is free text, and ez-vcard reads its first part in capitals, so any edit on the
     * phone, the name repair and a backup made "FEMALE" of "Female" (B-125, 2.2.11).
     */
    private object GenderAsWritten : GenderScribe() {
        /** The value as it stands in the card, escapes and all, back as it came. */
        override fun _parseText(value: String, dataType: VCardDataType?, parameters: VCardParameters, context: ParseContext) = Gender(value)

        override fun _writeText(property: Gender, context: WriteContext): String =
            property.gender.orEmpty() + (property.text?.let { ";$it" } ?: "")
    }

    /** ez-vcard escapes the comma in a data URI as it writes one, and reads the image only without that. */
    private const val ESCAPED_BASE64 = "base64\\,"

    fun of(card: VCard): String = of(listOf(card))

    fun of(cards: Collection<VCard>): String =
        // Not strict: CLASS, MAILER and SORT-STRING, which an import from a vCard 3 file left on Proton, are none of vCard 4's
        // properties, and ez-vcard left them out, so the phone's next edit deleted them (2.2.11, B-125).
        scribes.fold(Ezvcard.write(cards.map(::asWeb)).caretEncoding(true).versionStrict(false)) { writer, scribe -> writer.register(scribe) }.go()

    /** The properties whose value is one text or a list of texts, each written with [escaped], and an address web keeps as a list. */
    private val scribes: List<VCardPropertyScribe<out VCardProperty>> = listOf(
        Text(FormattedName::class.java, "FN"), Text(Note::class.java, "NOTE"), Text(Title::class.java, "TITLE"),
        Text(Role::class.java, "ROLE"), Text(Url::class.java, "URL"),
        object : EmailScribe() {
            // Its group comes with the split into cards (ContactDecryptor.addItemGroups), so every address has one.
            override fun _writeText(property: Email, context: WriteContext) = escaped(property.value, grouped = true)
        },
        object : TelephoneScribe() {
            override fun _writeText(property: Telephone, context: WriteContext): String =
                if (property.text == null) super._writeText(property, context) else escaped(property.text, property.group != null)
        },
        object : RelatedScribe() {
            // One Proton web wrote has no VALUE, which ez-vcard reads as a link and writes back without the escapes.
            override fun _writeText(property: Related, context: WriteContext) = escaped(property.text ?: property.uri, property.group != null)
        },
        // A comma separates the values of these, so one inside a value is always escaped.
        object : NicknameScribe() {
            override fun _writeText(property: Nickname, context: WriteContext) = property.values.joinToString(",") { escaped(it, grouped = false) }
        },
        object : CategoriesScribe() {
            override fun _writeText(property: Categories, context: WriteContext) = property.values.joinToString(",") { escaped(it, grouped = false) }
        },
        WebAddress.scribe,
        GenderAsWritten,
        ListedName.scribe,
        // None of vCard 4's: web takes their text as it stands, so nothing in it is escaped.
        Text(ezvcard.property.Classification::class.java, "CLASS", plain = true), Text(ezvcard.property.Mailer::class.java, "MAILER", plain = true),
        Text(ezvcard.property.SortString::class.java, "SORT-STRING", plain = true),
    )

    /** The property [name] of one text. It only writes: [VCardText] registers it with a writer. */
    private class Text<T : TextProperty>(type: Class<T>, name: String, private val plain: Boolean = false) : StringPropertyScribe<T>(type, name) {
        override fun _writeText(property: T, context: WriteContext) = escaped(property.value, plain || property.group != null)

        override fun _parseValue(value: String): T = throw UnsupportedOperationException("$propertyName is read by ez-vcard's own scribe")
    }

    /**
     * [text] as the value of a property whose text web shows as it is meant. Web's ICAL.js takes "\\" and "\," back to a
     * backslash and a comma, but only in a property it knows by its name; one with a group ([grouped], `ITEM3.TEL`) it does
     * not know, and shows its value as it stands. So there a comma stays a comma, as web writes it itself: with the group,
     * which an upload keeps since 2.2.10 (ProtonFieldForms.keep), a number with a pause was shown and dialled as
     * `+12025550100\,\,123#`. A semicolon is never escaped, as web leaves "\;" as it is. ez-vcard, and so every version of this
     * app, reads all of these the same with and without the backslash. The writer makes "\n" of a line break. With the group a
     * backslash is written as web does too, as it is, but where [groupedAsWeb] would read it as the start of an escape (2.2.11).
     */
    private fun escaped(text: String?, grouped: Boolean): String =
        if (grouped) text.orEmpty().replace(BEFORE_ESCAPED, "\\\\\\\\") else text.orEmpty().replace("\\", "\\\\").replace(",", "\\,")

    private val BEFORE_ESCAPED = Regex("\\\\(?=[\\\\,;:nN\r\n]|\\z)")

    /** [card] with the TYPE values web reads ([typesAsWeb]), itself where it has none to change; never changed itself. */
    private fun asWeb(card: VCard): VCard {
        if (card.properties.none { typesAsWeb(it.parameters) != null }) return card
        return VCard(card.version).apply {
            for (property in card.properties) {
                val types = typesAsWeb(property.parameters)
                addProperty(if (types == null) property else property.copy().also { put(it.parameters, types) })
            }
        }
    }

    /**
     * The TYPE values [parameters] are written with, null for those they have: without `pref` beside a PREF, and as one value,
     * the list joined by commas, where one of several holds a ':' or a ';'. ez-vcard splits that one again as it reads it.
     */
    private fun typesAsWeb(parameters: VCardParameters): List<String>? {
        val types = parameters.get(VCardParameters.TYPE)
        val kept = if (parameters.first(VCardParameters.PREF) == null) types else types.filterNot { it.equals("pref", ignoreCase = true) }
        val written = if (kept.size > 1 && kept.any { ':' in it || ';' in it }) listOf(kept.joinToString(",")) else kept
        return written.takeIf { it != types }
    }

    /** Makes [types] the TYPE of [parameters], as the first of them: web misreads the value after a list of types that comes last. */
    private fun put(parameters: VCardParameters, types: List<String>) {
        val others = parameters.map { (name, values) -> name to values.toList() }.filter { (name, _) -> name != VCardParameters.TYPE }
        parameters.clear()
        parameters.putAll(VCardParameters.TYPE, types)
        for ((name, values) in others) parameters.putAll(name, values)
    }
}
