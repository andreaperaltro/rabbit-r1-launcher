package dev.andrea.r1launcher

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Google Gemini API (free tier) for the "Gemini" mini-app.
 * The API key lives only on the R1, encrypted with the Android Keystore; the page never sees it
 * and it is never logged. The page builds the request body, this adds the key and sends it.
 */
object Gemini {
    private const val TAG = "R1Gemini"
    const val DEFAULT_MODEL = "gemini-flash-latest"
    /** answers that make it try the next model: missing, rate limited, overloaded */
    private val RETRY = setOf(404, 429, 500, 503)
    /** tried in order after the chosen model */
    private val FALLBACK = listOf("gemini-flash-latest", "gemini-2.5-flash", "gemini-flash-lite-latest", "gemini-2.5-flash-lite")

    // opening the encrypted store costs ~300 ms (key from the keystore): open it once
    @Volatile private var store: SharedPreferences? = null
    private fun prefs(ctx: Context): SharedPreferences = store ?: synchronized(this) { store ?: open(ctx.applicationContext).also { store = it } }
    private fun open(ctx: Context): SharedPreferences {
        val key = MasterKey.Builder(ctx).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
        return EncryptedSharedPreferences.create(
            ctx, "gemini_secure", key,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM)
    }

    private fun key(ctx: Context) = runCatching { prefs(ctx).getString("key", "") ?: "" }.getOrDefault("")
    fun model(ctx: Context) = runCatching { prefs(ctx).getString("model", "") ?: "" }.getOrDefault("").ifBlank { DEFAULT_MODEL }

    fun status(ctx: Context): JSONObject {
        val k = key(ctx)
        return JSONObject().put("configured", k.isNotBlank())
            .put("hint", if (k.length > 8) "…" + k.takeLast(4) else "")   // only the last 4 characters, to recognise it
            .put("model", model(ctx))
    }

    fun save(ctx: Context, apiKey: String, model: String) {
        val e = prefs(ctx).edit().putString("model", model.trim())
        if (apiKey.isNotBlank()) e.putString("key", apiKey.trim())      // blank = keep the saved key
        e.apply()
    }

    fun forget(ctx: Context) { prefs(ctx).edit().clear().apply() }

    /**
     * Sends [body] (a generateContent request) and returns { status, model, body } as JSON.
     * Runs on the calling thread: call it from a background thread.
     */
    fun ask(ctx: Context, body: String): JSONObject {
        val k = key(ctx)
        if (k.isBlank()) return JSONObject().put("status", 401).put("body", "")
        val chosen = model(ctx)
        val models = (listOf(chosen) + FALLBACK).distinct()
        var last = JSONObject().put("status", 0).put("body", "")
        for (m in models) {
            last = post(m, k, body)
            var st = last.optInt("status")
            if (st == 503 || st == 500) {                    // overloaded: wait a moment and try once more
                Thread.sleep(1500); last = post(m, k, body); st = last.optInt("status")
            }
            if (st !in RETRY) return last
            Log.w(TAG, "model $m answered $st, trying the next one")
        }
        return last
    }

    private fun post(model: String, apiKey: String, body: String): JSONObject = try {
        val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
        val c = url.openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.connectTimeout = 15_000; c.readTimeout = 60_000
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json")
        c.setRequestProperty("x-goog-api-key", apiKey)            // header, not in the URL: never in logs
        c.outputStream.use { it.write(body.toByteArray()) }
        val st = c.responseCode
        val text = (if (st in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
        c.disconnect()
        // status and Google's error text only (it never contains the key)
        Log.i(TAG, "$model -> $st" + if (st != 200) " " + text.replace(Regex("\\s+"), " ").take(300) else "")
        JSONObject().put("status", st).put("model", model).put("body", text)
    } catch (e: Exception) {
        Log.w(TAG, "request failed: ${e.javaClass.simpleName}")
        JSONObject().put("status", 0).put("model", model).put("body", "").put("error", e.javaClass.simpleName)
    }
}
