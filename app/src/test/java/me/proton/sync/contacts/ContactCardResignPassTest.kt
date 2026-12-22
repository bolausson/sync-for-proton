package me.proton.sync.contacts

import me.proton.sync.SyncPreferences
import me.proton.sync.backup.BackupSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.File

/**
 * The one-time re-sign of the encrypted cards versions up to 2.2.7 signed over another text (2.2.10, B-100, the owner's
 * "Re-sign them once"; ContactCardResignPass): run by the contacts sync after its upload, once per account by a stored
 * mark, never while a user key of the account is missing, its look at every contact resumed where an interrupted one
 * stood (the second review), one contact at a time under the usual refusal and passing-failure rules, a contact with an
 * edit still on the phone left to its own upload. Which cards: crypto.ContactCardResignTest. Made-up accounts and ids only.
 */
class ContactCardResignPassTest {

    private val account = "resign-a@example.test"

    private fun source(path: String) = File("src/main/java/me/proton/sync/$path").readText().replace("\r\n", "\n")

    private val pass: String by lazy { source("contacts/ContactCardResignPass.kt") }
    private val adapter: String by lazy { source("contacts/ContactsSyncAdapter.kt") }
    private val decryptor: String by lazy { source("crypto/ContactDecryptor.kt") }

    /** [text] without comment lines, its whitespace runs made one space, for checking the shape of code. */
    private fun code(text: String) = text.lines()
        .filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
        .joinToString(" ").replace(Regex("\\s+"), " ")

    /** The code of the function that starts with [signature] in [text], up to its closing brace at [indent] spaces. */
    private fun body(text: String, signature: String, indent: String = "    "): String {
        assertTrue("$signature not found", text.contains(signature))
        return code(text.substringAfter(signature).substringBefore("\n$indent}\n"))
    }

    // ---- What it keeps between runs --------------------------------------------------------------------------------------

    @Test
    fun `it looks at every contact once, then owes only what it found, and is done once it owes none`() {
        val prefs = FakePrefs()
        val state = ContactCardResignPass.State
        assertFalse(state.scanned(prefs, account))
        assertFalse(state.done(prefs, account))

        state.storeScan(prefs, account, setOf("c1", "c2"))
        assertTrue(state.scanned(prefs, account))
        assertEquals(setOf("c1", "c2"), state.owed(prefs, account))
        assertFalse(state.done(prefs, account))
        // Another account's pass is its own.
        assertFalse(state.scanned(prefs, "resign-b@example.test"))

        state.storeOwed(prefs, account, setOf("c2"))
        assertEquals(setOf("c2"), state.owed(prefs, account))
        val stored = prefs.values[SyncPreferences.contactCardResignOwedKey(account)]
        state.storeOwed(prefs, account, setOf("c2"))
        assertTrue("nothing written when unchanged", prefs.values[SyncPreferences.contactCardResignOwedKey(account)] === stored)
        state.storeOwed(prefs, account, emptySet())
        assertFalse(prefs.contains(SyncPreferences.contactCardResignOwedKey(account)))
        assertTrue(state.done(prefs, account))

        // A look that found nothing is done at once.
        val none = FakePrefs()
        state.storeScan(none, account, emptySet())
        assertTrue(state.done(none, account))
        assertFalse(none.contains(SyncPreferences.contactCardResignOwedKey(account)))

        // The debug verb's run and reset forget it all, so the next run looks at every contact again.
        state.forget(prefs, account)
        assertFalse(state.scanned(prefs, account))
        assertFalse(state.done(prefs, account))
    }

    @Test
    fun `an interrupted look goes on where it stood, and its record goes once it is done (second review)`() {
        val prefs = FakePrefs()
        val state = ContactCardResignPass.State
        assertNull("no look under way", state.progress(prefs, account))

        // After a page: where it stands, the contacts it judged and what it owes so far.
        val judged = setOf("c1", "c2", "c3").map { ContactCardResignPass.digest(it) }.toSet()
        state.storeProgress(prefs, account, ContactCardResignPass.Progress(page = 3, seen = judged, owed = setOf("c2")))
        val resumed = state.progress(prefs, account)!!
        assertEquals(3, resumed.page)
        assertEquals(judged, resumed.seen)
        assertEquals(setOf("c2"), resumed.owed)
        // Not done and not looked at: the next run resumes the look, and takes nothing owed before it ends.
        assertFalse(state.scanned(prefs, account))
        assertFalse(state.done(prefs, account))
        assertEquals(setOf("c2"), state.owed(prefs, account))
        // Another account's look is its own.
        assertNull(state.progress(prefs, "resign-b@example.test"))

        // The look done: what it found owed, its record gone.
        state.storeScan(prefs, account, setOf("c2", "c9"))
        assertNull(state.progress(prefs, account))
        assertFalse(prefs.contains(SyncPreferences.contactCardResignPageKey(account)))
        assertFalse(prefs.contains(SyncPreferences.contactCardResignSeenKey(account)))
        assertEquals(setOf("c2", "c9"), state.owed(prefs, account))

        // The debug verb's run and reset forget a look under way too.
        state.forget(prefs, account)
        state.storeProgress(prefs, account, ContactCardResignPass.Progress(page = 1, seen = judged, owed = emptySet()))
        state.forget(prefs, account)
        assertNull(state.progress(prefs, account))
        assertFalse(prefs.contains(SyncPreferences.contactCardResignSeenKey(account)))
    }

    @Test
    fun `the record of the contacts a look judged is eight bytes each, and reads back as it was kept`() {
        val ids = (1..500).map { "contactTestId$it==" }
        val digests = ids.map { ContactCardResignPass.digest(it) }.toSet()
        assertEquals("no two of these ids share a digest", ids.size, digests.size)
        // The same id, the same digest, in every process.
        assertEquals(ContactCardResignPass.digest("contactTestId1=="), ContactCardResignPass.digest("contactTestId1=="))
        val text = ContactCardResignPass.State.digestsText(digests)
        assertEquals(java.util.Base64.getEncoder().encodeToString(ByteArray(500 * 8)).length, text.length)
        assertEquals(digests, ContactCardResignPass.State.digestsOf(text))
        assertEquals(emptySet<Long>(), ContactCardResignPass.State.digestsOf(ContactCardResignPass.State.digestsText(emptySet())))
        // A record that cannot be read is none: the look reads those contacts again rather than skip them.
        assertEquals(emptySet<Long>(), ContactCardResignPass.State.digestsOf(null))
        assertEquals(emptySet<Long>(), ContactCardResignPass.State.digestsOf("not base64 !"))
    }

    @Test
    fun `its keys go with the account and move with a rename, and never into a backup`() {
        for (key in listOf(
            SyncPreferences.contactCardResignScannedKey(account), SyncPreferences.contactCardResignOwedKey(account),
            SyncPreferences.contactCardResignPageKey(account), SyncPreferences.contactCardResignSeenKey(account),
        )) {
            assertEquals(key, listOf(account), SyncPreferences.accountNamesOfKey(key))
            assertEquals(key, mapOf(key to account), SyncPreferences.keysOfRemovedAccounts(listOf(key), setOf("other@example.test")))
            assertFalse(key, BackupSettings.isExportable(key))
        }
        assertEquals(
            SyncPreferences.contactCardResignOwedKey("renamed"),
            SyncPreferences.renamedAccountKey(SyncPreferences.contactCardResignOwedKey(account), account, "renamed"),
        )
    }

    @Test
    fun `a backup restored over the account drops what the pass kept, which may be another identity's`() {
        // Review finding ACC-3: "Work" of identity A had finished its look; a backup whose "Work" is identity B restored
        // over it kept the mark, and the pass never looked at B's cards.
        val prefs = FakePrefs()
        val state = ContactCardResignPass.State
        state.storeScan(prefs, account, setOf("c1"))
        state.storeProgress(prefs, "resign-b@example.test", ContactCardResignPass.Progress(page = 2, seen = setOf(1L), owed = setOf("c9")))
        state.forget(prefs, account)
        for (key in listOf(
            SyncPreferences.contactCardResignScannedKey(account), SyncPreferences.contactCardResignOwedKey(account),
            SyncPreferences.contactCardResignPageKey(account), SyncPreferences.contactCardResignSeenKey(account),
        )) assertFalse(key, prefs.contains(key))
        assertFalse(state.scanned(prefs, account))
        // Another account's stays.
        assertEquals(setOf("c9"), state.owed(prefs, "resign-b@example.test"))
        // The restore's wipe (ImportManager.wipeLocalAccountData, which overwriteInPlace runs) forgets them by name.
        val wipe = body(
            File("src/main/java/me/proton/sync/backup/ImportManager.kt").readText().replace("\r\n", "\n"),
            "private suspend fun wipeLocalAccountData(",
        )
        val ranges = wipe.indexOf("remove(SyncPreferences.lastSyncFailedKey(displayName, type))")
        val forgotten = wipe.indexOf("me.proton.sync.contacts.ContactCardResignPass.State.forget(prefs, displayName)")
        assertTrue(wipe, ranges >= 0 && forgotten > ranges)
    }

    @Test
    fun `what a pass of a replaced session stores goes, and the pass stops failing nothing`() {
        // Review finding R7-ACC-REV-2: a contacts sync of identity A still looking at every contact while a backup whose
        // "Work" is identity B was restored over it stored "looked at every contact", with A's ids, after the restore's wipe
        // had forgotten the marks; B's pass then took only A's ids and never looked at B's cards.
        val prefs = FakePrefs()
        val state = ContactCardResignPass.State
        val other = "resign-b@example.test"
        // Still the session the sync started with: what it stored stays.
        state.storeScan(prefs, account, setOf("c1"))
        ContactCardResignPass.keptForSession(prefs, account) { true }
        assertTrue(state.scanned(prefs, account))
        // Another one by now: everything goes, and the pass stops for this run without failing it.
        state.storeProgress(prefs, account, ContactCardResignPass.Progress(page = 3, seen = setOf(7L), owed = setOf("c2")))
        state.storeProgress(prefs, other, ContactCardResignPass.Progress(page = 2, seen = setOf(1L), owed = setOf("c9")))
        val stop = try {
            ContactCardResignPass.keptForSession(prefs, account) { false }
            null
        } catch (e: ContactCardResignPass.Stop) {
            e
        }
        assertTrue(stop != null && !stop.failsRun)
        assertEquals(ContactCardResignPass.SESSION_REPLACED, stop!!.reason)
        for (key in listOf(
            SyncPreferences.contactCardResignScannedKey(account), SyncPreferences.contactCardResignOwedKey(account),
            SyncPreferences.contactCardResignPageKey(account), SyncPreferences.contactCardResignSeenKey(account),
        )) assertFalse(key, prefs.contains(key))
        // Another account's stays.
        assertEquals(setOf("c9"), state.owed(prefs, other))
        // Every store of the pass is checked, after the store: a store the restore's last forget comes after goes with it,
        // and one after that finds the restored session.
        val run = body(pass, "suspend fun run(accountName: String, rowDirty: (Long) -> Boolean, ownsSession: () -> Boolean): Tally? {")
        assertEquals(run, 3, Regex(Regex.escape("State.store")).findAll(run).count())
        for (store in listOf(
            "State.storeProgress(prefs, accountName, it)", "State.storeScan(prefs, accountName, owed)", "State.storeOwed(prefs, accountName, owed)",
        )) {
            assertTrue(store, run.contains("$store keptForSession(prefs, accountName, ownsSession)"))
        }
        // The restore forgets the marks once more after it stored the restored session, next to the keys.
        val restore = body(source("backup/ImportManager.kt"), "private suspend fun overwriteInPlace(")
        val provisioned = restore.indexOf("AccountProvisioner.provision(")
        val tail = restore.substringAfter("} finally {")
        assertTrue(restore, provisioned in 0 until restore.indexOf("} finally {"))
        val keys = tail.indexOf("me.proton.sync.SyncUtils.forgetKeys(keyManager, acct.displayName)")
        val marks = tail.indexOf(
            "me.proton.sync.contacts.ContactCardResignPass.State.forget( PreferenceManager.getDefaultSharedPreferences(context), acct.displayName )"
        )
        assertTrue(tail, keys >= 0 && marks > keys)
    }

    @Test
    fun `the phone's record takes Proton's new modify time only when it held Proton's copy from before`() {
        // The rule is every such change's (ContactRecordTimes.afterOwnChange, tested there): held the copy the pass read,
        // the next sync need not download it again; behind Proton, or far ahead of it, the next sync does.
        assertEquals(2_000L, ContactRecordTimes.afterOwnChange(recorded = 1_500L, before = 1_500L, after = 2_000L))
        assertNull(ContactRecordTimes.afterOwnChange(recorded = 1_000L, before = 1_500L, after = 2_000L))
        val record = body(pass, "private suspend fun recordModifyTime(")
        assertTrue(record, record.contains("ContactRecordTimes.afterOwnChange(mapping.lastModified, before, ContactRecordTimes.modifyTimeOf(answer)) ?: return"))
        assertTrue(record, record.contains("dao.upsert(mapping.copy(lastModified = next, sentCards = null))"))
        // Before Proton's new time is read, the copy the pass itself read and judged.
        assertTrue(body(pass, "private suspend fun resignOne(").contains("recordModifyTime(accountName, id, detail.modifyTime, update.body())"))
    }

    @Test
    fun `its lines name contacts by their ids and give counts only`() {
        val id = "contactTestId0123456789=="
        val tally = ContactCardResignPass.Tally().apply { looked = 120; found = 3; resigned = 2; waiting = 1; leftAlone = 1 }
        val lines = listOf(
            ContactCardResignPass.resignedLine(id, 1),
            ContactCardResignPass.leftAloneLine(id),
            ContactCardResignPass.undecryptableLine(id),
        )
        for (line in lines) {
            assertTrue(line, line.startsWith("Contact card of contact=$id (type 3)"))
            assertTrue(line, line.endsWith("(B-100)"))
            assertFalse(line, line.contains("@"))
        }
        // An owed contact that waits for its own upload: owed for any reason (a card to re-sign, one that did not decrypt,
        // one Proton refused to give), so the line claims none of them (the second review, RESIGN-WAITS-LINE).
        val waits = ContactCardResignPass.waitsLine(id, 42L)
        assertEquals(
            "Contact card re-sign: contact=$id is owed a look, and raw contact 42 holds an edit not sent yet: its upload " +
                "signs its cards again, and a later sync looks at it again (B-100)",
            waits
        )
        assertFalse(waits, waits.contains("2.2.7"))
        assertEquals(
            "Contact card re-sign for $account: 120 contact(s) looked at, 3 signed the way versions up to 2.2.7 signed them, " +
                "2 re-signed, 1 wait for their own upload, 1 left alone (signed by no user key), 0 not decrypting, 0 refused " +
                "by Proton, 0 gone from Proton, 0 failed; 1 still to do (B-100)",
            ContactCardResignPass.summaryLine(account, tally, 1)
        )
        assertTrue(ContactCardResignPass.summaryLine(account, ContactCardResignPass.Tally(), 0).endsWith("; done for this account (B-100)"))
        // A run that only took what was owed says nothing of a look it did not make.
        assertFalse(ContactCardResignPass.summaryLine(account, ContactCardResignPass.Tally(), 0).contains("looked at"))
        // A run that only met contacts it had said wait already is a debug line: a row that stays dirty for good would
        // otherwise repeat it at every sync.
        assertTrue(ContactCardResignPass.Tally().apply { waiting = 2 }.quiet())
        assertFalse(ContactCardResignPass.Tally().apply { waiting = 2; newlyWaiting = 1 }.quiet())
        assertFalse(tally.quiet())
        for (field in listOf<ContactCardResignPass.Tally.() -> Unit>(
            { looked = 1 }, { found = 1 }, { resigned = 1 }, { leftAlone = 1 }, { undecryptable = 1 }, { refused = 1 }, { gone = 1 }, { failed = 1 },
        )) {
            assertFalse(ContactCardResignPass.Tally().apply(field).quiet())
        }
        assertTrue(ContactCardResignPass.scanLine(account).endsWith("than they encrypted (B-100)"))
        assertTrue(ContactCardResignPass.scanLine(account, ContactCardResignPass.Progress(4, setOf(1L, 2L), setOf("c1"))).endsWith(
            "than they encrypted (going on from export page 4, 2 contact(s) judged before, 1 owed) (B-100)"
        ))
    }

    // ---- Where and how it runs ------------------------------------------------------------------------------------------

    @Test
    fun `the contacts sync runs it once the sync and its upload are done, with the phone's unsent edits as the sync reads them`() {
        // After performContactsSync returned, in the same run under the account's session; not inside performContactsSync,
        // which it would grow (the ART limits), nor inside the branch that holds uploads: Proton's own content goes up.
        val sync = body(adapter, "private fun doPerformSync(")
        val perform = sync.indexOf("performContactsSync(account, parentAccountName, provider, syncResult)")
        val resign = sync.indexOf("resignLegacyCards(account, parentAccountName, provider, syncResult, syncSessionUid)")
        assertTrue(sync, perform >= 0 && resign > perform)
        assertTrue(sync, resign < sync.indexOf("SyncUtils.savePostSyncResult("))
        assertTrue(sync, sync.substring(sync.indexOf("val err = SyncUtils.runUninterruptible {"), resign)
            .contains("AuthInterceptor.withAccount(parentAccountName) {"))
        assertFalse(body(adapter, "private suspend fun performContactsSync(").contains("resignLegacyCards("))
        val glue = body(adapter, "private suspend fun resignLegacyCards(")
        assertTrue(glue, glue.contains(
            "ContactCardResignPass(context, apiClient, contactDecryptor, contactSyncDao, phone).runInSync( parentAccountName, " +
                "{ rawContactDirty(provider, account, it) == 1 }, syncResult ) { sessionManager.isAccountsSession(parentAccountName, syncSessionUid) }"
        ))
        // Nothing once done, and only after a run that went through: no I/O or sign-in failure this run.
        val inSync = body(pass, "suspend fun runInSync(")
        val done = inSync.indexOf("if (State.done(prefs(), accountName) || accountName in faultedInProcess) return")
        val clean = inSync.indexOf("if (syncResult.stats.numIoExceptions > 0 || syncResult.stats.numAuthExceptions > 0) {")
        assertTrue(inSync, done in 0 until clean && clean < inSync.indexOf("run(accountName, rowDirty, ownsSession)"))
    }

    @Test
    fun `it runs once per account, never while a key is missing, and resumes from what it owes`() {
        val run = body(pass, "suspend fun run(accountName: String, rowDirty: (Long) -> Boolean, ownsSession: () -> Boolean): Tally? {")
        val done = run.indexOf("if (State.done(prefs, accountName)) return null")
        // The user keys this build can read, and nothing else (the second review, KEYS-INCOMPLETE-SCOPE): an address key
        // that did not open says nothing of a card, and a card signed by a key this build cannot read is left alone.
        val keys = run.indexOf("if (SyncUtils.readableUserKeysIncomplete(accountName)) {")
        assertFalse(run, run.contains("SyncUtils.keysIncomplete("))
        val from = run.indexOf("val from = State.progress(prefs, accountName)")
        val scan = run.indexOf(
            "val scan = scan(accountName, allContactIds(accountName), from) { State.storeProgress(prefs, accountName, it) " +
                "keptForSession(prefs, accountName, ownsSession) }"
        )
        val found = run.indexOf("owed = foundIn(scan, tally) ?: return tally")
        val stored = run.indexOf("State.storeScan(prefs, accountName, owed)")
        val loop = run.indexOf("for (id in owed.toList()) {")
        assertTrue(run, done in 0 until keys && keys < from && from < scan && scan < found && found < stored && stored < loop)
        // The look at every contact only while none was made, resumed where an interrupted one stood (its record kept as it
        // goes); an interruption after it takes up the owed ids, not the look.
        assertTrue(run, run.contains("if (!State.scanned(prefs, accountName)) {"))
        // One contact at a time, each settled one written off at once; a contact left to its own upload costs no read and
        // counts toward no cap; at most MAX_TAKEN_PER_RUN read and sent per run, paced.
        assertTrue(run, run.contains(
            "if (taken == MAX_TAKEN_PER_RUN) break val step = take(accountName, id, rowDirty, tally) " +
                "if (step == Step.WAITS) continue taken++ if (step == Step.STOPPED) break " +
                "owed = owed - id State.storeOwed(prefs, accountName, owed) keptForSession(prefs, accountName, ownsSession) " +
                "kotlinx.coroutines.delay(PACE_MS)"
        ))
        assertEquals(100, ContactCardResignPass.MAX_TAKEN_PER_RUN)
        // A failure about the connection or the session fails the sync's run, as any passing failure does; a refused contact
        // list does not (nothing to look at; the next sync asks again).
        val inSync = body(pass, "suspend fun runInSync(")
        assertTrue(inSync, inSync.contains("} catch (e: Stop) { e }"))
        val fails = inSync.indexOf("syncResult.stats.numIoExceptions++")
        assertTrue(inSync, inSync.indexOf("if (!stop.failsRun) return") in 0 until fails)
        assertTrue(inSync, inSync.contains(
            "if (stop.httpCode != 401) SyncUtils.recordSwallowedFailure(\"contacts\", accountName, stop.reason, stop.cause)"
        ))
        val stopFor = body(pass, "private fun stopFor(", indent = "        ")
        assertTrue(stopFor, stopFor.contains("failsRun = ContactUploadRefusals.isTransient(code, protonCode),"))
        // A fault the phone did not expect never turns a sync that went through into a failed one: logged, and the pass
        // waits for the app's next start (so a fault that comes back costs no look at every contact at every sync).
        val fault = inSync.substringAfter("} catch (e: Exception) {").substringBefore("SyncLog.w(TAG, \"Contact card re-sign for \$accountName stopped")
        assertTrue(fault, fault.contains("faultedInProcess += accountName"))
        assertFalse(fault, fault.contains("numIoExceptions") || fault.contains("recordSwallowedFailure"))
        assertTrue(inSync, inSync.contains("if (State.done(prefs(), accountName) || accountName in faultedInProcess) return"))
        assertTrue(inSync, inSync.contains("} catch (e: kotlinx.coroutines.CancellationException) { throw e }"))
        // A run that did nothing but meet contacts it had said wait already logs its summary at debug level.
        assertTrue(run, run.contains(
            "if (tally.quiet()) SyncLog.d(TAG, summaryLine(accountName, tally, owed.size)) else SyncLog.i(TAG, summaryLine(accountName, tally, owed.size))"
        ))
        // And cards the phone cannot read as it expects are owed for a look of their own, never a fault of the whole pass.
        val judge = body(pass, "private suspend fun judge(")
        assertTrue(judge, judge.contains("val plan = try { contactDecryptor.resignPlan(accountName, cards) } catch (e: Exception) { null }"))
        assertTrue(judge, judge.contains("val verdict = plan?.let { ContactCardResign.of(it) } ?: ContactCardResign.ContactVerdict.UNDECRYPTABLE"))
    }

    @Test
    fun `a contact with an edit still on the phone is left to its own upload, before anything is read`() {
        val take = body(pass, "private suspend fun take(")
        val dirty = take.indexOf(
            "if (raw != null && rowDirty(raw)) { tally.waiting++ if (waitLogged.add(\"\$accountName|\$id\")) { tally.newlyWaiting++ " +
                "SyncLog.i(TAG, waitsLine(id, raw)) } else { SyncLog.d(TAG, waitsLine(id, raw)) } Step.WAITS }"
        )
        assertTrue(take, dirty >= 0 && dirty < take.indexOf("resignOne(accountName, id, tally)"))
        // Refusals and failures: network and device failures stop the pass, anything else leaves that contact alone.
        assertTrue(take, take.contains("} catch (e: kotlinx.coroutines.CancellationException) { throw e }"))
        assertTrue(take, take.contains("if (ContactUploadRefusals.isPassingThrow(e)) throw Stop(STOP_REASON, e)"))
        assertTrue(take, take.contains("} catch (e: ContactDecryptor.EncryptionUnavailable) {"))
    }

    @Test
    fun `each contact is read again and judged again, and only a card still to re-sign goes up, through the usual update`() {
        val one = body(pass, "private suspend fun resignOne(")
        val read = one.indexOf("val read = apiClient.getContact(accountName, id)")
        val judged = one.indexOf("val plan = contactDecryptor.resignPlan(accountName, detail.cards)")
        val cards = one.indexOf("val cards = contactDecryptor.resignedCards(accountName, detail.cards, plan.texts)")
        // What goes out is noted first, for an answer that never comes (SentCards).
        val noted = one.indexOf("noteSent(accountName, id, detail.modifyTime, cards)")
        val update = one.indexOf("val update = apiClient.updateContact(accountName, id, UpdateContactRequest(cards = cards))")
        assertTrue(one, read in 0 until judged && judged < cards && cards < noted && noted < update)
        assertTrue(one, one.contains("when (ContactCardResign.of(plan)) { ContactCardResign.ContactVerdict.RESIGN -> Unit"))
        assertTrue(one, one.contains("recordModifyTime(accountName, id, detail.modifyTime, update.body())"))
        assertEquals(one, 1, Regex("apiClient\\.updateContact\\(").findAll(one).count())
        assertEquals(pass, 1, Regex("apiClient\\.updateContact\\(").findAll(code(pass)).count())

        // Proton's answers under the usual rules: gone and refused leave the contact alone, the session's stop the pass.
        val answered = body(pass, "private fun answered(")
        val gone = answered.indexOf("if (ContactEditRefusals.isGone(code, protonCode)) {")
        val passing = answered.indexOf("if (ContactUploadRefusals.isTransient(code, protonCode)) throw stopFor(code, protonCode, what)")
        assertTrue(answered, gone in 0 until passing)
        assertTrue(answered, answered.contains("tally.refused++"))
        assertFalse(answered, answered.contains("errorBody"))
    }

    @Test
    fun `the look at every contact reads as the name repair does and sends nothing`() {
        val scan = body(pass, "suspend fun scan(accountName: String, expected: Set<String>, from: Progress? = null, keep: ((Progress) -> Unit)? = null): Scan {")
        assertTrue(scan, scan.contains("apiClient.exportContacts(accountName, page, EXPORT_PAGE)"))
        assertTrue(scan, scan.contains("var page = from?.page ?: 0"))
        // Where it stands is kept after each full page (the second review, RESIGN-SCAN-NOT-RESUMABLE).
        assertTrue(scan, scan.contains("page++ keep?.invoke(look.progress(page)) kotlinx.coroutines.delay(PACE_MS)"))
        assertTrue(scan, scan.contains("return readSkipped(accountName, expected, look, page, keep)"))
        val skipped = body(pass, "private suspend fun readSkipped(")
        // Every contact the export skipped, by the record of those judged (a resumed look's included), read on its own.
        assertTrue(skipped, skipped.contains("for (id in expected) { if (digest(id) in look.seen) continue"))
        assertTrue(skipped, skipped.contains("apiClient.getContact(accountName, id)"))
        assertTrue(skipped, skipped.contains("if (++read % KEEP_EVERY == 0) keep?.invoke(look.progress(page))"))
        assertFalse(scan + skipped, (scan + skipped).contains("updateContact"))
        // A contact Proton refused to give is owed, so its own read meets the refusal rules; one that did not decrypt is
        // owed too, for a look of its own (a sign-out meanwhile closes the keys: that must not settle it for good).
        assertTrue(skipped, skipped.contains("look.unread(id)"))
        val look = body(pass, "private class Look(")
        assertTrue(look, look.contains(
            "if (verdict == ContactCardResign.ContactVerdict.RESIGN || verdict == ContactCardResign.ContactVerdict.UNDECRYPTABLE) add(id)"
        ))
        assertTrue(look, look.contains("addAll(unread)"))
        assertTrue(look, look.contains("LinkedHashSet(owedBefore)"))
        // A contact counts as judged only once it was: one that could not be checked is read again by the next run.
        val judge = body(pass, "private suspend fun judge(")
        val unchecked = judge.indexOf("if (verdict == ContactCardResign.ContactVerdict.NOT_CHECKED) return false")
        assertTrue(judge, unchecked >= 0 && unchecked < judge.indexOf("look.judged(id, verdict)"))
        assertTrue(look, look.contains("fun judged(id: String, verdict: ContactCardResign.ContactVerdict) { seen += digest(id)"))
        val found = body(pass, "private fun foundIn(scan: Scan, tally: Tally): Set<String>? {")
        assertTrue(found, found.contains("return scan.owed"))
        // And its own look settles it: left alone when it still does not decrypt, logged once.
        val one = body(pass, "private suspend fun resignOne(")
        assertTrue(one, one.contains(
            "ContactCardResign.ContactVerdict.UNDECRYPTABLE -> { tally.undecryptable++ SyncLog.w(TAG, undecryptableLine(id)) return Step.SETTLED }"
        ))
    }

    @Test
    fun `the decryptor judges type 3 cards with the user keys only and re-signs them as it signs an upload`() {
        val plan = body(decryptor, "internal fun resignPlan(accountName: String, cards: List<ContactCard>): ContactCardResign.Plan {")
        assertTrue(plan, plan.contains("if (card.type != ContactCard.TYPE_ENCRYPTED_AND_SIGNED) continue"))
        assertTrue(plan, plan.contains(
            "val verdict = ContactCardResign.verdict(card.signature, text) { keyManager.checkCardSignature(accountName, it, signature) }"
        ))
        // A card plaintext despite its type was never one versions up to 2.2.7 wrote: never re-signed.
        assertTrue(plan, plan.contains(
            ".let { if (it == ContactCardResign.Verdict.RESIGN && !armored) ContactCardResign.Verdict.LEAVE else it }"
        ))
        assertTrue(plan, plan.contains("return ContactCardResign.Plan(verdicts, emptyMap(), undecryptable = true)"))
        assertFalse(plan, plan.contains("SyncLog"))
        val resigned = body(decryptor, "internal fun resignedCards(accountName: String, cards: List<ContactCard>, texts: Map<Int, String>): List<ContactCard> = try {")
        assertTrue(resigned, resigned.contains("encrypt = { keyManager.encrypt(accountName, it) }"))
        assertTrue(resigned, resigned.contains("sign = { keyManager.signWithUserKey(accountName, it) }"))
        // The same calls encryptContactCards encrypts and signs a type 3 card with.
        val upload = body(decryptor, "fun encryptContactCards(accountName: String, vCardString: String): List<ContactCard> {")
        assertTrue(upload, upload.contains("data = keyManager.encrypt(accountName, texts.encrypted)"))
        assertTrue(upload, upload.contains("signature = keyManager.signWithUserKey(accountName, texts.encryptedSignatureText)"))
    }

    @Test
    fun `a card that did not decrypt because the account's keys were gone is no verdict, so the contact stays owed`() {
        // RESIGN-UNDECRYPTABLE-SETTLED (the third B-120 review): a restore over the account (or a sign-out) during the
        // pass closed the keys, every contact it then read failed to decrypt, and each was settled for good as one that
        // does not decrypt. Now only a card no key of an open ring opens is that.
        val plan = body(decryptor, "internal fun resignPlan(accountName: String, cards: List<ContactCard>): ContactCardResign.Plan {")
        assertTrue(plan, plan.contains("keyManager.decryptWithOpenKeys(accountName, card.data)"))
        assertFalse(plan, plan.contains("keyManager.decrypt(accountName"))
        assertTrue(plan, plan.contains(
            "if (text == null) { verdicts[place] = ContactCardResign.Verdict.NOT_CHECKED " +
                "return ContactCardResign.Plan(verdicts, emptyMap(), undecryptable = false) }"
        ))
        // Null for no ring, or for one a sign-out or a restore closed while it decrypted (a closed ring holds no keys).
        val open = body(source("crypto/KeyManager.kt"), "fun decryptWithOpenKeys(accountName: String, armoredMessage: String): String? {")
        assertTrue(open, open.contains("val ring = goKeyRings[accountName] ?: return null"))
        assertTrue(open, open.contains("ring.decryptArmored(armoredMessage) } catch (e: Exception) { if (ring.countKeys() <= 0) null else throw e }"))
        // Such a plan is NOT_CHECKED, which stops the pass for this run with the contact owed, and stops a look unmarked.
        assertEquals(
            me.proton.sync.crypto.ContactCardResign.ContactVerdict.NOT_CHECKED,
            me.proton.sync.crypto.ContactCardResign.of(
                me.proton.sync.crypto.ContactCardResign.Plan(
                    mapOf(0 to me.proton.sync.crypto.ContactCardResign.Verdict.NOT_CHECKED), emptyMap(), undecryptable = false
                )
            )
        )
        val one = body(pass, "private suspend fun resignOne(")
        assertTrue(one, one.substringAfter("ContactCardResign.ContactVerdict.NOT_CHECKED -> {").substringBefore("}").contains("return Step.STOPPED"))
        val judge = body(pass, "private suspend fun judge(")
        assertTrue(judge, judge.contains("if (verdict == ContactCardResign.ContactVerdict.NOT_CHECKED) return false"))
    }

    @Test
    fun `the debug verb and the fixtures are wired as the other verbs are`() {
        val activity = source("settings/SyncSettingsActivity.kt")
        assertTrue(activity.contains("\"contact_resign\" -> debugContactResign(account, abAccount, intent, tag)"))
        val verb = body(activity, "private fun debugContactResign(")
        assertTrue(verb, verb.contains("me.proton.sync.contacts.ContactCardResignPass.debug("))
        // Under the account's contacts sync lock, as a sync holds it.
        val debug = body(pass, "fun debug(", indent = "        ")
        assertTrue(debug, debug.contains("SyncUtils.withSyncLock(\"contacts\", ab.name, DEBUG_TAG) {"))
        val locked = body(pass, "private suspend fun debugLocked(", indent = "        ")
        assertTrue(locked, locked.contains(
            "if (mode == \"run\") { State.forget(prefs, account.name) " +
                "pass.run(account.name, rowDirty) { deps.sessionManager().isAccountsSession(account.name, sessionUid) } }"
        ))
        assertTrue(locked, locked.contains("val sessionUid = deps.sessionManager().signedInSession(account.name)?.uid.orEmpty()"))
        assertTrue(locked, locked.contains("pass.show(account.name, dao, rowDirty)"))
        val show = body(pass, "private suspend fun show(")
        assertFalse(show, show.contains("updateContact") || show.contains("State.store") || show.contains("forget"))

        val fixture = code(source("contacts/ContactCardFixture.kt"))
        assertTrue(fixture, fixture.contains(
            "val encryptedCovers = if (shape.startsWith(\"pin-\")) texts.encryptedSignatureText else ContactCardResign.legacySignedText(texts.encrypted)"
        ))
        // The second review's 2.2.7 signed card: its setting carried by a phone edit.
        assertTrue(fixture, fixture.contains("\"pin-legacy\" -> ContactCardResign.legacySignedText(texts.signed)"))

        val file = File("../tools/debug/sync-debug.sh")
        Assume.assumeTrue("no debug script in this source tree", file.exists())
        val script = file.readText().replace("\r\n", "\n")
        assertTrue(script.contains("\n  contact-resign)\n"))
        assertTrue(script.contains("case \"\$3\" in show|run|reset) ;; *) usage ;; esac"))
        assertTrue(script.contains("--es debug_command contact_resign --es account \"\$(dq \"\$2\")\" --es mode \"\$3\""))
        assertTrue(script.contains("proton) case \"\${4:-}\" in tel-uri|multi-fn|two-addresses|email-pin|many|resign-legacy|resign-foreign|pin-foreign|pin-legacy|listed|related|po-box|labels|forms|photos|big-photo|photo-link|imported) ;;"))
    }
}
