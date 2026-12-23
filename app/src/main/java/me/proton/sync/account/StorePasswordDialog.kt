package me.proton.sync.account

import android.app.Activity
import androidx.appcompat.app.AlertDialog
import me.proton.sync.R
import me.proton.sync.settings.AppDialogBuilder

/**
 * The question of a sign-in whose user key has no salt (KeySaltChoice.storesTypedPassword, 2.2.12, B-132): Proton uses the password itself as
 * the key's password then, so the app would have to store what the user typed, which it does for no other account. Nothing is stored before the
 * answer. The way out it names: a password changed on the web gives every key a new salt (WebClients packages/account/password/actions.ts,
 * changePassword, generateKeySaltAndPassphrase), in one-password and two-password mode, and no key is made anew, so everything stays readable.
 */
internal object StorePasswordDialog {
    fun show(activity: Activity, store: () -> Unit, cancel: () -> Unit): AlertDialog =
        AppDialogBuilder(activity)
            .setTitle(R.string.dialog_title_store_password)
            .setMessage(R.string.dialog_message_store_password)
            .setCancelable(false)
            .setPositiveButton(R.string.btn_store_password) { _, _ -> store() }
            .setNegativeButton(R.string.btn_cancel) { _, _ -> cancel() }
            .show()
}
