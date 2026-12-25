package me.proton.sync.backup

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import me.proton.sync.LogNames
import me.proton.sync.SecretFields
import me.proton.sync.SyncLog
import me.proton.sync.api.ProtonApiClient
import me.proton.sync.api.protonErrorSuffix
import me.proton.sync.api.models.CalendarEventDetail
import me.proton.sync.api.models.CalendarInfo
import me.proton.sync.api.models.CalendarKey
import me.proton.sync.api.models.CalendarPassphrase
import me.proton.sync.api.models.askedFor
import me.proton.sync.calendar.AddressKeysMissing
import me.proton.sync.calendar.bootstrapNameAndColor
import me.proton.sync.calendar.InviteePersonalPart
import me.proton.sync.crypto.CalendarDecryptor
import me.proton.sync.crypto.EventDecryptionIncomplete
import net.fortuna.ical4j.model.component.VEvent

/**
 * Read-only exporter: fetches a Proton account's **owned** calendars and their events
 * straight from the server, decrypts them, and serializes each calendar to an
 * import-valid `.ics`. Touches neither CalendarContract nor any Room mapping — by
 * design, so a glitched/empty phone copy can never poison the backup.
 *
 * Reuses the proven decrypt path ([CalendarDecryptor.decryptEvent]); the only
 * addition over the sync flow is serialization ([IcsSerializer]). Nothing is validated
 * on output because Proton VEVENTs are parsed under the relaxed flags set in
 * `ProtonSyncApp` — strict validation would reject permissively-parsed properties.
 *
 * Subscribed (Type 1) and holiday (Type 2) calendars are skipped: they are external,
 * read-only, re-addable data — not the user's own content a backup exists to protect.
 *
 * So is a calendar with keys while none of the account's address keys is loaded
 * ([addressKeysLoaded], AddressKeysMissing), as when the account's addresses could not be read as the
 * run began: none of its keys can be unlocked then, and every event would go into the file without its
 * title, location and description, in a backup that read as complete. It counts as a skipped calendar,
 * so the run is incomplete.
 */
class CalendarBackupBuilder internal constructor(
    private val apiClient: ProtonApiClient,
    private val calendarDecryptor: CalendarDecryptor,
    /** Whether any address key of the account named is loaded (KeyManager.hasAddressKeys). */
    private val addressKeysLoaded: (String) -> Boolean,
    /** The account's own addresses, lowercase (KeyManager.getAddressEmails): whose member names the calendar. */
    private val userAddresses: (String) -> Set<String> = { emptySet() },
    /** Whether the calendar's own key was refused when it was last opened (KeyManager.calendarKeyRefused): account, calendar. */
    private val keyRefused: (String, String) -> Boolean = { _, _ -> false },
    /** Whether a key of the account named is missing here (SyncUtils.keysIncomplete). */
    private val keysIncomplete: (String) -> Boolean = { false },
    private val patience: BackupPatience = BackupPatience(),
) {
    /** One serialized calendar, its file in [ics]. [eventCount] feeds the emptiness guard upstream. */
    internal data class CalendarIcs(val displayName: String, val fileBaseName: String, val ics: BackupPart, val eventCount: Int) {
        /** The count only, never the calendar's name or its file name (2.2.10, B-117). */
        override fun toString(): String =
            "CalendarIcs(displayName=${SecretFields.shown(displayName)}, fileBaseName=${SecretFields.shown(fileBaseName)}, " +
                "eventCount=$eventCount)"
    }

    /** Full calendar backup for one account, with failure counts for the incomplete guard. */
    internal data class CalendarBackupResult(
        val calendars: List<CalendarIcs>,
        val skippedCalendars: Int,  // couldn't fetch keys → whole calendar unreadable
        val failedEvents: Int,      // events that failed to fetch or decrypt
        val fetchFailed: Boolean,   // getCalendars itself failed
    )

    /** Each calendar goes into a part of [spool] as its events come, a hundred at a time (2.3.2, B-047): never all of them, or their text, in memory. */
    internal suspend fun buildAll(accountName: String, spool: BackupSpool): CalendarBackupResult {
        patience.account = accountName
        val calResp = try {
            patience.ask { apiClient.getCalendars(accountName) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            SyncLog.e(TAG, "getCalendars failed for $accountName: ${e.message}")
            return CalendarBackupResult(emptyList(), 0, 0, true)
        }
        if (!calResp.isSuccessful) {
            SyncLog.e(TAG, "getCalendars HTTP ${calResp.code()}${calResp.protonErrorSuffix()} for $accountName")
            return CalendarBackupResult(emptyList(), 0, 0, true)
        }
        val calendars: List<CalendarInfo> = calResp.body()?.calendars ?: run {
            SyncLog.e(TAG, "getCalendars answered without its list for $accountName")
            return CalendarBackupResult(emptyList(), 0, 0, true)
        }
        val out = mutableListOf<CalendarIcs>()
        var skipped = 0
        var fetchFailed = false
        var failedEvents = 0
        for (cal in calendars) {
            if (cal.type != CALENDAR_TYPE_PERSONAL) continue // skip subscribed/holiday (read-only external)
            val keys = fetchKeys(accountName, cal.id)
            val passphrases = fetchPassphrases(accountName, cal.id)
            if (keys.isEmpty()) {
                SyncLog.w(TAG, "Backup INCOMPLETE: no keys for ${LogNames.calendarWithId(cal.id.take(8), cal.name)}, skipping")
                skipped++
                continue
            }
            if (AddressKeysMissing.skipsCalendar(keys.isNotEmpty(), addressKeysLoaded(accountName))) {
                SyncLog.w(TAG, "Backup INCOMPLETE: no address key is loaded for $accountName, so the keys of ${LogNames.calendarWithId(cal.id.take(8), cal.name)} cannot be unlocked; skipping")
                skipped++
                continue
            }
            // Its own key is refused (2.2.12, B-028): not one of its events would open, and the file would say that it has none.
            calendarDecryptor.tryUnlockAllCalendarKeys(accountName, keys, passphrases)
            if (keyRefused(accountName, cal.id)) {
                SyncLog.w(TAG, "Backup INCOMPLETE: the key of ${LogNames.calendarWithId(cal.id.take(8), cal.name)} is not signed by this account; skipping")
                skipped++
                continue
            }
            val part = spool.part()
            // The VTIMEZONE definitions travel with their events. Dropped, the file names zones it
            // never defines, which RFC 5545 forbids and importers reject, and ical4j quietly
            // rewrites an unresolved Europe/Amsterdam as Europe/Brussels on the way out.
            val text = IcsSerializer.CalendarText()
            var written = 0
            val (fetchFailures, pagingFailed) = part.write().use { file ->
                forEachEvent(accountName, cal.id) { ev ->
                    val texts = try {
                        val parsed = IcsSerializer.parseFaithfully(calendarDecryptor.decryptEvent(accountName, ev, keys, passphrases))
                        text.offer(IcsSerializer.zonesOf(parsed))
                        parsed.getComponents<VEvent>("VEVENT").map {
                            IcsSerializer.addReminders(it, ev.notifications)
                            text.event(it)
                        }
                    } catch (e: Exception) {
                        // Another member's invitation, which only they can read until they answer it (2.2.12): nothing of this account is left out, and the
                        // notice "may be incomplete" came with every backup, with nothing the user could do. Never in a calendar of one's own: an invitation to
                        // another address of the account lies there too. Proton web's export draws the same line (export.ts).
                        if (e is EventDecryptionIncomplete && !keysIncomplete(accountName) && InviteePersonalPart.isAnotherMembers(ev, cal.members.orEmpty())) {
                            SyncLog.i(TAG, "Backup: event ${ev.id} is an invitation to another member of the calendar, who alone can read it until they answer; left out")
                        } else {
                            failedEvents++
                            SyncLog.d(TAG, "Skipping undecryptable event ${ev.id} in backup: ${e.javaClass.simpleName}")
                        }
                        emptyList()
                    }
                    for (event in texts) file.write(event.toByteArray(Charsets.UTF_8))
                    written += texts.size
                }
            }
            failedEvents += fetchFailures
            if (pagingFailed) fetchFailed = true
            val name = resolveName(accountName, cal)
            part.head = text.head(PRODID, name)
            part.tail = IcsSerializer.CalendarText.TAIL
            out.add(CalendarIcs(name, safeFileName(name), part, written))
            SyncLog.i(TAG, "Backup: ${LogNames.calendarWithId(cal.id.take(8), name)} → $written event(s)")
        }
        if (skipped > 0 || failedEvents > 0) {
            SyncLog.w(TAG, "Backup INCOMPLETE for $accountName: $skipped calendar(s) skipped, $failedEvents event(s) failed")
        }
        return CalendarBackupResult(out, skipped, failedEvents, fetchFailed)
    }

    /**
     * Resolve the calendar's friendly display name (mirrors CalendarSyncAdapter): the API
     * `Name`, else the name of the user's own member in the bootstrap (bootstrapNameAndColor), else
     * a generic fallback. Without this the backup file would be named after the raw calendar id.
     */
    private suspend fun resolveName(accountName: String, cal: CalendarInfo): String {
        var name = cal.name ?: cal.description
        if (name.isNullOrBlank()) {
            try {
                val resp = patience.ask { apiClient.getCalendarBootstrap(accountName, cal.id) }
                if (resp.isSuccessful) {
                    name = bootstrapNameAndColor(resp.body(), userAddresses(accountName)).first
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                SyncLog.w(TAG, "Bootstrap name fetch failed for ${cal.id}: ${e.message}")
            }
        }
        if (name.isNullOrBlank()) {
            // The list itself may carry the member's name for it, one's own first, where the bootstrap was not read (2.2.12).
            val own = userAddresses(accountName)
            name = cal.members.orEmpty().sortedByDescending { it.email.orEmpty().trim().lowercase() in own }.firstNotNullOfOrNull { m -> m.name?.takeIf { it.isNotBlank() } }
        }
        return name?.takeIf { it.isNotBlank() } ?: "My Calendar"
    }

    private suspend fun fetchKeys(account: String, calId: String): List<CalendarKey> {
        return try {
            val r = patience.ask { apiClient.getCalendarKeys(account, calId) }
            if (r.isSuccessful) r.body()?.keys.orEmpty().askedFor(calId) else emptyList()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            SyncLog.w(TAG, "Calendar keys fetch failed for $calId: ${e.message}")
            emptyList()
        }
    }

    private suspend fun fetchPassphrases(account: String, calId: String): List<CalendarPassphrase> {
        return try {
            val r = patience.ask { apiClient.getCalendarPassphrase(account, calId) }
            if (r.isSuccessful) r.body()?.getAllPassphrases() ?: emptyList() else emptyList()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            SyncLog.w(TAG, "Calendar passphrase fetch failed for $calId: ${e.message}")
            emptyList()
        }
    }

    /**
     * Page all event IDs, then parallel-fetch each event's full (encrypted) detail, a batch at a time, and hand
     * each to [each] in the calendar's order; a batch is let go before the next one comes.
     *
     * @return the number of per-event GETs that failed, and whether the ID PAGING
     *   itself failed. That second value used to not exist, and its absence was the most dangerous
     *   thing in this file: a calendar pages at 100, and a dropped connection, a 5xx or a 429 on
     *   any page after the first simply `break`s the loop. The ids gathered so far were then
     *   treated as the whole calendar, every one of them fetched successfully, and the run was
     *   written and reported "Backup complete" while silently missing everything after the failed
     *   page. A truncated backup that announces itself as whole is worse than a failed one.
     */
    private suspend fun forEachEvent(account: String, calId: String, each: (CalendarEventDetail) -> Unit): Pair<Int, Boolean> {
        val ids = mutableListOf<String>()
        val known = HashSet<String>()
        var afterId: String? = null
        var pagingFailed = false
        while (true) {
            val resp = try {
                patience.ask { apiClient.getCalendarEventIds(account, calId, limit = 100, afterId = afterId) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                SyncLog.w(TAG, "getCalendarEventIds failed for $calId: ${e.message}")
                pagingFailed = true
                break
            }
            if (!resp.isSuccessful) {
                SyncLog.w(TAG, "getCalendarEventIds returned HTTP ${resp.code()}${resp.protonErrorSuffix()} for $calId; id list is incomplete")
                pagingFailed = true
                break
            }
            @Suppress("UNCHECKED_CAST")
            val page = resp.body()?.get("IDs") as? List<String>
            if (page == null) {
                SyncLog.w(TAG, "getCalendarEventIds answered without its list for $calId; id list is incomplete")
                pagingFailed = true
                break
            }
            val fresh = page.filter { known.add(it) }
            ids.addAll(fresh)
            // Until a page brings nothing new: a backup without some events must not pass for a whole one (as the sync's, B-136).
            if (!me.proton.sync.calendar.EventListPaging.moreIds(pageSize = 100, received = page.size, fresh = fresh.size, soFar = known.size, total = Int.MAX_VALUE)) break
            afterId = page.last()
        }
        val sem = Semaphore(EVENT_FETCH_CONCURRENCY)
        var failed = 0
        val gone = java.util.concurrent.atomic.AtomicInteger()
        // Chunk so we don't allocate one coroutine per event up-front on very large calendars.
        for (batch in ids.chunked(EVENT_FETCH_BATCH)) {
            val fetched = coroutineScope {
                batch.map { id ->
                    async(Dispatchers.IO) {
                        sem.withPermit {
                            try {
                                val answer = patience.ask { apiClient.getCalendarEvent(account, calId, id) }
                                // Deleted on Proton since the ids were listed: nothing is missing.
                                if (BackupPatience.isGone(answer)) gone.incrementAndGet()
                                answer.body()?.event
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                SyncLog.d(TAG, "getCalendarEvent $id failed: ${e.message}")
                                null
                            }
                        }
                    }
                }.awaitAll()
            }
            val nonNull = fetched.filterNotNull()
            failed += (batch.size - nonNull.size)
            nonNull.forEach(each)
        }
        return failed - gone.get() to pagingFailed
    }

    private fun safeFileName(s: String): String =
        s.replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1F]"), "_").trim().ifBlank { "calendar" }

    companion object {
        private const val TAG = "CalendarBackup"
        private const val CALENDAR_TYPE_PERSONAL = 0
        private const val EVENT_FETCH_CONCURRENCY = 6
        private const val EVENT_FETCH_BATCH = 100

        /**
         * The backup's PRODID: [me.proton.sync.calendar.ICalUtils.PRODID] without the version, so unchanged
         * events give the same file whichever release wrote it. Proton Mail files a one-event .ics without
         * METHOD under a hash of its bytes, and a version here would make it offer an event already added from
         * an older backup as new. Since 2.2.10 (B-057) the owner field is this app's name, as in the uploads'
         * PRODID (2.0.0 to 2.2.9 named the seller there); that one change makes a one-event backup written from
         * 2.2.10 on differ from an older one of the same event, so Proton Mail offers to add that event once more.
         */
        internal const val PRODID = "-//Sync for Proton//Sync for Proton//EN"
    }
}
