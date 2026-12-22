package me.proton.sync

/**
 * Names that people and apps chose, in the app's log lines: a calendar's name, a contact filter rule's name and the
 * package of the app that wrote an event appear only while Verbose logging is on ([SyncLog.isVerboseEnabled], the app's
 * "Verbose logging" switch, SyncPreferences.KEY_VERBOSE_LOGGING), as its info text says. Otherwise a line names the
 * calendar or the rule by an id, which says nothing about the user, and the app as "another app" or "an app". The log goes
 * into Send report, and which health or booking app writes into someone's calendar, or what their calendars are called,
 * is theirs to share. Until 2.2.10 only the lines that 2.2.0 added kept to this; the calendar sync's older lines, the
 * range trim's and the backup's quoted every calendar's name (review finding F4 of B-117). A line logged only with
 * Verbose logging (SyncLog.d) may name them as it likes.
 */
internal object LogNames {

    /** Whether a log line may carry such a name now: only while Verbose logging is on. */
    fun shown(): Boolean = SyncLog.isVerboseEnabled()

    /** A calendar a line names on its own: its [name] quoted ('Home') while [shown], else "calendar <[id]>". */
    fun calendar(name: String?, id: Any?): String = when {
        shown() && !name.isNullOrBlank() -> "'$name'"
        id != null -> "calendar $id"
        else -> "a calendar"
    }

    /**
     * A calendar a line names by its [id] (the start of Proton's, or Android's row id) and, while [shown] and there is one,
     * its [name] after it: "calendar ab12cd34 ('Home')", else "calendar ab12cd34". The calendar sync's form, which keeps
     * the id in every line, so a calendar's lines read alike with Verbose logging on or off.
     */
    fun calendarWithId(id: Any, name: String?): String = "calendar $id${named(name)}"

    /** What follows a calendar's id in a line: " ('[name]')" while [shown] and there is a name, else nothing. */
    fun named(name: String?): String = if (shown() && !name.isNullOrBlank()) " ('$name')" else ""

    /** The app(s) that wrote an event ([writers], sanitized already) while [shown], else [instead]; null stays null. */
    fun app(writers: String?, instead: String = "another app"): String? = writers?.let { if (shown()) it else instead }
}
