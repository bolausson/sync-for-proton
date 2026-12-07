package me.proton.sync.account

import me.proton.sync.account.VerificationPageMessage.Message
import me.proton.sync.api.VerificationMethods
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The verification page's messages to the app (B-024, 2.2.5), as WebClients' broadcast sends them to
 * AndroidInterface.dispatch: a JSON string {"type": ..., "payload": {...}}. Made-up values only.
 */
class VerificationPageMessageTest {

    private fun success(token: String, type: String) =
        """{"type":"HUMAN_VERIFICATION_SUCCESS","payload":{"token":"$token","type":"$type"}}"""

    @Test
    fun everyMethodThePageCompletesIsAnAnswerOfItsOwnType() {
        for (type in VerificationMethods.PAGE_COMPLETES) {
            val message = VerificationPageMessage.parse(success("fixture@example.com:123456", type))
            assertTrue("$type: $message", message is Message.Success)
            message as Message.Success
            assertEquals(type, message.type)
            assertEquals("fixture@example.com:123456", message.token)
        }
    }

    @Test
    fun anAnswerTheAppCannotSendIsNotAnAnswer() {
        assertTrue(VerificationPageMessage.parse(success("t", "invite")) is Message.Unusable)
        assertTrue(VerificationPageMessage.parse(success("", "session-notification")) is Message.Unusable)
        assertTrue("no token", VerificationPageMessage.parse(success("", "captcha")) is Message.Unusable)
        assertTrue(
            "no token field",
            VerificationPageMessage.parse("""{"type":"HUMAN_VERIFICATION_SUCCESS","payload":{"type":"sms"}}""") is Message.Unusable,
        )
        // OkHttp refuses these characters in a header value with an exception when it builds the request.
        assertTrue(VerificationPageMessage.parse(success("fixture-ä@example.com:123456", "email")) is Message.Unusable)
        assertTrue(VerificationPageMessage.parse(success("a\\r\\nX-Injected: 1", "captcha")) is Message.Unusable)
        assertTrue(VerificationPageMessage.parse(success("x".repeat(VerificationPageMessage.MAX_TOKEN_CHARS + 1), "captcha")) is Message.Unusable)
        assertTrue(VerificationPageMessage.isSendable("+12025550100:123456"))
    }

    @Test
    fun aNotificationIsPlainTextOnOneLineAndShort() {
        val message = VerificationPageMessage.parse(
            """{"type":"NOTIFICATION","payload":{"type":"error","text":"  Invalid\n verification\tcode  "}}""",
        )
        assertTrue(message is Message.Notification)
        message as Message.Notification
        assertEquals("Invalid verification code", message.text)
        assertEquals("error", message.kind)
        val long = VerificationPageMessage.parse("""{"type":"NOTIFICATION","payload":{"type":"Weird Kind!","text":"${"y".repeat(400)}"}}""")
        long as Message.Notification
        assertEquals(VerificationPageMessage.MAX_NOTIFICATION_CHARS + 1, long.text.length)
        assertEquals("other", long.kind)
        assertSame(Message.Ignored, VerificationPageMessage.parse("""{"type":"NOTIFICATION","payload":{"type":"info","text":"   "}}"""))
    }

    @Test
    fun theOtherMessagesAreKnownOrIgnored() {
        assertSame(Message.Close, VerificationPageMessage.parse("""{"type":"CLOSE"}"""))
        assertSame(Message.Loaded, VerificationPageMessage.parse("""{"type":"LOADED"}"""))
        val error = VerificationPageMessage.parse("""{"type":"ERROR","payload":{"message":"x","status":503,"code":2500}}""")
        error as Message.Error
        assertEquals(503, error.status)
        assertEquals(2500, error.code)
        for (ignored in listOf(
            """{"type":"RESIZE","payload":{"height":480}}""", """{"type":"SOMETHING_NEW"}""", "not a message",
            "[1,2]", "", "{}", """{"type":7}""",
        )) {
            assertSame(ignored, Message.Ignored, VerificationPageMessage.parse(ignored))
        }
        assertSame(Message.Ignored, VerificationPageMessage.parse(null))
        assertSame(Message.Ignored, VerificationPageMessage.parse(" ".repeat(VerificationPageMessage.MAX_CHARS + 1)))
    }

    @Test
    fun noMessagePrintsItsTokenOrText() {
        val answer = VerificationPageMessage.parse(success("fixture@example.com:654321", "email"))
        assertFalse(answer.toString(), answer.toString().contains("654321") || answer.toString().contains("example.com"))
        val notice = VerificationPageMessage.parse("""{"type":"NOTIFICATION","payload":{"type":"success","text":"Code sent to fixture@example.com"}}""")
        assertFalse(notice.toString(), notice.toString().contains("example.com"))
    }

    @Test
    fun theFixturesStepsAreMessagesOfTheirKind() {
        assertTrue(VerificationPageMessage.parse(VerificationPageMessage.fixture("success:email")) is Message.Success)
        assertTrue(VerificationPageMessage.parse(VerificationPageMessage.fixture("success:ownership-sms")) is Message.Success)
        assertTrue(VerificationPageMessage.parse(VerificationPageMessage.fixture("notification")) is Message.Notification)
        assertSame(Message.Close, VerificationPageMessage.parse(VerificationPageMessage.fixture("close")))
        assertTrue(VerificationPageMessage.parse(VerificationPageMessage.fixture("error")) is Message.Error)
        assertSame(Message.Loaded, VerificationPageMessage.parse(VerificationPageMessage.fixture("loaded")))
        assertSame(Message.Ignored, VerificationPageMessage.parse(VerificationPageMessage.fixture("resize")))
        for (step in listOf("bad-type", "non-ascii", "empty-token")) {
            assertTrue(step, VerificationPageMessage.parse(VerificationPageMessage.fixture(step)) is Message.Unusable)
        }
        assertSame(Message.Ignored, VerificationPageMessage.parse(VerificationPageMessage.fixture("garbage")))
        assertEquals(null, VerificationPageMessage.fixture("no-such-step"))
    }
}
