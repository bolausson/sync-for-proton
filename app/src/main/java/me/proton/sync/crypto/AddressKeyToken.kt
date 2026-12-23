package me.proton.sync.crypto

/**
 * What opens an address key (2.2.12, B-131; KeyManager.unlockAddressKeysWithMailboxPassword, the one place both the sign-in
 * and the syncs unlock address keys). Pure, so it is tested without a device.
 *
 * Proton keeps the passphrase of an address key as a token encrypted to a user key of the account, with a detached
 * signature by that user key beside it (Token and Signature). Encrypting to a user key takes only its public half, so the
 * signature is what tells the account's own token from one somebody able to answer in Proton's place made up, with an
 * address key of their own behind it, which the app would then sign and encrypt with. Until 2.2.12 the app took every token
 * that decrypted. Proton's clients check:
 *  - its web (WebClients addressKeys.ts, getAddressKeyPassword and decryptAddressKeyToken) refuses a key whose token has no
 *    signature or one that no user key it opened verifies. It then leaves that key out, and all keys of the address when
 *    it is the first one (getDecryptedAddressKeys.ts);
 *  - go-proton-api (keyring.go, Key.Unlock and getPassphraseFromToken) refuses a signature that does not verify and leaves
 *    out that one key; a key without a token or without a signature it opens with the mailbox password.
 *
 * The app leaves out the one key, as go-proton-api does. A key without a token (an account from before the tokens) or
 * without a signature opens with the mailbox password or not at all, which is safe: only who knows that password can lock a
 * key with it, and a key that is not locked is not taken (SecretKeyLock).
 */
internal object AddressKeyToken {

    /** The token of an address key is not taken: no user key of the account is known to have signed it. */
    class Refused(verdict: Verdict) : Exception("its token is not taken (B-131): " + why(verdict)) {
        /** Whether no later sync takes it either, as long as Proton sends the same: not so where the phone's clock or a sign-out is why. */
        val forGood: Boolean = verdict != Verdict.DATED_AHEAD && verdict != Verdict.NOT_CHECKED
    }

    enum class Verdict {
        /** A user key of the account made the signature. */
        VERIFIED,

        /**
         * A user key made the signature before its present user id was given to it. go-crypto looks for a user id as old as
         * the signature, finds none and refuses it, whoever made it. Proton's web takes such a token: it replaces the user id
         * itself when it reactivates a very old user key, and then opens the address keys with their old tokens
         * (reactivateKeysProcessV2.ts, reactivateUserKeys). So this one kind of signature is checked with the key's own
         * numbers instead (OldTokenSignature), and it is as good as [VERIFIED]: no date in the key block is taken on trust.
         */
        BEFORE_NEW_USER_ID,

        /**
         * No user key verifies it while it is dated after this phone's clock, however far (a
         * phone's date can be days or years behind): go-crypto takes such a one for expired, whoever made it. Not taken until the clock has passed the date, when a later sync checks it again. The date is
         * the signature's own claim, so taking the token on its word would let anybody past the check.
         */
        DATED_AHEAD,

        /** No user key of the account verifies the signature. */
        NOT_VERIFIED,

        /** No user key of the account is open here to check it with (signed out meanwhile). */
        NOT_CHECKED,

        /**
         * What the token holds is no key password of Proton's clients ([looksLikeAKeyPassword]). The user key signs other
         * texts too that Proton knows with their signatures, a signed contact card or the recovery secret, and either would
         * pass for a token whose signature is good.
         */
        NO_KEY_PASSWORD,
    }

    /** Whether an address key has a token but no signature for it. */
    fun unsigned(token: String?, signature: String?): Boolean = !token.isNullOrBlank() && signature.isNullOrBlank()

    /**
     * The passphrase of an address key: its [token] opened with [decrypt], once [verdict] says of it and the [signature]
     * that a user key signed it; the [mailboxPassword] for a key without a token or without a signature. Throws [Refused]
     * for any other verdict, and what [decrypt] throws.
     */
    fun passphrase(
        token: String?,
        signature: String?,
        mailboxPassword: String,
        decrypt: (String) -> String,
        verdict: (passphrase: String, signature: String) -> Verdict,
    ): String {
        if (token.isNullOrBlank() || signature.isNullOrBlank()) return mailboxPassword
        val passphrase = decrypt(token)
        if (!looksLikeAKeyPassword(passphrase)) throw Refused(Verdict.NO_KEY_PASSWORD)
        val found = verdict(passphrase, signature)
        if (found != Verdict.VERIFIED && found != Verdict.BEFORE_NEW_USER_ID) throw Refused(found)
        return passphrase
    }

    /**
     * Whether [passphrase], what a token holds, is a key password of Proton's clients: 32 random octets as 64 hexadecimal digits. Its web
     * writes them so (addressKeys.ts, generateAddressKeyTokens), and so does the Android code its apps share, which refuses a token of any other form
     * as well (protoncore_android, GOpenPGPCrypto.generateNewToken and UserAddressKeySecretProvider.tokenHasValidFormat, read 2026-12-23). So no other
     * text the user key signs and Proton can read passes for one: a contact card, or the recovery secret (recoveryFile.ts).
     */
    fun looksLikeAKeyPassword(passphrase: String): Boolean =
        passphrase.length == 64 && passphrase.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

    /**
     * The verdict on a token's signature: [verified] is whether a user key verifies it, null when none is open to ask;
     * [beforeNewUserId], asked only when none does, whether one made it before it had its present user id
     * (OldTokenSignature.verifies); [signedAt] the creation times its packets claim (SignatureTimes.created); [nowSeconds]
     * this phone's clock, read before the check.
     */
    fun verdict(verified: Boolean?, beforeNewUserId: () -> Boolean, signedAt: List<Long>, nowSeconds: Long): Verdict = when {
        verified == null -> Verdict.NOT_CHECKED
        verified -> Verdict.VERIFIED
        beforeNewUserId() -> Verdict.BEFORE_NEW_USER_ID
        signedAt.any { it > nowSeconds } -> Verdict.DATED_AHEAD
        else -> Verdict.NOT_VERIFIED
    }

    private fun why(verdict: Verdict): String = when (verdict) {
        Verdict.DATED_AHEAD -> "its signature is dated after this phone's clock; checked again once the clock has passed that date"
        Verdict.NO_KEY_PASSWORD -> "what it holds is no key password as Proton's apps make them"
        Verdict.NOT_CHECKED -> "no user key of this account is open here to check its signature with"
        else -> "no user key of this account verifies its signature, so Proton's own apps refuse the key too"
    }
}
