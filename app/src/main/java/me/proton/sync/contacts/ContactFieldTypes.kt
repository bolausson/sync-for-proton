package me.proton.sync.contacts

import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.Relation
import android.provider.ContactsContract.CommonDataKinds.StructuredPostal
import me.proton.sync.SecretFields

/**
 * The type of a contact's email address, phone number, postal address or relation: Proton's TYPE values, as the vCard has
 * them (VCardParameters.getTypes: in their own case, which ez-vcard's typed values lose), as the phone's type column and
 * label ([email], [phone], [postal], [relation]; the download, ContactsMapper), and back ([emailTypes], [phoneTypes],
 * [postalTypes], [relationTypes]; the upload, ContactsSyncAdapter.buildVCardFromAndroid). One mapping for both ways, so
 * that every type a contacts app offers, and a label typed in one, comes back from Proton as it went up (2.2.10, the
 * eighth review of 2.2.10). Through 2.2.9 a custom label went up in lower case and came back as "Other" (a relation's as
 * "contact"), and a type vCard has no word for came back as another. Pure.
 *
 * What a download up to 2.2.9 made of the same TYPE values stays here too ([emailUpTo229] and the others): the rows such
 * a download wrote hold that type while the phone left them (ProtonFieldForms.keep, LegacyPhoneCopies). So does what an
 * upload up to 2.2.9 sent of a type ([emailTypesUpTo229] and the others), for what it left out ([UnsentDetails]).
 */
internal object ContactFieldTypes {

    /** What a phone row holds of a field's type: its type column, and the label of a custom one. */
    data class RowType(val type: Int, val label: String? = null) {
        /** Never the label (2.2.10, B-117): the user may have typed it. */
        override fun toString(): String = "RowType(type=$type, label=${SecretFields.shown(label)})"
    }

    /**
     * The words TYPE holds beside a type or for want of one, none of them a label: what a number or an address can carry
     * (vCard 4's voice, text and video, vCard 3's internet and msg), a preference, web's "Other", and what vCard 3 says of
     * a postal address without a type. Nor is a name of the x- kind ([PRIVATE_NAME]), which is some program's own.
     */
    private val NO_LABEL = setOf(
        "other", "pref", "internet", "x400", "voice", "text", "video", "msg", "dom", "intl", "postal", "parcel"
    )

    /** RFC 6350's x-name: "x-school", not "X-ray lab". */
    private val PRIVATE_NAME = Regex("x-[a-z0-9-]+", RegexOption.IGNORE_CASE)

    /**
     * The phone's number types vCard has no word for (car, isdn and textphone aside, which vCard 3 and 4 have), by the
     * name TYPE gives them. Through 2.2.9 a number of one went up without a type.
     */
    private val PHONE_NAMES = linkedMapOf(
        Phone.TYPE_CALLBACK to "callback",
        Phone.TYPE_CAR to "car",
        Phone.TYPE_COMPANY_MAIN to "company-main",
        Phone.TYPE_ISDN to "isdn",
        Phone.TYPE_RADIO to "radio",
        Phone.TYPE_TELEX to "telex",
        Phone.TYPE_TTY_TDD to "textphone",
        Phone.TYPE_ASSISTANT to "assistant",
        Phone.TYPE_MMS to "mms",
    )

    /**
     * The phone's relation types vCard has no word for, by the name TYPE gives them: read before any other type, since each
     * goes up beside the nearest word vCard has ([relationTypes]).
     */
    private val RELATION_NAMES = linkedMapOf(
        Relation.TYPE_FATHER to "father",
        Relation.TYPE_MOTHER to "mother",
        Relation.TYPE_BROTHER to "brother",
        Relation.TYPE_SISTER to "sister",
        Relation.TYPE_MANAGER to "manager",
        Relation.TYPE_ASSISTANT to "assistant",
        Relation.TYPE_DOMESTIC_PARTNER to "domestic-partner",
        Relation.TYPE_PARTNER to "partner",
        Relation.TYPE_REFERRED_BY to "referred-by",
        Relation.TYPE_RELATIVE to "relative",
    )

    /** The relation types vCard names as the phone does. */
    private val RELATION_WORDS = linkedMapOf(
        Relation.TYPE_SPOUSE to "spouse",
        Relation.TYPE_CHILD to "child",
        Relation.TYPE_PARENT to "parent",
        Relation.TYPE_FRIEND to "friend",
    )

    /**
     * What stands for a comma in a label sent as a TYPE value (U+201A, the low quotation mark, which reads as one): a comma
     * separates TYPE values for every reader, also between quotes (ez-vcard, and web's ICAL.js), so "Nanny, weekdays" came
     * back as "Nanny".
     */
    private const val COMMA_IN_A_LABEL = '\u201A'

    /**
     * What goes after a label that TYPE would read as something else (U+00A0, the no-break space, which nobody sees): a
     * word of vCard's own ("Text", "Voice"), a private name, "Fax", which reads as a work fax, and a relation's
     * "sibling" and "colleague" ([relation]).
     */
    private const val LABEL_END = '\u00A0'

    // ---- Proton's TYPE to the phone's row ---------------------------------------------------------------------------

    /** The phone's type for an EMAIL of Proton's [types]. */
    fun email(types: List<String>): RowType = when {
        types.has("home") -> RowType(Email.TYPE_HOME)
        types.has("work") -> RowType(Email.TYPE_WORK)
        // v1.4.27: CELL and MOBILE too, so the round trip keeps Android's TYPE_MOBILE label (Samsung Contacts shows it).
        types.has("cell") || types.has("mobile") -> RowType(Email.TYPE_MOBILE)
        else -> labelled(types, Email.TYPE_CUSTOM, Email.TYPE_OTHER)
    }

    /**
     * The phone's type for a TEL of Proton's [types]. v1.4.27: home and work fax apart, so the round trip keeps Android's
     * TYPE_FAX_HOME and TYPE_FAX_WORK; a fax of neither is a work fax.
     */
    fun phone(types: List<String>): RowType {
        val work = types.has("work")
        val type = when {
            types.has("fax") -> when {
                types.has("home") -> Phone.TYPE_FAX_HOME
                types.has("other") && !work -> Phone.TYPE_OTHER_FAX
                else -> Phone.TYPE_FAX_WORK
            }
            types.has("home") -> Phone.TYPE_HOME
            work && types.has("cell") -> Phone.TYPE_WORK_MOBILE
            work && types.has("pager") -> Phone.TYPE_WORK_PAGER
            work -> Phone.TYPE_WORK
            types.has("cell") -> Phone.TYPE_MOBILE
            types.has("pager") -> Phone.TYPE_PAGER
            types.has("main") -> Phone.TYPE_MAIN
            else -> named(PHONE_NAMES, types) ?: return labelled(types, Phone.TYPE_CUSTOM, Phone.TYPE_OTHER)
        }
        return RowType(type)
    }

    /** The phone's type for an ADR of Proton's [types]. */
    fun postal(types: List<String>): RowType = when {
        types.has("home") -> RowType(StructuredPostal.TYPE_HOME)
        types.has("work") -> RowType(StructuredPostal.TYPE_WORK)
        else -> labelled(types, StructuredPostal.TYPE_CUSTOM, StructuredPostal.TYPE_OTHER)
    }

    /**
     * The phone's type for a RELATED of Proton's [types]: the phone's own name of one wherever it stands
     * ([RELATION_NAMES]), else Proton's first type where the phone has it, else a custom one labelled with it ("other"
     * for none). A lone "sibling" or "colleague" is what this app sent through 2.2.9 for a relative and an assistant,
     * always in lower case: read so then, and as the label it is in any other case ("Colleague", typed in a contacts
     * app).
     */
    fun relation(types: List<String>): RowType {
        val first = types.firstOrNull { it.isNotBlank() } ?: return RowType(Relation.TYPE_CUSTOM, "other")
        val type = named(RELATION_NAMES, types) ?: named(RELATION_WORDS, listOf(first)) ?: when (first) {
            "sibling" -> Relation.TYPE_RELATIVE
            "colleague" -> Relation.TYPE_ASSISTANT
            else -> return RowType(Relation.TYPE_CUSTOM, labelOf(first))
        }
        return RowType(type)
    }

    // ---- What a download up to 2.2.9 made of the same types ---------------------------------------------------------

    /** [email] of a download up to 2.2.9: it wrote no label, and "Other" for any type the phone has none for. */
    fun emailUpTo229(types: List<String>): RowType = withoutLabel(email(types), Email.TYPE_CUSTOM, Email.TYPE_OTHER)

    /** [phone] of a download up to 2.2.9: no label, and none of the types it sent without a type. */
    fun phoneUpTo229(types: List<String>): RowType = when (val type = phone(types).type) {
        Phone.TYPE_WORK_MOBILE, Phone.TYPE_WORK_PAGER -> RowType(Phone.TYPE_WORK)
        Phone.TYPE_OTHER_FAX -> RowType(Phone.TYPE_FAX_WORK)
        Phone.TYPE_CUSTOM -> RowType(Phone.TYPE_OTHER)
        else -> RowType(if (type in PHONE_NAMES) Phone.TYPE_OTHER else type)
    }

    /** [postal] of a download up to 2.2.9: no label. */
    fun postalUpTo229(types: List<String>): RowType =
        withoutLabel(postal(types), StructuredPostal.TYPE_CUSTOM, StructuredPostal.TYPE_OTHER)

    /** [relation] of a download up to 2.2.9: by Proton's first type alone, and a label in lower case. */
    fun relationUpTo229(types: List<String>): RowType {
        val first = types.firstOrNull()?.lowercase() ?: "other"
        val type = named(RELATION_WORDS, listOf(first)) ?: when (first) {
            "sibling" -> Relation.TYPE_RELATIVE
            "colleague" -> Relation.TYPE_ASSISTANT
            else -> return RowType(Relation.TYPE_CUSTOM, first)
        }
        return RowType(type)
    }

    // ---- What an upload up to 2.2.9 sent of the same types ----------------------------------------------------------

    /** [emailTypes] of an upload up to 2.2.9: a label in lower case. */
    fun emailTypesUpTo229(type: Int, label: String?): List<String> = if (type == Email.TYPE_CUSTOM) inLowerCase(label) else emailTypes(type, null)

    /** [phoneTypes] of such an upload: none for a type vCard has no word of its own for ("Work mobile", "Car"). */
    fun phoneTypesUpTo229(type: Int, label: String?): List<String> = when (type) {
        Phone.TYPE_CUSTOM -> inLowerCase(label)
        Phone.TYPE_WORK_MOBILE, Phone.TYPE_WORK_PAGER, Phone.TYPE_OTHER_FAX -> emptyList()
        else -> if (type in PHONE_NAMES) emptyList() else phoneTypes(type, null)
    }

    /** [postalTypes] of such an upload. */
    fun postalTypesUpTo229(type: Int, label: String?): List<String> = if (type == StructuredPostal.TYPE_CUSTOM) inLowerCase(label) else postalTypes(type, null)

    /** [relationTypes] of such an upload: "contact" for a label and for a type it had no word for (a mother, a partner). */
    fun relationTypesUpTo229(type: Int): List<String> = listOf(
        when (type) {
            Relation.TYPE_RELATIVE, Relation.TYPE_BROTHER, Relation.TYPE_SISTER -> "sibling"
            Relation.TYPE_ASSISTANT, Relation.TYPE_MANAGER -> "colleague"
            else -> RELATION_WORDS[type] ?: "contact"
        }
    )

    /** A label as those uploads sent it, and as every reader takes it: several types where it has a comma ([COMMA_IN_A_LABEL]). */
    private fun inLowerCase(label: String?): List<String> = label.orEmpty().lowercase().split(',').filter { it.isNotBlank() }

    // ---- The phone's row to Proton's TYPE ---------------------------------------------------------------------------

    /** The TYPE an upload writes for an email row of the phone's [type], [label] the row's own for a custom one. */
    fun emailTypes(type: Int, label: String?): List<String> = when (type) {
        Email.TYPE_HOME -> listOf("home")
        Email.TYPE_WORK -> listOf("work")
        Email.TYPE_MOBILE -> listOf("cell")
        Email.TYPE_OTHER -> listOf("other")
        Email.TYPE_CUSTOM -> typeOf(label, ::isNoLabel)
        // No type the phone knows: none.
        else -> emptyList()
    }

    /** The TYPE an upload writes for a phone row of the phone's [type], [label] the row's own for a custom one. */
    fun phoneTypes(type: Int, label: String?): List<String> = when (type) {
        Phone.TYPE_HOME -> listOf("home")
        Phone.TYPE_WORK -> listOf("work")
        Phone.TYPE_MOBILE -> listOf("cell")
        Phone.TYPE_FAX_HOME -> listOf("home", "fax")
        Phone.TYPE_FAX_WORK -> listOf("work", "fax")
        Phone.TYPE_OTHER_FAX -> listOf("fax", "other")
        Phone.TYPE_WORK_MOBILE -> listOf("work", "cell")
        Phone.TYPE_WORK_PAGER -> listOf("work", "pager")
        Phone.TYPE_PAGER -> listOf("pager")
        Phone.TYPE_MAIN -> listOf("main")
        Phone.TYPE_OTHER -> listOf("other")
        Phone.TYPE_CUSTOM -> typeOf(label) { isNoLabel(it) || it.equals("fax", ignoreCase = true) }
        else -> listOfNotNull(PHONE_NAMES[type])
    }

    /** The TYPE an upload writes for an address row of the phone's [type], [label] the row's own for a custom one. */
    fun postalTypes(type: Int, label: String?): List<String> = when (type) {
        StructuredPostal.TYPE_HOME -> listOf("home")
        StructuredPostal.TYPE_WORK -> listOf("work")
        StructuredPostal.TYPE_OTHER -> listOf("other")
        StructuredPostal.TYPE_CUSTOM -> typeOf(label, ::isNoLabel)
        else -> emptyList()
    }

    /**
     * The TYPE an upload writes for a relation row of the phone's [type], [label] the row's own for a custom one
     * (R7C-RELATED-FORM: through 2.2.9 every custom relation went up as "contact", and so did a father, a mother and a
     * partner). Where vCard (RFC 6350 6.6.6) has no word for the phone's type, the nearest one it has goes first, for other
     * programs, and the phone's own name of it beside it, for this one.
     */
    fun relationTypes(type: Int, label: String?): List<String> {
        val nearest = when (type) {
            Relation.TYPE_FATHER, Relation.TYPE_MOTHER -> "parent"
            Relation.TYPE_BROTHER, Relation.TYPE_SISTER -> "sibling"
            Relation.TYPE_MANAGER, Relation.TYPE_ASSISTANT -> "colleague"
            Relation.TYPE_RELATIVE -> "kin"
            else -> RELATION_WORDS[type]
        }
        val custom = if (type == Relation.TYPE_CUSTOM) typeOf(label) { it == "sibling" || it == "colleague" } else emptyList()
        return (listOfNotNull(nearest, RELATION_NAMES[type]) + custom).ifEmpty { listOf("contact") }
    }

    // ---- Labels -----------------------------------------------------------------------------------------------------

    /** Whether [type], a TYPE value no phone type stands for, is no label either ([NO_LABEL], [PRIVATE_NAME]). */
    private fun isNoLabel(type: String): Boolean = type.lowercase() in NO_LABEL || PRIVATE_NAME.matches(type)

    /** The first of [types] that is a label ([isNoLabel]) as a custom row of the type [custom], or [none]. */
    private fun labelled(types: List<String>, custom: Int, none: Int): RowType =
        types.firstOrNull { it.isNotBlank() && !isNoLabel(it) }?.let { RowType(custom, labelOf(it)) } ?: RowType(none)

    private fun withoutLabel(row: RowType, custom: Int, none: Int): RowType = if (row.type == custom) RowType(none) else row

    /**
     * A custom [label] as a TYPE value, none for a blank one ([COMMA_IN_A_LABEL]); [taken]: whether that value would
     * read as something else than the label ([LABEL_END]). "Other" needs none: the phone's own type reads the same.
     */
    private fun typeOf(label: String?, taken: (String) -> Boolean): List<String> {
        val text = label?.trim()?.replace(',', COMMA_IN_A_LABEL)?.takeIf { it.isNotEmpty() } ?: return emptyList()
        return listOf(if (taken(text) && !text.equals("other", ignoreCase = true)) text + LABEL_END else text)
    }

    /** The label a TYPE value holds ([typeOf]; the trim takes [LABEL_END] too). */
    fun labelOf(type: String): String = type.trim().replace(COMMA_IN_A_LABEL, ',')

    private fun List<String>.has(name: String): Boolean = any { it.equals(name, ignoreCase = true) }

    /** The phone's type that [names] gives one of [types]. */
    private fun named(names: Map<Int, String>, types: List<String>): Int? =
        names.entries.firstOrNull { types.has(it.value) }?.key
}
