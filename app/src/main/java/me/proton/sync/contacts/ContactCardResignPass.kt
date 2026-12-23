package me.proton.sync.contacts

import android.accounts.Account
import android.content.Context
import android.content.SharedPreferences
import android.content.SyncResult
import android.provider.ContactsContract
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import me.proton.sync.SyncLog
import me.proton.sync.SyncPreferences
import me.proton.sync.SyncUtils
import me.proton.sync.api.ProtonApiClient
import me.proton.sync.api.ProtonApiError
import me.proton.sync.api.exportContacts
import me.proton.sync.api.models.ContactCard
import me.proton.sync.api.models.UpdateContactRequest
import me.proton.sync.backup.BackupDependenciesEntryPoint
import me.proton.sync.crypto.ContactCardResign
import me.proton.sync.crypto.ContactDecryptor
import me.proton.sync.db.daos.ContactSyncDao
import kotlin.coroutines.coroutineContext

/**
 * The one-time re-sign of the encrypted cards versions up to 2.2.7 signed over another text than the one they encrypted
 * (2.2.10, B-100, the owner's decision of 2026-12-19 "Re-sign them once"; which cards: crypto.ContactCardResign).
 * Proton Mail shows "signature could not be verified" for those contacts until each is saved again, and web's Re-sign,
 * which signs type 2 cards only, cannot clear it.
 *
 * Run by the contacts sync once it and its upload are done, after a run that went through
 * (ContactsSyncAdapter.resignLegacyCards, [runInSync]), as the calendar's one-time repair runs (BlankEventRepair): once
 * per account, by a stored mark ([State]), never while a user key of the account this build can read is missing here
 * (SyncUtils.readableUserKeysIncomplete: a card the missing key signed would look foreign; the address keys sign no
 * card). It first looks at every contact once, the way the name repair reads them (the export, and each contact it
 * skipped on its own), keeping where it stands after each page ([Progress]) so an interruption resumes the look, and
 * keeps the ids of the contacts it found ([State.owed]); then it takes them one at a time: read again, judged again,
 * and only a card still one to re-sign is sent, through the update the name repair and a phone edit send (PUT
 * contacts/v4/{id}, every card of the contact), the re-signed card with its decrypted text byte for byte and every
 * other card as Proton has it. At most [MAX_TAKEN_PER_RUN] a run, paced as the download paces its reads; the rest wait
 * for the next sync. A contact whose phone copy has an edit not sent yet is left to that edit's upload, which signs it as
 * it should, and looked at again by a later sync. An interruption resumes with the ids not taken yet, without looking at
 * every contact again. Proton's answers follow the usual rules (ContactUploadRefusals.isTransient, ContactEditRefusals
 * .isGone): an answer about the connection or the session, or a network failure, stops the pass for this run, which fails
 * with it and counts no strike, and the next sync goes on; a refusal of one contact leaves that contact alone, as a
 * contact gone from Proton is; neither fails the run, nor does a refused contact list. A fault the phone did not expect
 * never turns a sync that went through into a failed one: it is logged, and the pass waits for the app's next start.
 * Logged under ContactsSync by contact ids and counts only.
 *
 * The same look makes the phone's own copy whole of each contact a download before 2.2.10 left short of Proton's (text it
 * cut, a post office box it did not write, a label; LegacyPhoneCopies, the eighth review of 2.2.10, R7C-CUT-REPAIR,
 * R7C-PO-BOX): it reads every contact's cards once anyway. [phone] is the address book it does that in, contact by
 * contact as it judges them, so an interrupted look goes on with the rest. It writes to the phone only, sends nothing for
 * it, and leaves a contact whose edit waits to that edit's upload, which does the same.
 */
internal class ContactCardResignPass(
    private val context: Context,
    private val apiClient: ProtonApiClient,
    private val contactDecryptor: ContactDecryptor,
    private val dao: ContactSyncDao,
    private val phone: LegacyPhoneCopies.AddressBook,
) {

    /** What one pass did, for its summary line. */
    class Tally {
        var looked = 0
        var found = 0
        var resigned = 0
        var waiting = 0
        var leftAlone = 0
        var undecryptable = 0
        var refused = 0
        var gone = 0
        var failed = 0

        /** Of [waiting], the contacts whose wait was not logged yet in this process ([waitsLine]). */
        var newlyWaiting = 0

        /** Whether the run did nothing but find contacts it had already said wait for their own upload: its summary is a debug line. */
        fun quiet(): Boolean = looked == 0 && found == 0 && resigned == 0 && newlyWaiting == 0 && leftAlone == 0 &&
            undecryptable == 0 && refused == 0 && gone == 0 && failed == 0
    }

    /**
     * Why the pass stops for this run ([reason], [cause], Proton's [httpCode]): a failure about the connection or the
     * session, which fails the run ([failsRun]), or Proton refusing the contact list or the export, which leaves nothing to
     * look at and fails nothing (the next sync asks again).
     */
    class Stop(val reason: String, cause: Throwable? = null, val httpCode: Int? = null, val failsRun: Boolean = true) :
        Exception(reason, cause)

    /**
     * What the scan found in this run: the contacts not clean ([verdicts]), how many it [looked] at, those it could not
     * read, and every contact the look owes ([owed]: those of a look it resumed, and this run's RESIGN, UNDECRYPTABLE and
     * unread ones).
     */
    class Scan(
        val verdicts: LinkedHashMap<String, ContactCardResign.ContactVerdict>,
        val looked: Int,
        /** Proton refused to give them; the pass takes them as found, so its own read meets the refusal rules. */
        val unread: Set<String>,
        /** A card could not be checked, so the scan stopped where it was. */
        val unchecked: Boolean,
        val owed: Set<String>,
        /** How many contacts' phone copies it made whole, or only read, would make whole (LegacyPhoneCopies). */
        val completed: Int = 0,
    )

    /**
     * Where a look at every contact under way stands (the second B-120 review, RESIGN-SCAN-NOT-RESUMABLE; [State.progress]),
     * kept after each page of the export and every [KEEP_EVERY] contacts read one by one, so an interruption (a dropped
     * connection, Proton's 5xx, a card that could not be checked, the process ended) resumes the look rather than read
     * every contact again: the export [page] to read next, the contacts already judged ([seen], by [digest]: a contact the
     * export put on another page meanwhile is read once more, never missed, as the look reads every contact it skipped one
     * by one), and the ids it [owed] so far.
     */
    class Progress(val page: Int, val seen: Set<Long>, val owed: Set<String>)

    /** What became of one contact the pass took. */
    private enum class Step { SETTLED, WAITS, STOPPED }

    /**
     * The pass in the contacts sync, once the sync and its upload are done: [rowDirty] whether a raw contact of this phone
     * holds an edit not sent yet, [ownsSession] whether the account still holds the session the sync started with ([run]).
     * Only after a run that went through ([syncResult] with no I/O or sign-in failure, which includes a contact list Proton
     * did not give): one that failed for the connection or the session leaves the pass to the next sync rather than adding
     * its requests to a failing run. A [Stop] fails the run, with its reason, as any passing failure does (no reason
     * recorded for a 401, which the session's own handling answers).
     */
    suspend fun runInSync(accountName: String, rowDirty: (Long) -> Boolean, syncResult: SyncResult, ownsSession: () -> Boolean) {
        if (State.done(prefs(), accountName) || accountName in faultedInProcess) return
        if (syncResult.stats.numIoExceptions > 0 || syncResult.stats.numAuthExceptions > 0) {
            SyncLog.i(TAG, "Contact card re-sign for $accountName waits for a sync that goes through (B-100)")
            return
        }
        val stop = try {
            if (run(accountName, rowDirty, ownsSession) != null) ContactReadFailures.resignWentThrough(prefs(), accountName)
            return
        } catch (e: Stop) {
            e
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // A fault the phone did not expect (an answer it cannot read, say): the sync's own result stands, and the pass
            // waits for the app's next start, so a fault that comes back costs no look at every contact at every sync.
            faultedInProcess += accountName
            SyncLog.w(TAG, "Contact card re-sign for $accountName failed (${e.javaClass.simpleName}); tried again after the app's next start (B-100)")
            return
        }
        SyncLog.w(TAG, "Contact card re-sign for $accountName stopped for this run: ${stop.reason}")
        if (!stop.failsRun) return
        // A server error for one contact, or for the export page it is on, stops the pass at every sync (2.2.12).
        val serverError = stop.httpCode?.let(ContactReadFailures::isServerError) == true
        if (serverError && !ContactReadFailures.resignStopFailsRun(prefs(), accountName, System.currentTimeMillis())) return
        syncResult.stats.numIoExceptions++
        if (stop.httpCode != 401) SyncUtils.recordSwallowedFailure("contacts", accountName, stop.reason, stop.cause)
    }

    /**
     * The pass from its stored state ([State]): nothing once done; else, with every user key of the account this build can
     * read in the card check ring (SyncUtils.readableUserKeysIncomplete), the look at every contact when it was not made
     * yet (resumed where an interrupted one stood), then each contact still owed. What it stores stays only while
     * [ownsSession] ([keptForSession]). Throws [Stop].
     */
    suspend fun run(accountName: String, rowDirty: (Long) -> Boolean, ownsSession: () -> Boolean): Tally? {
        val prefs = prefs()
        if (State.done(prefs, accountName)) return null
        if (SyncUtils.readableUserKeysIncomplete(accountName)) {
            SyncLog.i(TAG, "Contact card re-sign for $accountName waits for a sync with every user key of the account open (B-100)")
            return null
        }
        val tally = Tally()
        var owed = State.owed(prefs, accountName)
        if (!State.scanned(prefs, accountName)) {
            val from = State.progress(prefs, accountName)
            SyncLog.i(TAG, scanLine(accountName, from))
            val scan = scan(accountName, allContactIds(accountName), from) {
                State.storeProgress(prefs, accountName, it)
                keptForSession(prefs, accountName, ownsSession)
            }
            if (scan.completed > 0) SyncLog.i(TAG, LegacyPhoneCopies.lookLine(accountName, scan.completed))
            owed = foundIn(scan, tally) ?: return tally
            State.storeScan(prefs, accountName, owed)
            keptForSession(prefs, accountName, ownsSession)
        }
        // One contact at a time, paced as the download paces its reads, at most MAX_TAKEN_PER_RUN read and sent per run: a
        // large account's first sync is not held up for many minutes, and the rest wait for the next sync.
        var taken = 0
        for (id in owed.toList()) {
            coroutineContext.ensureActive()
            if (taken == MAX_TAKEN_PER_RUN) break
            val step = take(accountName, id, rowDirty, tally)
            if (step == Step.WAITS) continue
            taken++
            if (step == Step.STOPPED) break
            owed = owed - id
            State.storeOwed(prefs, accountName, owed)
            keptForSession(prefs, accountName, ownsSession)
            kotlinx.coroutines.delay(PACE_MS)
        }
        // A run that did nothing but meet contacts already said to wait for their own upload says so at debug level only.
        if (tally.quiet()) SyncLog.d(TAG, summaryLine(accountName, tally, owed.size)) else SyncLog.i(TAG, summaryLine(accountName, tally, owed.size))
        return tally
    }

    /**
     * The contacts the pass owes after [scan] ([Scan.owed]): those it found to re-sign, and for a look of their own those
     * that did not decrypt (a sign-out meanwhile closes the keys, which must not settle a contact for good) and those Proton
     * refused to give (their own read meets the refusal rules), with those a look it resumed had found; each one this run
     * leaves alone is logged. Null when a card could not be checked (no user key open, or a signature dated after this
     * phone's clock), which stops the pass without a mark; the next sync resumes the look where it stood.
     */
    private fun foundIn(scan: Scan, tally: Tally): Set<String>? {
        tally.looked = scan.looked
        // Each one left alone was logged as the look judged it (Look.judged), so a look stopped later in the run loses none.
        for (verdict in scan.verdicts.values) {
            if (verdict == ContactCardResign.ContactVerdict.RESIGN) tally.found++
            if (verdict == ContactCardResign.ContactVerdict.LEAVE) tally.leftAlone++
        }
        if (scan.unchecked) {
            SyncLog.w(TAG, "Contact card re-sign: a card could not be checked (no user key of the account open on this phone, or its signature dated after this phone's clock); the next sync goes on from there (B-100)")
            return null
        }
        return scan.owed
    }

    /**
     * Every contact's cards judged once, as the name repair reads them (ContactNameRepair.fetchAllCards): the export, and
     * each contact of [expected] it skipped on its own ([readSkipped]). Resumes the look [from] where an interrupted one
     * stood, and hands where it stands to [keep] after each page and every [KEEP_EVERY] contacts read one by one. Makes the
     * phone's copy of each whole ([completeCopy]). The debug verb's show keeps nothing, and writes nothing. Sends nothing.
     * Throws [Stop] for a failure about the connection or the session, and for a refused export, which leaves nothing to
     * judge.
     */
    suspend fun scan(accountName: String, expected: Set<String>, from: Progress? = null, keep: ((Progress) -> Unit)? = null): Scan {
        // The pass's own look logs each contact it leaves alone; the debug verb's show lists them itself.
        val look = Look(from, dryRun = keep == null)
        var page = from?.page ?: 0
        while (true) {
            coroutineContext.ensureActive()
            val response = passing("read the contacts") { apiClient.exportContacts(accountName, page, EXPORT_PAGE) }
            if (!response.isSuccessful) throw stopFor(response.code(), protonCodeOf(response), "read the contacts")
            val details = response.body()?.contacts.orEmpty()
            for (detail in details) {
                if (!judge(accountName, detail.id, detail.cards, look)) return look.scan(unchecked = true)
            }
            // A short page is the last: kept as the page to read again, its contacts judged already (a resumed look reads it
            // once more, then the contacts it skipped).
            if (details.size < EXPORT_PAGE) break
            page++
            keep?.invoke(look.progress(page))
            kotlinx.coroutines.delay(PACE_MS)
        }
        return readSkipped(accountName, expected, look, page, keep)
    }

    /** [scan]'s second part: each contact of [expected] the export skipped ([Look.seen] has none of it), read on its own. */
    private suspend fun readSkipped(accountName: String, expected: Set<String>, look: Look, page: Int, keep: ((Progress) -> Unit)?): Scan {
        var read = 0
        for (id in expected) {
            if (digest(id) in look.seen) continue
            coroutineContext.ensureActive()
            val response = passing("read a contact") { apiClient.getContact(accountName, id) }
            kotlinx.coroutines.delay(PACE_MS)
            val code = response.code()
            val protonCode = if (response.isSuccessful) null else protonCodeOf(response)
            if (!response.isSuccessful && ContactEditRefusals.isGone(code, protonCode)) continue
            if (!response.isSuccessful && ContactUploadRefusals.isTransient(code, protonCode)) throw stopFor(code, protonCode, "read a contact")
            val detail = response.body()?.contact
            if (detail == null) {
                look.unread(id)
            } else if (!judge(accountName, id, detail.cards, look)) {
                return look.scan(unchecked = true)
            }
            if (++read % KEEP_EVERY == 0) keep?.invoke(look.progress(page))
        }
        return look.scan(unchecked = false)
    }

    /**
     * One look's record in this run: the [verdicts] of the contacts not clean, the contacts judged ([seen], by
     * [digest], those of the look it resumed included), those Proton refused to give, and what it owes ([owedNow]).
     * With [dryRun], the debug verb's show, nothing is written to the phone, and what it finds is listed by that verb;
     * else each contact it leaves alone is logged as it is judged.
     */
    private class Look(from: Progress?, val dryRun: Boolean) {
        val verdicts = LinkedHashMap<String, ContactCardResign.ContactVerdict>()
        /** The contacts whose phone copies were made whole in this run ([completeCopy]). */
        var completed = 0
        val seen = HashSet<Long>(from?.seen.orEmpty())
        private val owedBefore: Set<String> = from?.owed.orEmpty()
        private val unread = LinkedHashSet<String>()
        private var looked = 0

        /** Notes contact [id] judged ([verdict]; a clean one's is not kept). */
        fun judged(id: String, verdict: ContactCardResign.ContactVerdict) {
            seen += digest(id)
            looked++
            if (verdict != ContactCardResign.ContactVerdict.CLEAN) verdicts[id] = verdict
            if (!dryRun && verdict == ContactCardResign.ContactVerdict.LEAVE) SyncLog.w(TAG, leftAloneLine(id))
        }

        /** Proton refused to give contact [id]: owed, so its own read meets the refusal rules, and not asked again by this look. */
        fun unread(id: String) {
            unread += id
            seen += digest(id)
        }

        fun owedNow(): Set<String> = LinkedHashSet(owedBefore).apply {
            verdicts.forEach { (id, verdict) ->
                if (verdict == ContactCardResign.ContactVerdict.RESIGN || verdict == ContactCardResign.ContactVerdict.UNDECRYPTABLE) add(id)
            }
            addAll(unread)
        }

        fun progress(page: Int) = Progress(page, HashSet(seen), owedNow())

        fun scan(unchecked: Boolean) = Scan(verdicts, looked, unread, unchecked, owedNow(), completed)
    }

    /**
     * One contact's cards judged into [look], and its phone copy made whole ([completeCopy]); false when a card could
     * not be checked, which stops the look with the contact not judged.
     */
    private suspend fun judge(accountName: String, id: String, cards: List<ContactCard>, look: Look): Boolean {
        val plan = try {
            contactDecryptor.resignPlan(accountName, cards)
        } catch (e: Exception) {
            null
        }
        // Cards the phone cannot read as it expects (a contact Proton gave without its card list, say): owed as one that
        // did not decrypt, so its own look settles it, as a failure the phone did not expect (take).
        val verdict = plan?.let { ContactCardResign.of(it) } ?: ContactCardResign.ContactVerdict.UNDECRYPTABLE
        if (verdict == ContactCardResign.ContactVerdict.NOT_CHECKED) return false
        if (plan != null && !plan.undecryptable) completeCopy(accountName, id, cards, plan, look)
        look.judged(id, verdict)
        return true
    }

    /**
     * The phone's copy of contact [id] made whole where a download before 2.2.10 left it short of Proton's [cards]
     * (LegacyPhoneCopies.repair), from the texts [plan] decrypted; in a [Look.dryRun] only said. Never fails the look: a
     * contact that cannot be read or written stays as it is.
     */
    private suspend fun completeCopy(accountName: String, id: String, cards: List<ContactCard>, plan: ContactCardResign.Plan, look: Look) {
        try {
            val read = contactDecryptor.legacyReading(accountName, cards, plan.decrypted) ?: return
            val server = VCardText.read(read.vCard) ?: return
            val trimmed = read.trimmed?.let(VCardText::read)
            val photos = read.photos?.let(VCardText::read)?.takeIf { LegacyPhoneCopies.plainPhoto(it) != null }
            if (!LegacyPhoneCopies.asksPhone(server, trimmed, photos)) return
            val mapping = dao.getByProtonId(accountName, id) ?: return
            val raw = mapping.androidRawContactId ?: return
            val completion =
                if (look.dryRun) LegacyPhoneCopies.repair(phone, raw, server, trimmed, write = false)
                else LegacyPhoneCopies.repairWithNames(phone, mapping, server, trimmed) { dao.upsert(it) }
            val photo = photos != null && phone.showPhoto(raw, photos, write = !look.dryRun)
            // Of one that shows all of Proton's, the look only noted that, and which jobs and nicknames are on the phone.
            if (completion?.short != true && !photo) return
            look.completed++
            val line = LegacyPhoneCopies.line(id, raw, completion, look.dryRun, photo)
            if (look.dryRun) SyncLog.i(DEBUG_TAG, "  $line") else SyncLog.d(TAG, line)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not check the phone copy of contact=$id from before 2.2.10 (${e.javaClass.simpleName})")
        }
    }

    /**
     * One contact the scan found: left to its own upload while its phone copy holds an edit not sent yet; else read again,
     * judged again, and re-signed when it still is one to re-sign. Settled when re-signed, when it needs nothing any more
     * (its own upload or an edit in Proton's web signed it, or it changed), when Proton refused it or no longer has it, and
     * when it failed in a way the phone did not expect (left alone: retrying would only repeat it). Stopped, owed still,
     * when a card could not be checked (the account's keys gone meanwhile, a sign-out or a restore over the account,
     * included: ContactDecryptor.resignPlan; until the third B-120 review such a contact was settled as not decrypting) or
     * the keys could not sign or encrypt this run. Throws [Stop].
     */
    private suspend fun take(accountName: String, id: String, rowDirty: (Long) -> Boolean, tally: Tally): Step = try {
        val raw = dao.getByProtonId(accountName, id)?.androidRawContactId
        if (raw != null && rowDirty(raw)) {
            tally.waiting++
            // Said once per contact in this process; a row that stays dirty (an edit Proton refuses for good) says it again
            // at debug level only, at every sync.
            if (waitLogged.add("$accountName|$id")) {
                tally.newlyWaiting++
                SyncLog.i(TAG, waitsLine(id, raw))
            } else {
                SyncLog.d(TAG, waitsLine(id, raw))
            }
            Step.WAITS
        } else {
            resignOne(accountName, id, tally)
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Stop) {
        throw e
    } catch (e: ContactDecryptor.EncryptionUnavailable) {
        SyncLog.w(TAG, "Contact card re-sign stopped for this run: the keys of the account could not sign or encrypt (${e.cause?.javaClass?.simpleName}); tried again by the next sync (B-100)")
        Step.STOPPED
    } catch (e: Exception) {
        if (ContactUploadRefusals.isPassingThrow(e)) throw Stop(STOP_REASON, e)
        tally.failed++
        SyncLog.w(TAG, "Contact card re-sign of contact=$id failed (${e.javaClass.simpleName}); left alone (B-100)")
        Step.SETTLED
    }

    private suspend fun resignOne(accountName: String, id: String, tally: Tally): Step {
        val read = apiClient.getContact(accountName, id)
        if (!read.isSuccessful) return answered(id, read.code(), protonCodeOf(read), "read", tally)
        val detail = read.body()?.contact ?: return answered(id, read.code(), null, "read", tally)
        val plan = contactDecryptor.resignPlan(accountName, detail.cards)
        when (ContactCardResign.of(plan)) {
            ContactCardResign.ContactVerdict.RESIGN -> Unit
            ContactCardResign.ContactVerdict.NOT_CHECKED -> {
                SyncLog.w(TAG, "Contact card re-sign stopped for this run at contact=$id: its card could not be checked (no user key of the account open, or its signature dated after this phone's clock) (B-100)")
                return Step.STOPPED
            }
            ContactCardResign.ContactVerdict.UNDECRYPTABLE -> {
                tally.undecryptable++
                SyncLog.w(TAG, undecryptableLine(id))
                return Step.SETTLED
            }
            ContactCardResign.ContactVerdict.LEAVE -> {
                tally.leftAlone++
                SyncLog.w(TAG, leftAloneLine(id))
                return Step.SETTLED
            }
            ContactCardResign.ContactVerdict.CLEAN -> {
                SyncLog.i(TAG, "Contact card of contact=$id needs no re-sign any more: it verifies now (its own upload, or an edit on Proton's web) (B-100)")
                return Step.SETTLED
            }
        }
        val cards = contactDecryptor.resignedCards(accountName, detail.cards, plan.texts)
        noteSent(accountName, id, detail.modifyTime, cards)
        val update = apiClient.updateContact(accountName, id, UpdateContactRequest(cards = cards))
        SentCards.loseAnswerIfDebug(id)
        if (!update.isSuccessful) return answered(id, update.code(), protonCodeOf(update), "update", tally)
        tally.resigned++
        SyncLog.i(TAG, resignedLine(id, plan.texts.size))
        try {
            recordModifyTime(accountName, id, detail.modifyTime, update.body())
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            SyncLog.w(TAG, "Contact card re-sign: the record of contact=$id kept its modify time (${e.javaClass.simpleName}); the next sync downloads it again (B-100)")
        }
        return Step.SETTLED
    }

    /**
     * Proton's failed answer to the [what] of contact [id]: gone (ContactEditRefusals.isGone) and refused settle it, left
     * alone; one about the connection or the session (ContactUploadRefusals.isTransient) throws [Stop]. The Code only,
     * never Proton's Error: a refused card write can quote the card.
     */
    private fun answered(id: String, code: Int, protonCode: Int?, what: String, tally: Tally): Step {
        if (ContactEditRefusals.isGone(code, protonCode)) {
            tally.gone++
            SyncLog.i(TAG, "Contact card re-sign: contact=$id is no longer on Proton (B-100)")
            return Step.SETTLED
        }
        if (ContactUploadRefusals.isTransient(code, protonCode)) throw stopFor(code, protonCode, what)
        tally.refused++
        SyncLog.w(TAG, "Proton refused the $what of contact=$id for its one-time re-sign (HTTP $code" + (protonCode?.let { ", Proton code $it" } ?: "") + "); left alone (B-100)")
        return Step.SETTLED
    }

    /**
     * The phone's record of contact [id] after Proton took its re-signed cards: it notes Proton's new modify time when the
     * phone held Proton's copy from before ([before], the copy the pass read; ContactRecordTimes.afterOwnChange), so the next
     * sync does not download a card it already has, and an edit made on the phone before that sync is no edit on both sides.
     */
    private suspend fun recordModifyTime(accountName: String, id: String, before: Long, answer: Map<String, Any>?) {
        val mapping = dao.getByProtonId(accountName, id) ?: return
        val next = ContactRecordTimes.afterOwnChange(mapping.lastModified, before, ContactRecordTimes.modifyTimeOf(answer)) ?: return
        dao.upsert(mapping.copy(lastModified = next, sentCards = null))
    }

    /**
     * Notes in the record of contact [id] what is about to be sent ([cards]; SentCards), where the record is to take Proton's
     * time of it ([recordModifyTime]): when its answer never comes, the next sync finds the contact unchanged but by this pass
     * (ContactsSyncAdapter.takeLostAnswers). It downloaded it, which deletes what only the phone has, or asked about it once it
     * was edited on the phone.
     */
    private suspend fun noteSent(accountName: String, id: String, before: Long, cards: List<ContactCard>) {
        val mapping = dao.getByProtonId(accountName, id) ?: return
        if (ContactDateRewrite.isCurrent(mapping.lastModified, before)) dao.setSentCards(accountName, id, SentCards.noteOf(cards, shown = null))
    }

    /** The ids of every contact of the account, from the contact list: the ones the look expects to see (scan). */
    private suspend fun allContactIds(accountName: String): Set<String> {
        val ids = LinkedHashSet<String>()
        var page = 0
        while (true) {
            coroutineContext.ensureActive()
            val response = passing("list the contacts") { apiClient.getContacts(accountName, page, HEADER_PAGE) }
            if (!response.isSuccessful) throw stopFor(response.code(), protonCodeOf(response), "list the contacts")
            val metas = response.body()?.contacts.orEmpty()
            metas.forEach { ids += it.id }
            if (metas.size < HEADER_PAGE) break
            page++
            kotlinx.coroutines.delay(PACE_MS)
        }
        return ids
    }

    /** [call], with a failure about the connection or the device made a [Stop] (ContactUploadRefusals.isPassingThrow). */
    private suspend fun <T> passing(what: String, call: suspend () -> T): T = try {
        call()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        if (ContactUploadRefusals.isPassingThrow(e)) throw Stop("$STOP_REASON (could not $what)", e) else throw e
    }

    private fun protonCodeOf(response: retrofit2.Response<*>): Int? =
        ProtonApiError.parse(try { response.errorBody()?.string() } catch (_: Exception) { null })?.first

    private fun prefs(): SharedPreferences = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)

    /**
     * What the pass keeps per account between runs (SyncPreferences.contactCardResignScannedKey and
     * contactCardResignOwedKey, removed and renamed with the account, never in a backup: a phone restored from one looks
     * again, and finds every card it re-signed verified; dropped too by a backup restored over the account of its name,
     * which may be another Proton identity, ImportManager's wipe, review finding ACC-3): whether it looked at every
     * contact, and the ids of the contacts it found that are not settled yet. Done once it looked and owes none.
     */
    object State {
        fun scanned(prefs: SharedPreferences, accountName: String): Boolean =
            prefs.getBoolean(SyncPreferences.contactCardResignScannedKey(accountName), false)

        /** Where a look at every contact under way stands ([Progress]), or null when none is under way. */
        fun progress(prefs: SharedPreferences, accountName: String): Progress? {
            if (scanned(prefs, accountName) || !prefs.contains(SyncPreferences.contactCardResignPageKey(accountName))) return null
            return Progress(
                page = prefs.getInt(SyncPreferences.contactCardResignPageKey(accountName), 0),
                seen = digestsOf(prefs.getString(SyncPreferences.contactCardResignSeenKey(accountName), null)),
                owed = owed(prefs, accountName),
            )
        }

        /**
         * Keeps where the look under way stands ([Progress]): its page, the contacts it judged, and what it owes so
         * far.
         */
        fun storeProgress(prefs: SharedPreferences, accountName: String, progress: Progress) {
            val edit = prefs.edit()
                .putInt(SyncPreferences.contactCardResignPageKey(accountName), progress.page)
                .putString(SyncPreferences.contactCardResignSeenKey(accountName), digestsText(progress.seen))
            putOwed(edit, accountName, progress.owed).apply()
        }

        fun owed(prefs: SharedPreferences, accountName: String): Set<String> =
            prefs.getStringSet(SyncPreferences.contactCardResignOwedKey(accountName), null)?.toSet().orEmpty()

        fun done(prefs: SharedPreferences, accountName: String): Boolean =
            scanned(prefs, accountName) && owed(prefs, accountName).isEmpty()

        /** The look at every contact is made: [found] are the contacts it owes; where it stood goes. */
        fun storeScan(prefs: SharedPreferences, accountName: String, found: Set<String>) {
            val edit = prefs.edit().putBoolean(SyncPreferences.contactCardResignScannedKey(accountName), true)
                .remove(SyncPreferences.contactCardResignPageKey(accountName))
                .remove(SyncPreferences.contactCardResignSeenKey(accountName))
            putOwed(edit, accountName, found).apply()
        }

        /** What it still owes; writes nothing when that is unchanged. */
        fun storeOwed(prefs: SharedPreferences, accountName: String, owed: Set<String>) {
            if (owed(prefs, accountName) == owed) return
            putOwed(prefs.edit(), accountName, owed).apply()
        }

        /**
         * Everything it kept, so the next run looks at every contact again (the debug verb's run and reset, and a backup
         * restored over the account, backup.ImportManager's wipeLocalAccountData).
         */
        fun forget(prefs: SharedPreferences, accountName: String) {
            prefs.edit()
                .remove(SyncPreferences.contactCardResignScannedKey(accountName))
                .remove(SyncPreferences.contactCardResignOwedKey(accountName))
                .remove(SyncPreferences.contactCardResignPageKey(accountName))
                .remove(SyncPreferences.contactCardResignSeenKey(accountName))
                .remove(SyncPreferences.contactCardResignStopsKey(accountName))
                .apply()
        }

        /** [seen] as kept: its digests, eight bytes each, in Base64. */
        fun digestsText(seen: Set<Long>): String {
            val bytes = java.nio.ByteBuffer.allocate(seen.size * 8)
            seen.forEach { bytes.putLong(it) }
            return java.util.Base64.getEncoder().encodeToString(bytes.array())
        }

        /** The digests [text] keeps ([digestsText]); none when it holds none or cannot be read. */
        fun digestsOf(text: String?): Set<Long> {
            val bytes = try {
                java.util.Base64.getDecoder().decode(text ?: return emptySet())
            } catch (e: IllegalArgumentException) {
                return emptySet()
            }
            val buffer = java.nio.ByteBuffer.wrap(bytes)
            return HashSet<Long>().apply { while (buffer.remaining() >= 8) add(buffer.getLong()) }
        }

        private fun putOwed(edit: SharedPreferences.Editor, accountName: String, owed: Set<String>): SharedPreferences.Editor {
            val key = SyncPreferences.contactCardResignOwedKey(accountName)
            return if (owed.isEmpty()) edit.remove(key) else edit.putStringSet(key, HashSet(owed))
        }
    }

    companion object {
        private const val TAG = "ContactsSync"
        private const val DEBUG_TAG = "DebugCommand"
        private const val EXPORT_PAGE = 50
        private const val HEADER_PAGE = 100

        /** Between two reads of the look at every contact, and after each contact taken: as the download paces its reads. */
        private const val PACE_MS = 100L

        /** How many contacts the look reads one by one between two records of where it stands ([Progress]). */
        private const val KEEP_EVERY = 20

        /**
         * A contact id's digest in a look's record ([Progress.seen]): the first 64 bits of its SHA-256, so the record of
         * thousands of contacts stays small (eight bytes each). Two ids that share one would have the second taken as
         * judged: about one chance in 10^11 for an account of 20,000 contacts, and the contact would only keep its warning.
         */
        fun digest(id: String): Long =
            java.nio.ByteBuffer.wrap(java.security.MessageDigest.getInstance("SHA-256").digest(id.toByteArray(Charsets.UTF_8))).long

        /** The contacts whose wait for their own upload this process logged at info level already ([take], [waitsLine]). */
        private val waitLogged: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

        /** The contacts one run reads again and sends at most; those after them wait for the next sync, owed still. */
        const val MAX_TAKEN_PER_RUN = 100

        /** The reason a run fails with when the pass met a failure about the connection or the session. */
        const val STOP_REASON = "Could not re-sign a contact's encrypted card on Proton"

        /** Why the pass stops, failing nothing, once the account holds another session than its sync started with ([keptForSession]). */
        const val SESSION_REPLACED = "the account's session was replaced meanwhile (a restore or a new sign-in): what the pass " +
            "kept is dropped, and the next sync looks at every contact again"

        /**
         * Read after each store of the pass's state of [accountName] (2.2.10, review finding R7-ACC-REV-2): it stays while
         * the account still holds the session its sync started with ([ownsSession]); otherwise everything kept goes
         * ([State.forget]) and the pass stops for this run, failing nothing ([Stop]). A backup restored over the account
         * meanwhile stores another session, which may be another Proton identity's, then forgets the pass's state
         * (backup.ImportManager.overwriteInPlace): a look of the former identity that stored after the restore's wipe kept
         * "looked at every contact", with that identity's ids, for the restored one, whose cards the pass then never looked
         * at. Read after the store, never before it: a store the restore's last forget comes after goes with it, and one
         * after that finds the restored session here. The syncs the restore asks for look at every contact of the identity
         * it restored. A new sign-in of the account (another session) drops what the look kept too: its next sync looks
         * again, and finds the cards already re-signed verified.
         */
        internal fun keptForSession(prefs: SharedPreferences, accountName: String, ownsSession: () -> Boolean) {
            if (ownsSession()) return
            State.forget(prefs, accountName)
            throw Stop(SESSION_REPLACED, failsRun = false)
        }

        /** [Stop] for Proton's failed answer [code] (Code [protonCode]): it fails the run only when about the connection or the session. */
        private fun stopFor(code: Int, protonCode: Int?, what: String): Stop =
            Stop(
                "$STOP_REASON (could not $what): HTTP $code" + (protonCode?.let { ", Proton code $it" } ?: ""),
                httpCode = code,
                failsRun = ContactUploadRefusals.isTransient(code, protonCode),
            )

        /** The accounts whose pass met a fault the phone did not expect in this process: tried again after the next start. */
        private val faultedInProcess: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

        fun scanLine(accountName: String, from: Progress? = null): String =
            "Contact card re-sign for $accountName: looking once at every contact for encrypted cards versions up to 2.2.7 " +
                "signed over another text than they encrypted" +
                (from?.let { " (going on from export page ${it.page}, ${it.seen.size} contact(s) judged before, ${it.owed.size} owed)" } ?: "") +
                " (B-100)"

        fun resignedLine(contactId: String, cards: Int): String =
            "Contact card of contact=$contactId (type 3): signed again over its text as it decrypts, which versions up to " +
                "2.2.7 had signed with each line's end trimmed" + (if (cards > 1) " ($cards cards)" else "") +
                "; its content and its other cards as Proton has them (B-100)"

        /**
         * Why an owed contact waits: its phone copy holds an edit not sent yet. Worded for every reason a contact is owed
         * (a card to re-sign, one that did not decrypt in the look, one Proton refused to give), none of which it claims.
         */
        fun waitsLine(contactId: String, rawContactId: Long): String =
            "Contact card re-sign: contact=$contactId is owed a look, and raw contact $rawContactId holds an edit not sent " +
                "yet: its upload signs its cards again, and a later sync looks at it again (B-100)"

        fun leftAloneLine(contactId: String): String =
            "Contact card of contact=$contactId (type 3): its signature verifies over neither its text nor the text " +
                "versions up to 2.2.7 signed; left alone, and Proton's web keeps flagging it (B-100)"

        fun undecryptableLine(contactId: String): String =
            "Contact card of contact=$contactId (type 3) does not decrypt with the keys of the account; the one-time " +
                "re-sign leaves the contact alone (B-100)"

        fun summaryLine(accountName: String, tally: Tally, owed: Int): String =
            "Contact card re-sign for $accountName: " +
                (if (tally.looked > 0) "${tally.looked} contact(s) looked at, ${tally.found} signed the way versions up to 2.2.7 signed them, " else "") +
                "${tally.resigned} re-signed, ${tally.waiting} wait for their own upload, ${tally.leftAlone} left alone " +
                "(signed by no user key), ${tally.undecryptable} not decrypting, ${tally.refused} refused by Proton, " +
                "${tally.gone} gone from Proton, ${tally.failed} failed; " +
                if (owed == 0) "done for this account (B-100)" else "$owed still to do (B-100)"

        /**
         * The debug verb contact_resign (SyncSettingsActivity.handleDebugCommand, debug builds only), under the
         * account's contacts sync lock: show (read-only: what the pass kept, then every contact judged as its scan
         * judges it: each one whose phone copy the look would make whole, LegacyPhoneCopies, and each one not clean by
         * id with its verdict, and whether its phone copy holds an edit not sent yet), run (the pass now, from the
         * start: what it kept is forgotten first) and reset (what it kept is forgotten, so the next contacts sync runs
         * it, its look included). Logs DebugCommand and ContactsSync.
         */
        fun debug(context: Context, account: Account, ab: Account, mode: String, deps: BackupDependenciesEntryPoint, dao: ContactSyncDao) {
            var started = false
            SyncUtils.withSyncLock("contacts", ab.name, DEBUG_TAG) {
                started = true
                runBlocking { debugLocked(context, account, ab, mode, deps, dao) }
            }
            if (!started) SyncLog.w(DEBUG_TAG, "contact_resign ignored: a contacts sync of '${account.name}' is running; try again after it")
        }

        private suspend fun debugLocked(
            context: Context, account: Account, ab: Account, mode: String, deps: BackupDependenciesEntryPoint, dao: ContactSyncDao,
        ) {
            val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
            faultedInProcess -= account.name
            if (mode == "reset") {
                State.forget(prefs, account.name)
                SyncLog.i(DEBUG_TAG, "contact_resign reset: the next contacts sync of '${account.name}' looks at every contact again")
                return
            }
            if (mode != "show" && mode != "run") {
                SyncLog.w(DEBUG_TAG, "contact_resign: unknown mode '$mode' (show, run or reset)")
                return
            }
            SyncUtils.ensureKeysUnlocked(account, deps.sessionManager()::signedInSession, deps.keyManager(), deps.apiClient(), DEBUG_TAG)
            // The session this run works with, as a sync's preflight reads it: what the pass keeps stays only while the
            // account holds it (keptForSession).
            val sessionUid = deps.sessionManager().signedInSession(account.name)?.uid.orEmpty()
            val client = context.contentResolver.acquireContentProviderClient(ContactsContract.AUTHORITY)
            if (client == null) {
                SyncLog.w(DEBUG_TAG, "contact_resign: no contacts provider on this phone")
                return
            }
            val pass = ContactCardResignPass(context, deps.apiClient(), deps.contactDecryptor(), dao, PhoneCopyStore(client, ab))
            val owed = State.owed(prefs, account.name)
            val progress = State.progress(prefs, account.name)
            SyncLog.i(
                DEBUG_TAG,
                "contact_resign $mode for '${account.name}': looked at every contact=${State.scanned(prefs, account.name)}, " +
                    (progress?.let { "look under way at export page ${it.page} with ${it.seen.size} judged, " } ?: "") +
                    "owed=${owed.size} $owed, user keys incomplete=${SyncUtils.userKeysIncomplete(account.name)} " +
                    "(readable ones: ${SyncUtils.readableUserKeysIncomplete(account.name)})"
            )
            val rowDirty = rowDirtyOn(context, ab)
            try {
                if (mode == "run") {
                    State.forget(prefs, account.name)
                    pass.run(account.name, rowDirty) { deps.sessionManager().isAccountsSession(account.name, sessionUid) }
                } else {
                    pass.show(account.name, dao, rowDirty)
                }
            } catch (e: Stop) {
                SyncLog.w(DEBUG_TAG, "contact_resign $mode stopped: ${e.reason}")
            } finally {
                client.close()
            }
        }

        /** Whether raw contact `raw` of [ab] holds an edit not sent yet, read as the sync reads it: no cursor reads as one. */
        private fun rowDirtyOn(context: Context, ab: Account): (Long) -> Boolean = { raw ->
            context.contentResolver.query(
                ContactsContract.RawContacts.CONTENT_URI,
                arrayOf(ContactsContract.RawContacts.DIRTY),
                "${ContactsContract.RawContacts._ID} = ? AND ${ContactsContract.RawContacts.ACCOUNT_NAME} = ? AND " +
                    "${ContactsContract.RawContacts.ACCOUNT_TYPE} = ?",
                arrayOf(raw.toString(), ab.name, ab.type),
                null
            )?.use { c -> c.moveToFirst() && c.getInt(0) == 1 } ?: true
        }
    }

    /**
     * The debug verb's show: the scan, read-only, each contact whose phone copy the look would make whole logged as it is
     * found ([completeCopy]), then each one not clean with its verdict.
     */
    private suspend fun show(accountName: String, dao: ContactSyncDao, rowDirty: (Long) -> Boolean) {
        val scan = scan(accountName, allContactIds(accountName))
        for ((id, verdict) in scan.verdicts) {
            val raw = dao.getByProtonId(accountName, id)?.androidRawContactId
            val edit = if (raw != null && rowDirty(raw)) ", raw contact $raw holds an edit not sent yet (its upload signs it)" else ""
            SyncLog.i(DEBUG_TAG, "  contact=$id: ${verdict.name}$edit")
        }
        scan.unread.forEach { SyncLog.i(DEBUG_TAG, "  contact=$it: Proton refused to give it") }
        val counts = scan.verdicts.values.groupingBy { it.name }.eachCount()
        SyncLog.i(
            DEBUG_TAG,
            "contact_resign show: ${scan.looked} contact(s) looked at" + (if (scan.unchecked) " before a card could not be checked" else "") +
                ", ${scan.looked - scan.verdicts.size} clean, $counts, ${scan.unread.size} unread, ${scan.completed} whose phone copy " +
                "shows less than Proton has; sends and writes nothing"
        )
    }
}
