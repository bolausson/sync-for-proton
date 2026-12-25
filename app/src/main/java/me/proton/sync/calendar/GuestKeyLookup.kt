package me.proton.sync.calendar

import kotlinx.coroutines.runBlocking
import me.proton.sync.SyncLog
import me.proton.sync.api.ADDRESS_ERROR_CODES
import me.proton.sync.api.GuestKeyChoice
import me.proton.sync.api.OUTSIDE_PROTON_CODE
import me.proton.sync.api.ProtonApiClient
import me.proton.sync.api.RECIPIENT_TYPE_EXTERNAL
import me.proton.sync.api.RECIPIENT_TYPE_INTERNAL
import me.proton.sync.api.keyLookupFailure
import me.proton.sync.api.protonErrorCode
import me.proton.sync.api.readOlderAnswer
import me.proton.sync.crypto.KeyManager

/**
 * The key a guest's invitation ([forMail]) and their copy of a shared event ([forSharedEvent]) are encrypted to, asked
 * of Proton as its web asks it (2.2.10, review finding INV-6): `GET core/v4/keys/all`, read by [GuestKeyChoice]. So a
 * post-quantum guest gets their v6 key, as Proton's web sends it (up to 2.2.9: the first key of the older route, their
 * v4 one), a key marked compromised or obsolete is never used, and a Proton address with end-to-end encryption off for
 * mail gets its invitation unencrypted, as from Proton's web, while its copy of the event still goes to its own key.
 *
 * What comes back is who the guest is ([Guest]), never just "no key" (2.3.2, B-048): an email's text and calendar file go to Proton with
 * their keys in clear as soon as one of its guests is an outside one (InvitePackage), so only [Guest.Outside], somebody Proton itself
 * says is outside or gets no encrypted mail, may count as one. Through 2.3.1 every guest without a key did: a mistyped Proton
 * address, a Proton guest whose keys are all marked bad, and anyone while Proton could not be asked. One of them on the list,
 * and Proton could read what the others got, the key of the stored event in the calendar file included.
 *
 * Where the app differs from the web, on purpose:
 * - The web refuses a guest whose chosen key cannot be encrypted to. go-crypto also refuses a key made after the phone's
 *   clock, so a guest's v6 key made minutes ago would fail on a phone that runs behind; the app then takes the guest's
 *   next usable key ([GuestKeyChoice.candidates]), their v4 primary one, as KeyManager.toOwnCopy does for the sender.
 * - When keys/all fails for any reason other than an answer about the address (an HTTP error without such a code, an
 *   answer of another shape, no connection), the older `GET keys?Email=` route is asked once ([readOlderAnswer]), so a
 *   change of the new route does not stop the emails to Proton guests. The web has no older route to ask.
 *
 * No line of the log names a guest: it says what became of one, and why.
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

    /** Who a guest is, by what Proton says of the address. */
    internal sealed class Guest {
        /** A Proton guest, with the armored key their copy is encrypted to. */
        class HasKey(val armored: String) : Guest()

        /** Outside Proton for certain, or a Proton address with end-to-end encryption off for mail: nothing is encrypted to it, as from Proton's web. */
        object Outside : Guest()

        /** Proton could not be asked, for [reason]: another time it may say any of the others. */
        class Unknown(val reason: String) : Guest()

        /** Nothing can be sent to it, for [reason]: Proton has no such address, or no key of it that may be used. Proton's web sends it nothing either. */
        class Unreachable(val reason: String) : Guest()

        val key: String? get() = (this as? HasKey)?.armored

        /** Never the key (B-117): an armored public key names its owner. */
        override fun toString(): String = when (this) {
            is HasKey -> "HasKey"
            Outside -> "Outside"
            is Unknown -> "Unknown($reason)"
            is Unreachable -> "Unreachable($reason)"
        }
    }

    /** What one keys/all request gave. */
    internal sealed class Answer {
        /** The address's keys, read. */
        class Keys(val all: GuestKeyChoice.AllKeys) : Answer()

        /** The address is outside Proton (33103). */
        object Outside : Answer()

        /** Proton says of the address that nothing can go to it, one of [ADDRESS_ERROR_CODES] ([reason]). */
        class Refused(val reason: String) : Answer()

        /** The route failed, for [reason]: the older route is asked instead. */
        class Failed(val reason: String) : Answer()
    }

    /**
     * Who [email] is for an email about an event, and the key it is encrypted to: a Proton guest's key that takes email, v6
     * before v4 as Proton's web prefers it for email (getEncryptionPreferences: preferV6Keys = intendedForEmail).
     */
    suspend fun forMail(email: String): Guest = when (val answer = allKeys(email, internalOnly = false)) {
        is Answer.Keys -> {
            val guest = GuestKeyChoice.forMail(answer.all)
            when (guest.kind) {
                GuestKeyChoice.Kind.PROTON -> choose(email, answer.all, guest, preferV6 = true, use = "invitation")
                GuestKeyChoice.Kind.PROTON_NOT_FOR_MAIL -> withoutKey(answer.all).also {
                    if (it is Guest.Outside) log(false, "A guest is a Proton address with end-to-end encryption off for mail; " +
                        "their invitation goes unencrypted, as Proton's web sends it")
                }
                GuestKeyChoice.Kind.OUTSIDE -> withoutKey(answer.all)
            }
        }
        Answer.Outside -> Guest.Outside
        is Answer.Refused -> Guest.Unreachable(answer.reason)
        is Answer.Failed -> olderRoute(email, answer.reason, mail = true)
    }

    /**
     * Who [email] is for a copy of a shared event, and the key its AddressKeyPacket is wrapped to; only [Guest.HasKey] gets one.
     * As Proton's web (getAddedAttendeesPublicKeysMap): a Proton guest's email key ([forMail]), and for a Proton
     * address with end-to-end encryption off for mail, the key of a second question with InternalOnly=1, v4 first.
     */
    suspend fun forSharedEvent(email: String): Guest = when (val answer = allKeys(email, internalOnly = false)) {
        is Answer.Keys -> {
            val guest = GuestKeyChoice.forMail(answer.all)
            when (guest.kind) {
                GuestKeyChoice.Kind.PROTON -> choose(email, answer.all, guest, preferV6 = true, use = "event copy")
                GuestKeyChoice.Kind.PROTON_NOT_FOR_MAIL -> keyWithMailEncryptionOff(email)
                GuestKeyChoice.Kind.OUTSIDE -> withoutKey(answer.all)
            }
        }
        Answer.Outside -> Guest.Outside
        is Answer.Refused -> Guest.Unreachable(answer.reason)
        is Answer.Failed -> olderRoute(email, answer.reason, mail = false)
    }

    /**
     * [forSharedEvent] for each of [emails], in order, for a caller outside a coroutine (CalendarSyncAdapter's create
     * and update): each guest that gets a copy of the event, with the key it is wrapped to. A guest without one is only left out:
     * nothing is encrypted less for the others, and the event itself never waits for a guest. One blocking lookup per
     * guest, each on its own (2.2.10, review finding CG-1): an exception out of one guest's lookup leaves out that
     * guest alone, with a warning, as up to 2.2.9, where the first 2.2.10 rewrite let it take every guest's copy with
     * it. The one to expect is runBlocking's InterruptedException when the thread is interrupted, which also clears the
     * interrupt. It is not passed on: a calendar sync runs on a worker that Android's cancel does not interrupt
     * (SyncUtils.runUninterruptible), so one there would be stray, and passing it on would fail whichever blocking call
     * of the sync came next. Never throws an exception.
     */
    fun forSharedEvents(emails: List<String>): List<Pair<String, String>> = emails.mapNotNull { email ->
        try {
            val guest = runBlocking { forSharedEvent(email) }
            if (guest is Guest.Unknown || guest is Guest.Unreachable) log(true, "No copy of the event is made for a guest: $guest")
            guest.key?.let { email to it }
        } catch (e: Exception) {
            log(true, "Key lookup for a guest stopped (${e.javaClass.simpleName}" +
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
        val failure = keyLookupFailure(response.code(), body)
        return when (protonErrorCode(body)) {
            OUTSIDE_PROTON_CODE -> Answer.Outside
            in ADDRESS_ERROR_CODES -> Answer.Refused(failure)
            else -> Answer.Failed(failure)
        }
    }

    /**
     * The key of [guest], a Proton guest of [all]: the first of [GuestKeyChoice.candidates] this phone can encrypt to,
     * which is Proton's web's key unless the phone cannot encrypt to that one. Without one the guest cannot be reached, as in the web:
     * expired or revoked keys look the same here as one made after the phone's clock, and only the last would pass by itself.
     */
    private fun choose(email: String, all: GuestKeyChoice.AllKeys, guest: GuestKeyChoice.Guest, preferV6: Boolean, use: String): Guest {
        if (all.unreadable > 0) {
            log(true, "${all.unreadable} key(s) of a guest cannot be read on this phone and were left out")
        }
        val candidates = GuestKeyChoice.candidates(guest.keys, preferV6)
        val chosen = candidates.firstOrNull { encrypts(it.armored) }
        val where = if (guest.catchAll) "catch-all " else ""
        when {
            chosen == null -> return Guest.Unreachable("none of ${guest.keys.size} ${where}key(s) can be used for the $use: " +
                "${candidates.size} neither compromised nor obsolete, none this phone can encrypt to")
            chosen !== candidates.first() -> log(true, "The $use for a guest goes to their v${chosen.version} " +
                "${where}key: this phone cannot encrypt to their v${candidates.first().version} key, which Proton's web would use")
            else -> log(false, "The $use for a guest goes to their v${chosen.version} ${where}key (keys/all)")
        }
        return Guest.HasKey(chosen.armored)
    }

    /**
     * Who somebody is whom [all] gives no key that takes email: outside, as Proton's web has it (getPublicKeysEmailHelperWithKT), also where their
     * domain gets its mail at Proton: a catch-all address with encryption off for mail takes the email, and an address that does not exist has an
     * answer of its own (33102). Not where Proton lists a key this phone cannot read (2.2.10, review finding CG-2): their email may belong encrypted to that.
     */
    private fun withoutKey(all: GuestKeyChoice.AllKeys): Guest = when {
        all.unreadable > 0 -> Guest.Unreachable("${all.unreadable} key(s) Proton lists for the address cannot be read on this phone")
        else -> Guest.Outside
    }

    /**
     * The key a shared event is wrapped to for [email], a Proton address with end-to-end encryption off for mail: the
     * web asks again with InternalOnly=1 and keeps every key of the address, v4 first ([GuestKeyChoice.forSharedEvent]).
     * No older route here: it cannot tell such an address apart.
     */
    private suspend fun keyWithMailEncryptionOff(email: String): Guest = when (val answer = allKeys(email, internalOnly = true)) {
        is Answer.Keys -> {
            val guest = GuestKeyChoice.forSharedEvent(answer.all)
            if (guest.kind == GuestKeyChoice.Kind.PROTON) {
                choose(email, answer.all, guest, preferV6 = false, use = "event copy")
            } else {
                withoutKey(answer.all)
            }
        }
        Answer.Outside -> Guest.Outside
        is Answer.Refused -> Guest.Unreachable(answer.reason)
        is Answer.Failed -> Guest.Unknown("a Proton address with end-to-end encryption off for mail, whose keys could not be read: ${answer.reason}")
    }

    /**
     * The older route, after keys/all failed for [reason]. Read by the same rules: Proton's own word makes a guest an outside one
     * (RecipientType 2, or 33103), and a key is used only when its flags allow it and this phone can encrypt to it (through 2.3.1 the first
     * key whatever its flags). For [mail], keys that all refuse email leave it open: whether that is end-to-end
     * encryption off for mail only keys/all says.
     */
    private suspend fun olderRoute(email: String, reason: String, mail: Boolean): Guest {
        log(true, "keys/all for a guest failed ($reason); asking the older key route instead")
        val response = try {
            apiClient.getPublicKeys(accountName, email)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return Guest.Unknown(e.message ?: e.javaClass.simpleName)
        }
        if (!response.isSuccessful) {
            val body = try { response.errorBody()?.string() } catch (_: Exception) { null }
            val failure = keyLookupFailure(response.code(), body)
            return when (protonErrorCode(body)) {
                OUTSIDE_PROTON_CODE -> Guest.Outside
                in ADDRESS_ERROR_CODES -> Guest.Unreachable(failure)
                else -> Guest.Unknown(failure)
            }
        }
        val answer = readOlderAnswer(response.body())
        if (answer.recipientType == RECIPIENT_TYPE_EXTERNAL) return Guest.Outside
        // Without a type a key still makes a Proton guest: the mistake that keeps the email encrypted.
        if (answer.recipientType != null && answer.recipientType != RECIPIENT_TYPE_INTERNAL || answer.recipientType == null && answer.keys.isEmpty()) {
            return Guest.Unknown("an answer of the older key route in a form this app does not read")
        }
        val usable = answer.keys.filter { it.usable }
        if (mail && usable.isNotEmpty() && usable.none { it.takesEmail }) return Guest.Unknown("the older key route lists only keys that refuse email")
        val chosen = usable.firstOrNull { (!mail || it.takesEmail) && encrypts(it.armored) }
        return if (chosen != null) Guest.HasKey(chosen.armored)
        else Guest.Unreachable("none of ${answer.keys.size} key(s) of the older key route can be used")
    }
}
