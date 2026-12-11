package dev.andrea.r1launcher

import android.webkit.MimeTypeMap
import android.webkit.WebResourceResponse
import androidx.webkit.WebViewAssetLoader
import java.io.File
import java.io.FileInputStream

/** Serves mini-apps from <external files>/apps under https://appassets.androidplatform.net/apps/ */
class AppsPathHandler(private val root: File) : WebViewAssetLoader.PathHandler {
    override fun handle(path: String): WebResourceResponse? {
        val file = File(root, path).canonicalFile
        if (!file.path.startsWith(root.canonicalPath + File.separator) || !file.isFile) {
            return WebResourceResponse("text/plain", "utf-8", 404, "Not Found", null, null)
        }
        val ext = file.extension.lowercase()
        val mime = when (ext) {
            "js", "mjs" -> "text/javascript"
            "json" -> "application/json"
            "wasm" -> "application/wasm"
            "svg" -> "image/svg+xml"
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        }
        return WebResourceResponse(mime, "utf-8", FileInputStream(file)).apply {
            responseHeaders = mapOf("Cache-Control" to "no-cache")
        }
    }
}
