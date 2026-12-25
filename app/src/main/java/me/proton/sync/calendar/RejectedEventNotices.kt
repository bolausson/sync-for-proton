package me.proton.sync.calendar

import java.util.concurrent.ConcurrentHashMap

/**
 * The lines of the rejected-events notice (SyncNotificationHelper.notifyEventsRejected) that wait to be shown, per account:
 * the events an upload gave up on, and the deletions the deletion pass gave up (B-021, 2.2.10).
 *
 * Until 2.2.10 every upload opened its own list empty and posted it at its end only. An upload that stopped before its end
 * (the sync cancelled for a dropped connection, a request that threw out of it) posted nothing, and the next upload's
 * empty list dropped those lines. A give-up has taken the row out of the upload already (its dirty flag cleared, or the
 * row put back from Proton), so nothing ever named those events again. And the lists lived in the sync adapter, which
 * Android creates again with its service, so the pass's lines, meant to wait for the next upload, could be lost too.
 *
 * Now the lines are kept here, for the process, until a notice takes them ([take]): every upload posts what waits at its
 * end, however it ends (CalendarSyncAdapter.uploadDirtyEvents posts in a finally), and a line no upload has posted yet
 * waits for the next one. Kept in memory only, never written to storage: they hold event titles. Two lists, as before:
 * the pass's lines first, a line each, never merged (untitled, the lines of different events read the same), then the
 * upload's, where one series' rows put back after a refused deletion are named once ([addUpload] with once = true).
 */
internal object RejectedEventNotices {

    private val pass = ConcurrentHashMap<String, MutableList<Pair<String, String>>>()
    private val upload = ConcurrentHashMap<String, MutableList<Pair<String, String>>>()

    /** What is to be recorded once the waiting lines, and once the ones just taken, were shown ([addUpload], [take], [shown]). */
    private val whenShown = ConcurrentHashMap<String, MutableList<() -> Unit>>()
    private val taken = ConcurrentHashMap<String, List<() -> Unit>>()

    /** A deletion the deletion pass gave up, as (title, reason): a line of its own. */
    fun addPass(accountName: String, line: Pair<String, String>) {
        linesOf(pass, accountName).add(line)
    }

    /**
     * An event an upload gave up on, as (title, reason); with [once], not added again while the same line waits. [record] runs once the
     * notice with the line was shown, and never when it was not.
     */
    fun addUpload(accountName: String, line: Pair<String, String>, once: Boolean = false, record: (() -> Unit)? = null) {
        if (record != null) whenShown.computeIfAbsent(accountName) { java.util.Collections.synchronizedList(mutableListOf()) }.add(record)
        val list = linesOf(upload, accountName)
        synchronized(list) { if (!once || line !in list) list.add(line) }
    }

    /** Every line waiting for [accountName], the pass's first, taken out: the caller shows them. */
    fun take(accountName: String): List<Pair<String, String>> {
        taken[accountName] = whenShown.remove(accountName)?.let { synchronized(it) { it.toList() } }.orEmpty()
        val fromPass = pass.remove(accountName)?.let { synchronized(it) { it.toList() } }.orEmpty()
        val fromUpload = upload.remove(accountName)?.let { synchronized(it) { it.toList() } }.orEmpty()
        return fromPass + fromUpload
    }

    /** The lines [take] gave last were shown to the user, or were not ([was]). */
    fun shown(accountName: String, was: Boolean) {
        val records = taken.remove(accountName).orEmpty()
        if (was) records.forEach { it() }
    }

    /** The lines waiting for [accountName], left in place (for tests). */
    fun waiting(accountName: String): List<Pair<String, String>> =
        pass[accountName].orEmpty().toList() + upload[accountName].orEmpty().toList()

    private fun linesOf(
        map: ConcurrentHashMap<String, MutableList<Pair<String, String>>>,
        accountName: String
    ): MutableList<Pair<String, String>> = map.computeIfAbsent(accountName) { java.util.Collections.synchronizedList(mutableListOf()) }
}
