package me.proton.sync.calendar

import java.util.Base64

/**
 * The one package an email to guests is sent with (2.3.2, B-048), in the shape Proton's web sends: one package per MIME
 * type, everybody in it, its Type the types of its guests together (1, a Proton guest; 4, an outside one; 5, both). WebClients
 * packages/shared/lib/mail/send (attachSubPackages, encryptPackages) builds it so for the single request of its calendar, and
 * go-proton-api (message_send_types.go, newTextPackage) for the same request as here, the sending of a draft.
 *
 * Body and calendar file have one key each. A Proton guest gets both keys encrypted to their own public key; Proton itself gets
 * them, in clear, only where an outside guest is among the recipients, whom it has to mail the text to. Through 2.3.1 a mixed
 * list went as two packages of the same MIME type, each with its own encryption of the same text; Proton's Android calendar
 * sends one per guest (SendEmailDirect.kt). And had the encryption for the Proton guests failed, the same email went to them unencrypted: now it does not go, and
 * is tried again like any email that fails.
 *
 * Pure.
 */
internal object InvitePackage {

    /** A Proton guest, by [address]: the body's key and the calendar file's, each encrypted to that guest's public key. */
    class ProtonGuest(val address: String, val bodyKeyPacket: ByteArray, val fileKeyPacket: ByteArray)

    private const val PROTON = 1
    private const val OUTSIDE = 4

    /**
     * The package for [proton] and [outside] (addresses): [body], the text encrypted under [bodyKey] (AES-256), and the calendar file, attached
     * to the draft as [fileId] under [fileKey] (AES-256).
     */
    fun of(proton: List<ProtonGuest>, outside: List<String>, body: ByteArray, bodyKey: ByteArray, fileId: String, fileKey: ByteArray): Map<String, Any> {
        val addresses = LinkedHashMap<String, Any>()
        for (guest in proton) addresses[guest.address] = mapOf(
            "Type" to PROTON,
            "BodyKeyPacket" to base64(guest.bodyKeyPacket),
            "Signature" to 1,
            "AttachmentKeyPackets" to mapOf(fileId to base64(guest.fileKeyPacket))
        )
        // Never over a Proton guest's own entry.
        val inClear = outside.filterTo(LinkedHashSet()) { it !in addresses }
        for (address in inClear) addresses[address] = mapOf("Type" to OUTSIDE, "Signature" to 0)
        val all = linkedMapOf<String, Any>(
            "Addresses" to addresses,
            // Of the addresses as they are in it, not of the lists they came from.
            "Type" to ((if (addresses.size > inClear.size) PROTON else 0) or (if (inClear.isEmpty()) 0 else OUTSIDE)),
            "Body" to base64(body),
            "MIMEType" to "text/plain"
        )
        if (inClear.isNotEmpty()) {
            all["BodyKey"] = clear(bodyKey)
            all["AttachmentKeys"] = mapOf(fileId to clear(fileKey))
        }
        return all
    }

    private fun clear(key: ByteArray) = mapOf("Key" to base64(key), "Algorithm" to "aes256")

    private fun base64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
}
