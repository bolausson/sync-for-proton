package me.proton.sync.account

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Removing an account in Android's Settings, Accounts ends its Proton session first (B-022, 2.2.10), as the app's own
 * Remove button has done since 1.10.77. An authenticator cannot run in a JVM test (android.jar stubs), so the wiring is
 * pinned in the source.
 */
class AccountRemovalWiringTest {

    private fun source(path: String) = File("src/main/java/me/proton/sync/$path").readText().replace("\r\n", "\n")

    /** The body of the function [name] in [text], up to the next member at the same indent. */
    private fun body(text: String, name: String): String {
        val start = text.indexOf("fun $name(")
        assertTrue("fun $name not found", start >= 0)
        val next = Regex("\n    (private |internal |override |@)*(fun|val|var|class|object|companion) ").find(text, start + 10)
        return text.substring(start, next?.range?.first ?: text.length)
    }

    @Test
    fun androidsRemovalEndsTheSessionFirstAndIsAnsweredOnceWithinTheWait() {
        val removal = body(source("account/ProtonAccountAuthenticator.kt"), "getAccountRemovalAllowed")
        assertTrue(source("account/ProtonAccountAuthenticator.kt").contains("override fun getAccountRemovalAllowed(response: AccountAuthenticatorResponse, account: Account): Bundle? {"))
        // Every answer through the one AnswerOnce: the end's outcome, the timer, or at once when nothing was started.
        assertTrue(removal.contains("val answer = RemovedAccountSession.AnswerOnce { response.onResult(removalAllowed()) }"))
        assertTrue(removal.contains("RemovedAccountSession.end(context, account.name) { outcome ->"))
        assertTrue(removal.contains("}, RemovedAccountSession.REMOVAL_WAIT_MS)"))
        assertTrue(removal.contains("if (!started) {\n            answer.send()\n            return null\n        }"))
        // Directly only while the app's data does not open (2.2.10): the session cannot be read then, and Proton is asked nothing.
        val closed = "        if (DataRecovery.stops(context, \"Ending the session of the account being removed\")) return removalAllowed()\n"
        assertTrue(removal, removal.contains(closed) && removal.indexOf(closed) < removal.indexOf("val answer = "))
        assertFalse("never answered directly otherwise", removal.replace(closed, "").contains("return removalAllowed()"))
        // A failure to start never blocks the removal.
        assertTrue(removal.indexOf("} catch (e: Exception) {") in 0 until removal.indexOf("if (!started) {"))
    }

    @Test
    fun theButtonAndAndroidsRemovalShareOneEnd() {
        assertTrue(body(source("settings/SyncSettingsActivity.kt"), "revokeProtonSession").contains("me.proton.sync.account.RemovedAccountSession.end(applicationContext, accountName)"))
        val end = body(source("account/RemovedAccountSession.kt"), "end")
        // Read before the removal destroys it: the account's own stored session, recorded until its end is settled.
        val read = end.indexOf("deps.sessionManager().getAccountsOwnSession(accountName)")
        assertTrue(read in 0 until end.indexOf("PendingSessionEnds.endRecorded(app, deps.apiClient(), session, \"the removed account's session\", removal = true, onOutcome = onOutcome)"))
        assertTrue(end.contains("if (session == null || !canEnd(session)) {"))
        // The outcome reaches the caller after the record was dealt with.
        val ends = source("account/PendingSessionEnds.kt")
        val endBody = body(ends, "end")
        assertTrue(endBody.indexOf("if (id != null && outcome.settled) forget(context, id)") in 0 until endBody.indexOf("onOutcome(outcome)"))
        // The button still removes explicitly, which skips the authenticator: one end per removal.
        val remove = body(source("settings/SyncSettingsActivity.kt"), "removeAccount")
        assertTrue(remove.indexOf("revokeProtonSession(account.name)") in 0 until remove.indexOf("am.removeAccountExplicitly(account)"))
    }

    @Test
    fun aStartRunningDuringTheRemovalKeepsItsRecord() {
        // Android starts the app's process to ask the authenticator, and the start's own pass over the records runs while
        // the account still stores the session: a removal's record is kept untried there, never dropped as a finished
        // sign-in's, so an end that failed offline is tried once the account is gone.
        val ends = source("account/PendingSessionEnds.kt")
        val leftovers = body(ends, "endLeftovers")
        val stored = leftovers.indexOf("if (session.uid in storedUids) {")
        val kept = leftovers.indexOf("if (record.removal) {")
        assertTrue(kept > stored && kept < leftovers.indexOf("forget(context, id)", stored))
        assertTrue(leftovers.substring(kept, leftovers.indexOf("}", kept)).contains("continue"))
        // The flag survives an end that rotated the tokens, and a try counted at a start.
        assertTrue(body(ends, "update").contains("write(context, id, session, record.tries, record.removal)"))
        assertTrue(leftovers.contains("write(context, id, session, record.tries + 1, record.removal)"))
        assertTrue(body(ends, "remember").contains("write(context, id, session, tries = 0, removal = removal)"))
        // The comments no longer say every record left at a start belongs to a process that ended, which would make the
        // removal case look needless (2.2.10, found in B-022's review).
        for (text in listOf(ends, source("ProtonSyncApp.kt"))) {
            assertFalse(text.contains("every record left belongs to a process that ended"))
            assertFalse(text.contains("so a record left at a start belongs to a"))
        }
        assertTrue(ends.contains("Not so a removed account's (2.2.10, B-022)"))
    }

    @Test
    fun theKeysOfAnAccountRemovedInSettingsGoToo() {
        // The button drops them itself; a removal in Android's Settings left them in memory until the app ended.
        val app = source("ProtonSyncApp.kt")
        val listener = app.substring(app.indexOf("accountManager.addOnAccountsUpdatedListener({ accounts ->"))
        assertTrue(listener.contains("val removed = accountSessionManager.removeStaleAccounts(activeNames)"))
        // With them those of any other name that is no account here (2.2.10, B-120 review), and the key cache's clock.
        assertTrue(listener.contains("val unowned = (removed + keys.accountNames()) - activeNames"))
        assertTrue(listener.contains("unowned.forEach { SyncUtils.forgetKeys(keys, it) }"))
        assertTrue(source("account/AccountSessionManager.kt").contains("fun removeStaleAccounts(activeNames: Set<String>): Set<String> {"))
    }

    @Test
    fun aListFromAnAndroidThatDoesNotKnowTheTypesRemovesNothing() {
        // The app disabled and enabled again: Android lists none of its accounts and keeps them. The check comes before
        // anything goes, and only an empty list asks for it.
        val app = source("ProtonSyncApp.kt")
        val listener = app.substringAfter("accountManager.addOnAccountsUpdatedListener({ accounts ->").substringBefore("}, null, true)")
        val guard = listener.indexOf("if (activeNames.isEmpty() && !hasNoAccounts(accountManager)) {")
        assertTrue(listener, guard >= 0)
        val left = listener.indexOf("return@addOnAccountsUpdatedListener", guard)
        assertTrue(listener, left > guard)
        for (step in listOf("removeStaleAccounts(", "forgetKeys(", "removeAccountExplicitly(", "forgetRemovedAccounts(", "deleteByAccountNotIn(")) {
            assertTrue(step, listener.indexOf(step) > left)
        }
        // The list is handed over a moment after Android gave it, so Android is asked once more, first whether it knows the
        // types: an empty list it gives after that is no account (2.2.12). Asked the other way round, types it got to know in
        // between would vouch for a list from before.
        val none = app.substringAfter("private fun hasNoAccounts(").substringBefore("\n    }\n").substringBefore("\n\n")
        assertTrue(none, none.contains("knowsAccountTypes(accountManager) && accountManager.getAccountsByType(ACCOUNT_TYPE).isEmpty()"))
        val knows = app.substringAfter("private fun knowsAccountTypes(").substringBefore("\n    }\n")
        assertTrue(knows, knows.contains("accountManager.authenticatorTypes.map { it.type }.containsAll(listOf(ACCOUNT_TYPE, ACCOUNT_TYPE_ADDRESS_BOOK))"))
        assertTrue(knows, knows.substringAfter("catch (e: Exception) {").trim() == "false")
    }

    @Test
    fun theDebugVerbRemovesAsAndroidsSettingsDo() {
        val debug = body(source("settings/SessionDebug.kt"), "removeThroughAndroid")
        assertTrue(debug.contains("AccountManager.get(activity).removeAccount(account, activity, { future ->"))
        assertFalse(debug.contains("removeAccountExplicitly"))
        assertTrue(source("settings/SyncSettingsActivity.kt").contains("\"remove_account_android\" -> SessionDebug.removeThroughAndroid(this, account) { buildAccountCards() }"))
    }
}
