package dev.andrea.r1launcher

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Date
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.net.ServerSocketFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.security.auth.x500.X500Principal

/**
 * "Share mode" of Rullino: a small web page on the Wi-Fi network to look at the photos from an
 * iPhone or a Mac and download them.
 *
 * - The link (token) and the ports are stored, so the same QR / bookmark works in every tab,
 *   every browser and after a restart. Every URL needs the token; nothing is reachable from the
 *   internet (it only listens on the local network, there is no port forwarding).
 * - It stays on while the screen is off (a foreground service holds a wake lock and a Wi-Fi lock)
 *   until it is switched off in Rullino, or after IDLE_MS without requests.
 * - Two ports: http (what the QR opens) and https with a certificate from the R1's own small CA
 *   (see Tls). Once the iPhone trusts that CA the https page is a secure page, where the share
 *   sheet works, so the photos go straight into the Photos app ("Salva N immagini").
 */
object PhotoShare {
    const val IDLE_MS = 30 * 60 * 1000L
    private const val PREFS = "photo_share"
    @Volatile var http: PhotoServer? = null; private set
    @Volatile var https: PhotoServer? = null; private set
    @Volatile var lastHit = 0L; private set
    @Volatile private var httpsIp: String? = null
    fun touch() { lastHit = System.currentTimeMillis() }
    val active get() = http != null

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun token(ctx: Context): String = prefs(ctx).getString("token", null) ?: ByteArray(12)
        .also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        .also { prefs(ctx).edit().putString("token", it).apply() }

    /** Starts (or keeps) the servers for [dir]; returns { url, secureUrl } or { error }. */
    @Synchronized fun start(ctx: Context, dir: File): JSONObject {
        val app = ctx.applicationContext
        val ip = wifiIp() ?: return JSONObject().put("error", "L'R1 non è connesso al Wi-Fi")
        val token = token(app)
        val p = prefs(app)
        if (http?.dir != dir) {
            stopServers()
            http = PhotoServer(app, dir, token, null).also { p.edit().putInt("http", it.start(p.getInt("http", 8765))).apply() }
        }
        p.edit().putBoolean("on", true).putString("folder", dir.name).apply()
        touch()
        runCatching { app.startForegroundService(Intent(app, PhotoShareService::class.java)) }
            .onFailure { Log.w("R1Photo", "no fg service", it) }
        // https follows in the background: the QR only needs the http address
        Thread({ startHttps(app, dir, token, ip); http?.takeIf { it.dir == dir }?.prepareThumbs() }, "photo-prepare").start()
        return info(app, ip)
    }

    @Synchronized private fun startHttps(app: Context, dir: File, token: String, ip: String) {
        if (http?.dir != dir || (https != null && httpsIp == ip)) return      // switched off meanwhile, or already there
        val p = prefs(app)
        https?.stop()                                // the certificate names the address: new address, new certificate
        https = runCatching { PhotoServer(app, dir, token, Tls.context(app, ip)).also { p.edit().putInt("https", it.start(p.getInt("https", 8766))).apply() } }
            .onFailure { Log.w("R1Photo", "no https", it) }.getOrNull()
        httpsIp = ip
    }

    fun info(ctx: Context, ip: String? = wifiIp()): JSONObject {
        val o = JSONObject().put("active", active)
        val h = http
        if (ip != null && h != null) {
            val t = token(ctx)
            o.put("url", "http://$ip:${h.port}/$t/")
            https?.let { o.put("secureUrl", "https://$ip:${it.port}/$t/") }
        }
        return o
    }

    /** After the app restarts (update, crash, reboot) the share mode comes back on if it was on. */
    fun restore(ctx: Context, photosDir: File) {
        val p = prefs(ctx)
        if (!p.getBoolean("on", false) || active) return
        val folder = p.getString("folder", null) ?: return
        Thread { runCatching { start(ctx, File(photosDir, folder)) }.onFailure { Log.w("R1Photo", "restore", it) } }.start()
    }

    @Synchronized fun stop(ctx: Context) {
        prefs(ctx).edit().putBoolean("on", false).apply()
        stopServers()
        runCatching { ctx.applicationContext.stopService(Intent(ctx.applicationContext, PhotoShareService::class.java)) }
    }

    private fun stopServers() { http?.stop(); https?.stop(); http = null; https = null; httpsIp = null }

    /** IPv4 address of the R1 on the Wi-Fi network. */
    fun wifiIp(): String? = runCatching {
        java.net.NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && it.name.startsWith("wlan") }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is java.net.Inet4Address }?.hostAddress
    }.onFailure { Log.w("R1Photo", "no ip") }.getOrNull()
}

/** Keeps the share mode alive with the screen off, and switches it off when nobody uses it. */
class PhotoShareService : Service() {
    private val h = Handler(Looper.getMainLooper())
    private var wake: PowerManager.WakeLock? = null
    private var wifi: android.net.wifi.WifiManager.WifiLock? = null
    private val idle = object : Runnable {
        override fun run() {
            if (!PhotoShare.active || System.currentTimeMillis() - PhotoShare.lastHit > PhotoShare.IDLE_MS) PhotoShare.stop(this@PhotoShareService)
            else h.postDelayed(this, 60_000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("share", "Rullino Wi-Fi", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, "share").setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Rullino sul Wi-Fi").setContentText("Le foto sono visibili sulla rete locale").setOngoing(true).build()
        startForeground(7, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        if (wake == null) wake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "r1launcher:photoshare").apply { acquire() }
        @Suppress("DEPRECATION")
        if (wifi == null) wifi = getSystemService(android.net.wifi.WifiManager::class.java)
            .createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "r1launcher:photoshare").apply { acquire() }
        h.removeCallbacks(idle); h.postDelayed(idle, 60_000)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        h.removeCallbacks(idle)
        runCatching { wake?.release() }; runCatching { wifi?.release() }
        super.onDestroy()
    }
}

/**
 * A tiny certificate authority that lives only on this R1 (files/tls, private to the app, never in git).
 * The iPhone installs ca() once and trusts it; then the https page has a valid certificate for the
 * R1's Wi-Fi address, Safari treats it as a secure page, and the share sheet can save to Photos.
 * The server certificate is re-made when the address changes (the CA stays the same).
 */
object Tls {
    private val PASS = "r1".toCharArray()
    private fun dir(ctx: Context) = File(ctx.filesDir, "tls").apply { mkdirs() }

    private fun rsa() = java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private fun serial() = java.math.BigInteger(64, SecureRandom()).abs()
    private fun sign(b: org.bouncycastle.cert.X509v3CertificateBuilder, key: PrivateKey): X509Certificate =
        org.bouncycastle.cert.jcajce.JcaX509CertificateConverter().getCertificate(
            b.build(org.bouncycastle.operator.jcajce.JcaContentSignerBuilder("SHA256withRSA").build(key)))

    // A key and its certificates are kept as plain files in the app's private folder. They used to be in
    // .p12 files: their password was in this source anyway, and opening one took the R1 about 4 seconds.
    private fun load(ctx: Context, name: String): Pair<PrivateKey, List<X509Certificate>>? = runCatching {
        val kf = File(dir(ctx), "$name.key"); val cf = File(dir(ctx), "$name.crt")
        if (kf.isFile && cf.isFile) {
            val key = java.security.KeyFactory.getInstance("RSA").generatePrivate(java.security.spec.PKCS8EncodedKeySpec(kf.readBytes()))
            val chain = cf.inputStream().use { java.security.cert.CertificateFactory.getInstance("X.509").generateCertificates(it) }.map { it as X509Certificate }
            return@runCatching if (chain.isEmpty()) null else key to chain
        }
        val old = File(dir(ctx), "$name.p12").takeIf { it.isFile } ?: return@runCatching null
        val ks = KeyStore.getInstance("PKCS12").apply { old.inputStream().use { load(it, PASS) } }
        val e = (ks.getKey("k", PASS) as PrivateKey) to ks.getCertificateChain("k").map { it as X509Certificate }
        save(ctx, name, e.first, e.second)           // once: from now on the quick files
        e
    }.onFailure { Log.w("R1Photo", "cannot read $name", it) }.getOrNull()

    private fun save(ctx: Context, name: String, key: PrivateKey, chain: List<X509Certificate>) {
        fun put(f: File, b: ByteArray) { val tmp = File(f.path + ".tmp"); tmp.writeBytes(b); check(tmp.renameTo(f)) }
        put(File(dir(ctx), "$name.key"), key.encoded)
        put(File(dir(ctx), "$name.crt"), chain.map { it.encoded }.reduce { x, y -> x + y })
    }

    private var ca: Pair<PrivateKey, X509Certificate>? = null
    @Synchronized private fun caEntry(ctx: Context): Pair<PrivateKey, X509Certificate> {
        ca?.let { return it }
        load(ctx, "ca")?.let { e -> return (e.first to e.second[0]).also { ca = it } }
        // never replace an existing CA that cannot be read: the iPhone trusts that one
        check(dir(ctx).listFiles { x -> x.name.startsWith("ca.") && !x.name.endsWith(".tmp") }.isNullOrEmpty()) { "CA not readable" }
        val kp = rsa(); val now = System.currentTimeMillis()
        val name = org.bouncycastle.asn1.x500.X500Name("CN=R1 Rullino (casa), O=R1")
        val b = org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder(name, serial(), Date(now - 86_400_000L),
            Date(now + 86_400_000L * 3650), name, kp.public)
            .addExtension(org.bouncycastle.asn1.x509.Extension.basicConstraints, true, org.bouncycastle.asn1.x509.BasicConstraints(0))
            .addExtension(org.bouncycastle.asn1.x509.Extension.keyUsage, true,
                org.bouncycastle.asn1.x509.KeyUsage(org.bouncycastle.asn1.x509.KeyUsage.keyCertSign or org.bouncycastle.asn1.x509.KeyUsage.cRLSign))
            .addExtension(org.bouncycastle.asn1.x509.Extension.subjectKeyIdentifier, false,
                org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils().createSubjectKeyIdentifier(kp.public))
        val cert = sign(b, kp.private)
        save(ctx, "ca", kp.private, listOf(cert))
        return (kp.private to cert).also { ca = it }
    }

    /** The CA certificate (DER), to install on the iPhone. */
    fun caDer(ctx: Context): ByteArray = caEntry(ctx).second.encoded

    /** TLS for [ip], with a server certificate signed by the CA (validity 397 days, as iOS wants). */
    @Synchronized fun context(ctx: Context, ip: String): SSLContext {
        val (caKey, ca) = caEntry(ctx)
        var e = load(ctx, "server-$ip")?.takeIf { (_, chain) ->
            val c = chain[0]
            c.notAfter.after(Date(System.currentTimeMillis() + 86_400_000L * 14)) && runCatching { c.verify(ca.publicKey) }.isSuccess
        }
        if (e == null) {
            dir(ctx).listFiles { x -> x.name.startsWith("server-") }?.forEach { it.delete() }
            val kp = rsa(); val now = System.currentTimeMillis()
            val b = org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder(ca, serial(), Date(now - 86_400_000L),
                Date(now + 86_400_000L * 397), X500Principal("CN=$ip"), kp.public)
                .addExtension(org.bouncycastle.asn1.x509.Extension.basicConstraints, true, org.bouncycastle.asn1.x509.BasicConstraints(false))
                .addExtension(org.bouncycastle.asn1.x509.Extension.keyUsage, true,
                    org.bouncycastle.asn1.x509.KeyUsage(org.bouncycastle.asn1.x509.KeyUsage.digitalSignature or org.bouncycastle.asn1.x509.KeyUsage.keyEncipherment))
                .addExtension(org.bouncycastle.asn1.x509.Extension.extendedKeyUsage, false,
                    org.bouncycastle.asn1.x509.ExtendedKeyUsage(org.bouncycastle.asn1.x509.KeyPurposeId.id_kp_serverAuth))
                .addExtension(org.bouncycastle.asn1.x509.Extension.subjectAlternativeName, false,
                    org.bouncycastle.asn1.x509.GeneralNames(arrayOf(
                        org.bouncycastle.asn1.x509.GeneralName(org.bouncycastle.asn1.x509.GeneralName.iPAddress, ip),
                        org.bouncycastle.asn1.x509.GeneralName(org.bouncycastle.asn1.x509.GeneralName.dNSName, "r1.local"))))
                .addExtension(org.bouncycastle.asn1.x509.Extension.authorityKeyIdentifier, false,
                    org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils().createAuthorityKeyIdentifier(ca))
            e = kp.private to listOf(sign(b, caKey), ca)
            save(ctx, "server-$ip", e.first, e.second)
        }
        val ks = KeyStore.getInstance("PKCS12").apply { load(null, null); setKeyEntry("k", e.first, PASS, e.second.toTypedArray()) }
        val kmf = javax.net.ssl.KeyManagerFactory.getInstance(javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm()).apply { init(ks, PASS) }
        return SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
    }
}

class PhotoServer(private val ctx: Context, val dir: File, private val token: String, private val tls: SSLContext?) {
    private var server: ServerSocket? = null
    var port = 0; private set

    /** Binds [preferred] (so the link stays the same) or, if it is taken, any free port. */
    fun start(preferred: Int): Int {
        val f: ServerSocketFactory = tls?.serverSocketFactory ?: ServerSocketFactory.getDefault()
        val s = runCatching { f.createServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(preferred)) } }
            .getOrElse { f.createServerSocket(0) }
        server = s; port = s.localPort
        Thread({
            while (!s.isClosed) {
                val c = try { s.accept() } catch (e: Exception) { break }
                Thread({ handle(c) }, "photo-http").apply { isDaemon = true; start() }
            }
        }, "photo-server").apply { isDaemon = true; start() }
        return port
    }

    fun stop() { runCatching { server?.close() }; server = null }

    private fun photos() = dir.listFiles { f -> f.name.endsWith(".jpg") }
        ?.sortedByDescending { it.lastModified() } ?: emptyList()

    private fun photo(name: String): File? =
        if (name.matches(Regex("[A-Za-z0-9_.-]+\\.jpg"))) File(dir, name).takeIf { it.isFile } else null

    // ---------- HTTP/1.1 with keep-alive, HEAD and Range ----------

    private class Req(val method: String, val path: String, val query: Map<String, String>, val headers: Map<String, String>, val keep: Boolean) {
        val head get() = method == "HEAD"
    }

    private fun readLine(inp: InputStream): String? {
        val b = java.io.ByteArrayOutputStream()
        while (true) {
            val c = inp.read()
            if (c < 0) return if (b.size() == 0) null else b.toString("ISO-8859-1")
            if (c == '\n'.code) break
            if (c != '\r'.code) b.write(c)
            if (b.size() > 16384) return null
        }
        return b.toString("ISO-8859-1")
    }

    private fun handle(c: Socket) = runCatching {
        c.use { sock ->
            sock.soTimeout = 30_000; sock.tcpNoDelay = true
            if (sock is SSLSocket) sock.startHandshake()
            val inp = BufferedInputStream(sock.getInputStream())
            val out = BufferedOutputStream(sock.getOutputStream(), 64 * 1024)
            while (true) {
                var line = readLine(inp) ?: break
                if (line.isEmpty()) { line = readLine(inp) ?: break }
                val headers = HashMap<String, String>()
                while (true) {
                    val h = readLine(inp) ?: return@use
                    if (h.isEmpty()) break
                    val i = h.indexOf(':'); if (i > 0) headers[h.substring(0, i).trim().lowercase()] = h.substring(i + 1).trim()
                }
                headers["content-length"]?.toLongOrNull()?.let { if (it > 0) inp.skip(it) }
                val p = line.split(" ")
                val target = p.getOrElse(1) { "/" }
                val q = target.indexOf('?')
                val rawPath = if (q >= 0) target.substring(0, q) else target
                val query = if (q < 0) emptyMap() else target.substring(q + 1).split("&").mapNotNull {
                    val e = it.split("=", limit = 2); if (e.size == 2) e[0] to URLDecoder.decode(e[1], "UTF-8") else null
                }.toMap()
                val keep = p.getOrNull(2) == "HTTP/1.1" && !headers["connection"].equals("close", true)
                val req = Req(p[0].uppercase(), URLDecoder.decode(rawPath.replace("+", "%2B"), "UTF-8"), query, headers, keep)
                PhotoShare.touch()
                val again = route(req, out)
                out.flush()
                if (!again) break
            }
        }
    }.onFailure { if (it !is java.net.SocketTimeoutException && it !is java.net.SocketException) Log.d("R1Photo", "req", it) }

    /** Writes the status line and headers; returns whether the connection can be reused. */
    private fun head(out: OutputStream, req: Req, code: String, type: String, len: Long?, extra: List<String> = emptyList()): Boolean {
        val keep = req.keep && len != null
        val sb = StringBuilder("HTTP/1.1 $code\r\nContent-Type: $type\r\n")
        if (len != null) sb.append("Content-Length: $len\r\n")
        sb.append("Connection: ${if (keep) "keep-alive" else "close"}\r\n")
        if (keep) sb.append("Keep-Alive: timeout=30\r\n")
        sb.append("X-Content-Type-Options: nosniff\r\nReferrer-Policy: no-referrer\r\n")
        extra.forEach { sb.append(it).append("\r\n") }
        sb.append("\r\n")
        out.write(sb.toString().toByteArray())
        return keep
    }

    private fun send(out: OutputStream, req: Req, code: String, type: String, body: ByteArray, extra: List<String> = emptyList()): Boolean {
        val k = head(out, req, code, type, body.size.toLong(), extra)
        if (!req.head) out.write(body)
        return k
    }

    private fun notFound(out: OutputStream, req: Req) = send(out, req, "404 Not Found", "text/html; charset=utf-8",
        errorPage("Link non valido", "Questo link non è (più) valido.<br>Sull'R1 apri <b>Rullino → Wi-Fi</b> e inquadra di nuovo il QR.").toByteArray(),
        listOf("Cache-Control: no-store"))

    private fun asset(path: String): ByteArray? = runCatching { ctx.assets.open(path).use { it.readBytes() } }.getOrNull()

    private fun route(req: Req, out: OutputStream): Boolean {
        if (req.method != "GET" && req.method != "HEAD")
            return send(out, req, "405 Method Not Allowed", "text/plain", "no".toByteArray(), listOf("Allow: GET, HEAD"))
        val parts = req.path.trim('/').split("/")
        // fonts and icons are public (no photos in them), so the error page can use them too
        if (parts.firstOrNull() == "_" && parts.size == 3) {
            val name = parts[2]
            val (file, type) = when {
                parts[1] == "f" && name in setOf("PressStart2P-Regular.ttf", "VT323-Regular.ttf") -> "ui/fonts/$name" to "font/ttf"
                parts[1] == "i" && name.matches(Regex("[a-z-]+\\.svg")) -> "ui/icons/$name" to "image/svg+xml"
                else -> return notFound(out, req)
            }
            val b = asset(file) ?: return notFound(out, req)
            return send(out, req, "200 OK", type, b, listOf("Cache-Control: public, max-age=604800"))
        }
        if (parts.firstOrNull() != token) return notFound(out, req)
        if (parts.size == 1 && !req.path.endsWith("/"))
            return send(out, req, "301 Moved Permanently", "text/plain", ByteArray(0), listOf("Location: /$token/"))
        val rest = parts.drop(1)
        return when {
            rest.isEmpty() || rest == listOf("") -> send(out, req, "200 OK", "text/html; charset=utf-8",
                asset("share/index.html") ?: ByteArray(0), listOf("Cache-Control: no-store"))
            rest == listOf("api", "ping") -> send(out, req, "200 OK", "application/json", "{\"ok\":true}".toByteArray(), listOf("Cache-Control: no-store"))
            rest == listOf("api", "list") -> {
                val arr = JSONArray()
                photos().forEach { arr.put(JSONObject().put("n", it.name).put("t", it.lastModified()).put("s", it.length())) }
                val o = JSONObject().put("photos", arr).put("httpPort", PhotoShare.http?.port ?: 0).put("httpsPort", PhotoShare.https?.port ?: 0)
                send(out, req, "200 OK", "application/json; charset=utf-8", o.toString().toByteArray(), listOf("Cache-Control: no-store"))
            }
            rest.size == 2 && rest[0] == "t" -> photo(rest[1])?.let { sendFile(out, req, thumb(it), false, it.name) } ?: notFound(out, req)
            rest.size == 2 && (rest[0] == "p" || rest[0] == "d") ->
                photo(rest[1])?.let { sendFile(out, req, it, rest[0] == "d", it.name) } ?: notFound(out, req)
            rest == listOf("zip") -> sendZip(out, req)
            rest == listOf("R1-certificato.crt") -> send(out, req, "200 OK", "application/x-x509-ca-cert", Tls.caDer(ctx),
                listOf("Content-Disposition: attachment; filename=\"R1-certificato.crt\"", "Cache-Control: no-store"))
            else -> notFound(out, req)
        }
    }

    private fun sendFile(out: OutputStream, req: Req, f: File, download: Boolean, name: String): Boolean {
        val len = f.length()
        val etag = "\"${len.toString(16)}-${f.lastModified().toString(16)}\""
        val extra = mutableListOf("Accept-Ranges: bytes", "ETag: $etag", "Cache-Control: private, max-age=31536000")
        if (download) extra += "Content-Disposition: attachment; filename=\"$name\""
        if (req.headers["if-none-match"] == etag) { head(out, req, "304 Not Modified", "image/jpeg", 0, extra); return req.keep }
        var start = 0L; var end = len - 1; var code = "200 OK"
        val range = req.headers["range"]?.let { Regex("bytes=(\\d*)-(\\d*)").matchEntire(it.trim()) }
        if (range != null) {
            val (a, b) = range.destructured
            if (a.isEmpty() && b.isNotEmpty()) start = maxOf(0L, len - b.toLong())
            else if (a.isNotEmpty()) { start = a.toLong(); if (b.isNotEmpty()) end = minOf(b.toLong(), len - 1) }
            if (start > end || start >= len)
                return send(out, req, "416 Range Not Satisfiable", "text/plain", ByteArray(0), listOf("Content-Range: bytes */$len"))
            code = "206 Partial Content"; extra += "Content-Range: bytes $start-$end/$len"
        }
        val k = head(out, req, code, "image/jpeg", end - start + 1, extra)
        if (!req.head) f.inputStream().use { inp ->
            var skip = start
            while (skip > 0) { val n = inp.skip(skip); if (n <= 0) break; skip -= n }
            val buf = ByteArray(64 * 1024); var left = end - start + 1
            while (left > 0) {
                val n = inp.read(buf, 0, minOf(buf.size.toLong(), left).toInt()); if (n < 0) break
                out.write(buf, 0, n); left -= n
            }
        }
        return k
    }

    /** Uncompressed zip (JPEGs do not compress), streamed: ?f=a.jpg,b.jpg or every photo. */
    private fun sendZip(out: OutputStream, req: Req): Boolean {
        val files = req.query["f"]?.split(",")?.mapNotNull { photo(it.trim()) }?.distinct() ?: photos()
        if (files.isEmpty()) return notFound(out, req)
        val day = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT).format(Date())
        head(out, req, "200 OK", "application/zip", null,
            listOf("Content-Disposition: attachment; filename=\"R1-foto-$day.zip\"", "Cache-Control: no-store"))
        if (req.head) return false
        val z = ZipOutputStream(object : FilterOutputStream(out) {
            override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len) }
            override fun close() { out.flush() }
        })
        z.setMethod(ZipOutputStream.STORED)
        for (f in files) {
            val data = runCatching { f.readBytes() }.getOrNull() ?: continue      // a photo is ~0.5 MB: read it once
            val crc = CRC32().apply { update(data) }
            z.putNextEntry(ZipEntry(f.name).apply { method = ZipEntry.STORED; size = data.size.toLong(); compressedSize = size; this.crc = crc.value; time = f.lastModified() })
            z.write(data)
            z.closeEntry()
        }
        z.finish(); z.close()
        return false
    }

    /** Makes the missing grid pictures as soon as the page is switched on, newest first, a few at a time. */
    fun prepareThumbs() {
        val todo = java.util.concurrent.ConcurrentLinkedQueue(photos())
        repeat(THUMB_THREADS) {
            Thread({ while (server != null) { val f = todo.poll() ?: break; runCatching { thumb(f) } } }, "photo-thumbs")
                .apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1; start() }
        }
    }

    /** ~480 px JPEG for the grid, cached. Different photos are made in parallel, the same one only once. */
    private fun thumb(f: File): File {
        val t = File(ctx.cacheDir, "thumbs/${dir.name}/${f.name}")
        if (t.isFile && t.lastModified() >= f.lastModified()) return t
        return synchronized(LOCKS[(f.name.hashCode() and 0x7fffffff) % LOCKS.size]) { makeThumb(f, t) }
    }

    private fun makeThumb(f: File, t: File): File {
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

    private companion object {
        const val THUMB_THREADS = 4
        val LOCKS = Array(32) { Any() }       // shared by the http and the https server
    }

    private fun errorPage(title: String, msg: String) = """<!doctype html><html lang=it><head><meta charset=utf-8>
<meta name=viewport content="width=device-width,initial-scale=1"><title>Rullino · R1</title><style>
@font-face{font-family:P;src:url(/_/f/PressStart2P-Regular.ttf)}@font-face{font-family:V;src:url(/_/f/VT323-Regular.ttf)}
body{margin:0;background:#000;color:#fff;font:24px/1.15 V,monospace;padding:40px 24px;-webkit-font-smoothing:none}
h1{font:16px/1.5 P,monospace;color:#00a1ff;margin:0 0 20px}b{color:#00a1ff;font-weight:normal}</style></head>
<body><h1>$title</h1><p>$msg</p></body></html>"""
}
