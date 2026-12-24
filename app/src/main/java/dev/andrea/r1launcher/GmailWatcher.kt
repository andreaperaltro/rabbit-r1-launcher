package dev.andrea.r1launcher

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.sun.mail.imap.IMAPFolder
import org.json.JSONObject
import java.util.Properties
import javax.mail.Folder
import javax.mail.Message
import javax.mail.Multipart
import javax.mail.Part
import javax.mail.Session
import javax.mail.internet.InternetAddress

/**
 * Checks Gmail directly over IMAP (imap.gmail.com, SSL) with a Google
 * "app password". New mails become notifications in NotifBus.
 * Credentials live only on the R1, encrypted with the Android Keystore,
 * and are never logged.
 */
object GmailWatcher {
    private const val TAG = "R1Gmail"
    private const val POLL_MS = 60_000L            // plugged in
    private const val POLL_BATTERY_MS = 15 * 60_000L  // on battery

    private fun charging(ctx: Context) =
        (ctx.getSystemService(Context.BATTERY_SERVICE) as android.os.BatteryManager).isCharging
    private fun online(ctx: Context): Boolean {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        return cm.getNetworkCapabilities(cm.activeNetwork)
            ?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }

    @Volatile private var thread: Thread? = null
    @Volatile var lastError: String = ""
    @Volatile var lastCheck: Long = 0
    @Volatile var connected = false
    @Volatile private var primed = false
    @Volatile private var soon = false
    private const val SOON_MIN_MS = 30_000L

    /** Check now (e.g. the screen came on), unless the last check was under 30 s ago. */
    fun checkSoon() { soon = true; poke() }
    @Volatile var onStatus: (() -> Unit)? = null

    // opening the encrypted store costs ~300 ms: open it once
    @Volatile private var store: SharedPreferences? = null
    private fun prefs(ctx: Context): SharedPreferences = store ?: synchronized(this) { store ?: open(ctx.applicationContext).also { store = it } }
    private fun open(ctx: Context): SharedPreferences {
        val key = MasterKey.Builder(ctx).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
        return EncryptedSharedPreferences.create(
            ctx, "gmail_secure", key,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM)
    }

    fun email(ctx: Context): String = runCatching { prefs(ctx).getString("email", "") ?: "" }.getOrDefault("")
    fun configured(ctx: Context) = email(ctx).isNotBlank()

    fun status(ctx: Context): JSONObject = JSONObject()
        .put("configured", configured(ctx))
        .put("email", email(ctx))
        .put("connected", connected)
        .put("lastCheck", lastCheck)
        .put("error", lastError)

    fun save(ctx: Context, email: String, appPassword: String) {
        prefs(ctx).edit()
            .putString("email", email.trim())
            .putString("password", appPassword.replace(" ", ""))   // Google shows it in groups of 4
            .putLong("lastUid", -1)
            .apply()
        restart(ctx)
    }

    fun forget(ctx: Context) {
        stop()
        prefs(ctx).edit().clear().apply()
        connected = false; lastError = ""; lastCheck = 0
        synchronized(NotifBus.items) { NotifBus.items.removeAll { it.optString("pkg") == "gmail-imap" } }
        onStatus?.invoke()
    }

    fun restart(ctx: Context) { stop(); primed = false; start(ctx) }

    @Volatile private var appCtx: Context? = null
    /** Cards deleted on the R1 (only the UID, no contents): they don't come back after a restart. */
    private fun hiddenPrefs(ctx: Context) = ctx.getSharedPreferences("gmail_hidden", Context.MODE_PRIVATE)
    fun hide(key: String) {
        val c = appCtx ?: return
        val p = hiddenPrefs(c); val s = p.getStringSet("keys", emptySet())!!.toMutableSet()
        s.add(key); while (s.size > 200) s.remove(s.first())
        p.edit().putStringSet("keys", s).apply()
    }
    private fun hidden(ctx: Context) = hiddenPrefs(ctx).getStringSet("keys", emptySet())!!

    /** Call it away from the UI thread: the first time it opens the encrypted store. */
    @Synchronized fun start(ctx: Context) {
        appCtx = ctx.applicationContext
        if (thread != null || !configured(ctx)) return
        val app = ctx.applicationContext
        hook(app)
        thread = Thread({ loop(app) }, "gmail-imap").apply { isDaemon = true; start() }
    }

    fun stop() {
        thread?.interrupt()
        thread = null
    }

    // the loop waits on this; a new network or plugging in the charger wakes it right away
    private val lock = Object()
    private fun pause(ms: Long): Boolean = try { synchronized(lock) { lock.wait(ms) }; true } catch (e: InterruptedException) { false }
    private fun poke() = synchronized(lock) { lock.notifyAll() }
    @Volatile private var hooked = false
    private fun hook(ctx: Context) {
        if (hooked) return; hooked = true
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        cm.registerDefaultNetworkCallback(object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) = poke()
        })
        ctx.registerReceiver(object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context, i: android.content.Intent) = poke()
        }, android.content.IntentFilter(android.content.Intent.ACTION_POWER_CONNECTED), Context.RECEIVER_NOT_EXPORTED)
    }

    private fun loop(ctx: Context) {
        var last = 0L
        while (!Thread.currentThread().isInterrupted) {
            // plugged in: every minute; on battery: every 15 min; no network: don't even try
            val wait = if (charging(ctx)) POLL_MS else POLL_BATTERY_MS
            if (!online(ctx)) {                      // offline: sleep until a network appears (no wakeups)
                if (!pause(0)) return; continue
            }
            val now = System.currentTimeMillis()
            val left = if (soon && now - last > SOON_MIN_MS) 0 else last + wait - now
            soon = false
            if (left > 0) { if (!pause(left)) return; continue }
            last = System.currentTimeMillis()
            try {
                check(ctx)
                lastError = ""
            } catch (e: InterruptedException) {
                return
            } catch (e: Exception) {
                connected = false
                lastError = when {
                    e is javax.mail.AuthenticationFailedException -> "Accesso rifiutato: controlla email e password per le app"
                    e is javax.mail.MessagingException && (e.nextException is java.io.IOException || e is com.sun.mail.util.MailConnectException) ->
                        "Non raggiungo Gmail: l'R1 è connesso al Wi-Fi?"
                    else -> e.javaClass.simpleName + ": " + (e.message ?: "")
                }
                Log.w(TAG, "check failed: ${e.javaClass.simpleName}")   // never log credentials
            }
            onStatus?.invoke()
        }
    }

    private fun check(ctx: Context) {
        val p = prefs(ctx)
        val email = p.getString("email", "") ?: return
        val password = p.getString("password", "") ?: return
        val props = Properties().apply {
            put("mail.store.protocol", "imaps")
            put("mail.imaps.host", "imap.gmail.com")
            put("mail.imaps.port", "993")
            put("mail.imaps.ssl.enable", "true")
            put("mail.imaps.connectiontimeout", "20000")
            put("mail.imaps.timeout", "30000")
        }
        val store = Session.getInstance(props).getStore("imaps")
        store.connect("imap.gmail.com", email, password)
        try {
            val inbox = store.getFolder("INBOX") as IMAPFolder
            inbox.open(Folder.READ_ONLY)
            connected = true
            lastCheck = System.currentTimeMillis()
            val lastUid = p.getLong("lastUid", -1)
            val next = inbox.uidNext
            if (lastUid < 0 || !primed) {
                // first check since start: show the last 5 unread, without sound
                primed = true
                val unread = inbox.search(javax.mail.search.FlagTerm(javax.mail.Flags(javax.mail.Flags.Flag.SEEN), false))
                unread.takeLast(5).forEach { publish(inbox, it, announce = false) }
            } else if (next > lastUid + 1) {
                val msgs = inbox.getMessagesByUID(lastUid + 1, next - 1).filterNotNull()
                msgs.forEach { publish(inbox, it, announce = true) }
            }
            p.edit().putLong("lastUid", next - 1).apply()
            dropRead(inbox)
            inbox.close(false)
        } finally {
            store.close()
        }
    }

    /**
     * Removes the cards of mails that are no longer unread in the inbox (read on the phone or the Mac,
     * archived or deleted). Only reads flags: nothing is changed on the server.
     */
    private fun dropRead(inbox: IMAPFolder) {
        val mine = synchronized(NotifBus.items) {
            NotifBus.items.filter { it.optString("pkg") == "gmail-imap" }.map { it.getString("key") }
        }
        Log.i(TAG, "checked: ${mine.size} mail card(s) on the R1")    // counts only, never contents
        if (mine.isEmpty()) return
        // only the mails that have a card: their flags in one request (before: every unread mail, then one UID each)
        val t0 = System.currentTimeMillis()
        val uids = mine.mapNotNull { it.removePrefix("gmail:").toLongOrNull() }.toLongArray()
        val msgs = inbox.getMessagesByUID(uids).filterNotNull().toTypedArray()
        inbox.fetch(msgs, javax.mail.FetchProfile().apply { add(javax.mail.FetchProfile.Item.FLAGS) })
        val keep = msgs.filter { !it.isSet(javax.mail.Flags.Flag.SEEN) }.map { "gmail:" + inbox.getUID(it) }.toSet()
        Log.i(TAG, "read state of ${msgs.size} card(s) in ${System.currentTimeMillis() - t0} ms")
        val gone = mine.filter { it !in keep }
        if (gone.isEmpty()) return
        synchronized(NotifBus.items) { NotifBus.items.removeAll { it.optString("key") in gone } }
        Log.i(TAG, "${gone.size} mail(s) read elsewhere: cards removed")
        gone.forEach { NotifBus.listener?.invoke("notification-removed", JSONObject().put("key", it)) }
    }

    private fun publish(inbox: IMAPFolder, m: Message, announce: Boolean) {
        if (m.isSet(javax.mail.Flags.Flag.SEEN)) return     // already read elsewhere: no card
        val uid = inbox.getUID(m)
        if ("gmail:$uid" in hidden(appCtx ?: return)) return  // deleted on the R1
        val from = (m.from?.firstOrNull() as? InternetAddress)?.let { it.personal ?: it.address } ?: "?"
        val subject = m.subject ?: "(senza oggetto)"
        val item = JSONObject()
            .put("key", "gmail:$uid")
            .put("pkg", "gmail-imap")
            .put("app", "Gmail")
            .put("title", "$from · $subject")
            .put("text", runCatching { snippet(m) }.getOrDefault(""))
            .put("time", m.receivedDate?.time ?: System.currentTimeMillis())
        synchronized(NotifBus.items) {
            NotifBus.items.removeAll { it.optString("key") == item.getString("key") }
            NotifBus.items.add(0, item)
        }
        if (announce) NotifBus.listener?.invoke("notification", item)
    }

    /** First ~300 characters of the plain text of the mail. */
    private fun snippet(p: Part): String {
        if (p.isMimeType("text/plain")) return (p.content as String).trim().replace(Regex("\\s+"), " ").take(300)
        if (p.isMimeType("text/html")) return (p.content as String)
            .replace(Regex("(?is)<(style|script|head)[^>]*>.*?</\\1>"), " ").replace(Regex("<[^>]+>"), " ")
            .let { android.text.Html.fromHtml(it, android.text.Html.FROM_HTML_MODE_LEGACY).toString() }   // &amp; &zwnj; ...
            .replace(Regex("[\\u200B-\\u200D\\uFEFF\\u034F\\u00AD]"), "").replace(Regex("\\s+"), " ").trim().take(300)
        if (p.isMimeType("multipart/*")) {
            val mp = p.content as Multipart
            for (i in 0 until mp.count) if (mp.getBodyPart(i).isMimeType("text/plain")) return snippet(mp.getBodyPart(i))
            for (i in 0 until mp.count) snippet(mp.getBodyPart(i)).takeIf { it.isNotBlank() }?.let { return it }
        }
        return ""
    }
}
