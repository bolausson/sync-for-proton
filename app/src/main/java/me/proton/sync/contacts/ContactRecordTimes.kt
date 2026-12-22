package me.proton.sync.contacts

/**
 * Which time a contact's sync record (ContactSyncEntity.lastModified) takes once this app changed the contact on Proton
 * itself (2.2.10, found on the Note 10+, whose clock runs about six minutes behind Proton's).
 *
 * The header pass takes a contact for unchanged while its record is at or after Proton's ModifyTime
 * (ContactsSyncAdapter.routeHeader), and a download records that time exactly. Through 2.2.9 an upload recorded the phone's
 * clock instead, so two clocks were compared:
 *  - a phone behind Proton recorded a time before the one Proton gave the upload: the next sync downloaded the contact
 *    again for nothing, and a second edit on the phone before that sync was taken for a change on both sides, held, and
 *    asked about;
 *  - a phone ahead of Proton recorded a later one: an edit made on Proton within that lead was never downloaded, and the
 *    phone's next edit replaced it without a question.
 * Proton's answer to an update (PUT contacts/v4/{id}) and to each contact of a create carries the contact with its new
 * ModifyTime, in seconds (WebClients interfaces/contacts/ContactApi.ts, UpdateContactApiResponse and AddContactsApiResponse:
 * Contact is a ContactMetadata). That time is recorded now, as the calendar records Proton's LastEditTime since 1.10.74
 * (calendar.serverLastEditTime), and the phone's clock never is. Pure, so it is tested without a device.
 */
internal object ContactRecordTimes {

    /**
     * Proton's modify time of the contact in [answer], the object that holds it as "Contact": the body of an update's answer,
     * or one contact's Response of a create's. Null when it gives none. Read as a Number: the untyped map holds a Double.
     */
    fun modifyTimeOf(answer: Map<*, *>?): Long? = timeOf(answer, "ModifyTime")

    /**
     * The time to record after Proton took a phone edit's update: the one in its [answer], whatever was recorded before (a
     * record an older version left ahead of Proton comes back to Proton's time by it). An answer that gives none leaves the
     * best of Proton's times known: [listed], the contact's time in the list this run read, else the record as it was
     * ([recorded]). The next sync then downloads the contact once more, which loses nothing; a later time, such as the
     * phone's clock, could hide an edit made on Proton since.
     */
    fun afterUpdate(answer: Map<*, *>?, listed: Long?, recorded: Long): Long = modifyTimeOf(answer) ?: listed ?: recorded

    /**
     * The time to record for a contact Proton just created ([response], its Response in the batch's answer): its modify time,
     * else its create time, which is the same moment. 0, "never downloaded", when Proton gave neither: the next sync then
     * takes Proton's copy.
     */
    fun afterCreate(response: Map<*, *>?): Long = modifyTimeOf(response) ?: timeOf(response, "CreateTime") ?: 0L

    /**
     * The time to record for a contact this app changed on Proton without an edit on the phone (the one-time re-sign, the
     * name repair): [after], Proton's time of that change, when the phone held Proton's copy from before, which the change
     * was built on ([recorded] and [before], as [ContactDateRewrite.isCurrent] reads them). The next sync then neither
     * downloads the contact for a change that is not news to the phone, nor takes a phone edit made before it for a change
     * on both sides. Null leaves the record as it is: the phone is behind Proton, which the next sync brings up to date,
     * the record is ahead of Proton and so says nothing of what the phone holds ([aheadOfProton]), or [after] is not known.
     */
    fun afterOwnChange(recorded: Long, before: Long, after: Long?): Long? =
        if (after != null && ContactDateRewrite.isCurrent(recorded, before)) after else null

    /**
     * Whether a record ([recorded]) is so far ahead of Proton's time ([listed]) that only a phone clock running ahead can
     * have made it, at an upload of 2.2.9 or older: by more than the minute [ContactDateRewrite.CURRENT_SLACK_S] allows for
     * the answer's way back. It can hide an edit made on Proton since, so the header pass looks at such a contact again,
     * once: its card settles whether the phone holds all Proton has (ContactsSyncAdapter.lookAgain), and the record becomes
     * Proton's time, or the time before it ([behind]).
     */
    fun aheadOfProton(recorded: Long, listed: Long): Boolean =
        listed > 0 && recorded > listed && !ContactDateRewrite.isCurrent(recorded, listed)

    /**
     * The record of a contact whose phone copy lacks something of Proton's version of the time [listed]: just before it. Every
     * sync then takes the contact for changed on Proton until the phone took that version, whatever keeps it from that in this
     * one, and asks when it is edited on the phone meanwhile.
     */
    fun behind(listed: Long): Long = listed - 1

    private fun timeOf(answer: Map<*, *>?, field: String): Long? =
        ((answer?.get("Contact") as? Map<*, *>)?.get(field) as? Number)?.toLong()?.takeIf { it > 0 }
}
