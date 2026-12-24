package me.proton.sync.settings

import android.app.Activity
import android.content.Context
import android.content.DialogInterface
import android.view.View
import android.view.ViewTreeObserver
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.LinearLayoutCompat

/**
 * The builder of every dialog of this app ([DialogBuilderSourceTest] keeps it so): AppCompat's own, except that neither
 * the title nor a button label is ever cut off.
 *
 * AppCompat's title view (DialogTitle, appcompat 1.7.0 and 1.8.0) shows one line. When that line is cut, it switches to a smaller
 * size and allows a second line, and cuts that one with "...". A title here is mostly the label of the row its (i) sits
 * next to, and in some languages that takes more than two lines: German showed "Auch sichern, wenn die automatische
 * Synchronisierung au..." (2026-11-23). So a title DialogTitle would cut keeps that smaller size and wraps onto as many
 * lines as it needs; a title that fits on one or two lines looks exactly as before.
 *
 * The buttons: the dialog theme (Material's TextButton.Dialog) gives them one line with "...", even when the button bar
 * stacks them, which cut long labels (Bulgarian "Don't remind me", Greek name repair, "Move to <calendar>"). Here a
 * label that does not fit wraps, still in capitals.
 *
 * Title and buttons hyphenate (2.2.10, B-032): a word wider than its line breaks at a syllable with a hyphen instead of
 * between two letters with no mark.
 */
class AppDialogBuilder(context: Context) : AlertDialog.Builder(context) {

    override fun create(): AlertDialog {
        val dialog = super.create()
        // The dialog's views are installed now instead of at show(), so the title and the buttons can be reached here.
        // Every setting of the builder is applied by then. A title, message or buttons set on the dialog itself after
        // create() would miss the views installed here, so the app sets none ([DialogBuilderSourceTest]): its one later
        // change is the text of a message that exists from the start.
        dialog.create()
        // A word of the title wider than its line breaks at a syllable, with a hyphen, not between two letters (2.2.10,
        // B-032: LabelHyphenation). One cut with "..." is never drawn (showWholeTitle), so no hyphen can follow one.
        dialog.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)?.let { LabelHyphenation.set(it); showWholeTitle(it) }
        // Material's dialog buttons space their letters, so a label's soft hyphens wait until a word needs them (2.2.10,
        // B-032: SoftHyphenViews).
        for (which in BUTTONS) dialog.getButton(which)?.let { wrapLabel(it); SoftHyphenViews.showWhenNeeded(it) }
        letMessageGiveWay(dialog)
        return dialog
    }

    companion object {
        private val BUTTONS = intArrayOf(DialogInterface.BUTTON_POSITIVE, DialogInterface.BUTTON_NEGATIVE, DialogInterface.BUTTON_NEUTRAL)

        /**
         * Lets [title] wrap where DialogTitle cut it: just before a frame is drawn, a title whose last line ends in "..."
         * drops its line limit and the "...", and that frame is skipped, so the next one shows the whole title in the
         * size DialogTitle chose. Added each time the title is attached, because a dialog shown again after a dismiss
         * gets a new window, with a new tree observer. A title DialogTitle has not measured yet (one replaced while the
         * dialog shows) leaves its one-line mode here too, so it wraps rather than being cut without "...".
         */
        internal fun showWholeTitle(title: TextView) {
            val unclip = ViewTreeObserver.OnPreDrawListener {
                if (!isCut(title)) return@OnPreDrawListener true
                title.isSingleLine = false
                title.maxLines = Int.MAX_VALUE
                title.ellipsize = null
                false
            }
            title.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = v.viewTreeObserver.addOnPreDrawListener(unclip)
                override fun onViewDetachedFromWindow(v: View) = v.viewTreeObserver.removeOnPreDrawListener(unclip)
            })
        }

        /**
         * Lets a button label wrap: no line limit, no "...", no horizontal scrolling. The style's capitals stay (its
         * transformation is left alone), and the button bar still stacks buttons that do not fit side by side, since each
         * one still measures its label on one line first.
         */
        internal fun wrapLabel(button: TextView) {
            button.setHorizontallyScrolling(false)
            button.maxLines = Int.MAX_VALUE
            button.ellipsize = null
        }

        /**
         * A dialog with both a message and a view of its own (a field, a list): AppCompat's AlertDialogLayout then stops
         * measuring its panels itself and stacks them as a plain vertical LinearLayoutCompat, which gives the message,
         * measured first, all the height it asks for. On a large font that left the view and the buttons none: an
         * Italian Fairphone 6 at the largest font size showed "Enter subscription ID" with only its scrolling message, no
         * field and no buttons (2026-12-03). With a weight on the message's panel, the view and the buttons are measured
         * at their full height and the message gives way: it keeps the height that is left, and scrolls. A dialog that
         * fits is laid out exactly as before, since a weight changes nothing while nothing overflows.
         */
        internal fun letMessageGiveWay(dialog: AlertDialog) {
            val message = dialog.findViewById<View>(androidx.appcompat.R.id.contentPanel) ?: return
            val custom = dialog.findViewById<View>(androidx.appcompat.R.id.customPanel) ?: return
            if (message.visibility == View.GONE || custom.visibility == View.GONE) return
            val params = message.layoutParams as? LinearLayoutCompat.LayoutParams ?: return
            params.weight = 1f
            message.layoutParams = params
        }

        /**
         * [text] in a dialog with OK: how a reason, an error or an instruction is shown since 2.2.3. These were toasts,
         * which Android 12 and later cut after two lines, and most of them ran longer than that in some of the app's
         * languages at a larger font size, some already at the default one. A message wraps and scrolls. [title]: the
         * flow's own title, 0 for none. [onClosed] runs however the dialog closes (OK, Back, a tap outside).
         * A screen that is finishing or gone has no window for a dialog (showing one would crash), so it gets the toast as
         * before, with the text already read in the screen's language, and [onClosed] runs at once.
         */
        internal fun showMessage(activity: Activity, text: CharSequence, @StringRes title: Int = 0, onClosed: (() -> Unit)? = null) {
            if (activity.isFinishing || activity.isDestroyed) {
                Toast.makeText(activity.applicationContext, text, Toast.LENGTH_LONG).show()
                onClosed?.invoke()
                return
            }
            AppDialogBuilder(activity)
                .apply { if (title != 0) setTitle(title) }
                .setMessage(text)
                .setPositiveButton(android.R.string.ok, null)
                .apply { if (onClosed != null) setOnDismissListener { onClosed() } }
                .show()
        }

        /** [showMessage] with the string [text], read through [activity]: below Android 13 only it carries the in-app language. */
        internal fun showMessage(activity: Activity, @StringRes text: Int, @StringRes title: Int = 0, onClosed: (() -> Unit)? = null) =
            showMessage(activity, activity.getText(text), title, onClosed)

        /** Whether [view]'s last line ends in "...", which is how DialogTitle cuts a title. */
        internal fun isCut(view: TextView): Boolean {
            val layout = view.layout ?: return false
            val last = layout.lineCount - 1
            return last >= 0 && layout.getEllipsisCount(last) > 0
        }
    }
}
