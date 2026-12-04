package me.proton.sync.settings

import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The subscription card's hidden Remove licence key (owner, 2026-12-03): ten taps on the card's icon or title show
 * it, and it stays until the app is left. The taps here; the app-left reset and the card's wiring as source checks.
 */
class HiddenLicenceButtonTest {

    @Before
    fun start() = HiddenLicenceButton.reset()

    @After
    fun end() = HiddenLicenceButton.reset()

    /** [n] taps [gapMs] apart from [startMs]; the results in order. */
    private fun taps(n: Int, gapMs: Long, startMs: Long = 1_000L): List<Boolean> =
        (0 until n).map { HiddenLicenceButton.tap(startMs + it * gapMs) }

    @Test
    fun `the tenth tap in a row shows it, and only the tenth`() {
        val results = taps(10, gapMs = 300)
        assertEquals(List(9) { false } + true, results)
        assertTrue(HiddenLicenceButton.shown)
    }

    @Test
    fun `nine taps show nothing`() {
        taps(9, gapMs = 300)
        assertFalse(HiddenLicenceButton.shown)
    }

    @Test
    fun `a pause longer than the gap starts the count over`() {
        taps(9, gapMs = 300)
        // The tenth comes 3.001 s after the ninth: it is the first of a new row.
        assertFalse(HiddenLicenceButton.tap(1_000L + 8 * 300 + HiddenLicenceButton.MAX_GAP_MS + 1))
        assertFalse(HiddenLicenceButton.shown)
        // Nine more, quickly: ten in the new row.
        val start = 1_000L + 8 * 300 + HiddenLicenceButton.MAX_GAP_MS + 1
        assertEquals(List(8) { false } + true, (1..9).map { HiddenLicenceButton.tap(start + it * 100L) })
        assertTrue(HiddenLicenceButton.shown)
    }

    @Test
    fun `a pause of exactly the gap still counts`() {
        assertEquals(List(9) { false } + true, taps(10, gapMs = HiddenLicenceButton.MAX_GAP_MS))
    }

    @Test
    fun `taps while it is shown change nothing, and leaving the app hides it until ten taps again`() {
        taps(10, gapMs = 100)
        assertFalse(HiddenLicenceButton.tap(5_000L))
        assertTrue(HiddenLicenceButton.shown)
        HiddenLicenceButton.reset()
        assertFalse(HiddenLicenceButton.shown)
        assertEquals(List(9) { false } + true, taps(10, gapMs = 100, startMs = 20_000L))
    }

    @Test
    fun `a clock that goes back starts the count over instead of counting`() {
        taps(5, gapMs = 100, startMs = 10_000L)
        assertFalse(HiddenLicenceButton.tap(1_000L))
        assertEquals(List(8) { false } + true, (1..9).map { HiddenLicenceButton.tap(1_000L + it * 100L) })
    }

    /** A source file of the module, line ends as LF whatever the checkout has. */
    private fun source(path: String) = File(path).readText().replace("\r\n", "\n")

    @Test
    fun `the app registers the callbacks that hide it when the app is left`() {
        assertTrue(source("src/main/java/me/proton/sync/ProtonSyncApp.kt")
            .contains("registerActivityLifecycleCallbacks(me.proton.sync.settings.HiddenLicenceButton.lifecycleCallbacks)"))
    }

    @Test
    fun `the card shows the button only once revealed, and only with a label the flavour gives`() {
        val activity = source("src/main/java/me/proton/sync/settings/SyncSettingsActivity.kt")
        assertTrue(activity.contains("if (HiddenLicenceButton.shown) BillingUi.removeLicenceKeyLabel(this, subscriptionManager) else null"))
        assertTrue(activity.contains("card.btnSubscriptionRemoveLicenceKey.visibility = View.GONE"))
        assertTrue(activity.contains("binding.subscriptionCard.iconSubscription.setOnClickListener(revealTap)"))
        assertTrue(activity.contains("binding.subscriptionCard.textSubscriptionTitle.setOnClickListener(revealTap)"))
        // The card redraws when the dialog closes, also where the removal changes no state.
        assertTrue(activity.contains("card.btnSubscriptionRemoveLicenceKey.setOnClickListener { showRemoveLicenceKeyDialog() }"))
        assertTrue(activity.contains("?.also { it.setOnDismissListener { updateSubscriptionBanner() } }"))
        // The play version never shows it: no stored id to take off a phone.
        assertTrue(source("src/play/java/me/proton/sync/billing/BillingUi.kt")
            .contains("fun removeLicenceKeyLabel(context: Context, sm: SubscriptionManager): String? = null"))
        // The direct version only with a stored id, and the id goes only through the confirmation.
        val direct = source("src/direct/java/me/proton/sync/billing/BillingUi.kt")
        assertTrue(direct.contains("if (sm.currentSubId().isNullOrBlank()) null else context.getString(R.string.spp_btn_remove_licence_key)"))
        assertTrue(direct.contains(".setPositiveButton(R.string.spp_remove_licence_key_confirm) { _, _ ->\n                sm.removeLicense()"))
    }

    @Test
    fun `a removal leaves the phone without a subscription, not with an expired one`() {
        val manager = source("src/direct/java/me/proton/sync/billing/SubscriptionManager.kt")
        val body = manager.substringAfter("fun removeLicense() {").substringBefore("\n    }")
        assertTrue(body, body.contains("remove(SyncPreferences.KEY_PADDLE_SUB_ID)"))
        assertTrue(body, body.contains("remove(SyncPreferences.KEY_LICENSE_CONFIRMED)"))
        assertTrue(body, body.contains("transition(SubscriptionState.NoSubscription)"))
        assertFalse("the old clearLicense (which ended on Expired) is gone", manager.contains("fun clearLicense("))
    }

    /**
     * Owner, 2026-12-03: the button says "Remove licence key", never "ID", which reads as removing the account. In every
     * language the button and the dialog's title name the licence key, and the dialog says the accounts stay; only its
     * message ties the key to the subscription ID that Enter subscription ID takes.
     */
    @Test
    fun `the button and its title speak of the licence key, not of an ID`() {
        val dirs = File("src/direct/res").listFiles()!!
            .filter { it.name == "values" || Regex("values-[a-z]{2}").matches(it.name) }
            .map { File(it, "strings.xml") }
            .filter { it.isFile }
        assertEquals(25, dirs.size)
        for (xml in dirs) {
            val text = xml.readText()
            fun value(key: String) = Regex("<string name=\"$key\">(.*?)</string>").find(text)?.groupValues?.get(1)
                ?: throw AssertionError("${xml.parentFile!!.name}: $key is missing")
            for (key in listOf("spp_btn_remove_licence_key", "spp_remove_licence_key_title", "spp_remove_licence_key_done")) {
                val label = value(key)
                assertFalse("${xml.parentFile!!.name}: $key says ID: $label", Regex("\\bID\\b").containsMatchIn(label))
            }
        }
        val english = File("src/direct/res/values/strings.xml").readText()
        assertTrue(english.contains("<string name=\"spp_btn_remove_licence_key\">Remove licence key</string>"))
        assertTrue(english.contains("Your Proton accounts and their data stay on this phone."))
    }
}
