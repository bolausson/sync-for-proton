package me.proton.sync.calendar

import android.accounts.Account
import android.accounts.AccountManager
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Color
import android.provider.CalendarContract
import androidx.preference.PreferenceManager
import dagger.hilt.android.EntryPointAccessors
import me.proton.sync.ProtonSyncApp
import me.proton.sync.SyncConstants
import me.proton.sync.SyncLog
import me.proton.sync.SyncPreferences
import me.proton.sync.SyncScheduling
import me.proton.sync.backup.BackupDependenciesEntryPoint
import me.proton.sync.db.daos.CalendarEventSyncDao
import java.time.LocalDateTime
import java.time.Year

/**
 * The time-zone debug commands (tz_* and retime_*), reached only from SyncSettingsActivity.handleDebugCommand,
 * which refuses everything in a release build. Each logs under "DebugCommand". Call the suspend ones and
 * [probe] off the main thread.
 */
internal object TimeZoneDebugCommands {
    private const val TAG = "DebugCommand"

    /** tz_info: what the phone's tz data is, what the switch and the notice say, and each account's pass state. */
    suspend fun info(context: Context, dao: CalendarEventSyncDao) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        // ICU's version is java.time's on Android: libcore registers one provider, IcuZoneRulesProvider, which
        // reports exactly this (ZoneRulesProvider itself is not in the public SDK).
        val icu = TimeZoneRuleSource.phoneTzdataVersion()
        val displayed = TimeZoneRuleSource.displayedTzdataVersion(prefs)
        val year = Year.now().value
        val outdated = TzDataFreshness.isOutdated(displayed, year)
        SyncLog.i(
            TAG,
            "tz_info: tz data $icu (ICU, which java.time reads), judged ${displayed ?: "unknown"}" +
                (if (displayed != icu) " (debug override)" else "") +
                ": outdated=$outdated (data year ${TzDataFreshness.year(displayed)}, clock year $year, floor ${TzDataFreshness.FLOOR_YEAR})"
        )
        val snapshot = TimeZoneRuleSource.snapshot(context)
        SyncLog.i(
            TAG,
            "tz_info: online time zone updates ${if (snapshot.online) "on" else "off"}; notice answer " +
                "${prefs.getString(SyncPreferences.KEY_TZ_OUTDATED_NOTICE_ANSWER, null) ?: "none"}, last shown " +
                "${prefs.getLong(SyncPreferences.KEY_TZ_OUTDATED_NOTICE_LAST_SHOWN_MS, 0L)}; ical4j updater " +
                "${IcalTimeZoneUpdates.PROPERTY}=${System.getProperty(IcalTimeZoneUpdates.PROPERTY)}"
        )
        SyncLog.i(TAG, "tz_info: re-time identity now ${TimeZoneRuleSource.retimeIdentity(context, snapshot)}")
        for (account in AccountManager.get(context).getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE)) {
            val stored = prefs.getString(SyncPreferences.timeZoneRetimeKey(account.name), null)
            val tagged = dao.countWithSyncTag(account.name, EventRetimePlanner.RETIME_TAG)
            SyncLog.i(TAG, "tz_info: '${account.name}': checked for ${stored ?: "never"}, $tagged event(s) waiting to be re-timed")
        }
        val online = TimeZoneRuleSource.online
        SyncLog.i(
            TAG,
            "tz_info: tzurl.org release last seen ${prefs.getString(SyncPreferences.KEY_TZURL_SEEN_VERSION, null) ?: "none"}; " +
                "this run: ${online.snapshot().ifEmpty { mapOf("-" to "nothing fetched") }}" +
                (online.stopReason?.let { "; stopped: $it" } ?: "")
        )
    }

    /**
     * tz_probe (extras tzid, and local as yyyyMMddTHHmmss): the instant one local time gets under the phone's
     * rules and, in ON mode, the online rules, and the columns the download would write for it as a one-off
     * event and as a series. May fetch from tzurl.org in ON mode, like a sync would: never on the main thread.
     */
    fun probe(context: Context, tzid: String, localText: String) {
        val local = try {
            LocalDateTime.parse(localText, IcalTimeValues.LOCAL_FORMAT)
        } catch (_: Exception) {
            SyncLog.w(TAG, "tz_probe ignored: '$localText' is not yyyyMMddTHHmmss")
            return
        }
        val zone = EventZones.resolve(tzid)
        if (zone == null) {
            SyncLog.w(TAG, "tz_probe: '$tzid' is not a zone this phone knows: the download keeps ical4j's times for it")
            return
        }
        val snapshot = TimeZoneRuleSource.snapshot(context)
        val phone = LocalTimes.toInstant(local, zone.zone.rules)
        // A series reads a wall time that occurs twice as the provider expands it: the later instant.
        val series = LocalTimes.toInstant(local, zone.zone.rules, providerExpands = true)
        val onlineRules = snapshot.onlineFor(zone.zone, local.year)
        val online = onlineRules?.let { LocalTimes.toInstant(local, it) }
        val standalone = online ?: phone
        SyncLog.i(
            TAG,
            "tz_probe $tzid $localText (column ${zone.columnId}): phone rules ${phone} (${zone.zone.rules.getOffset(phone)}); " +
                "online ${online?.let { "$it (${onlineRules.getOffset(it)})" } ?: if (snapshot.online) "not used" else "off"}; " +
                "one-off event DTSTART=${standalone.toEpochMilli()}, series DTSTART=${series.toEpochMilli()}"
        )
    }

    /**
     * tz_resolve (extra ids: a comma list, or "all"): the zone [ICalUtils.normalizeTimezone] sends Proton for each id,
     * beside ICU's canonical id. "all" walks every zone id this phone's ICU knows and lists the geographic ones (with a
     * slash, not Etc/ or SystemV/) that would go up as UTC. Reads and writes nothing, sends nothing.
     */
    fun resolveIds(idsArg: String) {
        if (idsArg.equals("all", ignoreCase = true)) {
            val all = android.icu.util.TimeZone.getAvailableIDs()
            val geographic = all.filter { it.contains('/') && !it.startsWith("Etc/") && !it.startsWith("SystemV/") }
            val utc = geographic.filter { ICalUtils.normalizeTimezone(it) == "UTC" }
            SyncLog.i(
                TAG,
                "tz_resolve all: ${all.size} ids, ${geographic.size} geographic, ${utc.size} of them go up as UTC" +
                    if (utc.isEmpty()) "" else ": " + utc.joinToString(",")
            )
            return
        }
        for (id in idsArg.split(',').map { it.trim() }.filter { it.isNotEmpty() }) {
            val canonical = try { android.icu.util.TimeZone.getCanonicalID(id) } catch (_: Throwable) { null }
            SyncLog.i(TAG, "tz_resolve $id: ICU canonical ${canonical ?: "unknown"}, sent as ${ICalUtils.normalizeTimezone(id)}")
        }
    }

    /** retime_check: the pass's decisions now, without writing anything. */
    suspend fun retimeCheck(context: Context, account: Account, dao: CalendarEventSyncDao) {
        val client = context.contentResolver.acquireContentProviderClient(CalendarContract.AUTHORITY)
        if (client == null) {
            SyncLog.w(TAG, "retime check: the calendar provider is not available")
            return
        }
        client.use { provider ->
            val outcome = EventRetimePass.evaluate(
                context, provider, account, dao.getAllMappedByAccount(account.name), TimeZoneRuleSource.snapshot(context)
            )
            SyncLog.i(TAG, "retime check '${account.name}' (nothing written): ${outcome.summary}")
            outcome.decisions.groupBy { it.verdict }.forEach { (verdict, ds) ->
                if (verdict == EventRetimePlanner.Verdict.CONSISTENT || verdict == EventRetimePlanner.Verdict.GONE) return@forEach
                SyncLog.i(TAG, "retime check: ${verdict.name.lowercase()}: " + ds.take(8).joinToString(", ") {
                    "${it.mapping.androidEventId}${if (it.reason.isNotEmpty()) " (${it.reason}${it.deltaMinutes?.let { d -> " ${d}min" } ?: ""})" else ""}"
                } + if (ds.size > 8) " and ${ds.size - 8} more" else "")
            }
        }
    }

    /** retime_run: forget that the account was checked and ask for a calendar sync, which runs the pass. */
    fun retimeRun(context: Context, account: Account) {
        PreferenceManager.getDefaultSharedPreferences(context).edit()
            .remove(SyncPreferences.timeZoneRetimeKey(account.name)).apply()
        ContentResolver.requestSync(account, SyncConstants.AUTHORITY_CALENDAR, SyncScheduling.userSyncExtras(context, account.name))
        SyncLog.i(TAG, "retime run '${account.name}': calendar sync requested; the pass runs at its start")
    }

    /** The modes [retimeFixture] takes (the retime_fixture debug command's mode extra); anything else, or none, is "clean". */
    private val RETIME_FIXTURE_MODES = setOf("clean", "dirty", "edited", "noreminders", "guest", "answer", "color")

    /** The made-up guest the "guest" mode of [retimeFixture] adds (example.test: no mail can reach it). */
    private const val FIXTURE_GUEST = "sfp-guest-probe@example.test"

    /**
     * retime_fixture (extras event_id, minutes, mode = clean | dirty | edited | noreminders | guest): make one of this
     * account's synced rows look stored with other rules. Its start (and end) move by [minutes] through the sync-adapter
     * URI and its mapping's baseline (fingerprint and time record) is re-taken, as if the download had written it so.
     * "dirty" then adds a reminder and "edited" changes the title, both through the normal URI as a user would.
     * Then retime_run: clean is downloaded again; dirty is only marked, its upload sends Proton's own
     * time text with the reminder, and it is downloaded again at the following sync; edited is marked the same
     * way, its upload sends the new title with Proton's own time text, and it is downloaded again afterwards.
     * Since 2.2.10, with 0 minutes, two more user edits for the device checks: "noreminders" removes every reminder of the
     * event (B-035: the upload sends "no reminders", and the calendar's defaults must not come back), and "guest" adds
     * the made-up guest [FIXTURE_GUEST] (GuestBaseline: with a change on Proton made before the next sync, that sync asks
     * which version to keep instead of writing Proton's guest list over it). Both through the normal URI as a calendar
     * app writes them, which marks the event for upload. And two for this member's own part (PersonalBaseline, the second
     * 2.2.10 round): "answer" changes this account's own answer on an invitation (accepted, or tentative when it already
     * is, on the attendee row of one of its addresses, as a calendar app answers), so only the answer goes up and Proton
     * keeps this member's reminders and colour; "color" gives the event the next of Proton's colours, so an invitation sends
     * that colour with Proton's own reminders. Never for a row deleted on this phone whose deletion waits to go up: the
     * start moved alone, as such a row's write takes it, had the provider give the deleted event an occurrence again. A
     * write that changed nothing (the row changed since its read, holds a value the write cannot carry back, or has no
     * start) is logged as not written, and nothing else changes: no baseline, no edit of the mode (review finding
     * R7-CALDL-REV-4: through it the fixture re-baselined the row and made the mode's edit all the same).
     */
    suspend fun retimeFixture(
        context: Context,
        account: Account,
        dao: CalendarEventSyncDao,
        eventId: Long,
        minutes: Int,
        requestedMode: String?
    ) {
        val mode = requestedMode?.takeIf { it in RETIME_FIXTURE_MODES } ?: "clean"
        val mapping = dao.getByAndroidId(account.name, eventId)
        if (mapping == null) {
            SyncLog.w(TAG, "retime_fixture ignored: row $eventId has no mapping on '${account.name}'")
            return
        }
        val resolver = context.contentResolver
        if (CalendarDownloadDebug.deletedOnPhone(resolver, eventId)) {
            SyncLog.w(TAG, "retime_fixture ignored: row $eventId is deleted on this phone, its deletion waiting to go up")
            return
        }
        // An event a calendar app saved in a shape the provider's clean-up leaves without a length gets it as Android keeps
        // it first (SeriesLengths, 2.2.10): the write below is the sync adapter's, which the provider tidies so.
        SeriesLengths.passRows(resolver, account, listOf(eventId)).takeIf { it.eventful }
            ?.let { SyncLog.i(TAG, "retime_fixture: row $eventId first: ${it.summary()}") }
        val row = resolver.query(
            ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId),
            arrayOf(
                CalendarContract.Events.ACCOUNT_NAME, CalendarContract.Events.ACCOUNT_TYPE,
                CalendarContract.Events.DTSTART, CalendarContract.Events.DTEND, CalendarContract.Events.TITLE
            ),
            null, null, null
        )?.use { c ->
            if (!c.moveToFirst()) null
            else Triple(c.getString(0) to c.getString(1), c.getLong(2) to (if (c.isNull(3)) null else c.getLong(3)), c.getString(4))
        }
        if (row == null || row.first.first != account.name || row.first.second != account.type) {
            SyncLog.w(TAG, "retime_fixture ignored: row $eventId is not one of '${account.name}'s events")
            return
        }
        val shift = minutes * 60_000L
        val client = resolver.acquireContentProviderClient(CalendarContract.AUTHORITY) ?: return
        client.use { provider ->
            // Its start and end moved with the row's whole expansion set (EventExpansion, 2.2.10): the provider expands the
            // row again from this update's own values alone, and DTSTART and DTEND alone made a series one occurrence. A
            // row read deleted gets no change (its write takes the start alone, which gives the deleted event an occurrence
            // again), and the update re-checks DELETED as read (EventExpansion.checkedColumns).
            val written = EventExpansion.update(provider, account, eventId) { set ->
                if (EventExpansion.isDeleted(set)) null else EventExpansion.shifted(set, shift)
            }
            if (written == 0) {
                SyncLog.w(TAG, "retime_fixture: row $eventId not written (deleted, changed since its read, holding a value " +
                    "the write cannot carry back, or without a start); nothing else changed")
                return
            }
            val shared = EventConflictGuard.readSharedValues(provider, eventId)
            dao.setBaseline(
                account.name, mapping.protonEventId,
                shared?.let { EventConflictGuard.fingerprintOf(it) }, shared?.let { SyncedTimes.encode(it) }
            )
        }
        when (mode) {
            "dirty" -> resolver.insert(CalendarContract.Reminders.CONTENT_URI, ContentValues().apply {
                put(CalendarContract.Reminders.EVENT_ID, eventId)
                put(CalendarContract.Reminders.MINUTES, 17)
                put(CalendarContract.Reminders.METHOD, CalendarContract.Reminders.METHOD_ALERT)
            })
            "edited" -> resolver.update(
                ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId),
                ContentValues().apply { put(CalendarContract.Events.TITLE, (row.third ?: "") + " (edited)") },
                null, null
            )
            "noreminders" -> resolver.delete(
                CalendarContract.Reminders.CONTENT_URI, "${CalendarContract.Reminders.EVENT_ID} = ?", arrayOf(eventId.toString())
            )
            "guest" -> resolver.insert(CalendarContract.Attendees.CONTENT_URI, ContentValues().apply {
                put(CalendarContract.Attendees.EVENT_ID, eventId)
                put(CalendarContract.Attendees.ATTENDEE_EMAIL, FIXTURE_GUEST)
                put(CalendarContract.Attendees.ATTENDEE_RELATIONSHIP, CalendarContract.Attendees.RELATIONSHIP_ATTENDEE)
                put(CalendarContract.Attendees.ATTENDEE_TYPE, CalendarContract.Attendees.TYPE_REQUIRED)
                put(CalendarContract.Attendees.ATTENDEE_STATUS, CalendarContract.Attendees.ATTENDEE_STATUS_INVITED)
            })
            "answer" -> fixtureAnswer(context, account, eventId)
            "color" -> fixtureColor(context, eventId)
        }
        SyncLog.i(TAG, "retime_fixture: row $eventId moved by $minutes min and re-baselined ($mode); next: the retime_run debug command for '${account.name}'")
    }

    /**
     * The "answer" mode of [retimeFixture]: this account's own answer on the event changed as a calendar app answers (accepted,
     * or tentative when it already is), on the first attendee row of one of its addresses (PendingPersonalPart.ownEmails: its
     * Proton addresses as this process knows them, its calendar's owner address, the account's name), through the normal URI.
     */
    private fun fixtureAnswer(context: Context, account: Account, eventId: Long) {
        val resolver = context.contentResolver
        val owner = resolver.query(
            ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId), arrayOf(CalendarContract.Events.OWNER_ACCOUNT),
            null, null, null
        )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        val addresses = EntryPointAccessors.fromApplication(context.applicationContext, BackupDependenciesEntryPoint::class.java)
            .keyManager().getAddressEmails(account.name)
        val own = PendingPersonalPart.ownEmails(addresses, owner, account.name)
        val row = resolver.query(
            CalendarContract.Attendees.CONTENT_URI,
            arrayOf(CalendarContract.Attendees._ID, CalendarContract.Attendees.ATTENDEE_EMAIL, CalendarContract.Attendees.ATTENDEE_STATUS),
            "${CalendarContract.Attendees.EVENT_ID} = ?", arrayOf(eventId.toString()), null
        )?.use { c ->
            var found: Pair<Long, Int>? = null
            while (found == null && c.moveToNext()) {
                if (PendingPersonalPart.isOwn(c.getString(1), own)) found = c.getLong(0) to c.getInt(2)
            }
            found
        }
        if (row == null) {
            SyncLog.w(TAG, "retime_fixture answer: row $eventId has no attendee row of this account; nothing answered")
            return
        }
        val status = if (row.second == CalendarContract.Attendees.ATTENDEE_STATUS_ACCEPTED) {
            CalendarContract.Attendees.ATTENDEE_STATUS_TENTATIVE
        } else CalendarContract.Attendees.ATTENDEE_STATUS_ACCEPTED
        resolver.update(
            ContentUris.withAppendedId(CalendarContract.Attendees.CONTENT_URI, row.first),
            ContentValues().apply { put(CalendarContract.Attendees.ATTENDEE_STATUS, status) }, null, null
        )
        SyncLog.i(TAG, "retime_fixture answer: row $eventId answered " +
            (if (status == CalendarContract.Attendees.ATTENDEE_STATUS_ACCEPTED) "accepted" else "tentative") + " on this phone")
    }

    /** The "color" mode of [retimeFixture]: the event given the next of Proton's colours, through the normal URI. */
    private fun fixtureColor(context: Context, eventId: Long) {
        val resolver = context.contentResolver
        val uri = ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId)
        val now = resolver.query(uri, arrayOf(CalendarContract.Events.EVENT_COLOR), null, null, null)
            ?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getInt(0) else null }
        val palette = ProtonColors.ACCENT_HEX
        val next = palette[(palette.indexOf(now?.let { ProtonColors.nearestAccentHex(it) }) + 1) % palette.size]
        resolver.update(uri, ContentValues().apply { put(CalendarContract.Events.EVENT_COLOR, Color.parseColor(next)) }, null, null)
        SyncLog.i(TAG, "retime_fixture color: row $eventId has Proton's colour ${palette.indexOf(next) + 1} of ${palette.size} now")
    }
}
