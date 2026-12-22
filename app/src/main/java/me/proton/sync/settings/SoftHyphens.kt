package me.proton.sync.settings

/**
 * Soft hyphens in the app's own labels (2.2.10, B-032).
 *
 * Android breaks a word that does not fit its line at the hyphenation points the rules for the word's language give,
 * and only in a view that hyphenates: every MaterialButton (the theme's materialButtonStyle), the overview's tiles and
 * counts, and a toolbar title that ToolbarTitle lets wrap (2.2.3); since 2.2.10 also the short labels (the owner's
 * choice, per label): the rows' titles and values, the switches' and boxes' labels, the headings, the overview's, the
 * empty states' and the sign-in screen's titles, the footer's links (Widget.SyncForProton.Label) and every dialog's
 * title (LabelHyphenation). Paragraphs and messages do not. Android 12 has such rules for only 13 of the app's
 * 25 languages (Italian, Dutch, Czech, Swedish, Greek, Slovak, Latvian and Lithuanian came with 13, Polish with 14;
 * Romanian, Finnish and Maltese have none on any version), and no version applies them to a word with a hyphen in it.
 * A word like that, too wide for its line at a large font size, was split between two letters with no mark: Polish
 * "Autoprzewijanie" on the log viewer, the Finnish tiles on the overview at font size 2.0.
 *
 * The translations of those labels carry soft hyphens (U+00AD, written as an escape in the string files) between their
 * syllables. A soft hyphen is invisible and takes no room; in a view that hyphenates it is a break point, used only
 * when the word does not fit, and drawn there as a hyphen. A word that has one is broken at its soft hyphens alone, on
 * every version, so they are set where the rules Android 13 and later have for the language break it (corrected where
 * those split a word badly: Czech and Slovak "sy-n-chro", Lithuanian "ch", Swedish "Tredjepart-sli-cen-ser"), and by
 * each language's syllable rules for Polish, Romanian, Finnish and Maltese. SoftHyphenStringsTest keeps them inside
 * words, out of English and out of every string that is not such a label.
 *
 * A soft hyphen takes no room of its own, but Android spaces it as a letter: a view's letter spacing comes after every
 * character of a word, so each soft hyphen widens its word by one step of it, at every font size (found by the review of
 * B-032). Material's buttons step 0.089em (Ghost and Danger, the theme's default button, text buttons and every dialog's
 * buttons), about 1.4dp at the app's button size, which turned the Dutch "telefoon" into "te le foon". Such a view shows
 * a label without them until a word needs them ([widens], [Shown], SoftHyphenViews). The app's own buttons (0.01em) and
 * titles (-0.02em, 0.0125em) add a pixel at most, and the tiles, counts and labels none: they show the labels as they
 * are. The section labels' 0.06em would show them, so those carry none.
 *
 * Which words carry them (2.2.10, B-032, the labels): a word of a language without Android 12 rules, and a part of a
 * hyphenated word in any language, that is wider than the narrowest place its label is shown at Android's font size 2.0
 * (linear, as Android 12 scales) on a 360dp phone, beside the longest value of its row; SoftHyphenStringsTest keeps the
 * longest of them so.
 */
internal object SoftHyphens {
    /** U+00AD SOFT HYPHEN. */
    const val CHAR = '\u00AD'

    /**
     * The letter spacing, in ems, up to which a soft hyphen stays invisible: at most a pixel at the button size, with
     * the app's own buttons' 0.01em and its titles' -0.02em and 0.0125em. Material's 0.0892857em is four times that.
     */
    const val TRACKING_LIMIT = 0.02f

    /** Whether soft hyphens show, widening their words, in a view whose letter spacing is [letterSpacing] ems. */
    fun widens(letterSpacing: Float): Boolean = kotlin.math.abs(letterSpacing) > TRACKING_LIMIT

    /**
     * [text] without its soft hyphens: what a view that [widens] them shows until a word needs them ([Shown]), and a
     * label that leaves the screens: the name a new contact filter rule starts with is the Add rule button's label
     * (ContactFilterRulesActivity.blankRule), and a name is stored, exported and edited; a notification's action and
     * the copied log's label are drawn or read by other apps.
     */
    fun strip(text: String): String = text.replace(CHAR.toString(), "")

    /**
     * What one view that [widens] soft hyphens shows of a label that has them: the label without them, and with them
     * only once that version, laid out, splits a word between two letters with no hyphen. That is B-032's case: a large
     * font size where Android has no hyphenation rules for the language, or a word with a hyphen in it. Where Android
     * hyphenates the word by its rules, the label stays without them. [next] is asked with what the view shows before
     * each frame (SoftHyphenViews skips the frame of a change, so the next one lays the new text out). A label the
     * screen sets changes the view's text [MAX_CHANGES] times at most: without them, with them, and once the view has
     * grown wider without them again and, if a word still does not fit, with them; so no layout can keep frames skipped.
     */
    class Shown {
        /** The view's label with its soft hyphens, while the view shows it, with or without them. */
        private var label: String? = null

        /** [label] without its soft hyphens. */
        private var plain: String? = null

        /** Whether the view shows [label] itself; and the width it had when it took it. */
        private var full = false
        private var fullWidth = 0

        /** The changes made to the view's text for [label]. */
        private var changes = 0

        /** The label the view shows without its soft hyphens for now: null when none, or shown with them. */
        val heldBack: String? get() = if (full) null else label

        /**
         * The text the view is to show instead of [shown], laid out [width] pixels wide, or null to leave it.
         * [splitsWord] tells whether the view, as it is laid out now, splits a word between two letters with no hyphen.
         */
        fun next(shown: String, width: Int, splitsWord: () -> Boolean): String? {
            val current = label
            if (current != null && full && shown == current) {
                // Wider than when its words needed the soft hyphens (a parent that grew): try without them again.
                if (width <= fullWidth || changes >= MAX_CHANGES) return null
                full = false
                changes++
                return plain
            }
            if (shown.indexOf(CHAR) >= 0) {
                // A label the screen set, the same one again included.
                label = shown
                plain = strip(shown)
                full = false
                changes = 1
                return plain
            }
            if (current == null || shown != plain) {
                // A text without soft hyphens of its own, set by the screen.
                label = null
                plain = null
                full = false
                return null
            }
            if (changes >= MAX_CHANGES || !splitsWord()) return null
            full = true
            fullWidth = width
            changes++
            return current
        }
    }

    /** See [Shown]. */
    const val MAX_CHANGES = 4

    /** Where a line of a laid-out text ends, as [breakAt] tells it (SoftHyphenViews; the debug verb word-breaks). */
    enum class Break {
        /** At white space: between two words. */
        BETWEEN_WORDS,

        /** After a hyphen the text has. */
        AT_HYPHEN,

        /** At a soft hyphen, drawn as a hyphen. */
        AT_SOFT_HYPHEN,

        /** Between two letters, with the hyphen Android adds from the language's rules. */
        HYPHENATED,

        /** Between two letters with no hyphen: the word split anywhere, which this item is about. */
        MID_WORD,

        /** Anything else: after a slash or another sign, between digits, at the start or the end of the text. */
        OTHER,
    }

    /**
     * Whether a line that ends with [lineBreak] breaks inside a word: at a soft hyphen, at a syllable with the hyphen
     * Android adds, or between two letters with no hyphen. Not between words, after a hyphen the text has, or elsewhere
     * (LabelFieldRow puts its label above the field rather than break a word of it beside the field).
     */
    fun insideWord(lineBreak: Break): Boolean =
        lineBreak == Break.AT_SOFT_HYPHEN || lineBreak == Break.HYPHENATED || lineBreak == Break.MID_WORD

    /**
     * How a line that ends before index [end] of [text] (the first character of the next line) breaks, [hyphenDrawn]
     * telling whether Android drew a hyphen at the end of that line.
     */
    fun breakAt(text: CharSequence, end: Int, hyphenDrawn: Boolean): Break {
        if (end <= 0 || end >= text.length) return Break.OTHER
        val before = text[end - 1]
        val after = text[end]
        return when {
            before.isWhitespace() || after.isWhitespace() -> Break.BETWEEN_WORDS
            before == CHAR -> Break.AT_SOFT_HYPHEN
            before == '-' || before == '\u2010' -> Break.AT_HYPHEN
            !before.isLetter() || !after.isLetter() -> Break.OTHER
            hyphenDrawn -> Break.HYPHENATED
            else -> Break.MID_WORD
        }
    }

    /**
     * The word of [text] that a line break at [end] falls into, with "|" where it breaks and without its soft hyphens:
     * for the debug log, which names the app's own labels only.
     */
    fun wordAround(text: CharSequence, end: Int): String {
        var from = end.coerceIn(0, text.length)
        while (from > 0 && !text[from - 1].isWhitespace()) from--
        var to = end.coerceIn(0, text.length)
        while (to < text.length && !text[to].isWhitespace()) to++
        return strip(text.substring(from, end.coerceIn(from, to))) + "|" + strip(text.substring(end.coerceIn(from, to), to))
    }
}
