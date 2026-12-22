package me.proton.sync.recovery

import me.proton.sync.R
import me.proton.sync.backup.PhoneCopyWriter

/**
 * What the recovery screen says of this phone and Proton (2.2.10), from what the phone's rows and the app's settings tell
 * (PhoneCopyWriter.unsynced): each sentence only of what it is true of.
 *
 * What was changed here and not sent yet is counted, and the question before the app starts over says what becomes of it:
 * it is uploaded after the sign-in, where a changed contact becomes a second one and a deleted one comes back, since the
 * phone's contacts do not say which of Proton's they are (contacts.StartOverContacts). What is only on this phone and stays
 * there is not counted with it, as nothing uploads that: refused by Proton, kept from it by the user's own rule, answer or
 * switch, deleted there and kept here, or a detail no upload sends (PhoneCopyUnsynced has them all). Where the contacts or
 * the calendar cannot be read, the user hears that the app cannot tell, and what may become of a changed contact.
 *
 * That everything is on Proton is never said: an edit Proton had refused leaves no trace, and the phone has contacts and
 * events of other accounts too. Only that nothing waits to go there.
 */
internal object OnlyOnPhone {

    /**
     * The sentences about [unsynced], as string resources in their order. [setUp]: for the question before the app starts
     * over. Only R.string.recovery_not_on_proton has a placeholder, for the counts.
     */
    fun says(unsynced: PhoneCopyWriter.Unsynced, setUp: Boolean): List<Int> {
        val changes = (unsynced.contacts ?: 0) > 0 || (unsynced.events ?: 0) > 0
        return buildList {
            if (changes) add(R.string.recovery_not_on_proton)
            if (changes && setUp) add(R.string.recovery_setup_uploaded_later)
            if (unsynced.contacts == null || unsynced.events == null) add(R.string.recovery_cannot_tell)
            if (unsynced.contacts != 0 && setUp) add(R.string.recovery_setup_contact_twice)
            if (unsynced.onlyHere) add(R.string.recovery_only_here)
            if (isEmpty()) add(R.string.recovery_nothing_waiting)
        }
    }
}
