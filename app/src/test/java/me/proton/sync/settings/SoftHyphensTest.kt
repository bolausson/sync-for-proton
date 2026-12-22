package me.proton.sync.settings

import me.proton.sync.settings.SoftHyphens.Break
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * How a button's check (SoftHyphenViews) and the debug verb word-breaks (WordBreakDebug, 2.2.10, B-032) tell a word
 * split between two letters from the breaks that are fine, how the verb names the word, and what a button that spaces
 * its letters shows of a label with soft hyphens ([SoftHyphens.Shown]). Made-up texts.
 */
class SoftHyphensTest {

    private val shy = SoftHyphens.CHAR

    /** A Dutch Ghost button's label ("Remove from phone"), as its translation carries it. */
    private val label = "Van te${shy}le${shy}foon ver${shy}wij${shy}de${shy}ren"
    private val plain = "Van telefoon verwijderen"

    @Test
    fun `soft hyphens show in Material's letter spacing, not in the app's own`() {
        // Android puts a view's letter spacing after a soft hyphen as after any letter. Material's buttons (Ghost,
        // Danger, the theme's default button, text buttons, dialog buttons) step 0.0892857em, about 1.4dp at 15.5sp.
        assertTrue(SoftHyphens.widens(0.0892857143f))
        // The app's filled, Soft and Quiet buttons, its screen titles, Headline6 titles and plain text: a pixel at most.
        assertFalse(SoftHyphens.widens(0.01f))
        assertFalse(SoftHyphens.widens(-0.02f))
        assertFalse(SoftHyphens.widens(0.0125f))
        assertFalse(SoftHyphens.widens(0f))
        // The section labels' 0.06em would show them (they carry none: SoftHyphenStringsTest).
        assertTrue(SoftHyphens.widens(0.06f))
    }

    @Test
    fun `a label is shown without its soft hyphens while no word splits`() {
        val shown = SoftHyphens.Shown()
        // The label as the layout or the screen set it: it loses them before it is laid out.
        assertEquals(plain, shown.next(label, 0) { error("not laid out yet") })
        assertEquals(label, shown.heldBack)
        // Laid out, every word fits: it stays so, frame after frame.
        repeat(3) { assertNull(shown.next(plain, 300) { false }) }
        assertEquals(label, shown.heldBack)
    }

    @Test
    fun `a word split between two letters brings the soft hyphens back, once`() {
        val shown = SoftHyphens.Shown()
        shown.next(label, 0) { false }
        // A large font size where Android has no hyphenation rules for the language: "verwijde|ren" with no hyphen.
        assertEquals(label, shown.next(plain, 120) { true })
        assertNull(shown.heldBack)
        // Shown with them: left so, however it is laid out at that width (a syllable still too long splits anyway).
        assertNull(shown.next(label, 120) { true })
        assertNull(shown.next(label, 100) { error("not asked once shown with them") })
    }

    @Test
    fun `a view grown wider tries without them again, and the changes for one label are capped`() {
        val shown = SoftHyphens.Shown()
        assertEquals(plain, shown.next(label, 0) { true })
        assertEquals(label, shown.next(plain, 120) { true })
        // A parent that grew: without them again, and with them once more if a word still splits.
        assertEquals(plain, shown.next(label, 200) { true })
        assertEquals(label, shown.next(plain, 200) { true })
        assertEquals(SoftHyphens.MAX_CHANGES, 4)
        // Four changes for this label: whatever the layout does now, the text stays, so no frame is skipped for good.
        assertNull(shown.next(label, 400) { true })
        assertNull(shown.next(label, 400) { true })
    }

    @Test
    fun `a label the screen sets again starts over, and a text without soft hyphens is left alone`() {
        val shown = SoftHyphens.Shown()
        shown.next(label, 0) { false }
        assertNull(shown.next(plain, 300) { false })
        // The screen sets the same label again (Show advanced on each binding of a card): it loses them again.
        assertEquals(plain, shown.next(label, 300) { error("not laid out with it") })
        assertEquals(label, shown.heldBack)
        // Shown with them, the same label set again at the same width keeps them: its words still need them.
        assertEquals(label, shown.next(plain, 120) { true })
        assertNull(shown.next(label, 120) { true })
        // Another label with soft hyphens ("Keep on phone").
        val keep = "Op te${shy}le${shy}foon hou${shy}den"
        assertEquals("Op telefoon houden", shown.next(keep, 120) { false })
        // A text of the screen's own without any: never changed, and nothing held back.
        assertNull(shown.next("Bewaren", 120) { error("not asked for a text without soft hyphens") })
        assertNull(shown.heldBack)
        assertNull(shown.next("Bewaren", 120) { true })
        // English and the languages whose labels have none: never changed at all.
        val english = SoftHyphens.Shown()
        assertNull(english.next("Remove from phone", 0) { true })
        assertNull(english.next("Remove from phone", 120) { true })
    }

    @Test
    fun `a break between two letters is a split word unless a hyphen was drawn`() {
        val text = "Autoprzewijanie"
        assertEquals(Break.MID_WORD, SoftHyphens.breakAt(text, 11, hyphenDrawn = false))
        assertEquals(Break.HYPHENATED, SoftHyphens.breakAt(text, 11, hyphenDrawn = true))
    }

    @Test
    fun `breaks at a space, a hyphen or a soft hyphen are fine`() {
        assertEquals(Break.BETWEEN_WORDS, SoftHyphens.breakAt("Sync log", 5, hyphenDrawn = false))
        assertEquals(Break.BETWEEN_WORDS, SoftHyphens.breakAt("Sync\nlog", 5, hyphenDrawn = false))
        assertEquals(Break.AT_HYPHEN, SoftHyphens.breakAt("Sync-Protokoll", 5, hyphenDrawn = false))
        assertEquals(Break.AT_HYPHEN, SoftHyphens.breakAt("Sync\u2010Protokoll", 5, hyphenDrawn = false))
        val soft = "Au${shy}to${shy}prze"
        assertEquals(Break.AT_SOFT_HYPHEN, SoftHyphens.breakAt(soft, 3, hyphenDrawn = true))
        assertEquals(Break.AT_SOFT_HYPHEN, SoftHyphens.breakAt(soft, 6, hyphenDrawn = true))
    }

    @Test
    fun `anything else is no split word`() {
        assertEquals(Break.OTHER, SoftHyphens.breakAt("a/b", 2, hyphenDrawn = false))
        assertEquals(Break.OTHER, SoftHyphens.breakAt("12345", 2, hyphenDrawn = false))
        assertEquals(Break.OTHER, SoftHyphens.breakAt("abc", 0, hyphenDrawn = false))
        assertEquals(Break.OTHER, SoftHyphens.breakAt("abc", 3, hyphenDrawn = false))
        assertEquals(Break.OTHER, SoftHyphens.breakAt("", 0, hyphenDrawn = false))
    }

    @Test
    fun `the word is named with a bar where it breaks and without its soft hyphens`() {
        assertEquals("Autoprzewij|anie", SoftHyphens.wordAround("Autoprzewijanie", 11))
        assertEquals("Synkro|nointiloki", SoftHyphens.wordAround("Synk${shy}ro${shy}nointiloki", 8))
        assertEquals("Sinchronizavimo|", SoftHyphens.wordAround("Sinchronizavimo žurnalas", 15))
        assertEquals("|žurnalas", SoftHyphens.wordAround("Sinchronizavimo žurnalas", 16))
    }

    @Test
    fun `strip takes every soft hyphen out and nothing else`() {
        assertEquals("Varmuuskopio", SoftHyphens.strip("Var${shy}muus${shy}ko${shy}pio"))
        assertEquals("Sync-Protokoll", SoftHyphens.strip("Sync-Pro${shy}to${shy}koll"))
        assertEquals("", SoftHyphens.strip(shy.toString()))
    }

    @Test
    fun `a break at a syllable, at a soft hyphen or between two letters is inside a word, the others are not`() {
        // LabelFieldRow puts its label above the field for any of the first three beside it (2.2.10, B-032).
        assertTrue(SoftHyphens.insideWord(Break.MID_WORD))
        assertTrue(SoftHyphens.insideWord(Break.HYPHENATED))
        assertTrue(SoftHyphens.insideWord(Break.AT_SOFT_HYPHEN))
        assertFalse(SoftHyphens.insideWord(Break.BETWEEN_WORDS))
        assertFalse(SoftHyphens.insideWord(Break.AT_HYPHEN))
        assertFalse(SoftHyphens.insideWord(Break.OTHER))
        // As breakAt tells them: "Synchroni|sierung" with and without the hyphen Android draws, "Sync-|Protokoll".
        val word = "Synchronisierung"
        assertTrue(SoftHyphens.insideWord(SoftHyphens.breakAt(word, 9, hyphenDrawn = true)))
        assertTrue(SoftHyphens.insideWord(SoftHyphens.breakAt(word, 9, hyphenDrawn = false)))
        assertFalse(SoftHyphens.insideWord(SoftHyphens.breakAt("Sync-Protokoll", 5, hyphenDrawn = false)))
        assertFalse(SoftHyphens.insideWord(SoftHyphens.breakAt("Alle Kontakte", 5, hyphenDrawn = false)))
    }
}
