package dev.andrea.r1launcher

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.webkit.WebResourceResponse
import androidx.webkit.WebViewAssetLoader
import java.io.File

/** ~480 px copies of the photos, cached: for the Rullino grid, the Camera's corner and the Wi-Fi page. */
object Thumbs {
    private val LOCKS = Array(32) { Any() }
    private fun at(ctx: Context, folder: String, name: String) = File(ctx.cacheDir, "thumbs/$folder/$name")

    /** The small copy of [f], made now if missing (the photo itself if it can't be). Different photos are
     *  made in parallel, the same one only once. */
    fun of(ctx: Context, f: File): File {
        val t = at(ctx, f.parentFile!!.name, f.name)
        if (t.isFile && t.lastModified() >= f.lastModified()) return t
        return synchronized(LOCKS[(f.name.hashCode() and 0x7fffffff) % LOCKS.size]) { make(f, t) }
    }

    fun drop(ctx: Context, folder: String, name: String) { at(ctx, folder, name).delete() }

    private fun make(f: File, t: File): File {
        if (t.isFile && t.lastModified() >= f.lastModified()) return t
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, o)
        var s = 1
        while (maxOf(o.outWidth, o.outHeight) / (s * 2) >= 480) s *= 2
        val b = BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = s }) ?: return f
        t.parentFile?.mkdirs()
        val tmp = File(t.path + ".tmp")
        tmp.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 82, it) }
        b.recycle()
        return if (tmp.renameTo(t)) t else f
    }

    /** /thumbs/<folder>/<name>: photo names are never reused, so the page may keep them. */
    class Handler(private val ctx: Context, private val root: File) : WebViewAssetLoader.PathHandler {
        override fun handle(path: String): WebResourceResponse? {
            val f = File(root, path).canonicalFile
            if (!f.path.startsWith(root.canonicalPath + File.separator) || !f.isFile || !f.name.endsWith(".jpg"))
                return WebResourceResponse("text/plain", "utf-8", 404, "Not Found", null, null)
            val t = runCatching { of(ctx, f) }.getOrDefault(f)
            return WebResourceResponse("image/jpeg", null, t.inputStream()).apply {
                responseHeaders = mapOf("Cache-Control" to "max-age=86400") }
        }
    }
}
