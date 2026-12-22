package me.proton.sync.contacts

import ezvcard.VCard
import ezvcard.VCardDataType
import ezvcard.VCardVersion
import ezvcard.io.ParseContext
import ezvcard.io.scribe.AddressScribe
import ezvcard.io.text.WriteContext
import ezvcard.parameter.VCardParameters
import ezvcard.property.Address

/**
 * A postal address with a group, as Proton web stores one (2.2.10): every address of an iCloud file, a Google one with a
 * label, and since 2.2.10 each address an upload gives its group back. Web's ICAL.js knows no name with a group (VCardText),
 * so web writes the seven parts as one list with a comma between them and none escaped, `ITEM1.ADR:,,Street
 * 1,City,Region,1234,Land` where vCard has `;;Street 1;City;Region;1234;Land`, and shows that text. ez-vcard reads all of it
 * as post office boxes, the first of them empty: through 2.2.9 the phone got an address row with a type and nothing in it,
 * and any phone edit put an empty address over Proton's.
 *
 * Read through [scribe] (VCardText.read) such an address has its parts, as any other, for the download, the filter, the
 * backup and the upload alike, and keeps the text Proton has ([isList]). An upload writes that text for an address the phone
 * left alone, as any field goes up as Proton has it (ProtonFieldForms.keepAddress, which takes it off a changed one: that
 * goes up in vCard's own form). Pure.
 */
internal object WebAddress {

    /** The parameter that holds Proton's text of such an address, in memory only: [scribe] takes it off as it writes. */
    private const val TEXT = "X-SFP-ADR-TEXT"

    /** The parts of an address: post office box, extended address, street, city, region, postal code, country. */
    private const val PARTS = 7
    private const val STREET = 2
    private const val POSTAL_CODE = 5

    /** What VCardText.read puts after the name of an address with a group, which [scribe] cannot see otherwise and takes off again. */
    const val GROUPED = ";X-SFP-ADR-GROUPED=1"

    /** Whether Proton keeps [address] as such a list. */
    fun isList(address: Address): Boolean = address.getParameter(TEXT) != null

    /** Whether a version before 2.2.11 can have read [address] otherwise: only such a list with a ';' in one of its parts. */
    fun readOtherwiseBefore(address: Address): Boolean = ';' in address.getParameter(TEXT).orEmpty()

    /** [address], changed on the phone, no longer goes up as Proton's text. */
    fun changed(address: Address) {
        address.parameters.removeAll(TEXT)
    }

    /**
     * [address] as the versions up to 2.2.9 read it and wrote it to the phone: such a list by ez-vcard alone, with nothing in its
     * street, city and the rest, but where the list has two semicolons or more in it: they took the piece after the second for
     * the street, one after the third for the city. Any other address is itself.
     */
    fun upTo229(address: Address): Address = address.getParameter(TEXT)?.let { text ->
        AddressScribe().parseText(text, null, VCardParameters(), ParseContext().apply { version = VCardVersion.V4_0 })
    } ?: address

    /** [card]'s addresses in vCard's own form, each part in its place, for a program that is not Proton's: a backup. */
    fun inVCardsForm(card: VCard): VCard = card.apply { addresses.forEach(::changed) }

    /** ez-vcard's reader and writer of ADR for such addresses; every other one is ez-vcard's own to read and to write. */
    val scribe: AddressScribe = object : AddressScribe() {
        override fun _parseText(value: String, dataType: VCardDataType?, parameters: VCardParameters, context: ParseContext): Address {
            val address = super._parseText(value, dataType, parameters, context)
            // One of that name on Proton is nothing this app put there.
            parameters.removeAll(TEXT)
            val grouped = parameters.removeAll(GROUPED.drop(1).substringBefore('=')).isNotEmpty()
            val parts = partsOf(address, grouped) ?: return address
            put(address, parts)
            parameters.put(TEXT, value)
            return address
        }

        override fun _writeText(property: Address, context: WriteContext): String =
            property.getParameter(TEXT) ?: super._writeText(property, context)

        override fun _prepareParameters(property: Address, copy: VCardParameters, version: VCardVersion, vcard: VCard) {
            super._prepareParameters(property, copy, version, vcard)
            copy.removeAll(TEXT)
        }
    }

    /**
     * The [PARTS] of [address], as ez-vcard read it, where it is such a list: seven values or more, the first ones (the box,
     * the extended address and the street) in one part. A ';' inside a value, which web does not escape either, ends a part
     * for ez-vcard, so the parts are put together again first. Null for any other address, and for an empty one.
     */
    private fun partsOf(address: Address, grouped: Boolean): List<String>? {
        val read = with(address) { listOf(poBoxes, extendedAddresses, streetAddresses, localities, regions, postalCodes, countries) }
            .map { it.toList() }.dropLastWhile { it.isEmpty() }
        // With a group (2.2.11, B-125) a ';' in the box or the building too, where the list has fewer of them than vCard's own form.
        if (read.isEmpty() || read.first().size <= STREET && !(grouped && read.size < PARTS - 1 && read.first().isNotEmpty())) return null
        val values = read.reduce { all, part -> all.dropLast(1) + "${all.last()};${part.firstOrNull().orEmpty()}" + part.drop(1) }
        if (values.size < PARTS || values.all { it.isBlank() }) return null
        return whole(values)?.takeIf { inPlace(values) } ?: whole(joined(values)) ?: asStreet(values)
    }

    /**
     * Whether each of [values] is a part, one that starts with a space too, as the rest of a part does ([joined]): where they are
     * as many as the parts, or a postal code, which has a digit, is in its place. The number of a longer list does not tell: a
     * later save of the contact in web makes a comma of a ';' inside a part too, and adds one empty value less for it.
     */
    private fun inPlace(values: List<String>): Boolean = values.size == PARTS || values[POSTAL_CODE].any { it.isDigit() }

    /** [values] as the parts, null where they are fewer, or more: each later save of the contact in web adds six empty ones at the end. */
    private fun whole(values: List<String>): List<String>? =
        values.take(PARTS).takeIf { values.size >= PARTS && values.size % (PARTS - 1) == 1 && values.drop(PARTS).all { it.isEmpty() } }

    /**
     * [values] with a comma inside a part put back: what is typed after one starts with a space ("Main St 1, Rear"), what web
     * writes after its own does not.
     */
    private fun joined(values: List<String>): List<String> = values.fold(mutableListOf()) { parts, value ->
        parts.apply { if (isNotEmpty() && value.startsWith(" ")) this[lastIndex] = "${last()},$value" else add(value) }
    }

    /** With a comma that cannot be told from web's own all of [values] shows, as the street, and no part in another's place. */
    private fun asStreet(values: List<String>): List<String> = List(PARTS) { part ->
        if (part == STREET) values.filter { it.isNotBlank() }.joinToString(", ") { it.trim() } else ""
    }

    /** Makes [parts] the parts of [address], an empty one none. */
    private fun put(address: Address, parts: List<String>) {
        fun part(i: Int) = parts[i].takeIf { it.isNotBlank() }
        address.poBox = part(0)
        address.extendedAddress = part(1)
        address.streetAddress = part(STREET)
        address.locality = part(3)
        address.region = part(4)
        address.postalCode = part(POSTAL_CODE)
        address.country = part(6)
    }
}
