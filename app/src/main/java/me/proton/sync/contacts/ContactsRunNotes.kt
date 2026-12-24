package me.proton.sync.contacts

import me.proton.sync.api.models.ContactMeta
import me.proton.sync.db.entities.ContactSyncEntity

/**
 * What one contacts sync keeps for its own later steps (2.2.10, round 10): Proton's contacts as its header pass read them
 * ([listed]), and the edits the user makes on the phone while it runs.
 *
 * Those were lost through 2.2.9, silently, wherever a sync takes time over a contact:
 *  - while its upload ran. The card is built from the phone's rows, then come the read of Proton's copy and the update (a
 *    new contact waits for up to nine others and their one call); once Proton had taken it, the DIRTY flag was cleared
 *    whatever had happened to the rows meanwhile. An edit saved in between stayed on the phone alone, and Proton's next
 *    change of the contact replaced it;
 *  - while its download was fetched, seconds to minutes after the header pass read which contacts hold an unsent edit: the
 *    row had been clean then, so Proton's version was written over the edit;
 *  - while its download was finished, its photo stored above all, and, in a Remote to Local full re-sync, in the minutes
 *    until the rest of the address book was down: its flag was cleared with the ones the provider sets for a download.
 * Such an edit now stays pending. The upload compares the contact's rows with the ones it sent once Proton took them
 * (PhoneCopyStore.settle), the download looks at the row again before it writes and compares it once it is done
 * (settleDownload), and so does the re-sync's settle; what they found is noted here ([foundEdited], [sending],
 * [downloaded]).
 *
 * The adapter holds one at a time (ContactsSyncAdapter.runNotes), from the header pass to the end of the run. Pure.
 */
internal class ContactsRunNotes(
    private val listed: List<ContactMeta>,
    /** The contacts changed on both sides that wait for the user's answer (Proton ids; [askedAbout]). */
    private val asked: Set<String> = emptySet(),
    /** The contacts recorded ahead of Proton's time (Proton ids), each with whether it is fetched for that alone. */
    private val ahead: Map<String, Boolean> = emptyMap(),
) {

    /** How many contacts Proton listed for this run. */
    val listedCount: Int get() = listed.size

    /** Proton's modify time of each contact this run listed. */
    private val times: Map<String, Long> by lazy { listed.associate { it.id to it.modifyTime } }

    /** The contacts (Proton ids) this run writes for the name mode's sake (ContactNameMode). */
    var nameLayout: Set<String> = emptySet()

    /**
     * Whether contact [meta], fetched for this run and recorded as [mapping], has a row on the phone with the copy Proton has: no
     * more than its groups, and its name where that is owed to it ([owesName]), is to be written then. One recorded later than Proton
     * has it ([recordedLater]) counts once its card settled that record.
     */
    fun copyUnchanged(meta: ContactMeta, mapping: ContactSyncEntity): Boolean =
        mapping.androidRawContactId != null && mapping.lastModified == meta.modifyTime

    /** Whether the name mode or the name repair owes contact [meta], recorded as [mapping], its name on the phone. */
    fun owesName(meta: ContactMeta, mapping: ContactSyncEntity): Boolean =
        meta.id in nameLayout || mapping.serverLabels == ContactNameRepair.STALE_NAME

    /**
     * Whether contact [meta] is recorded ([mapping]) at a later time than Proton has it: by the phone's clock, as uploads up to 2.2.9
     * did, mostly a second or two. By more than a minute it is [recordedAhead], and fetched for that; by less it is taken for current,
     * but fetched for another reason its card settles the record too (ContactsSyncAdapter.lookAgain, 2.2.13, B-125): written anew as
     * a whole, just the contacts edited under 2.2.9 lost what that version never sent of them.
     */
    fun recordedLater(meta: ContactMeta, mapping: ContactSyncEntity): Boolean =
        recordedAhead(meta.id) || mapping.androidRawContactId != null && meta.modifyTime > 0 && mapping.lastModified > meta.modifyTime

    /** The phone's contact groups as this run read them at its start, null where it could not read them or Proton's. */
    var groupsRead: List<ContactGroupLinks.PhoneGroup>? = null

    /**
     * Whether one of the phone's groups as they are [now], when the run is over, was renamed or deleted on the phone since the run
     * read them ([groupsRead]), which marks no contact as edited: that change goes up with a sync of its own (2.2.11). One the run
     * had read so and Proton did not take is no such change.
     */
    fun leavesGroupChange(now: List<ContactGroupLinks.PhoneGroup>?): Boolean {
        val read = groupsRead?.associateBy({ it.rowId }, { it.title to it.deleted }) ?: return false
        return now.orEmpty().any { it.sourceId != null && (it.deleted || it.title != it.syncedName) && read[it.rowId] != (it.title to it.deleted) }
    }

    /** The raw contacts edited on the phone while this run worked on them: it neither sent nor overwrote that edit. */
    private val edited = HashSet<Long>()

    /** The raw contacts the upload found changed on the phone when it started, null while it has not looked. */
    private var uploadFound: Set<Long>? = null

    /** What each raw contact the upload took held as its card was built from it (PhoneCopy.digest). */
    private val sent = HashMap<Long, String?>()

    /** How the download left each raw contact it wrote ([downloaded]). */
    private val written = HashMap<Long, PhoneCopyStore.Downloaded>()

    /** Why the download left out a contact it was to bring ([downloadFailed]), null while it left out none for such a reason. */
    var downloadFailure: DownloadFailure? = null
        private set

    /**
     * Proton's modify time of contact [protonContactId] as this run read it, null for one not listed: for each update, which
     * must be built on that version ([changedSinceListed]), and for one whose answer gives no time of its own
     * (ContactsSyncAdapter.timeAfterUpdate).
     */
    fun modifyTimeOf(protonContactId: String): Long? = times[protonContactId]

    /**
     * Whether Proton's copy of contact [protonContactId], read since with the modify time [modifyTime], is a later one than
     * the version this run listed (R10-REV-1): changed on Proton during the run, which has neither taken that change nor asked
     * about it. False for a contact not listed.
     */
    fun changedSinceListed(protonContactId: String, modifyTime: Long): Boolean = modifyTimeOf(protonContactId)?.let { modifyTime > it } == true

    /** The contacts this run listed whose UID is one of [uids], by their Proton id. */
    fun listedWith(uids: Set<String>): Map<String, String> = listed.filter { it.uid in uids }.associate { it.id to it.uid }

    /** Whether contact [protonContactId] waits for the user's answer: this run posted its prompt, or a "Skip" holds it. */
    fun askedAbout(protonContactId: String): Boolean = protonContactId in asked

    /**
     * Whether contact [protonContactId] is recorded ahead of Proton's time (ContactRecordTimes.aheadOfProton), so that its card
     * has to settle whether the phone holds what Proton has (ContactsSyncAdapter.lookAgain).
     */
    fun recordedAhead(protonContactId: String): Boolean = protonContactId in ahead

    /** Whether contact [protonContactId] is fetched for that alone ([recordedAhead]), and not for its groups, a rule or the name mode too. */
    fun onlyRecordedAhead(protonContactId: String): Boolean = ahead[protonContactId] == true

    /** What the look at a contact recorded ahead found (ContactsSyncAdapter.lookAgain), with what its log line says of it. */
    enum class Look(val found: String) {
        /** The phone holds all Proton has: its rows stay. */
        HOLDS_ALL("the phone holds all Proton has, and keeps its rows"),

        /**
         * It lacks something of Proton's, but one of the user's rules keeps the phone's copy from Proton: an edit the rule held
         * back, which left the contact clean (2.2.10, R13-CON-3). Its rows stay, as 2.2.9 left them; a change made on Proton
         * within the clock's lead stays unseen, as it was then.
         */
        KEPT("one of the user's rules keeps the phone's copy from Proton, which keeps its rows"),

        /**
         * It lacks something, and the rules that could keep the phone's copy from Proton cannot be judged this run, for want of
         * Proton's groups: rows and record stay for the next sync, which looks again. As [KEPT] at first, for good, a change made
         * on Proton within the clock's lead stayed unseen on every contact, held back by a rule or not (review of R13-CON-3).
         */
        UNJUDGED("Proton has something the phone lacks, but the user's rules cannot be judged without Proton's groups; the next sync looks again"),

        /** It lacks something: changed on Proton within the clock's lead. */
        LACKS("Proton has something the phone lacks");

        companion object {
            /** [HOLDS_ALL] where the phone [holdsAll] Proton has, else [KEPT] where a rule [kept] its copy back (null: not known), else [LACKS]. */
            fun of(holdsAll: Boolean, kept: () -> Boolean?): Look = if (holdsAll) HOLDS_ALL else when (kept()) {
                true -> KEPT
                false -> LACKS
                null -> UNJUDGED
            }
        }
    }

    /** How many of the contacts recorded ahead turned out each [Look] ([lookedAgain]). */
    var aheadHeld = 0
        private set
    var aheadKept = 0
        private set
    var aheadUnjudged = 0
        private set
    var aheadLacking = 0
        private set

    /** The card of a contact recorded ahead is here, and the phone's copy was compared with it: [look]. */
    fun lookedAgain(look: Look) {
        when (look) {
            Look.HOLDS_ALL -> aheadHeld++
            Look.KEPT -> aheadKept++
            Look.UNJUDGED -> aheadUnjudged++
            Look.LACKS -> aheadLacking++
        }
    }

    /** The run's line about the contacts recorded ahead, counts only; null when none was looked at. */
    fun aheadSummary(): String? = if (aheadHeld + aheadKept + aheadUnjudged + aheadLacking == 0) null
        else "Of the contacts recorded ahead of Proton's time, $aheadHeld hold all Proton has and keep their rows on the phone, " +
            (if (aheadKept > 0) "$aheadKept keep theirs for an edit one of the user's rules holds back, " else "") +
            (if (aheadUnjudged > 0) "$aheadUnjudged wait for a sync that can judge the user's rules, " else "") +
            "$aheadLacking lack something and are taken as changed on Proton"

    /**
     * Raw contact [rawContactId] turned out edited on the phone while this run worked on it: as it was about to write Proton's
     * version over it, or once Proton had taken the edit before it (PhoneCopyStore.settle). Also one whose edit the upload held
     * for a version of Proton's that nobody has asked about yet (ContactsSyncAdapter.passesConflictGate): the next sync does.
     */
    fun foundEdited(rawContactId: Long) {
        edited += rawContactId
    }

    /** Whether raw contact [rawContactId] was edited on the phone while this run worked on it. */
    fun editedMeanwhile(rawContactId: Long): Boolean = rawContactId in edited

    /** The upload starts, with [rawContactIds] changed on the phone. */
    fun uploading(rawContactIds: Collection<Long>) {
        uploadFound = rawContactIds.toHashSet()
    }

    /** The upload takes raw contact [rawContactId], whose rows hold [copy] (PhoneCopy.digest; null when they cannot be read). */
    fun sending(rawContactId: Long, copy: String?) {
        sent[rawContactId] = copy
    }

    /** What raw contact [rawContactId] held as this run took it to send ([sending]); null for one it did not take. */
    fun sentCopy(rawContactId: Long): String? = sent[rawContactId]

    /** A failure of the download ([downloadFailed]): the [reason] the run records, null for none, and its [cause]. */
    class DownloadFailure(val reason: String?, val cause: Throwable?)

    /**
     * A contact did not come down for a reason of the connection's, the session's or the phone's contacts storage, not its
     * own (R10-REV-6). The first such failure is kept: however many contacts it left out, it fails the run once
     * (ContactsSyncAdapter.reportDownloadFailure).
     */
    fun downloadFailed(reason: String?, cause: Throwable? = null) {
        if (downloadFailure == null) downloadFailure = DownloadFailure(reason, cause)
    }

    private val unread: MutableMap<String, Int> = java.util.Collections.synchronizedMap(LinkedHashMap())

    /** Proton answered the read of contact [protonContactId] with [httpCode], which is about the connection, the session or its server. */
    fun notRead(protonContactId: String, httpCode: Int) {
        unread[protonContactId] = httpCode
    }

    /** It answered a later read of contact [protonContactId] in this run. */
    fun readAfterAll(protonContactId: String) {
        unread.remove(protonContactId)
    }

    /** The contacts [notRead], with the answer each got. */
    fun unread(): Map<String, Int> = LinkedHashMap(unread)

    /** The download is done with raw contact [rawContactId], and [left] it so (PhoneCopyStore.settleDownload). */
    fun downloaded(rawContactId: Long, left: PhoneCopyStore.Downloaded) {
        written[rawContactId] = left
    }

    /**
     * How this run's download left raw contact [rawContactId] ([downloaded]), null for one it did not write: such a contact,
     * changed on the phone, is taken for edited (ContactsSyncAdapter.settleResyncContacts).
     */
    fun downloadLeft(rawContactId: Long): PhoneCopyStore.Downloaded? = written[rawContactId]

    /** The raw contacts whose photo the provider had not stored yet when their download was done, each as that left it. */
    fun latePhotos(): Map<Long, PhoneCopyStore.Downloaded> = written.filterValues { !it.photoStored }

    /**
     * Whether one of the raw contacts [dirty] when the run is over holds an edit it has not dealt with: made while it
     * worked on that contact ([edited]), after its upload had looked, or, on a contact the upload took, after that
     * ([sending]), whatever became of the upload (R10-REV-7: Proton refused it, and the user corrected it before the run was
     * over). [changedSince] says whether a contact holds something else than such a copy now (PhoneCopyStore). Everything else
     * that is dirty then was left so on purpose (a collision waiting for its answer, an edit Proton refused), or is the
     * provider's own mark.
     */
    fun leavesEdit(dirty: Collection<Long>, changedSince: (Long, String?) -> Boolean): Boolean =
        dirty.any { id -> id in edited || uploadFound?.contains(id) == false || changedSince(id, sent[id]) }
}
