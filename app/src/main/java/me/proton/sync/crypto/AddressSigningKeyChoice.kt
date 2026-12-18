package me.proton.sync.crypto

/**
 * Which key each address signs with (KeyManager.unlockAddressKeysWithMailboxPassword). Pure, so it is tested without a
 * device.
 *
 * Proton's post-quantum opt-in gives every address a v6 key next to its v4 one, both flagged primary, and Proton keeps the
 * v4 key as the address's "fallback": its clients sign calendar events and mail with that v4 primary key (verified
 * 2026-12-18 on a test account: events made on the web after the opt-in carry a v4 signature by the address's v4 key).
 * Before 2.2.9 the app signed with whichever key's ring was built last, which turned on the order the keys unlocked in and
 * could be the v6 one: a signature Proton's own clients never send there.
 *
 * Per address: its first active primary key that is not v6, else its first active primary key, else its first active key
 * that is not v6, else its first active key. "First" is the order Proton lists the keys in.
 */
internal object AddressSigningKeyChoice {

    /** One address key as the choice sees it: [version] is the OpenPGP key version (4 or 6; 0 when unknown). */
    class Candidate(
        val id: String,
        val email: String?,
        val active: Boolean,
        val primary: Boolean,
        val version: Int
    )

    /** The ids of the keys the addresses sign with: one per address that has an active key. */
    fun preferred(keys: List<Candidate>): Set<String> =
        keys.filter { it.active }
            .groupBy { it.email?.lowercase() }
            .values
            .mapNotNull { group ->
                (group.firstOrNull { it.primary && it.version != 6 }
                    ?: group.firstOrNull { it.primary }
                    ?: group.firstOrNull { it.version != 6 }
                    ?: group.firstOrNull())?.id
            }
            .toSet()
}

/**
 * Which of the account's user keys its own contact cards are written with (SyncUtils.loadAllUserKeys,
 * KeyManager.useUserKeyForWrites): the first active primary key this app can read, else the first active key it can read,
 * as the sign-in picks the key it unlocks first (SrpAuthHandler.fetchAndUnlockUserKeys). After the post-quantum opt-in
 * that is the v6 key, which is what Proton's web client writes cards with (its userKeys[0]). Pure, so it is tested
 * without a device.
 */
internal object UserKeyChoice {

    /** One user key as the choice sees it. */
    class Candidate(val id: String, val active: Boolean, val primary: Boolean, val readable: Boolean)

    /** The id of the key cards are written with, or null when no active key can be read. */
    fun forWrites(keys: List<Candidate>): String? {
        val active = keys.filter { it.active }
        val primaries = active.filter { it.primary }.ifEmpty { active }
        return (primaries.firstOrNull { it.readable } ?: active.firstOrNull { it.readable })?.id
    }
}
