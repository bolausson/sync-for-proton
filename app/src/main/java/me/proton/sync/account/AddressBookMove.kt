package me.proton.sync.account

/**
 * What the start-up move of an address book to its account's name does next (ProtonSyncApp.migrateAddressBookAccountNames,
 * 2.2.11, B-127). One that broke off between adding the new address book and moving the contacts, as without the contacts
 * permission or by the app's end, left both; the next start took the move for done and removed the old one with every contact
 * in it. Pure.
 */
internal object AddressBookMove {

    enum class Step { MOVE, REMOVE_OLD, WAIT }

    /**
     * By how many contacts the old address book holds ([inOld]; null: not readable, as without the permission): it goes only
     * without any, where the new one is there. What is left in it moves, into one that has contacts by now too.
     */
    fun next(targetExists: Boolean, inOld: Int?): Step = when {
        inOld == null -> Step.WAIT
        targetExists && inOld == 0 -> Step.REMOVE_OLD
        else -> Step.MOVE
    }
}
