package me.proton.sync

import me.proton.sync.account.AccountSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * A sign-out while a sync waits for an account's keys (2.2.10, B-120 review): a sync that read its session before the
 * account was removed, and waited on the account's unlock lock, unlocked the user key with it after the removal had
 * cleared the rings, and that unlock, the one call still allowed to make an account's ring, made a new ring for the
 * removed account, whose keys stayed in memory until the app ended. The session is read again under the lock
 * (SignedInUnlock, through AccountSessionManager.signedInSession), and every removal takes the session away before the
 * keys (SyncUtils.forgetKeys), the rename's former name and the restore over an account included. The session read under
 * the lock may be newer than the one the sync read before it waited: the sync judges the unlock by it (review F2). And a
 * session replaced while the unlock ran (a restore over the account, a re-authentication) counts as gone: what the unlock
 * made from the former one goes, and no further attempt starts with its credentials (review finding ACC-1). Made-up
 * accounts and values only.
 */
class SignedInUnlockTest {

    private companion object {
        const val ACCOUNT = "made-up-account"
    }

    private fun session(uid: String, mailboxPassword: String? = "made-up-mailbox-$uid") =
        AccountSession(ACCOUNT, accessToken = "made-up-access", refreshToken = "made-up-refresh", uid = uid,
            encPrivateKey = "made-up-key", mailboxPassword = mailboxPassword)

    /** A lookup that answers each read with the next of [answers] (the last one again once they run out), counting reads. */
    private class Lookup(vararg answers: AccountSession?) {
        private val queue = answers.toList()
        var reads = 0
        val fn: (String) -> AccountSession? = { name ->
            assertEquals(ACCOUNT, name)
            queue[minOf(reads++, queue.size - 1)]
        }
    }

    private fun signedOut(block: () -> Unit): SyncUtils.KeysNotUnlockedException {
        try {
            block()
        } catch (e: SyncUtils.KeysNotUnlockedException) {
            return e
        }
        fail("expected KeysNotUnlockedException")
        throw AssertionError()
    }

    @Test
    fun `an account signed out before the lock was taken unlocks nothing`() {
        val lookup = Lookup(null)
        val cleared = ArrayList<String>()
        var unlocked = false
        val e = signedOut { SignedInUnlock.run(ACCOUNT, lookup.fn, { cleared += it }) { unlocked = true } }
        assertTrue(e.signedOut)
        assertEquals(ACCOUNT, e.accountName)
        assertFalse("no key may be unlocked for a removed account", unlocked)
        // Nothing was made, so nothing to clear: the removal cleared what there was.
        assertEquals(emptyList<String>(), cleared)
        assertEquals(1, lookup.reads)
    }

    @Test
    fun `the unlock takes the session as it is now, not the one the sync read before it waited`() {
        val now = session("made-up-uid-new")
        val lookup = Lookup(now, now)
        var used: AccountSession? = null
        val result = SignedInUnlock.run(ACCOUNT, lookup.fn, { fail("nothing to clear while signed in") }) { used = it; 7 }
        assertEquals(7, result)
        assertSame(now, used)
        // Read before the unlock and once after it.
        assertEquals(2, lookup.reads)
    }

    @Test
    fun `a sign-out during the unlock drops what it unlocked`() {
        // The removal cleared the rings while the unlock ran: what the unlock made after that goes too.
        val lookup = Lookup(session("made-up-uid"), null)
        val cleared = ArrayList<String>()
        val e = signedOut { SignedInUnlock.run(ACCOUNT, lookup.fn, { cleared += it }) { "unlocked" } }
        assertTrue(e.signedOut)
        assertEquals(listOf(ACCOUNT), cleared)
    }

    @Test
    fun `a sign-out during an unlock that failed drops its keys too and says signed out, not keys locked`() {
        // A failed attempt may have made the ring before it failed; the caller must not ask a removed account to sign in.
        val lookup = Lookup(session("made-up-uid"), null)
        val cleared = ArrayList<String>()
        val e = signedOut {
            SignedInUnlock.run(ACCOUNT, lookup.fn, { cleared += it }) {
                throw SyncUtils.KeysNotUnlockedException(ACCOUNT, "made-up failure")
            }
        }
        assertTrue(e.signedOut)
        assertEquals(listOf(ACCOUNT), cleared)
        // Nobody to blame: the preflight stops quietly instead of clearing any session's key material.
        assertNull(e.sessionUid)
    }

    @Test
    fun `a session replaced during the unlock drops what it unlocked, and says replaced, not keys locked`() {
        // Review finding ACC-1: a restore over the account (ImportManager.overwriteInPlace) stored another session and
        // dropped the keys while the unlock ran with the former one's credentials, whose next attempt made the ring again
        // with the former identity's key. Up to then only a session gone counted, so that ring stayed, and the unlock
        // returned the former session.
        val before = session("made-up-uid-old")
        val now = session("made-up-uid-new")
        val cleared = ArrayList<String>()
        val e = signedOut { SignedInUnlock.run(ACCOUNT, Lookup(before, now).fn, { cleared += it }) { "unlocked" } }
        assertEquals(listOf(ACCOUNT), cleared)
        // As quiet as a sign-out: the restore or the sign-in asks for the syncs of the new session.
        assertTrue(e.signedOut)
        assertTrue(e.replaced)
        assertNull(e.sessionUid)
        assertEquals("a new sign-in or a restore replaced its session meanwhile", SignedInUnlock.why(e))
        // A failed unlock of the former session too: not the new session's failure, nobody to ask to sign in again.
        val cleared2 = ArrayList<String>()
        val failed = signedOut {
            SignedInUnlock.run(ACCOUNT, Lookup(before, now).fn, { cleared2 += it }) {
                throw SyncUtils.KeysNotUnlockedException(ACCOUNT, "made-up failure", sessionUid = it.uid)
            }
        }
        assertEquals(listOf(ACCOUNT), cleared2)
        assertTrue(failed.replaced)
        assertNull(failed.sessionUid)
    }

    @Test
    fun `the same session read again, its tokens refreshed or its id unreadable, is no replacement`() {
        val s = session("made-up-uid")
        // A refresh keeps the session's id (AccountSessionManager.updateTokens) and rotates only its tokens.
        val refreshed = s.copy(accessToken = "made-up-access-2", refreshToken = "made-up-refresh-2")
        assertEquals(5, SignedInUnlock.run(ACCOUNT, Lookup(s, refreshed).fn, { fail("nothing to clear: the same session") }) { 5 })
        // An id that could not be read (a stored one after a lost Keystore key) proves no replacement, as
        // AccountSessionManager.isAccountsSession reads it.
        assertEquals(6, SignedInUnlock.run(ACCOUNT, Lookup(s, session("")).fn, { fail("nothing to clear: unknown id") }) { 6 })
        assertEquals(7, SignedInUnlock.run(ACCOUNT, Lookup(session(""), s).fn, { fail("nothing to clear: unknown id") }) { 7 })
        // The rule itself, which also guards the unlock's later attempts (SyncUtils.doEnsureKeysUnlocked).
        assertTrue(SignedInUnlock.sameSession(s, refreshed))
        assertTrue(SignedInUnlock.sameSession(s, session("")))
        assertFalse(SignedInUnlock.sameSession(s, session("made-up-uid-other")))
        assertFalse("gone", SignedInUnlock.sameSession(s, null))
        assertEquals("the account was signed out meanwhile", SignedInUnlock.why(SignedInUnlock.signedOut(ACCOUNT)))
        assertFalse(SignedInUnlock.signedOut(ACCOUNT).replaced)
        assertTrue(SignedInUnlock.replaced(ACCOUNT).signedOut)
    }

    @Test
    fun `an unlock that fails while the account stays keeps its own failure`() {
        val lookup = Lookup(session("made-up-uid"))
        val e = signedOut {
            SignedInUnlock.run(ACCOUNT, lookup.fn, { fail("nothing to clear while signed in") }) {
                throw SyncUtils.KeysNotUnlockedException(ACCOUNT, "made-up failure")
            }
        }
        assertFalse(e.signedOut)
        assertEquals("made-up failure", e.message)
        // Other failures pass through as they are.
        val other = try {
            SignedInUnlock.run<Int>(ACCOUNT, lookup.fn, { fail("nothing to clear") }) { error("made-up") }
        } catch (e: IllegalStateException) {
            e.message
        }
        assertEquals("made-up", other)
    }

    @Test
    fun `a sign-out is a KeysNotUnlockedException only when the caller asks it`() {
        assertTrue(SignedInUnlock.signedOut(ACCOUNT).signedOut)
        assertFalse(SyncUtils.KeysNotUnlockedException(ACCOUNT, "made-up").signedOut)
        // And a failure names a session only when its thrower knows which one failed.
        assertNull(SyncUtils.KeysNotUnlockedException(ACCOUNT, "made-up").sessionUid)
        assertNull(SignedInUnlock.signedOut(ACCOUNT).sessionUid)
    }

    @Test
    fun `the unlock hands back the session it read under the lock, and its failure names that session`() {
        // Review F2: a sign-in or a restore stored a new session while the sync waited on the lock; the sync had read the
        // old one before. ensureKeysUnlocked's unlock returns the session it was given, and its failures name it.
        val before = session("made-up-uid-old")
        val now = session("made-up-uid-new")
        val unlockedWith = SignedInUnlock.run(ACCOUNT, Lookup(now, now).fn, { fail("nothing to clear while signed in") }) { it }
        assertSame(now, unlockedWith)
        assertFalse(unlockedWith.uid == before.uid)
        val e = signedOut {
            SignedInUnlock.run(ACCOUNT, Lookup(now, now).fn, { fail("nothing to clear while signed in") }) {
                throw SyncUtils.KeysNotUnlockedException(ACCOUNT, "made-up failure", sessionUid = it.uid)
            }
        }
        // Passed through as it is: the preflight clears the key material of this session, not of the one it read before.
        assertFalse(e.signedOut)
        assertEquals("made-up-uid-new", e.sessionUid)
    }

    // ---- The wiring ----

    private fun source(path: String) = File("src/main/java/me/proton/sync/$path").readText().replace("\r\n", "\n")

    /** [text] without KDoc, block comment lines and line comments, whitespace squashed. */
    private fun code(text: String): String =
        text.lines()
            .filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
            .joinToString("\n") { it.substringBefore(" // ") }
            .replace(Regex("\\s+"), " ")

    /** The text of the function that starts with [signature], up to its closing brace at four spaces. */
    private fun body(src: String, signature: String): String {
        assertTrue("$signature not found", src.contains(signature))
        return src.substringAfter(signature).substringBefore("\n    }\n")
    }

    @Test
    fun `the unlock reads the session under the lock, and again after the unlock`() {
        val utils = source("SyncUtils.kt")
        val unlock = code(body(utils, "    fun ensureKeysUnlocked("))
        // The lookup replaced the session the caller read before it waited.
        assertTrue(unlock, unlock.startsWith(" account: Account, sessionOf: (String) -> AccountSession?, keyManager: KeyManager,"))
        assertFalse(unlock, unlock.contains("session: AccountSession"))
        // It returns the session it unlocked with, none when the cached keys were fresh (review F2).
        assertTrue(unlock, unlock.contains(" tag: String ): AccountSession? { if (keyCacheIsFresh(account.name, keyManager)) return null "))
        val locked = unlock.substringAfter("lock.lock() try {")
        val check = locked.indexOf("if (keyCacheIsFresh(account.name, keyManager)) return null")
        val run = locked.indexOf("return SignedInUnlock.run(account.name, sessionOf, clear = { name -> forgetKeys(keyManager, name) }) { session ->")
        assertTrue(locked, check >= 0 && run > check)
        // The credentials come from the session read there, and every failure names it.
        val inside = locked.substring(run)
        assertTrue(inside, inside.contains(
            "val mbPassword = session.mailboxPassword ?: throw KeysNotUnlockedException(account.name, " +
                "\"No cached mailbox password for \${account.name}\", sessionUid = session.uid)"
        ))
        assertTrue(inside, inside.contains(
            "val encPrivateKey = session.encPrivateKey ?: throw KeysNotUnlockedException(account.name, " +
                "\"No cached encrypted private key for \${account.name}\", sessionUid = session.uid)"
        ))
        assertTrue(inside, inside.contains(
            "doEnsureKeysUnlocked(account, mbPassword, encPrivateKey, keyManager, apiClient, tag, session.uid) { " +
                "SignedInUnlock.sameSession(session, sessionOf(account.name)) } session }"
        ))
        // No attempt after a sign-out, nor with the credentials of a session replaced meanwhile (review finding ACC-1): the
        // next one's user key would make the ring anew.
        val attempts = code(body(utils, "    private fun doEnsureKeysUnlocked("))
        assertTrue(attempts, attempts.contains("tag: String, sessionUid: String, signedIn: () -> Boolean, ) {"))
        assertTrue(attempts, attempts.contains("for (attempt in 1..3) { if (attempt > 1 && !signedIn()) break try {"))
        assertTrue(attempts, attempts.endsWith(
            "throw KeysNotUnlockedException( account.name, \"Could not unlock keys for \${account.name} after 3 attempts: \$lastError\", " +
                "sessionUid = sessionUid, )"
        ))
    }

    @Test
    fun `the read after the unlock drops the keys for a session gone or replaced, before it throws`() {
        val run = code(body(source("SignedInUnlock.kt"), "    fun <T> run("))
        val outcome = run.indexOf("val outcome = runCatching { unlock(session) }")
        val again = run.indexOf("val now = lookup(accountName)")
        val check = run.indexOf("if (!sameSession(session, now)) { clear(accountName) throw if (now == null) signedOut(accountName) else replaced(accountName) }")
        assertTrue(run, outcome >= 0 && again > outcome && check > again)
        assertTrue(run, run.endsWith("return outcome.getOrThrow()"))
        assertTrue(code(source("SignedInUnlock.kt")).contains(
            "fun sameSession(session: AccountSession, now: AccountSession?): Boolean = now != null && " +
                "(session.uid.isEmpty() || now.uid.isEmpty() || session.uid == now.uid)"
        ))
        // The Default calendar row's load asks no sign-in for it (DefaultCalendarService: a session replaced by a sign-in
        // or a restore, or an account gone, is no expired session).
        val service = code(source("calendar/DefaultCalendarService.kt"))
        assertTrue(service, service.contains(
            "} catch (e: SyncUtils.KeysNotUnlockedException) { if (e.signedOut) failed(account.name, Kind.UNREACHABLE, " +
                "\"the keys could not be unlocked: \${SignedInUnlock.why(e)}\") else failed(account.name, Kind.AUTH, \"the keys could not be unlocked\")"
        ))
    }

    @Test
    fun `every caller reads the session while the account is on the phone`() {
        // getSession by name answers from memory after Android's Settings removed the account, and getSession with the
        // Account reads a removed account back in as an empty session.
        val manager = code(source("account/AccountSessionManager.kt"))
        assertTrue(manager, manager.contains(
            "fun signedInSession(accountName: String): AccountSession? = if (getAccount(accountName) == null) null else getSession(accountName)"
        ))
        val calls = File("src/main/java").walkTopDown().filter { it.isFile && it.name.endsWith(".kt") }.flatMap { file ->
            val text = code(file.readText())
            Regex("""ensureKeysUnlocked\(\s*([^,]+),\s*([^,]+),""").findAll(text)
                .filterNot { it.groupValues[1].trim() == "account: Account" }
                .map { file.name to it.groupValues[2].trim() }
        }.toList()
        // The eight of the sign-out fix, the B-100 re-sign pass's debug verb (ContactCardResignPass), the start-over fixture and the
        // calendar-keys verb (CalendarKeyDebug, 2.2.12), and a sync that reads the keys again for a refused calendar key (2.2.12), and
        // the backup-check verb (BackupCheckDebug, 2.2.12).
        assertEquals(calls.toString(), 13, calls.size)
        for ((file, lookup) in calls) assertTrue("$file: $lookup", lookup.endsWith("::signedInSession"))
    }

    @Test
    fun `the preflight stops quietly for a signed-out account, before the keys-locked flow`() {
        val flight = code(body(source("SyncUtils.kt"), "    fun runSyncPreflight("))
        val caught = flight.indexOf("} catch (e: KeysNotUnlockedException) {")
        // Signed out, or the session replaced meanwhile (review finding ACC-1), each said in the line (SignedInUnlock.why).
        val quiet = flight.indexOf(
            "if (e.signedOut) { SyncLog.i(tag, \"\$syncTypeLabel sync stopped for \${parentAccount.name}: \${SignedInUnlock.why(e)}\") " +
                "return PreflightResult.Abort }"
        )
        val asks = flight.indexOf("if (sessionManager.clearKeyMaterial(parentAccount.name, e.sessionUid ?: session.uid)) {")
        assertTrue(flight, caught >= 0 && quiet > caught && asks > quiet)
        // A sync of an account no longer on the phone stops before anything else, and at each later read of the session:
        // getSession with the Account read it back in as an empty session, and the checks after it asked the removed
        // account to sign in again.
        val read = "sessionManager.signedInSession(parentAccount.name) ?: return accountGone(tag, syncTypeLabel, parentAccount.name)"
        assertTrue(flight, flight.indexOf("var session = $read") in 0 until flight.indexOf("if (session.accessToken.isEmpty()) {"))
        assertEquals(flight, 3, Regex(Regex.escape(read)).findAll(flight).count())
        assertFalse(flight, flight.contains("getSession(parentAccount)"))
        val gone = code(body(source("SyncUtils.kt"), "    private fun accountGone("))
        assertTrue(gone, gone.contains(
            "SyncLog.i(tag, \"\$syncTypeLabel sync skipped for \$accountName: the account is no longer on the phone\") " +
                "return PreflightResult.Abort"
        ))
    }

    @Test
    fun `the preflight judges the unlock by the session it was made with`() {
        // Review F2: it cleared the key material of the session it read before it waited on the unlock lock, and went on
        // with that session, while the unlock had read a newer one there. A restore's stale mailbox password that failed
        // was kept, and nobody was asked to sign in again until the next run failed once more.
        val flight = code(body(source("SyncUtils.kt"), "    fun runSyncPreflight("))
        val unlock = flight.indexOf(
            "var unlockedWith: AccountSession? = null try { " +
                "unlockedWith = ensureKeysUnlocked(parentAccount, sessionManager::signedInSession, keyManager, apiClient, tag)"
        )
        assertTrue(flight, unlock >= 0)
        // The address keys' lock-out follows only an unlock of this call (none while any address key is loaded), so its
        // session is the one the unlock used.
        assertTrue(flight, flight.indexOf("throw KeysNotUnlockedException(parentAccount.name, it, sessionUid = unlockedWith?.uid)") > unlock)
        assertTrue(flight, flight.contains("if (sessionManager.clearKeyMaterial(parentAccount.name, e.sessionUid ?: session.uid)) {"))
        assertTrue(flight, flight.endsWith("return PreflightResult.Proceed(unlockedWith ?: session)"))
        assertFalse(flight, flight.contains("clearKeyMaterial(parentAccount.name, session.uid)"))
        assertFalse(flight, flight.contains("PreflightResult.Proceed(session)"))
        // Both adapters take the run's session from the result, for the session its failures are judged by.
        for (adapter in listOf("contacts/ContactsSyncAdapter.kt", "calendar/CalendarSyncAdapter.kt")) {
            assertTrue(adapter, code(source(adapter)).contains("is SyncUtils.PreflightResult.Proceed -> pf.session.uid"))
        }
    }

    @Test
    fun `every removal takes the session away before the keys, and the key cache's clock goes with them`() {
        val forget = code(body(source("SyncUtils.kt"), "    fun forgetKeys("))
        assertTrue(forget, forget.contains("keyManager.clearKeyRing(accountName) invalidateKeyCache(accountName)"))

        val settings = code(body(source("settings/SyncSettingsActivity.kt"), "    private fun removeAccount(account: Account, abAccount: Account) {"))
        val removed = settings.indexOf("am.removeAccountExplicitly(account)")
        val session = settings.indexOf("sessionManager.removeSession(account.name)")
        val keys = settings.indexOf("SyncUtils.forgetKeys(keyManager, account.name)")
        assertTrue(settings, removed >= 0 && session > removed && keys > session)
        assertFalse(settings, settings.contains("clearKeyRing("))

        val importText = source("backup/ImportManager.kt")
        val import = code(body(importText, "    private fun removeAccount("))
        assertTrue(import, import.indexOf("sessionManager.removeSession(displayName)") in 0 until
            import.indexOf("me.proton.sync.SyncUtils.forgetKeys(keyManager, displayName)"))
        // A restore over an account stores its new session (provision) before it drops the replaced one's keys, and drops
        // them just before the store too, after its wipe (found with review finding R7-ACC-REV-2): a sync still running
        // encrypted with them while its requests went out with the restored session's tokens.
        val over = code(body(importText, "    private suspend fun overwriteInPlace("))
        val drop = "me.proton.sync.SyncUtils.forgetKeys(keyManager, acct.displayName)"
        assertTrue(over, over.indexOf("AccountProvisioner.provision(") in 0 until over.lastIndexOf(drop))
        assertTrue(over, over.contains("wipeLocalAccountData(context, syncDatabase, acct.displayName) $drop AccountProvisioner.provision("))
        assertEquals(over, 2, Regex(Regex.escape(drop)).findAll(over).count())
        assertFalse(code(importText).contains("clearKeyRing("))

        val appText = source("ProtonSyncApp.kt")
        val app = code(appText)
        // The accounts listener: the sessions of the accounts gone, then their keys and those of every other name that is
        // no account here (a renamed account's former name, the name a sign-in was typed with).
        val stale = app.indexOf("val removed = accountSessionManager.removeStaleAccounts(activeNames)")
        val unowned = app.indexOf("val unowned = (removed + keys.accountNames()) - activeNames")
        assertTrue(app, stale >= 0 && unowned > stale)
        assertTrue(app, app.indexOf("unowned.forEach { SyncUtils.forgetKeys(keys, it) }") > unowned)
        assertFalse(app, app.contains("clearKeyRing("))
        // KeyManager names them from the maps keyed by the account name alone.
        val names = code(File("src/main/java/me/proton/sync/crypto/KeyManager.kt").readText().replace("\r\n", "\n"))
        assertTrue(names, names.contains(
            "fun accountNames(): Set<String> = HashSet<String>().apply { addAll(goKeyRings.keys) addAll(goUserRings.keys) addAll(goCardCheckRings.keys) }"
        ))

        // The rename (review F1): the former name's session once its account is gone, then its keys; the new name starts
        // without either. Up to 2.2.9 the rename took the session only, and nothing reached the keys.
        val helper = code(body(appText, "    private fun forgetSessionAndKeys("))
        assertTrue(helper, helper.indexOf("accountSessionManager.removeSession(accountName)") in 0 until
            helper.indexOf("SyncUtils.forgetKeys(keyManager(), accountName)"))
        val rename = code(body(appText, "    fun renameParentAccount("))
        val fresh = rename.indexOf("forgetSessionAndKeys(desired)")
        assertTrue(rename, fresh >= 0 && fresh < rename.indexOf("if (!am.addAccountExplicitly(newParent, null, null)) {"))
        val former = rename.indexOf("am.removeAccountExplicitly(oldParent) renameIsOver() forgetSessionAndKeys(oldParent.name)")
        assertTrue(rename, former > fresh)
        assertFalse(rename, rename.contains("removeSession("))
    }

    @Test
    fun `the display-name verb renames through the Display name dialog's own handler`() {
        // For the rename's check on a phone without taps (CLAUDE.md: a verb that calls the existing handler).
        val activity = code(source("settings/SyncSettingsActivity.kt"))
        assertTrue("the display_name branch", activity.contains(
            "\"display_name\" -> { val newName = intent.getStringExtra(\"name\")?.trim().orEmpty() intent.removeExtra(\"name\") " +
                "applyDisplayNameRename(account, newName) }"
        ))
        // The dialog's OK runs the same handler with the name typed, trimmed.
        assertTrue("the dialog's OK", activity.contains("val newName = input.text.toString().trim() applyDisplayNameRename(account, newName)"))
        assertTrue("its handler", activity.contains("val ok = app.renameParentAccount(account, newName)"))
        // The debug script is not part of the public source, whose build check runs these tests from app/ alone.
        val script = File("../tools/debug/sync-debug.sh")
        org.junit.Assume.assumeTrue("no debug script in this source tree", script.exists())
        val text = script.readText().replace("\r\n", "\n")
        assertTrue(text.contains("\n  display-name)\n"))
        assertTrue(text.contains("--es debug_command display_name --es account \"\$(dq \"\$2\")\" --es name \"\$(dq \"\$3\")\" >/dev/null"))
    }
}
