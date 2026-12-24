package me.proton.sync.agesignal

import me.proton.sync.SyncPreferences
import me.proton.sync.backup.BackupSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.File

/**
 * That the age signal is asked for at all, where, and where its answer must never go (2.2.10, B-002): the Google Play
 * version only, after a screen is up, and nothing of the answer read, logged, kept or exported. Pinned in the sources of
 * both flavours, as the app's start and Google's library need Android to run; AgeSignalCheckTest runs the check itself.
 */
class AgeSignalWiringTest {

    private fun source(path: String) = File("src/$path").readText().replace("\r\n", "\n")

    /** [text] without its comments: what is written there explains the rules this test holds the code to. */
    private fun code(text: String) = text.replace(Regex("(?s)/\\*.*?\\*/"), " ").replace(Regex("//[^\n]*"), " ")

    private fun kotlin(vararg roots: String): Map<String, String> = roots
        .flatMap { root -> File("src/$root").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
        .associate { it.path to code(it.readText()) }

    /** The body of the function [signature] opens in [text], every run of white space as one space. */
    private fun body(text: String, signature: String, indent: String = "    "): String {
        assertEquals(signature, 2, text.split(signature).size)
        return text.substringAfter(signature).substringBefore("\n$indent}\n").trim().replace(Regex("\\s+"), " ")
    }

    private val playDir = "play/java/me/proton/sync/agesignal"

    @Test
    fun `both versions fill the same contract and only the start registers it`() {
        for (flavour in listOf("play", "direct")) {
            assertTrue(flavour, source("$flavour/java/me/proton/sync/agesignal/AgeSignal.kt").contains("\nobject AgeSignal : AgeSignalRequester {"))
        }
        val onCreate = source("main/java/me/proton/sync/ProtonSyncApp.kt")
            .substringAfter("override fun onCreate() {").substringBefore("\n    }\n")
        assertTrue(onCreate.contains("\n        me.proton.sync.agesignal.AgeSignal.register(this)\n"))
        val uses = kotlin("main", "play", "direct", "debug").filterValues { "AgeSignal.register(" in it }.keys
        assertEquals(setOf("src/main/java/me/proton/sync/ProtonSyncApp.kt"), uses.map { it.replace('\\', '/') }.toSet())
    }

    @Test
    fun `the direct version does nothing`() {
        val direct = code(source("direct/java/me/proton/sync/agesignal/AgeSignal.kt"))
        assertTrue(direct.contains("override fun register(app: Application) = Unit"))
        // Its debug command says so, and that is all.
        assertEquals(1, Regex("SyncLog\\.").findAll(direct).count())
        assertTrue(direct.contains("not applicable in the direct flavor"))
    }

    @Test
    fun `Google's library is in the Play version only`() {
        val build = File("build.gradle.kts").readText().lines().map { it.trim() }.filterNot { it.startsWith("//") }
        val declared = build.filter { "com.google.android.play" in it }
        // With the rating card's (2.2.15, RatingWiringTest).
        assertEquals(declared.toString(), listOf("age-signals", "review"), declared.map { it.substringAfter("com.google.android.play:").substringBefore(":") })
        assertTrue(declared.toString(), declared.all { it.startsWith("\"playImplementation\"(\"com.google.android.play:") })
        val shared = kotlin("main", "direct", "debug")
        assertTrue("the sources are where the test runs", shared.size > 200)
        assertEquals(emptySet<String>(), shared.filterValues { "com.google.android.play" in it }.keys)
    }

    @Test
    fun `nothing reads the age signal`() {
        val play = kotlin("play")
        for (field in listOf("ageLower", "ageUpper", "ageRangeSource", "installId", "significantChange", "AgeRangeSource", "SignificantChange")) {
            assertEquals(field, emptySet<String>(), play.filterValues { field in it }.keys)
        }
        // The status decides one thing, in one place: whether the one fetch follows. The fetch is waited for, so that one
        // that fails is no request, and its result is not even taken from the call: only the other two are.
        val check = code(source("$playDir/AgeSignalCheck.kt"))
        assertEquals(1, play.values.sumOf { Regex("\\.ageSignalsStatus\\(\\)").findAll(it).count() })
        val ask = body(check, "private suspend fun ask(google: AgeSignalsManager): Boolean {")
        assertTrue(ask, ask.endsWith(
            "if (AgeSignalRules.isShared(access.ageSignalsStatus())) { " +
                "google.checkAgeSignals(AgeSignalsRequest.builder().build()).answer { } } return true",
        ))
        assertEquals(2, Regex("\\.answer \\{ it\\.result }").findAll(check).count())
        assertEquals("a result is read nowhere else", 2, Regex("\\bresult\\b").findAll(check).count())
        // What is noted and logged is decided where the answer never comes, after every call, and only then.
        assertFalse(ask, "log(" in ask || "AgeSignalMarker" in ask || "prefs" in ask)
        val run = body(check, "suspend fun run() {")
        assertTrue(run, run.contains(
            "val asked = withTimeout(timeoutMs) { ask(google()) } if (asked) AgeSignalMarker.noteAsked(prefs, now) " +
                "log(if (asked) AgeSignalRules.LINE_ASKED else AgeSignalRules.LINE_NOT_MANDATORY) } catch (e: Throwable) { " +
                "log(AgeSignalRules.lineFailed(e)) }",
        ))
        assertEquals("one place notes it", 1, play.values.sumOf { Regex("\\.noteAsked\\(").findAll(it).count() })
    }

    @Test
    fun `the check logs three fixed lines and nothing else`() {
        val check = code(source("$playDir/AgeSignalCheck.kt"))
        val calls = Regex("\\blog\\(([^\n]*)\\)\n").findAll(check).map { it.groupValues[1] }.toList()
        assertEquals(
            listOf("if (asked) AgeSignalRules.LINE_ASKED else AgeSignalRules.LINE_NOT_MANDATORY", "AgeSignalRules.lineFailed(e)"),
            calls,
        )
        assertFalse(check.contains("SyncLog"))
        val rules = code(source("$playDir/AgeSignalRules.kt"))
        for (line in listOf("LINE_NOT_MANDATORY", "LINE_ASKED")) {
            assertTrue(line, Regex("const val $line = \"[^\"$]*\"").containsMatchIn(rules))
        }
        // An error's code, a fixed text or its class; never a message, which is another program's text.
        assertFalse(rules.contains("message"))
        // The start's part passes those lines on and writes none of its own.
        val start = code(source("$playDir/AgeSignal.kt"))
        assertEquals(1, Regex("SyncLog\\.").findAll(start).count())
        assertTrue(start.contains("log = { SyncLog.i(TAG, it) },"))
    }

    @Test
    fun `the start registers the check for every screen of the app`() {
        // Whole bodies: without the registration, or with a return before it, the Play version never asks at all and logs
        // nothing that would show it.
        val start = code(source("$playDir/AgeSignal.kt"))
        assertEquals(
            "val check = AgeSignalCheck( prefs = PreferenceManager.getDefaultSharedPreferences(app), " +
                "installedMs = { installedMs(app) }, google = { library(app) }, screen = { openScreen() }, " +
                "log = { SyncLog.i(TAG, it) }, ) this.check = check app.registerActivityLifecycleCallbacks(Screens(check))",
            body(start, "override fun register(app: Application) {"),
        )
        // The screen is noted before the check starts, which needs it for Google's request.
        assertEquals(
            "if (activity !is AppCompatActivity) return front.value = WeakReference(activity) " +
                "scope.launch { delay(AFTER_SCREEN_MS) check.run() }",
            body(start, "override fun onActivityResumed(activity: Activity) {", indent = "        "),
        )
        assertTrue(start.contains("private class Screens(private val check: AgeSignalCheck) : Application.ActivityLifecycleCallbacks {"))
        // Off the main thread, two seconds after the screen came.
        assertTrue(start.contains("private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)\n"))
        assertTrue(start.contains("const val AFTER_SCREEN_MS = 2_000L\n"))
    }

    @Test
    fun `the check gets a screen that is open, this install's own time and Google's library when it needs it`() {
        val start = code(source("$playDir/AgeSignal.kt"))
        // The request waits for a screen that is not closing, and takes the one last in front.
        assertTrue(start.contains(
            "private suspend fun openScreen(): Activity =\n" +
                "        front.mapNotNull { it?.get() }.first { !it.isFinishing && !it.isDestroyed }\n",
        ))
        // An update keeps firstInstallTime. By lastUpdateTime the request would no longer count after an update, and the
        // app would ask again after each one.
        assertTrue(start.contains(
            "private fun installedMs(context: Context): Long =\n" +
                "        context.packageManager.getPackageInfo(context.packageName, 0).firstInstallTime\n",
        ))
        assertFalse(start.contains("lastUpdateTime"))
        // Google's library is made for a check that is due, never at the start of the app.
        assertEquals(1, Regex("\\blibrary\\(app\\)").findAll(start).count())
        assertTrue(start.contains(
            "(if (BuildConfig.DEBUG) AgeSignalDebug.takeArmed() else null) ?: AgeSignalsManagerFactory.create(app)\n",
        ))
    }

    @Test
    fun `the two times are device-wide and in no backup`() {
        assertEquals("age_signal_asked_ms", SyncPreferences.KEY_AGE_SIGNAL_ASKED)
        assertEquals("age_signal_last_check_ms", SyncPreferences.KEY_AGE_SIGNAL_LAST_CHECK)
        for (key in listOf(SyncPreferences.KEY_AGE_SIGNAL_ASKED, SyncPreferences.KEY_AGE_SIGNAL_LAST_CHECK)) {
            assertTrue(key, key in SyncPreferences.DEVICE_WIDE_KEYS)
            assertFalse(key, BackupSettings.isExportable(key))
        }
        // No other preference of the app is about it.
        val written = kotlin("main", "play", "direct", "debug").values
            .flatMap { Regex("\"(age_signal[a-z_]*)\"").findAll(it).map { m -> m.groupValues[1] }.toList() }.toSet()
        assertEquals(setOf("age_signal_asked_ms", "age_signal_last_check_ms", "age_signal"), written)
    }

    @Test
    fun `the fakes are for debug builds`() {
        val play = kotlin("play")
        val fakes = play.filterValues { "agesignals.testing" in it || "FakeAgeSignalsManager" in it }.keys.map { File(it).name }
        assertEquals(listOf("AgeSignalDebug.kt"), fakes)
        val start = code(source("$playDir/AgeSignal.kt"))
        val uses = start.lines().filter { "AgeSignalDebug." in it }
        assertEquals(uses.toString(), 2, uses.size)
        assertTrue(uses.toString(), uses.all { "if (BuildConfig.DEBUG) AgeSignalDebug." in it })
        val command = source("main/java/me/proton/sync/settings/SyncSettingsActivity.kt")
            .substringAfter("            \"age_signal\" -> {\n").substringBefore("\n            }\n")
        assertEquals("AgeSignal.debugCommand(this, intent)", command.lines().first().trim().removePrefix("me.proton.sync.agesignal."))
    }

    @Test
    fun `the age-signal verb names the fakes the app knows`() {
        // The debug script is not part of the public source, whose build check runs these tests from app/ alone.
        val file = File("../tools/debug/sync-debug.sh")
        Assume.assumeTrue("no debug script in this source tree", file.exists())
        val known = Regex("[A-Z_]+\\(\"([a-z-]+)\"\\)")
            .findAll(source("$playDir/AgeSignalDebug.kt").substringAfter("enum class Fake(").substringBefore("\n    }\n"))
            .map { it.groupValues[1] }.toList()
        assertEquals(7, known.size)
        val verb = file.readText().replace("\r\n", "\n").substringAfter("\n  age-signal)\n").substringBefore("\n    ;;\n")
        val sent = Regex("([a-z|-]+)\\) ;; \\*\\) usage ;; esac").find(verb)?.groupValues?.get(1).orEmpty().split('|')
        assertEquals(known, sent)
        assertTrue(verb.contains("--es debug_command age_signal"))
    }
}
