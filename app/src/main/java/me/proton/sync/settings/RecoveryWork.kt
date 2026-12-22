package me.proton.sync.settings

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import me.proton.sync.SyncLog
import me.proton.sync.backup.PhoneCopyFile
import me.proton.sync.backup.PhoneCopyFile.Kind
import me.proton.sync.backup.PhoneCopyWriter
import me.proton.sync.recovery.DataRecovery
import me.proton.sync.recovery.RecoveryNotice
import me.proton.sync.recovery.StartOver

/**
 * What the recovery screen ([RecoveryActivity], 2.2.10) does off the main thread, one thing at a time, and what came of it.
 * One for the whole process ([of]), as the state it is for lasts as long: kept over a rotation, and a screen opened anew
 * while the one before it still saves a copy shows that copy running, and starts nothing beside it. It goes on when the
 * screen closes, as long as Android lets the app live; a copy cut short with it is removed at the next start and said to be
 * none (PhoneCopyFile). It works without the sync database and the sessions, which do not open.
 */
internal class RecoveryWork private constructor(private val app: Application) {

    /** What is running; the screen's buttons wait for it. */
    enum class Task { SAVING_CONTACTS, SAVING_EVENTS, LOOKING, STARTING_OVER }

    /** What came of saving the contacts, or the events. It stays on the screen, under their button, until the next try. */
    sealed interface Outcome {
        class Saved(val copy: PhoneCopyFile.Saved) : Outcome

        /** There is no copy, for [reason]: a text of Android's, which can name the file, the user's own. */
        class Failed(val reason: String) : Outcome

        /** Android ended the app over it: there is no copy. */
        object Unfinished : Outcome

        /** The user did not let the app read them. */
        object NotAllowed : Outcome
    }

    /**
     * [looked]: whether the data was read again as the screen came up, so that it shows no reason that has passed.
     * [counted]: whether the phone was asked for [unsynced] since the app started. [stillSilent]: "Try again" changed nothing, to be said
     * once. The reason the data does not open is DataRecovery's own.
     */
    data class State(
        val task: Task? = null,
        val looked: Boolean = false,
        val counted: Boolean = false,
        val unsynced: PhoneCopyWriter.Unsynced? = null,
        val contacts: Outcome? = null,
        val events: Outcome? = null,
        val stillSilent: Boolean = false,
    )

    private val states = MutableStateFlow(
        PhoneCopyFile.unfinished(app).let { cut ->
            State(contacts = Outcome.Unfinished.takeIf { Kind.CONTACTS in cut }, events = Outcome.Unfinished.takeIf { Kind.EVENTS in cut })
        }
    )
    val state: StateFlow<State> = states.asStateFlow()

    /** Not a screen's own scope, which ends with it. */
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * The system's save dialog is open for a copy: a second tap opens no second one, whose file nothing would write, and
     * no sync ends the app under it (DataRecovery.working). Main thread only.
     */
    var picking = false
        private set

    /** Whether the save dialog may open now; it counts as open then, until [picked]. */
    fun pick(): Boolean {
        if (picking || states.value.task != null) return false
        picking = true
        DataRecovery.working(begins = true)
        return true
    }

    /** The save dialog is gone, whatever came of it. Nothing where none was open. */
    fun picked() {
        if (!picking) return
        picking = false
        DataRecovery.working(begins = false)
    }

    /** When the data was last read for the screen (ms since the phone's start). */
    @Volatile
    private var lookedAt = Long.MIN_VALUE

    /**
     * A new screen, not one made again after a rotation: it has no save dialog open, as one of the screen before it went
     * with that, and it says nothing before the data was read once more ([cameUp]), unless a task still runs.
     */
    fun opened() {
        picked()
        if (states.value.task == null) states.update { it.copy(looked = false) }
    }

    /**
     * The screen came up: reads the data once more, as the reason found when the app started, for a sync hours ago maybe,
     * may have passed since; then counts what is not on Proton yet, as the user may have changed something meanwhile. The
     * count alone where the data was read moments ago (a rotation, back from another app), beside a running task, or for a
     * screen that comes back from the save dialog, whose file is written next.
     */
    fun cameUp() {
        val now = states.value
        if (picking || now.task != null || (now.looked && SystemClock.elapsedRealtime() - FRESH_MS < lookedAt)) return count()
        run(Task.LOOKING) {
            val found = look()
            // Nothing found: the app starts normally next, and the screen has nothing to say.
            states.update { it.copy(looked = found != null) }
            if (found != null) count()
        }
    }

    /** [DataRecovery.look] for the screen, which shows what it finds: nothing the user has to be told of besides. */
    private fun look(): DataRecovery.Reason? = DataRecovery.look(app).also {
        lookedAt = SystemClock.elapsedRealtime()
        if (it != null) RecoveryNotice.seen(app, it)
    }

    /** Counts what is not on Proton yet. It throws nothing, and logs what it counted. */
    private fun count() {
        background.launch {
            val unsynced = PhoneCopyWriter(app).unsynced()
            states.update { it.copy(counted = true, unsynced = unsynced) }
        }
    }

    /**
     * Saves the contacts as a .vcf, or the events as an .ics, into the [file] the user picked; after what is still running,
     * the look of a screen Android made anew under the save dialog, or the file would stay as the dialog made it, empty.
     */
    fun save(kind: Kind, file: Uri) = run(if (kind == Kind.CONTACTS) Task.SAVING_CONTACTS else Task.SAVING_EVENTS, waits = true) {
        // The line of an earlier copy goes first: this one may take the place of its file, and may fail.
        came(kind, null)
        came(
            kind,
            try {
                // The writer logs what it wrote.
                Outcome.Saved(PhoneCopyFile.save(app, file, kind))
            } catch (e: Exception) {
                SyncLog.w(TAG, "Saving the ${kind.key} failed: ${e.javaClass.simpleName}")
                Outcome.Failed(e.message ?: e.javaClass.simpleName)
            }
        )
    }

    /** The user answered whether the app may read the contacts or the calendar: counted anew where it may now. */
    fun answered(kind: Kind, allowed: Boolean) {
        came(kind, if (allowed) null else Outcome.NotAllowed)
        if (allowed) count()
    }

    private fun came(kind: Kind, outcome: Outcome?) =
        states.update { if (kind == Kind.CONTACTS) it.copy(contacts = outcome) else it.copy(events = outcome) }

    /** "Try again": reads the data's passphrase once more. Still nothing: the user is told so, and what to do. */
    fun tryAgain() = run(Task.LOOKING) {
        val before = DataRecovery.reason
        val now = look()
        SyncLog.i(TAG, "Try again: ${now ?: "the data opens"}")
        if (now == DataRecovery.Reason.NOT_ANSWERING && now == before) states.update { it.copy(stillSilent = true) }
    }

    /** "Sign in again", confirmed. When it could not be done, the screen shows why: DataRecovery's reason has changed. */
    fun startOver() = run(Task.STARTING_OVER) { StartOver.run(app)?.let { RecoveryNotice.seen(app, it) } }

    /** That nothing has changed was said. */
    fun silenceShown() = states.update { it.copy(stillSilent = false) }

    private class Job(val task: Task, val work: suspend () -> Unit)

    private val lock = Any()

    /** What runs once the present task is done. */
    private var next: Job? = null

    /**
     * Runs [work] as [task], unless another is still running; with [waits], after that. The state changes when it ends,
     * whatever came of it, straight to the next where one waits, so that nothing ends the app in between.
     */
    private fun run(task: Task, waits: Boolean = false, work: suspend () -> Unit) {
        val job = Job(task, work)
        synchronized(lock) {
            if (states.value.task != null) {
                if (waits) next = job
                return
            }
            states.update { it.copy(task = task) }
        }
        start(job)
    }

    private fun start(job: Job) {
        DataRecovery.working(begins = true)
        background.launch {
            try {
                job.work()
            } finally {
                val following = synchronized(lock) {
                    next.also { waiting ->
                        next = null
                        states.update { it.copy(task = waiting?.task) }
                    }
                }
                if (following != null) start(following)
                DataRecovery.working(begins = false)
            }
        }
    }

    companion object {
        private const val TAG = "DataRecovery"

        /** How long a look at the data counts for the screen: longer than a rotation, shorter than a visit elsewhere. */
        private const val FRESH_MS = 30_000L

        @Volatile
        private var instance: RecoveryWork? = null

        /** The process's one, made in the recovery state only, by its screen. */
        fun of(context: Context): RecoveryWork = instance ?: synchronized(this) {
            instance ?: RecoveryWork(context.applicationContext as Application).also { instance = it }
        }
    }
}
