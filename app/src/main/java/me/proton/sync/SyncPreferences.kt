package me.proton.sync

import android.content.SharedPreferences

/**
 * Centralized preference key builders for sync adapter settings.
 *
 * All preference keys follow the pattern `"{type}_{accountName}"` where type
 * identifies the setting and accountName scopes it per-account. Centralizing
 * these eliminates 20+ hardcoded key strings scattered across adapters,
 * workers, settings UI, and notification helpers.
 *
 * **Critical:** These key formats must not change without migrating existing
 * user preferences — changing a key string silently resets the user's setting.
 */
object SyncPreferences {

    /** Key for the last successful sync timestamp (epoch millis). */
    fun lastSyncKey(accountName: String, syncType: String) =
        "last_${syncType}_sync_$accountName"

    /** Key for the last failed sync timestamp (epoch millis). */
    fun lastSyncFailedKey(accountName: String, syncType: String) =
        "last_${syncType}_sync_failed_$accountName"

    /** Key for the per-type sync interval (seconds as String, e.g. "3600"). */
    fun syncIntervalKey(accountName: String, syncType: String) =
        "sync_interval_${syncType}_$accountName"

    /** Key for the legacy (pre-split) sync interval before contacts/calendar were separated. */
    fun legacySyncIntervalKey(accountName: String) =
        "sync_interval_$accountName"

    /** Key for the "include external calendars" toggle. */
    fun includeExternalCalendarsKey(accountName: String) =
        "include_external_calendars_$accountName"

    /** Key for the per-type sync failure notification toggle. */
    fun notifySyncFailureKey(syncType: String, accountName: String) =
        "notify_sync_failure_${syncType}_$accountName"

    /** Key for the per-account "show ongoing notification while syncing" toggle (default: true). */
    fun notifySyncInProgressKey(accountName: String) =
        "notify_sync_in_progress_$accountName"

    /**
     * Boolean flag set to true when the user has explicitly chosen a display name for the
     * account — either at login (where the name dialog runs) or via the in-app rename
     * dialog. Used by the v1.3.97+ recovery prompt to avoid asking again after the user
     * has already picked a name (or been offered the prompt).
     */
    fun displayNameUserChosenKey(accountName: String) =
        "display_name_user_chosen_$accountName"

    /**
     * Boolean flag set to true once the v1.3.97+ recovery prompt has been shown for this
     * account. Independent of [displayNameUserChosenKey] so we can fire the prompt even
     * for legacy accounts that pre-date the user-chosen flag, and never re-fire after
     * dismissal.
     */
    fun displayNameRecoveryOfferedKey(accountName: String) =
        "display_name_recovery_offered_$accountName"

    /**
     * Stores the most recent sync error message so the red failure-date row can show
     * a friendly reason in its tap-to-explain dialog. Written alongside the
     * [lastSyncFailedKey] timestamp; never cleared on success (so the user can look back
     * at why the most recent failure happened even if the next sync recovered).
     */
    fun lastSyncErrorMsgKey(syncType: String, accountName: String) =
        "last_sync_error_msg_${syncType}_$accountName"

    /** Key for the "send email invites to attendees" toggle (default: false). */
    fun sendCalendarInvitesKey(accountName: String) =
        "send_calendar_invites_$accountName"

    /** Key for the "send update emails when event changes" toggle (default: false). */
    fun sendCalendarUpdatesKey(accountName: String) =
        "send_calendar_updates_$accountName"

    /** Key for the "send cancellation emails on event delete" toggle (default: false). */
    fun sendCalendarCancellationsKey(accountName: String) =
        "send_calendar_cancellations_$accountName"

    /** Key for the "email my answers to organizers" toggle (default: [DEFAULT_SEND_CALENDAR_REPLIES]; 2.2.13, InviteReply). */
    fun sendCalendarRepliesKey(accountName: String) =
        "send_calendar_replies_$accountName"

    /** On, unlike the other three (the owner, 2026-12-23): an answer is what the organiser asked for, and Proton web sends it too. */
    const val DEFAULT_SEND_CALENDAR_REPLIES = true

    /**
     * Key for the per-account "include event title in invite/update/cancellation
     * email subject" toggle (default: false — opt-in because mail subject lines
     * traverse the wire in clear text, so enabling it leaks the event name to
     * mail-server-level metadata).
     */
    fun inviteSubjectIncludeTitleKey(accountName: String) =
        "invite_subject_include_title_$accountName"

    /** Default sync interval in seconds (1 hour). */
    const val DEFAULT_INTERVAL_SECONDS = "3600"

    // ---- Calendar sync range settings ----

    /**
     * Calendar sync mode — `"all"` syncs every event in the calendar (epoch..2037);
     * `"custom"` uses [calendarPastDaysKey] and [calendarFutureDaysKey] to compute
     * a window from `now`. Default is `"all"` to match the typical user expectation.
     */
    fun calendarSyncModeKey(accountName: String) =
        "calendar_sync_mode_$accountName"

    const val SYNC_MODE_ALL = "all"
    const val SYNC_MODE_CUSTOM = "custom"
    const val DEFAULT_SYNC_MODE = SYNC_MODE_ALL

    /** Key for the calendar past-days sync range (String, e.g. "180"). Used only when mode = "custom". */
    fun calendarPastDaysKey(accountName: String) =
        "calendar_past_days_$accountName"

    /** Key for the calendar future-days sync range (String, e.g. "365"). Used only when mode = "custom". */
    fun calendarFutureDaysKey(accountName: String) =
        "calendar_future_days_$accountName"

    /** Key for caching the last sync range per calendar (detects range changes). */
    fun lastSyncRangeKey(accountName: String, calId: String) =
        "last_sync_range_${accountName}_$calId"

    /**
     * The local date (yyyy-MM-dd) of a custom-range calendar's last complete sweep, for the daily sweep that brings
     * events entering the range onto the phone. Built on [lastSyncRangeKey] on purpose: every clean-up of the range
     * keys removes them by that prefix (a forced Remote to Local resync, removing synced data, an import), and so
     * removes this one too.
     */
    fun lastSweepDayKey(accountName: String, calId: String) =
        lastSyncRangeKey(accountName, calId) + "_swept_day"

    /**
     * Set once an external calendar's server-to-local deletion pass has run complete in 2.1.0 or later: its first one is
     * cautious (calendar.planServerDeletions), because 2.0.4 moved re-keyed events without a mark. On [lastSyncRangeKey]
     * like [lastSweepDayKey], so the same clean-ups remove it; a calendar without it is cautious once more, which only asks.
     */
    fun replacementTrustedKey(accountName: String, calId: String) =
        lastSyncRangeKey(accountName, calId) + "_trusted"

    /**
     * The calendar's event count on Proton at its last sync, which decides whether it syncs whole (calendar.
     * RangeTrimDryRun reads it: once older events are removed, the phone holds fewer than Proton). On
     * [lastSyncRangeKey] like the two above.
     */
    fun serverTotalKey(accountName: String, calId: String) =
        lastSyncRangeKey(accountName, calId) + "_total"

    /**
     * How many events fewer Proton listed than it counted when that was last checked event by event (CalendarSyncAdapter
     * .lackingInShortList, 2.3.2): a count that is too high for good. On [lastSyncRangeKey] like the ones above.
     */
    fun shortListKey(accountName: String, calId: String) =
        lastSyncRangeKey(accountName, calId) + "_short"

    /**
     * Whether the calendar's last complete custom-range run fetched it whole (the flat path), so the phone holds every
     * event it has: the daily sweep leaves such a calendar alone while nothing changes on Proton. A run that took the
     * window, because the calendar is large or because its event count failed, writes false. On [lastSyncRangeKey]
     * like the ones above.
     */
    fun fetchedWholeKey(accountName: String, calId: String) =
        lastSyncRangeKey(accountName, calId) + "_whole"

    /**
     * What stands behind the phone's copy of the calendar (calendar.CalendarChanges.Stand, 2.3.4, B-146): when its events were last
     * looked at one by one, and the ones a run did not bring to the phone as they are on Proton, which the next one fetches
     * whatever Proton's feed of changes says. While it is there, every other event is known to be on the phone as of the calendar's
     * counter, so only changes are fetched; without it a run fetches everything. On [lastSyncRangeKey] like the ones above.
     */
    fun fetchAgainKey(accountName: String, calId: String) =
        lastSyncRangeKey(accountName, calId) + "_again"

    /** How many runs in a row could not read the calendar's feed of changes (calendar.CalendarChanges.MOST_UNANSWERED). On [lastSyncRangeKey] too. */
    fun feedUnansweredKey(accountName: String, calId: String) =
        lastSyncRangeKey(accountName, calId) + "_feed"

    /** The same for the request that goes on with an unfinished download (calendar.CalendarDownloads): one counted with the other would block both. */
    fun feedUnansweredKeptKey(accountName: String, calId: String) =
        lastSyncRangeKey(accountName, calId) + "_feedkept"

    /**
     * Whether the calendar is a holiday or subscribed one (a Proton type other than 0), noted by every sync, also one
     * that finds "Include external calendars" off: "Remove older events" leaves such a calendar out from the moment the
     * switch goes off, as the next sync takes it off the phone whole (calendar.RangeTrimRunner.skippedBySync). On [lastSyncRangeKey] like the ones
     * above.
     */
    fun calendarExternalKey(accountName: String, calId: String) =
        lastSyncRangeKey(accountName, calId) + "_external"

    /**
     * Which time-zone rules this account's stored event times were last checked against
     * (TimeZoneRuleSource.retimeIdentity), plus "#n" after n failed attempts or "#u<n>@<process>" while the
     * check is incomplete (calendar.RetimeState). Ends with the account name, so a rename carries it, and since 2.2.10
     * a removal drops it ([ACCOUNT_SCOPED_PREFIXES]). Not exported: it describes this phone's data, not a choice.
     */
    fun timeZoneRetimeKey(accountName: String) = "tz_retime_$accountName"

    /**
     * The versionCode in which the contact-date pass (contacts.ContactDateRewrite) halted for this account: a contact
     * it re-spelled was found edited in the step just checked, or a further one after its second wait, or it stopped on
     * an earlier step's contact a second time ([contactDateRewriteLateKey]). Most likely this phone's provider marks such writes as edits, though
     * an edit made at the same moment does the same. The pass skips the account until the app is updated. Ends with
     * the account name, so a rename carries it. Not exported: it describes this phone, not a choice.
     */
    fun contactDateRewriteHaltedKey(accountName: String) = "contact_date_rewrite_halted_$accountName"

    /**
     * The versionCode with which the contact-date pass last stopped because a contact it had re-spelled earlier in the
     * run was found edited: a user's edit, or a provider that marks contacts late. The next such stop in the same
     * version halts the pass ([contactDateRewriteHaltedKey]). Ends with the account name, so a rename carries it. Not
     * exported, like the halt.
     */
    fun contactDateRewriteLateKey(accountName: String) = "contact_date_rewrite_late_$accountName"

    /**
     * The calendars of this account that "Remove older events from this phone" is on for: RangeTrimRunner.Choice texts,
     * "<Android calendar id>|<Proton calendar id>", and an entry in any other form is ignored. Both ids, because the
     * provider reuses the id of a deleted calendar, so a new calendar never inherits removal: one re-created on Proton
     * under the same name keeps its Android calendar with a new Proton id and starts with removal off, and a choice goes
     * with its calendar when the app drops that calendar (calendar.RangeTrimRunner.forgetCalendar), and every one with
     * "Remove synced data". Not exported (BackupSettings): an import
     * writes settings for every account in the backup, also ones already on this phone, and would turn removal on
     * without the dialog's count.
     */
    fun calendarTrimPastKey(accountName: String) = "calendar_trim_past_$accountName"

    /** The journal of a removal batch in flight (calendar.RangeTrimPass), so an interrupted one is finished. */
    fun calendarTrimJournalKey(accountName: String) = "calendar_trim_inflight_$accountName"

    /** Default number of past days to sync for calendar events. */
    const val DEFAULT_PAST_DAYS = 180L

    /** Default number of future days to sync for calendar events. */
    const val DEFAULT_FUTURE_DAYS = 365L

    /**
     * The largest Past or Future events day count: five digits, all the "Custom (days)" dialog takes (2.2.10). Until
     * then it took any count: a huge one made the removal of older events throw (a date before the year -999999999),
     * and a larger one overflowed the sync's window.
     */
    const val MAX_RANGE_DAYS = 99_999L

    /**
     * A Past or Future events day count ([calendarPastDaysKey], [calendarFutureDaysKey]) as every reader takes it from
     * its [stored] text: the calendar sync's window, the removal of older events with its dialog and debug verb, and
     * the account card's row (2.2.10, B-122). Text that is no whole number is [default]; a count below 1, which the app
     * never stores but a hand-edited backup can, is 1, and one above [MAX_RANGE_DAYS] is that. Until 2.2.10 the sync
     * took such a count as it was, so its window began now (0) or after its own end (below 0), while the removal
     * already counted it as 1 (calendar.RangeTrimPlanner.cutoffMillis) and the card's row read 0 as "All".
     */
    fun calendarRangeDays(stored: String?, default: Long): Long =
        (stored?.toLongOrNull() ?: default).coerceIn(1, MAX_RANGE_DAYS)

    // ---- Primary calendar ----

    /**
     * The account's last primary-calendar decision ([me.proton.sync.calendar.PrimaryCalendarMemory]), so a calendar
     * sync can log when the choice moved and the calendar-picks debug verb can show it. It is also what the account
     * card's "Default calendar" row shows, and what a choice made there writes (PrimaryCalendarPicks), always under
     * that object's per-account lock.
     *
     * The account name must stay a *suffix*, as on [contactFilterRulesKey]: an account rename moves a key by its prefix in
     * [ACCOUNT_SCOPED_PREFIXES] ([renamedAccountKey]). Device-local: a copy of a Proton setting, not in the settings
     * backup's allowlist, and written again by the first calendar sync after an import.
     */
    fun primaryCalendarLastKey(accountName: String) =
        "primary_calendar_last_$accountName"

    /**
     * Debug builds only: what the next calendar sync takes as Proton's calendar settings instead of asking
     * (the default-calendar-fixture debug verb): "fail", "null", or "id:<Proton calendar id>". Release builds never
     * read it. Account name as a suffix, for the same reason as [primaryCalendarLastKey].
     */
    fun debugDefaultCalendarFixtureKey(accountName: String) =
        "debug_default_calendar_fixture_$accountName"

    /**
     * Debug builds only (the own-rows-fixture verb): "send" makes the account's next calendar uploads keep the user's
     * own attendee rows on events the user organises, as 2.2.6 and older sent them, to put such a row on Proton for a
     * test. Absent = the release rule: left out (CalendarSyncAdapter.resolveOrganizer). Release builds never read it.
     * The account name is the suffix, so a removal drops it (in [ACCOUNT_SCOPED_PREFIXES] since 2.2.10).
     */
    fun debugOwnRowsFixtureKey(accountName: String) =
        "debug_own_rows_fixture_$accountName"

    /** Debug builds only (sync-debug.sh email-fault): the answer to an email to guests is lost, "lost" after it went, "unsent" before. */
    fun debugEmailFaultKey(accountName: String) = "debug_email_fault_$accountName"

    /**
     * Debug builds only (the refusal-fixture verb, B-030, 2.2.10): the one event or contact whose uploads and deletions
     * the account's requests get a canned refusal for, without the network ("event:refuse:<Proton id>", see
     * me.proton.sync.api.RefusalFixture), kept so the fixture outlives the process until it is switched off. Release
     * builds never read it. The account name is the suffix, so a removal drops it.
     */
    fun debugRefusalFixtureKey(accountName: String) =
        "debug_refusal_fixture_$accountName"

    /**
     * Debug builds only (the settings-fixture verb, B-012, 2.2.10): true makes the account's next calendar syncs take every
     * calendar's settings read as failed with HTTP 503, so the upload holds new and changed events and the download keeps
     * inheriting events' reminder rows (calendar.DefaultReminders). Absent = ask Proton. Release builds never read it.
     */
    fun debugCalendarSettingsFixtureKey(accountName: String) =
        "debug_calendar_settings_fixture_$accountName"

    // ---- New events held in shared calendars ----

    /**
     * The account's new events that an app which is not a calendar app wrote into a calendar someone else shared with
     * it, held before they reach Proton: a StringSet, one entry per series (me.proton.sync.calendar.NewEventHoldStore).
     * Device-local Android ids, so not in the settings backup's allowlist, like [contactFilterKeptLocalKey]. The account
     * name stays the suffix, so [renamedAccountKey] carries it and an account removal drops it.
     */
    fun newEventHoldsKey(accountName: String) =
        "new_event_holds_$accountName"

    // ---- Contact filter rules ----

    /**
     * Key for the per-account contact filter rules, stored as a gson JSON string.
     *
     * The account name must stay a *suffix*: [me.proton.sync.ProtonSyncApp] rewrites preference
     * keys on an account rename with a regex anchored on `_<oldName>`, and only a suffixed key
     * survives that. See [me.proton.sync.contacts.filter.ContactFilterStore].
     */
    fun contactFilterRulesKey(accountName: String) =
        "contact_filter_rules_$accountName"

    /**
     * Set when the rules change, so the next sync re-evaluates every contact.
     *
     * On its own a trigger is not enough here: the contacts
     * adapter skips unchanged contacts by comparing timestamps, so the cached verdict stamped into
     * each mapping row also has to be invalidated. This flag is the trigger half.
     */
    fun contactFilterDirtyKey(accountName: String) =
        "contact_filter_dirty_$accountName"

    /**
     * Raw contact ids the **upload** filter deliberately declined to send, and which have no
     * mapping because they were never on Proton.
     *
     * These must be remembered or they are destroyed. The upload path clears the dirty flag when it
     * skips a contact, and the orphan sweep hard-deletes any local raw contact that is not dirty
     * and has no mapping. Without this set, creating a contact that your own upload rules exclude
     * would silently delete it on the next sync.
     *
     * Deliberately **not** in the backup allowlist: these ids are local to one device and mean
     * nothing on another.
     */
    fun contactFilterKeptLocalKey(accountName: String) =
        "contact_filter_kept_local_$accountName"

    /**
     * Failure counts of the contact filter removals "Delete from phone" confirmed that this phone could not carry out
     * ("rawContactId:n,..."), 2.2.10: the third gives the confirmation up, and the question comes back. See
     * [me.proton.sync.contacts.filter.FilterRemovalFailures]. Raw contact ids of this phone, so not in the backup allowlist.
     */
    fun contactFilterRemoveStrikesKey(accountName: String) =
        "contact_filter_remove_strikes_$accountName"

    /**
     * Refusal counts for contacts created on the phone that Proton would not create ("rawId:n,...").
     * See [me.proton.sync.contacts.ContactUploadRefusals]. Local raw contact ids, so like the kept
     * set above deliberately not in the backup allowlist.
     */
    fun contactCreateStrikesKey(accountName: String) =
        "contact_create_strikes_$accountName"

    /** Contacts the app gave up creating on Proton; kept on the phone and exempt from the orphan sweep. */
    fun contactCreateRefusedKey(accountName: String) =
        "contact_create_refused_$accountName"

    /** The latest failure reason per tracked contact ("rawId:reason"), for the notification only. */
    fun contactCreateReasonsKey(accountName: String) =
        "contact_create_reasons_$accountName"

    /**
     * Refusal counts for contacts deleted on the phone whose deletion Proton refused ("rawId:n,..."): only the first few
     * refusals of one deletion fail their sync. See [me.proton.sync.contacts.ContactDeletionFailures]. Local raw contact
     * ids, so like the create strikes above deliberately not in the backup allowlist.
     */
    fun contactDeleteStrikesKey(accountName: String) =
        "contact_delete_strikes_$accountName"

    /**
     * The raw contact ids the lasting notice of refused contact deletions named when an upload last settled it
     * ("rawId,..."), so a deletion refused for good is named once even when the upload of its third refusal stopped
     * before the notice was settled. See [me.proton.sync.contacts.ContactDeletionFailures]. Local raw contact ids, so
     * like the counts above deliberately not in the backup allowlist.
     */
    fun contactDeleteNoticedKey(accountName: String) =
        "contact_delete_noticed_$accountName"

    /**
     * Failure counts for contacts this phone could not remove although Proton no longer has them ("rawId:n,..."): only
     * the first few failures of one removal fail their sync (B-018, 2.2.10). See
     * [me.proton.sync.contacts.ContactRemovalFailures]. Local raw contact ids, so like the deletion counts above
     * deliberately not in the backup allowlist.
     */
    fun contactRemoveStrikesKey(accountName: String) =
        "contact_remove_strikes_$accountName"

    /**
     * The raw contact ids the lasting notice of contacts this phone could not remove named when a sync last settled it
     * ("rawId,..."; B-018, 2.2.10). See [me.proton.sync.contacts.ContactRemovalFailures]. Local raw contact ids, so not in
     * the backup allowlist either.
     */
    fun contactRemoveNoticedKey(accountName: String) =
        "contact_remove_noticed_$accountName"

    /**
     * Failure counts for edits of contacts Proton has that did not reach Proton for a reason of the contact's own
     * ("rawId:n,..."): only the first few failures of one edit fail their sync (2.2.10). See
     * [me.proton.sync.contacts.ContactEditRefusals]. Local raw contact ids, so like the counts above deliberately not in
     * the backup allowlist.
     */
    fun contactEditStrikesKey(accountName: String) =
        "contact_edit_strikes_$accountName"

    /**
     * The line the lasting notice of those edits shows per contact (a string set, "rawId:line"; Proton's own error, or
     * the phone's reason), 2.2.10. See [me.proton.sync.contacts.ContactEditRefusals]. Not in the backup allowlist.
     */
    fun contactEditReasonsKey(accountName: String) =
        "contact_edit_reasons_$accountName"

    /**
     * When Proton last answered an edit's upload with a server error that counted ("time:count:rawId"), 2.2.12. See
     * [me.proton.sync.contacts.ContactEditRefusals]. Not in the backup allowlist.
     */
    fun contactEditUnansweredKey(accountName: String) =
        "contact_edit_unanswered_$accountName"

    /**
     * The raw contact ids the lasting notice of those edits named when an upload last settled it ("rawId,..."), 2.2.10,
     * as [contactDeleteNoticedKey] keeps the refused deletions' ones. See [me.proton.sync.contacts.ContactEditRefusals].
     * Local raw contact ids, so not in the backup allowlist.
     */
    fun contactEditNoticedKey(accountName: String) =
        "contact_edit_noticed_$accountName"

    /**
     * The Proton ids of the contacts a change of the name mode has not reached yet (a string set; B-113, 2.2.10). See
     * [me.proton.sync.contacts.ContactNameReapply]. Its own prefix, not one beginning with contact_name_mode_, which is
     * the name mode's (an exportable text) and already begins the re-apply flag's key. Not in the backup allowlist.
     */
    fun contactNameReapplyOwedKey(accountName: String) =
        "contact_name_reapply_owed_$accountName"

    /**
     * Refusal counts for events deleted on the phone whose deletion Proton refused ("androidEventId:n,..."): only the first
     * few refusals of one deletion fail their sync. See [me.proton.sync.calendar.EventDeletionFailures]. Android event ids
     * of this phone, so like the contacts' counts above deliberately not in the backup allowlist.
     */
    fun eventDeleteStrikesKey(accountName: String) =
        "event_delete_strikes_$accountName"

    /**
     * The Android event ids the lasting notice of refused event deletions named when an upload last settled it
     * ("androidEventId,..."), as [contactDeleteNoticedKey] keeps the contacts' ones. See
     * [me.proton.sync.calendar.EventDeletionFailures]. Android event ids of this phone, so not in the backup allowlist.
     */
    fun eventDeleteNoticedKey(accountName: String) =
        "event_delete_noticed_$accountName"

    /**
     * Failure counts for events created or edited on the phone whose upload did not reach Proton for a reason of the
     * event's own ("androidEventId:n,..."): only the first few failures of one upload fail their sync (2.2.10). See
     * [me.proton.sync.calendar.EventUploadRefusals]. Android event ids of this phone, so not in the backup allowlist.
     */
    fun eventUploadStrikesKey(accountName: String) =
        "event_upload_strikes_$accountName"

    /**
     * The line the lasting notice of those uploads shows per event (a string set, "androidEventId:line"; Proton's own
     * error), 2.2.10. See [me.proton.sync.calendar.EventUploadRefusals]. Not in the backup allowlist.
     */
    fun eventUploadReasonsKey(accountName: String) =
        "event_upload_reasons_$accountName"

    /**
     * The Android event ids the lasting notice of those uploads named when an upload last settled it
     * ("androidEventId,..."), 2.2.10, as [eventDeleteNoticedKey] keeps the refused deletions' ones. See
     * [me.proton.sync.calendar.EventUploadRefusals]. Android event ids of this phone, so not in the backup allowlist.
     */
    fun eventUploadNoticedKey(accountName: String) =
        "event_upload_noticed_$accountName"

    /**
     * Refusal counts of the deletion pass ("protonEventId:n,..."): mapped events whose phone rows vanished without a
     * tombstone, whose deletion Proton refused. The third refusal gives the deletion up and the event comes back. See
     * [me.proton.sync.calendar.DeletionPassRefusals]. By Proton event id, as the row is gone; about this phone's rows, so
     * like the counts above deliberately not in the backup allowlist.
     */
    fun eventDeletePassStrikesKey(accountName: String) =
        "event_delete_pass_strikes_$accountName"

    /**
     * Rejection counts of the deletion pass ("protonEventId:n,..."): deletions Proton answered 200 with their operation
     * rejected (DeleteOpVerdict.REJECTED), kept apart from the refusals above. The third gives the deletion up and the
     * event comes back. See [me.proton.sync.calendar.DeletionPassRefusals]. Until 2.2.0 under delete_reject_count_<id>,
     * which the stale-counter sweep dropped at every sync. By Proton event id, as the row is gone; about this phone's
     * rows, so not in the backup allowlist.
     */
    fun eventDeletePassRejectsKey(accountName: String) =
        "event_delete_pass_rejects_$accountName"

    /**
     * Failure counts of events the calendar download could not bring to the phone ("calendarId|protonEventId:n,..."),
     * 2.2.10 (B-017): only the first few failures of one event fail their sync. See
     * [me.proton.sync.calendar.EventDownloadFailures]. About this phone's downloads, so not in the backup allowlist.
     */
    fun eventDownloadStrikesKey(accountName: String) =
        "event_download_strikes_$accountName"

    /**
     * The events the lasting notice of events the calendar download gave up on named when a sync last settled it
     * ("calendarId|protonEventId,..."), 2.2.10 (B-017), as [eventDeleteNoticedKey] keeps the refused deletions' ones. See
     * [me.proton.sync.calendar.EventDownloadFailures]. About this phone's notifications, so not in the backup allowlist.
     */
    fun eventDownloadNoticedKey(accountName: String) =
        "event_download_noticed_$accountName"

    /**
     * The series whose own exclusions the bulk-deletion restore ("Keep on Proton") kept while it downloads them again
     * ("calendarId|protonEventId,..."), 2.2.10 (review findings CAL-DL-2 and R7-CALDL-REV-1): the duplicate sweep leaves
     * those exclusions until the download wrote their series. See [me.proton.sync.calendar.AwaitedSeries]. About this
     * phone's rows, so not in the backup allowlist.
     */
    fun restoreAwaitedSeriesKey(accountName: String) =
        "restore_awaited_series_$accountName"

    /**
     * Failure counts of events this phone could not remove although Proton no longer has them ("protonEventId:n,..."),
     * 2.2.10 (B-018 for the calendar): only the first few failures of one removal fail their sync. See
     * [me.proton.sync.calendar.EventRemovalFailures]. About this phone's rows, so not in the backup allowlist.
     */
    fun eventRemoveStrikesKey(accountName: String) =
        "event_remove_strikes_$accountName"

    /**
     * The Proton event ids the lasting notice of events this phone could not remove named when a sync last settled it
     * ("protonEventId,..."), 2.2.10, as [eventDeleteNoticedKey] keeps the refused deletions' ones. See
     * [me.proton.sync.calendar.EventRemovalFailures]. About this phone's notifications, so not in the backup allowlist.
     */
    fun eventRemoveNoticedKey(accountName: String) =
        "event_remove_noticed_$accountName"

    /**
     * Set by an account rename that took the refused-contacts notice (contacts_rejected_<account>) down while it was on
     * screen: the next upload under the new name posts it again. See [me.proton.sync.contacts.ContactNoticeReposts].
     * About this phone's notifications, so not in the backup allowlist.
     */
    fun contactsRejectedRepostKey(accountName: String) =
        "contacts_rejected_repost_$accountName"

    /**
     * The same for the too-large notice (contacts_too_large_<account>): the next download under the new name posts it
     * again. See [me.proton.sync.contacts.ContactNoticeReposts]. Not in the backup allowlist.
     */
    fun contactsTooLargeRepostKey(accountName: String) =
        "contacts_too_large_repost_$accountName"

    /**
     * Contacts too large to write to this phone, with the modify time they had ("time:kind:protonId").
     * See [me.proton.sync.contacts.ContactDownloadHolds]. About this phone's storage, so not in the
     * backup allowlist.
     */
    fun contactDownloadTooLargeKey(accountName: String) =
        "contact_download_too_large_$accountName"

    /**
     * Contacts Proton answered with a server error when the download asked for them ("time:count:protonId"): only the
     * first few fail their sync (2.2.12). See [me.proton.sync.contacts.ContactReadFailures]. Not in the backup allowlist.
     */
    fun contactReadStrikesKey(accountName: String) =
        "contact_read_strikes_$accountName"

    /** The Proton ids of those the lasting notice named when a sync last settled it (2.2.12). Not in the backup allowlist. */
    fun contactReadNoticedKey(accountName: String) =
        "contact_read_noticed_$accountName"

    /**
     * When the phone's contacts storage was made (ms), as the account's last contacts sync found it: another one was cleared since
     * (2.2.12). See [me.proton.sync.contacts.VanishedRows]. It says nothing on another phone, so not in the backup allowlist.
     */
    fun contactStorageCreatedKey(accountName: String) =
        "contact_storage_created_$accountName"

    // ---- Sync interval and fallback settings ----

    /**
     * The account's sync interval in seconds, as text ("-1" = Manual only): the period of Android's periodic syncs
     * (SyncUtils.applyPeriodicSync), and what SyncScheduling reads as Manual only ([isManualOnlyInterval]). Named after
     * the event loop that first used it; the key must not change, because every settings backup carries it.
     */
    fun eventLoopIntervalKey(accountName: String) =
        "event_loop_interval_$accountName"

    /**
     * Whether a sync interval of [seconds] ([eventLoopIntervalKey]) is Manual only: the picker's -1, and any period of 0
     * or below, which arms no periodic sync. Every reader asks this one rule (2.2.10): until then a stored 0, which
     * only a hand-edited backup can hold, armed no periodic sync, while the rest of the app took it for an interval
     * (Android's own runs went ahead, the failure texts promised a retry, the catch-up asked for an ordinary sync).
     */
    fun isManualOnlyInterval(seconds: Long): Boolean = seconds <= 0

    /** Key for the contacts fallback sync interval (seconds as String). */
    fun fallbackContactsIntervalKey(accountName: String) =
        "fallback_contacts_interval_$accountName"

    /** Key for the contacts fallback sync enabled toggle. */
    fun fallbackContactsEnabledKey(accountName: String) =
        "fallback_contacts_enabled_$accountName"

    /** Key for the calendar fallback sync interval (seconds as String). */
    fun fallbackCalendarIntervalKey(accountName: String) =
        "fallback_calendar_interval_$accountName"

    /** Key for the calendar fallback sync enabled toggle. */
    fun fallbackCalendarEnabledKey(accountName: String) =
        "fallback_calendar_enabled_$accountName"

    /** Key for the attendee RSVP status polling toggle. */
    fun pollAttendeeStatusKey(accountName: String) =
        "poll_attendee_status_$accountName"

    /** Key for caching the set of attendee emails for a Proton event (change detection). */
    fun eventAttendeesKey(protonEventId: String) =
        "event_attendees_$protonEventId"

    /** Key for the last-used sync date display format (global, not per-account). */
    const val LAST_SYNC_DATE_FORMAT_KEY = "last_sync_date_format"

    /** Default fallback sync interval in seconds (12 hours). */
    const val DEFAULT_FALLBACK_INTERVAL_SECONDS = "43200"

    // ---- Subscription settings (device-wide, not per-account) ----

    /** Key for the cached subscription state enum name. */
    const val KEY_SUBSCRIPTION_STATE = "subscription_state"

    /** Key for the cached subscription expiry timestamp (epoch millis, 0 if none). */
    const val KEY_SUBSCRIPTION_EXPIRY = "subscription_expiry_ms"

    /** Key for the cached active subscription product ID. */
    const val KEY_SUBSCRIPTION_PRODUCT = "subscription_product_id"

    /** Key for the timestamp of the last successful BillingClient state refresh. */
    const val KEY_SUBSCRIPTION_LAST_CHECK = "subscription_last_check_ms"

    /** Key for the cached Google Play purchase token of the active subscription. */
    const val KEY_SUBSCRIPTION_PURCHASE_TOKEN = "subscription_purchase_token"

    /** (direct flavor) Key for the stored Paddle subscription id (sub_xxx) — the license key. */
    const val KEY_PADDLE_SUB_ID = "paddle_subscription_id"

    /**
     * (direct flavor) Key for the epoch-millis timestamp of the first transient license
     * validation failure in the current streak. Drives the 7-day offline grace window;
     * cleared on any successful validation. 0/absent means no failure streak.
     */
    const val KEY_LICENSE_FIRST_FAILED = "license_first_failed_ms"

    /**
     * (direct flavor) Epoch millis of the last check of the stored Paddle subscription id with the licence proxy,
     * whatever its answer (2.2.10, B-010). The background check (an app start) waits about an hour after it
     * (billing.LicenceCheckThrottle). Not KEY_SUBSCRIPTION_LAST_CHECK, which the direct version writes only when the state
     * changes (the debug log's "state saved"). Device-bound: never in a backup, so a restored install checks at once.
     */
    const val KEY_LICENSE_LAST_CHECK = "license_last_check_ms"

    /**
     * (direct flavor) Paddle reported the subscription past due on the last validation. Paired with an
     * Active state (a renewal failed; sync continues while Paddle retries) or an Expired one (it never
     * paid; sync is off). Either way the settings card asks for a new payment method. Persisted with the
     * cached state, so the card survives a restart and the notification is not shown twice.
     */
    const val KEY_SUBSCRIPTION_PAYMENT_FAILED = "subscription_payment_failed"

    /**
     * (direct flavor) Paddle reported the subscription paused on the last validation. Sync is off, the
     * subscription id is kept and re-checked, and sync resumes by itself when the subscription does.
     */
    const val KEY_SUBSCRIPTION_PAUSED = "subscription_paused"

    /**
     * (play flavor) Google Play returned the subscription suspended on the last check: in account hold after a
     * declined renewal payment, or paused by the subscriber (a Purchase does not say which). Paired with an
     * Expired state, so sync is off. Written with every state, so it never outlives the one it describes.
     */
    const val KEY_SUBSCRIPTION_SUSPENDED = "subscription_suspended"

    /**
     * (direct flavor) A change Paddle has scheduled for the subscription, as of the last validation: its action
     * ("cancel" or "pause") here and when it takes effect (epoch millis) in [KEY_SUBSCRIPTION_SCHEDULED_CHANGE_AT].
     * Persisted with a Trial or Active state, absent with any other or when nothing is scheduled.
     */
    const val KEY_SUBSCRIPTION_SCHEDULED_CHANGE = "subscription_scheduled_change"

    /** (direct flavor) When the change in [KEY_SUBSCRIPTION_SCHEDULED_CHANGE] takes effect, in epoch millis. */
    const val KEY_SUBSCRIPTION_SCHEDULED_CHANGE_AT = "subscription_scheduled_change_at_ms"

    /**
     * (direct flavor) The licence proxy has accepted the stored subscription id at least once. Until it
     * has, checks are sent as "activation", so a mistyped id is refused; after, as "refresh", and an
     * answer that the subscription cannot be found is treated as a fault instead of deleting the id.
     * Absent on installs that predate it; see licenseConfirmedByDefault.
     */
    const val KEY_LICENSE_CONFIRMED = "license_confirmed"

    // ---- Age signal (device-wide) ----

    /**
     * (play flavor) When Google Play was asked for the age signal a law requires the app to ask for, in epoch millis
     * (0/absent = not yet), B-002, 2.2.10: once per install (agesignal.AgeSignalCheck). This and
     * [KEY_AGE_SIGNAL_LAST_CHECK] are all the app keeps of it, never the answer. Not exported (BackupSettings) nor copied
     * to a new phone (data_extraction_rules.xml), and one an earlier install recorded does not count
     * (agesignal.AgeSignalRules): a phone set up from a backup or from an old one is a new install and asks again.
     */
    const val KEY_AGE_SIGNAL_ASKED = "age_signal_asked_ms"

    /**
     * (play flavor) When the app last looked whether that request is due, in epoch millis, whatever came of it: at most
     * once a day until [KEY_AGE_SIGNAL_ASKED] is set. Not exported either.
     */
    const val KEY_AGE_SIGNAL_LAST_CHECK = "age_signal_last_check_ms"

    // ---- Google Play's rating card (device-wide) ----

    /**
     * (play flavor) How often Google Play was asked to offer its rating card, when last, and when the app last tried to ask (epoch millis; 0/absent =
     * never), B-112, 2.2.15 (rating.RatingRules). Google Play never says whether the card appeared, so nothing else is known. Not exported
     * (BackupSettings) nor copied to a new phone (data_extraction_rules.xml).
     */
    const val KEY_RATING_REQUESTS = "rating_requests"
    const val KEY_RATING_LAST_REQUEST = "rating_last_request_ms"
    const val KEY_RATING_LAST_TRY = "rating_last_try_ms"

    // ---- Diagnostic / debug settings (device-wide) ----

    /**
     * The app language the user picked, as a BCP-47 tag ("" means follow the system): the settings
     * backup's copy, written by the Language row and by a restore, since the language in force lives
     * outside SharedPreferences, where an export cannot see it.
     *
     * Android 13 and later hold that language themselves and can change it in their own settings:
     * there start-up never applies this key (a restore applies the language it brings), and an
     * export reads the language from Android, using the key only to tell whether the user ever chose
     * one. On Android 12 and older AppCompat keeps it in a record of its own, and start-up hands this
     * key to AppCompat wherever the two differ (AppLanguageHandOver.keepEarlierPick).
     */
    const val KEY_APP_LANGUAGE_TAG = "app_language_tag"

    /**
     * A restored app language not applied yet (ImportManager.setPendingLanguage and applyPendingLanguage): kept from
     * the import's last step until a screen or a start applies it. Device-local, never part of a backup.
     */
    const val KEY_PENDING_APP_LANGUAGE = "pending_app_language"

    /**
     * Android 13 and later: the language Android held when [KEY_PENDING_APP_LANGUAGE] began to wait. Another one by
     * the time it would be applied means the user picked it since, and the restored one is dropped. Device-local.
     */
    const val KEY_PENDING_APP_LANGUAGE_OVER = "pending_app_language_over"

    /** Key for the runtime verbose-logging toggle (see SyncLog.setVerboseEnabled). */
    const val KEY_VERBOSE_LOGGING = "verbose_logging_enabled"

    /**
     * Default for [KEY_VERBOSE_LOGGING]: off. The extra detail can include account addresses and
     * calendar names, so a user turns it on only to capture a log for a report (the switch's help
     * text says so). Until 2.0.0 it was on, for the closed test's reports; an install where the
     * user never touched the switch follows the new default.
     */
    const val DEFAULT_VERBOSE_LOGGING = false

    /**
     * Master on/off for mirroring [me.proton.sync.SyncLog] output to a file (default false,
     * opt-in). Lets users on logcat-blocked ROMs (GrapheneOS) capture a real diagnostic log.
     */
    const val KEY_FILE_LOGGING = "file_logging_enabled"

    /** Persisted SAF tree URI (string) of the user-chosen folder the log file is written into. */
    const val KEY_LOG_FOLDER_URI = "log_folder_uri"

    /**
     * "Update time zones online": whether one-off event times use current rules from www.tzurl.org
     * instead of the phone's own tz data (see [me.proton.sync.calendar.TimeZoneRuleSource]). Never
     * ical4j's updater, which is off for good ([me.proton.sync.calendar.IcalTimeZoneUpdates]).
     *
     * Device-wide, not per account: the rules of a zone are the same whichever account's event uses it.
     * Exported with the settings backup like its neighbours.
     */
    const val KEY_TIMEZONE_UPDATES = "online_timezone_updates_enabled"

    /** Default for [KEY_TIMEZONE_UPDATES]: off, so nothing reaches tzurl.org unless the user asks. */
    const val DEFAULT_TIMEZONE_UPDATES = false

    /**
     * The answer to the one-time "time zone data is out of date" notice: "on" (Turn on) or "off" (Keep
     * off). Present means answered, and the notice never shows again. Device-wide, not exported: the
     * notice is about this phone's data.
     */
    const val KEY_TZ_OUTDATED_NOTICE_ANSWER = "tz_outdated_notice_answer"

    /** When that notice was last shown without an answer (epoch millis): it comes back at most weekly. */
    const val KEY_TZ_OUTDATED_NOTICE_LAST_SHOWN_MS = "tz_outdated_notice_last_shown_ms"

    /** Days between two showings of the unanswered notice. */
    const val TZ_OUTDATED_NOTICE_INTERVAL_DAYS = 7L

    /** The re-time identity the app last requested syncs for at start-up (TimeZoneRuleSource). */
    const val KEY_TZ_RETIME_REQUESTED_IDENTITY = "tz_retime_requested_identity"

    /** The newest tz release a tzurl.org answer carried ("2026d"), part of the ON-mode re-time identity. */
    const val KEY_TZURL_SEEN_VERSION = "tz_tzurl_seen_version"

    /**
     * DEBUG builds only: a tz data version the settings screen pretends the phone has ("2021a"), so the
     * outdated-data notice and hint can be tested on a phone whose data is current. Never used for rules.
     */
    const val KEY_DEBUG_TZDATA_VERSION_OVERRIDE = "debug_tzdata_version_override"

    // ---- Re-auth backoff ----

    /**
     * Key for the per-account "skip sync until" timestamp (epoch millis). Set when a sync
     * adapter detects an authentication or key-unlock failure so subsequent scheduled
     * syncs early-return without hammering the API. Cleared on (re-)login completion or
     * by an explicit manual sync request.
     */
    fun syncPausedUntilKey(accountName: String) =
        "sync_paused_until_$accountName"

    /**
     * Set while the last sync of [syncType] ("contacts" or "calendar") for [accountName] failed because Proton asks for a
     * human verification (SyncUtils.noteVerificationFailure), with the time it did. The "verification required"
     * notification and the sync pause stay up while either type of the account has one. Stored, so a later process
     * knows too. Not exported (BackupSettings).
     */
    fun verificationFailedKey(syncType: String, accountName: String) =
        "verification_failed_${syncType}_$accountName"

    /** A full re-sync's direction, as SyncUtils.forcedResyncOf reads it from a run's force flag and FullResyncRecord stores it. */
    const val FORCED_RESYNC_REMOTE_TO_LOCAL = "remote_to_local"
    const val FORCED_RESYNC_LOCAL_TO_REMOTE = "local_to_remote"

    /**
     * The open full re-sync of [type] ("contacts" or "calendar") for [accountName]: what its preparation prepared, which
     * every later sync of the type applies entry by entry until the job is done (FullResyncRecord, B-092, 2.2.10). Per
     * account (ACCOUNT_SCOPED_PREFIXES); not exported (BackupSettings).
     */
    fun fullResyncKey(type: String, accountName: String) =
        "full_resync_${type}_$accountName"

    /**
     * The reason of the "sign in again" notification up for [accountName] (ProtonSyncApp.AuthFailReason's name), so a
     * rename posts the same one again under the new name. Not exported (BackupSettings).
     */
    fun reLoginReasonKey(accountName: String) =
        "relogin_reason_$accountName"

    /** When the "verification required" notification of [accountName] was last posted (SyncUtils.shouldPostVerificationNotice). */
    fun verificationPostedAtKey(accountName: String) =
        "verification_posted_at_$accountName"

    /** When the account's sign-in notice ([reLoginReasonKey]) was last posted, any reason; removed with it. */
    fun reLoginPostedAtKey(accountName: String) =
        "relogin_posted_at_$accountName"

    /**
     * Set once the account's contact filter verdicts recorded under 2.2.7's reading of phone numbers were judged again
     * (B-107): since 2.2.8 a number written as a tel: URI counts, which can change what a rule on phone numbers decides.
     */
    fun filterTelUriRejudgedKey(accountName: String) =
        "filter_tel_uri_rejudged_$accountName"

    /**
     * The old and the new name of an account whose rename is under way (ProtonSyncApp.renameParentAccount), that its calendars may
     * have moved by then, and that its settings have.
     */
    const val KEY_RENAME_UNDER_WAY = "account_rename_under_way"
    const val KEY_RENAME_CALENDARS_MOVED = "account_rename_calendars_moved"
    const val KEY_RENAME_SETTINGS_MOVED = "account_rename_settings_moved"

    /** Once per account: its contacts' groups were compared with the phone's (ContactsSyncAdapter.giveBackGroups, 2.2.11). */
    fun contactGroupsGivenBackKey(accountName: String) = "contact_groups_given_back_$accountName"

    /** The same for the rules that read a company, since one web keeps as a list has its departments apart (2.2.12). */
    fun filterCompanyRejudgedKey(accountName: String) = "filter_company_rejudged_$accountName"

    /** The same for the rules that read addresses, since those of an iCloud file have their parts (2.2.10; asked once since 2.2.11). */
    fun filterAddressRejudgedKey(accountName: String) = "filter_address_rejudged_$accountName"

    /** Set once the new contacts an older version could not write were tried again (2.2.11). */
    fun contactLocalRefusalsRetriedKey(accountName: String) = "contact_local_refusals_retried_$accountName"

    /**
     * Set once the account's synced events without a title were downloaded again (2.2.9, calendar.BlankEventRepair):
     * events a key missing after Proton's post-quantum opt-in left without their title and description.
     */
    fun blankEventRepairKey(accountName: String) =
        "blank_event_repair_$accountName"

    /**
     * Set once the one-time re-sign of the encrypted contact cards versions up to 2.2.7 signed over another text (2.2.10,
     * B-100, contacts.ContactCardResignPass) has looked at every contact of the account: later syncs take only the contacts
     * it found ([contactCardResignOwedKey]). Per account (ACCOUNT_SCOPED_PREFIXES); not exported (BackupSettings): a phone
     * restored from a backup looks again, and finds every card re-signed verified. A backup restored over the account of
     * its name drops these keys (backup.ImportManager, review finding ACC-3): the restored account may be another Proton
     * identity, whose cards the pass never looked at.
     */
    fun contactCardResignScannedKey(accountName: String) =
        "contact_card_resign_scanned_$accountName"

    /** The Proton ids of the contacts that re-sign found and has not settled yet (an edit not sent yet, an interruption). */
    fun contactCardResignOwedKey(accountName: String) =
        "contact_card_resign_owed_$accountName"

    /**
     * While that re-sign's look at every contact is under way (2.2.10, the second B-120 review): the export page it reads
     * next, kept after each page so an interruption resumes the look rather than read every contact again; the ids it
     * owes so far stay under [contactCardResignOwedKey]. Removed once the look is done. Per account
     * (ACCOUNT_SCOPED_PREFIXES); not exported (BackupSettings).
     */
    fun contactCardResignPageKey(accountName: String) =
        "contact_card_resign_page_$accountName"

    /**
     * With [contactCardResignPageKey]: the contacts that look already judged, as 64-bit digests of their ids
     * (ContactCardResignPass.State), so a contact the export put on another page meanwhile is read once more, never missed.
     */
    fun contactCardResignSeenKey(accountName: String) =
        "contact_card_resign_seen_$accountName"

    /** How often a server error stopped that re-sign in a row (contacts.ContactReadFailures.resignStopFailsRun, 2.2.12). */
    fun contactCardResignStopsKey(accountName: String) =
        "contact_card_resign_stops_$accountName"

    /**
     * Set once the account's single edits of Proton's that a calendar app cancelled under 2.2.9 or earlier were looked for
     * and handed to the upload (2.2.10, calendar.CancelledEditRepair): those versions sent only the date, as an EXDATE of
     * the series, and cleared the row, so the edit stayed on Proton.
     */
    fun cancelledEditRepairKey(accountName: String) =
        "cancelled_edit_repair_$accountName"

    /** Set once every event of the account's own calendars was marked to be looked at again (2.2.11, CalendarSyncAdapter.lookAtEveryEventOnce). */
    fun everyEventLookedAtKey(accountName: String) = "every_event_looked_at_$accountName"

    /** Whether one of the account's emails to guests is switched on: invitations, updates or cancellations. */
    fun sendsToGuests(prefs: android.content.SharedPreferences, accountName: String): Boolean =
        prefs.getBoolean(sendCalendarInvitesKey(accountName), false) || prefs.getBoolean(sendCalendarUpdatesKey(accountName), false) ||
            prefs.getBoolean(sendCalendarCancellationsKey(accountName), false)

    /** Whether the account's last calendar sync recorded the guests of its events (2.3.4, CalendarSyncAdapter.recordGuestBaseline): once it does, it looks at each again. */
    fun guestsRecordedKey(accountName: String) = "event_guests_recorded_$accountName"

    /**
     * Whether [accountName]'s last calendar sync that could tell refused a calendar's own key (CalendarSyncAdapter.noteKeysInDoubt, 2.2.12): a Remote to Local
     * re-sync then leaves the calendars alone. Kept across the app's end, as the user may answer the notification hours later.
     */
    fun calendarKeyRefusedKey(accountName: String) = "refused_calendar_key_$accountName"

    /** Whether the key packets versions up to 2.2.11 kept for [accountName]'s events were dropped (CalendarSyncAdapter.forgetKeyPacketsOnce, 2.2.12). */
    fun keyPacketsForgottenKey(accountName: String) = "event_key_packets_forgotten_$accountName"

    /** Set once the account's events that a version up to 2.2.9 gave up for their date were named (2.2.11, CalendarSyncAdapter.nameEventsGivenUpBefore). */
    fun datesGivenUpNamedKey(accountName: String) = "dates_given_up_named_$accountName"

    /**
     * The rows that repair handed to the upload (calendar.CancelledEditRepair), whose date the series' update tells nobody
     * of, and whose deletion mails the guests its cancellation only for an occurrence still to come (the owner's decision
     * of 2026-12-19; a past one's goes quietly, as every one did in the repair's first build, which named the key): kept
     * while each still waits, dropped once its row is settled.
     */
    fun cancelledEditQuietKey(accountName: String) =
        "cancelled_edit_quiet_$accountName"

    /**
     * The mark the user's start-over leaves for the account's next calendar syncs (recovery.StartOver, 2.2.10), until each
     * of its calendars had its events on the phone linked to Proton's again (calendar.StartOverEvents, whose text it is).
     * Per account (ACCOUNT_SCOPED_PREFIXES); not exported (BackupSettings): it is about this phone's rows.
     */
    fun startOverEventsKey(accountName: String) =
        "start_over_events_$accountName"

    /**
     * The same start-over's mark for the contacts syncs: true while contacts of before it are on the phone whose copy from
     * Proton is not (contacts.StartOverContacts). Per account (ACCOUNT_SCOPED_PREFIXES); not exported (BackupSettings).
     */
    fun startOverContactsKey(accountName: String) =
        "start_over_contacts_$accountName"

    /**
     * Beside that mark, and gone with it: which new copy has answered for which old contact, as "old:copy" by their raw contact
     * ids (contacts.StartOverContacts). Per account (ACCOUNT_SCOPED_PREFIXES); not exported (BackupSettings).
     */
    fun startOverAnsweredKey(accountName: String) =
        "start_over_answered_$accountName"

    /** How long after the verification notification went (tapped, swiped, a reboot) it may be posted again. */
    const val VERIFICATION_REPOST_MS = 30L * 60L * 1000L

    /** How long to back off scheduled syncs after an auth/unlock failure (30 minutes). */
    const val SYNC_PAUSE_AFTER_AUTH_FAIL_MS = 30L * 60L * 1000L

    // ---- Local data backup (calendars + contacts → .ics/.vcf) settings (device-wide) ----
    //
    // Distinct from the `.sppbackup` settings/account export (BackupModels/ExportManager).
    // This feature snapshots the *content* (events + contacts) from Proton to a user-chosen
    // folder so a phone-side glitch can never cost the user their data. Deliberately NOT in
    // BackupSettings.isExportable: the folder URI is device-specific and the passphrase is
    // a secret, so neither belongs in a portable `.sppbackup`.

    /** Master on/off for scheduled automatic data backups. */
    const val KEY_BACKUP_ENABLED = "data_backup_enabled"

    /** Persisted SAF tree URI (string) of the user-chosen backup folder. */
    const val KEY_BACKUP_FOLDER_URI = "data_backup_folder_uri"

    /** Backup interval in days (String for ListPreference compatibility). */
    const val KEY_BACKUP_INTERVAL_DAYS = "data_backup_interval_days"

    /** Include calendars in the backup (default true). */
    const val KEY_BACKUP_INCLUDE_CALENDARS = "data_backup_include_calendars"

    /** Include contacts in the backup (default true). */
    const val KEY_BACKUP_INCLUDE_CONTACTS = "data_backup_include_contacts"

    /** Encrypt each run as one gpg-compatible OpenPGP archive (default false, opt-in). */
    const val KEY_BACKUP_ENCRYPTION_ENABLED = "data_backup_encryption_enabled"

    /** The backup passphrase, Keystore-wrapped via [me.proton.sync.crypto.SecureStorage]. */
    const val KEY_BACKUP_PASSPHRASE_ENC = "data_backup_passphrase_enc"

    /** How many timestamped runs to keep before pruning the oldest (String). */
    const val KEY_BACKUP_RETENTION = "data_backup_retention_count"

    /**
     * "Back up even when automatic sync is off" (Boolean, device-wide, [DEFAULT_BACKUP_WHEN_AUTO_SYNC_OFF]): a scheduled
     * backup runs while Android's own automatic sync switch is off too. Off, it follows that switch, as every
     * background sync does (BackupScheduleWorker). "Back up now" never reads it.
     */
    const val KEY_BACKUP_WHEN_AUTO_SYNC_OFF = "data_backup_when_auto_sync_off"

    /** Off: a scheduled backup downloads everything from Proton only while Android's automatic sync is on. */
    const val DEFAULT_BACKUP_WHEN_AUTO_SYNC_OFF = false

    /**
     * Epoch-millis of the last backup run that recorded a result (0/absent = never): a backup, a failure, a lost folder
     * or the emptiness guard's skip. A scheduled backup skipped because Android's automatic sync is off leaves it alone
     * ([KEY_BACKUP_LAST_SKIP_MS]). Written only by backup.BackupResultLines.
     */
    const val KEY_BACKUP_LAST_RUN_MS = "data_backup_last_run_ms"

    /**
     * What that run did, in no language (since 2.2.10, B-115): its kind with its counts or its failure's reason, such as
     * "done|2|340|1" or "failed|timeout|", worded only when the Backups screen shows it, in the app's language then.
     * Device-wide, and a log rather than a setting, so never in a settings backup. Written only by
     * backup.BackupResultLines.
     */
    const val KEY_BACKUP_LAST_OUTCOME = "data_backup_last_outcome"

    /**
     * Up to 2.2.9 that run's result as the sentence the screen showed, in the app's language on the day of the run, so
     * after a change of language it stayed in the old one. Since 2.2.10 only read, shown until the next run records
     * [KEY_BACKUP_LAST_OUTCOME] and removes it (backup.BackupResultLines). Never in a settings backup.
     */
    const val KEY_BACKUP_LAST_RESULT = "data_backup_last_result"

    /**
     * Epoch-millis of the last scheduled backup skipped because Android's automatic sync is off, while no run has
     * recorded a result since (0/absent = none): the Backups screen's second line under "Back up now", shown only while
     * a scheduled backup would still be skipped (backup.BackupResultLines.skipsNow). The next run that records a result
     * removes it. Device-wide, and a log rather than a setting, so never in a settings backup.
     */
    const val KEY_BACKUP_LAST_SKIP_MS = "data_backup_last_skip_ms"

    /** Total item count (events + contacts) of the last successful run — feeds the emptiness guard. */
    const val KEY_BACKUP_LAST_TOTAL = "data_backup_last_total"

    /** The run being written, until it is (2.2.12): one still named here was cut off by the app's end, and half of it may lie in the folder. */
    const val KEY_BACKUP_WRITING = "data_backup_writing"

    /** When the first try of the schedule's backup under way began (2.2.12), 0 once the user was told that its tries fail (BackupScheduleWorker.attemptOf). */
    const val KEY_BACKUP_FIRST_TRY_MS = "data_backup_first_try_ms"

    /** Legacy one-shot flag from when the backup popup showed only once. No longer read —
     *  superseded by the weekly re-show gated on [KEY_BACKUP_REMINDER_LAST_SHOWN_MS] +
     *  [KEY_BACKUP_REMINDER_OPTED_OUT]. Kept so the old key isn't reused with new meaning. */
    const val KEY_BACKUP_REMINDER_SHOWN = "data_backup_reminder_shown"

    /** True once the user has deliberately (double-confirmed) opted out of backup reminders. */
    const val KEY_BACKUP_REMINDER_OPTED_OUT = "data_backup_reminder_opted_out"

    /** Epoch millis the backup reminder was last shown — gates the weekly re-show. */
    const val KEY_BACKUP_REMINDER_LAST_SHOWN_MS = "data_backup_reminder_last_shown_ms"

    /** How often (days) to re-show the backup reminder when backups are off and the user
     *  hasn't opted out. Tunable — bump this to nag less / more often. */
    const val BACKUP_REMINDER_INTERVAL_DAYS = 7

    const val DEFAULT_BACKUP_INTERVAL_DAYS = "7"
    const val DEFAULT_BACKUP_RETENTION = "14"

    // ---- Account rename ----

    /**
     * Every device-wide key above: one value for the whole app, never an account's. An account
     * rename must leave them alone. Until 2.2.10 [renamedAccountKey] found an account's keys by an
     * `_<name>` token followed by `_` or the end, and these keys are made of such tokens, so an account
     * called, say, "updates" or "enabled" moved "online_timezone_updates_enabled" (and with it the
     * device-wide choice) to a key nothing reads. It reads a key by its prefix now, and
     * tz_retime_requested_identity begins with the re-time pass's per-account tz_retime_, so this still
     * guards both the rename and the removal ([accountNamesOfKey]). Add every new device-wide key here.
     */
    val DEVICE_WIDE_KEYS: Set<String> = setOf(
        LAST_SYNC_DATE_FORMAT_KEY,
        KEY_SUBSCRIPTION_STATE, KEY_SUBSCRIPTION_EXPIRY, KEY_SUBSCRIPTION_PRODUCT,
        KEY_SUBSCRIPTION_LAST_CHECK, KEY_SUBSCRIPTION_PURCHASE_TOKEN, KEY_PADDLE_SUB_ID,
        KEY_LICENSE_FIRST_FAILED, KEY_LICENSE_LAST_CHECK, KEY_SUBSCRIPTION_PAYMENT_FAILED, KEY_SUBSCRIPTION_PAUSED,
        KEY_SUBSCRIPTION_SUSPENDED,
        KEY_SUBSCRIPTION_SCHEDULED_CHANGE, KEY_SUBSCRIPTION_SCHEDULED_CHANGE_AT, KEY_LICENSE_CONFIRMED,
        KEY_AGE_SIGNAL_ASKED, KEY_AGE_SIGNAL_LAST_CHECK, KEY_RENAME_UNDER_WAY, KEY_RENAME_CALENDARS_MOVED, KEY_RENAME_SETTINGS_MOVED,
        KEY_RATING_REQUESTS, KEY_RATING_LAST_REQUEST, KEY_RATING_LAST_TRY,
        KEY_APP_LANGUAGE_TAG, KEY_PENDING_APP_LANGUAGE, KEY_PENDING_APP_LANGUAGE_OVER, KEY_VERBOSE_LOGGING,
        KEY_FILE_LOGGING, KEY_LOG_FOLDER_URI,
        KEY_TIMEZONE_UPDATES, KEY_TZ_OUTDATED_NOTICE_ANSWER, KEY_TZ_OUTDATED_NOTICE_LAST_SHOWN_MS,
        KEY_TZ_RETIME_REQUESTED_IDENTITY, KEY_TZURL_SEEN_VERSION, KEY_DEBUG_TZDATA_VERSION_OVERRIDE,
        KEY_BACKUP_ENABLED, KEY_BACKUP_FOLDER_URI, KEY_BACKUP_INTERVAL_DAYS,
        KEY_BACKUP_INCLUDE_CALENDARS, KEY_BACKUP_INCLUDE_CONTACTS, KEY_BACKUP_ENCRYPTION_ENABLED,
        KEY_BACKUP_PASSPHRASE_ENC, KEY_BACKUP_RETENTION, KEY_BACKUP_LAST_RUN_MS,
        KEY_BACKUP_LAST_RESULT, KEY_BACKUP_LAST_TOTAL, KEY_BACKUP_REMINDER_SHOWN,
        KEY_BACKUP_REMINDER_OPTED_OUT, KEY_BACKUP_REMINDER_LAST_SHOWN_MS, KEY_BACKUP_WHEN_AUTO_SYNC_OFF,
        KEY_BACKUP_LAST_SKIP_MS, KEY_BACKUP_LAST_OUTCOME, KEY_BACKUP_WRITING, KEY_BACKUP_FIRST_TRY_MS,
    )

    /**
     * The key [key] becomes when the account [oldName] is renamed to [newName], or null when it is not one of that
     * account's keys. [accountNames]: this app's accounts on the phone ([oldName] counts among them, [newName] never;
     * the default, [oldName] alone, is for tests of one account's keys).
     *
     * A key is the account's by the rules its removal reads it with (2.2.10, review finding R7-ACC-REV-1):
     *  - a prefix of [ACCOUNT_SCOPED_PREFIXES] or of the remote deletion guard (RemoteDeletionGuard.ACCOUNT_KEY_PREFIXES)
     *    followed by the account's name: the first of its readings, the longest prefix first as [accountNamesOfKey] reads
     *    them, that names an account of [accountNames]; that name is replaced;
     *  - a prefix of [ACCOUNT_THEN_ID_PREFIXES], the account's name, an underscore and an id: the longest name of
     *    [accountNames] it starts with that way, as [rangeKeysOf] reads them; that name is replaced, the id stays.
     * No other key: never a device-wide one ([DEVICE_WIDE_KEYS]), nor one of no account (an event's invitation records, a
     * sign-in's session to end). Until 2.2.10 every key with an `_<oldName>` token followed by `_` or the end moved, so
     * renaming "work" also moved the keys of accounts called "work_personal" and "my_work" (their contact filter rules,
     * calendar range, full re-sync record, ...) to names no account has, which the next start deleted for good; renaming an
     * account called "contacts" moved last_contacts_sync_<x> of every account x, and one called "sent" every event's
     * invite_sent_<id>. [newName] is inserted literally (until 2.2.10 a "$1" in it was read as a group reference).
     */
    fun renamedAccountKey(
        key: String, oldName: String, newName: String, accountNames: Collection<String> = listOf(oldName),
    ): String? {
        if (key in DEVICE_WIDE_KEYS || newName == oldName) return null
        val names = HashSet(accountNames).apply { add(oldName); remove(newName) }
        val prefixes = renamePrefixes.filter { key.startsWith(it) && key.length > it.length }
        if (prefixes.isNotEmpty()) {
            val prefix = prefixes.firstOrNull { key.substring(it.length) in names }
            return if (prefix != null && key.substring(prefix.length) == oldName) prefix + newName else null
        }
        val idPrefix = ACCOUNT_THEN_ID_PREFIXES.firstOrNull { key.startsWith(it) } ?: return null
        val owner = names.filter { key.startsWith(idPrefix + it + "_") }.maxByOrNull { it.length }
        return if (owner == oldName) idPrefix + newName + key.substring(idPrefix.length + oldName.length) else null
    }

    /** [ACCOUNT_SCOPED_PREFIXES] and the remote deletion guard's, the longest first: what [renamedAccountKey] reads a key by. */
    private val renamePrefixes: List<String> by lazy {
        (ACCOUNT_SCOPED_PREFIXES + RemoteDeletionGuard.ACCOUNT_KEY_PREFIXES).sortedByDescending { it.length }
    }

    // ---- Removed accounts ----

    /**
     * Preference key prefixes whose remainder is the account name, for dropping the settings of an
     * account that is gone (ProtonSyncApp.forgetRemovedAccounts) and, since 2.2.10, for moving them
     * with an account rename ([renamedAccountKey]).
     *
     * Taken from the single-argument key builders here, in ContactNameMode, EventConflictGuard,
     * PendingCancellations and, since 2.2.10, BulkDeletionGuard (its question and the deletions confirmed for Proton,
     * B-020, which an account removed in Android's settings left behind until then). AccountKeyPrefixesTest holds every
     * such builder to this list since 2.2.10, when the own-rows fixture's key (B-102) and the re-time pass's were found
     * missing: a removed account left them behind, and a re-added account of the same name took them over.
     * contact_name_mode_ also begins the name mode's re-apply flag, contact_name_mode_reapply_<account>, so that has
     * its own entry: read by the shorter prefix alone, every flag looked like the name mode of an account called
     * "reapply_<account>" and was deleted at the next start, before the sync that was to apply it.
     *
     * The keys built from a sync type and the account name (lastSyncKey, lastSyncFailedKey, verificationFailedKey and,
     * since 2.2.10, notifySyncFailureKey, lastSyncErrorMsgKey and the full re-sync's record, fullResyncKey (B-092: a
     * re-added account of the same name must not finish an old re-sync)) are listed by type, so their suffix is the bare
     * account name: a bare "notify_sync_failure_" would read "contacts_<account>" as an account's name.
     * "last_<type>_sync_failed_" nests in "last_<type>_sync_" the same way as the re-apply flag. Since 2.0.2:
     * a time kept from a removed account told the subscription catch-up that a re-added account of the same
     * name had synced before, so with Android's automatic sync off its first sync was never asked for.
     *
     * Not listed: sync_interval_ (no longer read or written, and the legacy key's bare prefix also begins the
     * typed ones), and the keys whose account name comes before another id ([ACCOUNT_THEN_ID_PREFIXES]), which
     * [idKeysOfRemovedAccounts] finds instead.
     * A device-wide key is never read as an account's, whatever it begins with ([accountNamesOfKey]):
     * tz_retime_requested_identity begins with the re-time pass's tz_retime_.
     */
    val ACCOUNT_SCOPED_PREFIXES: List<String> = listOf(
        "event_loop_interval_",
        "calendar_sync_mode_", "calendar_past_days_", "calendar_future_days_",
        "calendar_pending_cancels_", "calendar_pending_replies_", "calendar_unsure_emails_", "calendar_series_guests_", "calendar_restore_answers_", "calendar_coming_back_", "calendar_trim_past_", "calendar_trim_inflight_",
        "primary_calendar_last_", "debug_default_calendar_fixture_", "new_event_holds_",
        "debug_calendar_settings_fixture_", "debug_own_rows_fixture_", "debug_email_fault_", "tz_retime_",
        "contact_filter_rules_", "contact_filter_dirty_", "contact_filter_kept_local_",
        "contact_create_strikes_", "contact_create_refused_", "contact_create_reasons_",
        "contact_delete_strikes_", "contact_delete_noticed_", "contact_remove_strikes_", "contact_remove_noticed_",
        "contact_edit_strikes_", "contact_edit_reasons_", "contact_edit_noticed_", "contact_edit_unanswered_",
        "contact_name_reapply_owed_", "contact_download_too_large_", "contact_date_rewrite_halted_",
        "contact_date_rewrite_late_", "event_delete_strikes_",
        "event_delete_noticed_", "event_delete_pass_strikes_", "event_delete_pass_rejects_", "event_download_strikes_",
        "event_download_noticed_", "restore_awaited_series_", "event_remove_strikes_", "event_remove_noticed_",
        "contact_filter_remove_strikes_",
        "event_upload_strikes_", "event_upload_reasons_", "event_upload_noticed_",
        "contacts_rejected_repost_", "contacts_too_large_repost_",
        "conflict_held_", "conflict_local_wins_",
        "display_name_user_chosen_", "display_name_recovery_offered_",
        "fallback_contacts_enabled_", "fallback_contacts_interval_",
        "fallback_calendar_enabled_", "fallback_calendar_interval_",
        "include_external_calendars_", "invite_subject_include_title_",
        "notify_sync_in_progress_", "poll_attendee_status_",
        "send_calendar_invites_", "send_calendar_updates_", "send_calendar_cancellations_", "send_calendar_replies_",
        "sync_paused_until_", "verification_failed_contacts_", "verification_failed_calendar_", "relogin_reason_", "verification_posted_at_",
        "relogin_posted_at_", "filter_tel_uri_rejudged_", "filter_address_rejudged_", "filter_company_rejudged_", "contact_local_refusals_retried_", "blank_event_repair_",
        "contact_card_resign_scanned_", "contact_card_resign_owed_", "contact_card_resign_page_", "contact_card_resign_seen_",
        "contact_card_resign_stops_", "contact_read_strikes_", "contact_read_noticed_", "contact_storage_created_",
        "cancelled_edit_repair_", "cancelled_edit_quiet_", "contact_groups_given_back_", "dates_given_up_named_", "every_event_looked_at_", "event_guests_recorded_", "event_key_packets_forgotten_", "refused_calendar_key_",
        "start_over_events_", "start_over_contacts_", "start_over_answered_",
        "contact_name_mode_", "contact_name_mode_reapply_",
        "last_contacts_sync_", "last_contacts_sync_failed_", "last_calendar_sync_", "last_calendar_sync_failed_",
        // Built, not spelled out: notify_sync_failure_ is a settings backup prefix, and BackupSettingsTypeMapTest reads
        // a spelled-out text under it as a key of its own that the backup does not declare.
        notifySyncFailureKey("contacts", ""), notifySyncFailureKey("calendar", ""),
        lastSyncErrorMsgKey("contacts", ""), lastSyncErrorMsgKey("calendar", ""),
        "bulk_del_pending_count_", "bulk_del_pending_cals_", "bulk_del_approved_", "bulk_del_restore_",
        "bulk_del_held_", "bulk_del_confirmed_", "debug_refusal_fixture_",
        "full_resync_contacts_", "full_resync_calendar_",
    )

    /**
     * The accounts [key] can belong to: what follows each of [ACCOUNT_SCOPED_PREFIXES] it starts with,
     * the longest prefix first. Empty for a key that is not per-account. One name for every key but
     * contact_name_mode_reapply_<x>, which is the re-apply flag of the account <x> or the name mode of an
     * account literally called "reapply_<x>". Empty for a device-wide key ([DEVICE_WIDE_KEYS]) as well, which
     * [renamedAccountKey] leaves alone too (2.2.10): tz_retime_requested_identity, the identity the start last asked
     * the re-time syncs for, begins with the re-time pass's per-account tz_retime_. Read as the key of an account
     * called "requested_identity", it would go at every start, and every start would ask for those syncs again.
     */
    fun accountNamesOfKey(key: String): List<String> {
        if (key in DEVICE_WIDE_KEYS) return emptyList()
        return ACCOUNT_SCOPED_PREFIXES.filter { key.startsWith(it) && key.length > it.length }
            .sortedByDescending { it.length }
            .map { key.substring(it.length) }
    }

    /**
     * The per-account keys among [keys] that belong to no account in [activeNames], each with the
     * account it is dropped for (its most specific reading). A key stays while any reading of it names
     * an account that exists ([accountNamesOfKey]).
     */
    fun keysOfRemovedAccounts(keys: Iterable<String>, activeNames: Set<String>): Map<String, String> {
        val removed = LinkedHashMap<String, String>()
        for (key in keys) {
            val names = accountNamesOfKey(key)
            if (names.isEmpty() || names.any { it in activeNames }) continue
            removed[key] = names.first()
        }
        return removed
    }

    /**
     * Key prefixes followed by the account name, an underscore and another id, which no prefix in
     * [ACCOUNT_SCOPED_PREFIXES] can take, as account names and Proton ids may both hold underscores:
     * [lastSyncRangeKey] and the keys built on it (a calendar's) and the contacts' collision answers
     * conflict_<account>_<contact> (contacts.ConflictResolutionReceiver).
     */
    val ACCOUNT_THEN_ID_PREFIXES: List<String> = listOf("last_sync_range_", "conflict_")

    /**
     * The keys among [keys] under [ACCOUNT_THEN_ID_PREFIXES] that no account in [activeNames] can own: what follows the
     * prefix starts with no "<name>_" of an account that exists (2.2.10). Until then an account removed in Android's
     * settings or with the app's Remove button left them, and an account added again under the same name took them
     * over: a contact's "Skip" answer to a collision kept that contact's edits on the phone from ever going up. The
     * prompts that ask for those answers go with their account too (contacts.ContactConflictPrompts). A key another rule
     * reads as an account's ([accountNamesOfKey]: conflict_held_<account>) is left to that rule, and one that any
     * existing account could own is kept.
     */
    fun idKeysOfRemovedAccounts(keys: Iterable<String>, activeNames: Set<String>): Set<String> =
        keys.filterTo(LinkedHashSet()) { key ->
            val prefix = ACCOUNT_THEN_ID_PREFIXES.firstOrNull { key.startsWith(it) }
            prefix != null && key !in DEVICE_WIDE_KEYS && accountNamesOfKey(key).isEmpty() &&
                activeNames.none { key.startsWith(prefix + it + "_") }
        }

    /**
     * The keys among [keys] on [lastSyncRangeKey] of [accountName]: its calendars' sync ranges and the keys built on them,
     * which a restore over the account, its Remote to Local re-sync and the removal of its synced data drop (2.2.10, found
     * with review finding ACC-3). Not those of another account of [accountNames] (this app's accounts on the phone) whose
     * name starts with [accountName] and an underscore: "last_sync_range_work_" also begins every such key of an account
     * called "work_personal", and those clean-ups of "work" dropped them too, so that account's next calendar sync fetched
     * every calendar whole again and an external calendar's deletion pass was cautious once more ([replacementTrustedKey]).
     * A calendar of [accountName] whose id started with the rest of such a name and an underscore would keep its keys;
     * Proton's calendar ids are random, so that is left at that.
     */
    fun rangeKeysOf(keys: Iterable<String>, accountName: String, accountNames: Collection<String>): List<String> {
        val prefix = lastSyncRangeKey(accountName, "")
        val others = accountNames.filter { it != accountName && it.startsWith(accountName + "_") }.map { lastSyncRangeKey(it, "") }
        return keys.filter { key -> key.startsWith(prefix) && others.none { key.startsWith(it) } }
    }

    /**
     * The keys among [keys] under every one of [ACCOUNT_THEN_ID_PREFIXES] of [accountName], one of [accountNames] (this
     * app's accounts on the phone): its calendars' ranges ([rangeKeysOf]) and its answers to contact collisions, which a
     * start-over drops together (recovery.StartOver, 2.2.10). A key several names could
     * own is the longest one's, as [renamedAccountKey] reads it; one that another rule reads as an account's
     * ([accountNamesOfKey]: conflict_held_<account>) is none of these.
     */
    fun idKeysOf(keys: Iterable<String>, accountName: String, accountNames: Collection<String>): Set<String> {
        val names = HashSet(accountNames).apply { add(accountName) }
        return keys.filterTo(LinkedHashSet()) { key ->
            val prefix = ACCOUNT_THEN_ID_PREFIXES.firstOrNull { key.startsWith(it) }
            prefix != null && key !in DEVICE_WIDE_KEYS && accountNamesOfKey(key).isEmpty() &&
                names.filter { key.startsWith(prefix + it + "_") }.maxByOrNull { it.length } == accountName
        }
    }

    // ---- Reader helpers ----

    /**
     * Read a String preference, returning [default] if the value is null or absent.
     *
     * Eliminates the repeated `prefs.getString(k, d) ?: d` pattern. SharedPreferences
     * already accepts a default, but Android can return null in rare cases (e.g. the
     * stored value was explicitly cleared to null), so the explicit `?: d` is needed.
     */
    fun getStringOrDefault(prefs: SharedPreferences, key: String, default: String): String =
        prefs.getString(key, default) ?: default

    /**
     * Read a Long preference stored as a string (the format used by Android's
     * ListPreference / EditTextPreference). Returns [default] if absent or malformed.
     *
     * Replaces the `prefs.getString(k, "$d")?.toLongOrNull() ?: d` pattern.
     */
    fun getLongFromStringPref(prefs: SharedPreferences, key: String, default: Long): Long =
        prefs.getString(key, default.toString())?.toLongOrNull() ?: default
}
