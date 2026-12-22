package me.proton.sync.contacts

import android.accounts.AccountManager
import android.app.NotificationManager
import android.content.Context
import androidx.preference.PreferenceManager
import me.proton.sync.ProtonSyncApp
import me.proton.sync.SyncLog

/**
 * The contacts' collision prompts (ContactsSyncAdapter.showConflictNotification) and the account and contact each one asks
 * for (2.2.10, review finding SH-1 on the removed accounts' keys). Pure apart from [accountExists], [forgetRemovedCopies],
 * [forgetContacts], [sweep] and the two cancels, so the choice of what goes is tested without a device.
 *
 * A prompt is ongoing, and up to 2.2.9 only its own buttons took it down: neither a removal of its account (in Android's
 * settings or with the app's Remove button) nor a rename did, as they do the calendar's collision prompts. Its buttons
 * wrote their answer, conflict_<account>_<contact> (ConflictResolutionReceiver), for the account name they were posted
 * with, whether that account still existed or not. 2.2.10 drops such answers while their account is gone
 * (SyncPreferences.idKeysOfRemovedAccounts), but a prompt still on screen when the account was signed in again under the
 * same name wrote its answer for the new account: "Use Proton's", pressed to clear a prompt that cannot be swiped away
 * (Android 13 and older), dropped the next edit of that contact on the phone, and "Skip" held its edits in both
 * directions until the next manual sync.
 *
 * Now every prompt is posted under a tag naming its account ([tagOf]). The accounts listener takes down the prompts of
 * every account that no longer exists ([cancelForRemovedAccounts], from ProtonSyncApp.forgetRemovedAccounts), a rename
 * those of the old name ([cancelForAccount]; the next sync asks again under the new one), a sync posts none for an
 * account that is gone, and the receiver stores no answer for one ([accountExists]). The same answer outlived the phone
 * copy it was about when the account's contacts were taken off the phone and downloaded again later: those flows (sync
 * switched off with the contacts removed, a Remote-to-Local re-sync, a backup restored over the account) drop the
 * answers and take the prompts down too ([forgetRemovedCopies]).
 *
 * And a prompt goes with its contact (2.2.10, found on the Note 10+, where two prompts asked about contacts long gone).
 * Until then a contact deleted on Proton and removed from the phone by a sync, or deleted on the phone and then on Proton,
 * left its prompt on screen, which cannot be swiped away on Android 13 and older, and its stored answer for good. Now the
 * sync drops both where it removes the contact ([forgetContacts]), and as soon as it knows which contacts are changed on
 * both sides every prompt and answer about any other ([sweep]): one that is gone, whatever took it, and one whose collision
 * is over, whose prompt, pressed late, decided about the contact's next edit.
 */
internal object ContactConflictPrompts {

    /** What every prompt's tag starts with; its account's name follows. */
    private const val TAG_PREFIX = "contact_conflict:"

    /** What a prompt's id is its contact's hash code above ([idOf]), as in every version. */
    private const val ID_BASE = 20000

    /** The notification tag of [accountName]'s prompts. */
    fun tagOf(accountName: String): String = TAG_PREFIX + accountName

    /** The account a notification tagged [tag] asks for; null for any other notification, an untagged one included. */
    fun accountOf(tag: String?): String? = tag?.takeIf { it.startsWith(TAG_PREFIX) }?.substring(TAG_PREFIX.length)

    /**
     * The notification id of the prompt about contact [protonContactId]: the same at every sync, so a prompt posted again
     * replaces the one on screen, and the prompt of a contact that is gone can be found by it.
     */
    fun idOf(protonContactId: String): Int = ID_BASE + protonContactId.hashCode()

    /**
     * One of this app's notifications on screen, as NotificationManager tells them apart: its tag and its id. [channel]: the
     * one it was posted in, for the prompts of versions up to 2.2.9, which had no tag ([overtaken]).
     */
    data class Shown(val tag: String?, val id: Int, val channel: String? = null)

    /** The prompts among [shown] that ask for an account not in [activeNames]. Any other notification stays. */
    fun ofRemovedAccounts(shown: List<Shown>, activeNames: Set<String>): List<Shown> =
        shown.filter { s -> accountOf(s.tag).let { it != null && it !in activeNames } }

    /** The prompts among [shown] that ask for [accountName]. */
    fun ofAccount(shown: List<Shown>, accountName: String): List<Shown> =
        shown.filter { accountOf(it.tag) == accountName }

    /** The prompts among [shown] that ask for [accountName] about one of its contacts [protonContactIds]. */
    fun ofContacts(shown: List<Shown>, accountName: String, protonContactIds: Collection<String>): List<Shown> {
        val ids = protonContactIds.mapTo(HashSet()) { idOf(it) }
        return ofAccount(shown, accountName).filter { it.id in ids }
    }

    /**
     * The prompts among [shown] that ask about nothing any more, given [inConflict], the contacts a sync of [accountName]
     * found changed on both sides and left so, each of which it posted its prompt for again or holds for a "Skip": the
     * account's prompts about any other contact. And every untagged one in the contacts' own channel, which only a version
     * up to 2.2.9 posted: a collision that still stands has its tagged prompt from its account's own sync.
     */
    fun overtaken(shown: List<Shown>, accountName: String, inConflict: Set<String>): List<Shown> {
        val standing = inConflict.mapTo(HashSet()) { idOf(it) }
        return shown.filter { s ->
            if (s.tag == null) s.channel == ProtonSyncApp.CHANNEL_CONFLICT
            else accountOf(s.tag) == accountName && s.id !in standing
        }
    }

    /**
     * Whether the Proton account [accountName] exists on this phone. A look that fails answers true, so a failure
     * changes nothing: the prompt is posted and its answer stored, as up to 2.2.9.
     */
    fun accountExists(context: Context, accountName: String): Boolean = try {
        AccountManager.get(context).getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE).any { it.name == accountName }
    } catch (e: Exception) {
        SyncLog.w(TAG, "Could not read the accounts: ${e.javaClass.simpleName}")
        true
    }

    /** Takes down the prompts of every account not in [activeNames] ([ofRemovedAccounts]); how many went. Never throws. */
    fun cancelForRemovedAccounts(context: Context, activeNames: Set<String>): Int =
        cancel(context) { ofRemovedAccounts(it, activeNames) }

    /** Takes down [accountName]'s prompts ([ofAccount]); how many went. Never throws. */
    fun cancelForAccount(context: Context, accountName: String): Int = cancel(context) { ofAccount(it, accountName) }

    /**
     * The phone's copies of [protonContactIds] of [accountName] were just removed, with their mappings: contacts sync
     * switched off with its contacts taken off the phone (SyncedDataRemover.removeContacts), a forced Remote-to-Local
     * re-sync (2.2.10, with review finding SH-1), or a backup restored over the account of its name (ImportManager
     * .wipeLocalAccountData, since review finding R2-CNP-2 of the round-2 merge, which runs that restore as such a
     * re-sync). Their answers go, and the account's prompts, each of which asked about
     * one of those copies (a prompt is posted only for a mapped contact on the phone). Kept, an answer applied to the copy
     * a later sync downloads, as it did for an account signed in again: "Use Proton's" dropped that copy's next edit on
     * the phone, "Keep mine" could settle its next collision without a question, and "Skip" held it until the next manual
     * sync. Never throws.
     */
    fun forgetRemovedCopies(context: Context, accountName: String, protonContactIds: Collection<String>) {
        dropAnswers(context, accountName, protonContactIds)
        cancelForAccount(context, accountName)
    }

    /** The answers stored about [protonContactIds] of [accountName], whose phone copies are gone, dropped. Never throws. */
    private fun dropAnswers(context: Context, accountName: String, protonContactIds: Collection<String>) {
        try {
            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            val answers = ConflictResolutionReceiver.clearDecisions(prefs, accountName, protonContactIds)
            if (answers > 0) SyncLog.i(TAG, "Dropped $answers contact collision answer(s) about removed contacts")
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not drop the collision answers of removed contacts: ${e.javaClass.simpleName}")
        }
    }

    /**
     * A sync of [accountName] took [protonContactIds] off the phone, or finished their deletion on Proton (2.2.10; the
     * contacts Proton deleted, those deleted on the phone, and those whose removal by a filter rule the user confirmed:
     * ContactsSyncAdapter.applyServerDeletions, uploadLocalDeletion, removeApprovedFilterContacts). Their answers go and
     * their prompts, and no other contact's: this run may have posted that one a moment ago. Never throws.
     */
    fun forgetContacts(context: Context, accountName: String, protonContactIds: Collection<String>) {
        if (protonContactIds.isEmpty()) return
        dropAnswers(context, accountName, protonContactIds)
        val prompts = cancel(context) { ofContacts(it, accountName, protonContactIds) }
        if (prompts > 0) SyncLog.i(TAG, "Took down $prompts contact collision prompt(s) about removed contacts")
    }

    /**
     * In every sync of [accountName], once its header pass knows [inConflict], the contacts changed on both sides that wait
     * for the user, and [answered], those changed on both sides whose "Keep mine" this sync applies (2.2.10,
     * ContactsSyncAdapter.planHeaders): the account's prompts that ask about nothing any more go ([overtaken]), and the
     * answers stored about any other contact. What such an answer waited for is over: the contact is
     * gone, or the phone's copy and Proton's are one again. Kept, it would settle the contact's next collision unasked, and
     * through 2.2.9 the upload applied it to the contact's next edit (ContactsSyncAdapter.passesConflictGate). Whatever a
     * sync before this one, an older version or a debug fixture left behind goes here. Nothing stands to be lost: a
     * collision still open is found again by every sync, which posts its prompt. An [answered] contact keeps its answer, not
     * its prompt, until Proton took the phone's version (R10-REV-8). Never throws.
     */
    fun sweep(context: Context, accountName: String, inConflict: Set<String>, answered: Set<String>) {
        val answers = try {
            ConflictResolutionReceiver.clearDecisionsExcept(
                PreferenceManager.getDefaultSharedPreferences(context), accountName, inConflict + answered,
                AccountManager.get(context).getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE).map { it.name }
            )
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not check the contact collision answers: ${e.javaClass.simpleName}")
            0
        }
        val prompts = cancel(context) { overtaken(it, accountName, inConflict) }
        if (prompts + answers > 0) {
            SyncLog.i(
                TAG,
                "Took down $prompts contact collision prompt(s) and dropped $answers stored answer(s): their contacts are gone, " +
                    "or no longer changed on both sides (${inConflict.size} still are)"
            )
        }
    }

    /** The ids of [accountName]'s prompts on screen, for the debug fixture's report (contact-fixture show); none when they cannot be read. */
    fun shownIds(context: Context, accountName: String): Set<Int> = try {
        ofAccount(onScreen(context.getSystemService(NotificationManager::class.java)), accountName).mapTo(HashSet()) { it.id }
    } catch (e: Exception) {
        emptySet()
    }

    private fun onScreen(nm: NotificationManager?): List<Shown> =
        nm?.activeNotifications.orEmpty().map { Shown(it.tag, it.id, it.notification?.channelId) }

    private fun cancel(context: Context, which: (List<Shown>) -> List<Shown>): Int = try {
        val nm = context.getSystemService(NotificationManager::class.java)
        val gone = which(onScreen(nm))
        gone.forEach { nm?.cancel(it.tag, it.id) }
        gone.size
    } catch (e: Exception) {
        SyncLog.w(TAG, "Could not take down contact collision prompts: ${e.javaClass.simpleName}")
        0
    }

    private const val TAG = "ConflictResolver"
}
