package me.proton.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * The language picked in the Language row survives the end of the app's process (2.2.3). Android 13 and later keep it
 * themselves; on Android 10 to 12 only AppCompat's own record does, and AppCompat (1.7.0) writes that record only with
 * the autoStoreLocales opt-in on AppLocalesMetadataHolderService. Without it the app fell back to the phone's language
 * whenever its process ended. The settings backup has a copy of its own (KEY_APP_LANGUAGE_TAG), which the Language row
 * and a restore write next to AppCompat's. Start-up applies that copy only on Android 12 and older, where it differs
 * from AppCompat's record: a pick made before 2.2.3, or a language AppCompat held only in memory when the app ended
 * (AppLanguageHandOver.keepEarlierPick). It keeps AppCompat's one-time hand-over to Android 13 and later from resetting
 * a language Android already holds (AppLanguageHandOver.protect). A restore applies its language on the main thread
 * once the import is over: it waits as pending until the result dialog closes, or a settings or sign-in screen that
 * replaced the import's screen starts (on its way to settings, the sign-in screen applies it between its finish and the
 * start of settings), or, when the app ended first, the next start on 12 and older and the first such screen on 13 and
 * later. A pick in the app or, on 13 and later, in Android's own settings meanwhile wins over it. An export on 13 and
 * later carries the language Android holds. Read from the app's own manifest and sources, with their comments taken
 * out.
 */
class AppLanguageKeptTest {

    private fun source(path: String) = File("src/main/java/me/proton/sync/$path").readText().replace("\r\n", "\n")

    /** The body of the function whose declaration starts with [declaration] in [path], as [code]. */
    private fun function(path: String, declaration: String): String {
        val text = source(path)
        assertTrue("$declaration not found in $path", text.contains(declaration))
        return code(text.substringAfter(declaration).substringBefore("\n    }\n"))
    }

    /** [text] without comment lines and trailing line comments, every run of white space as one space. */
    private fun code(text: String): String = squash(
        text.lines().filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
            .joinToString(" ") { it.substringBefore(" // ") }
    )

    private fun squash(text: String): String = buildString {
        var gap = false
        for (c in text) {
            if (c.isWhitespace()) {
                gap = true
            } else {
                if (gap && isNotEmpty()) append(' ')
                gap = false
                append(c)
            }
        }
    }

    /** Every one of [parts] in [text], each after the one before it. */
    private fun assertInOrder(text: String, vararg parts: String) {
        var from = 0
        for (part in parts) {
            val at = text.indexOf(part, from)
            assertTrue("'$part' missing or out of order in: $text", at >= 0)
            from = at + part.length
        }
    }

    private fun elements(parent: Element, tag: String): List<Element> =
        (0 until parent.childNodes.length).map { parent.childNodes.item(it) }.filterIsInstance<Element>()
            .filter { it.tagName == tag }

    @Test
    fun `AppCompat keeps the language on Android 12 and older through the opt-in on its disabled holder service`() {
        val manifest = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File("src/main/AndroidManifest.xml")).documentElement
        val application = elements(manifest, "application").single()
        assertEquals("androidx.appcompat.app.AppLocalesMetadataHolderService", AppLanguageHandOver.HOLDER_SERVICE)
        val holder = elements(application, "service").single { it.getAttribute("android:name") == AppLanguageHandOver.HOLDER_SERVICE }
        // Disabled and not exported, as AppCompat documents it: it reads the meta-data from the disabled service, and
        // enabling it is its mark that the hand-over to Android 13 and later is done.
        assertEquals("false", holder.getAttribute("android:enabled"))
        assertEquals("false", holder.getAttribute("android:exported"))
        val meta = elements(holder, "meta-data").single()
        assertEquals("autoStoreLocales", meta.getAttribute("android:name"))
        assertEquals("true", meta.getAttribute("android:value"))
    }

    @Test
    fun `the record file start-up looks for is the one androidx core writes`() {
        // The library's own name for it is restricted to the library, so AppLanguageHandOver copies it. A rename in a
        // later androidx.core would leave protect marking the hand-over done before a record could be handed over.
        val field = Class.forName("androidx.core.app.AppLocalesStorageHelper")
            .getDeclaredField("APPLICATION_LOCALES_RECORD_FILE")
        field.isAccessible = true
        assertEquals(field.get(null), AppLanguageHandOver.RECORD_FILE)
    }

    @Test
    fun `the Language row and a restored backup set the language and write the backup's copy`() {
        val activity = code(source("settings/SyncSettingsActivity.kt"))
        assertTrue(activity.contains("AppCompatDelegate.setApplicationLocales("))
        assertTrue(activity.contains("putString(SyncPreferences.KEY_APP_LANGUAGE_TAG,"))
        // The restore writes the copy with the other settings and applies no language from its background thread: a
        // new language restarts the open screens, which would end the import's screen before its result dialog, and
        // AppCompat may only restart a screen from the main thread. Neither directly nor through the app's helpers.
        val background = code(source("backup/ImportManager.kt").substringAfter("    suspend fun apply(")
            .substringBefore("return ImportResult(")) + function("backup/ImportManager.kt", "private fun writeSettings(")
        for (call in listOf(
            "setApplicationLocales(", "applicationLocales", "applyRestoredLanguage(", "applyPendingLanguage(",
            "setPendingLanguage(", "keepEarlierPick(", "AppLanguageHandOver.",
        )) {
            assertFalse("$call in the restore", background.contains(call))
        }
        // It hands the language to its caller on every Android version, to apply once the import is over.
        val apply = code(source("backup/ImportManager.kt").substringAfter("var restoredLanguage: String? = null")
            .substringBefore("return ImportResult("))
        assertTrue(
            apply,
            apply.contains(
                "if (restoreSettings) { settingsRestored = writeSettings(context, payload.settings) " +
                    "restoredLanguage = payload.settings[SyncPreferences.KEY_APP_LANGUAGE_TAG] as? String }"
            )
        )
        assertTrue(code(source("backup/ImportManager.kt")).contains(
            "return ImportResult(imported, skipped, overwritten, failed, settingsRestored, restoredLanguage)"
        ))
        // On 13 and later through Android, and only a language that differs, so no screen restarts for nothing; on 12
        // and older through AppCompat, which keeps its record and skips a language it holds.
        assertTrue(
            function("backup/ImportManager.kt", "fun applyRestoredLanguage(context: Context, tag: String) {").contains(
                "if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) { " +
                    "val manager = context.getSystemService(android.app.LocaleManager::class.java) ?: return " +
                    "val wanted = android.os.LocaleList.forLanguageTags(tag) " +
                    "if (manager.applicationLocales == wanted) return manager.applicationLocales = wanted } else { " +
                    "androidx.appcompat.app.AppCompatDelegate.setApplicationLocales( " +
                    "androidx.core.os.LocaleListCompat.forLanguageTags(tag) ) }"
            )
        )
        // Until then it waits under keys of their own, which no backup carries: the language, and on 13 and later the one
        // Android held then. Applied once and forgotten, and on 13 and later not over a language picked in Android's own
        // settings meanwhile; a pick in the app's Language row forgets it.
        val pending = function("backup/ImportManager.kt", "fun setPendingLanguage(context: Context, tag: String) {")
        assertTrue(
            pending,
            pending.contains(
                "val held = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) { " +
                    "context.getSystemService(android.app.LocaleManager::class.java)?.applicationLocales?.toLanguageTags() " +
                    "} else { null } PreferenceManager.getDefaultSharedPreferences(context).edit() " +
                    ".putString(SyncPreferences.KEY_PENDING_APP_LANGUAGE, tag) " +
                    ".putString(SyncPreferences.KEY_PENDING_APP_LANGUAGE_OVER, held) .apply()"
            )
        )
        assertTrue(
            function("backup/ImportManager.kt", "fun clearPendingLanguage(context: Context) {").contains(
                ".remove(SyncPreferences.KEY_PENDING_APP_LANGUAGE) .remove(SyncPreferences.KEY_PENDING_APP_LANGUAGE_OVER) .apply()"
            )
        )
        val waiting = function("backup/ImportManager.kt", "fun applyPendingLanguage(context: Context) {")
        assertTrue(
            waiting,
            waiting.startsWith(
                "val prefs = PreferenceManager.getDefaultSharedPreferences(context) " +
                    "val tag = prefs.getString(SyncPreferences.KEY_PENDING_APP_LANGUAGE, null) ?: return " +
                    "val over = prefs.getString(SyncPreferences.KEY_PENDING_APP_LANGUAGE_OVER, null) " +
                    "clearPendingLanguage(context) " +
                    "if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && over != null) { " +
                    "val now = context.getSystemService(android.app.LocaleManager::class.java)?.applicationLocales?.toLanguageTags() " +
                    "if (now != null && now != over) {"
            )
        )
        // A language dropped for a newer choice is not applied; either way a screen created again is checked against the
        // app's language after its onCreate (AppLanguageHandOver.restoredScreens, 2.2.10), so no caller needs an answer.
        assertTrue(waiting, waiting.endsWith("return } } applyRestoredLanguage(context, tag)"))
        assertTrue(
            function("settings/SyncSettingsActivity.kt", "private fun applyAppLanguage(language: String) {")
                .startsWith("ImportManager.clearPendingLanguage(this)")
        )
        assertFalse(me.proton.sync.backup.BackupSettings.isExportable(SyncPreferences.KEY_PENDING_APP_LANGUAGE))
        assertFalse(me.proton.sync.backup.BackupSettings.isExportable(SyncPreferences.KEY_PENDING_APP_LANGUAGE_OVER))
        assertTrue(me.proton.sync.backup.BackupSettings.isExportable(SyncPreferences.KEY_APP_LANGUAGE_TAG))
    }

    @Test
    fun `the import screen applies a restored language only after its own work`() {
        // The restore, the licence step and the language are not cut short by the screen going away (rotated, closed,
        // restarted): the main-thread step runs inside NonCancellable too, or a cancelled screen would skip it.
        val applied = function("backup/BackupFlowController.kt", "private fun applyImport(")
        assertInOrder(
            applied,
            "activity.lifecycleScope.launch(Dispatchers.IO) {",
            "val screen = coroutineContext.job",
            "withContext(NonCancellable) { val result = ImportManager.apply(",
        )
        assertTrue(applied, applied.endsWith("withContext(Dispatchers.Main) { showImportResult(payload, result, screen) } } }"))
        val shown = function("backup/BackupFlowController.kt", "private fun showImportResult(")
        // The licence step comes first and runs with or without a screen. The language waits as pending; with no screen
        // it follows at once, except below 13 while the screen is only finishing (AppCompat would restart it, and
        // Android 10 and 11 do): there it follows right after the destroy, posted once AppCompat has let the screen
        // go. One pin from the first statement, so no condition can come in front of the licence.
        assertTrue(
            shown,
            function(
                "backup/BackupFlowController.kt",
                "private fun showImportResult(payload: BackupPayload, result: ImportManager.ImportResult, screen: Job) {"
            ).startsWith(
                "ImportManager.restoreSubscription(subscriptionManager, payload) val app = activity.applicationContext " +
                    "result.restoredLanguage?.let { ImportManager.setPendingLanguage(app, it) } " +
                    "if (!screen.isActive || activity.isFinishing || activity.isDestroyed) { " +
                    "if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU || activity.isDestroyed) { " +
                    "ImportManager.applyPendingLanguage(app) } else { " +
                    "activity.lifecycle.addObserver(LifecycleEventObserver { _, event -> " +
                    "if (event == Lifecycle.Event.ON_DESTROY) { " +
                    "Handler(Looper.getMainLooper()).post { ImportManager.applyPendingLanguage(app) } } }) } return }"
            )
        )
        assertInOrder(
            shown,
            ".create()",
            // The screen going while the dialog is up: the dialog is closed while its window exists, and nothing is
            // applied, since inside a restart that would restart the new screen a second time.
            "val onDestroy = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_DESTROY) dialog.dismiss() }",
            "activity.lifecycle.addObserver(onDestroy)",
            // The dialog closed on a screen still there: after the caller's own step, which for the sign-in screen
            // applies the language itself between its finish and the start of settings (LoginActivity.openSettings).
            "dialog.setOnDismissListener { activity.lifecycle.removeObserver(onDestroy) " +
                "if (!activity.isDestroyed) { onImportComplete() ImportManager.applyPendingLanguage(app) } }",
            "dialog.show()",
        )
        // Nowhere else: an extra application before the dialog would restart the screen under it.
        assertEquals(shown, 1, Regex.fromLiteral("setPendingLanguage(").findAll(shown).count())
        assertEquals(shown, 3, Regex.fromLiteral("applyPendingLanguage(").findAll(shown).count())
        assertEquals(shown, 0, Regex.fromLiteral("applyRestoredLanguage(").findAll(shown).count())
        // The debug verb's import (backup-import) does what the button does, without the dialog, and its main-thread
        // step runs inside NonCancellable too.
        val debug = function("settings/SyncSettingsActivity.kt", "private fun handleDebugBackupCommand(")
        assertTrue(debug, debug.contains("withContext(NonCancellable) { val result = if (command == \"backup_import\") {"))
        assertInOrder(
            debug,
            "withContext(NonCancellable) {",
            "ImportManager.apply(",
            "ImportManager.restoreSubscription(subscriptionManager, payload)",
            "withContext(Dispatchers.Main) { if (!isFinishing && !isDestroyed) { buildAccountCards() refreshTimeZoneUpdatesUi() refreshVerboseLoggingUi() refreshFileLoggingUi() }",
        )
        assertTrue(
            debug,
            debug.endsWith(
                "result?.restoredLanguage?.let { me.proton.sync.backup.ImportManager.applyRestoredLanguage(applicationContext, it) } } } }"
            )
        )
    }

    @Test
    fun `a screen that replaces the import's screen applies a waiting language before settings opens`() {
        // The sign-in screen: after its finish, so Android does not restart it for the language (a restarted first-run
        // screen would open settings again), and before settings starts, so settings opens in it.
        val open = function("account/LoginActivity.kt", "private fun openSettings() {")
        assertTrue(
            open,
            open.contains(
                "if (ImportManager.hasPendingLanguage(this)) { finish() ImportManager.applyPendingLanguage(this) " +
                    "startActivity(settings) } else { startActivity(settings) finish() }"
            )
        )
        // Android 10 and 11 restart a finishing screen that AppCompat restarts, and the restart opens settings again:
        // the flags make that second start reach the settings screen already open.
        assertTrue(
            open,
            open.startsWith(
                "val settings = Intent(this, SyncSettingsActivity::class.java) " +
                    ".addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)"
            )
        )
        // Both ways to settings that follow an import: the first-run forward of a screen created again (a rotation with
        // the result dialog up) and the dialog's own callback. A sign-in screen that stays applies it before
        // super.onCreate, as settings does: after a restore without accounts, or on the add-account screen.
        val login = function("account/LoginActivity.kt", "override fun onCreate(savedInstanceState: Bundle?) {")
        assertTrue(
            login,
            login.contains(
                "val forwardToSettings = existingAccounts.isNotEmpty() && !isAddAccount && !isReauth " +
                    "if (!forwardToSettings) ImportManager.applyPendingLanguage(this) super.onCreate(savedInstanceState)"
            )
        )
        assertInOrder(
            login,
            "if (forwardToSettings) { openSettings() return }",
            "onImportComplete = {",
            "openSettings()",
        )
        assertFalse(login, login.contains("SyncSettingsActivity::class.java"))
        // Settings applies one as it starts, right before super.onCreate. On 13 and later a settings screen back from
        // Recents after the app ended takes the app's language again if its record kept an older one, as every screen of
        // the app does since 2.2.10 (the next test): no call of its own any more.
        assertTrue(
            function("settings/SyncSettingsActivity.kt", "override fun onCreate(savedInstanceState: Bundle?) {").contains(
                "enableEdgeToEdge() ImportManager.applyPendingLanguage(this) " +
                    "super.onCreate(savedInstanceState) if (DataRecovery.showsInsteadOf(this)) return " +
                    "restoredInstance = savedInstanceState != null"
            )
        )
        // Android's own setting is the reference (the process, and with it the application context, takes the language
        // of the screen on top): the screen against what a screen created now would show, Android's list for the app
        // resolved against the app's strings. Once until a restored screen matches again: no loop, and a second stale
        // screen still gets its turn.
        val realign = function("AppLanguageHandOver.kt", "fun realignRestoredScreen(activity: Activity) {")
        assertTrue(
            realign,
            realign.startsWith(
                "if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return try { " +
                    "val manager = activity.getSystemService(android.app.LocaleManager::class.java) ?: return " +
                    "val held = manager.applicationLocales val phone = manager.systemLocales " +
                    "val fresh = ((0 until held.size()).map { held[it] } + (0 until phone.size()).map { phone[it] }).distinct() " +
                    "val expected = activity.createConfigurationContext( " +
                    "Configuration().apply { setLocales(LocaleList(*fresh.toTypedArray())) } " +
                    ").resources.configuration.locales[0] val shown = activity.resources.configuration.locales[0] " +
                    "if (shown == expected) { realigned = false return } if (realigned) return " +
                    "realigned = true manager.applicationLocales = held"
            )
        )
    }

    @Test
    fun `every screen of the app created again from its saved state is checked against the app's language`() {
        // 2.2.10, B-026: 2.2.3 checked the settings screen alone, so the sign-in screen, the log viewer, the backup
        // settings, the contact filter list and its editor and the licences came back from Recents in a language the app
        // had left. One callback for every screen, once its onCreate is done: a screen that finishes there is left alone,
        // or its request would use up the turn the next stale screen needs.
        val callbacks = code(
            source("AppLanguageHandOver.kt").substringAfter("val restoredScreens: Application.ActivityLifecycleCallbacks =")
                .substringBefore("\n    }\n")
        )
        assertTrue(
            callbacks,
            callbacks.contains(
                "override fun onActivityPostCreated(activity: Activity, savedInstanceState: Bundle?) { " +
                    "if (isRestoredScreen(savedInstanceState != null, activity.isFinishing)) realignRestoredScreen(activity) }"
            )
        )
        // The other callbacks do nothing.
        assertEquals(callbacks, 1, Regex.fromLiteral("realignRestoredScreen(").findAll(callbacks).count())
        assertEquals(callbacks, 7, Regex.fromLiteral(") = Unit").findAll(callbacks).count())
        assertTrue(AppLanguageHandOver.isRestoredScreen(restored = true, finishing = false))
        assertFalse(AppLanguageHandOver.isRestoredScreen(restored = true, finishing = true))
        assertFalse(AppLanguageHandOver.isRestoredScreen(restored = false, finishing = false))
        assertFalse(AppLanguageHandOver.isRestoredScreen(restored = false, finishing = true))
        // Registered by the app itself, in Application.onCreate: before any screen, restored ones included, is created.
        assertInOrder(
            code(source("ProtonSyncApp.kt").substringAfter("override fun onCreate() {").substringBefore("\n    }\n")),
            "super.onCreate()",
            "registerActivityLifecycleCallbacks(AppLanguageHandOver.restoredScreens)",
            "FileLogController.initFromPrefs(this)",
        )
        // No screen asks on its own any more (settings did until 2.2.10): one check per restored screen, the callback's.
        val callers = File("src/main/java").walkTopDown()
            .filter { it.isFile && it.extension == "kt" && it.name != "AppLanguageHandOver.kt" }
            .filter { code(it.readText()).contains("realignRestoredScreen(") }
            .map { it.name }.toList()
        assertEquals(emptyList<String>(), callers)
    }

    @Test
    fun `an export on Android 13 and later carries the language Android holds`() {
        // Android's own settings can change it without the Language row, so the copy alone could be stale. A user
        // who never chose one (no copy, none held) gets none, so a restore leaves the other phone's language alone.
        assertTrue(
            function("backup/ExportManager.kt", "private fun gatherSettings(context: Context): Map<String, Any?> {").contains(
                "if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) { " +
                    "val held = context.getSystemService(android.app.LocaleManager::class.java)?.applicationLocales " +
                    "if (held != null && (!held.isEmpty || SyncPreferences.KEY_APP_LANGUAGE_TAG in settings)) { " +
                    "settings[SyncPreferences.KEY_APP_LANGUAGE_TAG] = held.toLanguageTags() } }"
            )
        )
    }

    @Test
    fun `start-up hands AppCompat the backup's copy where it differs and guards the language Android keeps`() {
        val app = source("ProtonSyncApp.kt")
        // All before any activity can start: below 13 first a restored language the app ended without applying (the
        // result dialog was up); on 13 and later the first settings or sign-in screen applies it, since a screen's
        // record takes the language when it is created. Then the hand-over.
        assertInOrder(
            code(app.substringAfter("override fun onCreate() {").substringBefore("\n    }\n")),
            "super.onCreate()",
            "if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) me.proton.sync.backup.ImportManager.applyPendingLanguage(this)",
            "AppLanguageHandOver.keepEarlierPick(this)",
            "AppLanguageHandOver.protect(this)",
        )
        // AppCompat's record and Android are the stores; applying the backup's copy here would overrule a language
        // picked in Android's own settings on 13 and later.
        assertFalse(code(app).contains("setApplicationLocales("))
        assertFalse(code(app).contains("KEY_APP_LANGUAGE_TAG"))
        // On 12 and older only the Language row and a restore change the language, and both write the copy, so the copy
        // is handed to AppCompat wherever it differs from AppCompat's record, "Auto" (an empty copy) included; no copy
        // leaves the record alone. One pin from the read of the copy to the hand-over, so no condition can come between.
        val earlier = function("AppLanguageHandOver.kt", "fun keepEarlierPick(context: Context) {")
        assertTrue(earlier, earlier.startsWith("if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return"))
        assertTrue(
            earlier,
            earlier.contains(
                ".getString(SyncPreferences.KEY_APP_LANGUAGE_TAG, null) ?: return " +
                    "val wanted = androidx.core.os.LocaleListCompat.forLanguageTags(tag) " +
                    "val recorded = androidx.core.app.LocaleManagerCompat.getApplicationLocales(context) " +
                    "if (wanted.toLanguageTags() == recorded.toLanguageTags()) return " +
                    "androidx.appcompat.app.AppCompatDelegate.setApplicationLocales(wanted)"
            )
        )
        // On 13 and later the hand-over is left to AppCompat only while it has a record to bring and Android holds no
        // language: otherwise it could only write "no language" over the user's choice.
        val protect = function("AppLanguageHandOver.kt", "fun protect(context: Context) {")
        assertTrue(protect, protect.startsWith("if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return"))
        assertInOrder(
            protect,
            "if (pm.getComponentEnabledSetting(holder) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED) return",
            "context.getSystemService(android.app.LocaleManager::class.java)?.applicationLocales ?: return",
            "if (held.isEmpty && context.getFileStreamPath(RECORD_FILE).exists()) return",
            "pm.setComponentEnabledSetting(holder, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)",
        )
    }
}
