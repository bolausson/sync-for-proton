package me.proton.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * "Manual only" has to mean no background sync, and once meant the fastest one on offer.
 *
 * The interval preferences store SECONDS, and "Manual only" (or a fallback switched "Off") is the
 * sentinel -1. The WorkManager schedulers take MINUTES and cancel on a negative value. The settings
 * screen once converted with `seconds / 60`, and integer division truncates toward zero: -1 / 60 is
 * 0, not -1. Zero is not negative, so instead of cancelling, the worker took
 * `maxOf(0, MIN_INTERVAL_MINUTES)` and scheduled a job every fifteen minutes. Picking the option that
 * promises no automatic syncing gave you the most frequent one the app offers.
 *
 * A user reported that the app kept syncing in the background with the schedule set to manual,
 * which is exactly what it did (then the event loop, removed in 2.2.0). The same conversion now
 * serves the Fallback full sync watchdog (SyncWorker), whose interval goes through it too.
 *
 * Both halves are pinned here: the conversion must preserve the sentinel, and the guard must treat
 * zero as off so a caller that divides can never arm a job.
 */
class ManualOnlyIntervalTest {

    // Both call the SHIPPED functions. An earlier version of this test re-implemented them here,
    // which meant reverting every production line left it green. A test that cannot fail is worse
    // than no test, because it is counted as cover.
    private fun toMinutes(seconds: Long): Long = SyncWorker.intervalMinutesFor(seconds)

    private fun schedules(intervalMinutes: Long): Boolean = SyncWorker.schedulesWork(intervalMinutes)

    @Test
    fun `the manual sentinel survives the conversion to minutes`() {
        assertEquals("-1 seconds must stay negative, not truncate to 0", -1L, toMinutes(-1L))
    }

    @Test
    fun `manual only schedules nothing`() {
        assertTrue("manual must not schedule", !schedules(toMinutes(-1L)))
    }

    /**
     * The specific regression: the old conversion produced 0, and a guard of `< 0` let 0 through to
     * be clamped up to the minimum interval. Zero must be off.
     */
    @Test
    fun `a truncated sentinel can never arm a job`() {
        val truncatedTheOldWay = -1L / 60L
        assertEquals(0L, truncatedTheOldWay)
        assertTrue("zero minutes must be treated as off, not clamped up", !schedules(truncatedTheOldWay))
    }

    /**
     * Fixing the write path is not enough: existing bad state has to be repaired.
     *
     * A user who chose "Manual only" on the release with the truncation bug got a real 15-minute
     * job enqueued. Updating fixed the setting for the future, and that job kept firing, because
     * the startup pass SKIPPED manual accounts instead of cancelling them, and WorkManager unique
     * periodic work outlives an upgrade and a force-stop. Seen in the field: after the update and
     * a force-stop, the job still fired every 15 minutes.
     *
     * So the startup pass reconciles rather than restores: whatever the stored interval says must
     * be what is scheduled afterwards, including "nothing".
     */
    @Test
    fun `startup cancels a stale job when the stored interval is manual`() {
        assertTrue("manual must actively cancel, not merely decline to schedule", cancelsOnStartup(-1L))
        assertTrue("a manual interval must not arm even when the type is on", !armsOnStartup(-1L, enabled = true))
    }

    /** And the same pass must not leave a real interval unscheduled. */
    @Test
    fun `startup arms every real interval, for enabled types only`() {
        for (seconds in listOf(900L, 1800L, 3600L, 86400L)) {
            assertTrue("$seconds with the type on must arm", armsOnStartup(seconds, enabled = true))
            assertTrue("$seconds with the type off must not arm", !armsOnStartup(seconds, enabled = false))
        }
    }

    /** The startup pass cancels exactly when the shipped predicate says there is no work. */
    private fun cancelsOnStartup(storedSeconds: Long): Boolean =
        !SyncWorker.schedulesWork(SyncWorker.intervalMinutesFor(storedSeconds))

    /**
     * A periodic sync is armed only for an enabled type on a real interval: the shipped rule of the single
     * writer, as the start-up pass calls it (the subscription observer acts on an active state).
     */
    private fun armsOnStartup(storedSeconds: Long, enabled: Boolean): Boolean =
        SyncUtils.periodicSyncWanted(enabled, storedSeconds, syncAllowed = true)

    /**
     * One rule for Manual only (2.2.10, SyncPreferences.isManualOnlyInterval): -1 and any period of 0 or below. Until
     * then a stored 0 (only a hand-edited backup can hold one) armed no periodic sync and the card said Manual only,
     * while the rest of the app read only a negative value so: Android's own runs went ahead (endsUnaskedRun), the
     * settings syncs were sent (requestBackgroundSync), the failure texts promised a retry (userSyncRetriesFor) and the
     * catch-up asked for an ordinary, retried sync (requestCatchUpSyncs).
     */
    @Test
    fun `a period of 0 is Manual only for every reader`() {
        assertTrue("0 must not arm", !armsOnStartup(0L, enabled = true))
        assertTrue(!SyncUtils.periodicSyncWanted(enabled = true, seconds = -5L, syncAllowed = true))
        // The catch-up: a first sync the gate dropped is owed, nothing else; as for -1.
        for (master in listOf(true, false)) {
            assertEquals(SyncScheduling.CatchUp.MANUAL, SyncScheduling.catchUpRequest(0L, true, masterSyncOn = master, everSynced = false, paused = false))
            assertEquals(SyncScheduling.CatchUp.NONE, SyncScheduling.catchUpRequest(0L, true, masterSyncOn = master, everSynced = true, paused = false))
        }
        // Every reader asks the rule; none compares the stored interval itself any more.
        fun src(path: String) = java.io.File("src/main/java/me/proton/sync/$path").readText().replace("\r\n", "\n")
        val scheduling = src("SyncScheduling.kt")
        val isManualOnly = scheduling.substringAfter("private fun isManualOnly(").substringBefore("\n\n")
        assertTrue(isManualOnly, isManualOnly.contains("SyncPreferences.isManualOnlyInterval("))
        val catchUp = scheduling.substringAfter("internal fun catchUpRequest(").substringBefore("\n    }\n")
        assertTrue(catchUp, catchUp.contains("SyncPreferences.isManualOnlyInterval(storedIntervalSeconds) ->"))
        for (old in listOf("interval < 0", "storedIntervalSeconds < 0", ") < 0\n")) assertTrue(old, !scheduling.contains(old))
        assertTrue(scheduling.contains("SyncPreferences.isManualOnlyInterval(interval) -> \"manual (${'$'}{interval}s)\""))
        assertTrue(src("SyncUtils.kt").contains("syncAllowed && enabled && !SyncPreferences.isManualOnlyInterval(seconds)"))
        assertTrue(src("settings/CardValueLabels.kt").contains("if (SyncPreferences.isManualOnlyInterval(seconds)) {"))
        val apply = src("settings/SyncSettingsActivity.kt").substringAfter("private fun applySyncInterval(").substringBefore("\n    }\n")
        assertTrue(apply, apply.contains("SyncPreferences.isManualOnlyInterval(seconds) -> \"set to Manual only"))
    }

    /** And the half that must keep working: every real interval still schedules, unchanged. */
    @Test
    fun `real intervals are unaffected`() {
        assertEquals(15L, toMinutes(900L))
        assertEquals(60L, toMinutes(3600L))
        assertEquals(1440L, toMinutes(86400L))
        for (seconds in listOf(900L, 1800L, 3600L, 7200L, 14400L, 21600L, 43200L, 86400L)) {
            assertTrue("$seconds must still schedule", schedules(toMinutes(seconds)))
        }
    }

    /**
     * Every caller converts through the shipped function, as its comment promises: until 2.2.10 the Fallback full sync
     * pickers still divided inline (harmless there, the -1 being handled first), so the promise was not yet true. Both
     * pickers share one handler since 2.2.10 (SyncSettingsActivity.bindFallbackRow): its Off and its period.
     */
    @Test
    fun `no caller converts stored seconds to the schedulers' minutes inline`() {
        val sources = listOf("main", "direct", "play", "debug").flatMap { set ->
            java.io.File("src/$set/java").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        }
        val calls = sources.flatMap { f ->
            Regex("SyncWorker\\.scheduleForAccount\\(([^\\n]*)\\)").findAll(f.readText()).map { f.name to it.groupValues[1] }.toList()
        }
        assertTrue(calls.toString(), calls.size >= 2)
        assertTrue(calls.toString(), calls.contains("SyncSettingsActivity.kt" to "this, account.name, type, SyncWorker.intervalMinutesFor(seconds)"))
        assertEquals(emptyList<Pair<String, String>>(), calls.filter { (_, args) -> args.contains("/ 60") || args.contains("/60") })
    }
}
