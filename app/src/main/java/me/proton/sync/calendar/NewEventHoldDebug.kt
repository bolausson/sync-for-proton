package me.proton.sync.calendar

import android.accounts.Account
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import android.provider.CalendarContract
import androidx.preference.PreferenceManager
import me.proton.sync.R
import me.proton.sync.SyncLog
import me.proton.sync.SyncNotificationHelper
import me.proton.sync.calendar.NewEventHoldRules.State
import me.proton.sync.db.SyncDatabase

/**
 * Debug builds only: the event-holds verb (SyncSettingsActivity.handleDebugCommand, debug_command event_holds). Reads
 * and logs, and never sweeps, writes or sends anything: the calendar editors this phone has, then one line per held
 * series with what the next upload does with it ([NewEventHoldRules.nextUpload]), then the counts. Never a title.
 * Also the event-hold-prompt fixture ([postPromptFixture]): one made-up prompt, posted as a sync posts one, and nothing
 * else written.
 */
internal object NewEventHoldDebug {

    /**
     * The made-up account of [postPromptFixture]. An account's name is the display name its card sets, so any name
     * could be taken: the fixture is refused while an account of the app has this one (checked before posting).
     */
    const val FIXTURE_ACCOUNT = "Sync fixture"
    private const val FIXTURE_EVENT_ID = 900_000_000_001L
    private const val FIXTURE_CALENDAR_ID = 900_000_000_002L
    private const val FIXTURE_TARGET_ID = 900_000_000_003L

    suspend fun log(context: Context, account: Account, database: SyncDatabase, tag: String) {
        val editors = CalendarEditors.packages(context)
        SyncLog.i(tag, "event_holds: calendar editors on this phone: " + (editors?.sorted()?.joinToString().takeUnless { it.isNullOrEmpty() } ?: if (editors == null) "query failed" else "none"))
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val entries = NewEventHoldStore.snapshot(prefs, account.name)
        if (entries.isEmpty()) {
            SyncLog.i(tag, "event_holds: nothing waiting, kept or published for '${account.name}'")
            return
        }
        if (!NewEventHolds.hasCalendarPermission(context)) {
            SyncLog.w(tag, "event_holds: no calendar permission, so the rows of ${entries.size} entr(ies) cannot be read")
            return
        }
        val mappedCalendarIds = database.calendarSyncDao().getAllByAccount(account.name).mapNotNullTo(HashSet()) { it.androidCalendarId }
        val mappedEventIds = database.calendarEventSyncDao().androidEventIdsByAccount(account.name).toHashSet()
        val client = context.contentResolver.acquireContentProviderClient(CalendarContract.AUTHORITY)
        if (client == null) {
            SyncLog.w(tag, "event_holds: the calendar provider is not available")
            return
        }
        var promptsUp = 0
        try {
            val present = NewEventHolds.presentRows(client, account, entries.map { it.eventId })
            val prompts = NewEventHolds.prompts(context, client, account, mappedCalendarIds, mappedEventIds, entries)
                ?.associateBy { it.entry.eventId }.orEmpty()
            for (e in entries) {
                val row = present?.get(e.eventId)
                val rowState = when {
                    present == null -> "unreadable"
                    row == null -> "gone"
                    row.calendarId != e.calendarId -> "moved to calendar ${row.calendarId}"
                    !row.syncId.isNullOrBlank() -> "synced"
                    e.eventId in mappedEventIds -> "mapped"
                    row.deleted -> "tombstone"
                    else -> "present"
                }
                val calendar = NewEventHolds.calendarRow(client, account, e.calendarId)?.name ?: "?"
                val prompt = prompts[e.eventId]
                val up = SyncNotificationHelper.isNewEventHoldPromptShowing(context, account.name, e.eventId)
                if (up) promptsUp++
                SyncLog.i(
                    tag,
                    "event_holds: ${e.state.name.lowercase()} event ${e.eventId} in calendar ${e.calendarId} ('$calendar'), " +
                        "writer ${e.writer ?: "none recorded"}; row $rowState, DIRTY=${if (row?.dirty == true) 1 else 0}; " +
                        "publish ${if (prompt?.canPublish == true) "yes" else "no"}, move ${prompt?.moveTarget?.let { "'${it.name}'" } ?: "none"}, " +
                        "prompt ${if (up) "showing" else "not showing"}; " +
                        "next upload: ${NewEventHoldRules.nextUpload(e, present, mappedEventIds)}"
                )
            }
        } finally {
            client.close()
        }
        SyncLog.i(
            tag,
            "event_holds: ${entries.count { it.state == State.WAITING }} waiting, ${entries.count { it.state == State.KEPT }} kept, " +
                "${entries.count { it.state == State.PUBLISHED }} published (until uploaded) for '${account.name}'; " +
                "$promptsUp prompt(s) on screen (at most ${NewEventHoldRules.MAX_PROMPTS}), the summary of the rest " +
                if (SyncNotificationHelper.isNewEventHoldSummaryShowing(context, account.name)) "showing" else "not showing"
        )
    }

    /**
     * Debug builds only: the event-hold-prompt verb. Posts the prompt about a new event in a shared calendar through
     * SyncNotificationHelper.showNewEventHoldPrompt, as a sync does, for a made-up series of [FIXTURE_ACCOUNT], in [lang]
     * (one of the app's languages; null: the app's language, as a sync posts it, which is the phone's while the Language
     * row is Auto and on Android 12 and older), silent, with Move unless [move] is false and Publish unless [publish] is
     * false (both from Android 12 on, as for a real prompt). Reads and writes no hold store,
     * calendar, account or Proton: a button finds nothing held for the account (NOT_WAITING) and takes the prompt down,
     * and a tap opens the settings screen without a dialog, since no account has the name: refused while one has it.
     */
    fun postPromptFixture(context: Context, lang: String?, move: Boolean, publish: Boolean, tag: String) {
        val app = context.applicationContext
        // A renamed account can be called anything: under a real account's name a press would read its holds.
        if (android.accounts.AccountManager.get(app).getAccountsByType(me.proton.sync.ProtonSyncApp.ACCOUNT_TYPE)
                .any { it.name == FIXTURE_ACCOUNT }
        ) {
            SyncLog.w(tag, "event_hold_prompt_fixture ignored: an account of this app is named '$FIXTURE_ACCOUNT'")
            return
        }
        // The channel first, named in the app's language as a sync names it; only the prompt's texts follow [lang].
        SyncNotificationHelper.ensureAlertsChannel(app)
        val texts = if (lang == null) app else app.createConfigurationContext(
            Configuration(app.resources.configuration).apply { setLocales(LocaleList.forLanguageTags(lang)) }
        )
        val language = texts.getString(R.string.plural_rules_language)
        if (lang != null && language != lang) {
            SyncLog.w(tag, "event_hold_prompt_fixture ignored: '$lang' is not one of the app's languages")
            return
        }
        val prompt = NewEventHolds.Prompt(
            entry = NewEventHoldRules.Entry(
                state = State.WAITING, eventId = FIXTURE_EVENT_ID, calendarId = FIXTURE_CALENDAR_ID,
                heldAtMillis = System.currentTimeMillis(), writer = "com.example.booking", uid = null,
            ),
            title = "Team lunch",
            calendarName = "Shared team calendar",
            startMillis = null,
            endMillis = null,
            allDay = false,
            canPublish = publish,
            moveTarget = if (move) NewEventHolds.MoveTarget(FIXTURE_TARGET_ID, "My calendar", null) else null,
        )
        val shown = SyncNotificationHelper.showNewEventHoldPrompt(texts, FIXTURE_ACCOUNT, prompt, alert = false)
        val unlockFirst = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        val labels = listOfNotNull(
            R.string.notification_new_event_hold_move.takeIf { move && unlockFirst },
            R.string.notification_new_event_hold_keep,
            R.string.notification_new_event_hold_publish.takeIf { publish && unlockFirst },
        ).joinToString(" | ") { texts.getString(it) }
        SyncLog.i(tag, "event_hold_prompt_fixture: " + (if (shown) "posted" else "NOT posted (notifications or the alerts channel off)") + " in $language: $labels")
    }

    /** Takes the fixture's prompt down (event-hold-prompt clear). */
    fun clearPromptFixture(context: Context) =
        SyncNotificationHelper.cancelNewEventHoldPrompt(context.applicationContext, FIXTURE_ACCOUNT, FIXTURE_EVENT_ID)
}
