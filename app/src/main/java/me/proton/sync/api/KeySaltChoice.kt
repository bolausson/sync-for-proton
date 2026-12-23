package me.proton.sync.api

import me.proton.sync.account.AccountSession
import me.proton.sync.api.models.KeySaltInfo

/**
 * What the typed password is turned into the user key's password with (SrpAuthHandler.fetchAndUnlockUserKeys). Pure, so it is
 * tested without a device.
 *
 * Proton lists a salt per key (GET core/v4/keys/salts). For a key without one, probably only on very old accounts, Proton's
 * web takes the typed password itself as the key's password (WebClients unlockKey.ts, handleUnlockKey: "Support for versions
 * without a key salt"). Until 2.2.12 (B-132) the app tried another key's salt instead, or signed in without its keys.
 */
internal object KeySaltChoice {

    /** One way to try: the base64 [salt], or null for the typed password itself; [source] names it in the log. */
    class Choice(val salt: String?, val source: String)

    /**
     * What to try on the user key [keyId], in this order, until one opens it. [salts] is Proton's list, null when it could
     * not be read, which says nothing about the key: then only the sign-in answer's [authSalt], if any. A key with a salt
     * of its own is tried with that one alone. One without is tried with the typed password itself, as Proton's web does,
     * then with what was tried before 2.2.12: the first other salt, and [authSalt]. All of it happens on this phone.
     */
    fun choices(keyId: String?, salts: List<KeySaltInfo>?, authSalt: String?): List<Choice> {
        val auth = authSalt?.takeIf { it.isNotBlank() }?.let { Choice(it, "auth-keySalt") }
        if (salts == null) return listOfNotNull(auth)
        salts.firstOrNull { it.id == keyId }?.keySalt?.takeIf { it.isNotBlank() }?.let { return listOf(Choice(it, "salts-by-keyid")) }
        val other = salts.firstNotNullOfOrNull { entry -> entry.keySalt?.takeIf { it.isNotBlank() } }
        return listOfNotNull(Choice(null, "no-salt-typed-password"), other?.let { Choice(it, "salts-firstOrNull-fallback") }, auth)
    }

    /**
     * Whether what a sign-in is about to store as the mailbox password ([session], as SrpAuthHandler.fetchAndUnlockUserKeys gives it) is the
     * password the user typed: its key opened without a salt. The sign-in asks first then (StorePasswordDialog, the owner, 2026-12-23). A key
     * with a salt leaves it in the session, whichever one opened it.
     */
    fun storesTypedPassword(session: AccountSession): Boolean = !session.mailboxPassword.isNullOrEmpty() && session.keySalt.isNullOrBlank()

    /** The first of [choices] that [open] does not throw on, with what it gave; throws the first failure when none opens. */
    fun <T> firstThatOpens(choices: List<Choice>, open: (Choice) -> T): Pair<Choice, T> {
        var first: Exception? = null
        for (choice in choices) {
            try {
                return choice to open(choice)
            } catch (e: Exception) {
                if (first == null) first = e
            }
        }
        throw first ?: IllegalArgumentException("nothing to open the key with")
    }
}
