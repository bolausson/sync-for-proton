package me.proton.sync.settings

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import me.proton.sync.Plurals
import me.proton.sync.R
import me.proton.sync.SyncLog
import me.proton.sync.backup.PhoneCopyFile.Kind
import me.proton.sync.backup.SafBackupStorage
import me.proton.sync.databinding.ActivityRecoveryBinding
import me.proton.sync.recovery.DataRecovery
import me.proton.sync.recovery.DataRecovery.Reason
import me.proton.sync.recovery.OnlyOnPhone
import me.proton.sync.settings.RecoveryWork.Outcome
import me.proton.sync.settings.RecoveryWork.Task
import java.time.LocalDate

/**
 * The one screen of the recovery state (recovery.DataRecovery, 2.2.10; the owner, 2026-12-21): the app's own data does not
 * open at this start. It says what happened and that no contact and no event is affected, offers a copy of both as files,
 * and, once the key is lost for good, to set up sync again, after a question. While Android's secure storage only does not
 * respond it offers to try again instead. Nothing is decided by closing it: Back leaves the app, and the next start shows
 * it again as long as the data does not open.
 *
 * It says nothing before the data was read once more ([RecoveryWork.cameUp]): the app may have started hours ago, for a
 * sync, when Android's secure storage failed for a moment.
 *
 * Every other screen of the app makes room for it (DataRecovery.showsInsteadOf), and it opens settings itself when the data
 * opened at this start: back from Recents, say, after the app started over.
 */
class RecoveryActivity : AppCompatActivity() {

    private lateinit var binding: ActivityRecoveryBinding
    private val work: RecoveryWork by lazy { RecoveryWork.of(this) }
    private var question: AlertDialog? = null

    private val pickContactsFile = registerForActivityResult(ActivityResultContracts.CreateDocument(SafBackupStorage.VCF_MIME)) { picked(Kind.CONTACTS, it) }
    private val pickEventsFile = registerForActivityResult(ActivityResultContracts.CreateDocument(SafBackupStorage.ICS_MIME)) { picked(Kind.EVENTS, it) }

    private val askForContacts = registerForActivityResult(ActivityResultContracts.RequestPermission()) { answered(Kind.CONTACTS, it) }
    private val askForCalendar = registerForActivityResult(ActivityResultContracts.RequestPermission()) { answered(Kind.EVENTS, it) }

    /**
     * On while something runs: Back then leaves the app but not the screen, which the user finds as it is, to say what was
     * saved, or that nothing was.
     */
    private val staysOpen = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            moveTaskToBack(true)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (!DataRecovery.active) {
            startActivity(Intent(this, SyncSettingsActivity::class.java).addFlags(ALONE))
            finish()
            return
        }
        if (savedInstanceState == null) work.opened()
        binding = ActivityRecoveryBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
        ToolbarTitle.letWrap(binding.toolbar)

        binding.btnTryAgain.setOnClickListener { work.tryAgain() }
        binding.btnSaveContacts.setOnClickListener { save(Kind.CONTACTS) }
        binding.btnSaveEvents.setOnClickListener { save(Kind.EVENTS) }
        binding.btnSetUp.setOnClickListener { askToSetUp() }
        binding.btnSendReport.setOnClickListener { SendReport.start(this) }
        onBackPressedDispatcher.addCallback(this, staysOpen)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { work.state.collect(::show) }
        }
    }

    override fun onStart() {
        super.onStart()
        if (!DataRecovery.active) return
        SyncLog.i(TAG, "The recovery screen is shown: ${DataRecovery.reason}")
        work.cameUp()
    }

    override fun onDestroy() {
        // Not an answer: the dialog goes with the window it belongs to.
        question?.dismiss()
        super.onDestroy()
    }

    /** Draws [state], and the reason as it is now; leaves for a normal start of the app once that opens the data. */
    private fun show(state: RecoveryWork.State) {
        // Not under the save dialog, whose file is still to be written.
        if (DataRecovery.over && state.task == null && !work.picking) {
            DataRecovery.restartApp(this)
            return
        }
        binding.content.isVisible = state.looked
        val reason = DataRecovery.reason
        binding.textReason.setText(
            when (reason) {
                Reason.LOST -> R.string.recovery_text_lost
                Reason.INCOMPLETE -> R.string.recovery_text_incomplete
                else -> R.string.recovery_text_not_answering
            }
        )
        val silent = reason == Reason.NOT_ANSWERING
        binding.textNotAffected.setText(if (silent) R.string.recovery_not_affected_waiting else R.string.recovery_not_affected)
        binding.btnTryAgain.isVisible = silent
        binding.cardSetUp.isVisible = reason == Reason.LOST
        val facts = facts(state, setUp = false)
        binding.textFacts.text = facts
        binding.textFacts.isVisible = facts != null
        // Nothing on the phone to save, nothing to press; and no card where there is neither.
        val unsynced = state.unsynced
        binding.btnSaveContacts.isVisible = unsynced?.noContacts != true
        binding.btnSaveEvents.isVisible = unsynced?.noEvents != true
        binding.cardCopy.isVisible = binding.btnSaveContacts.isVisible || binding.btnSaveEvents.isVisible
        showLine(binding.textSavedContacts, state.contacts, saving = state.task == Task.SAVING_CONTACTS, R.plurals.backup_count_contacts)
        showLine(binding.textSavedEvents, state.events, saving = state.task == Task.SAVING_EVENTS, R.plurals.backup_count_events)
        val idle = state.task == null
        for (button in listOf(binding.btnTryAgain, binding.btnSaveContacts, binding.btnSaveEvents)) enable(button, idle)
        // Its question says what is not on Proton yet, so it waits for the first count.
        enable(binding.btnSetUp, idle && state.counted)
        binding.progress.visibility = if (idle && state.counted) View.INVISIBLE else View.VISIBLE
        staysOpen.isEnabled = !idle
        if (state.stillSilent) {
            work.silenceShown()
            AppDialogBuilder.showMessage(this, R.string.recovery_text_not_answering)
        }
    }

    /** A button that waits is dimmed: the app's button styles have one colour for both. */
    private fun enable(button: View, enabled: Boolean) {
        button.isEnabled = enabled
        button.alpha = if (enabled) 1f else 0.5f
    }

    /** What is known of this phone and Proton ([OnlyOnPhone.says]), or null when nothing is, as it was not counted yet. */
    private fun facts(state: RecoveryWork.State, setUp: Boolean): String? {
        val unsynced = state.unsynced ?: return null
        val counts = listOf(R.plurals.backup_count_contacts to unsynced.contacts, R.plurals.backup_count_events to unsynced.events)
            // A number stays on one line with what it counts.
            .mapNotNull { (what, n) -> if (n == null || n == 0) null else Plurals.text(this, what, n, n).replace(' ', '\u00A0') }
        return OnlyOnPhone.says(unsynced, setUp).joinToString(" ") { sentence ->
            if (sentence == R.string.recovery_not_on_proton) getString(sentence, counts.joinToString(", ")) else getString(sentence)
        }
    }

    /** What came of saving, under its button: how many are in the file and how many are not, or why there is none. */
    private fun showLine(line: TextView, outcome: Outcome?, saving: Boolean, count: Int) {
        fun counted(n: Int) = Plurals.text(this, count, n, n)
        val text = if (saving) getString(R.string.recovery_saving) else when (outcome) {
            null -> null
            is Outcome.Saved -> outcome.copy.let { copy ->
                listOfNotNull(
                    if (copy.written > 0 || copy.failed == 0) getString(R.string.recovery_saved, counted(copy.written)) else null,
                    if (copy.failed > 0) getString(R.string.recovery_not_saved, counted(copy.failed)) else null,
                    if (copy.tooLargeForProton) getString(R.string.recovery_too_large) else null,
                ).joinToString(" ")
            }
            is Outcome.Failed -> getString(R.string.toast_export_failed, outcome.reason)
            Outcome.Unfinished -> getString(R.string.recovery_unfinished)
            Outcome.NotAllowed -> getString(R.string.recovery_no_permission)
        }
        line.isVisible = text != null
        // Set once per outcome, on a line that shows: TalkBack reads it out each time it is set.
        if (line.text.toString() != text.orEmpty()) line.text = text
    }

    /** "Save contacts" or "Save events": the save dialog, once the app may read them, which it asks for first where it may not. */
    private fun save(kind: Kind) {
        val permission = if (kind == Kind.CONTACTS) Manifest.permission.READ_CONTACTS else Manifest.permission.READ_CALENDAR
        if (checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) pick(kind)
        else (if (kind == Kind.CONTACTS) askForContacts else askForCalendar).launch(permission)
    }

    private fun answered(kind: Kind, allowed: Boolean) {
        SyncLog.i(TAG, "The user ${if (allowed) "lets the app" else "does not let the app"} read the ${kind.key}")
        work.answered(kind, allowed)
        if (allowed) pick(kind)
    }

    /** Opens the system's save dialog with a name that says what the file holds and of which day. */
    private fun pick(kind: Kind) {
        if (!work.pick()) return
        val name = "sync-for-proton-${kind.key}-${LocalDate.now()}"
        val opened = if (kind == Kind.CONTACTS) FileDialogs.open(this, pickContactsFile, "$name.vcf") else FileDialogs.open(this, pickEventsFile, "$name.ics")
        if (!opened) work.picked()
    }

    /** The save dialog is closed. No [file]: the user cancelled it, which is no error, and nothing is there to remove. */
    private fun picked(kind: Kind, file: Uri?) {
        work.picked()
        if (file != null) work.save(kind, file) else show(work.state.value)
    }

    /** "Sign in again?", with what is not on Proton yet and what becomes of it. */
    private fun askToSetUp() {
        question = AppDialogBuilder(this)
            .setTitle(R.string.recovery_setup_question)
            .setMessage(facts(work.state.value, setUp = true) ?: getString(R.string.recovery_setup_text))
            .setPositiveButton(R.string.recovery_setup_button) { _, _ -> work.startOver() }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    companion object {
        private const val TAG = "DataRecovery"

        /** Into the app's own task and alone there, so that Back leaves the app instead of coming to a screen below. */
        private const val ALONE = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK

        fun intent(context: Context): Intent = Intent(context, RecoveryActivity::class.java).addFlags(ALONE)
    }
}
