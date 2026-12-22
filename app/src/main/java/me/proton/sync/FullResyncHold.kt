package me.proton.sync

/**
 * The accounts whose full re-sync is being prepared, the sync types it re-syncs, and the calendar setting changes held
 * for them meanwhile.
 *
 * A full re-sync's preparation deletes the mappings or the phone's copy of the types it re-syncs and marks rows to
 * upload before it posts its own forced request. An ordinary sync of such a type that starts inside it would upload the
 * marked rows as ordinary changes, invitation emails included (only the forced Local to Remote run keeps them off). So
 * no sync the app asks for on its own is sent for that type of the account (SyncScheduling.requestBackgroundSync says
 * RESYNC_PREPARING), and a calendar setting changed while the account's calendar is prepared is held
 * (SyncScheduling.requestSettingsSync) and asked for once the preparation ends ([end]), after the re-sync's own request.
 * So is the calendar sync an answer in one of the app's notifications asks for ([holdAnswerIfPreparing]: a new event's
 * Publish or Move, a collision's answer, a calendar deletion prompt's): the answer is stored at once, and its sync is asked for
 * once, as the user's own sync, after the re-sync's own request ([takeHeldAnswer]).
 * And the event rows such an answer is about are noted (2.2.10, review finding R9CAL-REV-5): a Local to Remote preparation
 * writes its stamps and its DIRTY mark some time after it started, so an answer given before them found nothing to take off,
 * and what the preparation wrote afterwards undid it. The preparation takes the notes right after its own write: the stamps
 * come off the rows an answer sends ([noteReleased], [takeReleased]), and the mark off the rows whose edit an answer dropped
 * ([noteDropped], [takeDropped]).
 * The other type syncs as usual: a contacts re-sync's preparation touches no calendar row, and a calendar one no contact.
 *
 * Process-wide, not the settings screen's: the preparation runs in a coroutine that outlives the screen that started
 * it, and a rotation, a language change or leaving and opening the screen again builds a new one. The screen's sync
 * buttons read it too, so they keep refusing while the preparation runs, whichever type it re-syncs. Thread-safe: the
 * screen marks and reads it on the main thread, the background requests read it from any thread.
 */
internal object FullResyncHold {

    /** The authorities being re-synced per account: SyncConstants.AUTHORITY_CONTACTS, AUTHORITY_CALENDAR or both. */
    private val preparing = HashMap<String, Set<String>>()

    /** The labels of the calendar setting changes held per account, in the order they came. */
    private val held = HashMap<String, LinkedHashSet<String>>()

    /**
     * Per account, whether a calendar sync an answer asked for was held during the preparation ([holdAnswerIfPreparing]),
     * and whether one of those answers wanted the calendar's unchanged-skip bypassed (EXTRA_USER_SYNC_NOW, a collision's).
     */
    private val heldAnswers = HashMap<String, Boolean>()

    /** Per account, the event rows an answer given during its calendar's preparation sends ([noteReleased]). */
    private val released = HashMap<String, LinkedHashSet<Long>>()

    /** Per account, the event rows whose pending edit an answer given during its calendar's preparation dropped ([noteDropped]). */
    private val dropped = HashMap<String, LinkedHashSet<Long>>()

    /** The authorities a full re-sync of [section] ("contacts", "calendar" or "all") prepares; anything else is both. */
    fun authoritiesOf(section: String): Set<String> = when (section) {
        "contacts" -> setOf(SyncConstants.AUTHORITY_CONTACTS)
        "calendar" -> setOf(SyncConstants.AUTHORITY_CALENDAR)
        else -> setOf(SyncConstants.AUTHORITY_CONTACTS, SyncConstants.AUTHORITY_CALENDAR)
    }

    /** [accountName]'s full re-sync preparation of [section] starts. */
    @Synchronized
    fun start(accountName: String, section: String) {
        preparing[accountName] = preparing[accountName].orEmpty() + authoritiesOf(section)
    }

    /** Whether a full re-sync of [accountName]'s [authority] sync is being prepared. */
    @Synchronized
    fun isPreparing(accountName: String, authority: String): Boolean = preparing[accountName]?.contains(authority) == true

    /** The accounts whose full re-sync of either type is being prepared, as a copy. */
    @Synchronized
    fun preparing(): Set<String> = HashSet(preparing.keys)

    /** Holds the calendar setting [change] for [accountName] when its calendar's full re-sync is being prepared, and says whether it did. */
    @Synchronized
    fun holdIfPreparing(accountName: String, change: String): Boolean {
        if (!isPreparing(accountName, SyncConstants.AUTHORITY_CALENDAR)) return false
        held.getOrPut(accountName) { LinkedHashSet() }.add(change)
        return true
    }

    /**
     * [accountName]'s preparation ended, its own request posted or the preparation failed: the changes held for it,
     * their labels joined for the log line, or null when none was. An answer's held sync stays for [takeHeldAnswer]; the
     * rows noted for the preparation go, as nothing takes them any more.
     */
    @Synchronized
    fun end(accountName: String): String? {
        preparing.remove(accountName)
        released.remove(accountName)
        dropped.remove(accountName)
        return held.remove(accountName)?.joinToString(", ")
    }

    /**
     * Event rows [rowIds] of [accountName] that an answer sends as in any sync ("Keep mine" on a collision prompt, Move or
     * Publish of a held new event, one a calendar app moved out of the shared calendar), noted while a full re-sync of its
     * calendar is being prepared; says whether it is. Called BEFORE the answer reads the rows' stamps: a note the
     * preparation still takes ([takeReleased], right after its stamps) is dealt with there, and one that comes later comes
     * after every stamp was written, so the answer's own read finds them.
     */
    @Synchronized
    fun noteReleased(accountName: String, rowIds: Collection<Long>): Boolean = note(released, accountName, rowIds)

    /** The rows noted with [noteReleased] so far, once: the preparation's, right after it stamped every event. */
    @Synchronized
    fun takeReleased(accountName: String): Set<Long> = released.remove(accountName).orEmpty()

    /**
     * Event row [rowId] of [accountName] whose pending edit an answer drops ("Keep Proton's" on a collision prompt), noted
     * while a full re-sync of its calendar is being prepared; says whether it is. Called BEFORE the answer clears the row's
     * mark: a note the preparation still takes ([takeDropped], right after its DIRTY mark) is dealt with there, and one that
     * comes later comes after that mark, which the answer then clears itself.
     */
    @Synchronized
    fun noteDropped(accountName: String, rowId: Long): Boolean = note(dropped, accountName, listOf(rowId))

    /** The rows noted with [noteDropped] so far, once: the preparation's, right after it marked every event. */
    @Synchronized
    fun takeDropped(accountName: String): Set<Long> = dropped.remove(accountName).orEmpty()

    private fun note(into: HashMap<String, LinkedHashSet<Long>>, accountName: String, rowIds: Collection<Long>): Boolean {
        if (!isPreparing(accountName, SyncConstants.AUTHORITY_CALENDAR)) return false
        into.getOrPut(accountName) { LinkedHashSet() }.addAll(rowIds)
        return true
    }

    /**
     * Holds the calendar sync that an answer in one of the app's notifications asks for (a new event's Publish or Move,
     * a collision's answer, a calendar deletion prompt's) while a full re-sync of [accountName]'s calendar is being prepared, and
     * says whether it did; [userSyncNow] as the answer would have asked it. The answer is stored already: the forced run
     * or the sync asked for after it ([takeHeldAnswer]) applies it, and a sync started now would run inside the
     * preparation.
     */
    @Synchronized
    fun holdAnswerIfPreparing(accountName: String, userSyncNow: Boolean = false): Boolean {
        if (!isPreparing(accountName, SyncConstants.AUTHORITY_CALENDAR)) return false
        heldAnswers[accountName] = heldAnswers[accountName] == true || userSyncNow
        return true
    }

    /**
     * Right after [end]: null when no answer's sync was held for [accountName] during its preparation, else whether one
     * of them wanted EXTRA_USER_SYNC_NOW. Taken once: the screen then asks for one calendar sync for all of them.
     */
    @Synchronized
    fun takeHeldAnswer(accountName: String): Boolean? = heldAnswers.remove(accountName)
}
