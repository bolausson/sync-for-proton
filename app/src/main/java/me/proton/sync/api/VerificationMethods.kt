package me.proton.sync.api

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale

/**
 * Proton's human verification methods (Details.HumanVerificationMethods of a Code 9001 answer) and what the sign-in
 * screen does with them (B-024, 2.2.5).
 *
 * Proton's verification page (verify.proton.me, WebClients applications/verify) completes five methods inside the
 * app's verification screen and reports each answer with its method as the token's type: captcha, email, sms,
 * ownership-email and ownership-sms. It completes none of the others:
 *  - payment anywhere in the list replaces the whole page with an "Account restricted" notice;
 *  - invite is a link to Proton's support, and coupon is never shown (both belong to sign-up);
 *  - session-notification (approve the sign-in on another device signed in to Proton; WebClients 348a395027,
 *    2026-11-30) is shown only on Proton's own sign-in pages, which wait for the approval by polling with the
 *    session they signed in on before the password step. The app has no such session.
 *
 * Pure Kotlin (OkHttp's HttpUrl only), tested on the JVM.
 */
internal object VerificationMethods {

    const val CAPTCHA = "captcha"
    const val EMAIL = "email"
    const val SMS = "sms"
    const val OWNERSHIP_EMAIL = "ownership-email"
    const val OWNERSHIP_SMS = "ownership-sms"
    const val SESSION_NOTIFICATION = "session-notification"
    const val PAYMENT = "payment"

    /** The methods the page completes and reports with a token: each is also that token's type. */
    val PAGE_COMPLETES = setOf(CAPTCHA, EMAIL, SMS, OWNERSHIP_EMAIL, OWNERSHIP_SMS)

    /** The page's host, for a 9001 without a WebUrl (Proton's Android Mail always builds its own URL on it). */
    const val VERIFY_HOST = "verify.proton.me"

    /** The page's theme parameter (WebClients ThemeTypes): Carbon, dark. */
    const val THEME_DARK = "1"

    /** The page's theme parameter (WebClients ThemeTypes): Snow, light. */
    const val THEME_LIGHT = "2"

    private val PRINTABLE_NAME = Regex("[a-z-]{1,32}")

    /** What the sign-in screen does with a 9001. */
    sealed class Decision {
        /** Opens the page at [url]: it offers at least one method it completes. */
        class OpenPage(val url: String) : Decision()

        /** Only an approval on another device was offered: the app cannot wait for it. */
        object SessionApprovalOnly : Decision()

        /** Nothing the page completes was offered (or there is no page to open). */
        object Unsupported : Decision()
    }

    /** [methods] trimmed, lower-case, without empty or repeated entries; none at all is a CAPTCHA, as up to 2.2.4. */
    fun normalize(methods: List<String>?): List<String> =
        methods.orEmpty().map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }.distinct()
            .ifEmpty { listOf(CAPTCHA) }

    /** The decision for a 9001 that offers [methods] (normalized) on the page [webUrl] with the challenge [token]. */
    fun decide(methods: List<String>, webUrl: String, token: String): Decision {
        val url = pageUrl(webUrl, token, methods) ?: return Decision.Unsupported
        return when {
            PAYMENT in methods -> Decision.Unsupported
            methods.any { it in PAGE_COMPLETES } -> Decision.OpenPage(url)
            SESSION_NOTIFICATION in methods -> Decision.SessionApprovalOnly
            else -> Decision.Unsupported
        }
    }

    /**
     * The page to open: Proton's [webUrl] (it already carries the challenge token and the methods) with embed=true, or,
     * when Proton sent none, the page on [VERIFY_HOST] built from [token] and [methods] as Proton's Android Mail builds
     * it. Null when there is neither. embed=true tells the page that an app holds it: it then reports the answer to the
     * app (AndroidInterface.dispatch) and leaves the answer to the app. Without it, since WebClients c5d23c0eb2
     * (2026-08-11), the page takes a solved CAPTCHA as one for an app that opened it in an outside browser and redeems
     * it itself first, which its own comment says breaks a retry with that token.
     */
    fun pageUrl(webUrl: String, token: String, methods: List<String>): String? {
        val builder = webUrl.takeIf { it.isNotBlank() }?.toHttpUrlOrNull()?.newBuilder()
            ?: token.takeIf { it.isNotBlank() }?.let {
                HttpUrl.Builder().scheme("https").host(VERIFY_HOST)
                    .addQueryParameter("token", it)
                    .addQueryParameter("methods", methods.joinToString(","))
            }
            ?: return null
        return builder.setQueryParameter("embed", "true").build().toString()
    }

    /**
     * [url] with the page shown in the app's language ([languageTag]: language and region, see [pageLanguageTag]; the
     * page picks its closest translation, else the phone's) and in its dark or light theme (Proton's Android Mail passes
     * both too, the language without its region). Unchanged when it is not a URL.
     */
    fun withPageLook(url: String, languageTag: String?, dark: Boolean): String {
        val builder = url.toHttpUrlOrNull()?.newBuilder() ?: return url
        if (!languageTag.isNullOrBlank()) builder.setQueryParameter("locale", languageTag)
        builder.setQueryParameter("theme", if (dark) THEME_DARK else THEME_LIGHT)
        return builder.build().toString()
    }

    /**
     * [locale] as the page's locale parameter: language and region only (zh-TW, pt-BR, de-DE, or the language alone).
     * The page matches the whole value against its translations, then the language alone: a script (zh-Hant-TW) or a
     * regional preference (pt-BR-u-mu-celsius, Android 14 and later) would miss the exact match and fall back to the
     * language's first translation (Simplified Chinese, European Portuguese), where the phone's own language list,
     * which the page reads without the parameter, has neither.
     */
    fun pageLanguageTag(locale: Locale?): String? {
        if (locale == null || locale.language.isNullOrEmpty()) return null
        return Locale(locale.language, locale.country.orEmpty()).toLanguageTag()
    }

    /**
     * What stopped the page for a 9001 the app cannot show ([Decision.Unsupported]), for the message: payment, when
     * offered (it replaces the whole page); else the methods the page does not complete; nothing when Proton sent no
     * page at all. Never a method the app shows, so the message cannot read as "Sync for Proton cannot show a CAPTCHA".
     */
    fun blocking(methods: List<String>, webUrl: String, token: String): List<String> = when {
        pageUrl(webUrl, token, methods) == null -> emptyList()
        PAYMENT in methods -> listOf(PAYMENT)
        else -> methods.filter { it !in PAGE_COMPLETES }
    }

    /** [type] when it is one of [PAGE_COMPLETES], the only token types the app sends; else null. */
    fun acceptedTokenType(type: String?): String? = type?.takeIf { it in PAGE_COMPLETES }

    /** True when [url] is an https page on [expectedHost], the host the verification screen loaded. */
    fun isVerifyPage(url: String?, expectedHost: String?): Boolean {
        val parsed = url?.toHttpUrlOrNull() ?: return false
        return parsed.isHttps && expectedHost != null && parsed.host.equals(expectedHost, ignoreCase = true)
    }

    /** [methods] for a log line or a message: names of up to 32 letters and hyphens, anything else as "other". */
    fun printable(methods: List<String>): String =
        methods.map { if (PRINTABLE_NAME.matches(it)) it else "other" }.distinct().joinToString(", ")

    /** [url] with the value of its token parameter hidden, for a log line (the token is a credential). */
    fun withTokenHidden(url: String): String {
        val parsed = url.toHttpUrlOrNull() ?: return "(not a URL)"
        if (parsed.queryParameter("token") == null) return parsed.toString()
        return parsed.newBuilder().setQueryParameter("token", "hidden").build().toString()
    }
}
