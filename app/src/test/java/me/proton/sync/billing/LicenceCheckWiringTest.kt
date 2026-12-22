package me.proton.sync.billing

import me.proton.sync.SyncPreferences
import me.proton.sync.backup.BackupSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Where the direct version checks its licence (B-010, 2.2.10): a settings opening once, at once; the app's start at most
 * about once an hour; an entered or restored id, the re-check after Paddle's payment page and the debug fixtures at once.
 * Pinned in the source, as the subscription managers need Android to run.
 */
class LicenceCheckWiringTest {

    private fun source(path: String) = File("src/$path").readText().replace("\r\n", "\n")

    private val direct get() = source("direct/java/me/proton/sync/billing/SubscriptionManager.kt")

    /** The body of the function [name] in [text], up to the next member at the same indent. */
    private fun body(text: String, name: String): String {
        val start = text.indexOf("fun $name(")
        assertTrue("fun $name not found", start >= 0)
        val next = Regex("\n    (private |internal |override |@)*(suspend )?(fun|val|var|class|object|companion) ").find(text, start + 10)
        return text.substring(start, next?.range?.first ?: text.length)
    }

    @Test
    fun theAppsStartChecksOnlyWhenTheLastCheckIsAnHourOld() {
        assertTrue(body(direct, "connect").contains("scope.launch { refreshIfDue() }"))
        assertTrue(body(direct, "refreshIfDue").contains("refreshLock.withLock { checkIfDue() }"))
        val due = body(direct, "checkIfDue")
        assertTrue(due.contains("val last = prefs.getLong(SyncPreferences.KEY_LICENSE_LAST_CHECK, 0L)"))
        assertTrue(due.contains("val due = checkDue(last, now, LicenceCheckThrottle.INTERVAL_MS)"))
        assertTrue(due.indexOf("if (due) {") in 0 until due.indexOf("checkStoredId(why = \"background\")"))
        // The one rule, for the stored id and state (shared with the settings opening's check).
        val rule = body(direct, "checkDue")
        assertTrue(rule.contains("LicenceCheckThrottle.isDue("))
        assertTrue(rule.contains("idStored = !currentSubId().isNullOrBlank(),"))
        assertTrue(rule.contains("stateKnown = _state.value != SubscriptionState.Unknown,"))
        assertTrue(rule.contains("intervalMs = intervalMs,"))
        // The scheduling observer still sees the cached state first and arms or disarms from it.
        val app = source("main/java/me/proton/sync/ProtonSyncApp.kt")
        assertTrue(app.indexOf("\n        observeSubscriptionForScheduling()") in 0 until app.indexOf("\n        subscriptionManager.connect()"))
    }

    @Test
    fun everyCheckOfTheStoredIdIsRecordedWhateverItsAnswer() {
        val check = body(direct, "checkStoredId")
        val call = check.indexOf("val verdict = callValidate(subId, licenseConfirmed())")
        val recorded = check.indexOf("prefs.edit().putLong(SyncPreferences.KEY_LICENSE_LAST_CHECK, System.currentTimeMillis()).apply()")
        assertTrue(call in 0 until recorded)
        assertTrue("before the answer is applied", recorded < check.indexOf("applyVerdict(verdict, checkedId = subId)"))
        // An entered id that is stored was checked just now; a removed one leaves nothing to wait for.
        assertTrue(body(direct, "commitActivation").contains(".putLong(SyncPreferences.KEY_LICENSE_LAST_CHECK, System.currentTimeMillis())"))
        assertTrue(body(direct, "removeLicense").contains(".remove(SyncPreferences.KEY_LICENSE_LAST_CHECK)"))
    }

    @Test
    fun aSettingsOpeningChecksOnceAndAtOnce() {
        val settings = body(direct, "refreshForSettings")
        assertTrue(settings.contains("refreshLock.withLock {"))
        assertTrue(settings.contains("if (checkDue(last, now, LicenceCheckThrottle.SETTINGS_FRESH_MS)) {\n                checkStoredId(why = \"settings\")"))
        assertTrue(body(direct, "refreshState").contains("refreshLock.withLock { checkStoredId(why = \"requested\") }"))
        val resume = body(source("main/java/me/proton/sync/settings/SyncSettingsActivity.kt"), "onResume")
        assertEquals(1, Regex(Regex.escape("subscriptionManager.refreshForSettings()")).findAll(resume).count())
        assertFalse("connect() was the second check", resume.contains("subscriptionManager.connect()"))
        // The re-check after Paddle's payment page still asks at once.
        assertTrue(resume.contains("withContext(Dispatchers.IO) { subscriptionManager.refreshState() }"))
        // The play version connects Billing and reads the purchases there, as onResume did.
        val play = body(source("play/java/me/proton/sync/billing/SubscriptionManager.kt"), "refreshForSettings")
        assertTrue(play.indexOf("withContext(Dispatchers.Main) { connect() }") in 0 until play.indexOf("refreshState()"))
    }

    @Test
    fun aSettingsOpeningRightAfterTheStartsCheckTakesItsAnswer() {
        // A cold start by the user's opening of the app: the background check, when due, holds the lock while the screen's
        // waits, and the screen's asked the proxy again a second later (2.2.10, found in B-010's review).
        val settings = body(direct, "refreshForSettings")
        val read = settings.indexOf("val last = prefs.getLong(SyncPreferences.KEY_LICENSE_LAST_CHECK, 0L)")
        assertTrue("read under the lock, after the start's check landed", read > settings.indexOf("refreshLock.withLock {"))
        assertTrue(settings.indexOf("SyncLog.i(TAG, \"Licence check skipped (settings): ") > settings.indexOf("} else {"))
        assertEquals(10_000L, LicenceCheckThrottle.SETTINGS_FRESH_MS)
        // The comments that said Settings starts two checks are gone.
        assertFalse(direct.contains("Settings' onResume starts two while"))
        assertFalse(direct.contains("settings' onResume starts two refreshes at once"))
    }

    @Test
    fun entriesRestoresAndFixturesStillCheckAtOnce() {
        assertTrue(body(direct, "applyLicense").contains("scope.launch { refreshState() }"))
        assertTrue(body(direct, "activate").contains("refreshLock.withLock { activateLocked(entry, debugOffline) }"))
        val fixture = body(direct, "debugApplyFixture")
        assertTrue(fixture.contains("scope.launch { refreshState() }"))
        assertFalse(fixture.contains("refreshIfDue"))
    }

    @Test
    fun theLastCheckIsADeviceKeyNeverInABackup() {
        assertEquals("license_last_check_ms", SyncPreferences.KEY_LICENSE_LAST_CHECK)
        assertTrue(SyncPreferences.KEY_LICENSE_LAST_CHECK in SyncPreferences.DEVICE_WIDE_KEYS)
        assertFalse(BackupSettings.isExportable(SyncPreferences.KEY_LICENSE_LAST_CHECK))
    }
}
