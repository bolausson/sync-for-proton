package me.proton.sync.calendar

import android.accounts.Account
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.ContentProviderClient
import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.provider.CalendarContract
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.proton.sync.FullResyncHold
import me.proton.sync.FullResyncRecord
import me.proton.sync.FullResyncRuns
import me.proton.sync.ProtonSyncApp
import me.proton.sync.SyncConstants
import me.proton.sync.SyncLog
import me.proton.sync.SyncScheduling
import me.proton.sync.SyncUtils
import me.proton.sync.recovery.DataRecovery

/**
 * Handles the **Keep Proton's** / **Keep mine** actions on the collision notification raised by
 * [EventConflictGuard].
 *
 * While an event is held, neither the download nor the upload touches it, so answering is what
 * releases it in one direction or the other:
 *
 *  - **Keep Proton's** clears the local `DIRTY` flag so the pending local edit is abandoned, then
 *    releases the hold. The download's per-event gate still sees the server copy as newer, so the
 *    next sync applies it normally.
 *  - **Keep mine** just releases the hold and leaves `DIRTY` set, so the next upload sends the
 *    local version, which becomes the server's. While a Local to Remote full re-sync's record is open, the stamps it put
 *    on the event's rows come off first, where they are still as it stamped them (FullResyncCalendar.keepMineRows and
 *    release, ResyncFingerprint.unstampOps; 2.2.10, round 9): the answer is the user's own, given after the press, so the
 *    phone's version goes up as in any sync, with its emails, as a held new event released by Move or Publish does
 *    (NewEventHoldActions). Kept, the stamps sent it as the re-sync's, with no email, whenever the record stayed open for
 *    another reason (a row Proton keeps refusing, failed runs). A failure there is logged, and the answer is stored all
 *    the same. Keep Proton's needs no such step: its row is no longer dirty, so nothing of it goes up.
 *
 * Answers are applied one at a time, process-wide ([ANSWERS]), and only while the event is still held (2.2.10, review
 * finding R9CAL-REV-6), as the other prompts' answers are (NewEventHoldActions, RemoteDeletionReceiver): the prompt stays up
 * until an answer's provider work is done, so a second tap could apply the other answer over the first. "Keep Proton's",
 * then "Keep mine", dropped the edit and still left the "Keep mine" marker, which settled the event's next collision
 * without a question. An answer to a question that is gone only takes its prompt down.
 *
 * An answer given while a Local to Remote full re-sync of the calendar is still being prepared comes before the stamps and
 * the DIRTY mark that preparation writes, which would undo it: the event's row is noted first, and the preparation carries
 * the answer out on it right after each of the two (FullResyncHold.noteReleased, noteDropped; review finding R9CAL-REV-5).
 *
 * Both then request a sync so the choice takes effect immediately rather than at the next
 * scheduled run. Nothing runs on the main thread: both answers read and write the calendar provider ([goAsync]; null
 * when the debug verb event-conflict calls [onReceive] itself, on a background thread).
 */
class EventConflictReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (DataRecovery.stops(context, "An answer about an event changed on both sides")) return
        val accountName = intent.getStringExtra(EXTRA_ACCOUNT_NAME) ?: return
        val protonEventId = intent.getStringExtra(EXTRA_PROTON_EVENT_ID) ?: return
        val androidEventId = intent.getLongExtra(EXTRA_ANDROID_EVENT_ID, -1L)
        val nId = intent.getIntExtra(EXTRA_NOTIFICATION_ID, 0)
        val action = intent.action?.takeIf { it == ACTION_KEEP_REMOTE || it == ACTION_KEEP_LOCAL } ?: return
        val app = context.applicationContext
        // Null when onReceive is called directly (the debug verb event-conflict), which runs it on a background thread.
        val pending: PendingResult? = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                // A sync only for an answer that was applied; the prompt goes either way, as it asks about nothing any more.
                if (answer(app, action, accountName, protonEventId, androidEventId)) requestSync(app, accountName)
                app.getSystemService(NotificationManager::class.java)?.cancel(nId)
            } catch (e: Exception) {
                SyncLog.w(TAG, "The answer to the collision prompt about event $protonEventId could not be applied: ${e.javaClass.simpleName}")
            } finally {
                pending?.finish()
            }
        }
    }

    /**
     * The answer [action] itself, stored before its sync is asked for: one at a time ([ANSWERS]), and only while the event
     * is still held. Returns whether it was applied. Non-suspend, off the main thread.
     */
    private fun answer(context: Context, action: String, accountName: String, protonEventId: String, androidEventId: Long): Boolean {
        synchronized(ANSWERS) {
            if (!EventConflictGuard.isHeld(context, accountName, protonEventId)) {
                SyncLog.i(TAG, "Collision on $protonEventId: nothing is waiting for an answer any more, so this one changes nothing")
                return false
            }
            if (action == ACTION_KEEP_REMOTE) {
                // Deleted on the phone since it was asked: the next sync brings it back, and the hold stays until then (2.2.11, B-126).
                if (isDeleted(context, accountName, androidEventId)) {
                    SyncLog.i(TAG, "Collision on $protonEventId: user chose to keep Proton's version of an event deleted on the phone since; the next sync brings it back")
                    return EventConflictGuard.chooseRestore(context, accountName, protonEventId)
                }
                keepProtons(context, accountName, protonEventId, androidEventId)
            } else keepMine(context, accountName, protonEventId, androidEventId)
            EventConflictGuard.release(context, accountName, protonEventId)
        }
        return true
    }

    private fun isDeleted(context: Context, accountName: String, androidEventId: Long): Boolean = try {
        androidEventId > 0 && context.contentResolver.query(
            ContentUris.withAppendedId(SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, Account(accountName, ProtonSyncApp.ACCOUNT_TYPE)), androidEventId),
            arrayOf(CalendarContract.Events.DELETED), null, null, null
        )?.use { it.moveToFirst() && it.getInt(0) == 1 } == true
    } catch (e: Exception) {
        SyncLog.w(TAG, "Could not read whether event $androidEventId is deleted (${e.javaClass.simpleName})")
        false
    }

    private fun keepProtons(context: Context, accountName: String, protonEventId: String, androidEventId: Long) {
        SyncLog.i(TAG, "Collision on $protonEventId: user chose to keep Proton's version")
        if (androidEventId <= 0) return
        // Before the mark goes, for a full re-sync being prepared, whose own mark on every event may come after it.
        FullResyncHold.noteDropped(accountName, androidEventId)
        clearDirty(context, accountName, protonEventId, androidEventId)
    }

    private fun keepMine(context: Context, accountName: String, protonEventId: String, androidEventId: Long) {
        SyncLog.i(TAG, "Collision on $protonEventId: user chose to keep the phone's version")
        // Before the hold goes, so no upload takes the event while it is still stamped for an open full re-sync.
        if (androidEventId > 0) releaseFromResync(context, accountName, protonEventId, androidEventId)
        // DIRTY stays set so uploadDirtyEvents pushes the local version. Releasing the hold
        // alone is not enough: the download phase runs FIRST and would re-detect the same
        // collision and re-hold the event before the upload got a turn, so this choice could
        // never take effect. The marker tells the download to leave this event alone until
        // the upload has pushed it.
        EventConflictGuard.markLocalWins(context, accountName, protonEventId)
    }

    /**
     * "Keep mine" while a Local to Remote full re-sync of the account's calendar is open (2.2.10, round 9): the stamps on
     * the rows the answer sends that are still as the re-sync stamped them (FullResyncCalendar.keepMineRows: the event's
     * row and, for a series, the rows its update carries) come off in one batch, as the sync adapter
     * (FullResyncCalendar.release), as Move and Publish take them off a held new event (NewEventHoldActions). Nothing
     * without such a record, with no read. Any failure is logged, a provider that is not available or not permitted
     * included (review finding R9CAL-REV-7), and the caller stores the answer all the same: the event then goes up as the
     * re-sync's while the record is open, as before.
     *
     * While the re-sync is still being prepared its stamps may not be written yet: the event's row is noted first, before
     * the record and the stamps are read (FullResyncHold.noteReleased), and the preparation takes its stamp off once it is
     * written. The row alone is enough: a series whose own row is not the re-sync's goes up as in any sync with every
     * cancelled occurrence it carries (FullResyncRules.resyncUploads, stillResync).
     */
    private fun releaseFromResync(context: Context, accountName: String, protonEventId: String, androidEventId: Long) {
        FullResyncHold.noteReleased(accountName, listOf(androidEventId))
        val record = FullResyncRuns.open(context, accountName, FullResyncRecord.TYPE_CALENDAR, TAG)?.takeIf { it.localToRemote } ?: return
        var client: ContentProviderClient? = null
        try {
            client = context.contentResolver.acquireContentProviderClient(CalendarContract.AUTHORITY)
                ?: throw IllegalStateException("no calendar provider")
            val rows = FullResyncCalendar.keepMineRows(client, androidEventId)
            val released = FullResyncCalendar.release(client, Account(accountName, ProtonSyncApp.ACCOUNT_TYPE), record, rows)
            if (released == 0) return
            SyncLog.i(
                TAG,
                "Collision on $protonEventId: $released stamp(s) of full re-sync record ${record.id} taken off, so the " +
                    "phone's version goes up as in any sync, with its emails"
            )
        } catch (e: Exception) {
            SyncLog.w(
                TAG,
                "Collision on $protonEventId: the stamps of full re-sync record ${record.id} could not be taken off " +
                    "(${e.javaClass.simpleName}); while it is open the phone's version goes up as its own, with no emails"
            )
        } finally {
            client?.close()
        }
    }

    /**
     * Drop the pending local edit. Written through the sync-adapter URI so the provider does not
     * immediately re-dirty the row as it would for an ordinary app write.
     *
     * An event a calendar app saved in a shape the provider's clean-up of a sync adapter's write leaves without a length (a
     * series with an end time and no length, a one-off event or a single edit with a length and no end time) first gets it as
     * Android keeps it for its kind (SeriesLengths; 2.2.10, the other side of B-016): the provider tidies this write as a
     * sync adapter's, which left the event without a length until a download wrote Proton's copy over it. A failure there is
     * logged and the flag is cleared all the same.
     *
     * With the flag goes the event's Proton id back into a row that has none, and a cancelled row is confirmed again
     * (EventConflictGuard.droppedEdit, review findings R13-UI-1 and R13-CAL-3), in the same write, so no moment is left at
     * which the row reads as one of the download's placeholders; only
     * into the row the event's mapping names, as a prompt older than a cleared calendar storage names a row id the provider
     * may have given another event since. A row or a mapping that cannot be read leaves the flag, as a failed write does.
     */
    private fun clearDirty(context: Context, accountName: String, protonEventId: String, androidEventId: Long) {
        val lengths = SeriesLengths.passRows(context.contentResolver, Account(accountName, ProtonSyncApp.ACCOUNT_TYPE), listOf(androidEventId))
        if (lengths.eventful) SyncLog.i(TAG, "Event $androidEventId, before its flag is cleared: ${lengths.summary()}")
        try {
            val account = Account(accountName, ProtonSyncApp.ACCOUNT_TYPE)
            val uri = ContentUris.withAppendedId(
                SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account),
                androidEventId
            )
            val (syncId, status) = context.contentResolver
                .query(uri, arrayOf(CalendarContract.Events._SYNC_ID, CalendarContract.Events.STATUS), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) to c.getString(1) else null } ?: (null to null)
            val mapped = runBlocking {
                (context.applicationContext as ProtonSyncApp).syncDatabase.calendarEventSyncDao().getByProtonId(accountName, protonEventId)
            }?.androidEventId == androidEventId
            val values = EventExpansion.contentValues(EventConflictGuard.droppedEdit(syncId, status, protonEventId, mapped))
            context.contentResolver.update(uri, values, null, null)
            // Read again by whichever sync comes, should the one asked for now fail: the calendar's cursor is saved already.
            if (mapped) runBlocking {
                val db = (context.applicationContext as ProtonSyncApp).syncDatabase
                db.calendarEventSyncDao().setSyncTag(accountName, listOf(protonEventId), EventRetimePlanner.RETIME_TAG)
                db.calendarEventSyncDao().getByProtonId(accountName, protonEventId)?.also { EventConflictGuard.noteAnswered(accountName, it.protonCalendarId) }?.let { db.calendarSyncDao().getByProtonId(accountName, it.protonCalendarId) }
                    ?.takeIf { it.lastModelEventId != null }?.let { db.calendarSyncDao().upsert(it.copy(lastModelEventId = null)) }
            }
        } catch (e: Exception) {
            // Worst case the flag stays set and the local version wins instead. Not silent data
            // loss, and the next sync still reconciles, so this must not crash the receiver.
            SyncLog.w(TAG, "Could not clear DIRTY on event $androidEventId: ${e.message}")
        }
    }

    private fun requestSync(context: Context, accountName: String) {
        val account = Account(accountName, ProtonSyncApp.ACCOUNT_TYPE)
        // While a full re-sync of the account's calendar is being prepared, asked for once its own request is posted
        // (FullResyncHold), with userSyncNow kept for that request.
        if (FullResyncHold.holdAnswerIfPreparing(accountName, userSyncNow = true)) {
            SyncLog.i(TAG, "Collision: the sync for $accountName is asked for once its full re-sync's own request is posted")
            return
        }
        // userSyncNow bypasses the calendar-level unchanged-skip. The sync that raised this prompt already
        // recorded the calendar's latest cursor, so without it the calendar looks unchanged and gets skipped
        // wholesale, leaving the very event we just resolved unapplied. The answer is stored before this request,
        // so if the sync fails (it is not retried while Android's automatic sync is off), the next one applies it.
        // answering: the tap whose sync raised the prompt may still be running, and Android drops a request equal to it.
        val bundle = SyncScheduling.userSyncExtras(context, accountName, userSyncNow = true, answering = account)
        ContentResolver.requestSync(account, SyncConstants.AUTHORITY_CALENDAR, bundle)
    }

    companion object {
        private const val TAG = "EventConflict"

        /** One answer at a time, process-wide: each tap gets a receiver of its own ([answer]). */
        private val ANSWERS = Any()

        const val EXTRA_ACCOUNT_NAME = "account_name"
        const val EXTRA_CALENDAR_ID = "calendar_id"
        const val EXTRA_PROTON_EVENT_ID = "proton_event_id"
        const val EXTRA_ANDROID_EVENT_ID = "android_event_id"
        const val EXTRA_NOTIFICATION_ID = "notification_id"
        const val ACTION_KEEP_REMOTE = "me.proton.sync.action.EVENT_CONFLICT_KEEP_REMOTE"
        const val ACTION_KEEP_LOCAL = "me.proton.sync.action.EVENT_CONFLICT_KEEP_LOCAL"
    }
}
