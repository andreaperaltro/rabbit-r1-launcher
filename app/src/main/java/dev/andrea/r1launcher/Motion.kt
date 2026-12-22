package dev.andrea.r1launcher

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Motion for the mini-apps, worked out here so a page only hears about what changed:
 *  - gestures (Camera): "turn" { deg } when the R1 is turned on its side (how far it is turned clockwise:
 *    0, 90, 180, 270) and "shake" {} after a real shake;
 *  - gravity (Livella): "gravity" { x, y, z }, the accelerometer smoothed here, only when it moves. Not Android's own
 *    gravity sensor: it mixes in the gyroscope, which on the R1 reads -0.03 rad/s when still, and that kept it
 *    about 2 degrees off (measured lying still: accelerometer 0.3 degrees, gravity sensor 1.9).
 * The sensors are on only while the page that asked for them is open and the screen is on.
 */
class Motion(ctx: Context, private val emit: (String, JSONObject) -> Unit) : SensorEventListener {
    private val sm = ctx.getSystemService(SensorManager::class.java)
    private var gestures = false
    private var gravity = false
    private var paused = false

    fun setGestures(on: Boolean) { gestures = on; turn = 0; reversals = 0; started = false; apply() }
    fun setGravity(on: Boolean) { gravity = on; sent = null; smooth = null; apply() }
    fun pause() { paused = true; apply() }
    fun resume() { paused = false; apply() }
    /** A new page: nothing is on until it asks. */
    fun reset() { if (gestures || gravity) { gestures = false; gravity = false; apply() } }

    private fun apply() {
        sm.unregisterListener(this)
        if (paused) return
        if (gestures || gravity) sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
    }

    override fun onAccuracyChanged(s: Sensor?, a: Int) {}
    override fun onSensorChanged(e: SensorEvent) {
        val t = e.timestamp / 1_000_000
        if (gravity) onGravity(e.values, t)
        if (gestures) onAccel(e.values, t)
    }

    // ── gravity: at most ~30 a second, and only for a movement that can be seen (about 0.1 degrees)
    private var sent: FloatArray? = null
    private var sentAt = 0L
    private var smooth: FloatArray? = null
    private fun onGravity(raw: FloatArray, t: Long) {
        // steady when still (averages about half a second), quick when really turned
        val v = smooth ?: raw.copyOf(3).also { smooth = it }
        val off = sqrt((0..2).sumOf { ((raw[it] - v[it]) * (raw[it] - v[it])).toDouble() }).toFloat()
        val k = (off * 0.25f).coerceIn(0.04f, 0.4f)
        for (i in 0..2) v[i] += (raw[i] - v[i]) * k
        val s = sent
        if (s != null && (t - sentAt < 33 || (0..2).all { abs(v[it] - s[it]) < 0.015f })) return
        sent = v.copyOf(3); sentAt = t
        emit("gravity", JSONObject().put("x", v[0].toDouble()).put("y", v[1].toDouble()).put("z", v[2].toDouble()))
    }

    // ── gestures
    private val g = FloatArray(3)              // slow part of the accelerometer: which way is up
    private var started = false
    private var turn = 0
    private var reversals = 0
    private val peak = FloatArray(3)
    private var peakAt = 0L
    private var firstAt = 0L
    private var quietUntil = 0L

    private fun onAccel(v: FloatArray, t: Long) {
        if (!started) { for (i in 0..2) g[i] = v[i]; started = true }
        for (i in 0..2) g[i] += (v[i] - g[i]) * 0.12f
        // turned? One side clearly up; flat on a table or pointing at the floor keeps the last answer
        val x = g[0]; val y = g[1]
        val now = when {
            abs(x) > UP && abs(x) > abs(y) * 1.7f -> if (x < 0) 90 else 270
            abs(y) > UP && abs(y) > abs(x) * 1.7f -> if (y > 0) 0 else 180
            else -> turn
        }
        if (now != turn) { turn = now; emit("turn", JSONObject().put("deg", now)) }
        // a shake: strong pushes that keep reversing (walking or a tap never gives this many, this strong)
        val a = FloatArray(3) { v[it] - g[it] }
        val m = sqrt(a[0] * a[0] + a[1] * a[1] + a[2] * a[2])
        if (m < SHAKE || t < quietUntil) return
        val back = a[0] * peak[0] + a[1] * peak[1] + a[2] * peak[2] < 0
        if (reversals == 0 || t - peakAt > 300) { reversals = 1; firstAt = t }
        else if (back) reversals++
        for (i in 0..2) peak[i] = a[i]
        peakAt = t
        if (reversals >= 5 && t - firstAt < 1500) { reversals = 0; quietUntil = t + 1200; emit("shake", JSONObject()) }
        else if (reversals >= 5) reversals = 0
    }

    private companion object {
        const val UP = 4.5f        // m/s²
        const val SHAKE = 13f      // m/s² on top of gravity
    }
}
