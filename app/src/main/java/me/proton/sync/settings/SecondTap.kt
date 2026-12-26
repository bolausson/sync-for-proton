package me.proton.sync.settings

import android.content.Context
import android.os.SystemClock
import android.view.MotionEvent
import android.view.ViewConfiguration
import kotlin.math.hypot

/**
 * A page that opens in the same window lies under the finger that opened it: the second tap of a double tap would press what
 * stands there, a sync switch for one. That touch is left out as a whole ([swallows]); a tap elsewhere, and any tap after a page
 * changed without a touch (the Back gesture, TalkBack, a keyboard, a debug verb), counts.
 */
internal class SecondTap(context: Context) {
    private val timeout = ViewConfiguration.getDoubleTapTimeout()
    private val slop = ViewConfiguration.get(context).scaledDoubleTapSlop
    private var x = 0f
    private var y = 0f
    private var upAt = 0L
    private var changedAt = 0L
    private var byTouch = false
    private var swallowing = false

    /** A page opened or closed just now. */
    fun pageChanged() {
        changedAt = SystemClock.uptimeMillis()
        byTouch = upAt > 0L && changedAt - upAt < timeout
    }

    /** Whether [ev] belongs to such a second tap: from the activity's dispatchTouchEvent, for every event. */
    fun swallows(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                swallowing = byTouch && isSecondTap(ev.eventTime - changedAt, hypot(ev.x - x, ev.y - y), timeout, slop)
                x = ev.x
                y = ev.y
            }
            MotionEvent.ACTION_UP -> upAt = ev.eventTime
        }
        return swallowing
    }

    companion object {
        /** A touch that begins [after] ms after the page changed, [distance] px from the one before. */
        fun isSecondTap(after: Long, distance: Float, timeout: Int, slop: Int): Boolean = after < timeout && distance < slop
    }
}
