package me.proton.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Without the permission for contacts or calendar nothing syncs, and the app says so (2.2.12, B-130). */
class SyncPermissionsTest {
    private val both = setOf(SyncPermissions.CONTACTS, SyncPermissions.CALENDAR)

    private fun source(path: String) = File("src/main/java/me/proton/sync/$path").readText().replace(Regex("\\s+"), " ")

    @Test
    fun `what is switched on and not allowed is named`() {
        assertEquals(listOf("contacts", "calendar"), SyncPermissions.missing(both) { false })
        assertEquals(listOf("calendar"), SyncPermissions.missing(both) { it == SyncPermissions.CONTACTS })
        assertEquals("one switched off needs none", emptyList<String>(), SyncPermissions.missing(setOf("contacts")) { it == SyncPermissions.CONTACTS })
        assertEquals(emptyList<String>(), SyncPermissions.missing(both) { true })
    }

    @Test
    fun `Android's settings open only where Android asks no more`() {
        assertTrue(SyncPermissions.onlyInSettings(elapsedMs = 60, explained = false, explains = false))
        assertTrue("Android's own app for the question had to start first", SyncPermissions.onlyInSettings(elapsedMs = 1_500, explained = false, explains = false))
        assertFalse("just refused by the user, for the second time", SyncPermissions.onlyInSettings(elapsedMs = 700, explained = true, explains = false))
        assertFalse("refused once: Android asks again", SyncPermissions.onlyInSettings(elapsedMs = 60, explained = false, explains = true))
        assertFalse("broken off after a while", SyncPermissions.onlyInSettings(elapsedMs = 5_000, explained = false, explains = false))
    }

    @Test
    fun `a type allowed in Android's settings gets its sync, whatever was drawn meanwhile`() {
        val waiting = SyncPermissions.Waiting()
        waiting.saw(listOf("contacts", "calendar"))
        // Given in Android's settings: the status card is drawn again behind them, before the user comes back (found on the Note 10+).
        waiting.saw(listOf("contacts"))
        assertEquals(listOf("calendar"), waiting.takeAllowed(missingNow = listOf("contacts")))
        assertEquals("once", emptyList<String>(), waiting.takeAllowed(missingNow = listOf("contacts")))
        waiting.saw(emptyList())
        assertEquals(listOf("contacts"), waiting.takeAllowed(missingNow = emptyList()))
        assertEquals("nothing was ever missing", emptyList<String>(), SyncPermissions.Waiting().takeAllowed(emptyList()))
    }

    @Test
    fun `a sync that could not start leaves its reason`() {
        assertTrue(SyncPermissions.recordsFailure(switchedOn = true, syncAllowed = true))
        assertFalse(SyncPermissions.recordsFailure(switchedOn = false, syncAllowed = true))
        assertFalse("the subscription's card says why", SyncPermissions.recordsFailure(switchedOn = true, syncAllowed = false))
        for (retries in listOf(true, false)) assertEquals(R.string.error_no_permission, SyncNotificationHelper.friendlyMessageRes(SyncPermissions.REASON, retries))
        // Not read as a session that expired, which would ask to sign in again and pause the account.
        assertFalse(SyncUtils.isAuthFailure(SecurityException(SyncPermissions.REASON)))
        for (adapter in listOf("contacts/ContactsSyncAdapter.kt", "calendar/CalendarSyncAdapter.kt")) {
            val end = source(adapter).substringAfter("override fun onSecurityException(", "").substringBefore(" override fun ")
            assertTrue(adapter, end.contains("SyncPermissions.endsRun("))
        }
    }

    @Test
    fun `the settings name it before they wait for a first sync, and no button claims a sync that cannot run`() {
        val screen = source("settings/SyncSettingsActivity.kt")
        val hero = screen.substringAfter("private fun updateHeroStatus(").substringBefore("private fun showHeroWarning(")
        val said = hero.indexOf("showHeroNoAccess(")
        assertTrue("after the subscription, before the first sync and the failures",
            said > hero.indexOf("sfp_hero_sync_off") && said < hero.indexOf("if (awaitingFirstSync)") && said > 0)
        val request = screen.substringAfter("private fun requestSyncIfEnabled(").substringBefore(" /**")
        assertTrue(request, request.indexOf("SyncPermissions.allowed(this,") in 0 until request.indexOf("ContentResolver.requestSync("))
        // The four buttons: each says what was left out for want of permission.
        assertEquals(4, screen.split("saysNotAllowed(").size - 2)
        assertTrue(screen.contains("override fun onRequestPermissionsResult("))
        // The account's rows on the overview say it instead of an old date, and a switch draws the status card again (review
        // of B-130).
        assertTrue(screen.contains("!SyncPermissions.allowed(this, type) -> getString(R.string.sfp_hero_no_permission)"))
        for (type in listOf("false", "true")) assertTrue(screen.contains("calendar = $type) cardRefreshSyncDates() updateHeroStatus(accountCardHandles.map { it.parentAccount }) }"))
        // Without the permission nothing can be taken off the phone, and the records of it must not go alone.
        val remove = screen.substringAfter("private fun offerToRemoveSyncedData(").substringBefore("AppDialogBuilder(this)")
        assertTrue(remove, remove.contains("if (!SyncPermissions.allowed(this,") && remove.contains(") return"))
    }
}
