package me.proton.sync.account

import android.content.Context
import androidx.preference.PreferenceManager
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import me.proton.sync.SyncLog
import me.proton.sync.api.ProtonApiClient
import me.proton.sync.api.SessionRevoker
import me.proton.sync.crypto.SecureStorage
import java.util.UUID

/**
 * Sessions a sign-in left that still have to be ended on Proton (2.2.5, SignInSessions): an attempt Android ended the
 * app during (the user left for an authenticator app or an emailed code), and an attempt's or a replaced session's
 * whose end failed (no network, a server error) or never ran (the app ended first).
 * Each held attempt's session, and the session a finished sign-in replaced while it is ended, is recorded here,
 * encrypted (SecureStorage, as the accounts' tokens are), in the app's own preferences. The record goes once the attempt
 * finished (it became an account's session) or its end is settled (ended, no longer valid, refused for good); an end
 * that refreshed the session and then failed rewrites it with the new tokens ([settle]). At each start of the app (ProtonSyncApp) every record left is ended on
 * Proton, at most [MAX_TRIES] times, never one whose session an account stores (a process that ended between storing
 * the final session and dropping the record). The app runs in one process, so a record left at a start belongs to a
 * process that ended. Never exported (a settings export takes only the keys it lists), and the key has no
 * underscore-separated words an account rename could match (SyncPreferences.renamedAccountKey).
 */
internal object PendingSessionEnds {

    private const val TAG = "SessionRevoker"

    /** One record per session to end (a held attempt, a replaced session, ...): this prefix and a random id (never the session's id). */
    const val PREFIX = "signinAttemptEnd:"

    /** Starts at which a record whose end keeps failing is tried; then its session is left to expire. */
    const val MAX_TRIES = 3

    /** Records [session], a session a sign-in left to end; the record's id, or null when there is nothing to end. */
    fun remember(context: Context, session: AccountSession): String? {
        if (session.uid.isEmpty()) return null
        val id = UUID.randomUUID().toString()
        write(context, id, session, tries = 0)
        return id
    }

    /**
     * Rewrites the record [id] with [session]'s tokens, keeping its tries, when an end had to refresh the session first
     * (SessionRevoker's onRotated): the record's old refresh token is retired by then. Nothing when the record is gone
     * (its last try, or another settled it).
     */
    fun update(context: Context, id: String, session: AccountSession) {
        val stored = prefs(context).getString(PREFIX + id, null) ?: return
        val tries = decode(stored)?.second ?: return
        write(context, id, session, tries)
    }

    /** Drops the record [id], at once on disk: its attempt became an account's session, or its session's end is settled. */
    fun forget(context: Context, id: String) {
        prefs(context).edit().remove(PREFIX + id).commit()
    }

    /**
     * At the app's start, off the main thread: ends on Proton the session of every record left, except one whose
     * session id is in [storedUids] (the sessions the accounts store: it became an account's session, and is dropped).
     */
    fun endLeftovers(context: Context, api: ProtonApiClient, storedUids: Set<String>) {
        val prefs = prefs(context)
        for (key in prefs.all.keys.filter { it.startsWith(PREFIX) }) {
            val id = key.removePrefix(PREFIX)
            val record = prefs.getString(key, null)?.let { decode(it) }
            if (record == null) {
                SyncLog.w(TAG, "A record of a session to end could not be read; that session expires on its own")
                forget(context, id)
                continue
            }
            val (session, tries) = record
            if (session.uid in storedUids) {
                SyncLog.i(TAG, "A record of a session to end names a session an account uses: kept, record dropped")
                forget(context, id)
                continue
            }
            // Counted before the try, so a crash during it never makes it endless.
            if (tries + 1 >= MAX_TRIES) forget(context, id) else write(context, id, session, tries + 1)
            end(context, api, id, session, "a session a sign-in left behind")
        }
    }

    /**
     * Ends [session] on Proton now, recorded until the end is settled: a failed end (no network, a rate limit), or a
     * process that ends first, leaves it to the next start. For the sessions a sign-in leaves that nothing else records
     * (one a recreation cancelled, a FIDO2-only account's) and a removed account's.
     */
    fun endRecorded(context: Context, api: ProtonApiClient, session: AccountSession, why: String) =
        end(context, api, remember(context, session), session, why)

    /**
     * Ends the record [id]'s [session] on Proton (null: no record): the record takes the new tokens at once when the end
     * has to refresh the session first, and goes once the end is settled; a failed end keeps it for the next start.
     */
    fun end(context: Context, api: ProtonApiClient, id: String?, session: AccountSession, why: String) {
        SessionRevoker.revoke(
            api, session, why,
            onRotated = { tokens ->
                if (id != null) update(context, id, session.copy(accessToken = tokens.accessToken, refreshToken = tokens.refreshToken))
            },
        ) { outcome ->
            if (id != null && outcome.settled) forget(context, id)
        }
    }

    private fun write(context: Context, id: String, session: AccountSession, tries: Int) {
        val record = JsonObject().apply {
            addProperty("name", session.accountName)
            addProperty("uid", session.uid)
            addProperty("access", session.accessToken)
            addProperty("refresh", session.refreshToken)
            addProperty("tries", tries)
        }.toString()
        prefs(context).edit().putString(PREFIX + id, SecureStorage.encrypt(record)).commit()
    }

    private fun decode(stored: String): Pair<AccountSession, Int>? = try {
        val record = JsonParser.parseString(SecureStorage.decrypt(stored)).asJsonObject
        val session = AccountSession(
            accountName = record.get("name")?.asString.orEmpty(),
            accessToken = record.get("access")?.asString.orEmpty(),
            refreshToken = record.get("refresh")?.asString.orEmpty(),
            uid = record.get("uid")?.asString.orEmpty(),
        )
        if (session.uid.isEmpty()) null else session to (record.get("tries")?.asInt ?: 0)
    } catch (_: Exception) {
        null
    }

    private fun prefs(context: Context) = PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
}
