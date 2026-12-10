package me.proton.sync.contacts.filter

import android.content.Context
import me.proton.sync.RemoteDeletionGuard
import me.proton.sync.RemoteDeletionReceiver
import me.proton.sync.SyncLog
import me.proton.sync.db.daos.ContactSyncDao

/**
 * "Ask again" for the contacts kept on this phone although the rules exclude them (B-107): the Contact filters screen's
 * row and the debug verb filter-removal. Their recorded verdicts go and the kept set lets them go, so the next contacts
 * sync judges them again and asks about those a rule still excludes. Only these contacts are judged again (a fetch each
 * where a rule needs the card), never the address book: the rules' revision stays as it is.
 */
object FilterRemovalAnswers {
    private const val TAG = "ContactFilter"

    /** Returns how many kept contacts are asked about again; asks for the contacts sync unless [askForSync] is false. */
    suspend fun askAgain(context: Context, dao: ContactSyncDao, accountName: String, askForSync: Boolean = true): Int {
        val type = RemoteDeletionGuard.TYPE_CONTACTS_FILTER
        val ids = RemoteDeletionGuard.keptIds(context, type, accountName)
        if (ids.isEmpty()) return 0
        // The verdicts first: a kept contact downloaded again carries a SYNC verdict, which would settle it with no
        // question. Stopped between the two steps, the contacts are still kept and only judged once more.
        for (chunk in ids.toList().chunked(500)) dao.clearSyncTags(accountName, chunk)
        val n = RemoteDeletionGuard.forgetKept(context, type, accountName, ids)
        SyncLog.i(TAG, "Ask again: $n kept contact(s) of $accountName are judged again at the next sync")
        if (askForSync && n > 0) RemoteDeletionReceiver.requestSync(context, accountName, type)
        return n
    }
}
