package dev.andrea.r1launcher

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import org.json.JSONObject

/**
 * Device position for the mini-apps. The GPS is on only while a page asks for it (start/stop:
 * the Compass and the Camera while they are open); the launcher stops it on pause and on every
 * page change, so it never runs in the background. fix() is a one-shot, low-power reading
 * (last known position, or the network/fused provider) for the weather.
 */
object Locator {
    @Volatile var last: Location? = null
    @Volatile var satsUsed = -1
    @Volatile var satsSeen = -1
    @Volatile var running = false
    var onUpdate: ((JSONObject) -> Unit)? = null
    private val main = Handler(Looper.getMainLooper())
    private var lm: LocationManager? = null

    private val listener = LocationListener { l ->
        if (better(l, last)) last = l
        onUpdate?.invoke(json(last))
    }
    private val gnss = object : GnssStatus.Callback() {
        override fun onSatelliteStatusChanged(s: GnssStatus) {
            satsSeen = s.satelliteCount
            satsUsed = (0 until s.satelliteCount).count { s.usedInFix(it) }
            onUpdate?.invoke(json(last))
        }
        override fun onStopped() { satsUsed = -1; satsSeen = -1 }
    }

    private fun mgr(ctx: Context) = lm ?: (ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager).also { lm = it }
    fun allowed(ctx: Context) = ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    fun enabled(ctx: Context) = runCatching { mgr(ctx).isLocationEnabled }.getOrDefault(false)

    /** Newer, or same age and more precise. */
    private fun better(n: Location, o: Location?): Boolean {
        if (o == null) return true
        val dt = n.time - o.time
        if (dt > 10_000) return true
        if (dt < -10_000) return false
        return !o.hasAccuracy() || (n.hasAccuracy() && n.accuracy <= o.accuracy) || dt > 0 && n.provider == LocationManager.GPS_PROVIDER
    }

    @Suppress("MissingPermission")
    fun start(ctx: Context) {
        if (running || !allowed(ctx)) return
        val m = mgr(ctx)
        runCatching { m.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, listener, Looper.getMainLooper()) }
        if (m.isProviderEnabled(LocationManager.NETWORK_PROVIDER))
            runCatching { m.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 5000L, 0f, listener, Looper.getMainLooper()) }
        runCatching { m.registerGnssStatusCallback(gnss, main) }
        newestKnown(ctx)?.let { if (better(it, last)) last = it }
        running = true
    }

    fun stop() {
        if (!running) return
        lm?.let { m -> runCatching { m.removeUpdates(listener) }; runCatching { m.unregisterGnssStatusCallback(gnss) } }
        running = false; satsUsed = -1; satsSeen = -1
    }

    @Suppress("MissingPermission")
    private fun newestKnown(ctx: Context): Location? {
        if (!allowed(ctx)) return null
        val m = mgr(ctx)
        return m.allProviders.mapNotNull { runCatching { m.getLastKnownLocation(it) }.getOrNull() }.maxByOrNull { it.time }
    }

    /** Best position no older than maxAgeMs (wall clock), or null. */
    fun recent(ctx: Context, maxAgeMs: Long): Location? {
        val c = listOfNotNull(last, newestKnown(ctx)).maxByOrNull { it.time } ?: return null
        return c.takeIf { System.currentTimeMillis() - it.time <= maxAgeMs }
    }

    /** One-shot reading for the weather: a known position up to maxAgeMs old, otherwise one quick
     *  request (fused, then network, then GPS) that gives up after timeoutMs. */
    @Suppress("MissingPermission")
    fun fix(ctx: Context, maxAgeMs: Long, timeoutMs: Long, done: (Location?) -> Unit) {
        if (!allowed(ctx) || !enabled(ctx)) return done(null)
        recent(ctx, maxAgeMs)?.let { return done(it) }
        val m = mgr(ctx)
        val provider = listOf("fused", LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
            .firstOrNull { runCatching { m.isProviderEnabled(it) }.getOrDefault(false) } ?: return done(null)
        val cancel = CancellationSignal()
        var finished = false
        val finish = { l: Location? -> if (!finished) { finished = true; if (l != null && better(l, last)) last = l; done(l) } }
        main.postDelayed({ cancel.cancel(); finish(null) }, timeoutMs)
        runCatching { m.getCurrentLocation(provider, cancel, ctx.mainExecutor) { l -> main.post { finish(l) } } }
            .onFailure { main.post { finish(null) } }
    }

    fun json(l: Location?): JSONObject = JSONObject().apply {
        put("running", running).put("sats", satsUsed).put("satsSeen", satsSeen)
        if (l != null) {
            put("lat", l.latitude).put("lon", l.longitude).put("time", l.time)
                .put("age", (System.currentTimeMillis() - l.time) / 1000).put("provider", l.provider ?: "")
            if (l.hasAccuracy()) put("acc", l.accuracy.toDouble())
            if (l.hasAltitude()) put("alt", l.altitude)
            if (l.hasSpeed()) put("speed", l.speed.toDouble())
            if (l.hasBearing()) put("bearing", l.bearing.toDouble())
        }
    }
}
