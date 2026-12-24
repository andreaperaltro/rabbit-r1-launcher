package dev.andrea.r1launcher

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewAssetLoader
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

class MainActivity : Activity(), SensorEventListener {

    companion object {
        const val ORIGIN = "https://appassets.androidplatform.net"
        const val HOME_URL = "$ORIGIN/assets/home/index.html"
        const val DEV_URL = "http://localhost:8080/"
        const val HOLD_MS = 3000L
        /** push-app.sh: a mini-app copied over adb to <external files>/push/<name> (only adb can write there) */
        const val PUSH_APP = "dev.andrea.r1launcher.PUSH_APP"
        const val CAMERA_URL = "$ORIGIN/apps/camera/index.html"
        /** apps that use a single press themselves; elsewhere a press opens the Camera */
        val BUTTON_APPS = listOf("camera", "gemini", "hello")
        /** The launcher's photo folders inside Pictures (Memoria counts and cleans only these). */
        val PHOTO_FOLDERS = listOf("Rullino")
        /** set by a page while it needs the side button (e.g. to confirm in a menu); reset on every page */
        @Volatile var pageWantsButton = false
        /** set by a page while back should close something of its own (a menu, a full view) instead of going home */
        @Volatile var pageWantsBack = false
        private const val TAG = "R1Launcher"
        private const val LEFT_EDGE_PX = 30f   // left strip where the "back" swipe starts
        private const val EDGE_PX = 36f   // bottom strip (screen px) where the dock swipe starts
    }

    private lateinit var web: WebView
    private lateinit var banner: android.widget.LinearLayout
    private lateinit var dock: android.widget.FrameLayout
    private var edgeStartY = -1f
    private var pageSwipeX = -1f
    private var pageSwipeY = 0f
    private var pageSwiping = false
    private var edgeSwiping = false
    /** Banner leaves upwards, the way it came. */
    private val hideBanner = Runnable {
        banner.animate().translationY(-(banner.height + 40f)).setDuration(250)
            .setInterpolator(android.view.animation.AccelerateInterpolator(2f))
            .withEndAction { banner.visibility = View.GONE; banner.translationY = 0f }.start()
    }
    private lateinit var appsDir: File
    private lateinit var photosDir: File
    /** Android's voice, started the first time it is needed (Gemini, speak). */
    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    private var ttsQueue: (() -> Unit)? = null
    private fun voice(then: (() -> Unit)? = null) {          // UI thread
        if (ttsReady) { then?.invoke(); return }
        if (then != null) ttsQueue = then
        if (tts == null) tts = TextToSpeech(this) { status -> main.post {
            if (status == TextToSpeech.SUCCESS) { tts?.language = Locale.ITALIAN; ttsReady = true; ttsQueue?.invoke() }
            else { tts?.shutdown(); tts = null }
            ttsQueue = null
        } }
    }
    private lateinit var motion: Motion
    private var sensorManager: SensorManager? = null
    private var motionOn = false
    private var headingOn = false
    private val main = Handler(Looper.getMainLooper())

    /** Side button: press = the app's action, double press = sleep, hold 3 s = power menu. */
    private val sideButton by lazy {
        SideButton(onEvent = { onButton(it) }, sleep = { sleepNow() }, powerMenu = { KeyBus.service?.powerMenu() },
            // instant press (no 300 ms wait for a double press) in the Camera, in the menu and in pages that
            // take the button (Settings, Share menu): a double press still sleeps
            instant = { dock.visibility == View.VISIBLE || pageWantsButton || web.url?.contains("/apps/camera/") == true })
    }
    private lateinit var root: android.widget.FrameLayout
    private lateinit var cam: NativeCam
    private val bridge by lazy { Bridge() }
    private fun camNative() = getSharedPreferences("settings", MODE_PRIVATE).getString("cam_engine", "native") == "native"

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        KeyBus.activityAlive = true
        // The screen turns off by itself after the system timeout (Settings → screen_off_timeout).

        appsDir = File(filesDir, "apps").apply { mkdirs() }
        // Photos live in ONE place: the public Pictures/<folder> (Galleria, share sheet, Mac via USB).
        // Before, each photo was also kept in the app's own files/photos: moveOldPhotos() merges that copy.
        photosDir = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_PICTURES).apply { mkdirs() }
        Thread { moveOldPhotos() }.start()
        PhotoShare.restore(this, photosDir)
        WifiDebug.check(this)
        installBundledApps()
        Thread { appList() }.start()
        motion = Motion(this) { type, d -> emit(type, d) }

        WebView.setWebContentsDebuggingEnabled(true)
        web = WebView(this)
        root = android.widget.FrameLayout(this)
        root.setBackgroundColor(0xFF000000.toInt())
        root.addView(web)
        banner = buildBanner()
        root.addView(banner)
        dock = buildDock()
        root.addView(dock)
        setContentView(root)
        goImmersive()
        cam = NativeCam(this, root, web, { t, d -> emit(t, d) }, { on -> hold(on) }) { folder, name, jpeg, desc ->
            bridge.writePhoto(folder, name, jpeg, desc).also { path ->
                if (path.isNotEmpty()) runCatching { Thumbs.of(applicationContext, File(photosDir, path)) } }
        }

        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler("/apps/", AppsPathHandler(appsDir))
            .addPathHandler("/photos/", AppsPathHandler(photosDir))
            .addPathHandler("/thumbs/", Thumbs.Handler(applicationContext, photosDir))
            .build()

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true      // respect <meta viewport width=480> (1 CSS px = 1 screen px)
            allowFileAccess = false
            allowContentAccess = false
        }
        web.setBackgroundColor(0xFF000000.toInt())
        web.isVerticalScrollBarEnabled = false
        web.isHorizontalScrollBarEnabled = false
        web.addJavascriptInterface(bridge, "R1Native")
        GmailWatcher.onStatus = { main.post { emit("gmail-status", GmailWatcher.status(this)) } }
        // with no lock screen the activity stays resumed when the screen turns off: tell the page directly
        registerReceiver(screenReceiver, android.content.IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_SCREEN_ON) })
        registerReceiver(powerReceiver, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        Thread { GmailWatcher.start(applicationContext) }.start()
        Locator.onUpdate = { j -> main.post { emit("location", j) } }
        main.postDelayed(pruneTick, 5 * 60_000L)
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                loader.shouldInterceptRequest(request.url)
            override fun onPageCommitVisible(view: WebView, url: String) { revealBack() }
            // a new page: the GPS and the compass are on only while the page that asked for them is open
            // only our pages (and the dev server) in the launcher's own window
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url.toString()
                if (!request.isForMainFrame || ours(u) || u.startsWith(DEV_URL)) return false
                Log.w(TAG, "blocked a page that is not ours"); return true
            }
            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) { 
                endHold()
                if (url.contains("/apps/camera/") && camNative()) cam.prepare() else cam.hide()   // camera opening with the page
                Locator.stop(); stopHeading(); motion.reset(); if (motionOn) { motionOn = false; stopMotion() }
                pageWantsButton = false; pageWantsBack = false
                if (url.contains("/apps/gemini/")) voice()        // ready by the time there is an answer to read
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                // camera and microphone only for our pages and the dev server
                val o = request.origin.toString().trimEnd('/') + "/"
                main.post { if (ours(o) || o == DEV_URL) request.grant(request.resources) else request.deny() }
            }
            override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                Log.d(TAG, "js: ${m.message()} (${m.sourceId()}:${m.lineNumber()})")
                return true
            }
        }

        requestRuntimePermissions()
        sensorManager = getSystemService(SENSOR_SERVICE) as SensorManager

        web.loadUrl(intent?.dataString?.takeIf { ours(it) } ?: HOME_URL)   // the dev mode only from Settings
        if (intent?.action == PUSH_APP) installPushed(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Pressing "home" while already in the launcher goes back to the app list.
        val data = intent.dataString
        when {
            intent.action == Intent.ACTION_ASSIST || intent.action == "dev.andrea.r1launcher.POWER_MENU" -> showPowerMenu()
            intent.action == "dev.andrea.r1launcher.DEMO" && intent.getBooleanExtra("ping", false) ->
                if (NotifBus.demo) onNotification("notification", NotifBus.demoPing())
            intent.action == "dev.andrea.r1launcher.DEMO" -> {
                NotifBus.demo = intent.getBooleanExtra("on", true)
                if (!NotifBus.demo) synchronized(NotifBus.demoNew) { NotifBus.demoNew.clear() }
                web.reload()
            }
            intent.action == PUSH_APP -> installPushed(intent)
            ours(data) -> go(data!!)
            intent.hasCategory(Intent.CATEGORY_HOME) -> go(HOME_URL)
        }
    }

    override fun onResume() {
        super.onResume()
        WifiDebug.check(this)
        goImmersive()
        enterKiosk()
        KeyBus.launcherInForeground = true
        getSharedPreferences("state", MODE_PRIVATE).edit().putBoolean("front", true).apply()
        KeyBus.listener = { ev -> main.post { onSideButton(ev) }; true }
        NotifBus.listener = { type, item -> main.post { onNotification(type, item) } }
        if (motionOn) startMotion()
        motion.resume()
        if (headingOn) startHeading()
        ensureButtonService()
        cam.screen(true)
        emit("resume", JSONObject())          // screen on / back to the launcher: the Camera reopens its stream
    }

    override fun onPause() {
        emit("pause", JSONObject())           // screen off: the Camera releases the camera
        cam.screen(false)
        KeyBus.launcherInForeground = false
        getSharedPreferences("state", MODE_PRIVATE).edit().putBoolean("front", false).apply()
        KeyBus.listener = null
        NotifBus.listener = null
        sensorManager?.unregisterListener(this)
        motion.pause()
        Locator.stop()                        // never in the background: the page restarts it on "resume"
        super.onPause()
    }

    /** Android drops the accessibility service after a force-stop or some crashes: without it the side
     *  button and the power menu do nothing. With WRITE_SECURE_SETTINGS (granted once over adb by
     *  kiosk.sh) the launcher puts it back by itself. */
    private fun ensureButtonService() {
        val me = "$packageName/${ButtonService::class.java.name}"
        val cr = contentResolver
        val list = android.provider.Settings.Secure.getString(cr, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
        if (list.split(':').any { it.equals(me, true) || it.equals("$packageName/.ButtonService", true) }) return
        if (checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) != android.content.pm.PackageManager.PERMISSION_GRANTED) return
        runCatching {
            android.provider.Settings.Secure.putString(cr, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                listOf(list, me).filter { it.isNotBlank() }.joinToString(":"))
            android.provider.Settings.Secure.putInt(cr, android.provider.Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            Log.i("R1", "button service re-enabled")
        }
    }

    /**
     * Plugged in (USB or charger): keep the screen on, at 100% brightness. Android's "stay on while
     * plugged in" alone still dims it after the timeout. On battery: normal timeout, no flag.
     */
    private val powerReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: android.content.Context, i: Intent) {
            val now = i.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) != 0
            if (now != plugged) { plugged = now; chargeFull = now; applyBrightness() }
            if (plugged) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private val mailSoon = Runnable { GmailWatcher.checkSoon() }
    private val screenReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: android.content.Context, i: Intent) {
            emit(if (i.action == Intent.ACTION_SCREEN_OFF) "pause" else "resume", JSONObject())
            if (i.action == Intent.ACTION_SCREEN_OFF) motion.pause() else motion.resume()
            cam.screen(i.action == Intent.ACTION_SCREEN_ON)
            // the mail can wait a moment: waking up is for the screen and, in the Camera, the camera
            main.removeCallbacks(mailSoon)
            if (i.action == Intent.ACTION_SCREEN_ON) { main.postDelayed(mailSoon, 4000); pruneNotifs() }   // drop mails read elsewhere, expired cards
        }
    }

    /**
     * Older versions kept every photo twice: files/photos/<folder> (the app) and Pictures/<folder>.
     * Now only Pictures. For each old app copy: identical file already in Pictures (same SHA-256) →
     * the app copy is deleted; missing in Pictures → copied there (same date), checked, then deleted;
     * different file with the same name → left where it is, untouched.
     */
    private fun moveOldPhotos() {
        val old = File(filesDir, "photos"); if (!old.isDirectory) return
        fun sha(f: File) = java.security.MessageDigest.getInstance("SHA-256").let { md ->
            f.inputStream().use { i -> val b = ByteArray(65536); while (true) { val n = i.read(b); if (n < 0) break; md.update(b, 0, n) } }
            md.digest().joinToString("") { "%02x".format(it) } }
        var dup = 0; var moved = 0; var kept = 0; var freed = 0L
        old.listFiles()?.filter { it.isDirectory }?.forEach { dir ->
            val dest = File(photosDir, dir.name).apply { mkdirs() }
            dir.listFiles { f -> f.isFile }?.forEach { f ->
                runCatching {
                    val t = File(dest, f.name)
                    when {
                        t.exists() && t.length() == f.length() && sha(t) == sha(f) -> { val n = f.length(); if (f.delete()) { dup++; freed += n } else kept++ }
                        !t.exists() -> {
                            f.copyTo(t); t.setLastModified(f.lastModified())
                            if (sha(t) == sha(f)) { f.delete(); moved++
                                android.media.MediaScannerConnection.scanFile(this, arrayOf(t.path), arrayOf("image/jpeg"), null) } else kept++
                        }
                        else -> kept++
                    }
                }.onFailure { kept++; Log.w("R1", "moveOldPhotos ${f.name}", it) }
            }
            if (dir.listFiles().isNullOrEmpty()) dir.delete()
        }
        if (old.listFiles().isNullOrEmpty()) old.delete()
        if (dup + moved + kept > 0) Log.i("R1", "photos: $dup duplicates removed (${freed / 1_000_000} MB), $moved moved to Pictures, $kept left")
        // thumbnails of the Wi-Fi page were keyed by the old folder: rebuilt on demand
        if (dup + moved > 0) File(cacheDir, "thumbs").deleteRecursively()
    }

    override fun onDestroy() {
        KeyBus.activityAlive = false
        main.removeCallbacks(mailSoon); endHold()
        main.removeCallbacks(pruneTick)
        runCatching { unregisterReceiver(screenReceiver) }
        runCatching { unregisterReceiver(powerReceiver) }
        tts?.shutdown()
        cam.hide()
        web.destroy()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) goImmersive()
    }

    // ---- notifications ----

    /** Menu that slides up from the bottom edge, above any mini-app (Figma "R1-App" → Menu, 10:2). */
    private val vt323 by lazy { runCatching { android.graphics.Typeface.createFromAsset(assets, "ui/fonts/VT323-Regular.ttf") }.getOrDefault(android.graphics.Typeface.MONOSPACE) }
    private val pressStart by lazy { runCatching { android.graphics.Typeface.createFromAsset(assets, "ui/fonts/PressStart2P-Regular.ttf") }.getOrDefault(android.graphics.Typeface.MONOSPACE) }
    private var dockSel = 0
    private val dockActions = mutableListOf<() -> Unit>()

    private fun buildDock(): android.widget.FrameLayout {
        val scrim = android.widget.FrameLayout(this)
        scrim.setBackgroundColor(0xFF000000.toInt())
        scrim.visibility = View.GONE
        scrim.layoutParams = android.widget.FrameLayout.LayoutParams(-1, -1)
        val panel = MenuScroll(this) { hideDock() }.apply {
            tag = "panel"
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setBackgroundColor(0xFF000000.toInt())
            layoutParams = android.widget.FrameLayout.LayoutParams(-1, -1)
        }
        panel.addView(android.widget.LinearLayout(this).apply {
            tag = "row"; orientation = android.widget.LinearLayout.VERTICAL
            setPadding(30, 30, 30, 30)
            setOnClickListener { hideDock() }   // tap on the empty area closes it
        }, android.widget.FrameLayout.LayoutParams(-1, -1))
        panel.isFillViewport = true
        scrim.addView(panel)
        return scrim
    }

    /** The mini-apps with their manifests, sorted by "order" (default 50), then by folder name. Read once
     *  (~0.1 s) and kept: they only change when one is sent from the Mac (forgetApps). */
    private class App(val id: String, val m: JSONObject)
    @Volatile private var apps: List<App>? = null
    private fun forgetApps() { apps = null }
    private fun appList(): List<App> = apps ?: synchronized(this) { apps ?: (appsDir.listFiles() ?: emptyArray())
        .filter { File(it, "index.html").isFile }
        .map { d -> App(d.name, File(d, "manifest.json").takeIf { it.isFile }?.let { runCatching { JSONObject(it.readText()) }.getOrNull() } ?: JSONObject()) }
        .sortedWith(compareBy<App>({ it.m.optInt("order", 50) }, { it.id })).also { apps = it } }

    private fun installPushed(i: Intent) {
        val name = (i.getStringExtra("name") ?: "").replace(Regex("[^A-Za-z0-9_-]"), "")
        val src = File(getExternalFilesDir("push"), name)
        if (name.isEmpty() || !File(src, "index.html").isFile) { Log.w(TAG, "push: nothing to install"); return }
        Thread {
            runCatching {
                val tmp = File(cacheDir, "push-$name").apply { deleteRecursively() }
                check(src.copyRecursively(tmp, true))
                val dest = File(appsDir, name)
                dest.deleteRecursively(); check(tmp.renameTo(dest))
                src.deleteRecursively(); forgetApps()
                Log.i(TAG, "push: $name installed")
                main.post { go("$ORIGIN/apps/$name/index.html") }
            }.onFailure { Log.w(TAG, "push: $name failed", it) }
        }.start()
    }

    /** Menu item: 420 wide, 2px white border, radius 10, padding 10/20, gap 20, 48px pixel icon + VT323 40px. */
    private fun dockItem(pixel: String, name: String, onTap: () -> Unit): View {
        val res = resources.getIdentifier("px_" + pixel.replace('-', '_'), "drawable", packageName)
        return android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(22, 12, 22, 12)   // the 2px stroke is drawn inside: 2 + 10/20 as in Figma
            layoutParams = android.widget.LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = 10 }
            if (res != 0) addView(android.widget.ImageView(context).apply {
                tag = "icon"; setImageResource(res)
                layoutParams = android.widget.LinearLayout.LayoutParams(48, 48).apply { rightMargin = 20 }
            }) else addView(android.widget.TextView(context).apply {
                tag = "letter"; text = name.take(1).uppercase(); typeface = pressStart
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 32f); gravity = android.view.Gravity.CENTER
                includeFontPadding = false
                layoutParams = android.widget.LinearLayout.LayoutParams(48, 48).apply { rightMargin = 20 }
            })
            addView(android.widget.TextView(context).apply {
                tag = "label"; text = name; typeface = vt323; maxLines = 1
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 40f)
                includeFontPadding = false
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            setOnClickListener { hideDock(); r1Vibrate(20); onTap() }
        }
    }

    /** Selected item is inverted: white background, black icon and text. */
    private fun paintDock() {
        val row = dock.findViewWithTag<android.widget.LinearLayout>("row")
        for (i in 0 until row.childCount) {
            val item = row.getChildAt(i) as android.widget.LinearLayout
            val on = i == dockSel
            val fg = if (on) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
            item.background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = 10f; setStroke(2, 0xFFFFFFFF.toInt())
                setColor(if (on) 0xFFFFFFFF.toInt() else 0xFF000000.toInt())
            }
            item.findViewWithTag<android.widget.ImageView>("icon")?.setColorFilter(fg, android.graphics.PorterDuff.Mode.SRC_IN)
            item.findViewWithTag<android.widget.TextView>("letter")?.setTextColor(fg)
            item.findViewWithTag<android.widget.TextView>("label")?.setTextColor(fg)
        }
    }

    /** Scrolls only as far as needed: the selected item and a piece of the next one stay on screen. */
    private fun followDock(smooth: Boolean) {
        val panel = dock.findViewWithTag<android.widget.ScrollView>("panel")
        val v = dock.findViewWithTag<android.widget.LinearLayout>("row").getChildAt(dockSel) ?: return
        val peek = v.height / 2 + 10
        val y = panel.scrollY.coerceAtLeast(v.bottom + peek - panel.height).coerceAtMost(v.top - peek).coerceAtLeast(0)
        if (smooth) panel.smoothScrollTo(0, y) else panel.scrollTo(0, y)
    }

    /** A menu a little too long for the screen gets tighter items (48 px icons stay); longer than that, it scrolls. */
    private fun fitDock(row: android.widget.LinearLayout) {
        val n = row.childCount; val h = root.height
        val tight = h > 0 && n * (48 + 24) + (n - 1) * 10 + 60 > h
        val fit = if (tight) ((h - 2 * 16 - (n - 1) * 6) / n - 48).coerceIn(12, 24) / 2 else 12
        val edge = if (tight) 16 else 30
        row.setPadding(30, edge, 30, edge)
        for (i in 0 until n) row.getChildAt(i).apply {
            setPadding(22, fit, 22, fit)
            (layoutParams as android.widget.LinearLayout.LayoutParams).bottomMargin = if (i == n - 1) 0 else if (tight) 6 else 10
        }
    }

    private fun moveDock(dir: String) {
        val n = dockActions.size
        if (n == 0) return
        val next = (dockSel + if (dir == "down") 1 else -1).coerceIn(0, n - 1)
        if (next != dockSel) { dockSel = next; r1Vibrate(8); paintDock(); followDock(true) }
    }

    private fun showDock() {
        val row = dock.findViewWithTag<android.widget.LinearLayout>("row")
        row.removeAllViews(); dockActions.clear()
        val url = web.url ?: ""
        dockSel = 0
        fun add(pixel: String, name: String, current: Boolean, go: () -> Unit) {
            if (current) dockSel = dockActions.size
            dockActions.add(go)
            row.addView(dockItem(pixel, name, go))
        }
        add("home", "Home", url.startsWith(HOME_URL)) { go(HOME_URL) }
        appList().forEach { a ->
            val m = a.m
            if (m.optString("kind") == "setting") return@forEach   // these live inside "Settings"
            add(m.optString("pixel", ""), m.optString("name", a.id), url.contains("/apps/${a.id}/")) {
                go("$ORIGIN/apps/${a.id}/index.html")
            }
        }
        openPanel(row)
    }

    /** Hold the side button: Spegni / Riavvia / Sleep / Annulla, in the same style as the menu. */
    private fun showPowerMenu() {
        val row = dock.findViewWithTag<android.widget.LinearLayout>("row")
        row.removeAllViews(); dockActions.clear()
        fun add(pixel: String, name: String, go: () -> Unit) { dockActions.add(go); row.addView(dockItem(pixel, name, go)) }
        val svc = KeyBus.service
        add("octagon-times", "Spegni") { svc?.powerAction("shutdown") ?: r1Vibrate(80) }
        add("refresh", "Riavvia") { svc?.powerAction("reboot") ?: r1Vibrate(80) }
        add("moon", "Sleep") { sleepNow() }
        add("times", "Annulla") { }
        dockSel = dockActions.size - 1          // "Annulla" selected: nothing happens by mistake
        openPanel(row)
    }

    private fun openPanel(row: android.widget.LinearLayout) {
        if (dock.visibility != View.VISIBLE) snapshot { dockShot = it; reallyOpenPanel(row) } else reallyOpenPanel(row)
    }

    private fun reallyOpenPanel(row: android.widget.LinearLayout) {
        fitDock(row); paintDock()
        // soft entrance: the panel rises with a long ease-out, the items follow one after the other
        val panel = dock.findViewWithTag<View>("panel")
        panel.scrollTo(0, 0)                    // not where the last menu was left
        panel.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (panel.height == 0 || row.isLayoutRequested) return true
                panel.viewTreeObserver.removeOnPreDrawListener(this); followDock(false); return true
            }
        })
        val ease = android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f)
        dock.animate().cancel(); panel.animate().cancel()
        dock.alpha = 0f; dock.visibility = View.VISIBLE
        goImmersive()
        panel.translationY = 120f
        dock.animate().alpha(1f).setDuration(220).setInterpolator(ease).start()
        panel.animate().translationY(0f).setDuration(380).setInterpolator(ease).start()
        for (i in 0 until row.childCount) row.getChildAt(i).apply {
            alpha = 0f; translationY = 40f
            animate().alpha(1f).translationY(0f).setStartDelay(40L + i * 35L).setDuration(320).setInterpolator(ease).start()
        }
        r1Vibrate(15)
    }

    private fun hideDock() {
        if (dock.visibility != View.VISIBLE) return
        val ease = android.view.animation.PathInterpolator(0.4f, 0f, 1f, 1f)
        dock.findViewWithTag<View>("panel").animate().translationY(80f).setDuration(220).setInterpolator(ease).start()
        dock.animate().alpha(0f).setDuration(220).setInterpolator(ease).withEndAction { dock.visibility = View.GONE; dockShot = null }.start()
        goImmersive()
    }

    // ---- volume ----

    // ---- screen brightness, in 10 steps (system setting when allowed, else just this window) ----
    private val BRIGHT_STEPS = 10
    private var plugged = false
    private var ownBright = -1f              // window brightness chosen in Settings when the system one can't be written
    /** true from plugging in until the brightness is changed in Settings: full brightness while charging */
    private var chargeFull = false
    /** Plugged in: full brightness, until you move the brightness in Settings (then that level, while it stays
     *  plugged in). On battery: the level chosen in Settings. */
    private fun applyBrightness() {
        window.attributes = window.attributes.apply { screenBrightness = if (plugged && chargeFull) 1f else ownBright }
    }
    private fun brightnessLevel(): Int {
        val w = ownBright
        val v = if (w >= 0) (w * 255).toInt() else
            android.provider.Settings.System.getInt(contentResolver, android.provider.Settings.System.SCREEN_BRIGHTNESS, 255)
        return ((v * BRIGHT_STEPS + 127) / 255).coerceIn(1, BRIGHT_STEPS)
    }
    private fun setBrightnessLevel(level: Int) {
        chargeFull = false
        val v = (level.coerceIn(1, BRIGHT_STEPS) * 255 / BRIGHT_STEPS).coerceAtLeast(8)
        if (android.provider.Settings.System.canWrite(this)) {
            val cr = contentResolver
            android.provider.Settings.System.putInt(cr, android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE, 0)
            android.provider.Settings.System.putInt(cr, android.provider.Settings.System.SCREEN_BRIGHTNESS, v)
            ownBright = -1f
        } else ownBright = v / 255f
        applyBrightness()
    }

    private fun streamOf(name: String) =
        if (name == "notification") android.media.AudioManager.STREAM_NOTIFICATION else android.media.AudioManager.STREAM_MUSIC
    private val tones = mutableMapOf<Int, android.media.ToneGenerator?>()
    /** Short click on the given stream, so its loudness follows the new volume. */
    private fun beep(stream: Int) {
        val t = tones.getOrPut(stream) { runCatching { android.media.ToneGenerator(stream, 80) }.getOrNull() } ?: return
        runCatching { t.startTone(android.media.ToneGenerator.TONE_PROP_BEEP, 60) }
    }

    private fun r1Vibrate(ms: Long) {
        val vib = getSystemService(android.os.Vibrator::class.java) ?: return
        if (vib.hasVibrator()) vib.vibrate(android.os.VibrationEffect.createOneShot(ms, android.os.VibrationEffect.DEFAULT_AMPLITUDE))
    }

    /** Notification banner, styled as the Figma "Notifica" card. */
    private fun buildBanner(): android.widget.LinearLayout {
        return android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(12, 12, 12, 12)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xFF000000.toInt()); cornerRadius = 10f
                setStroke(2, 0xFF00A1FF.toInt())
            }
            elevation = 8f
            visibility = View.GONE
            val lp = android.widget.FrameLayout.LayoutParams(-1, -2)
            lp.setMargins(30, 30, 30, 0)
            layoutParams = lp
            fun tv(t: String, face: android.graphics.Typeface, px: Float, color: Int, lines: Int) = android.widget.TextView(context).apply {
                tag = t; typeface = face; setTextColor(color); maxLines = lines; includeFontPadding = false
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, px)
                ellipsize = android.text.TextUtils.TruncateAt.END
                layoutParams = android.widget.LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = 10 }
            }
            addView(tv("app", pressStart, 16f, 0xFF00A1FF.toInt(), 1))
            addView(tv("title", pressStart, 16f, 0xFFFFFFFF.toInt(), 2).apply { setLineSpacing(8f, 1f) })
            addView(View(context).apply { tag = "line"; setBackgroundColor(0xFF00A1FF.toInt())
                layoutParams = android.widget.LinearLayout.LayoutParams(-1, 2).apply { bottomMargin = 10 } })
            addView(tv("text", vt323, 28f, 0xFFFFFFFF.toInt(), 2).apply { layoutParams = android.widget.LinearLayout.LayoutParams(-1, -2) })
            // swipe up: follows the finger and leaves upwards; tap: opens Notifiche. The touch never reaches the app below.
            var y0 = 0f; var dy = 0f
            setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> { y0 = e.rawY; dy = 0f; main.removeCallbacks(hideBanner); v.animate().cancel() }
                    android.view.MotionEvent.ACTION_MOVE -> { dy = e.rawY - y0; v.translationY = minOf(0f, dy) + maxOf(0f, dy) * 0.2f }
                    android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> when {
                        dy < -40f -> hideBanner.run()
                        kotlin.math.abs(dy) < 12f && e.actionMasked == android.view.MotionEvent.ACTION_UP -> {
                            hideBanner.run(); go("$ORIGIN/apps/notifiche/index.html") }
                        else -> { v.animate().translationY(0f).setDuration(180).start(); main.postDelayed(hideBanner, 4000) }
                    }
                }
                true
            }
        }
    }

    /** App colours, one list for everything: assets/ui/app-colors.json (package -> "#rrggbb"). */
    private val appColors: JSONObject by lazy {
        runCatching { JSONObject(assets.open("ui/app-colors.json").bufferedReader().readText()) }.getOrDefault(JSONObject())
    }
    private fun appColor(pkg: String, name: String): Int {
        appColors.optString(pkg).takeIf { it.startsWith("#") }?.let { c -> runCatching { return android.graphics.Color.parseColor(c) } }
        var h = 0L; for (c in pkg.ifEmpty { name }) h = (h * 31 + c.code) and 0xFFFFFFFFL
        return android.graphics.Color.HSVToColor(floatArrayOf((h % 360).toFloat(), 0.6f, 0.95f))
    }

    private fun pruneNotifs() = NotifBus.prune().forEach { emit("notification-removed", JSONObject().put("key", it)) }
    private val pruneTick = object : Runnable { override fun run() { pruneNotifs(); main.postDelayed(this, 5 * 60_000L) } }

    private fun onNotification(type: String, item: JSONObject) {
        emit(type, item)
        if (type != "notification") return
        // the home and the "notifiche" app show them themselves: only the sound there
        if (web.url?.contains("/apps/notifiche/") == true || web.url?.startsWith(HOME_URL) == true) { ding(); return }
        (banner.findViewWithTag<android.widget.TextView>("app")).text = item.optString("app")
        (banner.findViewWithTag<android.widget.TextView>("title")).text = item.optString("title")
        (banner.findViewWithTag<android.widget.TextView>("text")).text = item.optString("text")
        val c = appColor(item.optString("pkg"), item.optString("app"))
        (banner.background as? android.graphics.drawable.GradientDrawable)?.setStroke(2, c)
        banner.findViewWithTag<android.widget.TextView>("app").setTextColor(c)
        banner.findViewWithTag<View>("line").setBackgroundColor(c)
        main.removeCallbacks(hideBanner)
        banner.animate().cancel()
        banner.alpha = 1f; banner.visibility = View.VISIBLE
        banner.post {                                   // drop in from above the screen
            banner.translationY = -(banner.height + 40f)
            banner.animate().translationY(0f).setDuration(320).setInterpolator(android.view.animation.DecelerateInterpolator(2f)).start()
        }
        main.postDelayed(hideBanner, 6000)
        ding()
    }

    private fun ding() {
        runCatching {
            android.media.RingtoneManager.getRingtone(this,
                android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_NOTIFICATION))?.play()
        }
    }

    // ---- kiosk ----

    private var kioskReleased = false

    /** Locks the device to this app when it is the device owner (see AdminReceiver). */
    private fun enterKiosk() {
        if (kioskReleased || !AdminReceiver.isOwner(this)) return
        AdminReceiver.applyKioskPolicies(this)
        val am = getSystemService(android.app.ActivityManager::class.java)
        if (am.lockTaskModeState == android.app.ActivityManager.LOCK_TASK_MODE_NONE) {
            runCatching { startLockTask() }.onFailure { Log.w(TAG, "startLockTask failed", it) }
        }
    }

    /** Hidden developer exit: hold a finger in the top-left corner for 5 seconds. */
    private fun exitKiosk() {
        kioskReleased = true
        runCatching { stopLockTask() }
        AdminReceiver.releaseKioskPolicies(this)
        window.insetsController?.show(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
        android.widget.Toast.makeText(this, "Kiosk disattivato fino al prossimo riavvio", android.widget.Toast.LENGTH_LONG).show()
    }

    private val exitRunnable = Runnable { exitKiosk() }

    // ---- back: the live page follows the finger and slides out; underneath is a picture of the
    // previous page, taken when we left it, so nothing has to load during the gesture ----
    private val prevShots = ArrayDeque<android.graphics.Bitmap>()
    private var under: android.widget.ImageView? = null
    private var leftStartX = -1f
    private var leftStartY = 0f
    private var leftDragging = false
    private var backAnimating = false
    private var waitingReveal = false
    private var velocity: android.view.VelocityTracker? = null
    private val revealTimeout = Runnable { revealBack() }
    private val ease = android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f)

    private fun canGoBackInApp() = web.url?.startsWith(HOME_URL) != true

    /** Picture of the screen as it is now (null if it fails). */
    private fun snapshot(done: (android.graphics.Bitmap?) -> Unit) {
        if (web.width <= 0) { done(null); return }
        val bmp = android.graphics.Bitmap.createBitmap(web.width, web.height, android.graphics.Bitmap.Config.ARGB_8888)
        val loc = IntArray(2).also { web.getLocationInWindow(it) }
        val rect = android.graphics.Rect(loc[0], loc[1], loc[0] + web.width, loc[1] + web.height)
        runCatching {
            android.view.PixelCopy.request(window, rect, bmp, { r -> done(if (r == android.view.PixelCopy.SUCCESS) bmp else null) }, main)
        }.onFailure { done(null) }
    }
    private var dockShot: android.graphics.Bitmap? = null   // the page under the menu, taken before it opened

    /** Opens a page of ours, keeping a picture of the current one for the back animation. */
    private fun go(url: String) {
        fun keep(b: android.graphics.Bitmap?) { if (b != null) { prevShots.addLast(b); while (prevShots.size > 6) prevShots.removeFirst() } }
        if (web.url == null) { web.loadUrl(url); return }
        val fromMenu = dockShot
        if (fromMenu != null) { dockShot = null; keep(fromMenu); leave { web.loadUrl(url) }; return }
        snapshot { keep(it); leave { web.loadUrl(url) } }
    }

    /** A page that is still finishing something (the Camera encoding a photo) holds the leaving for a moment:
     *  the action waits (only the last one) until the page lets go, at most HOLD_MS. */
    private var holding = false
    private var leaving: (() -> Unit)? = null
    private val holdTimeout = Runnable { hold(false) }
    private fun leave(what: () -> Unit) { if (holding) leaving = what else what() }
    private fun hold(on: Boolean) {
        main.removeCallbacks(holdTimeout)
        if (on) { holding = true; main.postDelayed(holdTimeout, HOLD_MS); return }
        holding = false
        val l = leaving; leaving = null; l?.invoke()
    }
    private fun endHold() { main.removeCallbacks(holdTimeout); holding = false; leaving = null }
    fun ours(url: String?) = url != null && url.startsWith("$ORIGIN/")

    /** Puts the previous page's picture under the WebView. */
    private fun showUnder() {
        if (under != null) return
        val iv = android.widget.ImageView(this).apply {
            scaleType = android.widget.ImageView.ScaleType.FIT_XY
            prevShots.lastOrNull()?.let { setImageBitmap(it) }
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
        }
        root.addView(iv, 0, android.widget.FrameLayout.LayoutParams(-1, -1))
        under = iv
        web.setLayerType(View.LAYER_TYPE_HARDWARE, null)
    }

    /** dx = how far the page has moved right: the picture below moves in with a little parallax and lights up. */
    private fun setBackProgress(dx: Float) {
        val w = web.width.toFloat().coerceAtLeast(1f)
        val x = dx.coerceIn(0f, w)
        web.translationX = x
        under?.apply { val f = x / w; translationX = -w * 0.3f * (1 - f); alpha = 0.55f + 0.45f * f }
    }

    /** Finish the gesture (go = true: back; false: the page returns in place), at the finger's speed. */
    private fun endBack(go: Boolean, speed: Float) {
        val w = web.width.toFloat()
        val from = web.translationX
        val target = if (go) w else 0f
        val dist = Math.abs(target - from)
        val dur = (dist / Math.max(Math.abs(speed), 1800f) * 1000f).toLong().coerceIn(140, 300)
        backAnimating = true
        val anim = android.animation.ValueAnimator.ofFloat(from, target).setDuration(dur)
        anim.interpolator = ease
        anim.addUpdateListener { setBackProgress(it.animatedValue as Float) }
        anim.addListener(object : android.animation.AnimatorListenerAdapter() {
            override fun onAnimationEnd(a: android.animation.Animator) {
                if (!go) { finishBack(); return }
                // the picture of the previous page now fills the screen: load it behind it
                web.alpha = 0f; web.translationX = 0f
                waitingReveal = true
                leave {
                    if (web.canGoBack()) web.goBack() else web.loadUrl(HOME_URL)
                    prevShots.removeLastOrNull()
                    main.postDelayed(revealTimeout, 600)
                }
            }
        })
        anim.start()
    }

    private fun startBackKey() {
        if (backAnimating || !canGoBackInApp()) return
        showUnder(); setBackProgress(0f); endBack(true, 2400f)
    }

    /** The real previous page is drawn: show it, drop the picture. */
    private fun revealBack() {
        if (!waitingReveal) return
        waitingReveal = false
        main.removeCallbacks(revealTimeout)
        main.postDelayed({ web.alpha = 1f; finishBack() }, 60)   // one more frame so the page is painted
    }

    private fun finishBack() {
        web.translationX = 0f; web.alpha = 1f
        web.setLayerType(View.LAYER_TYPE_NONE, null)
        under?.let { root.removeView(it) }
        under = null; backAnimating = false
    }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        // a page that closes its own menu / full view on back: a swipe from the left edge is a plain back for it
        if (pageWantsBack && dock.visibility != View.VISIBLE && !backAnimating) {
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> { pageSwipeX = if (ev.x < LEFT_EDGE_PX) ev.x else -1f; pageSwipeY = ev.y; pageSwiping = false }
                android.view.MotionEvent.ACTION_MOVE -> if (pageSwipeX >= 0 && !pageSwiping) {
                    val dx = ev.x - pageSwipeX
                    if (dx > 60 && dx > Math.abs(ev.y - pageSwipeY)) {
                        pageSwiping = true
                        val cancel = android.view.MotionEvent.obtain(ev).apply { action = android.view.MotionEvent.ACTION_CANCEL }
                        super.dispatchTouchEvent(cancel); cancel.recycle()
                        r1Vibrate(10); emit("back", JSONObject())
                    }
                }
            }
            if (pageSwiping) { if (ev.actionMasked == android.view.MotionEvent.ACTION_UP || ev.actionMasked == android.view.MotionEvent.ACTION_CANCEL) { pageSwiping = false; pageSwipeX = -1f }; return true }
            if (pageSwipeX >= 0) return super.dispatchTouchEvent(ev)
        }
        // swipe from the left edge: the page follows the finger and slides out to the right
        if (dock.visibility != View.VISIBLE && !backAnimating) {
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    leftDragging = false
                    leftStartX = if (ev.x < LEFT_EDGE_PX && canGoBackInApp()) ev.x else -1f
                    leftStartY = ev.y
                    velocity?.recycle(); velocity = if (leftStartX >= 0) android.view.VelocityTracker.obtain() else null
                }
            }
            velocity?.addMovement(ev)
            if (ev.actionMasked == android.view.MotionEvent.ACTION_MOVE && leftStartX >= 0) {
                val dx = ev.x - leftStartX
                if (!leftDragging && dx > 16 && dx > Math.abs(ev.y - leftStartY)) {
                    leftDragging = true
                    val cancel = android.view.MotionEvent.obtain(ev).apply { action = android.view.MotionEvent.ACTION_CANCEL }
                    super.dispatchTouchEvent(cancel); cancel.recycle()
                    showUnder()
                }
                if (leftDragging) setBackProgress(dx - 16)
            }
            if (leftDragging) {
                when (ev.actionMasked) {
                    android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                        val vt = velocity; vt?.computeCurrentVelocity(1000)
                        val vx = vt?.xVelocity ?: 0f
                        velocity?.recycle(); velocity = null
                        leftDragging = false; leftStartX = -1f
                        val go = ev.actionMasked == android.view.MotionEvent.ACTION_UP &&
                            (vx > 600f || (web.translationX > web.width * 0.3f && vx > -300f))
                        endBack(go, vx)
                    }
                }
                return true
            }
        }
        if (dock.visibility != View.VISIBLE) {
            val h = window.decorView.height
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    edgeSwiping = false
                    edgeStartY = if (ev.y > h - EDGE_PX) ev.y else -1f
                }
                android.view.MotionEvent.ACTION_MOVE ->
                    if (edgeStartY >= 0 && !edgeSwiping && edgeStartY - ev.y > 50) {
                        edgeSwiping = true
                        // the app must not see this gesture (e.g. Camera's swipe = change film)
                        val cancel = android.view.MotionEvent.obtain(ev).apply { action = android.view.MotionEvent.ACTION_CANCEL }
                        super.dispatchTouchEvent(cancel); cancel.recycle()
                        showDock()
                    }
            }
            if (edgeSwiping) {
                if (ev.actionMasked == android.view.MotionEvent.ACTION_UP || ev.actionMasked == android.view.MotionEvent.ACTION_CANCEL) {
                    edgeSwiping = false; edgeStartY = -1f
                }
                return true
            }
        }
        val corner = 60 * resources.displayMetrics.density
        when (ev.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN ->
                if (ev.x < corner && ev.y < corner) main.postDelayed(exitRunnable, 5000)
            android.view.MotionEvent.ACTION_MOVE ->
                if (ev.x >= corner || ev.y >= corner) main.removeCallbacks(exitRunnable)
            android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL ->
                main.removeCallbacks(exitRunnable)
        }
        return super.dispatchTouchEvent(ev)
    }

    /** kiosk.sh on writes the boot it ran in (Settings.Global.BOOT_COUNT) to files/kiosk-boot. */
    private fun kioskBlockOn(): Boolean = runCatching {
        File(getExternalFilesDir(null), "kiosk-boot").readText().trim().toInt() ==
            android.provider.Settings.Global.getInt(contentResolver, android.provider.Settings.Global.BOOT_COUNT)
    }.getOrDefault(false)
    private fun goImmersive() {
        // if Android shows its bars for a moment (swipe from an edge), they are invisible: no grey scrim, black bars
        window.statusBarColor = 0; window.navigationBarColor = 0
        window.isStatusBarContrastEnforced = false; window.isNavigationBarContrastEnforced = false
        // While kiosk.sh's block is on (since this boot) the status bar is left "shown" but transparent and empty,
        // drawn over our own black page: if it were hidden, every swipe from the bottom edge (our menu) would make
        // Android slide it in for a few seconds with a grey band. That block is lost when the R1 restarts: then the
        // bar is hidden here, or its clock and icons would show (only the grey band on a swipe from the bottom).
        // The (invisible, gestural) nav bar is always hidden.
        window.setDecorFitsSystemWindows(false)
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        window.insetsController?.let {
            if (kioskBlockOn()) { it.show(WindowInsets.Type.statusBars()); it.hide(WindowInsets.Type.navigationBars()) }
            else it.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
            it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            it.setSystemBarsAppearance(0, WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS)
        }
    }

    private fun requestRuntimePermissions() {
        val wanted = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO, Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.READ_MEDIA_IMAGES)
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (wanted.isNotEmpty()) requestPermissions(wanted.toTypedArray(), 1)
    }

    /** Copies the sample apps from assets/apps on first run (never overwrites). */
    private fun installBundledApps() {
        val bundled = assets.list("apps") ?: return
        for (name in bundled) {
            val dest = File(appsDir, name)
            if (dest.exists()) continue
            copyAssetDir("apps/$name", dest)
        }
    }

    private fun copyAssetDir(path: String, dest: File) {
        val children = assets.list(path) ?: emptyArray()
        if (children.isEmpty()) {
            dest.parentFile?.mkdirs()
            assets.open(path).use { input -> dest.outputStream().use { input.copyTo(it) } }
        } else {
            dest.mkdirs()
            for (c in children) copyAssetDir("$path/$c", File(dest, c))
        }
    }

    // ---- input ----

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        when (event.keyCode) {
            // The R1 scroll wheel is a hall sensor that sends DPAD up/down.
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    val dir = if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP) "up" else "down"
                    if (dock.visibility == View.VISIBLE) moveDock(dir) else emit("wheel", JSONObject().put("dir", dir))
                }
                return true
            }
            KeyEvent.KEYCODE_BACK -> {
                if (event.action == KeyEvent.ACTION_UP) {
                    if (dock.visibility == View.VISIBLE) hideDock()
                    else if (!canGoBackInApp() || pageWantsBack) emit("back", JSONObject())
                    else startBackKey()
                }
                return true
            }
            // Fallback when the accessibility service is off (some builds deliver these).
            KeyEvent.KEYCODE_F12, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_CENTER -> {
                onSideButton(event)
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun onSideButton(event: KeyEvent) = sideButton.handle(event)
    /** Photos are written one after the other, away from the page and the UI thread. */
    private val saver = java.util.concurrent.Executors.newSingleThreadExecutor()

    private fun onButton(type: String) {
        if (type == "longpress") { if (dock.visibility != View.VISIBLE) showPowerMenu(); return }
        if (type == "press" && dock.visibility == View.VISIBLE) {
            val go = dockActions.getOrNull(dockSel); hideDock(); go?.invoke(); return
        }
        // single press: anywhere but the Camera it opens the Camera; in the Camera it shoots
        if (type == "press" && !pageWantsButton && BUTTON_APPS.none { web.url?.contains("/apps/$it/") == true }) { r1Vibrate(20); go(CAMERA_URL); return }
        emit("button", JSONObject().put("type", type))
    }

    /** Double press: screen off (needs the accessibility service "R1 Launcher: tasto laterale"). */
    private fun sleepNow() {
        hideDock()
        if (KeyBus.service?.sleepNow() != true) r1Vibrate(80)
    }

    // ---- motion sensors ----

    private fun stopMotion() { sensorManager?.let { sm -> listOf(Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_GYROSCOPE).forEach { t -> sm.unregisterListener(this, sm.getDefaultSensor(t) ?: return@forEach) } } }
    private fun startMotion() {
        val sm = sensorManager ?: return
        sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
    }

    // ---- compass heading (rotation vector with a magnetometer; the R1 has none, see headingInfo) ----
    private fun headingSensor(): Sensor? = sensorManager?.let { sm ->
        sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) ?: @Suppress("DEPRECATION") sm.getDefaultSensor(Sensor.TYPE_ORIENTATION) }
    private fun startHeading() { headingSensor()?.let { sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) } }
    private fun stopHeading() {
        if (!headingOn) return
        headingOn = false; headingSensor()?.let { sensorManager?.unregisterListener(this, it) }
    }
    private var lastHeadingEmit = 0L
    private val rot = FloatArray(9); private val ori = FloatArray(3)

    private val lastMotionEmit = LongArray(2)        // one clock per sensor, or one would starve the other
    override fun onSensorChanged(e: SensorEvent) {
        val now = System.currentTimeMillis()
        @Suppress("DEPRECATION")
        if (e.sensor.type == Sensor.TYPE_ROTATION_VECTOR || e.sensor.type == Sensor.TYPE_ORIENTATION) {
            if (now - lastHeadingEmit < 66) return
            lastHeadingEmit = now
            val deg = if (e.sensor.type == Sensor.TYPE_ORIENTATION) e.values[0] else {
                SensorManager.getRotationMatrixFromVector(rot, e.values); SensorManager.getOrientation(rot, ori)
                ((Math.toDegrees(ori[0].toDouble()) + 360) % 360).toFloat()
            }
            emit("heading", JSONObject().put("deg", deg.toDouble()).put("accuracy", e.accuracy))
            return
        }
        val which = if (e.sensor.type == Sensor.TYPE_ACCELEROMETER) 0 else 1
        if (now - lastMotionEmit[which] < 33) return // ~30 Hz to JS
        lastMotionEmit[which] = now
        val kind = if (e.sensor.type == Sensor.TYPE_ACCELEROMETER) "accel" else "gyro"
        emit("motion", JSONObject().put("kind", kind).put("x", e.values[0]).put("y", e.values[1]).put("z", e.values[2]))
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    // ---- native -> JS ----

    private fun emit(type: String, detail: JSONObject) {
        val js = "window.__r1emit && window.__r1emit(${JSONObject.quote(type)}, $detail)"
        main.post { web.evaluateJavascript(js, null) }
    }

    // ---- JS -> native (window.R1Native, wrapped by /assets/r1.js as window.r1) ----

    inner class Bridge {
        @JavascriptInterface fun listApps(): String {
            val arr = JSONArray()
            appList().forEach { a ->
                val manifest = a.m
                arr.put(JSONObject()
                    .put("id", a.id)
                    .put("name", manifest.optString("name", a.id))
                    .put("icon", manifest.optString("icon", ""))
                    .put("pixel", manifest.optString("pixel", ""))
                    .put("description", manifest.optString("description", ""))
                    .put("kind", manifest.optString("kind", "app")))
            }
            return arr.toString()
        }

        @JavascriptInterface fun openApp(id: String) {
            val safe = id.replace(Regex("[^A-Za-z0-9._-]"), "")
            main.post { go("$ORIGIN/apps/$safe/index.html") }
        }

        @JavascriptInterface fun openDev() { main.post { go(DEV_URL) } }
        @JavascriptInterface fun home() { main.post { go(HOME_URL) } }

        @JavascriptInterface fun vibrate(ms: Int) {
            val v = getSystemService(Vibrator::class.java) ?: return
            if (v.hasVibrator()) v.vibrate(VibrationEffect.createOneShot(ms.toLong().coerceIn(1, 2000), VibrationEffect.DEFAULT_AMPLITUDE))
        }

        @JavascriptInterface fun speak(text: String, lang: String?) {
            main.post { voice {
                val t = tts ?: return@voice
                if (!lang.isNullOrBlank()) t.language = Locale.forLanguageTag(lang)
                t.speak(text, TextToSpeech.QUEUE_FLUSH, null, "r1")
            } }
        }

        /** Camera: "turn" { deg } and "shake" events (see Motion); off again by itself on the next page. */
        @JavascriptInterface fun gestures(on: Boolean) { main.post { motion.setGestures(on) } }
        /** Livella: "gravity" { x, y, z } events. */
        @JavascriptInterface fun gravity(on: Boolean) { main.post { motion.setGravity(on) } }

        @JavascriptInterface fun motion(on: Boolean) {
            main.post {
                motionOn = on
                if (on) startMotion() else stopMotion()
            }
        }

        // ---- position (see Locator): on only while the page is open, never in the background ----
        @JavascriptInterface fun locStart() { main.post { Locator.start(this@MainActivity) } }
        @JavascriptInterface fun locStop() { main.post { Locator.stop() } }
        @JavascriptInterface fun location(): String = Locator.json(Locator.recent(this@MainActivity, Long.MAX_VALUE))
            .put("allowed", Locator.allowed(this@MainActivity)).put("enabled", Locator.enabled(this@MainActivity)).toString()
        /** One-shot, low power (for the weather): emits "location-fix" { id, lat, lon... } or { id } if none. */
        @JavascriptInterface fun locFix(id: String, maxAgeMin: Int) {
            main.post { Locator.fix(this@MainActivity, maxAgeMin * 60_000L, 20_000L) { l -> emit("location-fix", Locator.json(l).put("id", id)) } }
        }
        @JavascriptInterface fun geoPhotos(): Boolean = getSharedPreferences("settings", MODE_PRIVATE).getBoolean("geo_photos", true)
        @JavascriptInterface fun setGeoPhotos(on: Boolean) { getSharedPreferences("settings", MODE_PRIVATE).edit().putBoolean("geo_photos", on).apply() }
        /** Compass heading events ("heading" { deg }). */
        @JavascriptInterface fun heading(on: Boolean) { main.post { if (on) { headingOn = true; startHeading() } else stopHeading() } }
        @JavascriptInterface fun headingInfo(): String = JSONObject()
            .put("magnetometer", sensorManager?.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD) != null)
            .put("sensor", headingSensor()?.name ?: "").toString()

        @JavascriptInterface fun openSettings() {
            main.post { startActivity(Intent(Settings.ACTION_SETTINGS)) }
        }

        @JavascriptInterface fun notifications(): String = NotifBus.listJson()
        @JavascriptInterface fun notificationAccess(): Boolean = NotifBus.service != null
        @JavascriptInterface fun dismissNotification(key: String) = NotifBus.dismiss(key)
        @JavascriptInterface fun dismissAllNotifications() = NotifBus.dismissAll()

        /**
         * Saves a JPEG (base64, without the "data:" prefix) in the app (served at /photos/<folder>/<name>)
         * and in the gallery: Pictures/<folder>. Returns the relative path, or "" on error.
         */
        @JavascriptInterface fun savePhoto(folder: String, name: String, base64: String): String =
            savePhotoMeta(folder, name, base64, "")

        /** Like savePhotoMeta, but returns at once: the decoding, EXIF and gallery copy run in the
         *  background and the page gets a "photo-saved" event { id, path } ("" path = failed). */
        @JavascriptInterface fun savePhotoAsync(folder: String, name: String, base64: String, description: String, id: String) {
            saver.execute {
                val path = savePhotoMeta(folder, name, base64, description)
                emit("photo-saved", JSONObject().put("id", id).put("path", path))
                if (path.isNotEmpty()) runCatching { Thumbs.of(applicationContext, File(photosDir, path)) }   // ready for the Rullino
            }
        }

        /** Like savePhoto, and writes EXIF metadata (date, camera, film name, and the GPS position when
         *  "Posizione nelle foto" is on and a fix less than 2 minutes old exists: never an old one). */
        @JavascriptInterface fun savePhotoMeta(folder: String, name: String, base64: String, description: String): String {
            val bytes = runCatching { android.util.Base64.decode(base64, android.util.Base64.DEFAULT) }.getOrNull() ?: return ""
            return writePhoto(folder, name, bytes, description)
        }
        // the native Camera engine: { state: live | error, ... } comes back as the "cam" event
        @JavascriptInterface fun camEngine(): String = if (camNative()) "native" else "web"
        @JavascriptInterface fun setCamEngine(v: String) { getSharedPreferences("settings", MODE_PRIVATE).edit().putString("cam_engine", if (v == "web") "web" else "native").apply() }
        @JavascriptInterface fun camShader(fs: String) = cam.shader(fs)
        @JavascriptInterface fun camLook(json: String) = cam.look(json)
        @JavascriptInterface fun camOpen(facing: Int) { cam.open(facing) }
        @JavascriptInterface fun camClose() { cam.close() }
        @JavascriptInterface fun camHide() { main.post { cam.hide() } }
        @JavascriptInterface fun camShoot(vals: String, opts: String, id: String) = cam.shoot(vals, opts, id)

        /** Pictures/<folder>/<name> with EXIF (date, camera, film name; GPS as savePhotoMeta says). "" on error. */
        fun writePhoto(folder: String, name: String, bytes: ByteArray, description: String): String {
            val safeFolder = folder.replace(Regex("[^A-Za-z0-9_-]"), "")
            val safeName = name.replace(Regex("[^A-Za-z0-9_.-]"), "")
            if (safeFolder.isEmpty() || !safeName.endsWith(".jpg")) return ""
            return try {
                val file = File(photosDir, safeFolder).apply { mkdirs() }.resolve(safeName)
                file.writeBytes(bytes)
                runCatching {
                    val now = java.text.SimpleDateFormat("yyyy:MM:dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())
                    val tz = java.text.SimpleDateFormat("XXX", java.util.Locale.US).format(java.util.Date())
                    androidx.exifinterface.media.ExifInterface(file.path).apply {
                        setAttribute(androidx.exifinterface.media.ExifInterface.TAG_DATETIME_ORIGINAL, now)
                        setAttribute(androidx.exifinterface.media.ExifInterface.TAG_DATETIME_DIGITIZED, now)
                        setAttribute(androidx.exifinterface.media.ExifInterface.TAG_DATETIME, now)
                        setAttribute(androidx.exifinterface.media.ExifInterface.TAG_OFFSET_TIME_ORIGINAL, tz)
                        setAttribute(androidx.exifinterface.media.ExifInterface.TAG_MAKE, "Rabbit")
                        setAttribute(androidx.exifinterface.media.ExifInterface.TAG_MODEL, "R1")
                        setAttribute(androidx.exifinterface.media.ExifInterface.TAG_SOFTWARE, "R1 Camera")
                        if (geoPhotos()) Locator.recent(this@MainActivity, 120_000L)?.let { setGpsInfo(it) }
                        if (description.isNotBlank()) {
                            setAttribute(androidx.exifinterface.media.ExifInterface.TAG_IMAGE_DESCRIPTION, description.take(200))
                            setAttribute(androidx.exifinterface.media.ExifInterface.TAG_USER_COMMENT, description.take(200))
                        }
                        saveAttributes()
                    }
                }
                // the file is already in Pictures/<folder>: let the gallery read its final EXIF
                android.media.MediaScannerConnection.scanFile(this@MainActivity, arrayOf(file.path), arrayOf("image/jpeg"), null)
                "$safeFolder/$safeName"
            } catch (e: Exception) { "" }
        }
        /** Battery: { level 0-100, charging } */
        @JavascriptInterface fun battery(): String {
            val i = registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = i?.let { it.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1) * 100 /
                it.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1) } ?: -1
            val st = i?.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1)
            val charging = st == android.os.BatteryManager.BATTERY_STATUS_CHARGING || st == android.os.BatteryManager.BATTERY_STATUS_FULL
            return JSONObject().put("level", level).put("charging", charging).toString()
        }

        /** Opens the Android share sheet for a photo (Gmail, Quick Share, ChatGPT...). */
        /** Apps that accept a photo, for the launcher's own Share menu: [{pkg, cls, label, icon (data URL)}]. */
        @JavascriptInterface fun shareTargets(): String {
            val pm = packageManager
            val send = Intent(Intent.ACTION_SEND).setType("image/jpeg")
            val arr = org.json.JSONArray()
            pm.queryIntentActivities(send, 0).filter { it.activityInfo.packageName != packageName }
                .map { it to it.loadLabel(pm).toString() }.sortedBy { it.second.lowercase() }
                .forEach { (ri, label) ->
                    val icon = runCatching {
                        val d = ri.loadIcon(pm)
                        val b = android.graphics.Bitmap.createBitmap(32, 32, android.graphics.Bitmap.Config.ARGB_8888)
                        d.setBounds(0, 0, 32, 32); d.draw(android.graphics.Canvas(b))
                        val out = java.io.ByteArrayOutputStream(); b.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
                        "data:image/png;base64," + android.util.Base64.encodeToString(out.toByteArray(), android.util.Base64.NO_WRAP)
                    }.getOrDefault("")
                    arr.put(JSONObject().put("pkg", ri.activityInfo.packageName).put("cls", ri.activityInfo.name)
                        .put("label", label).put("icon", icon))
                }
            return arr.toString()
        }
        /** Sends the photo straight to one app (from shareTargets), without Android's share sheet. */
        @JavascriptInterface fun sharePhotoTo(folder: String, name: String, pkg: String, cls: String) {
            val f = File(File(photosDir, folder.replace(Regex("[^A-Za-z0-9_-]"), "")), name.replace(Regex("[^A-Za-z0-9_.-]"), ""))
            if (!f.isFile) return
            val uri = androidx.core.content.FileProvider.getUriForFile(this@MainActivity, "dev.andrea.r1launcher.files", f)
            val send = Intent(Intent.ACTION_SEND).setType("image/jpeg").putExtra(Intent.EXTRA_STREAM, uri)
                .apply { clipData = android.content.ClipData.newRawUri("", uri) }   // so the share sheet may show the preview
                .setClassName(pkg, cls).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            main.post { runCatching { startActivity(send) } }
        }
        @JavascriptInterface fun captureButton(on: Boolean) { pageWantsButton = on }
        /** The Camera while it encodes a photo: leaving the page waits for it (at most HOLD_MS). */
        @JavascriptInterface fun holdPage(on: Boolean) { main.post { hold(on) } }
        @JavascriptInterface fun captureBack(on: Boolean) { pageWantsBack = on }
        @JavascriptInterface fun sharePhoto(folder: String, name: String) {
            val f = File(File(photosDir, folder.replace(Regex("[^A-Za-z0-9_-]"), "")), name.replace(Regex("[^A-Za-z0-9_.-]"), ""))
            if (!f.isFile) return
            val uri = androidx.core.content.FileProvider.getUriForFile(this@MainActivity, "dev.andrea.r1launcher.files", f)
            val send = Intent(Intent.ACTION_SEND).setType("image/jpeg").putExtra(Intent.EXTRA_STREAM, uri)
                .apply { clipData = android.content.ClipData.newRawUri("", uri) }   // so the share sheet may show the preview
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            main.post { startActivity(Intent.createChooser(send, "Condividi foto")) }
        }

        /** Switches on the Wi-Fi photo page (it stays on until stopPhotoServer or 10 min unused);
         *  returns { url, secureUrl, qr (PNG data URL) } or { error }. The link never changes. */
        @JavascriptInterface fun startPhotoServer(folder: String): String {
            val o = PhotoShare.start(this@MainActivity, File(photosDir, folder.replace(Regex("[^A-Za-z0-9_-]"), "")))
            val url = o.optString("url").ifEmpty { return o.toString() }
            val m = com.google.zxing.qrcode.QRCodeWriter().encode(url, com.google.zxing.BarcodeFormat.QR_CODE, 300, 300)
            val bmp = android.graphics.Bitmap.createBitmap(m.width, m.height, android.graphics.Bitmap.Config.RGB_565)
            val px = IntArray(m.width * m.height) { if (m[it % m.width, it / m.width]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }
            bmp.setPixels(px, 0, m.width, 0, 0, m.width, m.height)
            val png = java.io.ByteArrayOutputStream().also { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            return o.put("qr", "data:image/png;base64," + android.util.Base64.encodeToString(png.toByteArray(), android.util.Base64.NO_WRAP)).toString()
        }
        @JavascriptInterface fun stopPhotoServer() = PhotoShare.stop(this@MainActivity)
        @JavascriptInterface fun photoServerState(): String = PhotoShare.info(this@MainActivity).toString()

        /** Deletes a photo from the app and from the gallery. */
        @JavascriptInterface fun deletePhoto(folder: String, name: String): Boolean {
            val safeFolder = folder.replace(Regex("[^A-Za-z0-9_-]"), "")
            val safeName = name.replace(Regex("[^A-Za-z0-9_.-]"), "")
            if (safeFolder.isEmpty() || !safeName.endsWith(".jpg")) return false
            val f = File(File(photosDir, safeFolder), safeName)
            Thumbs.drop(this@MainActivity, safeFolder, safeName)
            val ok = f.delete()        // in Pictures: this removes it from the gallery too
            if (!ok && f.exists()) runCatching {
                contentResolver.delete(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    "${android.provider.MediaStore.Images.Media.DISPLAY_NAME}=? AND ${android.provider.MediaStore.Images.Media.RELATIVE_PATH}=?",
                    arrayOf(safeName, "Pictures/$safeFolder/"))
            }
            return ok
        }
        // ── Memoria (Settings): free space, what takes it, and freeing some
        private fun sizeOf(f: File): Long = if (f.isDirectory) (f.listFiles()?.sumOf { sizeOf(it) } ?: 0L) else f.length()
        private fun cacheDirs(): List<File> = listOf(cacheDir, codeCacheDir) + listOf("Cache", "Code Cache", "GPUCache", "Service Worker/CacheStorage", "Service Worker/ScriptCache")
            .map { File(dataDir, "app_webview/Default/$it") }
        private fun allPhotos(): List<File> = PHOTO_FOLDERS.map { File(photosDir, it) }.filter { it.isDirectory }
            ?.flatMap { d -> d.listFiles { f -> f.name.endsWith(".jpg") }?.toList() ?: emptyList() } ?: emptyList()
        /** {total, free} in bytes: cheap, for the Settings row. */
        @JavascriptInterface fun freeSpace(): String { val st = android.os.StatFs(filesDir.absolutePath)
            return JSONObject().put("total", st.totalBytes).put("free", st.availableBytes).toString() }
        /** {total, free, photos: {count, bytes, gallery}, cache, launcher} in bytes. */
        @JavascriptInterface fun storageInfo(): String {
            val st = android.os.StatFs(filesDir.absolutePath)
            val photos = allPhotos()
            // the gallery copy of each photo (Pictures/<folder>), which Android's Photos app shows
            val gallery = 0L      // photos are kept once (Pictures), no second copy any more
            val cache = cacheDirs().sumOf { sizeOf(it) }
            return JSONObject().put("total", st.totalBytes).put("free", st.availableBytes)
                .put("photos", JSONObject().put("count", photos.size).put("bytes", photos.sumOf { it.length() }).put("gallery", gallery))
                .put("cache", cache)
                .put("launcher", sizeOf(dataDir) - cache)
                .toString()
        }
        /** Empties the launcher's caches (WebView, thumbnails, temp files): saved settings and photos stay. Emits "storage" {freed}. */
        @JavascriptInterface fun clearCache() {
            val before = cacheDirs().sumOf { sizeOf(it) }
            main.post {
                web.clearCache(true)
                Thread {
                    listOf(cacheDir, codeCacheDir).forEach { d -> d.listFiles()?.forEach { it.deleteRecursively() } }
                    Thread.sleep(400)
                    val freed = (before - cacheDirs().sumOf { sizeOf(it) }).coerceAtLeast(0)
                    emit("storage", JSONObject().put("freed", freed))
                }.start()
            }
        }
        /** Photos (all folders) taken more than `days` days ago: {count, bytes}. */
        @JavascriptInterface fun oldPhotos(days: Int): String {
            val cut = System.currentTimeMillis() - days * 86_400_000L
            val old = allPhotos().filter { it.lastModified() < cut }
            return JSONObject().put("count", old.size).put("bytes", old.sumOf { it.length() }).toString()
        }
        /** Deletes them (app and gallery copy). Only after the confirm menu in Settings. Returns {count, bytes}. */
        @JavascriptInterface fun deleteOldPhotos(days: Int): String {
            if (days < 7) return JSONObject().put("count", 0).put("bytes", 0).toString()
            val cut = System.currentTimeMillis() - days * 86_400_000L
            var n = 0; var b = 0L
            allPhotos().filter { it.lastModified() < cut }.forEach { f ->
                val len = f.length()
                if (deletePhoto(f.parentFile!!.name, f.name)) { n++; b += len }
            }
            Thread { cacheDir.resolve("thumbs").deleteRecursively() }.start()
            return JSONObject().put("count", n).put("bytes", b).toString()
        }

        // ── Aggiorna via Wi-Fi (see WifiDebug)
        @JavascriptInterface fun wifiUpdateStatus(): String { WifiDebug.check(this@MainActivity); return WifiDebug.status(this@MainActivity).toString() }
        @JavascriptInterface fun wifiUpdateSetHome(): Boolean = WifiDebug.setHome(this@MainActivity)
        @JavascriptInterface fun wifiUpdateStart(): String = WifiDebug.start(this@MainActivity) ?: ""
        @JavascriptInterface fun wifiUpdateStop() = WifiDebug.stop(this@MainActivity, "Spegni ora")

        /** Photos of a folder, newest first. */
        @JavascriptInterface fun listPhotos(folder: String): String {
            val dir = File(photosDir, folder.replace(Regex("[^A-Za-z0-9_-]"), ""))
            val names = dir.listFiles { f -> f.name.endsWith(".jpg") }?.map { it.lastModified() to it.name }?.sortedByDescending { it.first }?.map { it.second } ?: emptyList()
            return org.json.JSONArray(names).toString()
        }

        @JavascriptInterface fun openWifiSettings() {
            main.post { startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) }
        }
        @JavascriptInterface fun online(): Boolean {
            val cm = getSystemService(android.net.ConnectivityManager::class.java)
            return cm.getNetworkCapabilities(cm.activeNetwork)
                ?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        }
        @JavascriptInterface fun gmailStatus(): String = GmailWatcher.status(this@MainActivity).toString()
        @JavascriptInterface fun gmailSetup(email: String, appPassword: String) {
            Thread { GmailWatcher.save(this@MainActivity, email, appPassword) }.start()
        }
        @JavascriptInterface fun gmailForget() {
            Thread { GmailWatcher.forget(this@MainActivity) }.start()
        }

        // Gemini: the key stays native; the page sends the request body and gets an event "gemini" back
        @JavascriptInterface fun geminiStatus(): String = Gemini.status(this@MainActivity).toString()
        @JavascriptInterface fun geminiSetup(key: String, model: String) { Gemini.save(this@MainActivity, key, model) }
        @JavascriptInterface fun geminiForget() { Gemini.forget(this@MainActivity) }
        @JavascriptInterface fun geminiAsk(id: Int, body: String) {
            Thread { emit("gemini", Gemini.ask(this@MainActivity, body).put("id", id)) }.start()
        }
        @JavascriptInterface fun stopSpeaking() { main.post { ttsQueue = null; tts?.stop() } }
        @JavascriptInterface fun speaking(): Boolean = tts?.isSpeaking == true

        /** Volume of "music" (media) or "notification" (notifications + ringtone): { level, max }. */
        @JavascriptInterface fun volume(stream: String): String {
            if (stream == "brightness") return if (plugged && chargeFull)
                JSONObject().put("level", BRIGHT_STEPS).put("max", BRIGHT_STEPS).put("charging", true).toString()
                else JSONObject().put("level", brightnessLevel()).put("max", BRIGHT_STEPS).toString()
            val am = getSystemService(android.media.AudioManager::class.java)
            val s = streamOf(stream)
            return JSONObject().put("level", am.getStreamVolume(s)).put("max", am.getStreamMaxVolume(s)).toString()
        }
        /** Sets the volume (clamped), plays a short beep on that stream, returns the new { level, max }. */
        @JavascriptInterface fun setVolume(stream: String, level: Int, beep: Boolean): String {
            if (stream == "brightness") { chargeFull = false; main.post { setBrightnessLevel(level) }; return JSONObject().put("level", level.coerceIn(1, BRIGHT_STEPS)).put("max", BRIGHT_STEPS).toString() }
            val am = getSystemService(android.media.AudioManager::class.java)
            val s = streamOf(stream)
            val v = level.coerceIn(0, am.getStreamMaxVolume(s))
            // setting ring/notification to 0 can need Do Not Disturb access: ignore that case
            runCatching { am.setStreamVolume(s, v, 0) }
            if (s == android.media.AudioManager.STREAM_NOTIFICATION) runCatching {
                val ring = android.media.AudioManager.STREAM_RING
                am.setStreamVolume(ring, v * am.getStreamMaxVolume(ring) / am.getStreamMaxVolume(s).coerceAtLeast(1), 0)
            }
            if (beep && am.getStreamVolume(s) > 0) main.post { beep(s) }
            return volume(stream)
        }

        /** Colour of an app as "#rrggbb" (same as the native banner). */
        @JavascriptInterface fun appColor(pkg: String, name: String): String =
            String.format("#%06x", this@MainActivity.appColor(pkg, name) and 0xFFFFFF)

        @JavascriptInterface fun buttonServiceActive(): Boolean = KeyBus.serviceActive

        @JavascriptInterface fun openAccessibilitySettings() {
            main.post { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        }

        @JavascriptInterface fun info(): String = JSONObject()
            .put("version", BuildConfigCompat.versionName(this@MainActivity))
            .put("appsDir", appsDir.absolutePath)
            .put("buttonService", KeyBus.serviceActive)
            .put("android", android.os.Build.VERSION.RELEASE)
            .put("rom", android.os.Build.DISPLAY)
            .put("ip", PhotoShare.wifiIp() ?: "")
            .put("wifiDebug", Settings.Global.getInt(contentResolver, "adb_wifi_enabled", 0) == 1)
            .put("ssid", runCatching { (applicationContext.getSystemService(WIFI_SERVICE) as android.net.wifi.WifiManager).connectionInfo.ssid.trim('"') }.getOrDefault(""))
            .toString()
    }
}

object BuildConfigCompat {
    fun versionName(a: Activity): String =
        runCatching { a.packageManager.getPackageInfo(a.packageName, 0).versionName ?: "" }.getOrDefault("")
}
