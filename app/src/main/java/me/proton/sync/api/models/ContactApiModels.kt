/**
 * Proton Contacts API data classes.
 *
 * Models for listing, creating, updating, and deleting contacts via the Proton REST API.
 * Contact data is stored in vCard "cards" with different encryption levels:
 * - Type 0: Cleartext (no encryption, no signature)
 * - Type 1: Encrypted only
 * - Type 2: Signed only (cleartext with detached PGP signature)
 * - Type 3: Encrypted and signed (PGP-encrypted vCard with signature)
 */
package me.proton.sync.api.models

import com.google.gson.annotations.SerializedName
import me.proton.sync.SecretFields

/** Paginated list of contact metadata returned by `GET contacts/v4`. */
data class ContactListResponse(
    @SerializedName("Code") val code: Int,
    @SerializedName("Contacts") val contacts: List<ContactMeta>,
    @SerializedName("Total") val total: Int
)

/** Lightweight contact summary (no card data). Returned in list and export endpoints. */
data class ContactMeta(
    /** Server-side contact ID. */
    @SerializedName("ID") val id: String,
    @SerializedName("Name") val name: String,
    /**
     * The contact's vCard UID as Proton stores it, an opaque string: `proton-web-<hex>` from Proton
     * web, `urn:uuid:<uuid>` from this app since 2.0.0.
     */
    @SerializedName("UID") val uid: String,
    @SerializedName("Size") val size: Int,
    /** Unix epoch seconds. */
    @SerializedName("CreateTime") val createTime: Long,
    /** Unix epoch seconds. */
    @SerializedName("ModifyTime") val modifyTime: Long,
    /** Contact group label IDs this contact belongs to. */
    @SerializedName("LabelIDs") val labelIds: List<String>?
) {
    /** Never the contact's name, only whether there is one (2.2.10, B-117): the ids, size and times as a data class shows them. */
    override fun toString(): String =
        "ContactMeta(id=$id, name=${SecretFields.shown(name)}, uid=$uid, size=$size, createTime=$createTime, " +
            "modifyTime=$modifyTime, labelIds=$labelIds)"
}

/** Single-contact response from `GET contacts/v4/{id}`. */
data class ContactDetailResponse(
    @SerializedName("Code") val code: Int,
    @SerializedName("Contact") val contact: ContactDetail
)

/** Full contact with vCard cards and associated email addresses. */
data class ContactDetail(
    @SerializedName("ID") val id: String,
    @SerializedName("Name") val name: String,
    @SerializedName("UID") val uid: String,
    @SerializedName("Size") val size: Int,
    @SerializedName("CreateTime") val createTime: Long,
    @SerializedName("ModifyTime") val modifyTime: Long,
    @SerializedName("Cards") val cards: List<ContactCard>,
    @SerializedName("ContactEmails") val contactEmails: List<ContactEmail>?
) {
    /** Never the contact's name (2.2.10, B-117); its cards and addresses as each of them shows itself, without the person. */
    override fun toString(): String =
        "ContactDetail(id=$id, name=${SecretFields.shown(name)}, uid=$uid, size=$size, createTime=$createTime, " +
            "modifyTime=$modifyTime, cards=$cards, contactEmails=$contactEmails)"
}

/**
 * A single vCard card within a contact.
 *
 * Card types as Proton's contacts API uses them: 0=Cleartext, 1=Encrypted, 2=Signed, 3=Encrypted+Signed.
 * Most contacts have a type-2 (signed) card for basic fields and a type-3
 * (encrypted+signed) card for sensitive data like phone numbers and addresses.
 */
data class ContactCard(
    /** One of [TYPE_CLEARTEXT], [TYPE_ENCRYPTED], [TYPE_SIGNED], or [TYPE_ENCRYPTED_AND_SIGNED]. */
    @SerializedName("Type") val type: Int,
    /** vCard payload -- cleartext for types 0/2, PGP-encrypted for types 1/3. */
    @SerializedName("Data") val data: String,
    /** Detached PGP signature (present for types 2 and 3, null otherwise). */
    @SerializedName("Signature") val signature: String?
) {
    /**
     * The card's type and whether it has data and a signature, never the data (2.2.10, B-117): a cleartext or signed card is
     * the contact's vCard in plain text, names, addresses and numbers included.
     */
    override fun toString(): String =
        "ContactCard(type=$type, data=${SecretFields.shown(data)}, signature=${SecretFields.shown(signature)})"

    companion object {
        const val TYPE_CLEARTEXT = 0
        const val TYPE_ENCRYPTED = 1
        const val TYPE_SIGNED = 2
        const val TYPE_ENCRYPTED_AND_SIGNED = 3
    }
}

/** An email address associated with a contact, used for label/group membership. */
data class ContactEmail(
    @SerializedName("ID") val id: String,
    @SerializedName("Name") val name: String,
    @SerializedName("Email") val email: String,
    @SerializedName("Type") val type: List<String>?,
    @SerializedName("ContactID") val contactId: String,
    @SerializedName("LabelIDs") val labelIds: List<String>?
) {
    /** Never the name or the address, only whether they are there (2.2.10, B-117). */
    override fun toString(): String =
        "ContactEmail(id=$id, name=${SecretFields.shown(name)}, email=${SecretFields.shown(email)}, type=$type, " +
            "contactId=$contactId, labelIds=$labelIds)"
}

/** Batch contact creation request for `POST contacts/v4`. */
data class CreateContactRequest(
    @SerializedName("Contacts") val contacts: List<CreateContactBody>,
    @SerializedName("Overwrite") val overwrite: Int = 0,
    /**
     * What Proton does with the cards' CATEGORIES (WebClients contacts/constants.ts CATEGORIES): [LABELS_INCLUDE]
     * puts the new contact into the groups they name, [LABELS_IGNORE] does not.
     */
    @SerializedName("Labels") val labels: Int = LABELS_IGNORE,
    @SerializedName("Import") val import_: Int = 0
) {
    companion object {
        const val LABELS_IGNORE = 0
        const val LABELS_INCLUDE = 1

        /** Whether a new contact's cards carry CATEGORIES, tested as Proton web tests it (helpers/import.ts splitEncryptedContacts). */
        fun carriesCategories(cards: List<ContactCard>): Boolean =
            cards.any { it.type == ContactCard.TYPE_CLEARTEXT && it.data.contains("CATEGORIES") }
    }
}

/** Wrapper holding the vCard cards for a single new contact. */
data class CreateContactBody(
    @SerializedName("Cards") val cards: List<ContactCard>
)

/** Contact update request for `PUT contacts/v4/{id}`. */
data class UpdateContactRequest(
    @SerializedName("Cards") val cards: List<ContactCard>
)

/** Batch contact deletion request for `PUT contacts/v4/delete`. */
data class DeleteContactsRequest(
    @SerializedName("IDs") val ids: List<String>
)

/** Response from `GET core/v4/labels?Type=2` listing contact group labels. */
data class ContactLabelsResponse(
    @SerializedName("Code") val code: Int,
    @SerializedName("Labels") val labels: List<ProtonContactLabel>
)

/** A contact group label. Type 2 = contact group, type 1 = message label. */
data class ProtonContactLabel(
    @SerializedName("ID") val id: String,
    @SerializedName("Name") val name: String,
    /** Hex color code for display (e.g. "#7272a7"). */
    @SerializedName("Color") val color: String?,
    @SerializedName("Path") val path: String?,
    /** Label type: 2 for contact groups. */
    @SerializedName("Type") val type: Int
) {
    /** Never the group's name or path, which the user chose (2.2.10, B-117). */
    override fun toString(): String =
        "ProtonContactLabel(id=$id, name=${SecretFields.shown(name)}, color=$color, path=${SecretFields.shown(path)}, type=$type)"
}

/** Bulk export response from `GET contacts/v4/export` containing full contact details. */
data class ContactExportResponse(
    @SerializedName("Code") val code: Int,
    @SerializedName("Contacts") val contacts: List<ContactDetail>
)

/** Request to create a new contact group label via `POST core/v4/labels`. */
data class CreateLabelRequest(
    @SerializedName("Name") val name: String,
    /**
     * Hex colour. A new group takes one of Proton's 20 accent colours at random, as web's group editor and import do
     * (WebClients colors.ts getRandomAccentColor; the same list as calendar.ProtonColors.ACCENT_HEX). No default:
     * through 2.2.7 every group the app made got #7272a7, a colour of Proton's pre-2022 palette (B-100).
     */
    @SerializedName("Color") val color: String,
    /** Label type: 2 = contact group. */
    @SerializedName("Type") val type: Int = 2
) {
    /** Never the group's name (2.2.10, B-117). */
    override fun toString(): String = "CreateLabelRequest(name=${SecretFields.shown(name)}, color=$color, type=$type)"
}

/**
 * Request to rename a contact group via `PUT core/v4/labels/{id}`: its Name and Color only, as Proton web
 * (api/labels.ts updateLabel, useUpdateGroup.ts) and go-proton-api (UpdateLabelReq) send it; a label's type does not
 * change. The label's current Color must go with it, or the PUT recolours the group (2.2.10, B-111).
 */
data class UpdateLabelRequest(
    @SerializedName("Name") val name: String,
    @SerializedName("Color") val color: String
) {
    /** Never the group's new name (2.2.10, B-117). */
    override fun toString(): String = "UpdateLabelRequest(name=${SecretFields.shown(name)}, color=$color)"
}

/**
 * Request to add contact emails to a label via `PUT contacts/v4/contacts/emails/label`, or to
 * remove them via `PUT contacts/v4/contacts/emails/unlabel`.
 */
data class LabelContactEmailsRequest(
    @SerializedName("LabelID") val labelId: String,
    @SerializedName("ContactEmailIDs") val contactEmailIds: List<String>
)
