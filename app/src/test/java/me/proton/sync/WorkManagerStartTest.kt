package me.proton.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * WorkManager starts at its first use, with the configuration the app gives it, and not from androidx.startup's provider
 * before Application.onCreate (B-096). A customer's phone held the app's providers without their authorities (Android
 * still kept an earlier install's entries for the same authorities) and did not start them with the app, so WorkManager
 * was never set up and every start of 2.2.3 stopped at the first WorkManager call. The two halves belong together:
 * without the app's configuration, a manifest without the initializer stops every start on every phone; without the
 * manifest entry, the library's initializer runs first and the app's configuration is never read. In that state the
 * debug log cannot be shared until the phone restarts, and both buttons that share it say so. Read from the app's own
 * manifest and sources; the start-up's check for such a phone runs on made-up providers.
 */
class WorkManagerStartTest {

    private fun source(path: String) = File("src/main/java/me/proton/sync/$path").readText().replace("\r\n", "\n")

    /** [text] with every run of white space as one space. */
    private fun squash(text: String) = text.replace(Regex("\\s+"), " ")

    private fun children(e: Element): List<Element> =
        (0 until e.childNodes.length).map { e.childNodes.item(it) }.filterIsInstance<Element>()

    private val manifest: Element by lazy {
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/main/AndroidManifest.xml")).documentElement
    }

    @Test
    fun `the app gives WorkManager its configuration`() {
        val app = source("ProtonSyncApp.kt")
        assertTrue(app.contains("class ProtonSyncApp : Application(), androidx.work.Configuration.Provider {"))
        assertTrue(app.contains("override val workManagerConfiguration: androidx.work.Configuration"))
    }

    @Test
    fun `the manifest takes WorkManager's initializer out of androidx startup's provider and keeps the provider`() {
        val application = children(manifest).single { it.tagName == "application" }
        val startup = children(application).filter {
            it.tagName == "provider" && it.getAttribute("android:name") == "androidx.startup.InitializationProvider"
        }
        assertEquals(1, startup.size)
        val provider = startup.single()
        assertEquals("merge", provider.getAttribute("tools:node"))
        assertEquals("\${applicationId}.androidx-startup", provider.getAttribute("android:authorities"))
        val removed = children(provider)
            .filter { it.tagName == "meta-data" && it.getAttribute("tools:node") == "remove" }
            .map { it.getAttribute("android:name") }
        assertEquals(listOf("androidx.work.WorkManagerInitializer"), removed)
    }

    @Test
    fun `nothing sets WorkManager up by hand`() {
        // A second way in: WorkManager.initialize throws once WorkManager has started from the app's configuration. Every
        // source set but the tests' (test, testPlay, androidTest ...).
        val sources = File("src").listFiles().orEmpty()
            .filter { it.isDirectory && !it.name.startsWith("test") && !it.name.startsWith("androidTest") }
            .flatMap { dir -> dir.walkTopDown().filter { it.isFile && (it.extension == "kt" || it.extension == "java") }.toList() }
        assertTrue("the app's sources were not found", sources.any { it.name == "ProtonSyncApp.kt" })
        val offenders = sources.filter { it.readText().contains("WorkManager.initialize(") }
        assertTrue("WorkManager.initialize in ${offenders.map { it.path }}", offenders.isEmpty())
    }

    @Test
    fun `a provider Android holds without an authority is named and the others are not`() {
        val registered = listOf(
            "androidx.core.content.FileProvider" to "me.proton.sync.fileprovider",
            "androidx.startup.InitializationProvider" to "me.proton.sync.androidx-startup",
        )
        assertEquals(emptyList<String>(), unregisteredProviders(registered))
        // The customer's phone: both held without one.
        assertEquals(
            listOf("FileProvider", "InitializationProvider"),
            unregisteredProviders(registered.map { it.first to null }),
        )
        assertEquals(
            listOf("InitializationProvider"),
            unregisteredProviders(listOf(registered[0], registered[1].first to "")),
        )
        assertEquals(emptyList<String>(), unregisteredProviders(emptyList()))
    }

    @Test
    fun `the start-up checks the providers on its background thread`() {
        val app = source("ProtonSyncApp.kt")
        val onCreate = app.substringAfter("override fun onCreate() {").substringBefore("\n    }\n")
        // The second thread of onCreate (the first is Thread({ ... }, "EndLeftoverSessions")), after the schema line.
        val thread = onCreate.substringAfter("Thread {").substringBefore("}.start()")
        assertTrue(thread.contains("Room DB schema version"))
        assertTrue(thread.contains("logUnregisteredProviders()"))
        val check = app.substringAfter("private fun logUnregisteredProviders() {").substringBefore("\n    }\n")
        assertTrue(check.contains("unregisteredAppProviders(this)"))
    }

    @Test
    fun `a debug log only a phone restart lets through says so on both buttons and nothing else does`() {
        // Only a file FileProvider refuses while Android holds the app's providers without their authorities; any other
        // failure keeps its own text.
        val toCacheFile = squash(source("DebugLog.kt").substringAfter("private fun toCacheFile(").substringBefore("\n    }\n"))
        assertTrue(toCacheFile.contains("} catch (e: IllegalArgumentException) {"))
        assertTrue(toCacheFile.contains("if (unregisteredAppProviders(context).isNullOrEmpty()) throw e"))
        assertTrue(toCacheFile.contains("throw NeedsPhoneRestart(e)"))
        // The log viewer's share button, and Send report to developer in settings and, since 2.2.10, on the recovery
        // screen: the restart's own catch comes before the one that shows the error's text, and its answer goes through
        // the same helper (MessageDialogRuleTest).
        for ((path, post) in listOf(
            "settings/LogViewerActivity.kt" to "handler.post { AppDialogBuilder.showMessage(this",
            "settings/SendReport.kt" to "activity.runOnUiThread { AppDialogBuilder.showMessage(activity",
        )) {
            val text = squash(source(path))
            val restart = text.indexOf("} catch (_: me.proton.sync.DebugLog.NeedsPhoneRestart) {")
            val shown = text.indexOf("$post, R.string.error_log_share_restart) }", restart)
            val general = text.indexOf("} catch (e: Exception) {", restart)
            assertTrue(path, restart >= 0 && shown > restart && general > shown)
        }
    }
}
