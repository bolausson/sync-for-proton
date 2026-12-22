package me.proton.sync.calendar

import kotlinx.coroutines.runBlocking
import me.proton.sync.SyncLog
import me.proton.sync.api.ADDRESS_ERROR_CODES
import me.proton.sync.api.GuestKeyChoice
import me.proton.sync.api.NOT_A_PROTON_ADDRESS_CODES
import me.proton.sync.api.ProtonApiClient
import me.proton.sync.api.protonErrorCode
import me.proton.sync.api.protonRecipientKey
import me.proton.sync.api.unexpectedKeyLookupFailure
import me.proton.sync.crypto.KeyManager

/**
 * The key a guest's invitation ([forMail]) and their copy of a shared event ([forSharedEvent]) are encrypted to, asked
 * of Proton as its web asks it (2.2.10, review finding INV-6): `GET core/v4/keys/all`, read by [GuestKeyChoice]. So a
 * post-quantum guest gets their v6 key, as Proton's web sends it (up to 2.2.9: the first key of the older route, their
 * v4 one), a key marked compromised or obsolete is never used, and a Proton address with end-to-end encryption off for
 * mail gets its invitation unencrypted, as from Proton's web, while its copy of the event still goes to its own key.
 * Null means "not a Proton guest with a key this phone can encrypt to": the invitation reaches them as an outside guest,
 * unencrypted, and they get no AddressKeyPacket, as up to 2.2.9 for a failed lookup.
 *
 * Where the app differs from the web, on purpose:
 * - The web refuses a guest whose chosen key cannot be encrypted to. go-crypto also refuses a key made after the phone's
 *   clock, so a guest's v6 key made minutes ago would fail on a phone that runs behind; the app then takes the guest's
 *   next usable key ([GuestKeyChoice.candidates]), their v4 primary one, as KeyManager.toOwnCopy does for the sender.
 * - When keys/all fails for any reason other than an answer about the address (an HTTP error without such a code, an
 *   answer of another shape, no connection), the older `GET keys?Email=` route is asked once and read as up to 2.2.9
 *   ([protonRecipientKey]), so a change of the new route does not take end-to-end encryption from Proton guests.
 *   The web has no older route to ask and fails the send instead.
 *
 * [versionOf] reads a key's OpenPGP version (KeyManager.keyVersion), [encrypts] says whether this phone can encrypt to
 * it (KeyManager.canEncryptTo), and [log] writes a line (SyncLog under the caller's tag); tests hand in their own, as
 * neither the bridge nor android.util.Log runs on the JVM. A lookup never throws, a cancellation excepted, and
 * [forSharedEvents] never throws an exception at all.
 */
internal class GuestKeyLookup(
    private val apiClient: ProtonApiClient,
    private val accountName: String,
    private val versionOf: (String) -> Int,
    private val encrypts: (String) -> Boolean,
    /** Writes one line, a warning when its first argument is true. */
    private val log: (Boolean, String) -> Unit
) {
    constructor(apiClient: ProtonApiClient, keyManager: KeyManager, accountName: String, tag: String) : this(
        apiClient, accountName, keyManager::keyVersion, keyManager::canEncryptTo,
        { warning, line -> if (warning) SyncLog.w(tag, line) else SyncLog.i(tag, line) }
    )

    /** What one keys/all request gave. */
    internal sealed class Answer {
        /** The address's keys, read. */
        class Keys(val all: GuestKeyChoice.AllKeys) : Answer()

        /** An answer about the address itself: not a Proton address (33102, 33103), or one of [ADDRESS_ERROR_CODES]. */
        object NotProton : Answer()

        /** The route failed, for [reason]: the older route is asked instead. */
        class Failed(val reason: String) : Answer()
    }

    /**
     * The armored key [email]'s copy of an invitation is encrypted to, or null when the invitation reaches them
     * unencrypted, as an outside guest. A Proton guest's key that takes email, v6 before v4 as Proton's web prefers it
     * for email (getEncryptionPreferences: preferV6Keys = intendedForEmail).
     */
    suspend fun forMail(email: String): String? = when (val answer = allKeys(email, internalOnly = false)) {
        is Answer.Keys -> {
            val guest = GuestKeyChoice.forMail(answer.all)
            when (guest.kind) {
                GuestKeyChoice.Kind.PROTON -> choose(email, answer.all, guest, preferV6 = true, use = "invitation")
                GuestKeyChoice.Kind.PROTON_NOT_FOR_MAIL -> {
                    log(false, "Guest $email is a Proton address with end-to-end encryption off for mail; " +
                        "the invitation reaches it unencrypted, as Proton's web sends it")
                    notProton(email, answer.all)
                }
                GuestKeyChoice.Kind.OUTSIDE -> notProton(email, answer.all)
            }
        }
        Answer.NotProton -> null
        is Answer.Failed -> olderRoute(email, answer.reason)
    }

    /**
     * The armored key [email]'s AddressKeyPacket (their copy of a shared event) is wrapped to, or null when they get
     * none. As Proton's web (getAddedAttendeesPublicKeysMap): a Proton guest's email key ([forMail]), and for a Proton
     * address with end-to-end encryption off for mail, the key of a second question with InternalOnly=1, v4 first.
     */
    suspend fun forSharedEvent(email: String): String? = when (val answer = allKeys(email, internalOnly = false)) {
        is Answer.Keys -> {
            val guest = GuestKeyChoice.forMail(answer.all)
            when (guest.kind) {
                GuestKeyChoice.Kind.PROTON -> choose(email, answer.all, guest, preferV6 = true, use = "event copy")
                GuestKeyChoice.Kind.PROTON_NOT_FOR_MAIL -> keyWithMailEncryptionOff(email)
                GuestKeyChoice.Kind.OUTSIDE -> notProton(email, answer.all)
            }
        }
        Answer.NotProton -> null
        is Answer.Failed -> olderRoute(email, answer.reason)
    }

    /**
     * [forSharedEvent] for each of [emails], in order, for a caller outside a coroutine (CalendarSyncAdapter's create
     * and update): each guest that gets a copy of the event, with the key it is wrapped to. One blocking lookup per
     * guest, each on its own (2.2.10, review finding CG-1): an exception out of one guest's lookup leaves out that
     * guest alone, with a warning, as up to 2.2.9, where the first 2.2.10 rewrite let it take every guest's copy with
     * it. The one to expect is runBlocking's InterruptedException when the thread is interrupted, which also clears the
     * interrupt. It is not passed on: a calendar sync runs on a worker that Android's cancel does not interrupt
     * (SyncUtils.runUninterruptible), so one there would be stray, and passing it on would fail whichever blocking call
     * of the sync came next. Never throws an exception.
     */
    fun forSharedEvents(emails: List<String>): List<Pair<String, String>> = emails.mapNotNull { email ->
        try {
            runBlocking { forSharedEvent(email) }?.let { email to it }
        } catch (e: Exception) {
            log(true, "Key lookup for guest $email stopped (${e.javaClass.simpleName}" +
                "${e.message?.let { ": $it" } ?: ""}); no copy of the event is made for it")
            null
        }
    }

    /** One keys/all request, read. Internal for the debug report (GuestKeyDebug). */
    internal suspend fun allKeys(email: String, internalOnly: Boolean): Answer {
        val response = try {
            apiClient.getAllPublicKeys(accountName, email, if (internalOnly) 1 else 0)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return Answer.Failed(e.message ?: e.javaClass.simpleName)
        }
        if (response.isSuccessful) {
            return GuestKeyChoice.parse(response.body(), versionOf)?.let { Answer.Keys(it) }
                ?: Answer.Failed("HTTP ${response.code()} without the address's keys in a form this app reads")
        }
        val body = try { response.errorBody()?.string() } catch (_: Exception) { null }
        val code = protonErrorCode(body)
        return when {
            code != null && code in NOT_A_PROTON_ADDRESS_CODES -> Answer.NotProton
            code != null && code in ADDRESS_ERROR_CODES -> {
                log(true, "Key lookup for $email refused (${unexpectedKeyLookupFailure(response.code(), body)}); " +
                    "treating it as a non-Proton address, so nothing is end-to-end encrypted to it")
                Answer.NotProton
            }
            else -> Answer.Failed(unexpectedKeyLookupFailure(response.code(), body) ?: "HTTP ${response.code()}")
        }
    }

    /**
     * The key of [guest], a Proton guest of [all]: the first of [GuestKeyChoice.candidates] this phone can encrypt to,
     * which is Proton's web's key unless the phone cannot encrypt to that one. Null, with a warning, when there is none.
     */
    private fun choose(email: String, all: GuestKeyChoice.AllKeys, guest: GuestKeyChoice.Guest, preferV6: Boolean, use: String): String? {
        if (all.unreadable > 0) {
            log(true, "${all.unreadable} key(s) of guest $email cannot be read on this phone and were left out")
        }
        val candidates = GuestKeyChoice.candidates(guest.keys, preferV6)
        val chosen = candidates.firstOrNull { encrypts(it.armored) }
        val where = if (guest.catchAll) "catch-all " else ""
        when {
            chosen == null -> log(true, "No key of Proton guest $email can be used for the $use (${guest.keys.size} " +
                "${where}key(s), ${candidates.size} neither compromised nor obsolete, none this phone can encrypt to); " +
                "treating it as a non-Proton address, so nothing is end-to-end encrypted to it")
            chosen !== candidates.first() -> log(true, "The $use for guest $email goes to their v${chosen.version} " +
                "${where}key: this phone cannot encrypt to their v${candidates.first().version} key, which Proton's web would use")
            else -> log(false, "The $use for guest $email goes to their v${chosen.version} ${where}key (keys/all)")
        }
        return chosen?.armored
    }

    /**
     * Null for [email], whom [all] does not make a Proton guest, with a warning when keys Proton lists for it were left
     * out because this phone cannot read them (2.2.10, review finding CG-2). Proton's web leaves out a key it cannot
     * import as well, and so may decide the same; but with no key left the guest's invitation goes unencrypted and they
     * get no copy of the event. Up to 2.2.9 such a key failed the send with a logged error; the first 2.2.10 rewrite
     * left it out without a word.
     */
    private fun notProton(email: String, all: GuestKeyChoice.AllKeys): String? {
        if (all.unreadable > 0) {
            log(true, "${all.unreadable} key(s) Proton lists for guest $email cannot be read on this phone and were " +
                "left out; without them it is handled as a non-Proton address, " +
                "so nothing is end-to-end encrypted to it")
        }
        return null
    }

    /**
     * The key a shared event is wrapped to for [email], a Proton address with end-to-end encryption off for mail: the
     * web asks again with InternalOnly=1 and keeps every key of the address, v4 first ([GuestKeyChoice.forSharedEvent]).
     * No older route here: it cannot tell such an address apart.
     */
    private suspend fun keyWithMailEncryptionOff(email: String): String? = when (val answer = allKeys(email, internalOnly = true)) {
        is Answer.Keys -> {
            val guest = GuestKeyChoice.forSharedEvent(answer.all)
            if (guest.kind == GuestKeyChoice.Kind.PROTON) {
                choose(email, answer.all, guest, preferV6 = false, use = "event copy")
            } else {
                notProton(email, answer.all)
            }
        }
        Answer.NotProton -> null
        is Answer.Failed -> {
            log(true, "Key lookup for guest $email, a Proton address with end-to-end encryption off for mail, failed " +
                "(${answer.reason}); no copy of the event is made for it")
            null
        }
    }

    /**
     * The older route, read as up to 2.2.9, after keys/all failed for [reason]. Its key is used only when this phone
     * can encrypt to it, as a key of keys/all ([choose]; 2.2.10, review finding CG-2): the invitation's calendar file
     * is encrypted to every Proton guest at once, and a create's event copies too, so until then (and up to 2.2.9) one
     * key the bridge refused failed the invitation for every guest, and on a create took every guest's copy with it.
     */
    private suspend fun olderRoute(email: String, reason: String): String? {
        log(true, "keys/all for $email failed ($reason); asking the older key route instead")
        return try {
            val response = apiClient.getPublicKeys(accountName, email)
            if (!response.isSuccessful) {
                val body = try { response.errorBody()?.string() } catch (_: Exception) { null }
                // An external address normally comes back as a 200 with RecipientType 2, and a missing or non-Proton
                // address can also fail with 33102 or 33103. Anything else is a real failure: it silently downgrades a
                // Proton recipient to external.
                unexpectedKeyLookupFailure(response.code(), body)?.let { failure ->
                    log(true, "Key lookup for $email failed ($failure); treating it as a non-Proton address, " +
                        "so nothing is end-to-end encrypted to it")
                }
                null
            } else {
                val key = protonRecipientKey(response.body())
                if (key == null || encrypts(key)) {
                    key
                } else {
                    log(true, "This phone cannot encrypt to the key the older key route gives for $email; " +
                        "treating it as a non-Proton address, so nothing is end-to-end encrypted to it")
                    null
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            log(true, "Key lookup for $email failed (${e.message}); treating it as a non-Proton address, " +
                "so nothing is end-to-end encrypted to it")
            null
        }
    }
}
