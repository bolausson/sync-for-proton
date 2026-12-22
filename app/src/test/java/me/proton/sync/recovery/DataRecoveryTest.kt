package me.proton.sync.recovery

import me.proton.sync.recovery.DataRecovery.Reason
import me.proton.sync.recovery.DataRecovery.SyncEnd
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.File

/**
 * The recovery state (recovery.DataRecovery, 2.2.10): the app's data does not open at this start, so the app starts with
 * its one screen and nothing else. RecoveryEntriesTest has the ways into the app, NewPhoneTest the reading of the data.
 */
class DataRecoveryTest {

    private fun source(path: String) = File(path).readText().replace("\r\n", "\n")

    private fun code(path: String): String = source("src/main/java/me/proton/sync/$path").replace(Regex("(?s)/\\*.*?\\*/"), " ")
        .replace(Regex("(?m)(^|\\s)//.*$"), " ")

    private fun squash(text: String) = text.replace(Regex("\\s+"), " ").trim()

    /** The body of the function [signature] opens in [path]. */
    private fun body(path: String, signature: String): String {
        val text = code(path)
        assertEquals("$path: $signature", 2, text.split(signature).size)
        return squash(text.substringAfter(signature).substringBefore("\n    }\n"))
    }

    @Test
    fun `a sync does nothing while the data does not open, and ends the process once it does`() {
        for (reason in Reason.values()) for (inUse in listOf(true, false)) {
            assertEquals(SyncEnd.NOTHING, DataRecovery.syncEnd(reason, inUse))
        }
        // Not under the user's eyes, where the screen's own button does it, nor while a copy is still being written.
        assertEquals(SyncEnd.RETRY, DataRecovery.syncEnd(null, inUse = true))
        assertEquals(SyncEnd.RESTART, DataRecovery.syncEnd(null, inUse = false))
        val state = squash(code("recovery/DataRecovery.kt"))
        assertTrue(state.contains("private val inUse: Boolean get() = synchronized(this) { startedScreens > 0 || runningWork > 0 }"))
        // From before the work begins until after it ended, the next piece that waits begun before that.
        val start = body("settings/RecoveryWork.kt", "private fun start(job: Job) {")
        assertTrue(start, start.startsWith("DataRecovery.working(begins = true) background.launch { try { job.work() } finally {"))
        assertTrue(start, start.contains("states.update { it.copy(task = waiting?.task) }"))
        assertTrue(start, start.endsWith("if (following != null) start(following) DataRecovery.working(begins = false) } }"))
        // The system's save dialog is up: the screen below it is stopped, and the file it makes is to be written.
        assertTrue(body("settings/RecoveryWork.kt", "fun pick(): Boolean {").endsWith("picking = true DataRecovery.working(begins = true) return true"))
        assertEquals("if (!picking) return picking = false DataRecovery.working(begins = false)", body("settings/RecoveryWork.kt", "fun picked() {"))
    }

    @Test
    fun `a sync that ends the process loses no request`() {
        val ends = body("recovery/DataRecovery.kt", "fun endsSync(context: Context, account: Account, authority: String, extras: Bundle, syncResult: SyncResult): Boolean {")
        assertTrue(ends, ends.startsWith("if (!active) return false val now = look(context) when (syncEnd(now, inUse)) {"))
        assertTrue(ends, ends.contains("SyncEnd.NOTHING -> stops(context, \"A sync\")"))
        assertTrue(ends, ends.contains("syncResult.stats.numIoExceptions++ } SyncEnd.RESTART"))
        // Android runs an interrupted sync again, but not one asked for without retries: once more, and only once, or a
        // Keystore that opens and closes would start the app over and over.
        val again = ends.indexOf(
            "if (extras.getBoolean(ContentResolver.SYNC_EXTRAS_DO_NOT_RETRY) && !extras.getBoolean(EXTRA_AFTER_RECOVERY)) { " +
                "extras.putBoolean(EXTRA_AFTER_RECOVERY, true) SyncScheduling.putRunningSyncId(extras, account, authority) " +
                "ContentResolver.requestSync(account, authority, extras) }"
        )
        assertTrue(ends, again in 0 until ends.indexOf("endProcess(context)"))
        val end = body("recovery/DataRecovery.kt", "private fun endProcess(context: Context) {")
        assertTrue(end, end.indexOf("settle(context)") in 0 until end.indexOf("Process.killProcess(Process.myPid())"))
        // Nothing else ends the process, and only the screen starts the app again.
        val kills = File("src/main/java").walkTopDown().filter { it.extension == "kt" }
            .filter { squash(it.readText()).let { text -> "killProcess(" in text || "exitProcess(" in text } }.map { it.name }.toSet()
        assertEquals(setOf("DataRecovery.kt"), kills)
    }

    @Test
    fun `a lost key is told at once, and a Keystore that may answer again only when it has not for a day`() {
        val now = 1_797_000_000_000L
        val day = RecoveryNotice.PATIENCE_MS
        fun tells(reason: Reason, told: Reason?, since: Long?) =
            RecoveryNotice.tells(reason, told?.let { RecoveryNotice.Told(it, at = now - 1000, boot = 7) }, since, now, boot = 7) { false }
        for (since in listOf(null, now, now - 10 * day)) {
            for (reason in listOf(Reason.LOST, Reason.INCOMPLETE)) {
                assertTrue(tells(reason, told = null, since))
                assertFalse("not at every sync", tells(reason, told = reason, since))
            }
        }
        assertFalse(tells(Reason.NOT_ANSWERING, told = null, since = null))
        assertFalse(tells(Reason.NOT_ANSWERING, told = null, since = now - day + 1))
        assertTrue(tells(Reason.NOT_ANSWERING, told = null, since = now - day))
        for (told in Reason.values()) assertFalse(tells(Reason.NOT_ANSWERING, told, since = now - 10 * day))
        // The screen has another way out by then.
        assertTrue(tells(Reason.LOST, told = Reason.NOT_ANSWERING, since = now - 10 * day))
    }

    @Test
    fun `it is told again until the user decides, as Android drops a notification at a restart and with Clear all`() {
        val at = 1_797_000_000_000L
        val week = RecoveryNotice.AGAIN_MS
        for (reason in Reason.values()) {
            // Told by a notification, or seen on the screen and left there.
            val told = RecoveryNotice.Told(reason, at, boot = 7)
            fun tells(now: Long, boot: Int = 7, up: Boolean = false) = RecoveryNotice.tells(reason, told, since = at, now, boot) { up }
            assertFalse(tells(at + week - 1))
            assertTrue("$reason: a week later", tells(at + week))
            assertTrue("$reason: the phone was restarted", tells(at + 1000, boot = 8))
            assertTrue("$reason: the clock was set back since", tells(at - 1))
            assertFalse("$reason: still on display", tells(at + 5 * week, boot = 9, up = true))
        }
        assertEquals("a week", 7L * 24 * 60 * 60 * 1000, week)
        val seen = body("recovery/RecoveryNotice.kt", "fun seen(context: Context, reason: DataRecovery.Reason) {")
        assertEquals("the screen counts from when it was seen", "note(context, reason).apply() cancel(context)", seen)
        val notice = squash(code("recovery/RecoveryNotice.kt"))
        assertTrue(notice.contains(
            ".putString(KEY_TOLD, reason.name).putLong(KEY_TOLD_AT, System.currentTimeMillis()).putInt(KEY_TOLD_BOOT, DatabaseEncryption.bootCount(context))"
        ))
        assertTrue(notice.contains("activeNotifications.orEmpty().any { it.id == NOTIFICATION_ID }"))
    }

    @Test
    fun `the notification comes only while no screen is up, and goes with the state`() {
        val stops = body("recovery/DataRecovery.kt", "fun stops(context: Context, what: String): Boolean {")
        assertTrue(stops, stops.startsWith("val found = reason ?: return false") && stops.contains("if (!screenUp) RecoveryNotice.tell(context, found)"))
        // The screen says it itself, whatever it finds, and the next normal start takes it down.
        val look = squash(code("settings/RecoveryWork.kt"))
        assertTrue(look.contains("DataRecovery.look(app).also { lookedAt = SystemClock.elapsedRealtime() if (it != null) RecoveryNotice.seen(app, it) }"))
        assertTrue(look.contains("StartOver.run(app)?.let { RecoveryNotice.seen(app, it) }"))
        val onCreate = body("ProtonSyncApp.kt", "override fun onCreate() {")
        assertTrue(onCreate, onCreate.indexOf("me.proton.sync.recovery.RecoveryNotice.over(this)") > onCreate.indexOf("startInRecovery(settingsRepair)"))
        val over = body("recovery/RecoveryNotice.kt", "fun over(context: Context) {")
        assertTrue(over, over.contains("if (prefs.all.isEmpty()) return prefs.edit().clear().apply() cancel(context)"))
    }

    @Test
    fun `the state starts with a database in memory, and the file is not opened`() {
        val module = squash(code("di/AppModule.kt"))
        val closed = module.indexOf(
            "val prepared = me.proton.sync.db.DatabaseEncryption.prepare(context) prepared.closed?.let { reason -> " +
                "me.proton.sync.recovery.DataRecovery.enter(reason) " +
                "return Room.inMemoryDatabaseBuilder(context, SyncDatabase::class.java).build() }"
        )
        assertTrue(module, closed in 0 until module.indexOf("Room.databaseBuilder("))
        assertEquals("one place makes the database", 1, Regex("Room\\.databaseBuilder\\(").findAll(module).count())
        val enters = File("src/main/java").walkTopDown().filter { it.extension == "kt" && "DataRecovery.enter(" in it.readText() }.map { it.name }.toSet()
        assertEquals(setOf("AppModule.kt", "StartOver.kt"), enters)
        assertNull("a normal start is in no state", DataRecovery.reason)
        assertFalse(DataRecovery.active || DataRecovery.over)
    }

    @Test
    fun `a start in that state sets up its screen's needs and nothing else of a start`() {
        val onCreate = body("ProtonSyncApp.kt", "override fun onCreate() {")
        val guard = "if (DataRecovery.active) { startInRecovery(settingsRepair) return }"
        val before = onCreate.substringBefore(guard)
        val after = onCreate.substringAfter(guard, "")
        assertTrue(onCreate, after.isNotEmpty())
        // Before it: the crypto provider, the settings' types and the screens' callbacks.
        for (part in listOf("BouncyCastleSetup.ensureInstalled()", "repairSettingTypes()", "applyVerboseLoggingPref()", "AppLanguageHandOver.restoredScreens")) {
            assertTrue(part, before.contains(part))
        }
        val start = body("ProtonSyncApp.kt", "private fun startInRecovery(settingsRepair: String?) {")
        assertEquals(
            "registerActivityLifecycleCallbacks(DataRecovery.screens) FileLogController.initFromPrefs(this) logStart(settingsRepair) " +
                "SyncLog.w(TAG, \"The app's data does not open at this start (\${DataRecovery.reason}): only the recovery screen is there\") " +
                "me.proton.sync.backup.PhoneCopyFile.cleanUp(this) " +
                "if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) me.proton.sync.backup.ImportManager.applyPendingLanguage(this) " +
                "AppLanguageHandOver.keepEarlierPick(this) AppLanguageHandOver.protect(this) createNotificationChannel()",
            start,
        )
        // After it, for normal starts only: everything that schedules, asks Proton or the licence server, or cleans up.
        for (part in listOf(
            "AgeSignal.register(this)", "PendingSessionEnds.endLeftovers(", "RefusalFixture.restore(", "syncDatabase.openHelper",
            "requestRetimeIfIdentityChanged(this)", "SyncScheduling.removeEventLoopLeftovers(this)", "BackupScheduleWorker.reschedule(this)",
            "migrateParentAccountNames()", "migrateAddressBookAccountNames()", "observeSubscriptionForScheduling()",
            "subscriptionManager.connect()", "accountManager.addOnAccountsUpdatedListener(", "deleteRecursively()",
        )) {
            assertTrue(part, after.contains(part))
            assertFalse(part, before.contains(part) || start.contains(part))
        }
    }

    @Test
    fun `the debug verb works without the settings screen, and says what it does to the app`() {
        val activity = squash(source("src/debug/java/me/proton/sync/debug/DebugCommandActivity.kt"))
        assertTrue(activity.contains(
            "} else if (command == \"data_key\") { breakDataKey(intent.getStringExtra(\"mode\"), intent.getBooleanExtra(\"now\", false)) } " +
                "else if (command == \"phone_copy\" && DataRecovery.active) { "
        ))
        assertTrue(activity.contains("PhoneCopyDebug.run(applicationContext, CoroutineScope(Dispatchers.IO), intent) } else { startActivity("))
        assertTrue(activity.contains("if (mode !in listOf(\"lost\", \"silent\", \"dead\", \"incomplete\", \"off\")) {"))
        assertTrue(activity.contains("DatabaseEncryption.setDebugFault(this, mode.takeIf { it != \"off\" })"))
        // The debug script is not part of the public source, whose build check runs these tests from app/ alone.
        val file = File("../tools/debug/sync-debug.sh")
        Assume.assumeTrue("no debug script in this source tree", file.exists())
        val script = file.readText()
        assertTrue(script.contains("#   tools/debug/sync-debug.sh [-s <serial>] data-key lost|silent|dead|incomplete|off [now]"))
        val verb = script.substringAfter("if [ \"\$1\" = \"data-key\" ]; then").substringBefore("\nfi\n")
        assertTrue(verb, verb.contains("case \"\$2\" in lost|silent|dead|incomplete|off) ;; *) usage ;; esac"))
        assertTrue(verb, verb.contains("--es debug_command data_key --es mode \"\$2\""))
    }
}
