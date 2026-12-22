package me.proton.sync.calendar

import me.proton.sync.SecretFields

/**
 * The ORGANIZER line an upload writes into an event's signed part (B-102).
 *
 * Proton's web client refuses to save a repeating event with "All events" when the organiser it rebuilds from the
 * stored line differs from that line: it compares the mailto value and the CN exactly
 * (getUpdateSingleEditMergeVevent and getIsEquivalentOrganizer in WebClients), and it rebuilds a line without a CN
 * as CN=<address>. A Proton guest answering such a series in Proton Calendar web goes through the same check. So
 * every ORGANIZER line written here carries a non-empty CN, and Proton's own line goes back as it is.
 *
 * Neither Proton client writes an ORGANIZER into an event without guests: web adds one with the first guest (as
 * the calendar's address, CN its display name) and Proton for Android the same (CN the address). An organiser on
 * an event without guests makes Proton web treat it as an invitation, which on a shared calendar nobody can then
 * edit there. So the user's own organiser is left out of an event without guests, while someone else's (an
 * imported event, the owner of a shared calendar) is kept.
 */
internal object OrganizerLines {

    /** What to write: [line] without CRLF ("" for none), and [organizer], the address the event's organiser is. */
    data class Decision(val line: String, val organizer: String) {
        /** Only whether each is there (2.2.10, B-117): the line holds the organiser's name and address. */
        override fun toString(): String = "Decision(line=${SecretFields.shown(line)}, organizer=${SecretFields.shown(organizer)})"
    }

    /**
     * Decide the line for one upload.
     *
     * [phoneOrganizer] is the organiser as the phone row gives it (the calendar's address for the user's own),
     * [userOwned] whether that is the user. [hasGuests]: guests left once the user's own rows are dropped.
     * [protonLine] is Proton's stored ORGANIZER line, unfolded: "" when Proton's copy has none (a new event
     * included), null when not known. [isOwnAddress] tells the user's own addresses.
     *
     * Proton's organiser, when it has one, is kept (with a CN added if it lacks one), except that the user's
     * own organiser is left out of an event without guests. Without one, an event with guests gets the phone's
     * organiser with CN = the address, as Proton for Android writes it. Not knowing Proton's line, the phone's
     * organiser stands for it: the download wrote Proton's address into the row.
     */
    fun decide(
        phoneOrganizer: String,
        userOwned: Boolean,
        hasGuests: Boolean,
        protonLine: String?,
        isOwnAddress: (String) -> Boolean
    ): Decision {
        val protonAddress = protonLine?.let { addressOf(it) }
        if (protonLine != null && protonAddress != null) {
            if (!hasGuests && isOwnAddress(protonAddress)) return Decision("", protonAddress)
            return Decision(withCn(protonLine, protonAddress), protonAddress)
        }
        val known = protonLine != null
        val write = hasGuests || (!known && !userOwned)
        return Decision(if (write) build(phoneOrganizer) else "", phoneOrganizer)
    }

    /** A line for [address] with CN = [cn] when it is not blank, else the address. */
    fun build(address: String, cn: String? = null): String =
        "ORGANIZER;CN=${CalendarInviteSender.icsParamValue(cn?.takeIf { it.isNotBlank() } ?: address)}:mailto:$address"

    /** The address of an ORGANIZER line ("ORGANIZER;CN=x:mailto:a@b" gives "a@b"), or null when it has none. */
    fun addressOf(line: String): String? {
        val parts = split(line) ?: return null
        val value = parts.third.trim()
        val address = if (value.startsWith("mailto:", ignoreCase = true)) value.substring(7).trim() else value
        return address.takeIf { it.isNotEmpty() }
    }

    /** The CN of an ORGANIZER line without its quotes, or null when it has none. */
    fun cnOf(line: String): String? {
        val params = split(line)?.second ?: return null
        return params.firstNotNullOfOrNull { p ->
            val eq = p.indexOf('=')
            if (eq > 0 && p.substring(0, eq).trim().equals("CN", ignoreCase = true)) unquote(p.substring(eq + 1)) else null
        }
    }

    /**
     * [line] as it is when its CN is not empty, else the same line with CN = [address] (its other parameters and
     * its value kept exactly), which Proton's web client then rebuilds unchanged.
     */
    fun withCn(line: String, address: String): String {
        if (!cnOf(line).isNullOrEmpty()) return line
        val (_, params, value) = split(line) ?: return build(address)
        val others = params.filterNot { p ->
            val eq = p.indexOf('=')
            eq > 0 && p.substring(0, eq).trim().equals("CN", ignoreCase = true)
        }
        return buildString {
            append("ORGANIZER;CN=").append(CalendarInviteSender.icsParamValue(address))
            others.forEach { append(';').append(it) }
            append(':').append(value)
        }
    }

    /** Name, parameters and value of a content line: the value starts at the first ':' outside quotes. */
    private fun split(line: String): Triple<String, List<String>, String>? {
        val text = line.trimEnd('\r', '\n')
        var inQuotes = false
        var colon = -1
        val cuts = mutableListOf<Int>()
        for ((i, c) in text.withIndex()) {
            when {
                c == '"' -> inQuotes = !inQuotes
                !inQuotes && c == ';' -> cuts.add(i)
                !inQuotes && c == ':' -> { colon = i; break }
            }
        }
        if (colon < 0) return null
        val bounds = cuts + colon
        val name = text.substring(0, bounds.first())
        if (!name.trim().equals("ORGANIZER", ignoreCase = true)) return null
        val params = bounds.zipWithNext { a, b -> text.substring(a + 1, b) }.filter { it.isNotBlank() }
        return Triple(name, params, text.substring(colon + 1))
    }

    private fun unquote(value: String): String {
        val v = value.trim()
        return if (v.length >= 2 && v.startsWith('"') && v.endsWith('"')) v.substring(1, v.length - 1) else v
    }
}
