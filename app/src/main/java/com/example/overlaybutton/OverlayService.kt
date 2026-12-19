package com.example.overlaybutton

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.WindowManager.LayoutParams as LP
import android.widget.ImageView
import android.widget.Toast
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt

/**
 * Foreground service (tanpa Aksesibilitas):
 *  - Overlay gambar (tembus sentuh) lewat izin "Tampil di atas aplikasi lain".
 *  - ROI: kotak kecil di atas tombol game. MediaProjection membaca piksel di kotak itu; saat tombol game
 *    menggelap (outline putih -> abu-abu) overlay ditampilkan/disembunyikan. Sentuhan jari TIDAK disentuh sama
 *    sekali, jadi 100% masuk ke game.
 *  - Tombol zoom (jendela kecil yang menerima sentuhan di areanya sendiri): atas = zoom in, bawah = zoom out.
 */
class OverlayService : Service() {
    private lateinit var windowManager: WindowManager
    private lateinit var imageView: ImageView
    private val handler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("cfg", Context.MODE_PRIVATE) }
    private val density by lazy { resources.displayMetrics.density }
    private var loadedUri: String? = null
    private var overlaysReady = false

    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> applySettings() }

    private inner class Btn(
        val key: String, val defX: Int, val defY: Int,
        val defW: Int, val defH: Int, val defAlpha: Int,
        val res: Int, val isZoom: Boolean
    ) {
        lateinit var view: ImageView
        lateinit var params: LP
        var dragging = false
        var dragDownX = 0f
        var dragDownY = 0f
        var dragStartX = 0
        var dragStartY = 0
        /** Bingkai penanda ROI digambar di LUAR area ROI supaya tidak mengganggu pembacaan piksel. */
        val margin: Int get() = if (isZoom) 0 else dp(MARK_DP)
    }

    private val buttons = mutableListOf<Btn>()
    private var roiBtn: Btn? = null
    private var lastToggle = 0L

    // ---- zoom ----
    private var zoomActive = false
    private var zoomP = 0.5f
    private var zoomBase = 1f
    private var zoomFactor = 1f
    private var zoomLastFrame = 0L

    // ---- deteksi piksel ----
    private var projection: MediaProjection? = null
    private var vDisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var capThread: HandlerThread? = null
    private var capHandler: Handler? = null
    @Volatile private var roiL = 0
    @Volatile private var roiT = 0
    @Volatile private var roiR = 0
    @Volatile private var roiB = 0
    @Volatile private var screenW = 1
    @Volatile private var screenH = 1
    @Volatile private var baseline = -1f
    private var pressed = false
    private var pressedSince = 0L
    private var lastFrameAt = 0L
    private val hist = IntArray(256)

    // ------------------------------------------------------------------ siklus hidup

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        // Wajib: startForeground (tipe mediaProjection) SEBELUM MediaProjection dibuat.
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notification)
        }
        prefs.edit().putBoolean("running", true).apply()

        try {
            if (!overlaysReady) setupOverlays()
            @Suppress("DEPRECATION")
            val data = intent?.getParcelableExtra<Intent>(EXTRA_DATA)
            val code = intent?.getIntExtra(EXTRA_CODE, 0) ?: 0
            if (data != null && projection == null) startCapture(code, data)
        } catch (e: Exception) {
            Toast.makeText(this, "Gagal memulai: ${e.localizedMessage}", Toast.LENGTH_LONG).show()
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "WTM Custom Sight", NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(
            this, 1, Intent(this, OverlayService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle("WTM Custom Sight aktif")
            .setContentText("Ketuk untuk membuka pengaturan")
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_tile), "Berhenti", stop).build())
            .setOngoing(true)
            .build()
    }

    // ------------------------------------------------------------------ jendela overlay

    private fun dp(v: Int) = (v * density).toInt()
    private fun orient() = if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) "l" else "p"
    private fun posKey(b: Btn, axis: String) = "${b.key}_${axis}_${orient()}"
    private fun moveMode() = prefs.getBoolean("move_mode", false)

    private fun lp(w: Int, h: Int, extraFlags: Int): LP =
        LP(
            w, h, LP.TYPE_APPLICATION_OVERLAY,
            extraFlags or LP.FLAG_NOT_FOCUSABLE or LP.FLAG_LAYOUT_IN_SCREEN or LP.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            if (Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode = LP.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }

    private fun setupOverlays() {
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        imageView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
        }
        // Android 12+: jendela overlay yang tembus sentuh WAJIB berupa NOT_TOUCHABLE dan alpha jendela <= 0.8,
        // kalau tidak sentuhan ke game di belakangnya diblokir sistem.
        windowManager.addView(
            imageView,
            lp(LP.MATCH_PARENT, LP.MATCH_PARENT, LP.FLAG_NOT_TOUCHABLE).apply { alpha = PASS_THROUGH_ALPHA }
        )
        createButton(Btn("roi", 100, 400, 48, 48, 35, R.drawable.ic_roi, isZoom = false))
        createButton(Btn("zoom", 100, 700, 56, 140, 12, R.drawable.ic_zoom, isZoom = true))
        prefs.registerOnSharedPreferenceChangeListener(listener)
        overlaysReady = true
        applySettings()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createButton(b: Btn) {
        b.view = ImageView(this).apply {
            setImageResource(b.res)
            scaleType = ImageView.ScaleType.FIT_XY
            if (!b.isZoom) setColorFilter(COLOR_IDLE)
        }
        b.params = lp(
            dp(prefs.getInt("${b.key}_w", b.defW).coerceIn(MIN_DP, MAX_DP)) + 2 * b.margin,
            dp(prefs.getInt("${b.key}_h", b.defH).coerceIn(MIN_DP, MAX_DP)) + 2 * b.margin,
            if (b.isZoom) 0 else LP.FLAG_NOT_TOUCHABLE
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.getInt(posKey(b, "x"), b.defX)
            y = prefs.getInt(posKey(b, "y"), b.defY)
            if (!b.isZoom) alpha = PASS_THROUGH_ALPHA
        }
        b.view.setOnTouchListener { _, e -> onButtonTouch(b, e) }
        windowManager.addView(b.view, b.params)
        buttons += b
        if (!b.isZoom) roiBtn = b
    }

    private fun onButtonTouch(b: Btn, e: MotionEvent): Boolean {
        try {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (moveMode()) {
                        b.dragging = true
                        b.dragDownX = e.rawX
                        b.dragDownY = e.rawY
                        b.dragStartX = b.params.x
                        b.dragStartY = b.params.y
                    } else if (b.isZoom) {
                        startZoom(fractionY(b, e))
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    if (b.dragging) {
                        b.params.x = b.dragStartX + (e.rawX - b.dragDownX).toInt()
                        b.params.y = b.dragStartY + (e.rawY - b.dragDownY).toInt()
                        runCatching { windowManager.updateViewLayout(b.view, b.params) }
                    } else if (b.isZoom && zoomActive) {
                        zoomP = fractionY(b, e)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (b.dragging) {
                        b.dragging = false
                        prefs.edit()
                            .putInt(posKey(b, "x"), b.params.x)
                            .putInt(posKey(b, "y"), b.params.y)
                            .apply()
                    } else if (b.isZoom && zoomActive) {
                        stopZoom()
                    }
                }
            }
        } catch (_: Exception) {
        }
        return true
    }

    private fun fractionY(b: Btn, e: MotionEvent): Float {
        val h = if (b.view.height > 0) b.view.height else b.params.height
        return (e.y / h).coerceIn(0f, 1f)
    }

    private fun toggleOverlay() {
        val now = SystemClock.uptimeMillis()
        if (now - lastToggle < 250) return
        lastToggle = now
        prefs.edit().putBoolean("visible", !prefs.getBoolean("visible", false)).apply()
    }

    // ------------------------------------------------------------------ zoom halus (100%..200%)

    private fun startZoom(fraction: Float) {
        if (zoomActive) return
        zoomActive = true
        zoomBase = prefs.getInt("scale", 100).coerceIn(20, 300) / 100f
        zoomFactor = prefs.getInt("zoom", 100).coerceIn(100, 200) / 100f
        zoomP = fraction
        zoomLastFrame = SystemClock.uptimeMillis()
        handler.post(zoomTick)
    }

    private fun stopZoom() {
        handler.removeCallbacks(zoomTick)
        zoomActive = false
        prefs.edit().putInt("zoom", (zoomFactor * 100).roundToInt().coerceIn(100, 200)).apply()
    }

    private val zoomTick = object : Runnable {
        override fun run() {
            if (!zoomActive) return
            val now = SystemClock.uptimeMillis()
            val dt = (now - zoomLastFrame).coerceAtMost(50L) / 1000f
            zoomLastFrame = now
            var d = (0.5f - zoomP) * 2f          // atas = +, bawah = -
            if (abs(d) < DEADZONE) d = 0f
            if (d != 0f) {
                zoomFactor = (zoomFactor * exp(d * ZOOM_RATE * dt)).coerceIn(1f, 2f)
                val s = zoomBase * zoomFactor
                imageView.scaleX = s
                imageView.scaleY = s
            }
            handler.postDelayed(this, FRAME_MS)
        }
    }

    // ------------------------------------------------------------------ MediaProjection + deteksi

    private fun realSize(): Pair<Int, Int> {
        if (Build.VERSION.SDK_INT >= 30) {
            val b = windowManager.currentWindowMetrics.bounds
            return b.width() to b.height()
        }
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(dm)
        return dm.widthPixels to dm.heightPixels
    }

    private fun even(v: Float) = (v.toInt() and 1.inv()).coerceAtLeast(2)

    private fun startCapture(code: Int, data: Intent) {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val proj = mpm.getMediaProjection(code, data) ?: return
        projection = proj

        val thread = HandlerThread("sight-capture").also { it.start() }
        capThread = thread
        val ch = Handler(thread.looper)
        capHandler = ch

        // Android 14+: callback wajib didaftarkan sebelum createVirtualDisplay.
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                handler.post { stopSelf() }
            }
        }, ch)

        val (w, h) = realSize()
        screenW = w
        screenH = h
        val cw = even(w * CAPTURE_SCALE)
        val chh = even(h * CAPTURE_SCALE)
        val r = ImageReader.newInstance(cw, chh, PixelFormat.RGBA_8888, 2)
        r.setOnImageAvailableListener({ onFrame(it) }, ch)
        reader = r
        vDisplay = proj.createVirtualDisplay(
            "wtm-sight", cw, chh, resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, ch
        )
    }

    /** Putar layar: ubah ukuran VirtualDisplay yang sama (createVirtualDisplay hanya boleh sekali per izin di Android 14+). */
    private fun resizeCapture() {
        val vd = vDisplay ?: return
        val ch = capHandler ?: return
        val (w, h) = realSize()
        screenW = w
        screenH = h
        val cw = even(w * CAPTURE_SCALE)
        val chh = even(h * CAPTURE_SCALE)
        val nr = ImageReader.newInstance(cw, chh, PixelFormat.RGBA_8888, 2)
        nr.setOnImageAvailableListener({ onFrame(it) }, ch)
        vd.resize(cw, chh, resources.displayMetrics.densityDpi)
        vd.surface = nr.surface
        reader?.close()
        reader = nr
        baseline = -1f
    }

    private fun updateRoiRect() {
        val b = roiBtn ?: return
        val p = b.params
        roiL = p.x + b.margin
        roiT = p.y + b.margin
        roiR = p.x + p.width - b.margin
        roiB = p.y + p.height - b.margin
    }

    /** Berjalan di thread capture. Hanya membaca piksel di dalam ROI. */
    private fun onFrame(r: ImageReader) {
        val img = try { r.acquireLatestImage() } catch (_: Exception) { null } ?: return
        try {
            val now = SystemClock.uptimeMillis()
            if (now - lastFrameAt < FRAME_GAP_MS) return
            lastFrameAt = now
            if (moveMode()) return

            val sx = img.width.toFloat() / screenW
            val sy = img.height.toFloat() / screenH
            val x0 = (roiL * sx).toInt().coerceIn(0, img.width - 1)
            val x1 = (roiR * sx).toInt().coerceIn(x0 + 1, img.width)
            val y0 = (roiT * sy).toInt().coerceIn(0, img.height - 1)
            val y1 = (roiB * sy).toInt().coerceIn(y0 + 1, img.height)

            val plane = img.planes[0]
            val buf = plane.buffer
            val rowStride = plane.rowStride
            val pixStride = plane.pixelStride
            java.util.Arrays.fill(hist, 0)
            var count = 0
            var y = y0
            while (y < y1) {
                var x = x0
                while (x < x1) {
                    val i = y * rowStride + x * pixStride
                    val rr = buf.get(i).toInt() and 0xFF
                    val gg = buf.get(i + 1).toInt() and 0xFF
                    val bb = buf.get(i + 2).toInt() and 0xFF
                    hist[(rr * 77 + gg * 150 + bb * 29) shr 8]++
                    count++
                    x += 2
                }
                y += 2
            }
            if (count == 0) return

            // Fitur: rata-rata kecerahan 15% piksel paling terang (= garis outline putih tombol).
            val take = (count * 0.15f).toInt().coerceAtLeast(1)
            var left = take
            var sum = 0L
            var level = 255
            while (level >= 0 && left > 0) {
                val n = minOf(hist[level], left)
                sum += n.toLong() * level
                left -= n
                level--
            }
            evaluate(sum.toFloat() / take, now)
        } catch (_: Exception) {
        } finally {
            img.close()
        }
    }

    private fun evaluate(f: Float, now: Long) {
        if (baseline < 0f) baseline = f
        val sens = prefs.getInt("sens", 15).coerceIn(3, 80) / 100f
        val threshold = baseline * sens
        val drop = baseline - f
        if (!pressed) {
            if (drop >= threshold && baseline > MIN_BASELINE) {
                pressed = true
                pressedSince = now
                handler.post { onPressChanged(true) }
            } else {
                // Baseline naik cepat, turun pelan, dan hanya belajar saat tombol dalam keadaan lepas.
                baseline = if (f > baseline) f else baseline * 0.97f + f * 0.03f
            }
        } else if (drop < threshold * 0.5f || now - pressedSince > MAX_PRESS_MS) {
            if (now - pressedSince > MAX_PRESS_MS) baseline = f
            pressed = false
            handler.post { onPressChanged(false) }
        }
    }

    private fun onPressChanged(on: Boolean) {
        roiBtn?.view?.setColorFilter(if (on) COLOR_PRESSED else COLOR_IDLE)
        if (prefs.getBoolean("hold_mode", false)) {
            prefs.edit().putBoolean("visible", on).apply()
        } else if (on) {
            toggleOverlay()
        }
    }

    private fun stopCapture() {
        runCatching { reader?.setOnImageAvailableListener(null, null) }
        runCatching { vDisplay?.release() }
        runCatching { reader?.close() }
        runCatching { projection?.stop() }
        runCatching { capThread?.quitSafely() }
        vDisplay = null
        reader = null
        projection = null
        capThread = null
        capHandler = null
    }

    // ------------------------------------------------------------------ pengaturan

    private fun applySettings() {
        if (!overlaysReady) return
        try {
            applyButtons()
            applyImage()
        } catch (_: Exception) {
        }
    }

    private fun applyButtons() {
        val (sw, sh) = realSize()
        val editing = moveMode()
        for (b in buttons) {
            val p = b.params
            val w = dp(prefs.getInt("${b.key}_w", b.defW).coerceIn(MIN_DP, MAX_DP)) + 2 * b.margin
            val h = dp(prefs.getInt("${b.key}_h", b.defH).coerceIn(MIN_DP, MAX_DP)) + 2 * b.margin
            var changed = false
            if (!b.dragging) {
                val x = prefs.getInt(posKey(b, "x"), b.defX).coerceIn(0, (sw - w).coerceAtLeast(0))
                val y = prefs.getInt(posKey(b, "y"), b.defY).coerceIn(0, (sh - h).coerceAtLeast(0))
                if (p.width != w || p.height != h || p.x != x || p.y != y) {
                    p.width = w; p.height = h; p.x = x; p.y = y
                    changed = true
                }
            }
            // ROI hanya bisa disentuh saat mode atur posisi; di luar itu tembus sentuh (alpha jendela <= 0.8).
            val touchable = b.isZoom || editing
            val newFlags = if (touchable) p.flags and LP.FLAG_NOT_TOUCHABLE.inv() else p.flags or LP.FLAG_NOT_TOUCHABLE
            val newAlpha = if (touchable) 1f else PASS_THROUGH_ALPHA
            if (newFlags != p.flags || newAlpha != p.alpha) {
                p.flags = newFlags
                p.alpha = newAlpha
                changed = true
            }
            b.view.alpha = if (editing) 1f else prefs.getInt("${b.key}_alpha", b.defAlpha).coerceIn(0, 100) / 100f
            if (changed) runCatching { windowManager.updateViewLayout(b.view, p) }
        }
        updateRoiRect()
    }

    private fun applyImage() {
        val imageUri = prefs.getString("uri", null)
        if (imageUri.isNullOrBlank()) {
            loadedUri = null
            imageView.setImageDrawable(null)
            imageView.visibility = View.GONE
            return
        }
        if (imageUri != loadedUri) loadImage(imageUri)

        if (!zoomActive) {
            val base = prefs.getInt("scale", 100).coerceIn(20, 300) / 100f
            val zoom = prefs.getInt("zoom", 100).coerceIn(100, 200) / 100f
            imageView.scaleX = base * zoom
            imageView.scaleY = base * zoom
        }
        imageView.alpha = prefs.getInt("alpha", 100).coerceIn(5, 100) / 100f
        imageView.translationX = prefs.getInt("offset_x", 0).coerceIn(-1000, 1000).toFloat()
        imageView.translationY = prefs.getInt("offset_y", 0).coerceIn(-1000, 1000).toFloat()
        imageView.visibility = if (prefs.getBoolean("visible", false)) View.VISIBLE else View.GONE
    }

    private fun loadImage(uriString: String) {
        loadedUri = uriString
        Thread {
            val bmp = try { decode(Uri.parse(uriString)) } catch (_: Throwable) { null }
            handler.post {
                if (loadedUri == uriString && overlaysReady) {
                    if (bmp != null) imageView.setImageBitmap(bmp) else imageView.setImageDrawable(null)
                }
            }
        }.start()
    }

    private fun decode(uri: Uri): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val dm = resources.displayMetrics
        val limit = maxOf(dm.widthPixels, dm.heightPixels) * 2
        var sample = 1
        while (bounds.outWidth / sample > limit || bounds.outHeight / sample > limit) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        runCatching { resizeCapture() }
        applySettings()
    }

    override fun onDestroy() {
        prefs.edit().putBoolean("running", false).apply()
        runCatching { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
        handler.removeCallbacksAndMessages(null)
        zoomActive = false
        stopCapture()
        if (overlaysReady) {
            buttons.forEach { b -> runCatching { windowManager.removeView(b.view) } }
            runCatching { windowManager.removeView(imageView) }
            overlaysReady = false
        }
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "com.example.overlaybutton.STOP"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"

        private const val CHANNEL_ID = "wtm_sight"
        private const val NOTIF_ID = 17
        private const val PASS_THROUGH_ALPHA = 0.8f   // batas Android 12+ agar sentuhan tembus overlay
        private const val CAPTURE_SCALE = 0.5f        // tangkap layar setengah resolusi supaya ringan
        private const val FRAME_GAP_MS = 33L          // ~30x per detik
        private const val MAX_PRESS_MS = 15_000L
        private const val MIN_BASELINE = 40f
        private const val FRAME_MS = 16L
        private const val ZOOM_RATE = 0.7f
        private const val DEADZONE = 0.04f
        private const val MIN_DP = 16
        private const val MAX_DP = 300
        private const val MARK_DP = 4
        private val COLOR_IDLE = 0xFF00E676.toInt()
        private val COLOR_PRESSED = 0xFFFF1744.toInt()
    }
}
