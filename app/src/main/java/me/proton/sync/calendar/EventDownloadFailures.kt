package me.proton.sync.calendar

import android.content.SharedPreferences
import me.proton.sync.NetworkCause
import me.proton.sync.SyncPreferences
import me.proton.sync.api.ProtonApiError
import me.proton.sync.contacts.ContactDeletionFailures
import me.proton.sync.contacts.ContactUploadRefusals

/**
 * A calendar event the download could not bring to the phone (2.2.10, B-017). Until 2.2.10 such an event only counted
 * as skipped, which Android does not treat as an error and the app never read: the run reported a clean sync while the
 * event was missing on the phone, or out of date there. Each of these now gives its run a reason, the way the other
 * failure paths do since 2.2.0 (EventListingFailure, EventDeletionFailures), and keeps the calendar's cursor unsaved, so
 * the next sync downloads it again:
 *  - a write that failed: the event did not parse (no VEVENT, or iCal ical4j cannot read), or the mapper, the calendar
 *    provider or the app's database refused it ([writeReason]);
 *  - a GET of the event that failed ([getReason]): Proton's answer or the request's network cause picks the text the
 *    failure shows (SyncNotificationHelper.friendlyMessageRes), as for a failed listing.
 * An event that does not decrypt keeps 2.2.9's own rule (DecryptionFailures): it fails the run only while a key of the
 * account is missing, and is not counted here.
 *
 * A failure that says nothing about the connection or the session (a write, or a GET Proton refused for this event: any
 * status but 401, 408, 429, 5xx and a human verification, or a 200 without the event) is counted per event, and only
 * its first [MAX_REPORTED] fail their run ([failsRun]), so one event that can never be downloaded does not fail every
 * sync for ever; after that it is logged and counted as skipped, as before 2.2.10, and holds neither the calendar's
 * cursor nor its deletion pass back (CalendarSyncAdapter.noteFailedEventGets). One about the connection or the session
 * fails every run it comes in and counts nothing, as a failed listing does. So does a GET that threw, as a deletion that
 * threw does since 2.2.0 (EventDeletionFailures), unless it is the only one of its calendar's fetch that threw and has no
 * network cause ([classify]): then it is counted like a refusal, as one event whose answer never reads would otherwise
 * fail every sync, while a fault of the app or the session that breaks every GET never gives the events up. A GET Proton
 * answers "not found" ([isGone]: HTTP 404, or 422 with Code 2501, as Proton's Android client reads it) is an event
 * deleted since the listing, which the next sync's listing no longer has: no failure.
 *
 * The counts are kept per account under event_download_strikes_<account>, one "calendarId|eventId:n" entry each
 * ([EventDownloadStrikes]), forgotten when the event downloads, dropped for an event its calendar's next complete
 * listing no longer has, and for a calendar the account no longer syncs ([retainCalendars]).
 *
 * From the third failure on, a lasting notice names the calendars of such events ([givenUp], [notice]), built like the
 * notice of refused event deletions (EventDeletionFailures, owner 2026-11-23): with Android's automatic sync on, its own
 * retries of the failed runs use the three up within minutes, and then only the log would say that the phone is missing
 * an event or shows an older version of it. It is posted once, brought up to date while shown, and withdrawn once no
 * such event is left; what it named is kept under event_download_noticed_<account> ([noticedIds]). Pure apart from the
 * preferences, so it is tested without a device.
 */
internal object EventDownloadFailures {

    /** How many syncs one event that cannot be downloaded fails, at most: as many as a refused deletion. */
    const val MAX_REPORTED = EventDeletionFailures.MAX_REPORTED_REFUSALS

    /** Proton's "does not exist" Code, with HTTP 422 (Proton Calendar for Android: ApiResponseCode.DOES_NOT_EXIST). */
    const val CODE_DOES_NOT_EXIST = 2501

    /**
     * The reason a run records for an event of calendar [calendarId] that could not be written to the phone. Nothing of
     * the event is in it; the calendar is named by the start of its id, as the other calendar reasons name it. It names
     * no network cause or status, so the failure shows the unexpected-error text.
     */
    fun writeReason(calendarId: String): String =
        "An event of calendar '${calendarId.take(8)}' could not be written to this phone"

    /**
     * The reason a run records for an event of calendar [calendarId] whose GET failed: with Proton's HTTP status
     * [httpCode] where it answered, which picks the text shown; an exception's network cause is added by the recording
     * itself (NetworkCause.describe).
     */
    fun getReason(calendarId: String, httpCode: Int?): String =
        "An event of calendar '${calendarId.take(8)}' could not be downloaded" + (if (httpCode != null) ": HTTP $httpCode" else "")

    /** One event whose GET failed: Proton's HTTP status and Code where it answered, else the exception. */
    class FailedGet(val eventId: String, val httpCode: Int?, val protonCode: Int?, val cause: Throwable?)

    /** What a failed GET means for the run. */
    enum class GetFailure { GONE, TRANSIENT, REFUSED }

    /** Whether Proton's answer says the event does not exist (any longer). */
    fun isGone(httpCode: Int?, protonCode: Int?): Boolean =
        httpCode == 404 || (httpCode == 422 && protonCode == CODE_DOES_NOT_EXIST)

    /**
     * What [failure] means for the run, [thrown] being how many GETs of the same calendar's fetch threw (no answer from
     * Proton) in all. A GET that threw is passing, as a deletion that threw is (EventDeletionFailures): it fails every run
     * and counts nothing, so a fault of the app or of the session that breaks every GET (a field of Proton's answer the
     * app cannot read, say) keeps the calendar's cursor unsaved and fails each sync until it is gone, instead of giving
     * every event up after three runs. Only one that is the only GET of its fetch that threw, and has no network cause,
     * is counted like a refusal: one event whose answer never reads would otherwise fail every sync. Proton's "human
     * verification required" (422 with Code 9001) is about the session, as the other passing statuses are.
     */
    fun classify(failure: FailedGet, thrown: Int): GetFailure = when {
        isGone(failure.httpCode, failure.protonCode) -> GetFailure.GONE
        failure.httpCode == null ->
            if (thrown == 1 && NetworkCause.of(failure.cause) == null) GetFailure.REFUSED else GetFailure.TRANSIENT
        failure.httpCode == 422 && failure.protonCode == ProtonApiError.CODE_HUMAN_VERIFICATION -> GetFailure.TRANSIENT
        ContactUploadRefusals.isTransientHttp(failure.httpCode) -> GetFailure.TRANSIENT
        else -> GetFailure.REFUSED
    }

    /** Whether a counted failure fails its run: [strikes], this one included, is one of the first [MAX_REPORTED]. */
    fun failsRun(strikes: Int): Boolean = strikes in 1..MAX_REPORTED

    /** Set only by the debug build's download-fault fixture (CalendarDownloadDebug): the Proton event whose writes fail. */
    @Volatile var debugFailEventId: String? = null

    /** Throws as a refused write would, for the event the download-fault fixture names ([debugFailEventId]). */
    fun throwIfDebugFault(eventId: String) {
        if (debugFailEventId == eventId) throw IllegalStateException("download-fault fixture: this event's write is made to fail")
    }

    /**
     * Whether [id] can be stored. Proton's ids are base64 and hold none of these characters; one that did could not be
     * stored, so each of its failures counts as its first and fails its run.
     */
    fun countable(id: String): Boolean = id.isNotEmpty() && id.none { it == ',' || it == '|' || it == ':' || it.isWhitespace() }

    // ---- Stored per account (the key suffix keeps account renames working) ---------------------------------------

    /** "cal|abc:1,cal|def:2" to {(cal, abc): 1, (cal, def): 2}; anything unreadable is dropped. */
    fun parse(raw: String?): Map<Pair<String, String>, Int> =
        raw.orEmpty().split(',').mapNotNull { entry ->
            val colon = entry.lastIndexOf(':')
            val bar = entry.indexOf('|')
            if (colon <= 0 || bar <= 0 || bar >= colon - 1) return@mapNotNull null
            val n = entry.substring(colon + 1).trim().toIntOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
            (entry.substring(0, bar).trim() to entry.substring(bar + 1, colon).trim()) to n
        }.toMap()

    fun format(strikes: Map<Pair<String, String>, Int>): String =
        strikes.entries.sortedWith(compareBy({ it.key.first }, { it.key.second }))
            .joinToString(",") { "${it.key.first}|${it.key.second}:${it.value}" }

    /** The counts of calendar [calendarId] of [accountName]: event id to failures. */
    @Synchronized
    fun strikesOf(prefs: SharedPreferences, accountName: String, calendarId: String): Map<String, Int> =
        parse(prefs.getString(SyncPreferences.eventDownloadStrikesKey(accountName), null))
            .filterKeys { it.first == calendarId }.mapKeys { it.key.second }

    /**
     * Store [strikes] as the counts of calendar [calendarId], leaving every other calendar's as it is: the calendars of an
     * account sync in parallel, so the whole list is read and written under this object's lock. Writes nothing when
     * nothing changes; removes the key once it is empty.
     */
    @Synchronized
    fun store(prefs: SharedPreferences, accountName: String, calendarId: String, strikes: Map<String, Int>) {
        val key = SyncPreferences.eventDownloadStrikesKey(accountName)
        val all = parse(prefs.getString(key, null))
        val next = all.filterKeys { it.first != calendarId } +
            strikes.filter { (id, n) -> n > 0 && countable(id) && countable(calendarId) }.mapKeys { calendarId to it.key }
        if (next == all) return
        if (next.isEmpty()) prefs.edit().remove(key).apply() else prefs.edit().putString(key, format(next)).apply()
    }

    /**
     * Keep only the counts of the calendars in [calendarIds], the ones the account syncs (2.2.10, B-017): a calendar removed
     * on Proton, or a subscribed one while "Include external calendars" is off, never syncs again, so its counts would keep
     * the lasting notice up for ever. Writes nothing when none goes.
     */
    @Synchronized
    fun retainCalendars(prefs: SharedPreferences, accountName: String, calendarIds: Set<String>) {
        val key = SyncPreferences.eventDownloadStrikesKey(accountName)
        val all = parse(prefs.getString(key, null) ?: return)
        val kept = all.filterKeys { it.first in calendarIds }
        if (kept.size == all.size) return
        if (kept.isEmpty()) prefs.edit().remove(key).apply() else prefs.edit().putString(key, format(kept)).apply()
    }

    // ---- The lasting notice (CalendarSyncAdapter.noticeUndownloadedEvents, 2.2.10, B-017) -------------------------

    /** How the notice keeps one event: "calendarId|eventId", the counts' own key. */
    fun noticeKey(calendarId: String, eventId: String): String = "$calendarId|$eventId"

    /** The calendar a [noticeKey] names. */
    fun calendarOf(noticeKey: String): String = noticeKey.substringBefore('|')

    /**
     * The events counted [MAX_REPORTED] times or more ([noticeKey]s), which the lasting notice names by their calendars
     * until each comes down, Proton no longer lists it, or its calendar is no longer synced. From the third failure on, as
     * the refused deletions' notice: the third is the last run that fails for the event, so the notice is up before the
     * runs stop saying so.
     */
    @Synchronized
    fun givenUp(prefs: SharedPreferences, accountName: String): Set<String> =
        parse(prefs.getString(SyncPreferences.eventDownloadStrikesKey(accountName), null))
            .filterValues { it >= MAX_REPORTED }.keys.mapTo(java.util.TreeSet()) { noticeKey(it.first, it.second) }

    /**
     * What becomes of the lasting notice after a calendar sync: the contacts' rule itself (ContactDeletionFailures
     * .noticeOf), with [noticed] the events it named when a sync last settled it ([noticedIds]) and [now] those given up at
     * the end of this one ([givenUp]). Posted when one joined; brought up to date when one left while it is still up
     * ([shown], asked only then); withdrawn once none is left; otherwise left as it is.
     */
    fun notice(noticed: Set<String>, now: Set<String>, shown: () -> Boolean): ContactDeletionFailures.Notice =
        ContactDeletionFailures.noticeOf(noticed, now, shown)

    /**
     * The calendars [now] names, each once, in the order of [order] (the account's calendars as Proton lists them), and
     * one [order] does not have last, by its id.
     */
    fun calendarsOf(now: Set<String>, order: List<String>): List<String> {
        val ids = now.mapTo(LinkedHashSet()) { calendarOf(it) }
        return order.filter { it in ids } + ids.filter { it !in order }.sorted()
    }

    /** The events the lasting notice named when a sync last settled it ([rememberNoticed]). */
    fun noticedIds(prefs: SharedPreferences, accountName: String): Set<String> =
        prefs.getString(SyncPreferences.eventDownloadNoticedKey(accountName), null).orEmpty()
            .split(',').map { it.trim() }.filter { it.contains('|') }.toSet()

    /**
     * Keep [now] as what the notice names, after every settling, whatever it decided: an event that left is no longer
     * named, and a notice the user dismissed is not brought back. Writes nothing when that is unchanged.
     */
    fun rememberNoticed(prefs: SharedPreferences, accountName: String, now: Set<String>) {
        if (noticedIds(prefs, accountName) == now) return
        val key = SyncPreferences.eventDownloadNoticedKey(accountName)
        if (now.isEmpty()) prefs.edit().remove(key).apply()
        else prefs.edit().putString(key, now.sorted().joinToString(",")).apply()
    }

    /**
     * Forget what the notice named, so the next calendar sync posts it again: for an account rename, which takes the notice
     * down (its id is built from the account name) while the counts move to the new name (ProtonSyncApp).
     */
    fun forgetNoticed(prefs: SharedPreferences, accountName: String) {
        prefs.edit().remove(SyncPreferences.eventDownloadNoticedKey(accountName)).apply()
    }
}

/**
 * One calendar's download counts during one run ([EventDownloadFailures]): read once when the run starts, kept in memory
 * while its events are applied, written once at the end ([save]). One calendar's events are applied in turn; the lock
 * only guards against a caller that does not.
 *
 * With them the series of the calendar whose own exclusions the bulk-deletion restore kept while it downloads them again
 * ([AwaitedSeries], 2.2.10, review finding R7-CALDL-REV-1): one that came down ([succeeded]) is no longer awaited, nor
 * one a whole listing of the calendar no longer has ([save]). [wholeListing]: whether this run's listing is the
 * calendar's whole one, the flat path's or the windowed path's all-time list (CalendarSyncAdapter.downloadStrikesOf); the
 * windowed path lists only the window when the calendar has no mappings (its first run after the restore), and a series
 * outside the window is not gone from Proton. The counts keep their own rule: [save]'s listing drops theirs whatever it is.
 */
internal class EventDownloadStrikes(
    private val prefs: SharedPreferences,
    private val accountName: String,
    private val calendarId: String,
    private val wholeListing: Boolean
) {
    /**
     * Counts whose run hands [save] a listing that is whole or none (null): the repair's own pass and the tests. A
     * constructor of its own rather than a default value, whose call through the synthetic constructor grew the suspend
     * function that makes the repair's pass.
     */
    constructor(prefs: SharedPreferences, accountName: String, calendarId: String) : this(prefs, accountName, calendarId, true)

    private val counts: MutableMap<String, Int> = HashMap(EventDownloadFailures.strikesOf(prefs, accountName, calendarId))
    private var changed = false

    /** Told each event that came down ([succeeded]), for this run's upload (CalendarRunNotes.taken, 2.2.10, round 11). */
    var onTaken: ((String) -> Unit)? = null

    /** The series the restore awaits in this calendar ([AwaitedSeries]), and those this run settled ([save] drops them). */
    private val awaited: MutableSet<String> = HashSet(AwaitedSeries.of(prefs, accountName, calendarId))
    private val settled: MutableSet<String> = HashSet()

    /** One more failure of [eventId], and how many it has met, this one included. */
    @Synchronized
    fun failed(eventId: String): Int {
        if (!EventDownloadFailures.countable(eventId)) return 1
        val n = (counts[eventId] ?: 0) + 1
        counts[eventId] = n
        changed = true
        return n
    }

    /**
     * [eventId] came down this run (written, or unchanged on Proton): its earlier failures no longer count, and a series
     * the restore awaited is on the phone again, its exclusions with it.
     */
    @Synchronized
    fun succeeded(eventId: String) {
        if (counts.remove(eventId) != null) changed = true
        if (awaited.remove(eventId)) settled.add(eventId)
        onTaken?.invoke(eventId)
    }

    /** The counts as they stand, for the log and the tests. */
    @Synchronized
    fun snapshot(): Map<String, Int> = HashMap(counts)

    /** The series the restore still awaits in this calendar as they stand, for the tests. */
    @Synchronized
    fun awaitedSnapshot(): Set<String> = HashSet(awaited)

    /**
     * Write the counts back, without the events Proton no longer lists in this calendar ([knownIds]: this run's complete
     * listing, null when it was not complete), and drop the awaited series that came down or that the listing no longer
     * has, the latter only from a whole listing ([wholeListing]). Writes nothing when nothing changed.
     */
    @Synchronized
    fun save(knownIds: Set<String>?) {
        if (knownIds != null && counts.keys.retainAll(knownIds)) changed = true
        if (knownIds != null && wholeListing) awaited.filterTo(settled) { it !in knownIds }
        if (settled.isNotEmpty()) {
            AwaitedSeries.drop(prefs, accountName, calendarId, settled)
            awaited.removeAll(settled)
            settled.clear()
        }
        if (!changed) return
        EventDownloadFailures.store(prefs, accountName, calendarId, counts)
        changed = false
    }
}
