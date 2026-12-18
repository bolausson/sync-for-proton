package me.proton.sync

/**
 * Items a sync run leaves unchanged because they did not decrypt (2.2.9): events with an encrypted part that did not open
 * (crypto.EventDecryptionIncomplete) and contact cards that did not (crypto.ContactDecryptionFailed). Until 2.2.9 such an
 * event was written without its title and description and recorded as synced, such a contact was skipped, and the run
 * reported success either way. Now neither is ever written half decrypted, and while a key is missing ([reported]) the
 * run fails with one of these reasons, the account's keys are read again and the next sync tries again. Pure, so it is
 * tested without a device.
 *
 * Both texts carry [MARKER], which picks the message the user reads (SyncNotificationHelper.friendlyMessageRes). The
 * calendar is named by the start of its id, never by its name, as the other calendar reasons do.
 */
internal object DecryptionFailures {

    /** The phrase both reasons carry and SyncNotificationHelper.friendlyMessageRes looks for. */
    const val MARKER = "could not be decrypted"

    fun calendarReason(calendarId: String): String =
        "Some events of calendar '${calendarId.take(8)}' $MARKER, so they were left unchanged on this phone"

    fun contactsReason(): String = "Some contacts $MARKER, so they were left unchanged on this phone"

    /**
     * Whether an item that did not decrypt fails the run (reported, and tried again by the next sync) rather than being
     * skipped with a log line: only while the account's last key load left a key missing ([accountKeysIncomplete],
     * SyncUtils.keysIncomplete). With every key loaded, an item that still does not decrypt is encrypted to a key the
     * account no longer has, a calendar whose passphrase is wrapped to an inactive address key included (after a password
     * reset without key recovery: Proton asks to reactivate it), and failing every run over it, each a full download
     * again, would raise a notice that signing in again cannot clear. Either way it is never written half decrypted.
     */
    fun reported(accountKeysIncomplete: Boolean): Boolean = accountKeysIncomplete

    /** Whether [rawError] is one of these reasons. */
    fun matches(rawError: String): Boolean = rawError.contains(MARKER)
}
