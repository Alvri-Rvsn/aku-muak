package com.example.overlaybutton

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Path
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import android.view.HapticFeedbackConstants
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.WindowManager.LayoutParams as LP
import android.view.accessibility.AccessibilityEvent
import android.widget.ImageView
import kotlin.math.hypot

class OverlayService : AccessibilityService() {

    private lateinit var wm: WindowManager
    private lateinit var imageView: ImageView
    private val handler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("cfg", Context.MODE_PRIVATE) }
    private var scale = 1f
    @Volatile private var busy = false
    private val views = mutableListOf<View>()

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "uri") loadImage()
    }

    override fun onServiceConnected() {
        wm = getSystemService(WINDOW_SERVICE) as WindowManager

        // Jendela gambar: tidak bisa disentuh, jadi semua sentuhan tembus
        imageView = ImageView(this).apply {
            visibility = View.GONE
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        wm.addView(
            imageView,
            LP(
                LP.MATCH_PARENT, LP.MATCH_PARENT, LP.TYPE_ACCESSIBILITY_OVERLAY,
                LP.FLAG_NOT_FOCUSABLE or LP.FLAG_NOT_TOUCHABLE or LP.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            )
        )
        views += imageView
        loadImage()
        prefs.registerOnSharedPreferenceChangeListener(prefListener)

        // Tombol 1: tap = tampil/sembunyi gambar
        createButton("toggle", 100, 400, R.drawable.ic_button,
            onTap = {
                imageView.visibility =
                    if (imageView.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            },
            onSlide = null)

        // Tombol 2: tap-geser naik/turun = zoom halus
        createButton("zoom", 100, 700, R.drawable.ic_button,
            onTap = {},
            onSlide = { dy ->
                scale = (scale + dy * 0.005f).coerceIn(0.3f, 6f)
                imageView.scaleX = scale
                imageView.scaleY = scale
            })
    }

    private fun loadImage() {
        val s = prefs.getString("uri", null) ?: return
        try { imageView.setImageURI(Uri.parse(s)) } catch (_: Exception) {}
    }

    private fun createButton(
        key: String, defX: Int, defY: Int, res: Int,
        onTap: () -> Unit, onSlide: ((Float) -> Unit)?
    ) {
        val size = (56 * resources.displayMetrics.density).toInt()
        val view = ImageView(this).apply { setImageResource(res) }
        val p = LP(
            size, size, LP.TYPE_ACCESSIBILITY_OVERLAY,
            LP.FLAG_NOT_FOCUSABLE or LP.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.getInt("${key}_x", defX)
            y = prefs.getInt("${key}_y", defY)
        }

        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0
        var lastY = 0f; var moved = false; var dragMode = false
        val slop = 16 * resources.displayMetrics.density
        var lastTap = 0L

        val longPress = Runnable {
            if (!moved) {
                dragMode = true
                view.alpha = 0.6f
                view.scaleX = 1.3f
                view.scaleY = 1.3f
                view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                Toast.makeText(this, "Mode pindah: geser tombolnya", Toast.LENGTH_SHORT).show()
            }
        }

        view.setOnTouchListener { _, e ->
            if (busy) return@setOnTouchListener true
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY
                    startX = p.x; startY = p.y
                    moved = false; dragMode = false
                    handler.postDelayed(longPress, 3000)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (dragMode) {
                        p.x = startX + dx.toInt()
                        p.y = startY + dy.toInt()
                        wm.updateViewLayout(view, p)
                    } else if (onSlide != null) {
                        if (!moved && hypot(dx, dy) > slop) {
                            moved = true
                            handler.removeCallbacks(longPress)
                            lastY = e.rawY
                        } else if (moved) {
                            onSlide(lastY - e.rawY) // geser ke atas = zoom in
                            lastY = e.rawY
                        }
                    } else if (!moved && hypot(dx, dy) > slop) {
                        moved = true
                        handler.removeCallbacks(longPress)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(longPress)
                    if (dragMode) {
                        dragMode = false
                        view.alpha = 1f
                        view.scaleX = 1f
                        view.scaleY = 1f
                        prefs.edit().putInt("${key}_x", p.x).putInt("${key}_y", p.y).apply()
                    } else if (!moved && e.action == MotionEvent.ACTION_UP) {
                        val now = SystemClock.uptimeMillis()
                        if (now - lastTap > 400) {
                            lastTap = now
                            onTap()
                            forwardTap(view, p, size)
                        }
                    }
                }
            }
            true
        }
        wm.addView(view, p)
        views += view
    }

    // Teruskan tap ke aplikasi di belakang tombol
    private fun forwardTap(view: View, p: LP, size: Int) {
        busy = true
        p.flags = p.flags or LP.FLAG_NOT_TOUCHABLE
        try { wm.updateViewLayout(view, p) } catch (_: Exception) {}
        val path = Path().apply { moveTo(p.x + size / 2f, p.y + size / 2f) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 50))
            .build()
        var restored = false
        val restore = {
            if (!restored) {
                restored = true
                p.flags = p.flags and LP.FLAG_NOT_TOUCHABLE.inv()
                try { wm.updateViewLayout(view, p) } catch (_: Exception) {}
                handler.postDelayed({ busy = false }, 100)
            }
        }
        handler.postDelayed({
            val ok = dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) = restore()
                override fun onCancelled(g: GestureDescription?) = restore()
            }, null)
            if (!ok) restore()
        }, 120)
        handler.postDelayed({ restore() }, 800) // pengaman
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onDestroy() {
        prefs.unregisterOnSharedPreferenceChangeListener(prefListener)
        views.forEach { try { wm.removeView(it) } catch (_: Exception) {} }
        super.onDestroy()
    }
}
