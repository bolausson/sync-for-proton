package me.proton.sync.settings

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import kotlin.math.max

/**
 * A settings row of a label, then a field: a number box with its unit (the backup settings' "Back up every [7] days"
 * and "Keep the last [5] backups"). Side by side while every word of the label and of the field's texts stays whole
 * there, the label taking the room the field leaves and the field at the end, both centred on the row's height;
 * otherwise the label on a line of its own with the row's whole width, the field below it at the start (2.2.10, B-032).
 * Side by side only, a long unit at a large font ("αντιγράφων ασφαλείας" at Android's font size 1.3) took the row and
 * squeezed the label until its words broke between letters. The labels hyphenate (Widget.SyncForProton.Label), so a
 * word broken at a syllable beside the field also puts the label above it, where the word mostly fits whole; a word
 * still wider than the row then breaks at a syllable there.
 *
 * Exactly two children: the label first, then the field (a LinearLayout of the box and its unit), each measured as
 * wrap_content. Decided at every measure, so a rotation or another font size decides again. Its own ViewGroup rather
 * than a LinearLayout turned vertical: a LinearLayout asks for a new layout whenever its orientation changes, so trying
 * both at each measure would have asked for one at every frame.
 */
class LabelFieldRow @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : ViewGroup(context, attrs) {

    /** Whether the last measure put the label above the field. */
    var stacked = false
        private set

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val label = getChildAt(0)
        val field = getChildAt(1)
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val inner = max(0, width - paddingLeft - paddingRight)
        if (label == null || field == null) {
            setMeasuredDimension(width, resolveSize(paddingTop + paddingBottom, heightMeasureSpec))
            return
        }
        val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        field.measure(MeasureSpec.makeMeasureSpec(inner, MeasureSpec.AT_MOST), free)
        val beside = inner - field.measuredWidth
        if (beside > 0) label.measure(MeasureSpec.makeMeasureSpec(beside, MeasureSpec.EXACTLY), free)
        stacked = beside <= 0 || breaksInsideWord(label) || breaksInsideWord(field)
        val height = if (stacked) {
            label.measure(MeasureSpec.makeMeasureSpec(inner, MeasureSpec.EXACTLY), free)
            field.measure(MeasureSpec.makeMeasureSpec(inner, MeasureSpec.AT_MOST), free)
            label.measuredHeight + field.measuredHeight
        } else {
            max(label.measuredHeight, field.measuredHeight)
        }
        setMeasuredDimension(width, resolveSize(height + paddingTop + paddingBottom, heightMeasureSpec))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val label = getChildAt(0) ?: return
        val field = getChildAt(1) ?: return
        val rtl = layoutDirection == View.LAYOUT_DIRECTION_RTL
        val width = r - l
        // The start of a child of [w] pixels set [offset] pixels from the row's start side.
        fun x(offset: Int, w: Int) = if (rtl) width - paddingRight - offset - w else paddingLeft + offset
        if (stacked) {
            label.layout(x(0, label.measuredWidth), paddingTop, x(0, label.measuredWidth) + label.measuredWidth,
                paddingTop + label.measuredHeight)
            val top = paddingTop + label.measuredHeight
            field.layout(x(0, field.measuredWidth), top, x(0, field.measuredWidth) + field.measuredWidth,
                top + field.measuredHeight)
        } else {
            val inner = b - t - paddingTop - paddingBottom
            val labelTop = paddingTop + (inner - label.measuredHeight) / 2
            label.layout(x(0, label.measuredWidth), labelTop, x(0, label.measuredWidth) + label.measuredWidth,
                labelTop + label.measuredHeight)
            val fieldOffset = width - paddingLeft - paddingRight - field.measuredWidth
            val fieldTop = paddingTop + (inner - field.measuredHeight) / 2
            field.layout(x(fieldOffset, field.measuredWidth), fieldTop,
                x(fieldOffset, field.measuredWidth) + field.measuredWidth, fieldTop + field.measuredHeight)
        }
    }

    override fun shouldDelayChildPressedState() = false

    companion object {
        /**
         * Whether a text of [view]'s tree, as last measured, ends a line inside a word: between two letters, with a
         * hyphen Android drew or without one, or at a soft hyphen ([SoftHyphens.insideWord]). Without one the word split
         * anywhere (MID_WORD, which the debug verb word-breaks counts).
         */
        fun breaksInsideWord(view: View): Boolean = when {
            view.visibility == View.GONE -> false
            view is TextView -> {
                val layout = view.layout
                layout != null && (0 until layout.lineCount - 1).any { line ->
                    SoftHyphens.insideWord(
                        SoftHyphens.breakAt(layout.text, layout.getLineEnd(line), SoftHyphenViews.drewHyphen(layout, line))
                    )
                }
            }
            view is ViewGroup -> (0 until view.childCount).any { breaksInsideWord(view.getChildAt(it)) }
            else -> false
        }
    }
}
