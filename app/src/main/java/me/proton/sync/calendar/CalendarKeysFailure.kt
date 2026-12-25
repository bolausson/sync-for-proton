package me.proton.sync.calendar

import me.proton.sync.NetworkCause
import me.proton.sync.api.ProtonRefusal

/**
 * What becomes of a calendar whose keys or passphrases could not be read this run (CalendarSyncAdapter.prepareCalendarJob).
 * Pure, so it is tested without a device.
 *
 * A personal calendar is skipped for the run: nothing of it is downloaded, nothing on the phone is overwritten, and the
 * run fails with the reason. An external one (subscribed or holiday, Type other than 0) used to go on without its keys
 * whatever the cause, because one that has none is expected. When the network was the cause, the events that run
 * downloaded were rebuilt from their unencrypted part alone (buildExternalEventICal) and replaced what the phone showed,
 * and the reason was recorded without a failure counted, so the run reported success. Since 2.2.0 the next sync waits
 * for the user while Android's automatic sync is off, so that could last (owner, 2026-11-23).
 *
 * A personal calendar skipped because Proton refused its keys records Proton's status ([reason]): recorded only as
 * "could not be opened", a 503 or a 429 read as an unexpected error, and it came first in the run, ahead of every later
 * failure's status. The note an external calendar without keys records is no failure (SyncUtils.recordSwallowedNote).
 *
 * Proton answering an external calendar's keys with a passing failure (a timeout, too many requests, a server error:
 * [isPassing]) said no more about its keys than a network failure does, and the calendar still synced without
 * them and rebuilt its events from their unencrypted part. It is skipped for these statuses too (owner, 2026-11-23), and
 * for a 401 the token refresh did not cure, which says nothing about its keys either (owner, 2026-11-23): the
 * same statuses the contacts and the event deletions count as passing (ContactUploadRefusals.isTransient). Since 2.3.2 by
 * Proton's Code too: a human verification or a refused app version, with its 4xx, read as a calendar without keys.
 */
internal object CalendarKeysFailure {

    /**
     * Whether the calendar is skipped for this run, as a personal calendar whose keys could not be read always is: true
     * for a personal calendar ([external] false), and for an external one when the network is why [error] was thrown
     * (NetworkCause) or Proton answered with a passing failure ([isPassing]). An external
     * calendar whose keys Proton did not give for another reason, typically because it has none, still syncs from the
     * unencrypted part of its events, as before.
     */
    fun skipsCalendar(external: Boolean, error: Throwable): Boolean =
        !external || NetworkCause.of(error) != null || isPassing(error)

    /**
     * Whether [error] is an answer of Proton's to a calendar's keys or passphrases ([Refused]) that is about the moment, the
     * session, the account or the app rather than the calendar (api.ProtonRefusal), which a later sync, signing in again or
     * an update gets past: it does not say that the calendar has no keys. Any other answer, that of a calendar that has no keys among them, is not.
     */
    fun isPassing(error: Throwable?): Boolean =
        error is Refused && ProtonRefusal.of(error.httpCode, error.protonCode) != ProtonRefusal.REQUEST

    /**
     * What fetchCalendarKeys and fetchCalendarPassphrases throw when Proton answered with a failure: its HTTP status
     * [httpCode] and Code [protonCode], with the same message as before. Still an IOException, so every catch treats it as before.
     */
    class Refused(val httpCode: Int, message: String, val protonCode: Int? = null) : java.io.IOException(message)

    /** Proton's HTTP status when [error] is its refusal of a calendar's keys or passphrases ([Refused]), else null. */
    fun refusedStatus(error: Throwable?): Int? = (error as? Refused)?.httpCode

    /**
     * The reason a calendar that is skipped because Proton refused its keys or passphrases ([Refused]) gives its run, with
     * the status [httpCode], which picks the text the failure shows (the server error, too many requests, an expired
     * session, a rejected request: SyncNotificationHelper.friendlyMessageRes). The calendar is named by the start of its
     * id, never by its name: a name can hold the very words the text is read by, and the text also goes to the log.
     */
    fun reason(calendarId: String, httpCode: Int): String =
        "The keys of calendar '${calendarId.take(8)}' could not be read, so none of its events were downloaded: HTTP $httpCode"
}
