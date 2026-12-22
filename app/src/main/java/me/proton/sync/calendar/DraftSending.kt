package me.proton.sync.calendar

import java.io.IOException

/**
 * Whether an email to an event's guests went out, where Proton's answer to its send is missing (2.2.11, review of B-126). The
 * connection can break once Proton took it, and a 5xx says nothing either. Counted as failed, the draft was deleted and the next
 * sync mailed every guest again, up to three times. Now the same draft is sent again, which Proton refuses once it is sent
 * (Code 2500), then Proton is asked for the message itself. Unless it says "sent" the sending is not known: such an email is never
 * sent again by itself before Proton, asked at a later sync, still has it as a draft (UnsureEmails).
 */
internal object DraftSending {

    /** Proton's answer to a send: its HTTP [code], and its error [body] unless it took it. */
    class Answer(val code: Int, val body: String?) {
        val taken: Boolean get() = body == null
        val alreadySent: Boolean get() = body != null && me.proton.sync.api.ProtonApiError.parse(body)?.first == ALREADY_SENT
    }

    enum class Outcome { SENT, REFUSED, UNKNOWN }

    /** What became of the send, with Proton's last [answer], null where none came. */
    class Result(val outcome: Outcome, val answer: Answer?)

    /**
     * Sends one draft by [send], again after a wait while its answer is missing or [notReadable] (Proton had not stored the draft
     * yet), at most [TRIES] times; then [isSent] asks Proton for the message. A "no" right after a lost request may come too early.
     */
    suspend fun run(
        send: suspend () -> Answer, isSent: suspend () -> Boolean, notReadable: (Answer) -> Boolean, wait: suspend (Int) -> Unit
    ): Result {
        var answer: Answer? = null
        var lost = 0
        for (attempt in 1..TRIES) {
            if (attempt > 1) wait(attempt - 1)
            answer = try {
                send()
            } catch (e: IOException) {
                null
            }
            if (answer != null && (answer.taken || answer.alreadySent)) return Result(Outcome.SENT, answer)
            val missing = answer == null || answer.code >= 500
            if (missing) lost++
            // Two without an answer: the connection is gone, and each try takes as long as a request may.
            if (lost == 2 || !missing && !notReadable(answer!!)) break
        }
        // Refused, and no earlier try of it can have gone out.
        if (lost == 0) return Result(Outcome.REFUSED, answer)
        return Result(if (isSent()) Outcome.SENT else Outcome.UNKNOWN, answer)
    }

    /** What Proton says of a message it was asked for (GET mail/v4/messages/{id}): its HTTP [code], and its [body] or [error]. */
    fun answerOf(code: Int, body: Map<*, *>?, error: String?): UnsureEmails.Answer = when {
        code in 200..299 -> when (isSent(body)) {
            true -> UnsureEmails.Answer.SENT
            false -> UnsureEmails.Answer.NOT_SENT
            null -> UnsureEmails.Answer.NONE
        }
        code == 404 || code == 422 && error != null && me.proton.sync.api.ProtonApiError.parse(error)?.first == NOT_THERE -> UnsureEmails.Answer.GONE
        else -> UnsureEmails.Answer.NONE
    }

    /** Whether Proton's [message] is sent, by the flag web reads (MESSAGE_FLAGS.FLAG_SENT); null when it does not say. */
    fun isSent(message: Map<*, *>?): Boolean? =
        (((message?.get("Message") as? Map<*, *>)?.get("Flags")) as? Number)?.let { it.toLong() and FLAG_SENT != 0L }

    /** "Message already sent", as an answer to sending a draft (WebClients mail-composer/src/constants.ts SEND_EMAIL_ERROR_CODES). */
    private const val ALREADY_SENT = 2500

    /** An item Proton does not have (WebClients shared/lib/errors.ts API_CUSTOM_ERROR_CODES.NOT_FOUND). */
    private const val NOT_THERE = 2501
    private const val FLAG_SENT = 2L
    private const val TRIES = 4
}
