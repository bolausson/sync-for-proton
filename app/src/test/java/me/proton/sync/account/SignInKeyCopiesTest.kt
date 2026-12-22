package me.proton.sync.account

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The unlocked keys a sign-in leaves under the name it was typed with (SignInKeyCopies, 2.2.10, from the sign-out review).
 * A re-authentication typed with another name than the account's (a bare username for its address) and a sign-in abandoned
 * after its keys were read left a copy of the unlocked keys in memory until the next change of the accounts. The sign-in
 * now drops it itself, never the keys of a real account: also once a read cancelled after its attempt was let go has
 * ended, and under a new account's name before it is added (review finding R6-1). Made-up names only.
 */
class SignInKeyCopiesTest {

    private fun source(path: String) = File("src/main/java/me/proton/sync/$path").readText().replace("\r\n", "\n")

    private fun code(text: String): String = text.lines()
        .filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
        .joinToString(" ").replace(Regex("\\s+"), " ")

    /** The text of function [name] in [text], up to the next member. */
    private fun body(text: String, name: String): String {
        val start = text.indexOf("fun $name(")
        assertTrue("fun $name not found", start >= 0)
        val next = Regex("\n    (private |internal |override |@)*(fun|val|var|class|object|companion) ").find(text, start + 10)
        return code(text.substring(start, next?.range?.first ?: text.length))
    }

    @Test
    fun `only a name no account has, other than the account the sign-in finished as, holds a copy`() {
        val accounts = listOf("someone@example.test", "Work")
        // A re-authentication of "someone@example.test" typed as the bare username: the copy under it goes.
        assertTrue(SignInKeyCopies.isCopy("someone", "someone@example.test", accounts))
        // Typed with other capitals: another name to KeyManager and AccountManager alike.
        assertTrue(SignInKeyCopies.isCopy("Someone@Example.test", "someone@example.test", accounts))
        // Typed as the account's name: the keys went into the account's own ring, which stays.
        assertFalse(SignInKeyCopies.isCopy("someone@example.test", "someone@example.test", accounts))
        // A new account named as it was typed: its own ring, though the account list was read before it existed.
        assertFalse(SignInKeyCopies.isCopy("new@example.test", "new@example.test", emptyList()))
        // Abandoned (no account it finished as): the copy goes unless an account has that name.
        assertTrue(SignInKeyCopies.isCopy("someone", null, accounts))
        assertFalse(SignInKeyCopies.isCopy("someone@example.test", null, accounts))
        assertFalse(SignInKeyCopies.isCopy("Work", null, accounts))
        assertFalse(SignInKeyCopies.isCopy("Work", "someone@example.test", accounts))
        // A name another account's name starts with, and a colon: a copy too since the round 7 fixes. KeyManager keeps that
        // account's address and calendar rings under "Work:team:..." keys, which clearKeyRing("Work") closed as well until
        // then; it drops only the keys of "Work" now (crypto.AccountKeyNames, KeyRingSignOutTest).
        assertTrue(SignInKeyCopies.isCopy("Work", null, listOf("Work:team")))
        assertTrue(SignInKeyCopies.isCopy("Work", null, listOf("Workshop", "My Work")))
        // Nothing typed, nothing held.
        assertFalse(SignInKeyCopies.isCopy("", null, emptyList()))
    }

    @Test
    fun `the drop reads the accounts now, drops through forgetKeys only what is held, and never throws or names the name`() {
        val copies = source("account/SignInKeyCopies.kt")
        val drop = body(copies, "dropUnowned")
        val read = drop.indexOf("val names = AccountManager.get(context).getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE).map { it.name }")
        val check = drop.indexOf("if (!isCopy(name, finalName, names) || name !in keyManager.accountNames()) {")
        val forget = drop.indexOf("SyncUtils.forgetKeys(keyManager, name)")
        assertTrue(drop, read >= 0 && check > read && forget > check)
        assertTrue(drop, drop.contains("} catch (e: Exception) {"))
        // Ids and counts only: the log lines never carry the name, only what the caller says the keys are.
        val lines = Regex("SyncLog\\.[a-z]\\(TAG, \"([^\"]*)\"").findAll(drop).map { it.groupValues[1] }.toList()
        assertEquals(listOf("Dropped \$what: no account here has that name", "Could not drop \$what: \${e.javaClass.simpleName}"), lines)
        assertEquals(2, Regex("SyncLog\\.[a-z]\\(TAG, ").findAll(drop).count())
        // Every caller says it in words of its own, never with a name in them.
        assertTrue(body(copies, "drop").contains(
            "dropUnowned(context, keyManager, typedName, finalName, \"the keys this sign-in unlocked under the name it was typed with (\$step)\")"
        ))
        assertTrue(body(copies, "dropUnderNewName").contains(
            "dropUnowned(context, keyManager, newName, finalName = null, \"the keys held under the name a new account is added with, before it is added\")"
        ))
        assertEquals(2, Regex("dropUnowned\\(context, keyManager, ").findAll(code(copies)).count())
    }

    @Test
    fun `a read cancelled after its attempt was let go drops its copy, never while the attempt or one of its name is held`() {
        fun attempt(name: String, uid: String) = AccountSession(name, accessToken = "access-\$uid", refreshToken = "refresh-\$uid", uid = uid)
        val read = attempt("someone", "first")
        // The screen closed during the read (LoginStepState.onCleared let the attempt go): the read's copy goes once it ends.
        assertTrue(SignInKeyCopies.letGoDuringReads(null, read))
        // A recreation keeps the attempt held: the recreated screen goes on with it, and its own end drops the copy.
        assertFalse(SignInKeyCopies.letGoDuringReads(read, read))
        assertFalse("the same attempt, held again", SignInKeyCopies.letGoDuringReads(read.copy(accessToken = "again"), read))
        // A later attempt typed otherwise: the earlier name's copy goes.
        assertTrue(SignInKeyCopies.letGoDuringReads(attempt("someone@example.test", "second"), read))
        // A later attempt typed the same way holds that name's keys now, perhaps half put in place by its own read: its own
        // finish or abandon drops the copy.
        assertFalse(SignInKeyCopies.letGoDuringReads(attempt("someone", "second"), read))
    }

    @Test
    fun `a cancelled read drops what it unlocked once it has ended, and stops at its next request`() {
        // Review finding R6-1: the screen closed while the keys were unlocked (blocking, not to be stopped) let the attempt go
        // first, and the abandon's drop found nothing yet; the read then put the keys under the typed name.
        val finish = body(source("account/LoginActivity.kt"), "finishLogin")
        val cancelled = finish.indexOf("} catch (e: CancellationException) {")
        val dropped = finish.indexOf(
            "SignInKeyCopies.dropAfterCancelledReads(applicationContext, keyManager, steps.signInOwner.session, loginResult.session)"
        )
        val rethrown = finish.indexOf("throw e", dropped)
        assertTrue(finish, cancelled >= 0 && dropped > cancelled && rethrown > dropped)
        assertTrue(finish, rethrown < finish.indexOf("} catch (e: Exception) {", cancelled))
        val copies = source("account/SignInKeyCopies.kt")
        assertTrue(body(copies, "dropAfterCancelledReads").contains(
            "letGoDuringReads(held, attempt) && drop(context, keyManager, attempt.accountName, finalName = null, \"attempt abandoned during its key reads\")"
        ))
        // The key read stops at its next request instead of going on: the catch-alls of the key salts and the addresses
        // no longer swallow the cancellation.
        val keys = body(source("api/SrpAuthHandler.kt"), "fetchAndUnlockUserKeys")
        val rethrows = Regex("catch \\(e: kotlinx\\.coroutines\\.CancellationException\\) \\{ throw e \\}").findAll(keys).map { it.range.first }.toList()
        assertEquals(2, rethrows.size)
        val salts = keys.indexOf("SyncLog.w(TAG, \"Failed to fetch key salts, using auth keySalt\", e)")
        val addresses = keys.indexOf("SyncLog.w(TAG, \"Failed to fetch/unlock address keys for")
        assertTrue(keys, rethrows[0] < salts && keys.indexOf("catch (e: Exception)", rethrows[0]) < salts)
        assertTrue(keys, rethrows[1] in salts until addresses && keys.indexOf("catch (e: Exception)", rethrows[1]) < addresses)
        assertTrue(keys, keys.indexOf("apiClient.getKeySalts(session.accountName, owner)") < rethrows[0])
        assertTrue(keys, keys.indexOf("apiClient.getAddresses(session.accountName, owner)") in salts until rethrows[1])
    }

    @Test
    fun `a new account's name starts with no keys held under it, never the typed name's`() {
        // Review finding R6-1: a new account named at the alias prompt with a name keys were left under (another sign-in typed
        // that way) started with them in its ring, as a renamed account did before ProtonSyncApp.renameParentAccount.
        val complete = body(source("account/LoginActivity.kt"), "onLoginComplete")
        val isNew = complete.indexOf("val isNewAccount = AccountManager.get(this)")
        val cleared = complete.indexOf("if (isNewAccount) SignInKeyCopies.dropUnderNewName(this, keyManager, displayName, protonUsername)")
        val provision = complete.indexOf("me.proton.sync.backup.AccountProvisioner.provision(")
        assertTrue(complete, isNew >= 0 && cleared > isNew && provision > cleared)
        // The typed name's keys are this sign-in's own (the new account named as it was typed), and an account with the name
        // keeps its own (isCopy); one whose name starts with it and a colon keeps its own anyway (KeyManager.clearKeyRing).
        val newName = body(source("account/SignInKeyCopies.kt"), "dropUnderNewName")
        assertTrue(newName, newName.contains("newName != typedName && dropUnowned(context, keyManager, newName, finalName = null,"))
        assertTrue(SignInKeyCopies.isCopy("chosen@example.test", null, listOf("someone@example.test")))
        assertFalse(SignInKeyCopies.isCopy("Work", null, listOf("Work")))
        assertTrue(SignInKeyCopies.isCopy("Work", null, listOf("Work:team")))
    }

    @Test
    fun `a finished sign-in drops the copy once the account's session is stored, an abandoned one where it is let go`() {
        val login = source("account/LoginActivity.kt")
        // A new account or one signing in again under its name: after provisioning stored the session, before the finish.
        val complete = body(login, "onLoginComplete")
        val provision = complete.indexOf("me.proton.sync.backup.AccountProvisioner.provision(")
        val dropped = complete.indexOf("SignInKeyCopies.drop(this, keyManager, protonUsername, displayName, \"sign-in finished\")")
        val finish = complete.indexOf("steps.signInSessions?.finish(displaySession, previous, previousRecord)")
        assertTrue(complete, provision >= 0 && dropped > provision && finish > dropped)
        assertTrue(complete, complete.contains("val protonUsername = session.accountName"))
        // A re-authentication: after the new session is stored.
        val reauth = body(login, "onReauthComplete")
        val stored = reauth.indexOf("sessionManager.storeSession(account, updatedSession)")
        val reDropped = reauth.indexOf(
            "SignInKeyCopies.drop(this, keyManager, session.accountName, existingAccountName, \"re-authentication finished\")"
        )
        assertTrue(reauth, stored >= 0 && reDropped > stored && reauth.indexOf("steps.signInSessions?.finish(") > reDropped)
        // Abandoned: the screen's sessions drop it with the attempt's typed name, never for an account it finished as.
        val state = source("account/LoginStepState.kt")
        assertTrue(state, code(state).contains(
            "forgetKeys = { typedName -> SignInKeyCopies.drop(appContext, keyManager, typedName, finalName = null, \"attempt abandoned\") },"
        ))
        assertTrue(state, code(state).contains("fun attach(appContext: Context, api: ProtonApiClient, keyManager: KeyManager) {"))
        val abandon = body(source("account/SignInSessions.kt"), "abandon")
        assertTrue(abandon, abandon.contains("try { revoke(attempt, why, pending) } finally { forgetKeys(attempt.accountName) }"))
        assertFalse(body(source("account/SignInSessions.kt"), "finish").contains("forgetKeys("))
    }
}
