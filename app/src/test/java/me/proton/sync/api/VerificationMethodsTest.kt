package me.proton.sync.api

import me.proton.sync.api.VerificationMethods.Decision
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which human verification the sign-in screen can answer (B-024, 2.2.5): Proton's verification page completes captcha,
 * email, sms, ownership-email and ownership-sms; payment, invite, coupon and session-notification it does not.
 */
class VerificationMethodsTest {

    private val webUrl = "https://verify.proton.me/?methods=captcha,email&token=challenge-1"

    private fun decide(vararg methods: String, url: String = webUrl, token: String = "challenge-1") =
        VerificationMethods.decide(VerificationMethods.normalize(methods.toList()), url, token)

    @Test
    fun everyMethodThePageCompletesOpensThePage() {
        for (methods in listOf(
            arrayOf("captcha"), arrayOf("email", "sms"), arrayOf("ownership-sms"), arrayOf("ownership-email"),
            // Offered with an approval on another device: the page shows the others.
            arrayOf("session-notification", "captcha"),
            // An unknown method next to one the page completes.
            arrayOf("something-new", "sms"),
        )) {
            assertTrue(methods.joinToString(), decide(*methods) is Decision.OpenPage)
        }
    }

    @Test
    fun anApprovalOnAnotherDeviceAloneStops() {
        assertSame(Decision.SessionApprovalOnly, decide("session-notification"))
        assertSame(Decision.SessionApprovalOnly, decide("session-notification", "invite"))
    }

    @Test
    fun methodsThePageCannotCompleteStop() {
        for (methods in listOf(arrayOf("invite"), arrayOf("coupon"), arrayOf("something-new"))) {
            assertSame(methods.joinToString(), Decision.Unsupported, decide(*methods))
        }
        // payment anywhere replaces the whole page with "Account restricted".
        assertSame(Decision.Unsupported, decide("payment", "captcha"))
        assertSame(Decision.Unsupported, decide("captcha", "session-notification", "payment"))
    }

    @Test
    fun noMethodsIsACaptchaAsBefore() {
        assertEquals(listOf("captcha"), VerificationMethods.normalize(null))
        assertEquals(listOf("captcha"), VerificationMethods.normalize(emptyList()))
        assertEquals(listOf("captcha"), VerificationMethods.normalize(listOf(" ", "")))
        assertEquals(listOf("captcha", "sms"), VerificationMethods.normalize(listOf(" CAPTCHA ", "sms", "Sms")))
        assertTrue(decide() is Decision.OpenPage)
    }

    @Test
    fun noPageToOpenStops() {
        assertSame(Decision.Unsupported, decide("captcha", url = "", token = ""))
        // No WebUrl but a challenge token: the page on verify.proton.me, as Proton's Android Mail builds it.
        val built = decide("email", "sms", url = "", token = "challenge-2") as Decision.OpenPage
        val url = built.url.toHttpUrl()
        assertEquals("verify.proton.me", url.host)
        assertTrue(url.isHttps)
        assertEquals("challenge-2", url.queryParameter("token"))
        assertEquals("email,sms", url.queryParameter("methods"))
        assertEquals("true", url.queryParameter("embed"))
    }

    @Test
    fun thePageIsOpenedEmbeddedWithProtonsOwnParametersKept() {
        val opened = (decide("captcha", "email") as Decision.OpenPage).url
        assertEquals("https://verify.proton.me/?methods=captcha,email&token=challenge-1&embed=true", opened)
        // An embed Proton sent is replaced, never doubled (any value turns embedding on, even "false").
        val replaced = VerificationMethods.pageUrl("https://verify.proton.me/?token=t&embed=false&methods=sms", "t", listOf("sms"))!!
        assertEquals(listOf("true"), replaced.toHttpUrl().queryParameterValues("embed"))
        assertEquals("t", replaced.toHttpUrl().queryParameter("token"))
        assertNull(VerificationMethods.pageUrl("", "", listOf("captcha")))
    }

    @Test
    fun thePageFollowsTheAppsLanguageAndTheme() {
        val page = "https://verify.proton.me/?methods=sms&token=t&embed=true"
        val dark = VerificationMethods.withPageLook(page, "de-DE", dark = true).toHttpUrl()
        assertEquals("de-DE", dark.queryParameter("locale"))
        assertEquals(VerificationMethods.THEME_DARK, dark.queryParameter("theme"))
        assertEquals("t", dark.queryParameter("token"))
        assertEquals("true", dark.queryParameter("embed"))
        val light = VerificationMethods.withPageLook(page, null, dark = false).toHttpUrl()
        assertNull(light.queryParameter("locale"))
        assertEquals(VerificationMethods.THEME_LIGHT, light.queryParameter("theme"))
        assertEquals("not a url", VerificationMethods.withPageLook("not a url", "de", dark = true))
    }

    @Test
    fun theMessageNamesOnlyWhatStoppedThePage() {
        // payment replaces the whole page: only it is named, never a method the app shows.
        assertEquals(listOf("payment"), VerificationMethods.blocking(listOf("captcha", "payment"), webUrl, "t"))
        assertEquals(listOf("invite", "coupon"), VerificationMethods.blocking(listOf("invite", "coupon"), webUrl, "t"))
        // No page at all: nothing in brackets (the list would only be the captcha a missing list defaults to).
        assertEquals(emptyList<String>(), VerificationMethods.blocking(listOf("captcha"), "", ""))
    }

    @Test
    fun thePageGetsTheLanguageAndRegionOnly() {
        // The page matches the whole value, then the language alone: a script or a regional preference would miss.
        assertEquals("zh-TW", VerificationMethods.pageLanguageTag(java.util.Locale.forLanguageTag("zh-Hant-TW")))
        assertEquals("pt-BR", VerificationMethods.pageLanguageTag(java.util.Locale.forLanguageTag("pt-BR-u-mu-celsius")))
        assertEquals("de-DE", VerificationMethods.pageLanguageTag(java.util.Locale.GERMANY))
        assertEquals("ga", VerificationMethods.pageLanguageTag(java.util.Locale.forLanguageTag("ga")))
        assertNull(VerificationMethods.pageLanguageTag(null))
    }

    @Test
    fun onlyThePagesMethodsAreSentAsATokenType() {
        for (type in VerificationMethods.PAGE_COMPLETES) assertEquals(type, VerificationMethods.acceptedTokenType(type))
        for (type in listOf("session-notification", "invite", "payment", "coupon", "", "CAPTCHA", null)) {
            assertNull("$type", VerificationMethods.acceptedTokenType(type))
        }
    }

    @Test
    fun theInterfaceActsOnlyOnThePageTheScreenOpened() {
        assertTrue(VerificationMethods.isVerifyPage("https://verify.proton.me/?token=t", "verify.proton.me"))
        assertTrue(VerificationMethods.isVerifyPage("https://VERIFY.proton.me/x", "verify.proton.me"))
        assertFalse(VerificationMethods.isVerifyPage("https://proton.me/support", "verify.proton.me"))
        assertFalse(VerificationMethods.isVerifyPage("http://verify.proton.me/", "verify.proton.me"))
        assertFalse(VerificationMethods.isVerifyPage(null, "verify.proton.me"))
        assertFalse(VerificationMethods.isVerifyPage("https://verify.proton.me/", null))
    }

    @Test
    fun methodsAreShownAsPlainNamesOnly() {
        assertEquals("invite", VerificationMethods.printable(listOf("invite")))
        assertEquals("payment, captcha", VerificationMethods.printable(listOf("payment", "captcha")))
        assertEquals("other", VerificationMethods.printable(listOf("<script>", "a".repeat(40))))
    }

    @Test
    fun theLoggedUrlHidesTheChallengeToken() {
        val logged = VerificationMethods.withTokenHidden("https://verify.proton.me/?methods=sms&token=SECRET-CHALLENGE&embed=true")
        assertFalse(logged, logged.contains("SECRET-CHALLENGE"))
        assertTrue(logged, logged.contains("embed=true") && logged.contains("methods=sms"))
        assertEquals("(not a URL)", VerificationMethods.withTokenHidden("::"))
    }
}
