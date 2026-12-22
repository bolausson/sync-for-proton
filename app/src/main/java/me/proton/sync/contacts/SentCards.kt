package me.proton.sync.contacts

import me.proton.sync.api.models.ContactCard
import java.security.MessageDigest

/**
 * What an update of a contact leaves in its sync record while Proton's answer is out (ContactSyncEntity.sentCards; 2.2.10,
 * found in round 10). The update notes what it sends before it goes ([noteOf]), and its answer writes the record anew,
 * without the note. A note still there is an update whose answer never came: the connection was cut, or the app ended,
 * before or after Proton took it.
 *
 * Taken by Proton, the contact is newer there than its record says, and the edit still waits on the phone. Through 2.2.9
 * the next sync read that as a change on both sides and asked which version to keep, although both were the same edit; and
 * a contact the one-time re-sign had sent, with no edit waiting, came down again, which deletes what only the phone has
 * (LegacyPhoneCopies). Now that sync reads Proton's copy first (ContactsSyncAdapter.takeLostAnswers). Is it the one sent
 * ([digestOf]), the record takes Proton's time: nothing changed there but by this app. The edit still goes up, with
 * whatever the user changed since. Any other copy was changed on Proton after all, and is asked about as before.
 *
 * Proton keeps the text of a signed card as it gets it, and web checks the signature over that text as received (WebClients
 * contacts/decrypt.ts). An armored PGP text it packs anew (read from its answers on a phone, 2026-12-21): with lines of 60
 * characters, where this app sends 64, and an encrypted card of more than 32 KB, one with a photo, as one packet of a known
 * length, where this app sends pieces. Compared as sent, a lost answer still brought the question. So an encrypted card is
 * known by its signature, made over the text inside it, and a signature by what it holds ([body]). Digests only, never a
 * value. Pure.
 */
internal object SentCards {

    /**
     * A note: the [digest] of the cards sent ([digestOf]), and for a phone edit's update which of Proton's listed fields
     * and photos the phone shows once Proton took it ([shown], ShownFields.text), which the step after the upload writes
     * otherwise (PhoneCopyStore.settle): without it, a nickname typed in the edit that got lost and deleted since would come
     * back from Proton as one the phone never showed. Null for an update that sent Proton's own content back.
     */
    class Note(
        val digest: String, val shown: String?,
        /** The groups the update named, as the record keeps them (ContactSyncEntity.serverLabels); null in a note of an older version (2.2.11). */
        val labels: String? = null
    )

    /** The note of an update that sends [cards], as the record keeps it; null when these leave nothing to know them by. */
    fun noteOf(cards: List<ContactCard>, shown: ShownFields?, labels: Set<String>? = null): String? = digestOf(cards)?.let { digest ->
        listOfNotNull(digest + labels?.let { ":" + ContactsSyncAdapter.labelKey(it.toList()) }.orEmpty(), shown?.text()).joinToString(" ")
    }

    /** The note [text] keeps, null for none. */
    fun read(text: String?): Note? = text?.takeIf { it.isNotBlank() }?.let { note ->
        val head = note.substringBefore(' ')
        Note(head.substringBefore(':'), note.substringAfter(' ', "").takeIf { it.isNotEmpty() }, if (':' in head) head.substringAfter(':') else null)
    }

    /**
     * A digest of [cards] that tells whether Proton holds the ones sent, by their signatures: the user's key makes them over
     * the text of a card, anew with every update, and Proton can neither write nor change them. With them the text of a card
     * that is only signed, and nothing of an encrypted text, which Proton packs anew. The cleartext card, a contact's groups
     * by name, is left out. In any order, and without what says nothing: the line ends and the whitespace at the end of a
     * text, and how a signature is wrapped ([body]). Null when no card is signed.
     */
    fun digestOf(cards: List<ContactCard>): String? {
        fun plain(text: String?): String = text.orEmpty().replace("\r\n", "\n").trimEnd()
        val sealed = cards.filter { it.type != ContactCard.TYPE_CLEARTEXT }
        if (sealed.all { it.signature.isNullOrBlank() }) return null
        val parts = sealed.map { card ->
            val text = if (body(card.data) == null) plain(card.data) else ""
            listOf("${card.type}", text, card.signature?.let { body(it) } ?: plain(card.signature)).joinToString("\u0000")
        }
        return MessageDigest.getInstance("SHA-256").digest(parts.sorted().joinToString("\u0001").toByteArray(Charsets.UTF_8))
            .take(16).joinToString("") { "%02x".format(it) }
    }

    /**
     * What the armored PGP text [text] holds, whoever wrapped it: its Base64 in one line, without the lines around it, the
     * header lines (`Version: ...`) and the checksum, which only repeats the rest. Null for any other text.
     */
    internal fun body(text: String): String? {
        val lines = text.trim().lines().map { it.trim() }
        if (lines.size < 3 || !lines.first().startsWith("-----BEGIN PGP ") || !lines.last().startsWith("-----END PGP ")) return null
        return lines.drop(1).dropLast(1).filterNot { line -> ':' in line || (line.length == 5 && line.startsWith("=")) }.joinToString("")
    }

    /**
     * The contacts (Proton ids) whose next update loses its answer once Proton took it, as a cut connection does, for the
     * device check: set only by the debug fixture contact-fixture lose-answer (ContactCardFixture), which
     * SyncSettingsActivity.handleDebugCommand never runs in a release build; null otherwise, and again when the app's
     * process ends.
     */
    @Volatile
    var debugLosing: Set<String>? = null

    /** Throws, once, for a contact [debugLosing] names: Proton has answered its update. */
    fun loseAnswerIfDebug(protonContactId: String) {
        val losing = debugLosing ?: return
        if (protonContactId !in losing) return
        debugLosing = (losing - protonContactId).takeIf { it.isNotEmpty() }
        throw java.io.IOException("contact-fixture lose-answer: the answer to the update of contact $protonContactId is dropped")
    }
}
