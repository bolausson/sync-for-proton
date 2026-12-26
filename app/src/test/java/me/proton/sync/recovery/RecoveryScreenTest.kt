package me.proton.sync.recovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * The recovery screen (settings.RecoveryActivity, 2.2.10): calm, readable at any font size and with TalkBack, and nothing on
 * it decides anything without the user's word.
 */
class RecoveryScreenTest {

    private val ns = "http://schemas.android.com/apk/res/android"
    private val app = "http://schemas.android.com/apk/res-auto"

    private val views: List<Element> = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder()
        .parse(File("src/main/res/layout/activity_recovery.xml")).getElementsByTagName("*")
        .let { list -> (0 until list.length).map { list.item(it) as Element } }

    private fun Element.android(name: String): String = getAttributeNS(ns, name)
    private fun view(id: String) = views.single { it.android("id") == "@+id/$id" }

    private fun activity() = squash(source("settings/RecoveryActivity.kt"))
    private fun source(path: String) = File("src/main/java/me/proton/sync/$path").readText().replace("\r\n", "\n")
    private fun squash(text: String) = text.replace(Regex("(?s)/\\*.*?\\*/"), " ").replace(Regex("(?m)(^|\\s)//.*$"), " ").replace(Regex("\\s+"), " ")

    @Test
    fun `every text wraps and nothing cuts it`() {
        val texts = views.filter { it.tagName == "TextView" || it.tagName.endsWith(".MaterialButton") }
        assertTrue("${texts.size} texts", texts.size >= 13)
        for (text in texts) {
            val name = text.android("id").ifEmpty { text.android("text") }
            assertEquals(name, "wrap_content", text.android("layout_height"))
            for (limit in listOf("maxLines", "lines", "singleLine", "ellipsize", "maxHeight", "height")) assertEquals("$name $limit", "", text.android(limit))
            // Beside the amber mark the headline takes what is left; everything else has the whole width.
            val beside = (text.parentNode as Element).android("orientation") == "horizontal"
            assertEquals(name, if (beside) "0dp" else if (name == "@+id/btn_send_report") "wrap_content" else "match_parent", text.android("layout_width"))
            if (beside) assertEquals(name, "1", text.android("layout_weight"))
        }
        // The only fixed sizes are the mark's.
        val fixed = views.filter { it.android("layout_height").endsWith("dp") }.map { it.tagName.substringAfterLast('.') }
        assertEquals(listOf("MaterialCardView", "ImageView"), fixed)
        assertTrue("it scrolls", views.any { it.tagName == "androidx.core.widget.NestedScrollView" })
    }

    @Test
    fun `it is calm, with one amber mark and one filled button at a time`() {
        val xml = File("src/main/res/layout/activity_recovery.xml").readText()
        assertFalse(xml.contains("sfp_danger") || xml.contains("Button.Danger") || xml.contains("#FF"))
        assertEquals(1, Regex("@color/sfp_warn\"").findAll(xml).count())
        val filled = views.filter { it.getAttribute("style") == "@style/Widget.SyncForProton.Button" }.map { it.android("id") }
        assertEquals(listOf("@+id/btn_try_again", "@+id/btn_set_up"), filled)
        // Try again while the Keystore does not answer, Sign in again once the key is lost: never both, and neither for an app
        // that lacks a part, which only installing it again helps. Each reason has its own text.
        val show = show()
        assertTrue(show, show.contains("val silent = reason == Reason.NOT_ANSWERING"))
        assertTrue(show, show.contains("binding.btnTryAgain.isVisible = silent binding.cardSetUp.isVisible = reason == Reason.LOST"))
        assertTrue(show, show.contains(
            "Reason.LOST -> R.string.recovery_text_lost Reason.INCOMPLETE -> R.string.recovery_text_incomplete else -> R.string.recovery_text_not_answering"
        ))
        // Nothing is to be decided while the Keystore does not answer: sync goes on by itself.
        assertTrue(show, show.contains("setText(if (silent) R.string.recovery_not_affected_waiting else R.string.recovery_not_affected)"))
    }

    private fun show() = activity().substringAfter("private fun show(").substringBefore("private fun enable(")

    @Test
    fun `TalkBack finds three headings, skips the icon and reads out what was saved`() {
        assertEquals(
            listOf("@string/recovery_title", "@string/recovery_copy_title", "@string/recovery_setup_title"),
            views.filter { it.android("accessibilityHeading") == "true" }.map { it.android("text") },
        )
        assertEquals(listOf("no"), views.filter { it.tagName == "ImageView" }.map { it.android("importantForAccessibility") })
        for (id in listOf("text_saved_contacts", "text_saved_events")) assertEquals("polite", view(id).android("accessibilityLiveRegion"))
    }

    @Test
    fun `starting over asks first, and closing the screen decides nothing`() {
        val activity = activity()
        assertTrue(activity.contains("binding.btnSetUp.setOnClickListener { askToSetUp() }"))
        assertTrue(activity.contains(".setPositiveButton(R.string.recovery_setup_button) { _, _ -> work.startOver() } .setNegativeButton(R.string.btn_cancel, null)"))
        assertEquals("one place starts over", 1, Regex("startOver\\(").findAll(activity).count())
        val work = squash(source("settings/RecoveryWork.kt"))
        assertEquals(1, Regex("StartOver\\.run\\(").findAll(work).count())
        val callers = File("src").walkTopDown().filter { it.extension == "kt" && "/test/" !in it.path.replace('\\', '/') && "StartOver.run(" in it.readText() }
            .map { it.name }.toSet()
        assertEquals(setOf("RecoveryWork.kt"), callers)
        // Not cut short by the screen closing: it runs in a scope of its own, which nothing cancels.
        assertTrue(work.contains("private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)"))
        assertFalse(work.contains("viewModelScope") || work.contains("ViewModel") || work.contains(".cancel("))
        // Alone in the app's task, so Back leaves the app. While something runs it does that too, but the screen stays as it
        // is behind it, to say what came of it.
        assertTrue(activity.contains("private const val ALONE = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK"))
        assertTrue(activity.contains("Intent(context, RecoveryActivity::class.java).addFlags(ALONE)"))
        assertTrue(activity.contains("object : OnBackPressedCallback(false) { override fun handleOnBackPressed() { moveTaskToBack(true) } }"))
        assertTrue(activity.contains("onBackPressedDispatcher.addCallback(this, staysOpen)") && activity.contains("staysOpen.isEnabled = !idle"))
        assertEquals("nothing else handles Back", 1, Regex("OnBackPressedCallback\\(").findAll(activity).count())
    }

    @Test
    fun `a copy goes into the file the user picked, off the main thread, and cancelling the save dialog does nothing`() {
        val activity = activity()
        for ((what, mime, kind) in listOf(Triple("Contacts", "VCF_MIME", "CONTACTS"), Triple("Events", "ICS_MIME", "EVENTS"))) {
            assertTrue(what, activity.contains(
                "private val pick${what}File = registerForActivityResult(ActivityResultContracts.CreateDocument(SafBackupStorage.$mime)) { picked(Kind.$kind, it) }"
            ))
            assertTrue(what, activity.contains("binding.btnSave$what.setOnClickListener { save(Kind.$kind) }"))
        }
        assertTrue(activity.contains("private fun picked(kind: Kind, file: Uri?) { work.picked() if (file != null) work.save(kind, file) else show(work.state.value) }"))
        assertTrue(activity.contains("val name = \"sync-for-proton-\${kind.key}-\${LocalDate.now()}\""))
        assertTrue(activity.contains(
            "val opened = if (kind == Kind.CONTACTS) FileDialogs.open(this, pickContactsFile, \"\$name.vcf\") " +
                "else FileDialogs.open(this, pickEventsFile, \"\$name.ics\") if (!opened) work.picked()"
        ))
        // One save dialog at a time: the file of a second one would be made and never written.
        assertTrue(activity.contains("private fun pick(kind: Kind) { if (!work.pick()) return "))
        val work = work()
        assertTrue(work.contains("fun pick(): Boolean { if (picking || states.value.task != null) return false"))
        // In the background scope, through the one place that keeps a good copy and removes what is none, the earlier line gone.
        val save = work.substringAfter("fun save(kind: Kind, file: Uri) = ").substringBefore("fun answered(")
        assertTrue(save, save.startsWith("run(if (kind == Kind.CONTACTS) Task.SAVING_CONTACTS else Task.SAVING_EVENTS, waits = true) { came(kind, null) came( kind, try { " +
            "Outcome.Saved(PhoneCopyFile.save(app, file, kind)) } catch (e: Exception) {"))
        val opens = File("src/main/java/me/proton/sync").walkTopDown().filter { it.extension == "kt" && ("settings" in it.path || "recovery" in it.path) }
            .filter { "openOutputStream(" in it.readText() }.map { it.name }.toSet()
        assertEquals("no other way into a picked file", emptySet<String>(), opens)
    }

    private fun work() = squash(source("settings/RecoveryWork.kt"))

    @Test
    fun `it asks for the permission before the save dialog, and offers no file with nothing in it`() {
        val activity = activity()
        assertTrue(activity.contains(
            "if (checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) pick(kind) " +
                "else (if (kind == Kind.CONTACTS) askForContacts else askForCalendar).launch(permission)"
        ))
        assertTrue(activity.contains("if (kind == Kind.CONTACTS) Manifest.permission.READ_CONTACTS else Manifest.permission.READ_CALENDAR"))
        for ((what, kind) in listOf("Contacts" to "CONTACTS", "Calendar" to "EVENTS")) {
            assertTrue(activity.contains("askFor$what = registerForActivityResult(ActivityResultContracts.RequestPermission()) { answered(Kind.$kind, it) }"))
        }
        assertTrue(activity.contains("work.answered(kind, allowed) if (allowed) pick(kind)"))
        assertTrue(work().contains("came(kind, if (allowed) null else Outcome.NotAllowed) if (allowed) count()"))
        val show = show()
        assertTrue(show, show.contains(
            "binding.btnSaveContacts.isVisible = unsynced?.noContacts != true binding.btnSaveEvents.isVisible = unsynced?.noEvents != true " +
                "binding.cardCopy.isVisible = binding.btnSaveContacts.isVisible || binding.btnSaveEvents.isVisible"
        ))
    }

    @Test
    fun `the screen shows that it works, and asks nothing before it knows what is not on Proton`() {
        val show = show()
        assertTrue(show, show.contains(
            "val idle = state.task == null for (button in listOf(binding.btnTryAgain, binding.btnSaveContacts, binding.btnSaveEvents)) enable(button, idle) " +
                "enable(binding.btnSetUp, idle && state.counted) " +
                "binding.progress.visibility = if (idle && state.counted) View.INVISIBLE else View.VISIBLE"
        ))
        // A button that waits looks it, and the line under it says what runs, which TalkBack reads.
        val activity = activity()
        // Through its style's colours alone since 2.3.3: dimmed on top of them it could hardly be read.
        assertTrue(activity.contains("button.isEnabled = enabled }"))
        assertFalse(activity.contains("button.alpha"))
        for (color in listOf("sfp_button_fill", "sfp_button_soft_fill", "sfp_button_ghost_text")) {
            assertTrue(color, java.io.File("src/main/res/color/$color.xml").readText().contains("android:state_enabled=\"false\""))
        }
        for ((what, task) in listOf("Contacts" to "CONTACTS", "Events" to "EVENTS")) {
            assertTrue(show, show.contains("showLine(binding.textSaved$what, state.${what.lowercase()}, saving = state.task == Task.SAVING_$task, R.plurals.backup_count_${what.lowercase()})"))
        }
        assertTrue(activity.contains("val text = if (saving) getString(R.string.recovery_saving) else when (outcome) {"))
        // The count always ends: unsynced() throws nothing.
        assertTrue(work().contains(
            "private fun count() { background.launch { val unsynced = PhoneCopyWriter(app).unsynced() " +
                "states.update { it.copy(counted = true, unsynced = unsynced) } } }"
        ))
        // The line on the screen and the question say it with the same words, and the question falls back to the card's.
        assertTrue(activity.contains("return OnlyOnPhone.says(unsynced, setUp).joinToString(\" \") { sentence ->"))
        assertTrue(activity.contains("val facts = facts(state, setUp = false) binding.textFacts.text = facts binding.textFacts.isVisible = facts != null"))
        assertTrue(activity.contains(".setMessage(facts(work.state.value, setUp = true) ?: getString(R.string.recovery_setup_text))"))
        // Only what there is some of is counted: no "0 contacts". A number stays on one line with its word.
        assertTrue(activity.contains(".mapNotNull { (what, n) -> if (n == null || n == 0) null else Plurals.text(this, what, n, n).replace(' ', '\\u00A0') }"))
    }

    @Test
    fun `what came of a copy stays under its button until the next try, a failure too`() {
        val activity = activity()
        val line = activity.substringAfter("private fun showLine(").substringBefore("private fun save(kind: Kind)")
        for (text in listOf(
            "getString(R.string.recovery_saved, counted(copy.written))", "getString(R.string.recovery_not_saved, counted(copy.failed))",
            "if (copy.tooLargeForProton) getString(R.string.recovery_too_large) else null",
            "is Outcome.Failed -> getString(R.string.toast_export_failed, outcome.reason)",
            "Outcome.Unfinished -> getString(R.string.recovery_unfinished)", "Outcome.NotAllowed -> getString(R.string.recovery_no_permission)",
        )) assertTrue("$text: $line", line.contains(text))
        val work = work()
        assertTrue(work.contains("Outcome.Failed(e.message ?: e.javaClass.simpleName)"))
        // One Android ended the app over is said as the screen comes up again.
        assertTrue(work.contains(
            "PhoneCopyFile.unfinished(app).let { cut -> State(contacts = Outcome.Unfinished.takeIf { Kind.CONTACTS in cut }, " +
                "events = Outcome.Unfinished.takeIf { Kind.EVENTS in cut }) }"
        ))
        // Kept for the process, over a rotation and for a second screen, which shows the one task there is.
        assertTrue(activity.contains("private val work: RecoveryWork by lazy { RecoveryWork.of(this) }"))
        assertTrue(work.contains("class RecoveryWork private constructor(private val app: Application) {"))
        assertTrue(work.contains(
            "synchronized(lock) { if (states.value.task != null) { if (waits) next = job return } states.update { it.copy(task = task) } } start(job)"
        ))
    }

    @Test
    fun `it reads the data once more before it says anything`() {
        // The app may have started for a sync hours ago, when Android's secure storage failed for a moment.
        val activity = activity()
        assertTrue(activity.substringAfter("override fun onStart() {").substringBefore("override fun onDestroy()").contains("work.cameUp()"))
        assertTrue(show(), show().contains("binding.content.isVisible = state.looked"))
        assertEquals("gone", view("content").android("visibility"))
        // A new screen shows nothing until then; one made again after a rotation keeps what it showed.
        assertTrue(activity.contains("if (savedInstanceState == null) work.opened()"))
        assertTrue(work().contains("fun opened() { picked() if (states.value.task == null) states.update { it.copy(looked = false) } }"))
        val came = work().substringAfter("fun cameUp() {").substringBefore("private fun look()")
        // Not under the save dialog, nor beside a copy that is still written; and always for a screen that shows nothing yet.
        assertTrue(came, came.contains(
            "if (picking || now.task != null || (now.looked && SystemClock.elapsedRealtime() - FRESH_MS < lookedAt)) return count()"
        ))
        assertTrue(came, came.contains(
            "run(Task.LOOKING) { val found = look() states.update { it.copy(looked = found != null) } if (found != null) count() }"
        ))
    }

    @Test
    fun `it leaves for settings when the data opened at this start, and starts the app again once it opens`() {
        val activity = activity()
        val onCreate = activity.substringAfter("override fun onCreate(savedInstanceState: Bundle?) {")
        val forward = onCreate.indexOf("super.onCreate(savedInstanceState) if (!DataRecovery.active) { " +
            "startActivity(Intent(this, SyncSettingsActivity::class.java).addFlags(ALONE)) finish() return }")
        assertTrue(onCreate, forward in 0 until onCreate.indexOf("binding = "))
        // Never under a copy, of this screen or one before it, nor under the save dialog.
        assertTrue(activity.contains("if (DataRecovery.over && state.task == null && !work.picking) { DataRecovery.restartApp(this) return }"))
        val restart = squash(source("recovery/DataRecovery.kt")).substringAfter("fun restartApp(screen: Activity) {").substringBefore(" } ")
        assertTrue(restart, restart.endsWith(
            "val start = Intent.makeRestartActivityTask(ComponentName(screen, SyncSettingsActivity::class.java)).putExtra(EXTRA_SIGN_IN, startedOver) " +
                "screen.startActivity(start) Process.killProcess(Process.myPid())"
        ))
    }

    /**
     * The owner's test on a phone (2026-12-21): after the button the app came back with its list of accounts, where he had expected
     * the sign-in, under an overview that said nothing had been copied to the phone yet, with 525 contacts on it.
     */
    @Test
    fun `starting over leads to the sign-in, and the overview says what is true meanwhile`() {
        // Only when something was given up: the next start is a normal one when the data opens again after all.
        val over = squash(source("recovery/StartOver.kt"))
        assertTrue(over.contains("DataRecovery.look(context).also { if (it == null) DataRecovery.startedOver()"))
        assertEquals("said in one place", 1, Regex("""DataRecovery\.startedOver\(\)""").findAll(over).count())
        // Its "any file" type has the marks of a comment.
        val settings = squash(source("settings/SyncSettingsActivity.kt").replace("*/*", "any"))
        val onCreate = settings.substringAfter("override fun onCreate(savedInstanceState: Bundle?) {").substringBefore(" private fun repairInventedNames(")
        // Once, never on a screen Android restored or opened from Recents with its old intent, and with no start-up dialog in front.
        assertTrue(onCreate.contains(
            "val signsIn = intent.getBooleanExtra(DataRecovery.EXTRA_SIGN_IN, false) && savedInstanceState == null && " +
                "intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0"
        ))
        assertTrue(onCreate.contains("if (batteryDialogShown || openedForNewEventHold || signsIn || fromGuide) return@post"))
        assertTrue(onCreate.contains("batteryDialogShown = if (openedForNewEventHold || signsIn || fromGuide) false else requestBatteryOptimizationIfNeeded()"))
        // The first card that asks for a sign-in, through its own button, once the cards are there.
        val cards = onCreate.indexOf("buildAccountCards() ")
        val opens = onCreate.indexOf("if (signsIn) accountCardHandles.firstOrNull { signInNeeded(it.parentAccount) }?.binding?.btnReauth?.performClick()")
        assertTrue(onCreate, cards in 0 until opens)
        val waiting = settings.substringAfter("if (awaitingFirstSync) { when {").substringBefore("return }")
        val signIn = waiting.indexOf("accounts.any(::signInNeeded) -> showHeroWarning(R.string.sfp_hero_warn, R.string.sfp_hero_subtitle_warn)")
        val fresh = waiting.indexOf("accounts.any { StartOver.isFresh(prefs, it.name) } -> showHeroWarning(R.string.sfp_hero_awaiting_first_sync, null)")
        val first = waiting.indexOf("else -> showHeroWarning(R.string.sfp_hero_awaiting_first_sync, R.string.sfp_hero_subtitle_awaiting_first_sync)")
        assertTrue(waiting, signIn >= 0 && signIn < fresh && fresh < first)
        // The line that is left out comes back with the next state that has one.
        assertEquals(2, Regex("binding\\.heroSubtitle\\.visibility = ").findAll(settings).count())
    }

    @Test
    fun `the texts are plain sentences`() {
        val strings = File("src/main/res/values/strings.xml").readText()
        val block = strings.substringAfter("RECOVERY SCREEN (2.2.10), begin").substringBefore("RECOVERY SCREEN (2.2.10), end")
        val texts = Regex("<string name=\"(recovery_\\w+)\">(.*?)</string>").findAll(block).associate { it.groupValues[1] to it.groupValues[2] }
        assertEquals(28, texts.size)
        assertEquals("all of them stand in that block", texts.size, Regex("<string name=\"recovery_").findAll(strings).count())
        for ((name, text) in texts) {
            assertFalse("$name: $text", text.contains('!') || text.contains(Char(0x2014)) || text.contains(Char(0x2013)))
            // Sentence case, but for Proton and Android.
            val capitals = text.split(Regex("[.?!:] ")).flatMap { it.split(' ').drop(1) }.filter { it.first().isUpperCase() }
            assertEquals(name, emptyList<String>(), capitals.map { it.trim(',', '.') }.filter { it !in setOf("Proton", "Android", "Android\\'s", "Contacts") })
        }
        // Every text is shown, on the screen or in its notification.
        val used = File("src/main").walkTopDown().filter { it.isFile && (it.extension == "kt" || it.path.contains("layout")) }.joinToString(" ") { it.readText() }
        for (name in texts.keys) assertTrue(name, Regex("(R\\.string\\.|@string/)$name\\b").containsMatchIn(used))
    }
}
