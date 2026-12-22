package me.proton.sync.crypto

/**
 * Which account a key of KeyManager's maps belongs to (2.2.10, from the round 6 sign-in fixes).
 *
 * KeyManager keeps an account's rings and marks under keys built from its name: the name alone in the maps that hold
 * nothing else (each cleared by its exact name), or "<name>:" and what the map keeps ([Shape]). Account names are free
 * text, and until 2.2.10 a colon was allowed in them (the alias prompt at a sign-in, the Display name rename; a backup
 * restores any), so a key starting with "<name>:" is not always that account's:
 *  - an account "work" and one called "work:team": "work:team:cal:<id>" and every other key of "work:team" start with
 *    "work:", and KeyManager.clearKeyRing("work") closed them all. The accounts listener drops the keys of every name
 *    that is no account (ProtonSyncApp), so the sweep after a sign-in typed "work", a removal or a rename of "work" took
 *    the address and calendar rings of "work:team" with it, and its syncs failed on closed rings;
 *  - the other way round, "work:cal:<id>", the ring of a calendar of "work", starts with "work:cal:", and clearing an
 *    account called "work:cal" closed it.
 * So a key belongs to the account, among the names keys are held under, whose name the key starts with (and a colon) and
 * whose rest has the shape the map keeps: for "work:team:cal:<id>" that is "work:team" ("team:cal:<id>" is no calendar
 * key's rest), for "work:cal:<id>" it is "work" ("<id>" is none either). Where several fit, the longest name; where none
 * does (a key of no shape this app writes), the longest name the key starts with. With no other name the key starts with
 * (every account name without a colon) that is the account itself: what clearKeyRing dropped until then.
 *
 * No two accounts' keys are the same key in any map: the account-level signing slot is "<name>:" (KeyManager.accountSlot,
 * review finding R7-ACC-REV-3), never an address slot "<name>:<address>". It was the name alone up to then, and the
 * address "b@x" of an account "a" signed from "a:b@x", the account-level slot of an account called "a:b@x", so the two
 * took it from each other. No new account name holds a colon since 2.2.10 (account.AccountIdentity.hasKeySeparator: the
 * alias prompt and the rename refuse one); an account named so before, or restored from a backup, keeps its name, and
 * this keeps its keys apart from the others'. Pure, for KeyRingSignOutTest.
 */
internal object AccountKeyNames {

    /** What follows "<account>:" in the keys of one of KeyManager's maps. */
    enum class Shape(private val rest: Regex) {
        /** "<account>:<hash of a key>": a key's mark in the account ring or the card check ring, a calendar key unlocked. */
        MARK(Regex("-?[0-9]+")),

        /** "<account>:" (its account-level signing ring, nothing after the colon) or "<account>:<address>": the signing slots. */
        ACCOUNT_OR_ADDRESS(Regex("[^:]*")),

        /** "<account>:<address>": the ring an address encrypts its own copies to. */
        ADDRESS(Regex("[^:]*")),

        /** "<account>:<address>:<hash of a key>": an address key's own signing ring, and the claim of its build. */
        ADDRESS_KEY(Regex("[^:]*:-?[0-9]+")),

        /** "<account>:cal:<calendar id>": a calendar's encryption ring, and the key that holds it. */
        CALENDAR(Regex("cal:[^:]+"));

        /** Whether [rest], what follows "<account>:" in a key, has this shape. */
        fun fits(rest: String): Boolean = this.rest.matches(rest)
    }

    /**
     * The name among [names] that [key], of a map whose keys have [shape], belongs to: of the names it starts with followed
     * by a colon, the longest whose rest [Shape.fits], else the longest of them; null when it is none of them.
     */
    fun ownerOf(key: String, shape: Shape, names: Collection<String>): String? {
        val candidates = names.filter { key.startsWith("$it:") }
        val fitting = candidates.filter { shape.fits(key.substring(it.length + 1)) }
        return fitting.ifEmpty { candidates }.maxByOrNull { it.length }
    }

    /**
     * Whether [key], of a map whose keys have [shape], is [accountName]'s ([ownerOf]), with [otherNames] the other names
     * keys are held under now (KeyManager.accountNames).
     */
    fun owns(key: String, accountName: String, shape: Shape, otherNames: Collection<String>): Boolean =
        ownerOf(key, shape, otherNames + accountName) == accountName
}
