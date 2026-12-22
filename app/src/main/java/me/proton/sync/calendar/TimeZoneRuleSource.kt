package me.proton.sync.calendar

import android.accounts.AccountManager
import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Looper
import androidx.preference.PreferenceManager
import me.proton.sync.ProtonSyncApp
import me.proton.sync.SyncConstants
import me.proton.sync.SyncLog
import me.proton.sync.SyncPreferences
import me.proton.sync.SyncScheduling
import java.time.ZoneId

/**
 * Where event times get their zone rules, app-wide: the "Update time zones online" switch, the phone's own tz
 * data, and the one process-wide [OnlineTimeZoneRules] cache.
 *
 * OFF (the default): the phone's own rules (java.time, which on Android reads the phone's ICU tz data, the
 * version [phoneTzdataVersion] reports). ON: current rules from www.tzurl.org for one-off events and an
 * override's own times, when they are newer than the phone's ([RuleSnapshot], [OnlineTimeZoneRules]).
 * ical4j's own updater is never involved: it is switched off for good at start-up ([IcalTimeZoneUpdates]).
 */
internal object TimeZoneRuleSource {
    private const val TAG = "TzRules"

    /**
     * Bumped whenever the way stored times are computed changes, so the re-time pass runs once more on every
     * phone (CalendarSyncAdapter.runRetimePass). v1 is 1.11.5's java.time download. v2 is 2.2.10's (B-016): every
     * series stores DURATION and its RDATE values as the provider reads them, so the series stored before in the old
     * shapes are downloaded again once (EventRetimePlanner, "series shape").
     */
    const val ALGORITHM_VERSION = "v2"

    /** The switch, or the default (off). A value of the wrong type reads as off (see the import guard). */
    fun isOnlineEnabled(prefs: SharedPreferences): Boolean = try {
        prefs.getBoolean(SyncPreferences.KEY_TIMEZONE_UPDATES, SyncPreferences.DEFAULT_TIMEZONE_UPDATES)
    } catch (_: ClassCastException) {
        SyncPreferences.DEFAULT_TIMEZONE_UPDATES
    }

    /**
     * The version of the tz data java.time uses on this phone, "2026c", or null when it cannot be read.
     * On Android java.time's only provider is libcore's IcuZoneRulesProvider, so ICU's version is exactly
     * the data every phone-rules time in this app is computed with. Never the files under /apex or /system:
     * an update can live under /data/misc/zoneinfo (measured on the Note 10+: files 2021a, runtime 2026c).
     */
    fun phoneTzdataVersion(): String? = try {
        android.icu.util.TimeZone.getTZDataVersion()?.trim()?.takeIf { it.isNotEmpty() }
    } catch (_: Throwable) {
        null
    }

    /**
     * The version the settings screen judges and shows: [phoneTzdataVersion], or in a DEBUG build the
     * override that the tz_warning debug command stores in its "fake" mode, so the warning can be tested on a
     * phone whose data is current. Never used for rules or for the re-time identity.
     */
    fun displayedTzdataVersion(prefs: SharedPreferences): String? {
        if (me.proton.sync.BuildConfig.DEBUG) {
            prefs.getString(SyncPreferences.KEY_DEBUG_TZDATA_VERSION_OVERRIDE, null)?.let { return it }
        }
        return phoneTzdataVersion()
    }

    @Volatile
    private var appContext: Context? = null

    /** The process-wide online cache: one attempt per zone per process, shared by download, upload and the pass. */
    val online: OnlineTimeZoneRules by lazy {
        OnlineTimeZoneRules(
            fetch = TzurlClient::fetch,
            phoneVersion = ::phoneTzdataVersion,
            phoneRules = { id -> try { ZoneId.of(id).rules } catch (_: Exception) { null } },
            canFetch = { Looper.myLooper() != Looper.getMainLooper() },
            onVersionSeen = { version -> rememberSeenVersion(version) },
            log = { SyncLog.i(TAG, it) }
        )
    }

    private fun rememberSeenVersion(version: String) {
        val ctx = appContext ?: return
        val prefs = PreferenceManager.getDefaultSharedPreferences(ctx)
        val stored = prefs.getString(SyncPreferences.KEY_TZURL_SEEN_VERSION, null)
        val newer = stored == null || (OnlineTimeZoneRules.compareVersions(version, stored) ?: 0) > 0
        if (newer) prefs.edit().putString(SyncPreferences.KEY_TZURL_SEEN_VERSION, version).apply()
    }

    /** One sync run's rules: read the switch once. */
    fun snapshot(context: Context): RuleSnapshot {
        appContext = context.applicationContext
        val on = isOnlineEnabled(PreferenceManager.getDefaultSharedPreferences(context))
        return if (on) RuleSnapshot(true, online) else RuleSnapshot.PHONE_ONLY
    }

    /**
     * What the stored event times were computed with, as one string: the algorithm, the switch, the phone's
     * tz data, and in ON mode the newest tzurl.org release seen. The re-time pass runs for an account whenever
     * its stored identity differs, which covers the upgrade, every flip of the switch, every tz data update
     * Android installs (stored instants never move by themselves) and every new tzurl release.
     */
    fun retimeIdentity(context: Context, snapshot: RuleSnapshot): String {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val base = "$ALGORITHM_VERSION|${if (snapshot.online) "on" else "off"}|${phoneTzdataVersion() ?: "unknown"}"
        return if (snapshot.online) "$base|${prefs.getString(SyncPreferences.KEY_TZURL_SEEN_VERSION, null) ?: "none"}" else base
    }

    /**
     * This process's token in the re-time bookkeeping (RetimeState): a zone is fetched at most once per process,
     * so a pass left incomplete for want of rules runs again only in another process.
     */
    val processToken: String = java.util.UUID.randomUUID().toString().replace("-", "").take(8)

    /**
     * Ask for a calendar sync of every Proton account the background rule allows, so a new rule source re-times
     * stored events soon instead of at the next scheduled sync: an ordinary request through
     * SyncScheduling.requestBackgroundSync, never manual, never expedited, and without EXTRA_USER_SYNC_NOW (the pass
     * clears the cursors of exactly the calendars it needs downloaded, durably). So nothing is asked while Android's
     * automatic sync is off, on Manual only, while an account is paused after an auth failure or while a full re-sync of
     * its calendar is being prepared (that re-sync's own calendar run follows and re-times; a contacts re-sync holds
     * nothing here). Correctness never depends on it: the pass runs at the next sync, whatever starts it. While the
     * account's calendar sync runs the request carries the [SyncConstants.EXTRA_REQUEST_ID] of
     * SyncScheduling.putRunningSyncId: Android drops a request whose extras equal a running sync's (the sync of an earlier
     * re-time request carries the same ones, SyncConstants.EXTRA_APP_REQUEST alone), and that sync took its rules before
     * the change; the requests made while it runs wait as one sync.
     */
    fun requestRetimeSyncs(context: Context, reason: String) {
        try {
            val accounts = AccountManager.get(context).getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE)
            var asked = 0
            for (account in accounts) {
                val extras = SyncScheduling.putRunningSyncId(Bundle(), account, SyncConstants.AUTHORITY_CALENDAR)
                val decision = SyncScheduling.requestBackgroundSync(
                    context, account, SyncConstants.AUTHORITY_CALENDAR, account.name, extras,
                )
                if (decision == SyncScheduling.BackgroundRequest.SEND) {
                    asked++
                } else {
                    SyncLog.i(TAG, "No re-time sync for '${account.name}': ${decision.reason("calendar")}; its next sync re-times")
                }
            }
            if (accounts.isNotEmpty()) SyncLog.i(TAG, "Calendar sync requested for $asked of ${accounts.size} account(s): $reason")
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not request the re-time sync: ${e.message}")
        }
    }

    /**
     * At app start, off the main thread: when the identity changed since the last request (an app update, a
     * tz data update), request the syncs once, so the upgrade's pass does not wait for the next schedule.
     */
    fun requestRetimeIfIdentityChanged(context: Context) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val identity = retimeIdentity(context, snapshot(context))
        if (prefs.getString(SyncPreferences.KEY_TZ_RETIME_REQUESTED_IDENTITY, null) == identity) return
        prefs.edit().putString(SyncPreferences.KEY_TZ_RETIME_REQUESTED_IDENTITY, identity).apply()
        requestRetimeSyncs(context, "event times are now computed as $identity")
    }

    /**
     * After a sync run's downloads: when they wrote one-off times with the phone's rules because the online
     * rules could not be had ([RuleSnapshot.transientFallbacks]), or used rules from an older tz release than the
     * newest seen ([RuleSnapshot.usedStaleOnlineRules]), mark the account's check incomplete, so the next process
     * runs the re-time pass again and corrects those rows once the rules can be had. Never throws.
     */
    fun noteDownloadFallbacks(context: Context, accountName: String, snapshot: RuleSnapshot) {
        try {
            val fallbacks = snapshot.transientFallbacks
            val stale = snapshot.usedStaleOnlineRules()
            if (fallbacks.isEmpty() && !stale) return
            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            val key = SyncPreferences.timeZoneRetimeKey(accountName)
            val identity = retimeIdentity(context, snapshot)
            val next = RetimeState.afterDownloadFallback(prefs.getString(key, null), identity, processToken) ?: return
            prefs.edit().putString(key, next).apply()
            SyncLog.i(TAG, "Re-time for $accountName to run again in another process: " +
                (if (fallbacks.isNotEmpty()) "the phone's rules stood in for ${fallbacks.sorted().joinToString(", ")}" else "") +
                (if (stale) "${if (fallbacks.isNotEmpty()) "; " else ""}some online rules came from an older tz release" else ""))
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not note the time zone fallbacks: ${e.message}")
        }
    }
}
