package dev.andrea.r1launcher

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import org.json.JSONObject

/**
 * "Aggiorna via Wi-Fi": Android's wireless debugging, on for 15 minutes at most and only on the home
 * Wi-Fi, so the Mac can install a new build without the cable.
 *
 * On this GSI adb asks for no authorization (ro.adb.secure=0): anyone on the same network could
 * connect while it is on. So the time limit is the protection, and it goes off by itself when:
 * the 15 minutes end, the Wi-Fi changes or drops, the R1 restarts, or "Spegni ora" is pressed.
 * Needs WRITE_SECURE_SETTINGS (granted once over USB by kiosk.sh) and the location permission (to
 * read the network name).
 */
object WifiDebug {
    private const val WINDOW_MS = 15 * 60_000L
    private const val KEY = "adb_wifi_enabled"
    private val main = Handler(Looper.getMainLooper())
    private var watching: ConnectivityManager.NetworkCallback? = null
    private var app: Context? = null
    private val timeUp = Runnable { app?.let { stop(it, "15 minuti finiti") } }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("wifidebug", Context.MODE_PRIVATE)
    private fun bootCount(ctx: Context) = Settings.Global.getInt(ctx.contentResolver, Settings.Global.BOOT_COUNT, -1)
    fun isOn(ctx: Context) = Settings.Global.getInt(ctx.contentResolver, KEY, 0) == 1
    private fun canWrite(ctx: Context) =
        ctx.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) == android.content.pm.PackageManager.PERMISSION_GRANTED

    /** Name of the Wi-Fi network now, or null (not on Wi-Fi, or the name can't be read). */
    fun ssid(ctx: Context): String? = runCatching {
        val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager
        @Suppress("DEPRECATION") val s = wm.connectionInfo?.ssid?.trim('"')
        s?.takeIf { it.isNotBlank() && !it.contains("unknown ssid", true) && it != "0x" }
    }.getOrNull()

    private fun port(): String = runCatching {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
            .invoke(null, "service.adb.tls.port") as String
    }.getOrDefault("").takeIf { it.isNotBlank() && it != "0" } ?: ""

    fun status(ctx: Context): JSONObject {
        val p = prefs(ctx); val now = ssid(ctx); val home = p.getString("home", "") ?: ""
        val on = isOn(ctx)
        return JSONObject()
            .put("on", on)
            .put("home", home)
            .put("ssid", now ?: "")
            .put("atHome", home.isNotEmpty() && now == home)
            .put("canWrite", canWrite(ctx))
            .put("ip", PhotoShare.wifiIp() ?: "")
            .put("port", if (on) port() else "")
            .put("left", if (on) ((p.getLong("until", 0) - System.currentTimeMillis()) / 1000).coerceAtLeast(0) else 0)
    }

    /** Remembers the network we are on now as the home network. */
    fun setHome(ctx: Context): Boolean {
        val s = ssid(ctx) ?: return false
        prefs(ctx).edit().putString("home", s).apply(); return true
    }

    /** Turns it on for 15 minutes. Returns an error message, or null when it is on. */
    fun start(ctx: Context): String? {
        if (!canWrite(ctx)) return "Manca un permesso: collega il cavo una volta e lancia kiosk.sh dal Mac."
        val home = prefs(ctx).getString("home", "") ?: ""
        val now = ssid(ctx) ?: return "Non vedo il nome della rete Wi-Fi (Wi-Fi spento o posizione disattivata)."
        if (home.isEmpty() || now != home) return "Funziona solo sulla rete di casa."
        val until = System.currentTimeMillis() + WINDOW_MS
        prefs(ctx).edit().putLong("until", until).putInt("boot", bootCount(ctx)).apply()
        Settings.Global.putInt(ctx.contentResolver, KEY, 1)
        arm(ctx, until)
        Log.i("R1", "wireless debugging on for 15 min")
        return null
    }

    fun stop(ctx: Context, why: String) {
        val c = ctx.applicationContext
        if (canWrite(c) && isOn(c)) runCatching { Settings.Global.putInt(c.contentResolver, KEY, 0) }
        prefs(c).edit().remove("until").apply()
        main.removeCallbacks(timeUp)
        alarm(c)?.let { (am, pi) -> am.cancel(pi) }
        watching?.let { cb -> runCatching { c.getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(cb) } }
        watching = null
        Log.i("R1", "wireless debugging off: $why")
    }

    /** At launch, after a restart, on each resume: anything not allowed any more goes off. */
    fun check(ctx: Context) {
        if (!isOn(ctx)) { if (watching != null) stop(ctx, "già spento"); return }
        val p = prefs(ctx); val until = p.getLong("until", 0)
        when {
            until == 0L -> stop(ctx, "acceso fuori dal launcher")      // also turned on by hand in Android's settings
            System.currentTimeMillis() >= until -> stop(ctx, "15 minuti finiti")
            p.getInt("boot", -2) != bootCount(ctx) -> stop(ctx, "R1 riavviato")
            ssid(ctx).let { it == null || it != p.getString("home", "") } -> stop(ctx, "rete cambiata")
            else -> arm(ctx, until)
        }
    }

    private fun alarm(c: Context): Pair<AlarmManager, PendingIntent>? = runCatching {
        val pi = PendingIntent.getBroadcast(c, 7, Intent(c, WifiDebugReceiver::class.java).setAction("dev.andrea.r1launcher.WIFI_DEBUG_OFF"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        c.getSystemService(AlarmManager::class.java) to pi
    }.getOrNull()

    /** Timer in the process + an alarm (if the process dies) + a watch on the network. */
    private fun arm(ctx: Context, until: Long) {
        val c = ctx.applicationContext; app = c
        main.removeCallbacks(timeUp)
        main.postDelayed(timeUp, (until - System.currentTimeMillis()).coerceAtLeast(0))
        alarm(c)?.let { (am, pi) -> am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, until, pi) }
        if (watching == null) {
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onLost(network: Network) { main.postDelayed({ check(c) }, 500) }
                override fun onAvailable(network: Network) { main.postDelayed({ check(c) }, 1500) }
                override fun onCapabilitiesChanged(network: Network, caps: android.net.NetworkCapabilities) { main.postDelayed({ check(c) }, 1500) }
            }
            runCatching { c.getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(cb); watching = cb }
        }
    }
}

/** The 15-minute alarm, and the R1 starting up: wireless debugging is always off after a restart. */
class WifiDebugReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.action == Intent.ACTION_BOOT_COMPLETED) WifiDebug.stop(c, "R1 riavviato") else WifiDebug.check(c)
    }
}
