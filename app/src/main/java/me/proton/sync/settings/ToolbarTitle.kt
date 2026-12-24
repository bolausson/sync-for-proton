package me.proton.sync.settings

import android.graphics.text.LineBreaker
import android.text.Layout
import android.text.TextUtils
import android.widget.TextView
import androidx.appcompat.widget.Toolbar
import androidx.core.view.children
import androidx.core.view.updatePadding
import me.proton.sync.SyncLog

/**
 * A screen title in the toolbar that takes a second line rather than end in "..." (2.2.3).
 *
 * Toolbar (appcompat 1.7.0 and 1.8.0) shows its title on one line and cuts it with "..." (Toolbar.setTitle: setSingleLine,
 * ellipsize END), and no attribute of Toolbar or of MaterialToolbar 1.14 changes that. Beside the back arrow a 360dp-wide
 * phone leaves a title 280dp. Hungarian "Third-party licences" is wider than that at the default font size, and Finnish
 * about as wide; at 1.3 so are the Estonian and Romanian ones and Bulgarian "Edit rule", and on Android 10 to 13, which
 * scale text linearly, Bulgarian "Third-party licences" and Slovak "Sync log" too; at Android 14's largest sizes a title of
 * each of the five screens with a back arrow is, in several languages. The settings screen's own title is one short
 * word in every language, with room to spare even there ([ToolbarTitleTest]), so that screen keeps the plain toolbar.
 */
internal object ToolbarTitle {
    /** The most lines a title takes. One that needs more still ends in "...", on its last line. */
    const val MAX_LINES = 2

    private const val TAG = "ToolbarTitle"

    /**
     * Lets [toolbar]'s title take up to [MAX_LINES] lines, broken where the lines come out about equally long
     * ("Licențe pentru / software terț" rather than "Licențe pentru software / terț").
     *
     * Call it once the toolbar has its title: Toolbar creates the title's view with the first title that is not empty,
     * and keeps that view for every later one, so what is set here stays. The view is found as Material's own
     * ToolbarUtils finds it (restricted API): the toolbar's child TextView that shows the title. Should a later AppCompat
     * lay the title out otherwise, nothing is found, and the title stays on one line as before.
     *
     * The bar grows with the title: the layout gives the toolbar wrap_content, and the style Widget.SyncForProton.Toolbar
     * keeps the usual height as its minimum and centres the back arrow on a taller title, so a title on one line looks
     * exactly as before. Up to appcompat 1.7 Toolbar counted the title's height in its own, but not the title's top and bottom margins (4dp),
     * while it still lays the title out at least that far from the top: a second line would hang below the bar by the
     * bottom margin, its descenders cut. So the margins become the title's padding, which counts in every version; a one-line title,
     * centred, stays where it was.
     */
    fun letWrap(toolbar: Toolbar) {
        val title = toolbar.children.filterIsInstance<TextView>()
            .firstOrNull { TextUtils.equals(it.text, toolbar.title) }
        if (title == null) {
            SyncLog.w(TAG, "No view shows the toolbar's title: it stays on one line")
            return
        }
        title.isSingleLine = false
        title.maxLines = MAX_LINES
        title.ellipsize = TextUtils.TruncateAt.END
        // LineBreaker's constant, which TextView's breakStrategy is declared with since API 29 (lint: WrongConstant);
        // Layout's has the same value.
        title.breakStrategy = LineBreaker.BREAK_STRATEGY_BALANCED
        // AppCompat's TextView style turns hyphenation off, and with it off not even a hard hyphen is a break point
        // (German "Drittanbieter-Lizenzen"). Android's line breaker hyphenates only at a high cost, so a word is split
        // only where breaking between words does not do: one word wider than the line (Danish, Norwegian and Swedish
        // "Data backups" at the largest sizes), or a title that would otherwise need a third line.
        title.hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NORMAL
        title.updatePadding(
            top = title.paddingTop + toolbar.titleMarginTop,
            bottom = title.paddingBottom + toolbar.titleMarginBottom,
        )
        toolbar.titleMarginTop = 0
        toolbar.titleMarginBottom = 0
    }
}
