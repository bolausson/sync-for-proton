package me.proton.sync.settings

import android.graphics.text.LineBreaker
import android.text.Layout
import android.widget.TextView

/**
 * Android's hyphenation for a short label the app makes in code (2.2.10, B-032): what the layouts' labels get from the
 * style Widget.SyncForProton.Label. A dialog's title (AppDialogBuilder), the rule editor's condition dialog (its small
 * headings, its "Match the opposite" box and its field button) and the export dialog's "Include accounts" box.
 *
 * AppCompat's TextView style keeps hyphenation off, and then a word wider than its line splits between two letters with
 * no mark. With it on, simple line breaking still breaks a label between words wherever it can and hyphenates only a
 * word that does not fit a line of its own, so a label that fits looks as before. Where Android has no hyphenation rules
 * for the language, the long words of these labels carry soft hyphens ([SoftHyphens]).
 */
internal object LabelHyphenation {
    fun set(view: TextView) {
        // LineBreaker's constant, which TextView's breakStrategy is declared with since API 29 (lint: WrongConstant);
        // Layout's has the same value.
        view.breakStrategy = LineBreaker.BREAK_STRATEGY_SIMPLE
        view.hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NORMAL
    }
}
