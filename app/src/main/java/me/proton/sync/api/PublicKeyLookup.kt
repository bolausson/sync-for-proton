package me.proton.sync.api

/**
 * `RecipientType` in a key-lookup response, from Proton's own definitions (go-proton-api
 * `contact_types.go`: RecipientTypeInternal = 1, RecipientTypeExternal = 2; WebClients
 * `RECIPIENT_TYPES.TYPE_INTERNAL = 1`).
 */
internal const val RECIPIENT_TYPE_INTERNAL = 1

/** `RecipientType` of an address outside Proton. */
internal const val RECIPIENT_TYPE_EXTERNAL = 2

/** One key of the older route's answer: [flags] null where the answer has none. */
internal class OlderKey(val armored: String, val flags: Int?) {
    /** Neither compromised nor obsolete, as [GuestKeyChoice.ApiKey.usable] reads the same flags of keys/all. */
    val usable: Boolean get() = flags == null || (flags and GuestKeyChoice.FLAG_NOT_COMPROMISED != 0 && flags and GuestKeyChoice.FLAG_NOT_OBSOLETE != 0)
    val takesEmail: Boolean get() = flags == null || flags and GuestKeyChoice.FLAG_EMAIL_NO_ENCRYPT == 0
}

/**
 * What a `GET keys?Email=` answer says, the older route asked where `GET core/v4/keys/all` fails (calendar.GuestKeyLookup): the
 * [recipientType], null where it says none, and the [keys] in Proton's order.
 *
 * Whether somebody is a Proton guest is the type's to say, exactly as Proton's web client decides it (`getIsInternalUser` in
 * WebClients `packages/mail-message/src/helpers/encryptionPreferences/contactPublicKeyModel.ts`), never "the answer has keys": an external domain that publishes WKD keys
 * puts those into the same `Keys` array.
 */
internal class OlderAnswer(val recipientType: Int?, val keys: List<OlderKey>)

internal fun readOlderAnswer(body: Map<String, Any>?): OlderAnswer = OlderAnswer(
    (body?.get("RecipientType") as? Number)?.toInt(),
    (body?.get("Keys") as? List<*>).orEmpty().mapNotNull { entry ->
        val key = entry as? Map<*, *>
        (key?.get("PublicKey") as? String)?.takeIf { it.isNotBlank() }?.let { OlderKey(it, (key["Flags"] as? Number)?.toInt()) }
    }
)

/** The answer that an address is outside Proton: KEY_GET_DOMAIN_EXTERNAL, the only code Proton's web reads so. */
internal const val OUTSIDE_PROTON_CODE = 33103

/**
 * The other answers about the address itself (WebClients `packages/shared/lib/errors.ts`, `EMAIL_ERRORS`), with which Proton's web
 * sends nothing to it: 33101 KEY_GET_INPUT_INVALID, 33102 KEY_GET_ADDRESS_MISSING (a domain that gets its mail at Proton has no
 * such address: a mistyped or deleted Proton address, never an outside one; drive-sdk coreTypes.ts) and 33104 KEY_GET_INVALID_KT.
 * Through 2.3.1 they counted as "outside Proton". Never a reason to ask the older route instead: they say what Proton holds
 * for the address, not that the route failed, and the older route would answer a key transparency refusal with keys that bypass it.
 */
internal val ADDRESS_ERROR_CODES: Set<Int> = setOf(33101, 33102, 33104)

private val PROTON_CODE = Regex("\"Code\"\\s*:\\s*(\\d+)")

/** The numeric Proton `Code` in a response body, or null when the body carries none. */
internal fun protonErrorCode(body: String?): Int? =
    body?.let { PROTON_CODE.find(it)?.groupValues?.get(1)?.toIntOrNull() }

/** A failed key lookup in words, for the log: its HTTP status, and Proton's code where the answer has one. */
internal fun keyLookupFailure(httpCode: Int, errorBody: String?): String =
    protonErrorCode(errorBody)?.let { "HTTP $httpCode, Proton code $it" } ?: "HTTP $httpCode"
