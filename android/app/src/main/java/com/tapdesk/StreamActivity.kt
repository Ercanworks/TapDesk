package com.tapdesk

import android.app.Activity
import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.tapdesk.ts.tsbridge.Tsbridge
import kotlin.concurrent.thread
import kotlin.math.abs

/** Shows the video and sends the touchpad and game keys to the PC. */
class StreamActivity : Activity() {
    private var session: Session? = null
    private lateinit var frame: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var controls: FrameLayout
    private lateinit var textBox: EditText
    private lateinit var statusText: TextView
    private var d = 1f
    private var sensitivity = 1.5f
    private var videoW = 16
    private var videoH = 9
    private lateinit var infoText: TextView
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    // Statistics counters (bumped from the network and decoder threads, read once a second)
    private val framesIn = java.util.concurrent.atomic.AtomicInteger()
    private val bytesIn = java.util.concurrent.atomic.AtomicLong()
    private val renderedFrames = java.util.concurrent.atomic.AtomicInteger()
    private val decodeTotalUs = java.util.concurrent.atomic.AtomicLong()
    @Volatile private var rttMs = -1.0
    @Volatile private var dropped = 0L
    @Volatile private var decoderName = ""
    @Volatile private var lastPong = System.nanoTime()
    private var prevDropped = 0L

    // Quality: -1 in the preferences means automatic; the starting step depends on the network type.
    private val auto by lazy { getSharedPreferences("settings", MODE_PRIVATE).getInt("quality", -1) < 0 }
    private val controller by lazy {
        val choice = getSharedPreferences("settings", MODE_PRIVATE).getInt("quality", -1)
        val mobile = mobileData()
        // On mobile data automatic quality stays at or below "High" (10 Mbit): 20 Mbit sits at the limit of the link,
        // so it keeps switching between two steps and the picture stutters on every switch.
        QualityController(
            if (choice >= 0) choice.coerceAtMost(LEVELS.lastIndex) else if (mobile) 1 else 3,
            if (choice < 0 && mobile) 3 else LEVELS.lastIndex,
        )
    }

    private fun mobileData(): Boolean {
        val cm = getSystemService(android.net.ConnectivityManager::class.java)
        return cm.getNetworkCapabilities(cm.activeNetwork)
            ?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) == true
    }

    private val stats = object : Runnable {
        override fun run() {
            val b = session?.connection
            b?.ping()
            val newDropped = dropped - prevDropped
            prevDropped = dropped
            val pongAge = (System.nanoTime() - lastPong) / 1_000_000
            if (auto && b != null && session?.hasVideo == true) {
                controller.evaluate(rttMs, newDropped, pongAge)?.let { b.requestQuality(LEVELS[it]) }
            }
            val gk = framesIn.getAndSet(0)
            val ck = renderedFrames.getAndSet(0)
            val mbit = bytesIn.getAndSet(0) * 8 / 1e6
            val decode = if (ck > 0) decodeTotalUs.getAndSet(0) / ck / 1000.0 else 0.0
            infoText.text = getString(
                R.string.stats,
                gk, ck, mbit, if (rttMs < 0) "-" else String.format(java.util.Locale.ROOT, "%.0f ms", rttMs), decode, dropped,
                LEVELS[controller.step].message(this@StreamActivity), if (auto) getString(R.string.auto_suffix) else "", decoderName,
            )
            main.postDelayed(this, 1000)
        }
    }

    private val connection get() = session?.connection

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        d = resources.displayMetrics.density
        sensitivity = getSharedPreferences("settings", MODE_PRIVATE).getFloat("sensitivity", 1.5f)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.attributes.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES

        frame = FrameLayout(this).apply { setBackgroundColor(Colors.BACKGROUND) }
        surfaceView = SurfaceView(this)
        frame.addView(surfaceView, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        frame.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyAspect() }

        // Touchpad: the whole video area works like a laptop touchpad.
        frame.addView(View(this).apply { setOnTouchListener(Touchpad()) }, FrameLayout.LayoutParams(-1, -1))

        controls = FrameLayout(this)
        controls.addView(leftPanel(), FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START).apply { setMargins(m(16), 0, 0, m(16)) })
        controls.addView(rightPanel(), FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, m(16), m(16)) })
        frame.addView(controls, FrameLayout.LayoutParams(-1, -1))

        // Shows the connection stage until the first frame arrives, or the reason if it fails.
        statusText = TextView(this).apply {
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Colors.TEXT)
            background = Colors.box(Colors.SURFACE, Colors.LINE, d)
            setPadding(m(20), m(14), m(20), m(14))
            maxWidth = m(480)
            text = getString(R.string.connecting)
        }
        frame.addView(statusText, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))

        infoText = TextView(this).apply {
            textSize = 12f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(Colors.TEXT)
            setBackgroundColor(Colors.KEY_BG)
            setPadding(m(8), m(6), m(8), m(6))
        }
        frame.addView(infoText, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(m(12), m(12), 0, 0) })

        textBox = EditText(this).apply {
            visibility = View.GONE
            hint = getString(R.string.text_hint)
            textSize = 14f
            setTextColor(Colors.TEXT)
            setHintTextColor(Colors.TEXT_DIM)
            setSingleLine()
            imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            background = Colors.box(Colors.SURFACE, Colors.LINE, d)
            setPadding(m(10), m(8), m(10), m(8))
            setOnEditorActionListener { _, _, _ ->
                connection?.typeText(text.toString())
                text.clear()
                true
            }
        }
        frame.addView(textBox, FrameLayout.LayoutParams(m(360), -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = m(12) })

        val topBar = LinearLayout(this)
        topBar.addView(button(getString(R.string.screen)) { connection?.nextScreen() })
        // Whether the info box and key panels are shown is remembered for the next connection.
        val prefs = getSharedPreferences("settings", MODE_PRIVATE)
        fun show(v: View, keyframe: String, fallback: Boolean) {
            v.visibility = if (prefs.getBoolean(keyframe, fallback)) View.VISIBLE else View.GONE
        }
        fun change(v: View, keyframe: String) {
            val on = v.visibility != View.VISIBLE
            v.visibility = if (on) View.VISIBLE else View.GONE
            prefs.edit().putBoolean(keyframe, on).apply()
        }
        show(infoText, "info_on", false)
        show(controls, "keys_on", true)
        topBar.addView(button(getString(R.string.info)) { change(infoText, "info_on") })
        topBar.addView(button(getString(R.string.keys)) { change(controls, "keys_on") })
        topBar.addView(button(getString(R.string.keyboard)) { toggleKeyboard() })
        topBar.addView(button(getString(R.string.disconnect)) { finish() })
        frame.addView(topBar, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { setMargins(0, m(12), m(12), 0) })

        setContentView(frame)
        window.insetsController?.let {
            it.hide(WindowInsets.Type.systemBars())
            it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) {
                session = Session(h.surface).also { it.start() }
            }

            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, y: Int) {}

            override fun surfaceDestroyed(h: SurfaceHolder) {
                session?.halt()
                session = null
            }
        })
    }

    private fun m(dp: Int) = (dp * d).toInt()

    private fun applyAspect() {
        val g = frame.width
        val y = frame.height
        if (g == 0 || y == 0) return
        val (yg, yy) = if (g.toLong() * videoH > y.toLong() * videoW) Pair(y * videoW / videoH, y) else Pair(g, g * videoH / videoW)
        val lp = surfaceView.layoutParams as FrameLayout.LayoutParams
        if (lp.width != yg || lp.height != yy) {
            lp.width = yg; lp.height = yy
            surfaceView.layoutParams = lp
        }
    }

    private fun toggleKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        if (textBox.visibility == View.VISIBLE) {
            imm.hideSoftInputFromWindow(textBox.windowToken, 0)
            textBox.visibility = View.GONE
        } else {
            textBox.visibility = View.VISIBLE
            textBox.requestFocus()
            imm.showSoftInput(textBox, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    override fun onResume() {
        super.onResume()
        main.post(stats)
    }

    override fun onPause() {
        super.onPause()
        main.removeCallbacks(stats)
    }

    /** null hides the status text. */
    private fun status(msg: String?) = runOnUiThread {
        statusText.text = msg ?: ""
        statusText.visibility = if (msg == null) View.GONE else View.VISIBLE
    }

    // ---- Keys ----

    /** sc >= 0: keyboard scancode; mouse >= 0: mouse button; an empty name is a spacer. */
    private class T(val name: String, val sc: Int = -1, val mouse: Int = -1, val weight: Float = 1f)

    private fun key(t: T, keySize: Int): View {
        val lp = LinearLayout.LayoutParams(m((keySize * t.weight).toInt()), m(keySize)).apply { setMargins(m(3), m(3), m(3), m(3)) }
        if (t.name.isEmpty()) return View(this).apply { layoutParams = lp }
        val normal = Colors.box(Colors.KEY_BG, Colors.LINE, d)
        val down = Colors.box(Colors.ACCENT, Colors.ACCENT, d)
        return TextView(this).apply {
            layoutParams = lp
            text = t.name
            gravity = Gravity.CENTER
            textSize = 13f
            setTextColor(Colors.TEXT)
            background = normal
            // Like a real keyboard: when held, repeats the key press ~30 times a second after 500 ms.
            val repeater = object : Runnable {
                override fun run() {
                    connection?.key(t.sc, true)
                    postDelayed(this, 33)
                }
            }
            setOnTouchListener { _, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        background = down
                        if (t.sc >= 0) {
                            connection?.key(t.sc, true)
                            postDelayed(repeater, 500)
                        } else connection?.mouseButton(t.mouse, true)
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        background = normal
                        removeCallbacks(repeater)
                        if (t.sc >= 0) connection?.key(t.sc, false) else connection?.mouseButton(t.mouse, false)
                    }
                }
                true
            }
        }
    }

    private fun panel(keySize: Int, vararg rows: List<T>) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        for (s in rows) addView(LinearLayout(this@StreamActivity).apply { s.forEach { addView(key(it, keySize)) } })
    }

    private fun leftPanel() = panel(
        60,
        listOf(T(""), T("W", 0x11), T("")),
        listOf(T("A", 0x1E), T("S", 0x1F), T("D", 0x20)),
        listOf(T("Shift", 0x2A, weight = 1.5f), T("Ctrl", 0x1D, weight = 1.5f)),
    )

    private fun rightPanel() = panel(
        40,
        listOf(T("Esc", 0x01), T("Tab", 0x0F), T("1", 0x02), T("2", 0x03), T("3", 0x04), T("4", 0x05)),
        listOf(T("Q", 0x10), T("E", 0x12), T("R", 0x13), T("F", 0x21), T("Z", 0x2C), T(getString(R.string.key_delete), 0x0E)),
        listOf(T("Alt", 0x38), T("Enter", 0x1C), T(getString(R.string.left_click), mouse = 0, weight = 2f), T(getString(R.string.right_click), mouse = 1, weight = 2f)),
        listOf(T("Space", 0x39, weight = 6.75f)),
    )

    private fun button(name: String, click: () -> Unit) = TextView(this).apply {
        text = name
        textSize = 13f
        setTextColor(Colors.TEXT)
        background = Colors.box(Colors.KEY_BG, Colors.LINE, d)
        setPadding(m(14), m(8), m(14), m(8))
        layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginStart = m(8) }
        setOnClickListener { click() }
    }

    // ---- Touchpad ----

    /** One finger moves the cursor, a tap is a left click. Two fingers scroll, a tap is a right click. */
    private inner class Touchpad : View.OnTouchListener {
        private var lastX = 0f
        private var lastY = 0f
        private var startTime = 0L
        private var travel = 0f
        private var fingers = 0
        private var restX = 0f
        private var restY = 0f
        private var wheelAcc = 0f
        /** Like a laptop touchpad: a single tap's click waits until it is clear whether a second tap follows. */
        private val pendingTap = Runnable { click(0) }
        private var tapPending = false
        /** Second tap while a click is pending: a quick release is a double click, holding it drags. */
        private var second = false
        /** The second tap was held or moved: the left button is down (selecting text, dragging). */
        private var dragging = false
        private val startDrag = Runnable { beginDrag() }

        private val timer = android.os.Handler(android.os.Looper.getMainLooper())

        /** Games read the mouse once per frame and miss a button pressed and released at the same time, so the button
         *  is held for [CLICK_HOLD_MS]. `count` = 2 is a double click. */
        private fun click(dg: Int, count: Int = 1) {
            tapPending = false
            for (i in 0 until count) {
                val t = i * 2 * CLICK_HOLD_MS
                timer.postDelayed({ connection?.mouseButton(dg, true) }, t)
                timer.postDelayed({ connection?.mouseButton(dg, false) }, t + CLICK_HOLD_MS)
            }
        }

        private fun beginDrag() {
            if (second && !dragging) {
                dragging = true
                connection?.mouseButton(0, true)
            }
        }

        private fun midY(e: MotionEvent, except: Int = -1): Float {
            var t = 0f
            var n = 0
            for (i in 0 until e.pointerCount) if (i != except) { t += e.getY(i); n++ }
            return if (n == 0) 0f else t / n
        }

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = e.x; lastY = e.y; startTime = e.eventTime; travel = 0f; fingers = 1; wheelAcc = 0f
                    restX = 0f; restY = 0f
                    dragging = false
                    second = tapPending
                    if (second) {
                        v.removeCallbacks(pendingTap)
                        tapPending = false
                        v.postDelayed(startDrag, DOUBLE_TAP_MS)
                    }
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    if (second && !dragging) { v.removeCallbacks(startDrag); second = false }
                    fingers = maxOf(fingers, e.pointerCount)
                    lastY = midY(e)
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    val remaining = if (e.actionIndex == 0) 1 else 0
                    lastX = e.getX(remaining)
                    lastY = if (e.pointerCount > 2) midY(e, e.actionIndex) else e.getY(remaining)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (e.pointerCount == 1 && fingers == 1) {
                        val dx = e.x - lastX
                        val dy = e.y - lastY
                        lastX = e.x; lastY = e.y
                        travel += abs(dx) + abs(dy)
                        restX += dx * sensitivity
                        restY += dy * sensitivity
                        val ix = restX.toInt()
                        val iy = restY.toInt()
                        // Finger jitter while tapping must not move the cursor: otherwise it drifts a few pixels between
                        // two taps and Windows does not count a double click. Once past the threshold, the built-up movement is sent.
                        if (travel >= MOVE_THRESHOLD * d) beginDrag()
                        if (travel >= MOVE_THRESHOLD * d && (ix != 0 || iy != 0)) {
                            restX -= ix; restY -= iy
                            connection?.mouseMove(ix, iy)
                        }
                    } else if (e.pointerCount >= 2) {
                        val y = midY(e)
                        val dy = y - lastY
                        lastY = y
                        travel += abs(dy)
                        wheelAcc += dy
                        val notch = 40 * d
                        while (abs(wheelAcc) >= notch) {
                            connection?.wheel(if (wheelAcc > 0) 120 else -120)
                            wheelAcc -= if (wheelAcc > 0) notch else -notch
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.removeCallbacks(startDrag)
                    val quick = e.actionMasked == MotionEvent.ACTION_UP && e.eventTime - startTime < 250 && travel < 20 * d
                    when {
                        dragging -> connection?.mouseButton(0, false) // drag ends
                        second -> if (quick) click(0, 2) // quick second tap: double click
                        quick && fingers >= 2 -> click(1)
                        quick -> { tapPending = true; v.postDelayed(pendingTap, DOUBLE_TAP_MS) }
                    }
                    dragging = false
                    second = false
                }
            }
            return true
        }
    }

    // ---- Network and decoding ----

    private inner class Session(private val surface: Surface) {
        @Volatile private var running = true
        @Volatile var connection: Connection? = null
        private var codec: MediaCodec? = null
        @Volatile var hasVideo = false
        private var lastConfig = ByteArray(0)

        @Synchronized
        private fun stopCodec() {
            codec?.let {
                try {
                    it.stop()
                } catch (_: IllegalStateException) {
                }
                it.release()
            }
            codec = null
        }

        fun start() = thread(name = "stream") {
            try {
                val t = getSharedPreferences("settings", MODE_PRIVATE)
                // A PC picked with "Search network" passes address, port and password in the intent; saved settings stay as they are.
                val extras = intent
                val address = extras.getStringExtra("address") ?: t.getString("address", "")!!
                val port = extras.getIntExtra("port", t.getInt("port", 47800))
                val password = extras.getStringExtra("password") ?: t.getString("password", "")!!
                // Embedded Tailscale: the connection goes through a local tunnel into the tailnet.
                val ts = extras.getBooleanExtra("tailscale", t.getBoolean("tailscale", false))
                val sv = LEVELS[controller.step]
                val rate = sv.bitrate
                val fps = sv.fps
                val heightPx = sv.height
                status(getString(if (ts) R.string.connecting_ts else R.string.connecting_address, address))
                val b = try {
                    val b = if (ts) Connection("127.0.0.1", Tsbridge.tunnel("$address:$port").toInt(), password, rate, fps, heightPx)
                    else Connection(address, port, password, rate, fps, heightPx)
                    connection = b
                    b.open()
                    b
                } catch (e: Exception) {
                    val reason = e.message ?: e.javaClass.simpleName
                    throw Exception(
                        if (e is WrongPassword) getString(R.string.wrong_password)
                        else getString(R.string.unreachable, address, port, reason)
                    )
                }
                status(getString(R.string.waiting_video))
                val g = b.input
                while (running) {
                    val kind = g.readUnsignedByte()
                    val n = g.readInt()
                    val payload = ByteArray(n)
                    g.readFully(payload)
                    if (kind == 4) {
                        val bb = java.nio.ByteBuffer.wrap(payload)
                        lastPong = System.nanoTime()
                        rttMs = (lastPong - bb.getLong()) / 1e6
                        dropped = bb.getInt().toLong() and 0xffffffffL
                        continue
                    }
                    framesIn.incrementAndGet()
                    bytesIn.addAndGet(n.toLong() + 5)
                    if (kind == 1) {
                        // After a quality change the PC sends a new configuration; the decoder is rebuilt (the resolution may change).
                        if (codec != null && !payload.contentEquals(lastConfig)) stopCodec()
                        lastConfig = payload
                    }
                    if (codec == null) {
                        if (kind != 1) continue
                        codec = startCodec()
                    }
                    val c = codec!!
                    var i: Int
                    do i = c.dequeueInputBuffer(50_000) while (i < 0 && running)
                    if (i < 0) break
                    c.getInputBuffer(i)!!.apply { clear(); put(payload) }
                    val flag = when (kind) {
                        1 -> MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                        2 -> MediaCodec.BUFFER_FLAG_KEY_FRAME
                        else -> 0
                    }
                    c.queueInputBuffer(i, 0, n, System.nanoTime() / 1000, flag)
                }
            } catch (e: Exception) {
                if (running) status(if (hasVideo) getString(R.string.disconnected, e.message ?: e.javaClass.simpleName) else e.message ?: e.javaClass.simpleName)
            } finally {
                halt()
            }
        }

        private fun startCodec(): MediaCodec {
            val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1920, 1080).apply {
                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4 shl 20)
                // Vendor-specific low-latency keys (Moonlight uses them too); decoders that do not know them ignore them.
                setInteger("vendor.rtc-ext-dec-low-latency.enable", 1) // Samsung Exynos
                setInteger("vendor.qti-ext-dec-picture-order.enable", 1) // Qualcomm
                setInteger("vendor.qti-ext-dec-low-latency.enable", 1)
                setInteger("vendor.low-latency.enable", 1)
            }
            val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            val lowLatency = c.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                .isFeatureSupported(android.media.MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
            decoderName = "${c.name}${if (lowLatency) getString(R.string.low_latency) else ""}"
            c.configure(f, surface, null, 0)
            c.start()
            thread(name = "output") {
                val info = MediaCodec.BufferInfo()
                try {
                    while (running) {
                        val i = c.dequeueOutputBuffer(info, 50_000)
                        if (i >= 0) {
                            c.releaseOutputBuffer(i, true)
                            renderedFrames.incrementAndGet()
                            decodeTotalUs.addAndGet(System.nanoTime() / 1000 - info.presentationTimeUs)
                            if (!hasVideo) {
                                hasVideo = true
                                status(null)
                            }
                        }
                        else if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) updateSize(c.outputFormat)
                    }
                } catch (_: IllegalStateException) {
                }
            }
            return c
        }

        private fun updateSize(f: MediaFormat) {
            val g = if (f.containsKey("crop-right")) f.getInteger("crop-right") - f.getInteger("crop-left") + 1 else f.getInteger(MediaFormat.KEY_WIDTH)
            val y = if (f.containsKey("crop-bottom")) f.getInteger("crop-bottom") - f.getInteger("crop-top") + 1 else f.getInteger(MediaFormat.KEY_HEIGHT)
            runOnUiThread {
                videoW = g; videoH = y
                applyAspect()
            }
        }

        @Synchronized
        fun halt() {
            if (!running) return
            running = false
            connection?.close()
            stopCodec()
        }
    }
}

/** Minimum finger travel before the touchpad starts moving the cursor (dp). */
private const val MOVE_THRESHOLD = 6f

/** A single tap's click waits this long for a second tap; holding the second tap this long starts a drag (ms). */
private const val DOUBLE_TAP_MS = 200L

/** How long a touchpad click holds the button down (ms). */
private const val CLICK_HOLD_MS = 40L
