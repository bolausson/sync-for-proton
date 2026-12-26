package me.proton.sync.debug

import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.AdapterView
import android.widget.Checkable
import android.widget.CheckedTextView
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.TextView
import androidx.core.view.children
import me.proton.sync.SyncLog

/**
 * Debug builds only (this file is in the debug source set): the ui debug verbs. They list the elements of what the app
 * shows on top, a dialog or a screen, and press one of them through its own listener, as a finger does, without
 * coordinates and without scrolling. For every screen of the app, dialogs and their lists included.
 *
 * ui_list logs each element that can be pressed, and each text; ui_press presses the one named by its view id or by its
 * text or description (text:...), long with a long press. What is typed into a field is never logged, only that it is one.
 */
internal object DebugUi {
    private const val TAG = "DebugCommand"

    /** Runs [command] once the entry activity is out of the way, on the main thread. */
    fun run(command: String, intent: Intent) {
        val target = intent.getStringExtra("target").orEmpty()
        val long = intent.getBooleanExtra("long", false)
        Handler(Looper.getMainLooper()).postDelayed({
            val root = topWindow()
            when {
                root == null -> SyncLog.w(TAG, "$command ignored: the app shows no window")
                command == "ui_list" -> list(root)
                else -> press(root, target, long)
            }
        }, 400L)
    }

    /** The window on top of those the app shows: the last one added that is on screen. */
    private fun topWindow(): View? = WindowInspector.getGlobalWindowViews().lastOrNull { it.isShown && it.width > 1 && it.height > 1 }

    private fun list(root: View) {
        val all = shown(root).toList()
        SyncLog.i(TAG, "ui_list: ${all.count(::pressable)} elements to press, of ${all.size} on this window")
        for (v in all) {
            val say = describe(v)
            if (pressable(v) || say.isNotEmpty() && v is TextView) SyncLog.i(TAG, "ui_list: ${if (pressable(v)) "[press]" else "       "} ${idOf(v)} $say${stateOf(v)}")
        }
        SyncLog.i(TAG, "ui_list: end")
    }

    private fun press(root: View, target: String, long: Boolean) {
        fun called(name: String) = shown(root).filter { v ->
            if (name.startsWith("text:")) name.removePrefix("text:").let { t -> plain(v)?.equals(t, ignoreCase = true) == true }
            else idOf(v) == name
        }.toList()
        val found = called(target)
        // Several on one window (the two accounts' cards share ids): "id#2" takes the second, "text:words#2" too.
        val which = target.substringAfterLast('#', "").toIntOrNull()
        val view = if (which != null && found.isEmpty()) called(target.substringBeforeLast('#')).elementAtOrNull(which - 1) else found.firstOrNull()
        if (view == null) {
            SyncLog.w(TAG, "ui_press ignored: '$target' is not on this window (ui list shows what is)")
            return
        }
        if (found.size > 1) SyncLog.i(TAG, "ui_press: ${found.size} are called '$target', the first is pressed; $target#2 takes the second")
        val (holder, item) = pressableAt(view)
        if (!holder.isEnabled) {
            SyncLog.w(TAG, "ui_press: '$target' is off now, not pressed")
            return
        }
        SyncLog.i(TAG, "ui_press: ${if (long) "long press" else "press"} on ${idOf(holder)} ${describe(view)}")
        val done = when {
            item != null && holder is AdapterView<*> -> holder.getPositionForView(item).let { holder.performItemClick(item, it, holder.getItemIdAtPosition(it)) }
            long -> holder.performLongClick()
            // A switch turns without a click listener, and performClick then says false.
            else -> holder.performClick() || holder is Checkable
        }
        if (!done) SyncLog.w(TAG, "ui_press: nothing listens to ${if (long) "a long press" else "a press"} on '$target'")
    }

    /** What a press on [view] reaches: itself or the parent that listens, or the list it is an item of. */
    private fun pressableAt(view: View): Pair<View, View?> {
        var v: View = view
        while (true) {
            if (pressable(v)) return v to null
            val parent = v.parent as? View ?: return view to null
            if (parent is AdapterView<*>) return parent to v
            v = parent
        }
    }

    private fun shown(v: View): Sequence<View> = if (v.visibility != View.VISIBLE) emptySequence() else
        sequenceOf(v) + ((v as? ViewGroup)?.children?.flatMap(::shown) ?: emptySequence())

    private fun pressable(v: View) = v.hasOnClickListeners() || v is Checkable && v.isClickable || v.parent is AdapterView<*>

    private fun idOf(v: View): String = if (v.id == View.NO_ID) v.javaClass.simpleName else try {
        v.resources.getResourceEntryName(v.id)
    } catch (_: Exception) { v.javaClass.simpleName }

    private fun plain(v: View): String? = if (v is EditText) null else
        (v as? TextView)?.text?.toString()?.replace("\u00AD", "")?.takeIf { it.isNotBlank() } ?: v.contentDescription?.toString()

    private fun describe(v: View): String = when {
        v is EditText -> "(field, ${if (v.text.isNullOrEmpty()) "empty" else "filled"})"
        else -> plain(v)?.let { "\"${it.replace('\n', ' ').take(90)}\"" } ?: (v as? ViewGroup)?.let(::shown)?.drop(1)?.firstNotNullOfOrNull(::plain)?.let { "holding \"${it.take(60)}\"" }.orEmpty()
    }

    private fun stateOf(v: View): String = (if ((v is CompoundButton || v is CheckedTextView) && (v as Checkable).let { true }) (if (v.isChecked) " on" else " off") else "") + (if (v.isEnabled) "" else " (disabled)")
}
