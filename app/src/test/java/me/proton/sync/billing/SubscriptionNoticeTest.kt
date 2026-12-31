package me.proton.sync.billing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The app says before the sign-in, and in the setup guide, that it requires a subscription (B-149). */
class SubscriptionNoticeTest {

    private fun source(path: String) = File("src/main/$path").readText().replace("\r\n", "\n")

    @Test
    fun `it is for somebody without a subscription, not for one that ended, is paused, on hold or unpaid`() {
        for (none in listOf(SubscriptionState.Unknown, SubscriptionState.NoSubscription)) assertTrue("$none", SubscriptionNotice.isFor(none))
        for (one in listOf(
            SubscriptionState.Expired("p"), SubscriptionState.Expired("p", paused = true), SubscriptionState.Expired("p", paymentFailed = true),
            SubscriptionState.Expired("p", suspended = true), SubscriptionState.Grace(1L, "p"),
        )) assertFalse("$one", SubscriptionNotice.isFor(one))
    }

    @Test
    fun `the sign-in screen and the guide show it to them`() {
        for ((layout, screen) in listOf("activity_login" to "account/LoginActivity", "activity_setup_guide" to "settings/SetupGuideActivity")) {
            assertEquals(layout, 1, Regex("@string/subscription_needed\"").findAll(source("res/layout/$layout.xml")).count())
            assertTrue(screen, source("java/me/proton/sync/$screen.kt").contains("SubscriptionNotice.isFor(subscriptionManager.currentState())"))
        }
    }

    /** The owner: prices vary by country, so none is written into the app. */
    @Test
    fun `no text of the app holds an amount`() {
        val amount = Regex("""[€£¥]\s?\d|\d\s?[€£¥]|\$\d+[.,]\d\d""")
        val files = File("src/main/res").walk().filter { it.name == "strings.xml" }.toList()
        assertTrue(files.size >= 25)
        for (file in files) assertNull(file.path, amount.find(file.readText())?.value)
    }
}
