package me.proton.sync.account

import android.content.Context
import android.content.SharedPreferences
import androidx.preference.PreferenceManager
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import me.proton.sync.SyncLog
import me.proton.sync.api.ProtonApiClient
import me.proton.sync.api.SessionRevoker
import me.proton.sync.crypto.SecureStorage
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Sessions the app no longer uses that still have to be ended on Proton (2.2.5, SignInSessions): an attempt Android ended
 * the app during (the user left for an authenticator app or an emailed code), and an attempt's, a replaced session's or a
 * removed account's whose end failed or never ran (the app ended first).
 * Each is recorded here, encrypted (SecureStorage, as the accounts' tokens are), in the app's own preferences.
 *
 * One rule (2.3.2, B-045): a record stays, with the session's newest tokens written before anything is done with them
 * ([Records.update]; Proton retires a refresh token with its first use), until Proton ended the session or answered that it
 * no longer knows it (SessionRevoker.Outcome.settled), or until the first try after it is [MAX_AGE_MS] old, however that
 * ends: the app may not have run for longer. An attempt's goes too once it became an account's session. Until then a record had three tries, whatever they met: gone before the third, it lost the tokens
 * that one rotated, and Proton asking for a human verification settled it, both with the session still valid.
 *
 * Each start of the app (ProtonSyncApp) tries every record left once, never one whose session an account stores (a process
 * that ended between storing the final session and dropping the record), nor one this process wrote itself: its own end may
 * be under way, and two of them would spend one refresh token. The app runs in one process, so a sign-in's record of an
 * earlier one belongs to a process that ended. Not so a removed account's (2.2.10, B-022): Android can start the process to
 * ask the authenticator before it removes an account (RemovedAccountSession), and the account may still store the session at
 * a later start, which is why such a record ([Record.removal]) is kept then instead of dropped. Never exported (a settings
 * export takes only the keys it lists), and no account rename moves the key (SyncPreferences.renamedAccountKey moves only
 * keys of an account's own prefixes).
 */
internal object PendingSessionEnds {

    private const val TAG = "SessionRevoker"

    /** One record per session to end (a held attempt, a replaced session, ...): this prefix and a random id (never the session's id). */
    const val PREFIX = "signinAttemptEnd:"

    /**
     * How long a record is kept: 30 days from when it was written, or from the first start that finds it without a time (one
     * of a version before 2.3.2). Proton's sources do not say how long an unused refresh token lives (only that the web app's
     * cookies of a lasting session do for a year), so this is the app's own limit: long enough for an outage, a verification
     * the user has yet to answer or an update of the app, and an end to asking where Proton refuses it for good.
     */
    const val MAX_AGE_MS = 30L * 24 * 60 * 60 * 1000

    /** The ids of the records this process wrote. */
    private val writtenHere: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private fun records(context: Context) = Records(
        PreferenceManager.getDefaultSharedPreferences(context.applicationContext),
        now = System::currentTimeMillis,
        seal = SecureStorage::encrypt,
        open = SecureStorage::decrypt,
        log = { SyncLog.i(TAG, it) },
        writtenHere = writtenHere,
    )

    /** [Records.remember] in the app's preferences: the record's id, or null when there is nothing to end. */
    fun remember(context: Context, session: AccountSession, removal: Boolean = false): String? = records(context).remember(session, removal)

    /** [Records.forget]: its attempt became an account's session, or its session's end is settled. */
    fun forget(context: Context, id: String) = records(context).forget(id)

    /** At the app's start, off the main thread: ends on Proton the session of every record [Records.leftovers] gives. */
    fun endLeftovers(context: Context, api: ProtonApiClient, storedUids: Set<String>) {
        for (left in records(context).leftovers(storedUids)) {
            end(context, api, left.id, left.session, if (left.removal) "a removed account's session" else "a session a sign-in left behind") {
                if (left.lastTry) forget(context, left.id)
            }
        }
    }

    /**
     * Ends [session] on Proton now, recorded until the end is settled: a failed end, or a process that ends first, leaves
     * it to the next start. For the sessions a sign-in leaves that nothing else records (one a recreation cancelled, a
     * FIDO2-only account's) and a removed account's. [onOutcome] as in [end].
     */
    fun endRecorded(
        context: Context,
        api: ProtonApiClient,
        session: AccountSession,
        why: String,
        removal: Boolean = false,
        onOutcome: (SessionRevoker.Outcome) -> Unit = {},
    ) = end(context, api, remember(context, session, removal), session, why, onOutcome)

    /**
     * Ends the record [id]'s [session] on Proton (null: no record): the record takes the new tokens at once when the end
     * has to refresh the session first, and goes once the end is settled; a failed end keeps it for the next start.
     * [onOutcome] gets how the end went, after the record was dealt with, on a background thread: Android's removal of an
     * account waits for it (RemovedAccountSession, 2.2.10).
     */
    fun end(
        context: Context,
        api: ProtonApiClient,
        id: String?,
        session: AccountSession,
        why: String,
        onOutcome: (SessionRevoker.Outcome) -> Unit = {},
    ) {
        val records = records(context)
        SessionRevoker.revoke(
            api, session, why,
            onRotated = { tokens -> if (id != null) records.update(id, tokens) },
        ) { outcome ->
            if (id != null && outcome.settled) records.forget(id)
            onOutcome(outcome)
        }
    }

    /**
     * A record: the session to end, when it was written ([sinceMs]), whether it is a removed account's, and whether it is
     * past its age ([MAX_AGE_MS]), so that it goes after this try whatever comes of it.
     */
    class Record(val id: String, val session: AccountSession, val sinceMs: Long, val removal: Boolean, val lastTry: Boolean = false)

    /** The records in [prefs], sealed with [seal] and opened with [open]. Apart from Android, so a JVM test runs it. */
    class Records(
        private val prefs: SharedPreferences,
        private val now: () -> Long,
        private val seal: (String) -> String,
        private val open: (String) -> String,
        private val log: (String) -> Unit,
        private val writtenHere: MutableSet<String> = HashSet(),
    ) {
        /**
         * Records [session], one to end; the record's id, or null when there is nothing to end. [removal]: the session of an
         * account being removed (2.2.10, B-022), which [leftovers] keeps while an account still stores it.
         */
        fun remember(session: AccountSession, removal: Boolean = false): String? {
            if (session.uid.isEmpty()) return null
            val id = UUID.randomUUID().toString()
            writtenHere.add(id)
            write(Record(id, session, now(), removal))
            return id
        }

        /** The record [id] takes [tokens], its session's new ones, and keeps its age. Nothing when it is gone (settled). */
        fun update(id: String, tokens: SessionRevoker.Tokens) {
            val record = read(id) ?: return
            val session = record.session.copy(accessToken = tokens.accessToken, refreshToken = tokens.refreshToken)
            write(Record(id, session, record.sinceMs, record.removal))
        }

        /** Drops the record [id], at once on disk. */
        fun forget(id: String) {
            prefs.edit().remove(PREFIX + id).commit()
        }

        /**
         * The records an earlier process left whose sessions are to be ended now; [storedUids]: the sessions the accounts
         * store. Drops those that are over: unreadable, or an account's session by now. One past its age is tried a last time.
         */
        fun leftovers(storedUids: Set<String>): List<Record> =
            prefs.all.keys.filter { it.startsWith(PREFIX) }.map { it.removePrefix(PREFIX) }.filter { it !in writtenHere }.mapNotNull { id ->
                val record = read(id)
                val why = when {
                    record == null -> "could not be read"
                    record.session.uid in storedUids -> if (record.removal) return@mapNotNull null else "names a session an account uses"
                    else -> return@mapNotNull Record(id, record.session, record.sinceMs, record.removal, lastTry = now() - record.sinceMs > MAX_AGE_MS)
                }
                log("A record of a session to end $why: dropped")
                forget(id)
                null
            }

        private fun write(record: Record) {
            val json = JsonObject().apply {
                addProperty("name", record.session.accountName)
                addProperty("uid", record.session.uid)
                addProperty("access", record.session.accessToken)
                addProperty("refresh", record.session.refreshToken)
                addProperty("since", record.sinceMs)
                if (record.removal) addProperty("removal", true)
            }.toString()
            prefs.edit().putString(PREFIX + record.id, seal(json)).commit()
        }

        /**
         * The record [id], null when there is none that can be read. One without a time (written before 2.3.2), or with one
         * the clock was set back behind, starts its age now, and is written so.
         */
        private fun read(id: String): Record? {
            val stored = prefs.getString(PREFIX + id, null) ?: return null
            val json = try {
                JsonParser.parseString(open(stored)).asJsonObject
            } catch (_: Exception) {
                return null
            }
            fun text(field: String) = json.get(field)?.asString.orEmpty()
            val session = AccountSession(accountName = text("name"), accessToken = text("access"), refreshToken = text("refresh"), uid = text("uid"))
            if (session.uid.isEmpty()) return null
            val since = json.get("since")?.asLong?.takeIf { it <= now() }
            // A record from before 2.2.10 has no removal field: a sign-in's, as all were then.
            return Record(id, session, since ?: now(), json.get("removal")?.asBoolean ?: false).also { if (since == null) write(it) }
        }
    }
}
