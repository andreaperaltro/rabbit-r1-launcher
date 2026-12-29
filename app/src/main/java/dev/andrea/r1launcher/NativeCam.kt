package dev.andrea.r1launcher

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.opengl.GLES11Ext
import android.opengl.GLES20 as G
import android.opengl.GLSurfaceView
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.view.Surface
import android.view.View
import android.webkit.WebView
import android.widget.FrameLayout
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * The Camera's picture without the browser (Settings → Camera → Motore: nativo).
 *
 * Camera2 → SurfaceTexture → OpenGL, drawn on a GLSurfaceView under the Camera page, whose background turns
 * transparent. The page keeps every control and the text on screen: it sends its own fragment shader once and the
 * look's values at every change, so the 21 looks are the same code as in the browser. Photos are drawn here at
 * 1440×1920 with the same shader and saved without passing through JavaScript.
 *
 * The camera opens as soon as the Camera page starts loading, closes with the screen off and reopens with the
 * screen on by itself (no wait for the page). Every timing goes to the log, tag R1Cam.
 */
class NativeCam(
    private val act: Activity,
    private val root: FrameLayout,
    private val web: WebView,
    private val emit: (String, JSONObject) -> Unit,
    private val hold: (Boolean) -> Unit,
    private val save: (folder: String, name: String, jpeg: ByteArray, description: String) -> String,
) {
    private val main = Handler(Looper.getMainLooper())
    private val camThread = HandlerThread("native-cam").apply { start() }
    private val camH = Handler(camThread.looper)
    private val saver = Executors.newSingleThreadExecutor()
    private val cm = act.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private fun now() = SystemClock.elapsedRealtime()

    // ── main thread state
    @Volatile private var glv: GLSurfaceView? = null
    @Volatile private var r: Renderer? = null
    private var active = false            // the Camera page is open with this engine
    private var want = false              // the page wants the camera (not after idle / close)
    private var facing = 0                // 0 back, 1 front (one motorized camera)
    private var screenOn = true
    private var holds = 0

    val isActive get() = active

    /** The Camera page starts loading: view under the page, camera opening right away (back, as the page starts). */
    fun prepare() {
        if (active) return
        active = true; want = true; facing = 0
        val rr = Renderer(); r = rr
        val v = GLSurfaceView(act).apply {
            setEGLContextClientVersion(2); preserveEGLContextOnPause = true
            setRenderer(rr); renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
        }
        glv = v
        root.addView(v, 0, FrameLayout.LayoutParams(-1, -1))
        web.setBackgroundColor(0)
        openCam()
        Log.i(TAG, "prepared")
    }

    /** Leaving the Camera (or the browser engine chosen): camera closed, view and GPU memory released. */
    fun hide() {
        if (!active) return
        active = false; want = false
        closeCam()
        glv?.let { root.removeView(it) }      // detached: its GL thread ends and frees the context
        glv = null; r = null
        web.setBackgroundColor(0xFF000000.toInt())
        Log.i(TAG, "hidden")
    }

    /** From the page (any thread). */
    fun shader(fs: String) { r?.source = fs; glv?.requestRender() }
    fun look(json: String) {
        val rr = r ?: return
        rr.vals = parse(JSONObject(json)); rr.lookAt = now()
        glv?.requestRender()
    }
    fun open(f: Int) = main.post {
        if (!active) return@post
        want = true
        if (f != facing) { facing = f; closeCam() }
        openCam()
    }
    fun close() = main.post { want = false; closeCam() }

    /** Screen off / launcher in the background: camera closed; back on: reopened at once if the page wanted it. */
    fun screen(on: Boolean) = main.post {
        screenOn = on
        if (!on) closeCam() else if (active && want) openCam()
    }

    /** A photo: values from the page (with its own random seed), options { rot, instant, date, folder, name, desc }. */
    fun shoot(valsJson: String, optsJson: String, id: String) {
        val rr = r
        val shot = Shot(id, parse(JSONObject(valsJson)), JSONObject(optsJson), now())
        if (rr == null || cur == null) { done(shot, ""); return }
        main.post { if (holds++ == 0) hold(true) }      // leaving right after the shot waits for the picture (≤ 3 s)
        rr.shots.add(shot); glv?.requestRender()
    }
    private fun captured() = main.post { if (holds > 0 && --holds == 0) hold(false) }
    private fun done(s: Shot, path: String) = emit("photo-saved", JSONObject().put("id", s.id).put("path", path))

    // ── camera (its own thread). gen discards the callbacks of a camera closed meanwhile
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    @Volatile private var cur: Int? = null          // facing of the camera open or opening
    private var gen = 0
    private var openAt = 0L
    @Volatile private var firstAt = 0L
    @Volatile private var lastFrame = 0L
    private var retries = 0
    private var frames = 0; private var fpsAt = 0L

    private fun openCam() {
        if (!screenOn) return
        val f = facing; val rr = r ?: return
        camH.post { openOn(f, rr) }
    }
    private fun closeCam() {
        camH.post { closeOn() }
        glv?.keepScreenOn = false
    }

    private fun idFor(f: Int): String? = cm.cameraIdList.firstOrNull {
        cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
            (if (f == 1) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK)
    } ?: cm.cameraIdList.getOrNull(f)

    @SuppressLint("MissingPermission")
    private fun openOn(f: Int, rr: Renderer) {
        if (cur == f) {                                       // already open (or opening): tell the page if it is live
            if (firstAt != 0L) live(f, 0)
            return
        }
        closeOn()
        val id = idFor(f) ?: return fail("nessuna camera")
        cur = f; val g = ++gen
        openAt = now(); firstAt = 0L
        rr.front = f == 1
        Log.i(TAG, "open facing=$f id=$id")
        try {
            cm.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    if (g != gen) { d.close(); return }
                    device = d; Log.i(TAG, "T opened ${now() - openAt}")
                    val s = rr.surface
                    try {
                        d.createCaptureSession(listOf(s), object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(cs: CameraCaptureSession) {
                                if (g != gen) { cs.close(); return }
                                session = cs; Log.i(TAG, "T configured ${now() - openAt}")
                                runCatching {
                                    val req = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                        // as the camera in the browser asks for it: same picture (stabilized, its framing) and exposure
                                        addTarget(s); set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, FPS)
                                        set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON)
                                    }
                                    cs.setRepeatingRequest(req.build(), null, camH)
                                }.onFailure { Log.w(TAG, "repeat: $it"); retry(g, "$it") }
                            }
                            override fun onConfigureFailed(cs: CameraCaptureSession) { retry(g, "configurazione non riuscita") }
                        }, camH)
                    } catch (e: Exception) { retry(g, "$e") }
                }
                override fun onDisconnected(d: CameraDevice) { d.close(); if (g == gen) { device = null; retry(g, "camera scollegata") } }
                override fun onError(d: CameraDevice, e: Int) { d.close(); if (g == gen) { device = null; retry(g, "errore $e") } }
            }, camH)
        } catch (e: Exception) { retry(g, "$e") }
    }

    private fun closeOn() {
        gen++; cur = null; firstAt = 0L
        camH.removeCallbacks(watch)
        runCatching { session?.close() }; session = null
        runCatching { device?.close() }; device = null
    }

    /** One more try after a pause (the camera sometimes refuses right after being released), then the page is told. */
    private fun retry(g: Int, why: String) {
        if (g != gen) return
        val f = cur ?: return
        Log.w(TAG, "camera problem: $why (try ${retries + 1})")
        closeOn()
        if (retries++ < 2) camH.postDelayed({ r?.let { if (cur == null) openOn(f, it) } }, 800)
        else fail(why)
    }
    private fun fail(why: String) { retries = 0; emit("cam", JSONObject().put("state", "error").put("msg", why)) }

    private fun frame() {                                     // camera thread, every new frame
        val t = now(); lastFrame = t
        frames++; if (t - fpsAt >= 10_000) { Log.i(TAG, "fps ${frames * 1000f / (t - fpsAt)}"); frames = 0; fpsAt = t }
        if (firstAt == 0L && cur != null) {
            firstAt = t; retries = 0
            val ms = t - openAt
            Log.i(TAG, "T first-frame $ms")
            live(cur!!, ms)
            camH.removeCallbacks(watch); camH.postDelayed(watch, 1500)
        }
        glv?.requestRender()
    }
    private fun live(f: Int, ms: Long) {
        emit("cam", JSONObject().put("state", "live").put("facing", f).put("ms", ms))
        main.post { glv?.keepScreenOn = true }     // like the playing video before: the page's 3 min idle turns it off
    }
    /** A camera that stops sending frames is reopened. */
    private val watch: Runnable = object : Runnable {
        override fun run() {
            val f = cur ?: return
            if (now() - lastFrame > 1500) { Log.w(TAG, "camera stalled: reopening"); val rr = r ?: return; closeOn(); openOn(f, rr); return }
            camH.postDelayed(this, 1000)
        }
    }

    // ── look values: uniform name → numbers, as the page sends them
    private fun parse(j: JSONObject): Map<String, FloatArray> {
        val m = HashMap<String, FloatArray>()
        for (k in j.keys()) {
            val v = j.opt(k)
            m[k] = when (v) {
                is JSONArray -> FloatArray(v.length()) { v.optDouble(it, 0.0).toFloat() }
                is Number -> floatArrayOf(v.toFloat())
                is Boolean -> floatArrayOf(if (v) 1f else 0f)
                else -> continue
            }
        }
        return m
    }

    private class Shot(val id: String, val vals: Map<String, FloatArray>, val opts: JSONObject, val at: Long)

    // ── drawing (GL thread)
    private inner class Renderer : GLSurfaceView.Renderer {
        // made detached: the camera can open before OpenGL is ready; attached to the texture when it is
        val st = SurfaceTexture(false).apply {
            setDefaultBufferSize(W_IN, H_IN)
            setOnFrameAvailableListener({ frame() }, camH)
        }
        val surface = Surface(st)
        @Volatile var source: String? = null
        @Volatile var vals: Map<String, FloatArray> = emptyMap()
        @Volatile var lookAt = 0L
        @Volatile var front = false
        val shots = ConcurrentLinkedQueue<Shot>()
        private var built: String? = null
        private var prog = 0; private var tex = 0; private var attached = false
        private val stm = FloatArray(16)
        private val u = HashMap<String, Int>()
        private var fbo = 0; private var fboTex = 0
        private var softFbo = 0; private var softTex = 0
        private var pixels: ByteBuffer? = null
        private val t0 = now()
        private var w = 0; private var h = 0

        override fun onSurfaceCreated(gl: GL10?, c: EGLConfig?) {
            // a new context (the first, or after one was lost): everything made again
            if (attached) runCatching { st.detachFromGLContext() }
            val ids = IntArray(1); G.glGenTextures(1, ids, 0); tex = ids[0]
            G.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex)
            G.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, G.GL_TEXTURE_MIN_FILTER, G.GL_LINEAR)
            G.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, G.GL_TEXTURE_MAG_FILTER, G.GL_LINEAR)
            G.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, G.GL_TEXTURE_WRAP_S, G.GL_CLAMP_TO_EDGE)
            G.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, G.GL_TEXTURE_WRAP_T, G.GL_CLAMP_TO_EDGE)
            st.attachToGLContext(tex); attached = true
            built = null; prog = 0; fbo = 0; softFbo = 0; u.clear()
        }
        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) { w = width; h = height }

        override fun onDrawFrame(gl: GL10?) {
            val src = source
            if (src != null && src != built) build(src)
            runCatching { st.updateTexImage() }; st.getTransformMatrix(stm)
            if (prog == 0 || firstAt == 0L) { G.glClearColor(0f, 0f, 0f, 1f); G.glClear(G.GL_COLOR_BUFFER_BIT); return }
            G.glBindFramebuffer(G.GL_FRAMEBUFFER, 0)
            draw(vals, w, h, (now() - t0) / 1000f, false, 0)
            val la = lookAt; if (la != 0L) { lookAt = 0; Log.i(TAG, "T look-drawn ${now() - la}") }
            while (true) { val s = shots.poll() ?: break; photo(s) }
        }

        /** The page's fragment shader, reading the camera texture instead of a 2D one. */
        private fun build(src: String) {
            built = src; u.clear()
            val fs = "#extension GL_OES_EGL_image_external : require\n" + src
                .replace("uniform sampler2D tex;", "uniform samplerExternalOES tex; uniform mat4 st;")
                .replace("vec3 fetch(vec2 t){ return texture2D(tex, t).rgb; }",
                    "vec3 fetch(vec2 t){ return texture2D(tex, (st * vec4(t.x, 1. - t.y, 0., 1.)).xy).rgb; }")
            prog = runCatching { program(VS, fs) }.getOrElse {
                Log.e(TAG, "shader: $it"); emit("cam", JSONObject().put("state", "error").put("msg", "shader: $it")); 0
            }
            if (prog != 0) Log.i(TAG, "shader ready")
        }

        /** Same uniforms as draw() in the page; the ones that depend on the size are worked out here. */
        private fun draw(v: Map<String, FloatArray>, w: Int, h: Int, time: Float, flip: Boolean, target: Int) {
            G.glViewport(0, 0, w, h); G.glUseProgram(prog)
            G.glActiveTexture(G.GL_TEXTURE0); G.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex)
            G.glUniform1i(loc("tex"), 0)
            G.glUniformMatrix4fv(loc("st"), 1, false, stm, 0)
            for ((name, x) in v) {
                if (name == "val" || name == "gsize" || name == "time") continue
                val l = loc(name); if (l < 0) continue
                when (x.size) { 1 -> G.glUniform1f(l, x[0]); 2 -> G.glUniform2fv(l, 1, x, 0); 3 -> G.glUniform3fv(l, 1, x, 0); 4 -> G.glUniform4fv(l, 1, x, 0) }
            }
            val k = w / 480f
            G.glUniform1f(loc("k"), k)
            G.glUniform1f(loc("gsize"), (v["gsize"]?.get(0) ?: 1f) * k)
            G.glUniform1f(loc("px"), maxOf(1f, v["val"]?.get(0) ?: 0f) * k)
            G.glUniform1f(loc("time"), time)
            G.glUniform2f(loc("res"), w.toFloat(), h.toFloat())
            G.glUniform2f(loc("texel"), 1f / H_IN, 1f / W_IN)            // the picture stands: 1440 wide, 1920 high
            G.glUniform4f(loc("crop"), 0f, 0f, 1f, 1f)                    // 3:4 camera on a 3:4 screen and photo
            G.glUniform1f(loc("mirror"), if (front) MIRROR_FRONT else 0f)
            G.glUniform1f(loc("flip"), if (flip) -1f else 1f)
            val p = G.glGetAttribLocation(prog, "p"); G.glEnableVertexAttribArray(p)
            G.glVertexAttribPointer(p, 2, G.GL_FLOAT, false, 0, QUAD)
            // looks with a glow: the halo first, 120×160, then read once per pixel
            G.glUniform1i(loc("soft"), 1); G.glActiveTexture(G.GL_TEXTURE1); G.glBindTexture(G.GL_TEXTURE_2D, 0)
            if ((v["glow"]?.get(0) ?: 0f) > 0f) {
                if (softFbo == 0) {
                    val (t, f) = target(SOFT_W, SOFT_H); softTex = t; softFbo = f
                    G.glBindTexture(G.GL_TEXTURE_2D, 0)
                }
                G.glBindFramebuffer(G.GL_FRAMEBUFFER, softFbo); G.glViewport(0, 0, SOFT_W, SOFT_H)
                G.glUniform1f(loc("pre"), 1f); G.glDrawArrays(G.GL_TRIANGLE_STRIP, 0, 4)
                G.glBindFramebuffer(G.GL_FRAMEBUFFER, target); G.glViewport(0, 0, w, h)
                G.glBindTexture(G.GL_TEXTURE_2D, softTex)
            }
            G.glActiveTexture(G.GL_TEXTURE0); G.glUniform1f(loc("pre"), 0f)
            G.glDrawArrays(G.GL_TRIANGLE_STRIP, 0, 4)
        }

        /** A texture to draw on: (texture, framebuffer). */
        private fun target(w: Int, h: Int): Pair<Int, Int> {
            val a = IntArray(1)
            G.glGenTextures(1, a, 0); val t = a[0]; G.glBindTexture(G.GL_TEXTURE_2D, t)
            G.glTexImage2D(G.GL_TEXTURE_2D, 0, G.GL_RGBA, w, h, 0, G.GL_RGBA, G.GL_UNSIGNED_BYTE, null)
            G.glTexParameteri(G.GL_TEXTURE_2D, G.GL_TEXTURE_MIN_FILTER, G.GL_LINEAR); G.glTexParameteri(G.GL_TEXTURE_2D, G.GL_TEXTURE_MAG_FILTER, G.GL_LINEAR)
            G.glTexParameteri(G.GL_TEXTURE_2D, G.GL_TEXTURE_WRAP_S, G.GL_CLAMP_TO_EDGE); G.glTexParameteri(G.GL_TEXTURE_2D, G.GL_TEXTURE_WRAP_T, G.GL_CLAMP_TO_EDGE)
            G.glGenFramebuffers(1, a, 0); val f = a[0]; G.glBindFramebuffer(G.GL_FRAMEBUFFER, f)
            G.glFramebufferTexture2D(G.GL_FRAMEBUFFER, G.GL_COLOR_ATTACHMENT0, G.GL_TEXTURE_2D, t, 0)
            return t to f
        }

        /** The photo: the same shader at 1440×1920 from the frame on the GPU, read back; framing and JPEG aside. */
        private fun photo(s: Shot) {
            val pw = H_IN; val ph = W_IN
            if (fbo == 0) {
                val a = IntArray(1)
                G.glGenTextures(1, a, 0); fboTex = a[0]; G.glBindTexture(G.GL_TEXTURE_2D, fboTex)
                G.glTexImage2D(G.GL_TEXTURE_2D, 0, G.GL_RGBA, pw, ph, 0, G.GL_RGBA, G.GL_UNSIGNED_BYTE, null)
                G.glGenFramebuffers(1, a, 0); fbo = a[0]; G.glBindFramebuffer(G.GL_FRAMEBUFFER, fbo)
                G.glFramebufferTexture2D(G.GL_FRAMEBUFFER, G.GL_COLOR_ATTACHMENT0, G.GL_TEXTURE_2D, fboTex, 0)
                if (pixels == null) pixels = ByteBuffer.allocateDirect(pw * ph * 4).order(ByteOrder.nativeOrder())
            }
            G.glBindFramebuffer(G.GL_FRAMEBUFFER, fbo)
            draw(s.vals, pw, ph, s.vals["time"]?.get(0) ?: 0f, false, fbo)
            val px = pixels!!.apply { rewind() }
            G.glReadPixels(0, 0, pw, ph, G.GL_RGBA, G.GL_UNSIGNED_BYTE, px)
            G.glBindFramebuffer(G.GL_FRAMEBUFFER, 0)
            val bmp = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888).apply { px.rewind(); copyPixelsFromBuffer(px) }
            val tc = now() - s.at
            captured()
            saver.execute {
                val path = runCatching {
                    val out = frameIt(bmp, s.opts)
                    val jpeg = ByteArrayOutputStream(1 shl 20).also { out.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
                    if (out !== bmp) out.recycle()
                    bmp.recycle()
                    save(s.opts.optString("folder"), s.opts.optString("name"), jpeg, s.opts.optString("desc"))
                }.getOrElse { Log.w(TAG, "photo: $it"); "" }
                Log.i(TAG, "SHOT ${pw}x$ph captured $tc saved ${now() - s.at}")
                done(s, path)
            }
        }

        private fun loc(n: String) = u.getOrPut(n) { G.glGetUniformLocation(prog, n) }
        private fun program(vs: String, fs: String): Int {
            fun sh(type: Int, src: String) = G.glCreateShader(type).also {
                G.glShaderSource(it, src); G.glCompileShader(it)
                val ok = IntArray(1); G.glGetShaderiv(it, G.GL_COMPILE_STATUS, ok, 0); if (ok[0] == 0) error(G.glGetShaderInfoLog(it))
            }
            return G.glCreateProgram().also {
                G.glAttachShader(it, sh(G.GL_VERTEX_SHADER, vs)); G.glAttachShader(it, sh(G.GL_FRAGMENT_SHADER, fs)); G.glLinkProgram(it)
                val ok = IntArray(1); G.glGetProgramiv(it, G.GL_LINK_STATUS, ok, 0); if (ok[0] == 0) error(G.glGetProgramInfoLog(it))
            }
        }
    }

    /** Rows from OpenGL put right side up, and as the page did: turned upright when held sideways, the white Instant border, the orange date. */
    private fun frameIt(src: Bitmap, o: JSONObject): Bitmap {
        val rot = ((o.optInt("rot", 0) % 360) + 360) % 360
        val instant = o.optBoolean("instant", false)
        val date = o.optString("date", "")
        val w = src.width; val h = src.height
        val pad = if (instant) Math.round(w * .06f) else 0
        val padB = if (instant) Math.round(w * .24f) else 0
        val side = rot % 180 != 0
        val ow = if (side) h else w; val oh = if (side) w else h
        val out = Bitmap.createBitmap(ow + pad * 2, oh + pad + padB, Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(out)
        c.drawColor(0xFFF4F1EA.toInt())
        // read back from OpenGL the rows come bottom first: turned right side up here
        c.save(); c.translate(pad + ow / 2f, pad + oh / 2f); c.rotate(rot.toFloat()); c.scale(1f, -1f)
        c.drawBitmap(src, -w / 2f, -h / 2f, android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)); c.restore()
        if (date.isNotEmpty()) {
            val fs = Math.round(w * .055f).toFloat()
            val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                typeface = android.graphics.Typeface.create(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD)
                textSize = fs; textAlign = android.graphics.Paint.Align.RIGHT; color = 0xFFFF9A2E.toInt()
                setShadowLayer(fs * .4f, 0f, 0f, 0xFFFF5A00.toInt())
            }
            c.drawText(date, pad + ow - fs * 1.2f, pad + oh - fs * 1.3f, p)
        }
        return out
    }

    companion object {
        const val TAG = "R1Cam"
        const val SOFT_W = 120; const val SOFT_H = 160
        val FPS = Range(5, 30)                                  // up to 30; fewer only when the light needs a longer exposure
        const val W_IN = 1920; const val H_IN = 1440           // the camera's buffer, as the sensor gives it (landscape)
        // the system already mirrors the front camera's picture (like a mirror): the page's mirror is not added on top
        const val MIRROR_FRONT = 0f
        val QUAD: java.nio.FloatBuffer = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer()
            .apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }
        // the page's vertex shader (flip stays 1: the shader's pixel grid must not move between screen and photo)
        const val VS = "attribute vec2 p; varying vec2 uv; uniform float flip; void main(){ uv = p*.5+.5; gl_Position = vec4(p.x, p.y*flip, 0., 1.); }"
    }
}
