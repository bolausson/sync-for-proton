package me.proton.sync.api

import android.content.SharedPreferences
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import me.proton.sync.SyncPreferences

/**
 * The debug build's refusal fixture (B-030, 2.2.10; tools/debug/sync-debug.sh refusal-fixture): Proton's answer to the
 * upload or the deletion of one event or one contact of an account, made a refusal on the phone, without the network.
 * The ways the app handles Proton refusing (the three strikes, the lasting notices and the give-ups that 2.2.0 added, the
 * upload's three rejections and its rejected-events notice, a bulk deletion's confirmation kept until its give-up, B-020)
 * rested on JVM tests alone until then: nothing made Proton refuse on demand (TEST_PLAN_v2.2.0, "Cannot be checked by
 * hand").
 *
 * A [Target] is one event or contact by its Proton id, or [NEW]: every event or contact the account creates while the
 * fixture is armed (create one to test one). Its [Mode] picks Proton's answer:
 * - [Mode.REFUSE]: HTTP 422 with Code 2001, a refusal of the request itself. An event's or a contact's deletion
 *   (EventDeletionFailures, ContactDeletionFailures, the deletion pass's DeletionPassRefusals), its update, its creation
 *   (since 2.2.10 an event's update or creation counts in calendar.EventUploadRefusals, a contact's update in
 *   contacts.ContactEditRefusals: three failed syncs, then their lasting notices).
 * - [Mode.REJECT]: HTTP 200 with the item's own verdict a refusal (Code 2001 in Responses[].Response), the shape of
 *   events/sync (the upload's and the deletion pass's rejections) and of the contacts' batch calls: a contact refused
 *   inside a create batch (ContactUploadRefusals), a contact deletion refused for that contact (B-014). A contact's
 *   update has no such answer from Proton and gets the 422.
 * - [Mode.READ_ONLY]: events only, HTTP 400 with Code 2011, Proton's answer on a calendar that does not allow editing
 *   (an upload or a deletion given up at once).
 * Its Error text says that the fixture refused, and shows where the app shows Proton's own error.
 *
 * [Mode.LOST] is no refusal (2.2.10, round 11): the request goes to Proton, which takes it, and its answer is lost on the
 * phone, as when the connection is cut right then ([losesAnswer]; a read timeout for the app). What the next sync makes of
 * an update, a creation or a deletion Proton has and the phone does not know of (calendar.SentUpdate) cannot be tried by hand.
 *
 * A request it answers never reaches Proton; every other request goes as usual. [answerFor] decides, from the request's
 * method, path and body alone; AuthInterceptor asks it only while a target is armed for the request's account. Armed
 * only by the debug verb (settings.RefusalFixtureDebug) and, at a debug build's start, by [restore]: release builds
 * have no code that arms it. Kept in the preferences ([SyncPreferences.debugRefusalFixtureKey]) so a test over several
 * syncs survives Android ending the process between them; off ends it.
 */
internal object RefusalFixture {

    /** The target that stands for every new event or contact of the account. */
    const val NEW = "new"

    /** What the canned answers' Error says. */
    const val REFUSED_TEXT = "Refused by the refusal fixture (debug build)"
    const val REJECTED_TEXT = "Rejected by the refusal fixture (debug build)"
    const val READ_ONLY_TEXT = "This calendar does not allow editing events (refusal fixture, debug build)"

    enum class Kind(val word: String) { EVENT("event"), CONTACT("contact") }

    enum class Mode(val word: String) { REFUSE("refuse"), REJECT("reject"), READ_ONLY("readonly"), LOST("lost") }

    data class Target(val kind: Kind, val protonId: String, val mode: Mode)

    /** A canned answer: HTTP [code] with [body]; [what] names what it answered, for the log line (ids only). */
    class Answer(val code: Int, val body: String, val what: String)

    @Volatile
    private var armed: Map<String, Target> = emptyMap()

    /** The target armed for [accountName], if any. */
    fun targetOf(accountName: String): Target? = armed[accountName]

    /** Arm [target] for [accountName], replacing any other, and keep it in [prefs]. */
    @Synchronized
    fun arm(prefs: SharedPreferences, accountName: String, target: Target) {
        armed = armed + (accountName to target)
        prefs.edit().putString(SyncPreferences.debugRefusalFixtureKey(accountName), encode(target)).apply()
    }

    /** End the fixture for [accountName]; returns the target it had. */
    @Synchronized
    fun disarm(prefs: SharedPreferences, accountName: String): Target? {
        val was = armed[accountName]
        armed = armed - accountName
        prefs.edit().remove(SyncPreferences.debugRefusalFixtureKey(accountName)).apply()
        return was
    }

    /** At a debug build's start: the targets armed before the process ended. Returns how many. */
    @Synchronized
    fun restore(prefs: SharedPreferences): Int {
        val prefix = SyncPreferences.debugRefusalFixtureKey("")
        val found = HashMap<String, Target>()
        for ((key, value) in prefs.all) {
            if (!key.startsWith(prefix) || key.length == prefix.length) continue
            decode(value as? String)?.let { found[key.substring(prefix.length)] = it }
        }
        armed = found
        return found.size
    }

    /** "event:refuse:<Proton id>": the stored form. */
    fun encode(target: Target): String = "${target.kind.word}:${target.mode.word}:${target.protonId}"

    /** [encode]'s text back; null for anything else (a usable target only, [applies] and [validId]). */
    fun decode(raw: String?): Target? {
        val parts = raw?.split(':', limit = 3)?.takeIf { it.size == 3 } ?: return null
        val kind = Kind.entries.firstOrNull { it.word == parts[0] } ?: return null
        val mode = Mode.entries.firstOrNull { it.word == parts[1] } ?: return null
        return Target(kind, parts[2], mode).takeIf { applies(kind, mode) && validId(parts[2]) }
    }

    /** Whether [mode] is an answer Proton gives about a [kind]: read-only is about a calendar. */
    fun applies(kind: Kind, mode: Mode): Boolean = kind == Kind.EVENT || mode != Mode.READ_ONLY

    /** A Proton id (base64, plain or URL-safe, with its padding), or [NEW]. */
    fun validId(id: String): Boolean =
        id == NEW || (id.length in 8..200 && id.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it in "+/=-_" })

    /**
     * The canned answer to a request ([method], the URL's decoded path [segments], its [body] read on demand) when it is
     * an upload or a deletion of [target], else null: the request goes to Proton. The app sends one event per
     * events/sync request and one contact per deletion; a request about more than one never matches.
     */
    fun answerFor(target: Target, method: String, segments: List<String>, body: () -> String?): Answer? {
        if (target.mode == Mode.LOST) return null
        val path = segments.filter { it.isNotEmpty() }
        return when (target.kind) {
            Kind.EVENT -> eventAnswer(target, method, path, body)
            Kind.CONTACT -> contactAnswer(target, method, path, body)
        }
    }

    /**
     * What a request is that goes to Proton and whose answer the phone loses ([Mode.LOST]), when it is an upload or a
     * deletion of [target] as [answerFor] tells one, else null.
     */
    fun losesAnswer(target: Target, method: String, segments: List<String>, body: () -> String?): String? =
        if (target.mode != Mode.LOST) null else answerFor(target.copy(mode = Mode.REFUSE), method, segments, body)?.what

    /** PUT calendar/v1/{calendarId}/events/sync with the target's one operation (an update, a deletion, a creation). */
    private fun eventAnswer(target: Target, method: String, path: List<String>, body: () -> String?): Answer? {
        if (method != "PUT" || !path.endsWith("calendar", "v1", null, "events", "sync")) return null
        val events = parse(body())?.get("Events") as? JsonArray ?: return null
        val op = events.singleOrNull() as? JsonObject ?: return null
        val id = op.text("ID")
        val deletion = !op.has("Event")
        val matches = if (target.protonId == NEW) id == null && !deletion else id == target.protonId
        if (!matches) return null
        val what = when {
            id == null -> "the creation of a new event"
            deletion -> "the deletion of event $id"
            else -> "the update of event $id"
        }
        return when (target.mode) {
            Mode.REFUSE -> Answer(422, error(2001, REFUSED_TEXT), what)
            Mode.REJECT -> Answer(200, batch(listOf(indexed(0)), REJECTED_TEXT), what)
            Mode.READ_ONLY -> Answer(400, error(2011, READ_ONLY_TEXT), what)
            Mode.LOST -> null
        }
    }

    /**
     * PUT contacts/v4/delete with the target alone, PUT contacts/v4/{id} (an update), or, for [NEW], POST contacts/v4
     * (a create batch, every contact of it).
     */
    private fun contactAnswer(target: Target, method: String, path: List<String>, body: () -> String?): Answer? {
        if (target.mode == Mode.READ_ONLY) return null
        if (target.protonId == NEW) {
            if (method != "POST" || !path.endsWith("contacts", "v4")) return null
            val contacts = parse(body())?.get("Contacts") as? JsonArray ?: return null
            if (contacts.size() == 0) return null
            val what = "the creation of ${contacts.size()} new contact(s)"
            return when (target.mode) {
                Mode.REJECT -> Answer(200, batch(List(contacts.size()) { indexed(it) }, REJECTED_TEXT), what)
                else -> Answer(422, error(2001, REFUSED_TEXT), what)
            }
        }
        if (method != "PUT") return null
        if (path.endsWith("contacts", "v4", "delete")) {
            val ids = parse(body())?.get("IDs") as? JsonArray ?: return null
            val only = (ids.singleOrNull() as? JsonPrimitive)?.takeIf { it.isString }?.asString
            if (only != target.protonId) return null
            val what = "the deletion of contact $only"
            return when (target.mode) {
                Mode.REJECT -> Answer(200, batch(listOf(JsonObject().apply { addProperty("ID", only) }), REJECTED_TEXT), what)
                else -> Answer(422, error(2001, REFUSED_TEXT), what)
            }
        }
        if (path.endsWith("contacts", "v4", target.protonId)) {
            return Answer(422, error(2001, REFUSED_TEXT), "the update of contact ${target.protonId}")
        }
        return null
    }

    /** Whether the path ends with [tail]; a null in it stands for any one segment (a calendar's id). */
    private fun List<String>.endsWith(vararg tail: String?): Boolean =
        size >= tail.size && tail.indices.all { i -> tail[i] == null || this[size - tail.size + i] == tail[i] }

    private fun parse(text: String?): JsonObject? = try {
        text?.let { JsonParser.parseString(it) }?.takeIf { it.isJsonObject }?.asJsonObject
    } catch (_: Exception) {
        null
    }

    private fun JsonObject.text(name: String): String? =
        get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

    /** Proton's error answer: {"Code":code,"Error":text}. */
    private fun error(code: Int, text: String): String =
        JsonObject().apply { addProperty("Code", code); addProperty("Error", text) }.toString()

    private fun indexed(index: Int): JsonObject = JsonObject().apply { addProperty("Index", index) }

    /** A batch answer, Code 1001, in which each of [entries] (its Index or ID) gets the item's refusal, Code 2001. */
    private fun batch(entries: List<JsonObject>, text: String): String {
        val responses = JsonArray()
        for (entry in entries) {
            entry.add("Response", JsonObject().apply { addProperty("Code", 2001); addProperty("Error", text) })
            responses.add(entry)
        }
        return JsonObject().apply { addProperty("Code", 1001); add("Responses", responses) }.toString()
    }
}
