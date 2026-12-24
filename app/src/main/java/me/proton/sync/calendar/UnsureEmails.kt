package me.proton.sync.calendar

import android.content.SharedPreferences
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import com.google.gson.reflect.TypeToken
import me.proton.sync.SecretFields
import me.proton.sync.SyncPreferences

/**
 * An email to an event's guests whose sending is not known yet (2.2.11, B-126): written before Proton is asked to send its draft
 * and taken off once Proton answered, so it stays where the connection broke, or the app ended, in between. Through 2.2.10 such
 * an email counted as failed; a retry then mailed everybody twice, and a deleted event's guests, who may have had the
 * invitation, heard nothing.
 */
internal data class UnsureEmail(
    @SerializedName("draftId") val draftId: String,
    /** [INVITATION], [UPDATE] or [CANCELLATION]. */
    @SerializedName("kind") val kind: String,
    /** Proton's id of the event, whose records name its guests (invite_sent_ and the others); null for the cancellation of a whole event. */
    @SerializedName("eventId") val eventId: String?,
    @SerializedName("uid") val uid: String,
    @SerializedName("recurrenceIdLine") val recurrenceIdLine: String?,
    @SerializedName("title") val title: String,
    /** The guests, normalised. */
    @SerializedName("recipients") val recipients: Set<String>,
    /** Those of them it asks for their answer again. */
    @SerializedName("askedAgain") val askedAgain: Set<String>,
    @SerializedName("sentAt") val sentAt: Long,
    /** Its guests count as reached in the event's records ([UnsureEmails.reached]). */
    @SerializedName("counted") val counted: Boolean = false,
    /** Proton can no longer say: the user was asked. */
    @SerializedName("asked") val asked: Boolean = false,
    /** What sends a cancellation again, as nothing else is left of its event. */
    @SerializedName("cancellation") val cancellation: PendingCancellation? = null,
    /** Which try of the event's emails it was: the emails of one run are one try. */
    @SerializedName("tries") val tries: Int = 1,
    /** The user asks to send it again: the next upload does. */
    @SerializedName("again") val again: Boolean = false,
    /** A later sync has looked at it ([UnsureEmails.askSoon]). */
    @SerializedName("looked") val looked: Boolean = false
) {
    val key: String get() = PendingCancellations.keyOf(uid, recurrenceIdLine)

    /** Ids and counts, never a guest's address or the title. */
    override fun toString(): String =
        "UnsureEmail(kind=$kind, eventId=$eventId, uid=$uid, title=${SecretFields.shown(title)}, recipients=${recipients.size}, " +
            "sentAt=$sentAt, counted=$counted, asked=$asked, again=$again)"

    companion object {
        const val INVITATION = "invitation"
        const val UPDATE = "update"
        const val CANCELLATION = "cancellation"
        /** An answer to an organiser (InviteReply): it keeps its own record, never a note here. */
        const val REPLY = "reply"
    }
}

/** What becomes of an [UnsureEmail]. Pure. */
internal object UnsureEmails {

    /** What Proton says about the draft: sent, still a draft, a message it does not have, or no answer. */
    enum class Answer { SENT, NOT_SENT, GONE, NONE }

    enum class Step { REACHED, SEND_AGAIN, ASK_USER, WAIT }

    /** Proton may still be at it that long after the request, and the flag that says "sent" come later. */
    const val SETTLED_AFTER_MS = 2L * 60 * 1000

    /** When the sync that asks about a new one runs ([askSoon]). */
    const val ASK_AGAIN_MINUTES = 3L
    private const val ASK_AFTER_MS = 24L * 60 * 60 * 1000
    private const val FORGET_AFTER_MS = 30L * 24 * 60 * 60 * 1000

    /**
     * The next step for [email] by Proton's [answer]: only a message Proton still holds as a draft did not go out. For one it no
     * longer has (deleted in Proton Mail, sent or not), and for one it gives no answer about for a day, the user is asked.
     */
    fun next(email: UnsureEmail, answer: Answer, now: Long): Step {
        val age = now - email.sentAt
        return when {
            answer == Answer.SENT || age >= FORGET_AFTER_MS && answer != Answer.NOT_SENT -> Step.REACHED
            // A clock set back since: as old as it gets.
            age in 0 until SETTLED_AFTER_MS -> Step.WAIT
            answer == Answer.NOT_SENT -> Step.SEND_AGAIN
            answer == Answer.GONE || age < 0 || age >= ASK_AFTER_MS -> Step.ASK_USER
            else -> Step.WAIT
        }
    }

    /**
     * Whether one of [emails] is new, from this run ([UnsureEmail.looked] comes with the next one), or was too new to be
     * asked about: a sync a few minutes on does (SyncWorker.syncForEmailsIn), once.
     */
    fun askSoon(emails: List<UnsureEmail>, now: Long): Boolean = emails.any { !it.looked || now - it.sentAt in 0 until SETTLED_AFTER_MS }

    /** What the app keeps of the emails about one event: its guest list as last mailed, who was reached, whose email failed, ... */
    data class Records(val list: Set<String>?, val sent: Set<String>, val failed: Set<String>, val pending: Set<String>, val reask: Set<String>) {
        /** How many, never who: all are guests' addresses. */
        override fun toString(): String =
            "Records(list=${list?.size}, sent=${sent.size}, failed=${failed.size}, pending=${pending.size}, reask=${reask.size})"
    }

    /** [records] while the guests of [email] count as reached: nothing is sent to them by itself, and its end is told to them. */
    fun reached(records: Records, email: UnsureEmail): Records = records.copy(
        list = records.list?.plus(email.recipients), sent = records.sent + email.recipients,
        failed = records.failed - email.recipients, pending = records.pending - email.recipients, reask = records.reask - email.recipients
    )

    /** [records] once [email] is known not to have gone out: the event's next upload sends it, an invitation as one. */
    fun notSent(records: Records, email: UnsureEmail): Records = records.copy(
        list = records.list?.plus(email.recipients),
        sent = if (email.kind == UnsureEmail.INVITATION) records.sent - email.recipients else records.sent + email.recipients,
        failed = records.failed + email.recipients, pending = records.pending - email.recipients, reask = records.reask + email.askedAgain
    )

    /**
     * [emails] once a later one about the event or occurrence [key] reached [recipients]: what an earlier one told them no longer
     * matters to them. With [whole] (the event [uid] is off) neither does one about an occurrence of it.
     */
    fun superseded(emails: List<UnsureEmail>, uid: String, key: String, whole: Boolean, recipients: Set<String>): List<UnsureEmail> =
        emails.mapNotNull { e ->
            if (e.key != key && !(whole && e.uid == uid)) e
            else e.copy(recipients = e.recipients - recipients).takeIf { it.recipients.isNotEmpty() }
        }

    /** The cancellation [email] as it is queued to go again ([byUser]: asked for, else after one more try), null when given up. */
    fun cancellationAgain(email: UnsureEmail, now: Long, byUser: Boolean): PendingCancellation? {
        val left = email.cancellation ?: return null
        val entry = left.copy(
            recipients = left.recipients.filter { normalizeGuestEmail(it.email) in email.recipients },
            createdAt = if (byUser || left.createdAt == 0L) now else left.createdAt,
            attempts = if (byUser) 1 else left.attempts + 1, nextAttemptAt = now
        )
        return entry.takeIf { it.recipients.isNotEmpty() && !PendingCancellations.isExhausted(it, now) }
    }

    private val gson = Gson()
    private val listType = object : TypeToken<List<UnsureEmail>>() {}.type

    fun encode(emails: List<UnsureEmail>): String = gson.toJson(emails, listType)

    /** The stored list; never throws, and leaves a damaged entry out (Gson fills a missing field with null all the same). */
    @Suppress("SENSELESS_COMPARISON", "USELESS_ELVIS")
    fun decode(json: String?): List<UnsureEmail> {
        if (json.isNullOrBlank()) return emptyList()
        val raw: List<UnsureEmail?> = try {
            gson.fromJson<List<UnsureEmail?>>(json, listType) ?: emptyList()
        } catch (_: Exception) {
            return emptyList()
        }
        return raw.filterNotNull().filter { it.draftId != null && it.kind != null && it.uid != null && !it.recipients.isNullOrEmpty() }
            .map { if (it.title == null || it.askedAgain == null) it.copy(title = it.title ?: "", askedAgain = it.askedAgain ?: emptySet()) else it }
    }
}

/** The account's [UnsureEmail]s in the app's preferences: every change a read-modify-write under one lock, written with commit(). */
internal object UnsureEmailStore {
    private const val MAX = 200
    private val lock = Any()

    fun key(accountName: String) = "calendar_unsure_emails_$accountName"

    fun read(prefs: SharedPreferences, accountName: String): List<UnsureEmail> = synchronized(lock) {
        UnsureEmails.decode(prefs.getString(key(accountName), null))
    }

    fun update(prefs: SharedPreferences, accountName: String, change: (List<UnsureEmail>) -> List<UnsureEmail>) = synchronized(lock) {
        val before = UnsureEmails.decode(prefs.getString(key(accountName), null))
        val after = change(before).takeLast(MAX)
        if (after != before) {
            val edit = prefs.edit()
            if (after.isEmpty()) edit.remove(key(accountName)) else edit.putString(key(accountName), UnsureEmails.encode(after))
            edit.commit()
        }
    }

    /** Takes the email of draft [draftId] off the list: null when it is not on it any more, as somebody else dealt with it. */
    fun take(prefs: SharedPreferences, accountName: String, draftId: String): UnsureEmail? = synchronized(lock) {
        val one = read(prefs, accountName).firstOrNull { it.draftId == draftId }
        if (one != null) update(prefs, accountName) { all -> all.filter { it.draftId != draftId } }
        one
    }

    /**
     * The guests of [email] count as reached in its event's records, where the app keeps any. Those a cancellation takes off the event
     * ([UnsureEmail.eventId], none for the end of an event) leave them: put back on the phone, they are new to it and invited.
     */
    fun countAsReached(prefs: SharedPreferences, email: UnsureEmail) {
        val id = email.eventId ?: return
        if (RECORDS.none { prefs.contains(it + id) }) return
        val records = records(prefs, id)
        val now = if (email.kind != UnsureEmail.CANCELLATION) UnsureEmails.reached(records, email)
            else records.copy(list = records.list?.minus(email.recipients), sent = records.sent - email.recipients, failed = records.failed - email.recipients)
        write(prefs, id, now, settled = false)
    }

    /** The note of draft [draftId] is in the event's records ([countAsReached]): once, as Proton web may change its guests from here on. */
    fun counted(prefs: SharedPreferences, accountName: String, draftId: String) =
        update(prefs, accountName) { all -> all.map { if (it.draftId == draftId) it.copy(counted = true) else it } }

    /** [email] is known to have been sent: what the same guests were told before it no longer matters. */
    fun wasSent(prefs: SharedPreferences, accountName: String, email: UnsureEmail) = update(prefs, accountName) { all ->
        val (earlier, later) = all.filter { it.draftId != email.draftId }.partition { it.sentAt <= email.sentAt }
        UnsureEmails.superseded(earlier, email.uid, email.key, email.cancellation?.wholeEvent == true && email.recurrenceIdLine == null, email.recipients) + later
    }

    /** The guests of [email] are owed nothing more by an update Proton took (CalendarSyncAdapter.rememberOwedEmails): it is this email. */
    fun owedNoLonger(prefs: SharedPreferences, email: UnsureEmail) {
        for (key in listOf("invite_owed_${email.eventId}", "invite_removed_${email.eventId}")) {
            val owed = prefs.getStringSet(key, null) ?: continue
            prefs.edit().putStringSet(key, owed.filter { normalizeGuestEmail(it) !in email.recipients }.toSet().ifEmpty { null }).commit()
        }
    }

    private val RECORDS = listOf("invite_sent_", "invite_failed_", "invite_pending_")

    /** What the app keeps of the emails about event [eventId] (UnsureEmails.Records). */
    fun records(prefs: SharedPreferences, eventId: String): UnsureEmails.Records {
        fun of(key: String): Set<String>? = prefs.getStringSet(key + eventId, null)?.map { normalizeGuestEmail(it) }?.toSet()
        return UnsureEmails.Records(
            prefs.getStringSet(SyncPreferences.eventAttendeesKey(eventId), null)?.map { normalizeGuestEmail(it) }?.toSet(),
            of("invite_sent_").orEmpty(), of("invite_failed_").orEmpty(), of("invite_pending_").orEmpty(), of("invite_reask_").orEmpty()
        )
    }

    /** Writes [records] for event [eventId]; [settled]: the count of its failed emails goes too. */
    fun write(prefs: SharedPreferences, eventId: String, records: UnsureEmails.Records, settled: Boolean) {
        val edit = prefs.edit().putStringSet("invite_sent_$eventId", records.sent).putStringSet("invite_failed_$eventId", records.failed)
            .putStringSet("invite_reask_$eventId", records.reask).putStringSet("invite_pending_$eventId", records.pending.ifEmpty { null })
        if (records.list != null) edit.putStringSet(SyncPreferences.eventAttendeesKey(eventId), records.list)
        if (settled) edit.remove("invite_retry_count_$eventId")
        edit.commit()
    }
}
