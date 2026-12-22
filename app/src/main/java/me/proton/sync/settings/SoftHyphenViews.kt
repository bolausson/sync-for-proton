package me.proton.sync.settings

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.text.Layout
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.Button
import android.widget.TextView
import me.proton.sync.R

/**
 * The buttons' side of [SoftHyphens] (2.2.10, B-032, after its review). Android spaces a soft hyphen as a letter, so in a
 * button whose letter spacing shows it ([SoftHyphens.widens]: Material's 0.089em of the Ghost and Danger buttons, the
 * theme's default button, text buttons and every dialog's buttons) each one widened its word at every font size. Such a
 * button shows its label without them, and with them only once a word of it splits between two letters with no hyphen
 * ([SoftHyphens.Shown]). At the font sizes where the labels fit, these buttons look as they did before 2.2.10; where a
 * word does not fit (Android 12 has no hyphenation rules for Polish "Autoprzewijanie" on the log viewer's Auto-scroll),
 * it breaks at a syllable with a hyphen, its syllables spaced a little apart.
 *
 * The check runs just before each frame of the button's window, and a frame in which it changes the text is skipped, so
 * the next one shows the button laid out with it, as AppDialogBuilder does for a title it unclips. Every screen gets it
 * for its buttons once its onCreate is done ([screens], registered by ProtonSyncApp), the account cards when the
 * settings screen builds them, and every dialog's buttons in AppDialogBuilder.create().
 */
internal object SoftHyphenViews {

    /** Every screen of the app: its buttons, once its onCreate has set the screen up. */
    val screens: Application.ActivityLifecycleCallbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityPostCreated(activity: Activity, savedInstanceState: Bundle?) {
            // peekDecorView: a screen that set no view (one that finishes at once) is not given one here.
            activity.window?.peekDecorView()?.let(::showWhenNeededIn)
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }

    /** [showWhenNeeded] for every button of [root]'s tree. */
    fun showWhenNeededIn(root: View) {
        if (root is Button) showWhenNeeded(root)
        if (root is ViewGroup) for (i in 0 until root.childCount) showWhenNeededIn(root.getChildAt(i))
    }

    /**
     * Gives [view] its check if its letter spacing would show soft hyphens: a label it has now loses them before it is
     * first laid out, and a later one as the next frame is drawn. Once per view.
     */
    fun showWhenNeeded(view: TextView) {
        if (!SoftHyphens.widens(view.letterSpacing) || view.getTag(R.id.soft_hyphen_label) != null) return
        val check = Check(view)
        view.setTag(R.id.soft_hyphen_label, check)
        check.settle()
        view.addOnAttachStateChangeListener(check)
        if (view.isAttachedToWindow) view.viewTreeObserver.addOnPreDrawListener(check)
    }

    /**
     * Runs the check of every button of [root]'s tree that has one, at once: for a tree laid out off screen, which draws
     * no frame (the debug verbs word-breaks and rule-editor-measure). True when a text changed, so the tree needs laying
     * out again.
     */
    fun settleIn(root: View): Boolean {
        var changed = (root.getTag(R.id.soft_hyphen_label) as? Check)?.settle() == true
        if (root is ViewGroup) for (i in 0 until root.childCount) changed = settleIn(root.getChildAt(i)) || changed
        return changed
    }

    /** The label [view] shows without its soft hyphens for now, or null (the debug verb word-breaks). */
    fun heldBack(view: View): String? = (view.getTag(R.id.soft_hyphen_label) as? Check)?.shown?.heldBack

    /**
     * Whether [view], laid out as it is now, ends a line between two letters of a word with no hyphen: B-032's split.
     * Only a view that hyphenates (without hyphenation a soft hyphen is no break point either), is laid out with a width
     * and is shown, it and every view above it, can tell.
     */
    fun splitsWord(view: TextView): Boolean {
        // Asked before every frame while a label is held back: the common answers first, and nothing allocated.
        val layout = view.layout ?: return false
        if (layout.lineCount < 2 || view.hyphenationFrequency == Layout.HYPHENATION_FREQUENCY_NONE) return false
        if (!view.isLaidOut || view.width == 0) return false
        var above: View? = view
        while (above != null) {
            if (above.visibility != View.VISIBLE) return false
            above = above.parent as? View
        }
        for (line in 0 until layout.lineCount - 1) {
            if (layout.getEllipsisCount(line) > 0) continue
            val end = layout.getLineEnd(line)
            // Between two letters (no drawn hyphen assumed), then whether Android drew one there.
            if (SoftHyphens.breakAt(layout.text, end, hyphenDrawn = false) != SoftHyphens.Break.MID_WORD) continue
            if (!drewHyphen(layout, line)) return true
        }
        return false
    }

    /**
     * Whether Android drew a hyphen at the end of [line]: the line is wider than its own characters by about one
     * (Layout reckons a line's width with the hyphen it adds).
     */
    fun drewHyphen(layout: Layout, line: Int): Boolean {
        val paint = layout.paint
        val own = paint.measureText(layout.text, layout.getLineStart(line), layout.getLineVisibleEnd(line))
        return layout.getLineMax(line) - own > paint.measureText("-") / 2
    }

    /** One button's [SoftHyphens.Shown], asked before each frame of its window while the button is attached to it. */
    private class Check(private val view: TextView) : ViewTreeObserver.OnPreDrawListener, View.OnAttachStateChangeListener {
        val shown = SoftHyphens.Shown()
        private val splits = { splitsWord(view) }

        /** Gives the button the text [shown] asks for; true when that changed it. */
        fun settle(): Boolean {
            val next = shown.next(view.text.toString(), view.width, splits) ?: return false
            view.text = next
            return true
        }

        /** A frame in which the text changed is skipped: the next one is laid out with it. */
        override fun onPreDraw(): Boolean = !settle()

        override fun onViewAttachedToWindow(v: View) = v.viewTreeObserver.addOnPreDrawListener(this)

        override fun onViewDetachedFromWindow(v: View) = v.viewTreeObserver.removeOnPreDrawListener(this)
    }
}
