package me.proton.sync.recovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * While the app's data does not open (recovery.DataRecovery, 2.2.10) nothing of the app does anything: every way Android has
 * into it asks first. The entries are read from the manifests of every source set, and the workers from the sources, so one
 * added later fails here until it asks too, or is named below with the reason why it need not.
 */
class RecoveryEntriesTest {

    private companion object {
        const val NS = "http://schemas.android.com/apk/res/android"
        val SETS = listOf("main", "play", "direct", "debug")

        /** The entries that do not ask, and why that is right. */
        val EXCEPTIONS = mapOf(
            // The recovery screen itself.
            "me.proton.sync.settings.RecoveryActivity" to "shows the state",
            // Hands every command to the settings screen, which asks, but for two fixtures of its own and, while the data
            // does not open, the copy of the phone's contacts and events, which needs none of it (debug builds).
            "me.proton.sync.debug.DebugCommandActivity" to "opens the settings screen",
            // Its authenticator answers with the sign-in screen, which asks, or with nothing.
            "me.proton.sync.account.AddressBookAuthenticatorService" to "opens the sign-in screen",
            // Libraries' own, with no code of the app: the log's file is written by the screen that shares it.
            "androidx.core.content.FileProvider" to "library",
            "androidx.startup.InitializationProvider" to "library",
            "androidx.appcompat.app.AppLocalesMetadataHolderService" to "never started",
        )

        /** Where an entry's class is not where its own code runs. */
        val RUNS_IN = mapOf(
            "me.proton.sync.contacts.ContactsSyncService" to "me/proton/sync/contacts/ContactsSyncAdapter.kt",
            "me.proton.sync.calendar.CalendarSyncService" to "me/proton/sync/calendar/CalendarSyncAdapter.kt",
            "me.proton.sync.account.AuthenticatorService" to "me/proton/sync/account/ProtonAccountAuthenticator.kt",
        )
    }

    private fun children(e: Element): List<Element> =
        (0 until e.childNodes.length).map { e.childNodes.item(it) }.filterIsInstance<Element>()

    /** Every component of the app's manifests: its tag and its class's full name. */
    private val entries: List<Pair<String, String>> = SETS.map { File("src/$it/AndroidManifest.xml") }.filter { it.isFile }
        .flatMap { file ->
            val root = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(file).documentElement
            children(root).filter { it.tagName == "application" }.flatMap { children(it) }
                .filter { it.tagName in setOf("activity", "activity-alias", "service", "receiver", "provider") }
                .map { it.tagName to it.getAttributeNS(NS, "name").let { name -> if (name.startsWith(".")) "me.proton.sync$name" else name } }
        }

    /** The source of the class [name], or of the file its code runs in, without comments and with single spaces. */
    private fun source(name: String): String {
        val path = RUNS_IN[name] ?: (name.replace('.', '/') + ".kt")
        val file = SETS.map { File("src/$it/java/$path") }.single { it.isFile }
        return code(file)
    }

    private fun code(file: File): String = file.readText().replace("\r\n", "\n").replace(Regex("(?s)/\\*.*?\\*/"), " ")
        .replace(Regex("(?m)(^|\\s)//.*$"), " ").replace(Regex("\\s+"), " ")

    /** What follows the only [signature] of [text]. */
    private fun after(name: String, text: String, signature: String): String {
        assertEquals("$name: $signature", 2, text.split(signature).size)
        return text.substringAfter(signature).trim()
    }

    @Test
    fun `every way into the app asks first whether its data opens`() {
        assertTrue(entries.toString(), entries.size >= 20)
        val asked = ArrayList<String>()
        for ((tag, name) in entries.distinct().filter { it.second !in EXCEPTIONS }) {
            val text = source(name)
            when {
                tag == "activity" -> {
                    // Right after super.onCreate(), before the screen draws, reads or starts anything of its own.
                    val onCreate = after(name, text, "override fun onCreate(savedInstanceState: Bundle?) {")
                    assertTrue("$name: $onCreate", onCreate.substringAfter("super.onCreate(savedInstanceState) ")
                        .startsWith("if (DataRecovery.showsInsteadOf(this)) return "))
                }
                tag == "receiver" -> {
                    val onReceive = after(name, text, "override fun onReceive(context: Context, intent: Intent) {")
                    assertTrue("$name: $onReceive", Regex("^if \\(DataRecovery\\.stops\\(context, \"[A-Za-z ]+\"\\)\\) return ").containsMatchIn(onReceive))
                }
                name.endsWith("SyncService") -> {
                    val perform = after(name, text, "authority: String, provider: ContentProviderClient, syncResult: SyncResult ) { if (")
                    assertTrue("$name: $perform", perform.startsWith(
                        "me.proton.sync.recovery.DataRecovery.endsSync(context, account, authority, extras, syncResult)) return "
                    ))
                }
                name.endsWith("AuthenticatorService") -> {
                    // The one question of Android's it answers with more than a screen to open or a refusal.
                    val removal = after(name, text, "override fun getAccountRemovalAllowed(response: AccountAuthenticatorResponse, account: Account): Bundle? {")
                    assertTrue("$name: $removal", removal.startsWith(
                        "if (DataRecovery.stops(context, \"Ending the session of the account being removed\")) return removalAllowed() "
                    ))
                }
                else -> throw AssertionError("$tag $name: a new kind of entry; have it ask DataRecovery first, and say here how")
            }
            asked += name
        }
        assertEquals(
            "the entries that ask",
            setOf(
                "account.LoginActivity", "account.CaptchaActivity", "settings.SyncSettingsActivity", "settings.LogViewerActivity",
                "settings.BackupSettingsActivity", "settings.ContactFilterRulesActivity", "settings.ContactFilterRuleEditorActivity",
                "settings.LicencesActivity", "settings.SetupGuideActivity", "account.AuthenticatorService", "contacts.ContactsSyncService", "calendar.CalendarSyncService",
                "contacts.ConflictResolutionReceiver", "calendar.BulkDeletionReceiver", "RemoteDeletionReceiver",
                "calendar.EventConflictReceiver", "calendar.UnsureEmailReceiver", "calendar.NewEventHoldReceiver",
            ),
            asked.map { it.removePrefix("me.proton.sync.") }.toSet(),
        )
        assertEquals("every exception is still an entry", emptySet<String>(), EXCEPTIONS.keys - entries.map { it.second }.toSet())
    }

    @Test
    fun `the authenticators do nothing else that would need the data`() {
        // Every answer they give Android otherwise is a screen to open, which asks, or a refusal.
        for (path in listOf("ProtonAccountAuthenticator.kt", "AddressBookAuthenticatorService.kt")) {
            val text = code(File("src/main/java/me/proton/sync/account/$path"))
            val answers = Regex("override fun (\\w+)\\(").findAll(text).map { it.groupValues[1] }.toSet() - setOf("onCreate", "onBind")
            assertEquals(
                path,
                setOf("addAccount", "editProperties", "confirmCredentials", "getAuthToken", "getAuthTokenLabel", "updateCredentials", "hasFeatures") +
                    (if (path.startsWith("Proton")) setOf("getAccountRemovalAllowed") else emptySet()),
                answers,
            )
        }
    }

    @Test
    fun `every worker ends at once, as a success, so that WorkManager keeps its schedule`() {
        val workers = SETS.flatMap { File("src/$it/java").walkTopDown().filter { f -> f.extension == "kt" } }
            .map { it.name to code(it) }
            .filter { (_, text) -> Regex("\\) : (Worker|CoroutineWorker|ListenableWorker|RxWorker)\\(").containsMatchIn(text) }
        assertEquals(setOf("SyncWorker.kt", "BackupScheduleWorker.kt"), workers.map { it.first }.toSet())
        for ((name, text) in workers) {
            val work = after(name, text, "override fun doWork(): Result {")
            assertTrue("$name: $work", Regex("^if \\(DataRecovery\\.stops\\(applicationContext, \"[A-Za-z ]+\"\\)\\) return Result\\.success\\(\\) ").containsMatchIn(work))
        }
    }

    @Test
    fun `no other component is registered while the app runs, but the screens' callbacks`() {
        // A receiver or an observer registered in code would be a way in no manifest names. What there is: the settings
        // screen's own, gone with the screen, which the recovery screen replaces.
        val all = SETS.flatMap { File("src/$it/java").walkTopDown().filter { f -> f.extension == "kt" } }.associate { it.name to code(it) }
        fun files(call: String) = all.filter { call in it.value }.keys
        assertEquals(emptySet<String>(), files(".registerReceiver("))
        assertEquals(emptySet<String>(), files("JobScheduler"))
        assertEquals(emptySet<String>(), files("AlarmManager"))
    }
}
