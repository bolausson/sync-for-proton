package me.proton.sync.crypto

/**
 * A contact card's text read line by line, the one reading the app uses wherever what a card holds decides something
 * (2.2.10, B-120 review, finding B120-KEYFIELD-LINES): ContactCardSignature.hasKeyFields and withoutKeyFields, which
 * decide which pinned keys and encryption settings an upload built on Proton's copy carries, and
 * ContactDecryptor.mergeVCards, which builds the text that upload is built on. Until that review each of the three read
 * the lines its own way, so a card a server wrote could hold a KEY the check did not see and the merge took (a line led by
 * a space or a tab right after the first card's VERSION: a fold for the check, a property of its own for the merge; or a
 * name split by a fold), or one the check saw and the removal left in (key lines after lone carriage returns: lines of
 * their own for the check and the merge, part of one line for the removal). The upload then signed it with the primary
 * user key, and Proton Mail would have used it without asking. The third B-120 review (CON-UID-FOLD-KEY) found a fourth
 * reader: ContactDecryptor.withoutStrayUids, which drops an encrypted card's stray UID before the merge, read the lines on
 * its own, an empty line ended the UID for it, and the UID's fold stayed for the merge to join to the line before the
 * UID, while the check read the card before the drop. It reads them here too now, and the check reads what it leaves.
 *
 * The reading follows ez-vcard (vinnie), which reads the text the upload is built on, wherever that decides what a
 * property is: the text is split at CRLF, LF or a lone CR (Kotlin's lines()); empty lines are skipped; a line led by a
 * space or a tab continues the line before it in the same text (a fold), the empty lines between them not counting;
 * BEGIN:VCARD, END:VCARD and a VERSION line are no properties, and a fold of one of them, or one before any line, is
 * dropped (ez-vcard joins it to that line, which leaves it no property of the card either; the merge used to take it as
 * a property of its own, or join it to the last property of the card before it). A property's name is read from its
 * line unfolded, as ez-vcard reads it, and so is its value: nothing trimmed ([Line.unfolded]). Pure, so it is tested
 * without a device.
 */
internal object VCardLines {

    enum class Kind { BEGIN, END, VERSION, PROPERTY }

    /** One line of a card as read: its [kind] and [raw], its lines as they stand in the text (the first, then its folds). */
    class Line(val kind: Kind, val raw: List<String>) {

        /**
         * The line on one line, as ez-vcard reads it and the merge takes a property: its first line, then each fold without
         * the space or tab that leads it, nothing trimmed. Until 2.2.10 (found on a device) the first line was trimmed of
         * every whitespace character (Kotlin's trim()): a display name ending in a no-break space lost it on its way to the
         * phone, and so on to Proton with the next phone edit, and a value folded right after a space (a long note, as
         * ez-vcard and Proton's web fold one) lost that space. A line of whitespace only stays one, which holds no property.
         */
        val unfolded: String
            get() = raw.first() + folds()

        /**
         * Its name as it stands, its group included: what comes before the first ':' and the first ';' of the line
         * unfolded, nothing trimmed (ContactCardSignature.isKeyField trims it and drops the group).
         */
        val name: String
            get() = (raw.first() + folds()).substringBefore(':').substringBefore(';')

        private fun folds(): String = raw.subList(1, raw.size).joinToString("") { it.substring(1) }
    }

    /** [text]'s lines as read (see [VCardLines]), in order. */
    fun read(text: String): List<Line> {
        val lines = ArrayList<Line>()
        var raw: MutableList<String>? = null
        var kind = Kind.PROPERTY
        for (line in text.lines()) {
            if (line.isEmpty()) continue
            if (line[0] == ' ' || line[0] == '\t') {
                // A fold of the line before, kept only with a property; one of BEGIN, END or VERSION, or of no line, goes.
                if (kind == Kind.PROPERTY) raw?.add(line)
                continue
            }
            raw?.let { lines += Line(kind, it) }
            val trimmed = line.trim()
            kind = when {
                trimmed.equals("BEGIN:VCARD", ignoreCase = true) -> Kind.BEGIN
                trimmed.equals("END:VCARD", ignoreCase = true) -> Kind.END
                trimmed.startsWith("VERSION:", ignoreCase = true) -> Kind.VERSION
                else -> Kind.PROPERTY
            }
            raw = mutableListOf(line)
        }
        raw?.let { lines += Line(kind, it) }
        return lines
    }
}
