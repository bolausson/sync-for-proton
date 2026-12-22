package me.proton.sync.contacts

import com.github.mangstadt.vinnie.io.VObjectPropertyValues
import ezvcard.VCard
import ezvcard.VCardDataType
import ezvcard.VCardVersion
import ezvcard.io.ParseContext
import ezvcard.io.scribe.StructuredNameScribe
import ezvcard.io.text.WriteContext
import ezvcard.parameter.VCardParameters
import ezvcard.property.StructuredName

/**
 * A name with several last or first names, `N:Doe,Jr.;John;;;` with a plain comma as some programs export it (2.2.11, B-125).
 * vCard allows that; ez-vcard keeps the first of each part only, so the phone showed "Doe", and any edit there deleted the
 * rest on Proton. Read through [scribe] (VCardText.read) such a part is its values with a comma and a space between them, and the
 * name goes back as Proton has it while the phone left it alone (ProtonFieldForms.keep). Pure.
 */
internal object ListedName {

    /** The parameter that holds Proton's text of such a name, in memory only: [scribe] takes it off as it writes. */
    private const val TEXT = "X-SFP-N-TEXT"

    val scribe: StructuredNameScribe = object : StructuredNameScribe() {
        override fun _parseText(value: String, dataType: VCardDataType?, parameters: VCardParameters, context: ParseContext): StructuredName {
            val name = super._parseText(value, dataType, parameters, context)
            parameters.removeAll(TEXT)
            val (family, given) = partsOf(value)
            if (context.version == VCardVersion.V2_1 || family.size < 2 && given.size < 2) return name
            name.family = family.joinToString(", ").takeIf { it.isNotEmpty() }
            name.given = given.joinToString(", ").takeIf { it.isNotEmpty() }
            parameters.put(TEXT, value)
            return name
        }

        override fun _writeText(property: StructuredName, context: WriteContext): String =
            property.getParameter(TEXT) ?: super._writeText(property, context)

        override fun _prepareParameters(property: StructuredName, copy: VCardParameters, version: VCardVersion, vcard: VCard) {
            super._prepareParameters(property, copy, version, vcard)
            copy.removeAll(TEXT)
        }
    }

    /** The last and first name a version before 2.2.11 read of [name], which phones still show; null where it read all of it. */
    fun cutOf(name: StructuredName): Pair<String, String>? =
        name.getParameter(TEXT)?.let(::partsOf)?.let { (family, given) -> family.firstOrNull().orEmpty() to given.firstOrNull().orEmpty() }

    /** The values of the last and of the first name in [value], blank ones aside. */
    private fun partsOf(value: String): Pair<List<String>, List<String>> {
        val parts = VObjectPropertyValues.parseStructured(value)
        fun part(i: Int) = parts.getOrNull(i).orEmpty().map { it.trim() }.filter { it.isNotEmpty() }
        return part(0) to part(1)
    }
}
