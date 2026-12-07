package me.proton.sync.account

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import me.proton.sync.api.VerificationMethods

/**
 * The messages Proton's verification page sends the app that holds it (B-024, 2.2.5).
 *
 * With a JavaScript interface named AndroidInterface on the page, the page calls AndroidInterface.dispatch with each
 * message as a JSON string, {"type": ..., "payload": {...}} (WebClients packages/shared/lib/broadcast/broadcast.ts and
 * applications/verify/src/app/broadcast.ts). Proton's own Android Mail receives them the same way:
 *  - HUMAN_VERIFICATION_SUCCESS {token, type}: the answer. type is the method (captcha, email, sms, ownership-email,
 *    ownership-sms) and goes to Proton as the token's type. An email or SMS token is the address or phone number and
 *    the code ("<destination>:<code>").
 *  - NOTIFICATION {type, text}: a message for the user, which the page leaves to the app once AndroidInterface exists.
 *  - CLOSE: the user left the page's flow. ERROR: the page could not go on, followed by LOADED. When its translations
 *    could not load it shows its own error screen; when an ownership method's data could not be read (an expired or
 *    refused challenge, no network) it keeps its spinner, and the page leaves the error to the app (Verify.tsx: "for
 *    clients that don't handle the error message"), which offers a reload (CaptchaActivity), as Android Mail does.
 *    LOADED. RESIZE: not needed by a full-screen page.
 *
 * Pure (Gson only), tested on the JVM. Nothing here logs, and no message prints its token or text.
 */
internal object VerificationPageMessage {

    /** Longest message read at all: a real one is a few hundred characters. */
    const val MAX_CHARS = 16_384

    /** Longest token sent to Proton. */
    const val MAX_TOKEN_CHARS = 8_192

    /** Longest notification text shown. */
    const val MAX_NOTIFICATION_CHARS = 300

    private val KIND = Regex("[a-z]{1,16}")
    private val CONTROL = Regex("\\p{Cntrl}")
    private val WHITESPACE = Regex("\\s+")

    sealed class Message {
        /** The answer to send. A plain class: its toString never prints the token. */
        class Success(val token: String, val type: String) : Message() {
            override fun toString() = "Success(type=$type)"
        }

        /** An answer the app cannot send ([reason] names why, for the log). */
        class Unusable(val reason: String) : Message() {
            override fun toString() = "Unusable($reason)"
        }

        /** A message to show the user; [kind] (error, success, info, warning or other) for the log. */
        class Notification(val kind: String, val text: String) : Message() {
            override fun toString() = "Notification(kind=$kind)"
        }

        object Close : Message() {
            override fun toString() = "Close"
        }

        /** The page could not load: Proton's status and code, when it gave them. */
        class Error(val status: Int?, val code: Int?) : Message() {
            override fun toString() = "Error(status=$status, code=$code)"
        }

        object Loaded : Message() {
            override fun toString() = "Loaded"
        }

        /** Anything else: a resize, an unknown type, or not a message at all. */
        object Ignored : Message() {
            override fun toString() = "Ignored"
        }
    }

    fun parse(json: String?): Message {
        if (json == null || json.length > MAX_CHARS) return Message.Ignored
        val message = try {
            JsonParser.parseString(json).takeIf { it.isJsonObject }?.asJsonObject
        } catch (_: Exception) {
            null
        } ?: return Message.Ignored
        val payload = message.get("payload")?.takeIf { it.isJsonObject }?.asJsonObject
        return when (string(message, "type")) {
            "HUMAN_VERIFICATION_SUCCESS" -> success(payload)
            "NOTIFICATION" -> notification(payload)
            "CLOSE" -> Message.Close
            "ERROR" -> Message.Error(int(payload, "status"), int(payload, "code"))
            "LOADED" -> Message.Loaded
            else -> Message.Ignored
        }
    }

    /**
     * True when [token] can go in an HTTP header: printable ASCII only, and not too long. OkHttp refuses any other
     * character with an exception when it builds the request, so an address with letters outside ASCII cannot be sent.
     */
    fun isSendable(token: String): Boolean = token.length <= MAX_TOKEN_CHARS && token.all { it in ' '..'~' }

    private fun success(payload: JsonObject?): Message {
        val type = VerificationMethods.acceptedTokenType(string(payload, "type"))
            ?: return Message.Unusable("a method the app does not send")
        val token = string(payload, "token")
        if (token.isNullOrEmpty()) return Message.Unusable("no token")
        if (!isSendable(token)) return Message.Unusable("a token an HTTP header cannot carry")
        return Message.Success(token, type)
    }

    private fun notification(payload: JsonObject?): Message {
        val raw = string(payload, "text") ?: return Message.Ignored
        val text = WHITESPACE.replace(CONTROL.replace(raw, " "), " ").trim()
        if (text.isEmpty()) return Message.Ignored
        val kind = string(payload, "type")?.takeIf { KIND.matches(it) } ?: "other"
        val shown = if (text.length > MAX_NOTIFICATION_CHARS) text.take(MAX_NOTIFICATION_CHARS) + "…" else text
        return Message.Notification(kind, shown)
    }

    private fun string(obj: JsonObject?, key: String): String? =
        obj?.get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

    private fun int(obj: JsonObject?, key: String): Int? =
        obj?.get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt

    /**
     * The debug fixture's page messages (signin-fixture verify, played by the verification screen instead of the page):
     * [step] is success:<type>, notification, close, error, loaded, resize, bad-type, non-ascii, empty-token or garbage.
     * Made-up values only. Null for an unknown step.
     */
    fun fixture(step: String): String? {
        fun success(token: String, type: String) =
            """{"type":"HUMAN_VERIFICATION_SUCCESS","payload":{"token":"$token","type":"$type"}}"""
        return when {
            step.startsWith("success:") -> {
                val type = step.removePrefix("success:")
                val token = when (type) {
                    VerificationMethods.EMAIL -> "fixture@example.com:123456"
                    VerificationMethods.SMS -> "+12025550100:123456"
                    else -> "fixture-not-a-real-token"
                }
                success(token, type)
            }
            step == "notification" ->
                """{"type":"NOTIFICATION","payload":{"type":"error","text":"Fixture notification: invalid verification code"}}"""
            step == "close" -> """{"type":"CLOSE"}"""
            step == "error" -> """{"type":"ERROR","payload":{"message":"Fixture error","status":500,"code":2500}}"""
            step == "loaded" -> """{"type":"LOADED"}"""
            step == "resize" -> """{"type":"RESIZE","payload":{"height":480}}"""
            step == "bad-type" -> success("fixture-not-a-real-token", "invite")
            step == "non-ascii" -> success("fixture-ä@example.com:123456", VerificationMethods.EMAIL)
            step == "empty-token" -> success("", VerificationMethods.CAPTCHA)
            step == "garbage" -> "not a message"
            else -> null
        }
    }
}
