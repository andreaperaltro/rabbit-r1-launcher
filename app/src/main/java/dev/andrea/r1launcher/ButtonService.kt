package dev.andrea.r1launcher

import android.accessibilityservice.AccessibilityService
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * The R1 side button. Android keeps KEYCODE_POWER for itself (it never reaches apps or
 * accessibility services), so button-remap.sh maps the button to F12 with the WAKE flag:
 * it still wakes the screen, and while the screen is on it arrives here as F12.
 * In the launcher the events go to MainActivity (press = Camera / shoot, hold = our power menu);
 * in any other app a press opens the Camera, a double press sleeps and a hold opens Android's power menu.
 *
 * Power off / restart: apps cannot do it (REBOOT/SHUTDOWN are system-only permissions), so
 * powerAction() opens Android's own power menu and taps "Power off" / "Restart" in it.
 */
class ButtonService : AccessibilityService() {

    private val outside = SideButton(onEvent = { when (it) {
        "longpress" -> powerMenu()
        "press" -> openCamera()        // single press: back to the launcher, in the Camera
    } }, sleep = { sleepNow() }, powerMenu = { powerMenu() })

    private fun openCamera() = runCatching {
        startActivity(android.content.Intent(this, MainActivity::class.java)
            .setData(android.net.Uri.parse(MainActivity.CAMERA_URL))
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    override fun onServiceConnected() {
        KeyBus.serviceActive = true
        KeyBus.service = this
        // Android restarts this service by itself after the process dies. If the launcher was in front then,
        // put it back: otherwise whatever app was open before it (e.g. the browser) stays on the screen.
        if (getSharedPreferences("state", MODE_PRIVATE).getBoolean("front", false)) h.postDelayed({
            if (!KeyBus.activityAlive) runCatching { startActivity(android.content.Intent(android.content.Intent.ACTION_MAIN)
                .addCategory(android.content.Intent.CATEGORY_HOME).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }, 300)
    }

    override fun onDestroy() {
        KeyBus.serviceActive = false
        KeyBus.service = null
        super.onDestroy()
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val listener = KeyBus.listener
        if (KeyBus.launcherInForeground && listener != null) {
            return when (event.keyCode) {
                KeyEvent.KEYCODE_F12, KeyEvent.KEYCODE_POWER, KeyEvent.KEYCODE_VOLUME_DOWN -> listener(event)
                else -> false
            }
        }
        if (event.keyCode == KeyEvent.KEYCODE_F12) { outside.handle(event); return true }
        return false
    }

    fun sleepNow() = performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
    fun powerMenu() = performGlobalAction(GLOBAL_ACTION_POWER_DIALOG)

    private val h = android.os.Handler(android.os.Looper.getMainLooper())
    private var pending: List<String>? = null
    private var tries = 0
    /** kind = "shutdown" or "reboot". If the button cannot be found the Android menu just stays open. */
    fun powerAction(kind: String) {
        pending = if (kind == "reboot") listOf("restart", "riavvia", "reboot", "riavvia il dispositivo")
                  else listOf("power off", "spegni", "shut down", "arresta")
        tries = 0
        powerMenu()
        h.removeCallbacks(clicker); h.postDelayed(clicker, 350)
    }
    private val clicker = object : Runnable {
        override fun run() {
            val want = pending ?: return
            val roots = (runCatching { windows.mapNotNull { it.root } }.getOrDefault(emptyList()) + listOfNotNull(rootInActiveWindow))
                .filter { it.packageName == "com.android.systemui" }
            for (r in roots) {
                val n = find(r, want) ?: continue
                var c: AccessibilityNodeInfo? = n
                while (c != null && !c.isClickable) c = c.parent
                if (c?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) { pending = null; return }
            }
            if (++tries < 15) h.postDelayed(this, 200) else pending = null
        }
    }
    private fun find(n: AccessibilityNodeInfo, want: List<String>): AccessibilityNodeInfo? {
        val t = n.text?.toString()?.trim()?.lowercase()
        if (t != null && t in want) return n
        for (i in 0 until n.childCount) n.getChild(i)?.let { c -> find(c, want)?.let { return it } }
        return null
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}
}

object KeyBus {
    @Volatile var listener: ((KeyEvent) -> Boolean)? = null
    @Volatile var launcherInForeground = false
    @Volatile var activityAlive = false
    @Volatile var serviceActive = false
    @Volatile var service: ButtonService? = null
}
