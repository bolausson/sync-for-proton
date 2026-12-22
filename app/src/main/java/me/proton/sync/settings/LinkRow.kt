package me.proton.sync.settings

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import kotlin.math.max

/**
 * The settings footer's links: "Privacy Policy · Terms & Conditions". Side by side and centred while all of them fit
 * on one line with the separators between them, as before; otherwise one under the other, each centred on a line of its
 * own, the separators hidden (2.2.10, B-032). Side by side only, a link a large font size made wider than its half of
 * the row was squeezed until its words broke between letters: the Bulgarian "Общи условия" one letter a line at Android's
 * font size 2.0, the Czech, Estonian and Irish ones as well.
 *
 * Children: the links at the even places, a separator at each odd place between two of them; every child is measured
 * as wrap_content, a link at most the row's width. Decided at every measure, so a rotation or another font size decides
 * again: its own ViewGroup rather than a LinearLayout that turns vertical, which would ask for a new layout whenever its
 * orientation changes (as LabelFieldRow). A separator is left out of the measure and laid out empty while the links are
 * stacked, so it is not drawn; it is already left out for TalkBack (importantForAccessibility no).
 */
class LinkRow @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : ViewGroup(context, attrs) {

    /** Whether the last measure put the links one under the other. */
    var stacked = false
        private set

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val inner = max(0, width - paddingLeft - paddingRight)
        val shown = (0 until childCount).map(::getChildAt).filter { it.visibility != View.GONE }
        // Every child on one line, as wide as its text: what side by side takes.
        val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        for (child in shown) child.measure(free, free)
        stacked = !Arrangement.fitsOnOneLine(shown.map { it.measuredWidth }, inner)
        val height = if (stacked) {
            var sum = 0
            for (child in shown) {
                if (isSeparator(child)) continue
                child.measure(MeasureSpec.makeMeasureSpec(inner, MeasureSpec.AT_MOST), free)
                sum += child.measuredHeight
            }
            sum
        } else {
            shown.maxOfOrNull { it.measuredHeight } ?: 0
        }
        setMeasuredDimension(width, resolveSize(height + paddingTop + paddingBottom, heightMeasureSpec))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val shown = (0 until childCount).map(::getChildAt).filter { it.visibility != View.GONE }
        val inner = r - l - paddingLeft - paddingRight
        if (stacked) {
            var top = paddingTop
            for (child in shown) {
                if (isSeparator(child)) {
                    child.layout(0, 0, 0, 0)
                    continue
                }
                val left = paddingLeft + Arrangement.centred(child.measuredWidth, inner)
                child.layout(left, top, left + child.measuredWidth, top + child.measuredHeight)
                top += child.measuredHeight
            }
        } else {
            val rowHeight = b - t - paddingTop - paddingBottom
            val starts = Arrangement.starts(shown.map { it.measuredWidth }, inner, layoutDirection == View.LAYOUT_DIRECTION_RTL)
            shown.forEachIndexed { i, child ->
                val left = paddingLeft + starts[i]
                val top = paddingTop + Arrangement.centred(child.measuredHeight, rowHeight)
                child.layout(left, top, left + child.measuredWidth, top + child.measuredHeight)
            }
        }
    }

    /** A separator: a child at an odd place among the row's children. */
    private fun isSeparator(child: View) = indexOfChild(child) % 2 == 1

    override fun shouldDelayChildPressedState() = false

    /** The row's arithmetic, apart from the views (LinkRowTest). */
    internal object Arrangement {
        /** Whether children [widths] wide fit side by side in [inner] pixels. */
        fun fitsOnOneLine(widths: List<Int>, inner: Int): Boolean = widths.sum() <= inner

        /** The offset that centres [size] pixels in [room] pixels; 0 when it does not fit. */
        fun centred(size: Int, room: Int): Int = max(0, (room - size) / 2)

        /**
         * Where each child of [widths], in the children's order, starts from the row's left edge, the group centred in
         * [inner] pixels; in a right-to-left layout the first child is at the right, as a horizontal LinearLayout has it.
         */
        fun starts(widths: List<Int>, inner: Int, rtl: Boolean): List<Int> {
            var x = centred(widths.sum(), inner)
            val order = if (rtl) widths.indices.reversed() else widths.indices
            val starts = IntArray(widths.size)
            for (i in order) {
                starts[i] = x
                x += widths[i]
            }
            return starts.toList()
        }
    }
}
