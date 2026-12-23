package me.proton.sync.contacts

import android.content.SharedPreferences
import me.proton.sync.SyncPreferences
import me.proton.sync.db.entities.ContactSyncEntity

/**
 * A contact Proton answers with a server error each time the download asks for it (2.2.12). Since 2.2.10 such an answer
 * fails the run, as one about the connection does (ContactsSyncAdapter.noteNotFetched), so one contact Proton cannot give
 * for good made every contacts sync report a failure, though all others were fine.
 *
 * Now such an answer counts a strike, and the third gives the contact up: from then on a lasting notice names it instead of
 * the run failing ([givenUp], ContactsSyncAdapter.settleUnreadContacts). It is asked for at every sync all the same, and its
 * count and its place in the notice go once it comes down or is no longer wanted. Two answers count twice only some time
 * apart: Android's own retries would use the three up in minutes, while Proton is down for a moment.
 *
 * Several at once can be Proton's trouble and not the contacts': its list of them can come down while it gives none of the
 * contacts. So they count only while they are few in the address book ([Asked], [spacing]), and where Proton gave
 * hardly any other contact in the same run, only half a day apart, a day in all: once all others are on the phone, those it
 * cannot give are all that is asked for. One beside an answer about the connection or the session counts nothing.
 *
 * Kept per account under contact_read_strikes_<account>, one "time:count:protonId" entry each. Pure apart from the
 * preferences.
 */
internal object ContactReadFailures {

    /** The strike that gives a contact up. */
    const val GIVE_UP_AT = ContactUploadRefusals.MAX_ATTEMPTS

    /** How far apart two answers are to count as two. */
    const val SPACING_MS = 60 * 60 * 1000L

    /** The same for several contacts at once that are most of what the run asked for. */
    const val SPACING_SEVERAL_MS = 12 * SPACING_MS

    /** Several contacts are few of a number when they are at most this part of it. */
    private const val FEW = 4

    /** What the failures of a run are compared with: how many contacts it [asked] for, and how many Proton [listed] in all. */
    class Asked(val asked: Int, val listed: Int)

    /**
     * How far apart the answers of [open] contacts at once count, of [unread] with those given up before; null: not at all, they
     * are too many of the address book.
     */
    private fun spacing(open: Int, unread: Int, of: Asked): Long? = when {
        open <= 1 -> SPACING_MS
        unread * FEW > of.listed -> null
        unread * FEW <= of.asked -> SPACING_MS
        else -> SPACING_SEVERAL_MS
    }

    /** How often something failed so, and when the last one that counted was. */
    data class Strikes(val count: Int, val at: Long) {
        val givenUp: Boolean get() = count >= GIVE_UP_AT
    }

    /** One more failure at [now], after [before], counted when [spacing] later. A clock set back since counts it too. */
    fun struck(before: Strikes?, now: Long, spacing: Long = SPACING_MS): Strikes =
        if (before != null && now - before.at in 0 until spacing) before else Strikes((before?.count ?: 0) + 1, now)

    /** What a run leaves: the [counts], and the HTTP status that fails it, null when nothing does. */
    class Outcome(val counts: Map<String, Strikes>, val failsWith: Int?)

    /**
     * The end of a run's reads: [before] the counts kept, [unread] each contact that did not come down for an answer about
     * the connection, the session or Proton's server (ContactUploadRefusals.isTransient), with its HTTP status, [of] what the run
     * asked for in all.
     */
    fun settle(before: Map<String, Strikes>, unread: Map<String, Int>, of: Asked, now: Long): Outcome {
        val kept = before.filterKeys { it in unread }
        val open = unread.keys.filter { kept[it]?.givenUp != true }
        val spacing = if (unread.values.all(::isServerError)) spacing(open.size, unread.size, of) else null
        val counts = if (spacing == null) kept else kept + open.associateWith { struck(kept[it], now, spacing) }
        val failing = unread.entries.firstOrNull { (id, code) -> !isServerError(code) || counts[id]?.givenUp != true }
        return Outcome(counts, failing?.value)
    }

    fun isServerError(httpCode: Int): Boolean = httpCode >= 500

    /** What the notice says the phone has of a contact given up, by its record [mapping] and Proton's [modifyTime]. */
    enum class OnPhone {
        MISSING,
        OLDER,
        /** Proton's version: it was asked for only to be looked at again (a contact rule, the name setting). */
        CURRENT;

        companion object {
            fun of(mapping: ContactSyncEntity?, modifyTime: Long): OnPhone = when {
                mapping?.androidRawContactId == null -> MISSING
                mapping.lastModified < modifyTime -> OLDER
                else -> CURRENT
            }
        }
    }

    // ---- Stored per account (the key suffix keeps account renames working) ---------------------------------------

    fun parse(entries: Set<String>?): Map<String, Strikes> = entries.orEmpty().mapNotNull { entry ->
        val parts = entry.split(':', limit = 3).takeIf { it.size == 3 && it[2].isNotEmpty() } ?: return@mapNotNull null
        val at = parts[0].toLongOrNull() ?: return@mapNotNull null
        val count = parts[1].toIntOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
        parts[2] to Strikes(count, at)
    }.toMap()

    fun format(counts: Map<String, Strikes>): Set<String> = counts.mapTo(HashSet()) { (id, s) -> "${s.at}:${s.count}:$id" }

    fun counts(prefs: SharedPreferences, accountName: String): Map<String, Strikes> =
        parse(prefs.getStringSet(SyncPreferences.contactReadStrikesKey(accountName), null))

    /** Writes nothing when nothing changes. */
    fun store(prefs: SharedPreferences, accountName: String, counts: Map<String, Strikes>) {
        if (counts(prefs, accountName) == counts) return
        val key = SyncPreferences.contactReadStrikesKey(accountName)
        if (counts.isEmpty()) prefs.edit().remove(key).apply() else prefs.edit().putStringSet(key, format(counts)).apply()
    }

    /** The contacts (Proton ids) the lasting notice names. */
    fun givenUp(counts: Map<String, Strikes>): Set<String> = counts.filterValues { it.givenUp }.keys

    /** Those it named when a sync last settled it, as the other lasting notices keep theirs (ContactDeletionFailures.noticeOf). */
    fun noticedIds(prefs: SharedPreferences, accountName: String): Set<String> =
        prefs.getStringSet(SyncPreferences.contactReadNoticedKey(accountName), null)?.toSet().orEmpty()

    fun rememberNoticed(prefs: SharedPreferences, accountName: String, now: Set<String>) {
        if (noticedIds(prefs, accountName) == now) return
        if (now.isEmpty()) forgetNoticed(prefs, accountName)
        else prefs.edit().putStringSet(SyncPreferences.contactReadNoticedKey(accountName), now.toSet()).apply()
    }

    /** The notice was taken down (an account rename, the contacts taken off the phone): the next sync posts it again. */
    fun forgetNoticed(prefs: SharedPreferences, accountName: String) {
        prefs.edit().remove(SyncPreferences.contactReadNoticedKey(accountName)).apply()
    }

    // ---- The one-time re-sign (ContactCardResignPass) ------------------------------------------------------------

    /**
     * Whether a server error that stopped the one-time re-sign at [now] fails its run. It reads every contact, so the one
     * Proton cannot give stopped it at every sync, each of which then failed. Its third such stop in a row, spaced as above,
     * and those after it are only logged: the sync itself went through, and nothing is missing on the phone.
     */
    fun resignStopFailsRun(prefs: SharedPreferences, accountName: String, now: Long): Boolean {
        val key = SyncPreferences.contactCardResignStopsKey(accountName)
        val before = parse(prefs.getStringSet(key, null))[RESIGN]
        val strikes = struck(before, now)
        if (strikes != before) prefs.edit().putStringSet(key, format(mapOf(RESIGN to strikes))).apply()
        return !strikes.givenUp
    }

    /** The re-sign got through a run: its next stop is a first one again. */
    fun resignWentThrough(prefs: SharedPreferences, accountName: String) {
        val key = SyncPreferences.contactCardResignStopsKey(accountName)
        if (prefs.contains(key)) prefs.edit().remove(key).apply()
    }

    private const val RESIGN = "resign"
}
