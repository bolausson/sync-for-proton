package me.proton.sync.account

import android.accounts.AccountManager
import android.content.Context
import me.proton.sync.ProtonSyncApp
import me.proton.sync.SyncLog
import me.proton.sync.SyncUtils
import me.proton.sync.crypto.KeyManager

/**
 * The unlocked keys a sign-in leaves under the name it was typed with (2.2.10, from the sign-out review).
 *
 * A sign-in's key reads (SrpAuthHandler.fetchAndUnlockUserKeys) put the account's keys into KeyManager under the typed
 * name, which its calls name. The account it finishes as works with its own: unlocked under the account's name from the
 * stored session at its next sync (SyncUtils.ensureKeysUnlocked). So a sign-in typed with another name than its
 * account's (a bare username for an account named by its address, other capitals) and one abandoned after its keys were
 * read (the screen closed, a step refused for good, a verification cancelled, a later attempt on the same screen) left a
 * copy of the unlocked keys in memory, unwiped, until the next change of the accounts, when the accounts listener drops
 * the keys of every name that is no account (ProtonSyncApp); a re-authentication changes no account, so its copy could
 * stay until the app ended. The sign-in screen now drops that copy itself ([drop]): once the final session is stored
 * (LoginActivity.onLoginComplete after provisioning, onReauthComplete after storeSession), and where its attempt is
 * abandoned (SignInSessions.abandon). An attempt let go while its keys were still being unlocked (the screen closed
 * during the read: the key derivation cannot be stopped, and the abandon's drop found nothing yet) drops them once the
 * read has ended ([dropAfterCancelledReads], LoginActivity.finishLogin; review finding R6-1). And a new account's name
 * starts with no keys in memory ([dropUnderNewName], LoginActivity.onLoginComplete before provisioning), as a renamed
 * account's new name does (ProtonSyncApp.renameParentAccount). The listener's sweep stays as the backstop.
 *
 * Never the keys of a real account ([isCopy]): not those of a name that is an account here, nor those of the account the
 * sign-in finished as. Until the round 7 fixes also none under a name that some account's name starts with, followed by a
 * colon: KeyManager keeps an account's address and calendar rings under "<name>:..." and clearKeyRing dropped every such
 * key, so dropping "alice" also closed the rings of an account named "alice:work", and such a copy waited for the
 * accounts listener's sweep, which closed them all the same. clearKeyRing drops only the account's own keys since
 * (crypto.AccountKeyNames), so the copy goes here too. Pure but for [drop], which reads the accounts and logs.
 */
internal object SignInKeyCopies {

    private const val TAG = "LoginActivity"

    /**
     * Whether the keys held under [typedName] are only a sign-in's copy: it is not [finalName], the account the sign-in
     * finished as (null for one abandoned), and no account of [accountNames] (this app's accounts on the phone now) is
     * called [typedName]. One called by a name that starts with it and a colon keeps its own keys (KeyManager.clearKeyRing
     * drops only those of [typedName], crypto.AccountKeyNames).
     */
    fun isCopy(typedName: String, finalName: String?, accountNames: Collection<String>): Boolean =
        typedName.isNotEmpty() && typedName != finalName && typedName !in accountNames

    /**
     * Whether a key read of [attempt] that ended cancelled (LoginActivity.finishLogin) leaves a copy to drop under the name
     * the attempt was typed with: the screen let the attempt go while the read ran ([held], the attempt the screen holds
     * now, is another one or none: the screen closed, a later attempt), and the attempt it holds now, if any, was typed with
     * another name. A recreation keeps the attempt held: nothing then, the recreated screen goes on with it and its own
     * end drops the copy. A later attempt typed with the same name has its own keys under that name, which its key reads may
     * be putting in place right then (a drop between its user key's unlock and that unlock's check would fail its sign-in):
     * its own finish or abandon drops the copy. Compared by session id. Pure.
     */
    fun letGoDuringReads(held: AccountSession?, attempt: AccountSession): Boolean =
        held?.uid != attempt.uid && held?.accountName != attempt.accountName

    /**
     * Drops what a cancelled key read of [attempt] unlocked under the name it was typed with, once the read has ended
     * (LoginActivity.finishLogin's cancellation; 2.2.10, review finding R6-1): [held], the attempt the screen holds now. The
     * key derivation and the unlock are blocking and cannot be stopped, so a screen closed while they ran let the attempt
     * go (SignInSessions.abandon, whose [drop] found nothing yet) before the read put the keys under the typed name, where
     * they stayed until the next change of the accounts. Only where [letGoDuringReads], and only a copy no account owns
     * ([drop]). True when keys were dropped; never throws.
     */
    fun dropAfterCancelledReads(context: Context, keyManager: KeyManager, held: AccountSession?, attempt: AccountSession): Boolean =
        letGoDuringReads(held, attempt) &&
            drop(context, keyManager, attempt.accountName, finalName = null, "attempt abandoned during its key reads")

    /**
     * Drops the keys [keyManager] holds under [typedName] when they are only this sign-in's copy ([isCopy], read against the
     * accounts of this app on the phone now): SyncUtils.forgetKeys, the drop every removal makes. [finalName] as for
     * [isCopy]; [step] says in the log where the sign-in was (it finished, its attempt was abandoned). True when keys
     * were held and dropped. Logs without the name; never throws: a failure is logged and leaves the copy to the accounts
     * listener's sweep.
     */
    fun drop(context: Context, keyManager: KeyManager, typedName: String, finalName: String?, step: String): Boolean =
        dropUnowned(context, keyManager, typedName, finalName, "the keys this sign-in unlocked under the name it was typed with ($step)")

    /**
     * Drops the keys [keyManager] holds under [newName], the name a new account is about to be added with at the end of a
     * sign-in typed as [typedName], before it is added (LoginActivity.onLoginComplete; 2.2.10, review finding R6-1), as a
     * Display name rename does for its new name (ProtonSyncApp.renameParentAccount): no account has that name, so they
     * belong to none (those of a sign-in typed with it and abandoned, before the accounts listener's sweep came), and the
     * new account would start with them in its ring, its own keys added to another sign-in's. Never the typed name's,
     * which are this sign-in's own, nor any while an account has that name ([isCopy]); those of an account whose name
     * starts with it and a colon stay its own (crypto.AccountKeyNames). True when keys were dropped; never throws.
     */
    fun dropUnderNewName(context: Context, keyManager: KeyManager, newName: String, typedName: String): Boolean =
        newName != typedName &&
            dropUnowned(context, keyManager, newName, finalName = null, "the keys held under the name a new account is added with, before it is added")

    /**
     * Drops the keys [keyManager] holds under [name] where no account owns them ([isCopy] with [finalName], read against
     * the accounts of this app on the phone now), with SyncUtils.forgetKeys, the drop every removal makes; [what] names
     * them in the log, which never carries the name. True when keys were held and dropped. Never throws: a failure is
     * logged and leaves them to the accounts listener's sweep.
     */
    private fun dropUnowned(context: Context, keyManager: KeyManager, name: String, finalName: String?, what: String): Boolean = try {
        val names = AccountManager.get(context).getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE).map { it.name }
        if (!isCopy(name, finalName, names) || name !in keyManager.accountNames()) {
            false
        } else {
            SyncUtils.forgetKeys(keyManager, name)
            SyncLog.i(TAG, "Dropped $what: no account here has that name")
            true
        }
    } catch (e: Exception) {
        SyncLog.w(TAG, "Could not drop $what: ${e.javaClass.simpleName}")
        false
    }
}
