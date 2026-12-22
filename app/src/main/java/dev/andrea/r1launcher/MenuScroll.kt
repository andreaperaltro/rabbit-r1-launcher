package dev.andrea.r1launcher

import android.content.Context
import android.view.MotionEvent
import android.widget.ScrollView
import kotlin.math.abs

/**
 * The menu's list. Dragging it scrolls; only a drag down that starts with the list at its top closes the menu.
 * Looked at here and not in a touch listener: the items take the first touch, so a listener never learns where
 * the finger came down (that closed the menu at almost any drag).
 */
class MenuScroll(ctx: Context, private val close: () -> Unit) : ScrollView(ctx) {
    private var downX = 0f
    private var downY = 0f
    private var mayClose = false
    private var closing = false

    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; mayClose = scrollY == 0; closing = false }
            MotionEvent.ACTION_MOVE -> if (!closing) {
                if (scrollY > 0) mayClose = false
                val dy = e.rawY - downY
                if (mayClose && dy > 80 && dy > abs(e.rawX - downX)) {
                    closing = true
                    val cancel = MotionEvent.obtain(e).apply { action = MotionEvent.ACTION_CANCEL }
                    super.dispatchTouchEvent(cancel); cancel.recycle()
                    close()
                }
            }
        }
        return if (closing) true else super.dispatchTouchEvent(e)
    }
}
