package dev.andrea.r1launcher

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONArray
import org.json.JSONObject

/**
 * Receives the notifications of the other apps (Gmail, Claude, ChatGPT...)
 * and passes them to the launcher, which shows them in its own style.
 * Enable with: adb shell cmd notification allow_listener dev.andrea.r1launcher/dev.andrea.r1launcher.NotifService
 */
class NotifService : NotificationListenerService() {
    companion object {
        /** System "noise" (installs, Google sync, downloads...) not shown on the R1. */
        val IGNORED = setOf("android", "com.android.vending", "com.google.android.gms",
            "com.google.android.gsf", "com.android.providers.downloads", "com.android.shell",
            "com.google.android.apps.wellbeing")
    }

    override fun onListenerConnected() {
        NotifBus.service = this
        activeNotifications?.forEach { add(it, announce = false) }
    }

    override fun onListenerDisconnected() {
        NotifBus.service = null
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) = add(sbn, announce = true)

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        synchronized(NotifBus.items) { NotifBus.items.removeAll { it.optString("key") == sbn.key } }
        NotifBus.listener?.invoke("notification-removed", JSONObject().put("key", sbn.key))
    }

    private fun add(sbn: StatusBarNotification, announce: Boolean) {
        if (sbn.packageName == packageName || sbn.packageName in IGNORED ||
            sbn.packageName.startsWith("com.android.systemui")) return
        val n = sbn.notification
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        if (n.flags and Notification.FLAG_ONGOING_EVENT != 0) return
        val ex = n.extras
        val title = ex.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
        val text = (ex.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: ex.getCharSequence(Notification.EXTRA_TEXT))?.toString() ?: ""
        if (title.isBlank() && text.isBlank()) return
        val appName = runCatching {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(sbn.packageName, 0)).toString()
        }.getOrDefault(sbn.packageName)
        val item = JSONObject()
            .put("key", sbn.key)
            .put("pkg", sbn.packageName)
            .put("app", appName)
            .put("title", title)
            .put("text", text)
            .put("time", sbn.postTime)
        synchronized(NotifBus.items) {
            NotifBus.items.removeAll { it.optString("key") == sbn.key }
            NotifBus.items.add(0, item)
            while (NotifBus.items.size > 100) NotifBus.items.removeAt(NotifBus.items.size - 1)
        }
        if (announce) NotifBus.listener?.invoke("notification", item)
    }
}

object NotifBus {
    @Volatile var service: NotifService? = null
    @Volatile var listener: ((String, JSONObject) -> Unit)? = null
    val items = mutableListOf<JSONObject>()

    /** Apps whose read state can't be known: their cards vanish by themselves after this long. */
    private val EXPIRE_MS = mapOf("com.openai.chatgpt" to 2 * 3600_000L)

    /** Removes expired cards (and their system notification); returns the removed keys. */
    fun prune(): List<String> {
        val now = System.currentTimeMillis()
        val gone = synchronized(items) {
            items.filter { n -> EXPIRE_MS[n.optString("pkg")]?.let { now - n.optLong("time") > it } == true }
                .map { it.getString("key") }.also { k -> items.removeAll { it.optString("key") in k } }
        }
        gone.forEach { k -> runCatching { service?.cancelNotification(k) } }
        return gone
    }

    /** Demo mode (screenshots, videos): sample cards instead of the real notifications.
     *  adb shell am start -n dev.andrea.r1launcher/.MainActivity -a dev.andrea.r1launcher.DEMO --ez on true */
    @Volatile var demo = false
    /** Demo only: fake "new" notifications, to try the arrival animations (… DEMO --ez ping true). */
    val demoNew = mutableListOf<JSONObject>()
    private var demoCount = 0
    fun demoPing(): JSONObject {
        val k = ++demoCount
        val (pkg, app, title, text) = listOf(
            listOf("com.openai.chatgpt", "ChatGPT", "Your answer is ready", "Here is the shopping list for the weekend."),
            listOf("com.google.android.gm", "Gmail", "Film lab · New scans", "Roll #13 is ready to download."),
            listOf("com.openai.chatgpt", "ChatGPT", "Image ready", "Your pixel-art rabbit is ready to download."))[(k - 1) % 3]
        return JSONObject().put("key", "demo:new$k").put("pkg", pkg).put("app", app).put("title", title)
            .put("text", text).put("time", System.currentTimeMillis()).also { synchronized(demoNew) { demoNew.add(0, it) } }
    }
    private fun demoItems(): List<JSONObject> {
        val now = System.currentTimeMillis()
        fun n(i: Int, pkg: String, app: String, title: String, text: String, minAgo: Int) = JSONObject()
            .put("key", "demo:$i").put("pkg", pkg).put("app", app).put("title", title).put("text", text).put("time", now - minAgo * 60_000L)
        return synchronized(demoNew) { demoNew.toList() } + listOf(
            n(1, "com.openai.chatgpt", "ChatGPT", "Your answer is ready", "Here is a packing list for a weekend in the mountains.", 2),
            n(2, "com.google.android.gm", "Gmail", "Film lab · Your scans are ready", "36 frames from roll #12 are waiting in your inbox.", 14),
            n(3, "com.openai.chatgpt", "ChatGPT", "Recipe ideas", "Here are three quick dinners with what you have in the fridge.", 48),
            n(4, "com.google.android.gm", "Gmail", "Pixel Club · Saturday meetup", "Bring your R1, we start at 10 at the usual café.", 95),
        )
    }

    fun listJson(): String = if (demo) JSONArray(demoItems()).toString() else synchronized(items.also { prune() }) {
        JSONArray(items.sortedByDescending { it.optLong("time") }).toString()
    }

    fun dismiss(key: String) {
        // Gmail (IMAP) items are only removed from the list: the mail stays unread in Gmail.
        if (!key.startsWith("gmail:")) service?.cancelNotification(key) else GmailWatcher.hide(key)
        synchronized(items) { items.removeAll { it.optString("key") == key } }
    }

    fun dismissAll() {
        runCatching { service?.cancelAllNotifications() }
        synchronized(items) { items.filter { it.optString("pkg") == "gmail-imap" }.forEach { GmailWatcher.hide(it.getString("key")) }; items.clear() }
    }
}
