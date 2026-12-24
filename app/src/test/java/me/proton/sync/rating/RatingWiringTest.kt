package me.proton.sync.rating

import me.proton.sync.SyncPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Who asks Google Play for its rating card, where, and by which of Google's rules (2.2.15, B-112). */
class RatingWiringTest {

    private fun source(path: String) = File("src/$path").readText()
    private fun kotlin(vararg sets: String) = sets.flatMap { set -> File("src/$set/java").walkTopDown().filter { it.extension == "kt" }.toList() }

    @Test
    fun `both versions fill the contract, and only the start registers it`() {
        for (flavour in listOf("play", "direct")) assertTrue(flavour, source("$flavour/java/me/proton/sync/rating/RatingRequest.kt").contains("\nobject RatingRequest : RatingRequester {"))
        assertTrue(source("main/java/me/proton/sync/ProtonSyncApp.kt").contains("\n        me.proton.sync.rating.RatingRequest.register(this)\n"))
        val direct = source("direct/java/me/proton/sync/rating/RatingRequest.kt")
        assertTrue(direct.contains("override fun register(app: Application) = Unit"))
        assertEquals(1, Regex("SyncLog\\.").findAll(direct).count())
        assertEquals(emptyList<String>(), kotlin("main", "direct", "debug").filter { "com.google.android.play" in it.readText() }.map { it.name })
    }

    /** Google: no button and no question of the app's own may lead to the card. */
    @Test
    fun `nothing but the settings screen's own opening asks, and no text of the app speaks of a rating`() {
        val callers = kotlin("main", "play", "debug").filter { "RatingRequest." in it.readText() }.map { it.name }.toSet()
        assertEquals(setOf("ProtonSyncApp.kt", "SyncSettingsActivity.kt"), callers)
        val settings = source("main/java/me/proton/sync/settings/SyncSettingsActivity.kt")
        assertEquals("the debug command alone", 1, Regex("RatingRequest\\.").findAll(settings).count())
        assertTrue(settings.contains("me.proton.sync.rating.RatingRequest.debugCommand(this, intent)"))
        val play = source("play/java/me/proton/sync/rating/RatingRequest.kt").replace(Regex("\\s+"), " ")
        assertTrue(play, play.contains("if (activity !is SyncSettingsActivity) return"))
        assertTrue(play, play.contains("inFront && activity.hasWindowFocus() && !activity.isFinishing && !syncing && !waiting"))
        assertTrue(play, play.contains("if (BuildConfig.DEBUG) RatingDebug.takeArmed(app) else null"))
        assertFalse(File("src/main/res/values/strings.xml").readText().contains(Regex("rate (this|the) app|five stars|5 stars", RegexOption.IGNORE_CASE)))
    }

    /** The review of 2.2.15: the card came over waiting questions (they are ongoing notifications), after a notice was tapped, and before a sign-in. */
    @Test
    fun `everything of the app that waits for the user keeps the card away`() {
        val play = source("play/java/me/proton/sync/rating/RatingRequest.kt").replace(Regex("\\s+"), " ")
        assertTrue(play, play.contains("setOf(SyncNotificationHelper.CHANNEL_ID_PROGRESS, SyncNotificationHelper.CHANNEL_ID_BACKUP)"))
        assertTrue(play, play.contains(".any { it.notification.channelId !in QUIET_CHANNELS }"))
        for (part in listOf(
            "RemoteDeletionGuard.TYPE_CONTACTS,", "RemoteDeletionGuard.TYPE_CALENDAR,", "RemoteDeletionGuard.TYPE_CONTACTS_FILTER)", "BulkDeletionGuard.pendingCount(",
            "EventConflictGuard.heldIds(", "NewEventHoldStore.counts(", "stopped = !SubscriptionGate.isSyncAllowed(prefs)", "SyncPreferences.reLoginReasonKey(it.name)",
            "ContentResolver.getSyncAutomatically(owner, authority)", "if (!force && activity.intent?.action != Intent.ACTION_MAIN) return@launch"
        )) assertTrue(part, play.contains(part))
        val login = source("main/java/me/proton/sync/account/LoginActivity.kt")
        assertEquals("only the way from the app's icon says so", 1, Regex("setAction\\(Intent\\.ACTION_MAIN\\)").findAll(login).count())
        assertTrue(login.substringAfter("private fun openSettings()").substringBefore("private fun requestSyncPermissions").contains(".setAction(Intent.ACTION_MAIN)"))
        assertFalse(source("main/java/me/proton/sync/SyncNotificationHelper.kt").contains("ACTION_MAIN"))
    }

    @Test
    fun `what is kept is of this phone only`() {
        assertEquals("rating_requests", SyncPreferences.KEY_RATING_REQUESTS)
        assertEquals("rating_last_request_ms", SyncPreferences.KEY_RATING_LAST_REQUEST)
        assertEquals("rating_last_try_ms", SyncPreferences.KEY_RATING_LAST_TRY)
        assertFalse(source("main/java/me/proton/sync/backup/BackupModels.kt").contains("KEY_RATING"))
    }
}
