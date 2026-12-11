package dev.andrea.r1launcher

import android.os.Handler
import android.os.Looper
import android.view.KeyEvent

/**
 * Side button gestures:
 *   single press -> "press" (opens the Camera; in the Camera it shoots), sent ~300 ms after release
 *   double press -> sleep (screen off)
 *   hold 1 s     -> "longpress" (the launcher shows its power menu)
 *   hold 8 s     -> Android's own power menu (safety fallback)
 * An "up" without its "down" is ignored: that is the press that woke the screen.
 *
 * Where [instant] says so (the Camera), a press fires right away instead of after the double-press
 * wait, so the shutter does not lag; if a second press follows within DOUBLE_MS it sends "cancel"
 * (the Camera throws that photo away) and then sleeps.
 */
class SideButton(
    private val onEvent: (String) -> Unit,
    private val sleep: () -> Unit,
    private val powerMenu: () -> Unit,
    private val instant: () -> Boolean = { false },
) {
    companion object {
        const val DOUBLE_MS = 300L
        const val LONG_MS = 1000L
        const val POWER_MENU_MS = 8000L
    }
    private val h = Handler(Looper.getMainLooper())
    private var down = false
    private var longFired = false
    private val long = Runnable { longFired = true; onEvent("longpress") }
    private val veryLong = Runnable { powerMenu() }
    private val single = Runnable { onEvent("press") }
    private val window = Runnable { }        // marker: an instant press was just sent

    fun handle(e: KeyEvent) {
        when (e.action) {
            KeyEvent.ACTION_DOWN -> if (e.repeatCount == 0) {
                down = true; longFired = false
                onEvent("down")
                h.postDelayed(long, LONG_MS)
                h.postDelayed(veryLong, POWER_MENU_MS)
            }
            KeyEvent.ACTION_UP -> {
                if (!down) return
                down = false
                h.removeCallbacks(long); h.removeCallbacks(veryLong)
                onEvent("up")
                if (longFired) return
                when {
                    h.hasCallbacks(single) -> { h.removeCallbacks(single); sleep() }
                    h.hasCallbacks(window) -> { h.removeCallbacks(window); onEvent("cancel"); sleep() }
                    instant() -> { onEvent("press"); h.postDelayed(window, DOUBLE_MS) }
                    else -> h.postDelayed(single, DOUBLE_MS)
                }
            }
        }
    }
}
