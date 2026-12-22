package me.proton.sync.account

import me.proton.sync.SecretFields

data class AccountSession(
    val accountName: String,
    val accessToken: String,
    val refreshToken: String,
    val uid: String,
    val keySalt: String? = null,
    val encPrivateKey: String? = null,
    val mailboxPassword: String? = null,
    /**
     * Proton's password-mode flag from the `/auth/v4` response.
     *  - `1` = single-password mode: the SRP login password also unlocks the keys.
     *  - `2` = legacy two-password mode: a separate mailbox password is required to
     *    derive the key passphrase. Asking the user for it is the only way to unlock.
     *
     * Defaults to `1` so existing accounts (persisted before this field was tracked)
     * continue to work via the single-password path.
     */
    val passwordMode: Int = 1
) {
    /**
     * The account's name and password mode, and of every other field only whether it is set (2.2.10, found with
     * B-023): the generated toString printed the tokens, the mailbox password, the key salt and the encrypted key, so
     * one session in a log line, an exception's message or a crash report gave the account away, and with the salt and
     * the key a password could be guessed offline. The session id is hidden too: the accounts store it encrypted with
     * the tokens (AccountSessionManager), and every request carries it beside the bearer token.
     */
    override fun toString(): String =
        "AccountSession(accountName=$accountName, accessToken=${SecretFields.shown(accessToken)}, " +
            "refreshToken=${SecretFields.shown(refreshToken)}, uid=${SecretFields.shown(uid)}, " +
            "keySalt=${SecretFields.shown(keySalt)}, encPrivateKey=${SecretFields.shown(encPrivateKey)}, " +
            "mailboxPassword=${SecretFields.shown(mailboxPassword)}, passwordMode=$passwordMode)"
}
