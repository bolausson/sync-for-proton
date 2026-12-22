package me.proton.sync.account

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The decision behind LoginActivity's two sign-in guards (AccountIdentity): a name already used by an
 * account of ANOTHER sign-in is refused. The typed name keys the sign-in's key rings (KeyManager) and
 * verification marks until it finishes, and the alias prompt's name is where the final session is stored:
 * either would otherwise put this sign-in's keys or session onto that account.
 */
class AccountIdentityTest {

    @Test
    fun `canonical drops case, spaces and the two proton domains the alias dialog adds`() {
        assertEquals("carol", AccountIdentity.canonical(" Carol@Proton.me "))
        assertEquals("carol", AccountIdentity.canonical("carol@pm.me"))
        assertEquals("a@example.org", AccountIdentity.canonical("A@example.org"))
        assertTrue(AccountIdentity.sameSignIn("carol", "carol@proton.me"))
        assertFalse(AccountIdentity.sameSignIn("alice", "bob"))
    }

    @Test
    fun `typing a username that is another identity's display name is refused`() {
        // The case this guards: account "work" belongs to alice; a new sign-in types "work".
        val phone = mapOf("work" to "alice@proton.me")
        assertTrue(AccountIdentity.takenByOtherSignIn(phone, name = "work", signIn = "work"))
    }

    @Test
    fun `picking another identity's display name at the alias prompt is refused`() {
        val phone = mapOf("Personal" to "alice")
        assertTrue(AccountIdentity.takenByOtherSignIn(phone, name = "Personal", signIn = "bob"))
    }

    @Test
    fun `signing in again as the same identity stays allowed`() {
        // Display name defaulted to the typed name; a later sign-in types the same or the bare form.
        val phone = mapOf("alice@proton.me" to "alice", "a@example.org" to "a@example.org")
        assertFalse(AccountIdentity.takenByOtherSignIn(phone, name = "alice@proton.me", signIn = "alice@proton.me"))
        assertFalse(AccountIdentity.takenByOtherSignIn(phone, name = "a@example.org", signIn = "A@example.org"))
    }

    @Test
    fun `a name no account has, or one that differs only in case, is free`() {
        val phone = mapOf("work" to "alice")
        assertFalse(AccountIdentity.takenByOtherSignIn(phone, name = "bob", signIn = "bob"))
        // AccountManager and the session map compare names exactly, so "Work" is a different key.
        assertFalse(AccountIdentity.takenByOtherSignIn(phone, name = "Work", signIn = "Work"))
        assertFalse(AccountIdentity.takenByOtherSignIn(emptyMap(), name = "work", signIn = "work"))
    }

    @Test
    fun `an account from before proton_username was recorded keeps the old behaviour`() {
        // It cannot be told apart, so it never blocks: that is what the sign-in always did with it.
        val phone = mapOf("work" to null)
        assertFalse(AccountIdentity.takenByOtherSignIn(phone, name = "work", signIn = "someone-else"))
    }

    // ---- No colon in a new account's name (2.2.10) ----

    private fun source(path: String) = File("src/main/java/me/proton/sync/$path").readText().replace("\r\n", "\n")

    /** [text] without comment lines, its whitespace runs made one space. */
    private fun code(text: String) = text.lines()
        .filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
        .joinToString(" ").replace(Regex("\\s+"), " ")

    /** The code of the function that starts with [signature] in [text], up to its closing brace at four spaces. */
    private fun body(text: String, signature: String): String {
        assertTrue("$signature not found", text.contains(signature))
        return code(text.substringAfter(signature).substringBefore("\n    }\n"))
    }

    @Test
    fun `a name with a colon is refused, every other name is not`() {
        // KeyManager keeps an account's rings under "<name>:...": "work:team" reads as keys of "work", and "a:b@x" as the
        // slot the address b@x of an account "a" signs from (an account called so signs from "a:b@x:" since the round 7
        // fixes, KeyRingSignOutTest).
        assertTrue(AccountIdentity.hasKeySeparator("work:team"))
        assertTrue(AccountIdentity.hasKeySeparator("Work: Alice"))
        assertTrue(AccountIdentity.hasKeySeparator(":"))
        assertFalse(AccountIdentity.hasKeySeparator("Work"))
        assertFalse(AccountIdentity.hasKeySeparator("alice@proton.me"))
        assertFalse(AccountIdentity.hasKeySeparator("Work; Alice (home) - 2"))
        // A full-width colon is another character: KeyManager's keys split at U+003A only.
        assertFalse(AccountIdentity.hasKeySeparator("Work\uFF1A Alice"))
    }

    @Test
    fun `the alias prompt and the Display name rename refuse it before anything is stored, a restore keeps it`() {
        // The alias prompt: asked again with the message, before the taken-name check and before the account is provisioned.
        val alias = body(source("account/LoginActivity.kt"), "private fun showAliasDialog(")
        val colon = alias.indexOf("if (AccountIdentity.hasKeySeparator(chosenName)) { " +
            "showAliasDialog(session, prefill = chosenName, refusal = getString(R.string.error_display_name_colon)) return@setPositiveButton }")
        val taken = alias.indexOf("if (AccountIdentity.takenByOtherSignIn(storedUsernames(), chosenName, session.accountName) || ")
        val complete = alias.indexOf("onLoginComplete(session, chosenName)")
        assertTrue(alias, colon >= 0 && taken > colon && complete > taken)
        assertTrue(alias, alias.contains("refusal = getString(R.string.error_account_name_taken, chosenName)"))
        assertTrue(alias, alias.contains(".setMessage(if (refusal == null) message else refusal + \"\\n\\n\" + message)"))
        // The rename: the dialog's OK and the display-name verb run this handler; the message, before the rename.
        val rename = body(source("settings/SyncSettingsActivity.kt"), "private fun applyDisplayNameRename(")
        val refused = rename.indexOf("if (me.proton.sync.account.AccountIdentity.hasKeySeparator(newName)) { " +
            "AppDialogBuilder.showMessage(this, R.string.error_display_name_colon) return }")
        assertTrue(rename, refused >= 0 && rename.indexOf("app.renameParentAccount(account, newName)") > refused)
        // And the rename itself, behind it: nothing moved.
        val app = body(source("ProtonSyncApp.kt"), "fun renameParentAccount(")
        val backstop = app.indexOf("if (me.proton.sync.account.AccountIdentity.hasKeySeparator(desired)) {")
        assertTrue(app, backstop >= 0 && backstop < app.indexOf("forgetSessionAndKeys(desired)"))
        assertTrue(app, app.contains("SyncLog.w(TAG, \"Parent rename: a name with a colon is refused; the account keeps its name\") return false }"))
        // A backup's account keeps the name it had, a colon included: KeyManager keeps its keys apart (AccountKeyNames).
        val import = code(source("backup/ImportManager.kt"))
        assertFalse(import, import.contains("hasKeySeparator("))
        assertTrue(import, import.contains("val session = AccountSession( accountName = acct.displayName,"))
    }
}
