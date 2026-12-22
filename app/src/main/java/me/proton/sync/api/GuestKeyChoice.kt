package me.proton.sync.api

/**
 * Which public key a guest's invitation and their copy of a shared event are encrypted to, read from Proton's answer to
 * `GET core/v4/keys/all` the way Proton's web reads it (2.2.10, review finding INV-6). Pure, so it is tested without a
 * device; calendar.GuestKeyLookup asks Proton and checks that the chosen key can be encrypted to on this phone.
 *
 * Up to 2.2.9 the app asked the older `GET keys?Email=` route and took its first key whenever it said RecipientType 1
 * ([protonRecipientKey]), whatever that key's flags, and that route lists a post-quantum guest's v4 key first. Proton's
 * web left that route in 2023 (WebClients 822e8c3925: "GET /keys has been deprecated, and the MX info is needed for
 * handling e2ee disabled addresses") and reads `keys/all` like this (getPublicKeysEmailHelperWithKT,
 * getContactPublicKeyModel, sortApiKeys, extractEncryptionPreferencesInternal):
 * - [forMail]: a Proton guest is an address whose own keys take email ([ApiKey.takesEmail]), else one with unverified
 *   Proton keys or catch-all keys that take email. A Proton address none of whose keys take email (end-to-end
 *   encryption off for mail, as forwarding to an outside address sets it) and whose domain receives at Proton
 *   ([AllKeys.protonMx]) gets its email as an outside guest does. Everyone else is an outside guest; keys published
 *   outside Proton (WKD, KOO) never make a Proton guest.
 * - [candidates]: of a Proton guest's keys the web takes the first in its order (not compromised, not obsolete,
 *   primary, then the preferred version: v6 for email, v4 otherwise) and refuses the guest when that key is
 *   compromised, obsolete or cannot be encrypted to. So the first candidate is the web's key.
 * - A shared event's AddressKeyPacket goes to the same key as the guest's email (calendar inviteActions.ts
 *   getAddedAttendeesPublicKeysMap). For a Proton address with end-to-end encryption off for mail the web asks again with
 *   InternalOnly=1 and takes from all of the address's keys, v4 first ([forSharedEvent]).
 *
 * Not copied from the web, and so never read here: keys pinned in the user's own contacts (the app does not read
 * contact keys) and key transparency (the SignedKeyList is not verified).
 */
internal object GuestKeyChoice {

    /** Key flags (WebClients KEY_FLAG, go-proton-api KeyState): signatures by the key can be trusted. */
    const val FLAG_NOT_COMPROMISED = 1

    /** The key may still be encrypted to. */
    const val FLAG_NOT_OBSOLETE = 2

    /** The key does not take email: a product without mail, an outside address, or end-to-end encryption off for mail. */
    const val FLAG_EMAIL_NO_ENCRYPT = 4

    /** A key's Source when Proton itself holds it (WebClients API_KEY_SOURCE.PROTON; 1 is WKD, 2 KOO). */
    const val SOURCE_PROTON = 0

    /** One key of the answer, as this phone read it: [version] is its OpenPGP version (4 or 6). */
    class ApiKey(val armored: String, val flags: Int, val primary: Boolean, val version: Int) {
        /** Not marked as refusing email (WebClients supportsMail). */
        val takesEmail: Boolean get() = (flags and FLAG_EMAIL_NO_ENCRYPT) == 0

        /** Neither compromised nor obsolete: what the web calls valid for sending, short of the encryption check. */
        val usable: Boolean get() = (flags and FLAG_NOT_COMPROMISED) != 0 && (flags and FLAG_NOT_OBSOLETE) != 0
    }

    /**
     * What the choice reads of one answer: the address's own keys (`Address.Keys`), the catch-all address's
     * (`CatchAll.Keys`), the unverified keys Proton holds (`Unverified.Keys` with Source 0) and `ProtonMX`.
     * [outsideKeys] counts the unverified keys published outside Proton, which are never parsed: an outside guest's
     * invitation goes unencrypted whatever they hold. [unreadable] counts the key entries this phone could not read,
     * left out as the web leaves out a key it cannot import: a key the bridge cannot parse, and an entry that carries
     * no key at all, which before 2.2.10's review (finding CG-2) was dropped uncounted.
     */
    class AllKeys(
        val address: List<ApiKey>,
        val catchAll: List<ApiKey>,
        val unverified: List<ApiKey>,
        val protonMx: Boolean,
        val outsideKeys: Int,
        val unreadable: Int
    )

    enum class Kind {
        /** A Proton guest: their email and their copy of the event are encrypted to one of [Guest.keys]. */
        PROTON,

        /** A Proton address with end-to-end encryption off for mail: its email goes as an outside guest's does. */
        PROTON_NOT_FOR_MAIL,

        /** Anyone else: an unencrypted email and no copy of the event. */
        OUTSIDE
    }

    /** Who the guest is, and the keys a Proton guest's key is chosen from ([candidates]). */
    class Guest(val kind: Kind, val keys: List<ApiKey>, val catchAll: Boolean = false)

    /**
     * The answer as the choice reads it, or null when it is of a shape this app does not understand: no `Address.Keys`
     * list, which every answer of the route has (the web reads it unconditionally), or a list whose entries all carry
     * no `PublicKey`. calendar.GuestKeyLookup then asks the older route; before 2.2.10's review (finding CG-2) entries
     * without a key were dropped, so such an answer made every Proton guest an outside one without a word. An empty
     * list is an ordinary answer (an outside address). [versionOf] reads a key's OpenPGP version, 0 or less when this
     * phone cannot read the key (KeyManager.keyVersion).
     */
    fun parse(body: Map<*, *>?, versionOf: (String) -> Int): AllKeys? {
        if (body == null) return null
        val addressKeys = ((body["Address"] as? Map<*, *>)?.get("Keys") as? List<*> ?: return null).map(::entry)
        if (addressKeys.isNotEmpty() && addressKeys.all { it.armored == null }) return null
        val unverified = keysIn(body["Unverified"]).map(::entry)
        val proton = unverified.filter { it.source == SOURCE_PROTON }
        var unreadable = 0
        fun read(entries: List<Entry>): List<ApiKey> = entries.mapNotNull { e ->
            val armored = e.armored
            val version = if (armored == null) 0 else versionOf(armored)
            if (armored == null || version <= 0) {
                unreadable++
                null
            } else {
                ApiKey(armored, e.flags, e.primary, version)
            }
        }
        return AllKeys(
            address = read(addressKeys),
            catchAll = read(keysIn(body["CatchAll"]).map(::entry)),
            unverified = read(proton),
            protonMx = truthy(body["ProtonMX"]),
            outsideKeys = unverified.size - proton.size,
            unreadable = unreadable
        )
    }

    /**
     * Who [all] makes the guest for their email, as Proton's web decides it for one (getPublicKeysEmailHelperWithKT with
     * internalKeysOnly and includeInternalKeysWithE2EEDisabledForMail false), and the keys their key is chosen from.
     */
    fun forMail(all: AllKeys): Guest {
        if (all.address.isNotEmpty()) {
            val forEmail = all.address.filter { it.takesEmail }
            if (forEmail.isNotEmpty()) return Guest(Kind.PROTON, forEmail)
            if (all.protonMx) return Guest(Kind.PROTON_NOT_FOR_MAIL, emptyList())
        }
        return protonElsewhere(all) ?: Guest(Kind.OUTSIDE, emptyList())
    }

    /**
     * Who [all], the answer to InternalOnly=1, makes a Proton address with end-to-end encryption off for mail, for the
     * key its copy of a shared event is wrapped to: the web's second question (getAddedAttendeesPublicKeysMap asks
     * getEncryptionPreferences with intendedForEmail false, so includeInternalKeysWithE2EEDisabledForMail), which keeps
     * every key of the address, those refusing email included.
     */
    fun forSharedEvent(all: AllKeys): Guest {
        if (all.address.isNotEmpty() && (all.address.any { it.takesEmail } || all.protonMx)) {
            return Guest(Kind.PROTON, all.address)
        }
        return protonElsewhere(all) ?: Guest(Kind.OUTSIDE, emptyList())
    }

    /**
     * The keys a Proton guest's key is chosen from, best first: the usable ones (neither compromised nor obsolete) in
     * the web's order (sortApiKeys: primary first, then the [preferV6] version, v6 for email and v4 otherwise, then as
     * Proton lists them). The web takes the first key of its order and refuses the guest when that one is not usable,
     * and since unusable keys sort last that is this list's first key, or none. Empty when no key is usable.
     */
    fun candidates(keys: List<ApiKey>, preferV6: Boolean): List<ApiKey> {
        val preferred = if (preferV6) 6 else 4
        return keys.filter { it.usable }.sortedWith(compareBy<ApiKey>({ !it.primary }, { it.version != preferred }))
    }

    /** Unverified Proton keys, then catch-all keys, that take email: the web's later ways to a Proton guest. */
    private fun protonElsewhere(all: AllKeys): Guest? {
        all.unverified.filter { it.takesEmail }.takeIf { it.isNotEmpty() }?.let { return Guest(Kind.PROTON, it) }
        all.catchAll.filter { it.takesEmail }.takeIf { it.isNotEmpty() }?.let { return Guest(Kind.PROTON, it, catchAll = true) }
        return null
    }

    /**
     * One key entry as the answer gives it, before this phone reads the key. [armored] is null when the entry carries
     * none (no `PublicKey` text, or no object at all): kept, so that [parse] counts it (2.2.10, review finding CG-2).
     */
    private class Entry(val armored: String?, val flags: Int, val source: Int?, val primary: Boolean)

    private fun keysIn(part: Any?): List<*> = (part as? Map<*, *>)?.get("Keys") as? List<*> ?: emptyList<Any>()

    private fun entry(raw: Any?): Entry {
        val map = raw as? Map<*, *>
        val armored = (map?.get("PublicKey") as? String)?.takeIf { it.isNotBlank() }
        // A missing Flags reads as 0, so the key is neither trusted nor encrypted to, as the web's bit tests read it.
        val flags = (map?.get("Flags") as? Number)?.toInt() ?: 0
        return Entry(armored, flags, (map?.get("Source") as? Number)?.toInt(), truthy(map?.get("Primary")))
    }

    /** Gson hands JSON numbers over as Double and booleans as Boolean; Proton sends Primary as 1 or 0, ProtonMX as true or false. */
    private fun truthy(value: Any?): Boolean = when (value) {
        is Boolean -> value
        is Number -> value.toInt() != 0
        else -> false
    }
}
