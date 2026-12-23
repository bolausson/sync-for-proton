package me.proton.sync.contacts

import android.content.SharedPreferences
import me.proton.sync.SyncPreferences
import me.proton.sync.api.ProtonApiError

/**
 * An edit of a contact Proton has that did not reach Proton for a reason of that contact's own (2.2.10): Proton refused
 * the update (ContactsSyncAdapter.uploadModifiedContact: any status but one about the connection or the session,
 * [isRefusal]), Proton refused to give its copy of the contact, which the update is built on, or the update could not be
 * prepared on the phone (a card that will not write, an error the phone did not expect). Until 2.2.10 a refused update
 * was sent again at every sync for ever with nothing but a log line: the run reported success (a skipped entry), and
 * nothing told the user that the contact had not reached Proton. An error the phone did not expect cleared the contact's
 * dirty flag instead, so the edit was never sent again, and the next change on Proton replaced it on the phone.
 *
 * It now gets the treatment of a contact deleted on the phone whose deletion Proton refuses (ContactDeletionFailures,
 * 2.2.0): the edit stays pending, as a refused update did before, and is sent again at every sync; each failure counts a
 * strike per raw contact, and only the first [MAX_REPORTED_REFUSALS] fail their run, with the reason ([reason]: Proton's
 * status picks the text shown). From the third on, a lasting notice names the contact instead ([refusedForGood],
 * [notice]), with Proton's own error where it gave one ([reasonsOf]). What the give-up does to the phone's copy is
 * nothing at all: the user's version stays on the phone, still pending, so it is never dropped, and a later change on
 * Proton meets it as a two-sided edit, which asks the user which to keep, as for any pending edit. (A contact created on
 * the phone is given up the other way, ContactUploadRefusals: its dirty flag is cleared and it is protected from the
 * orphan sweep, since there is no copy on Proton that a later change could bring down.) A failure about the connection or
 * the session, which says nothing about the contact, fails every run it comes in and counts nothing, as before; so does a
 * failure of the device (an I/O error, a provider that died: ContactUploadRefusals.isPassingThrow) and a card of Proton's
 * copy that does not decrypt while a key of the account is missing ([unreadableCopy]). An error the phone did not expect
 * (or keys that could not sign or encrypt the card) counts only when it is the only edit of its upload that failed so, by
 * B-017's rule (ContactUploadRefusals.countsLocalFailures): one fault that breaks every edit fails each run instead. An
 * answer that the contact is not found ([isGone]) is no refusal either: Proton deleted it, and its edit is skipped with no
 * strike, as through 2.2.9, for the deletion rules to settle. And a server error Proton goes on giving for the contact, to
 * the read its update is built on or to the update, counts too, as the download's does (ContactReadFailures, 2.2.12,
 * [settleServerErrors]): such a contact, edited on the phone or answered with "Keep mine", failed every sync, and no notice
 * named it.
 *
 * The strikes are forgotten once the edit reaches Proton ([forget]) and pruned once the contact is no longer an edit
 * waiting to go up ([retain]: Proton's version was taken in a two-sided edit, the contact was deleted, ...). A later edit
 * of a contact refused for good goes up at the next sync like any; refused too, it keeps its place in the notice and
 * fails no sync, as a deletion refused for good does, and it leaves the notice once an edit reaches Proton. The notice is
 * posted once, brought up to date while shown, and withdrawn once none is left, by the deletions' own rule
 * (ContactDeletionFailures.noticeOf); what it named is kept ([noticedIds]), so a contact is named also when the upload of
 * its third failure stopped before the notice was settled. Stored per account under contact_edit_strikes_, _reasons_ and
 * _noticed_, by raw contact id. Pure apart from the preferences, so it is tested without a device.
 */
internal object ContactEditRefusals {

    /** How many syncs one refused edit fails, at most: as many as a refused deletion. */
    const val MAX_REPORTED_REFUSALS = ContactDeletionFailures.MAX_REPORTED_REFUSALS

    /**
     * Whether Proton's answer [httpCode] (with its Code [protonCode]) refuses the edit itself, rather than describing the
     * connection or the session (ContactUploadRefusals.isTransient: 401, 408, 429, 5xx and a human verification), which a
     * later sync gets past.
     */
    fun isRefusal(httpCode: Int, protonCode: Int?): Boolean = !ContactUploadRefusals.isTransient(httpCode, protonCode)

    /** Proton's "does not exist" Code, as the deletions read it (ContactDeletionFailures.answerOf, calendar.deleteOpVerdict). */
    const val CODE_DOES_NOT_EXIST = 2501

    /**
     * Whether Proton's failed answer [httpCode] (with its Code [protonCode]) to the read of a contact's copy, or to its
     * update, says the contact is gone from Proton: HTTP 404, or Code 2501 (2.2.10, review finding R2-CNP-3 of the round-2
     * merge). No refusal of the edit, though [isRefusal] reads it as one: deleted on Proton, the contact is the deletion
     * rules' (RemoteDeletionGuard: the question about a large deletion, Keep on phone, a removal that failed, B-018), and
     * its edit is skipped with no strike, as through 2.2.9 (ContactsSyncAdapter.skipEditOfDeletedContact).
     */
    fun isGone(httpCode: Int, protonCode: Int?): Boolean = httpCode == 404 || protonCode == CODE_DOES_NOT_EXIST

    /**
     * The reason a failing run records (SyncUtils.recordSwallowedFailure, which adds an exception's cause): with Proton's
     * HTTP status [httpCode] where Proton answered, which picks the text shown (SyncNotificationHelper.friendlyMessageRes:
     * a rejected request for a 4xx); without one (the edit could not be prepared on the phone), the unexpected-error
     * text. Nothing of the contact is in it.
     */
    fun reason(httpCode: Int?): String =
        if (httpCode != null) "Proton did not save a contact edited on this phone: HTTP $httpCode"
        else "A contact edited on this phone could not be sent to Proton"

    /**
     * The line the lasting notice gives a contact Proton answered [httpCode] with its Code [protonCode] and its Error
     * [protonError]: Proton's own text where it gave one (cleaned, ProtonApiError.clean: one line, no markup), then the
     * status, as the refused new contacts' notice reads. For the notification only: never logged.
     */
    fun noticeReason(httpCode: Int, protonCode: Int?, protonError: String?): String {
        val detail = "HTTP $httpCode" + (protonCode?.let { ", Proton code $it" } ?: "")
        return ProtonApiError.clean(protonError)?.let { "$it ($detail)" } ?: detail
    }

    /** Whether a failure fails its run: [refusals], this one included ([recordRefusal]), is one of the first three. */
    fun failsRun(refusals: Int): Boolean = refusals in 1..MAX_REPORTED_REFUSALS

    /** What an exception the read of Proton's copy of an edited contact threw means for its edit ([unreadableCopy]). */
    enum class UnreadableCopy {
        /** The connection or the device (ContactUploadRefusals.isPassingThrow): the run fails, naming its cause; no strike. */
        PASSING,

        /** A card did not decrypt while a key of the account is missing: the account's keys; the run fails, no strike. */
        KEY_MISSING,

        /** A card did not decrypt with every key loaded: encrypted to a key the account no longer has; counted. */
        UNDECRYPTABLE,

        /** Anything else: an error the phone did not expect, counted by B-017's rule (ContactUploadRefusals.countsLocalFailures). */
        UNEXPECTED
    }

    /**
     * What [e], thrown by the read of Proton's copy that an edit is built on (ContactsSyncAdapter
     * .preserveServerOnlyProperties: its KEY, X-PM-* and UID), means for that edit, [keysIncomplete] being whether the
     * account's last key load left a key missing (SyncUtils.keysIncomplete). Through 2.2.9 every such exception was taken
     * for keys unusable this run, which the upload only logged: the run reported success when the connection dropped, and
     * a card that never decrypts held the edit for ever with nothing said (2.2.10, the review of the refused edits). A card
     * that did not decrypt follows the download's rule (me.proton.sync.DecryptionFailures.reported): a key missing is the
     * account's, read again by the next sync; with every key loaded it is the contact's own, which no sync cures.
     */
    fun unreadableCopy(e: Throwable, keysIncomplete: Boolean): UnreadableCopy = when {
        e is me.proton.sync.crypto.ContactDecryptionFailed ->
            if (me.proton.sync.DecryptionFailures.reported(keysIncomplete)) UnreadableCopy.KEY_MISSING else UnreadableCopy.UNDECRYPTABLE
        ContactUploadRefusals.isPassingThrow(e) -> UnreadableCopy.PASSING
        else -> UnreadableCopy.UNEXPECTED
    }

    /**
     * Proton's server error [httpCode] to an edit's upload: the [reason] its run records with its [cause], and the [line] of
     * the notice.
     */
    class ServerError(val httpCode: Int, val reason: String, val line: String, val cause: Throwable? = null)

    // ---- Stored per parent account (the key suffix keeps account renames working) ----------------------------------

    /**
     * After an upload: counts the server errors its edits met ([errors], by raw contact id), [of] the edits sent in all, by the
     * download's rule (ContactReadFailures.settle), so that an hour of Proton's trouble gives none up, nor many at once. Each
     * edit stays pending. The error that fails the run, null when every edit was given up ([refusedForGood]).
     */
    fun settleServerErrors(
        prefs: SharedPreferences, accountName: String, errors: Map<Long, ServerError>, of: ContactReadFailures.Asked, now: Long
    ): ServerError? {
        if (errors.isEmpty()) return null
        val key = SyncPreferences.contactEditUnansweredKey(accountName)
        val times = ContactReadFailures.parse(prefs.getStringSet(key, null))
        val before = strikesOf(prefs, accountName).filterKeys { it in errors }
            .map { (id, count) -> "$id" to ContactReadFailures.Strikes(count, times["$id"]?.at ?: 0L) }.toMap()
        val after = ContactReadFailures.settle(before, errors.entries.associate { (id, error) -> "$id" to error.httpCode }, of, now).counts
        val counted = after.filter { (id, strikes) -> strikes != before[id] }
        counted.keys.forEach { id -> recordRefusal(prefs, accountName, id.toLong(), errors.getValue(id.toLong()).line) }
        if (counted.isNotEmpty()) prefs.edit().putStringSet(key, ContactReadFailures.format(times + counted)).apply()
        return errors.entries.firstOrNull { (id, _) -> after["$id"]?.givenUp != true }?.value
    }

    /**
     * Count one more failure of the edit of [rawContactId] and keep [noticeReason] as the line its notice shows (the
     * latest one; null keeps none), and return how many it has met.
     */
    fun recordRefusal(prefs: SharedPreferences, accountName: String, rawContactId: Long, noticeReason: String?): Int {
        val strikesKey = SyncPreferences.contactEditStrikesKey(accountName)
        val reasonsKey = SyncPreferences.contactEditReasonsKey(accountName)
        val strikes = ContactUploadRefusals.parseStrikes(prefs.getString(strikesKey, null)).toMutableMap()
        val refusals = (strikes[rawContactId] ?: 0) + 1
        strikes[rawContactId] = refusals
        val reasons = ContactUploadRefusals.parseReasons(prefs.getStringSet(reasonsKey, null)).toMutableMap()
        if (noticeReason.isNullOrBlank()) reasons.remove(rawContactId) else reasons[rawContactId] = noticeReason
        val edit = prefs.edit().putString(strikesKey, ContactUploadRefusals.formatStrikes(strikes))
        if (reasons.isEmpty()) edit.remove(reasonsKey) else edit.putStringSet(reasonsKey, ContactUploadRefusals.formatReasons(reasons))
        edit.apply()
        return refusals
    }

    /** Forget the failures of the edit of [rawContactId]: it reached Proton. */
    fun forget(prefs: SharedPreferences, accountName: String, rawContactId: Long) {
        retain(prefs, accountName) { it != rawContactId }
    }

    /** Keep only the failures (and lines) of the edits [keep] accepts; writes nothing when none goes. */
    fun retain(prefs: SharedPreferences, accountName: String, keep: (Long) -> Boolean) {
        val strikesKey = SyncPreferences.contactEditStrikesKey(accountName)
        val reasonsKey = SyncPreferences.contactEditReasonsKey(accountName)
        val strikes = ContactUploadRefusals.parseStrikes(prefs.getString(strikesKey, null))
        val reasons = ContactUploadRefusals.parseReasons(prefs.getStringSet(reasonsKey, null))
        val keptStrikes = strikes.filterKeys(keep)
        val keptReasons = reasons.filterKeys(keep)
        if (keptStrikes.size == strikes.size && keptReasons.size == reasons.size) return
        val edit = prefs.edit()
        if (keptStrikes.isEmpty()) edit.remove(strikesKey) else edit.putString(strikesKey, ContactUploadRefusals.formatStrikes(keptStrikes))
        if (keptReasons.isEmpty()) edit.remove(reasonsKey) else edit.putStringSet(reasonsKey, ContactUploadRefusals.formatReasons(keptReasons))
        val timesKey = SyncPreferences.contactEditUnansweredKey(accountName)
        val times = ContactReadFailures.parse(prefs.getStringSet(timesKey, null)).filterKeys { it.toLongOrNull() in keptStrikes }
        if (times.isEmpty()) edit.remove(timesKey) else edit.putStringSet(timesKey, ContactReadFailures.format(times))
        edit.apply()
    }

    /** How many failures the edit of each raw contact has met (the debug verb, the tests). */
    fun strikesOf(prefs: SharedPreferences, accountName: String): Map<Long, Int> =
        ContactUploadRefusals.parseStrikes(prefs.getString(SyncPreferences.contactEditStrikesKey(accountName), null))

    // ---- The lasting notice (ContactsSyncAdapter.noticeRefusedEdits) -------------------------------------------------

    /**
     * The raw contact ids of the edits that failed [MAX_REPORTED_REFUSALS] times or more: their failures fail no sync any
     * more, so the lasting notice names them, until each reaches Proton ([forget]) or is no longer pending ([retain]).
     */
    fun refusedForGood(prefs: SharedPreferences, accountName: String): Set<Long> =
        strikesOf(prefs, accountName).filterValues { it >= MAX_REPORTED_REFUSALS }.keys

    /** The line kept for each contact ([recordRefusal]), for the notice only. */
    fun reasonsOf(prefs: SharedPreferences, accountName: String): Map<Long, String> =
        ContactUploadRefusals.parseReasons(prefs.getStringSet(SyncPreferences.contactEditReasonsKey(accountName), null))

    /**
     * What becomes of the lasting notice at the end of an upload: the deletions' rule itself (ContactDeletionFailures
     * .noticeOf), with [noticed] the edits it named when an upload last settled it ([noticedIds]) and [now] those that
     * failed for good at the end of this one. Posted when one joined, listing all of them; brought up to date when one left
     * while the notice is still up ([shown], asked only then); withdrawn once none is left; otherwise left as it is.
     */
    fun notice(noticed: Set<Long>, now: Set<Long>, shown: () -> Boolean): ContactDeletionFailures.Notice =
        ContactDeletionFailures.noticeOf(noticed, now, shown)

    /** The raw contact ids the lasting notice named when an upload last settled it ([rememberNoticed]). */
    fun noticedIds(prefs: SharedPreferences, accountName: String): Set<Long> =
        prefs.getString(SyncPreferences.contactEditNoticedKey(accountName), null).orEmpty()
            .split(',').mapNotNull { it.trim().toLongOrNull() }.toSet()

    /**
     * Keep [now] as what the notice names, after every upload's [notice], whatever it decided: an edit that left is no
     * longer named, and a notice the user dismissed is not brought back. Writes nothing when that is unchanged.
     */
    fun rememberNoticed(prefs: SharedPreferences, accountName: String, now: Set<Long>) {
        if (noticedIds(prefs, accountName) == now) return
        val key = SyncPreferences.contactEditNoticedKey(accountName)
        if (now.isEmpty()) prefs.edit().remove(key).apply()
        else prefs.edit().putString(key, now.sorted().joinToString(",")).apply()
    }

    /**
     * Forget what the notice named, so the next upload posts it again: for an account rename, which takes the notice down
     * (its id is built from the account name) while the counts move to the new name (ProtonSyncApp).
     */
    fun forgetNoticed(prefs: SharedPreferences, accountName: String) {
        prefs.edit().remove(SyncPreferences.contactEditNoticedKey(accountName)).apply()
    }

    /**
     * Every count, line and noticed id of [accountName], for the paths that take its contacts off the phone
     * (RemoteDeletionGuard.forgetHolds: contacts sync switched off with its contacts removed, a Remote to Local full
     * re-sync, a backup restored over the account; 2.2.10, review finding R2-CNP-4 of the round-2 merge). Every edit counted
     * here is one of a contact Proton has, which those paths remove; kept, the counts outlived the contacts, and with
     * contacts sync switched off no upload settled them, so the lasting notice named contacts no longer on the phone and
     * promised retries that never came. The caller takes the notice down.
     */
    fun forgetAll(prefs: SharedPreferences, accountName: String) {
        prefs.edit()
            .remove(SyncPreferences.contactEditStrikesKey(accountName))
            .remove(SyncPreferences.contactEditReasonsKey(accountName))
            .remove(SyncPreferences.contactEditNoticedKey(accountName))
            .remove(SyncPreferences.contactEditUnansweredKey(accountName))
            .apply()
    }
}
