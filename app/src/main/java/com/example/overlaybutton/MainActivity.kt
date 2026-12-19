package com.example.overlaybutton

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {
    private val prefs by lazy { getSharedPreferences("cfg", MODE_PRIVATE) }
    private lateinit var preview: ImageView
    private lateinit var status: TextView
    private val refreshers = mutableListOf<() -> Unit>()

    private val pickImage = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                prefs.edit().putString("uri", uri.toString()).apply()
                preview.setImageURI(uri)
                Toast.makeText(this, "PNG berhasil dipilih", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(this, "Gagal membuka gambar: ${e.localizedMessage}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private val notifPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val projectionLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val data = res.data
        if (res.resultCode == RESULT_OK && data != null) {
            val i = Intent(this, OverlayService::class.java)
                .putExtra(OverlayService.EXTRA_CODE, res.resultCode)
                .putExtra(OverlayService.EXTRA_DATA, data)
            ContextCompat.startForegroundService(this, i)
            Toast.makeText(this, "Overlay dimulai. Buka game-nya.", Toast.LENGTH_SHORT).show()
            updateStatus()
        } else {
            Toast.makeText(this, "Izin rekam layar ditolak", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "WTM Custom Sight"
        val pad = (20 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        setContentView(ScrollView(this).apply { addView(root) })

        root.addView(TextView(this).apply {
            text = "CUSTOM IMAGE OVERLAY"
            textSize = 22f
            setTypeface(null, android.graphics.Typeface.BOLD)
        })
        root.addView(TextView(this).apply {
            text = "Pilih PNG transparan, atur kotak deteksi di atas tombol game, lalu mulai. Gambar hanya ditampilkan secara visual."
            textSize = 14f
            setPadding(0, 8, 0, 16)
        })

        preview = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
            setBackgroundColor(0x22333333)
            setPadding(12, 12, 12, 12)
        }
        root.addView(preview, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, (180 * resources.displayMetrics.density).toInt()
        ))
        root.addView(actionButton("Pilih gambar PNG") { pickImage.launch(arrayOf("image/png", "image/*")) })

        heading(root, "Mulai / berhenti")
        status = TextView(this).apply { textSize = 13f; setPadding(0, 4, 0, 10) }
        root.addView(status)
        root.addView(actionButton("1. Izinkan tampil di atas aplikasi lain") {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        })
        root.addView(actionButton("2. Mulai (izin rekam layar)") { startOverlay() })
        root.addView(actionButton("Berhenti") {
            stopService(Intent(this, OverlayService::class.java))
            Toast.makeText(this, "Overlay dihentikan", Toast.LENGTH_SHORT).show()
            root.postDelayed({ updateStatus() }, 300)
        })
        root.addView(TextView(this).apply {
            text = "Di dialog rekam layar (Android 14+), pilih \"Satu aplikasi\" lalu pilih game-nya. " +
                "Dengan begitu overlay milik aplikasi ini tidak ikut terbaca dan tidak mengganggu deteksi."
            textSize = 12f
            setPadding(0, 8, 0, 4)
        })

        heading(root, "Deteksi tombol game (kotak ROI)")
        addSlider(root, "Lebar kotak", "roi_w", 16, 200, 48, " dp")
        addSlider(root, "Tinggi kotak", "roi_h", 16, 200, 48, " dp")
        addSlider(root, "Sensitivitas: penurunan terang (makin kecil makin peka)", "sens", 3, 80, 15, "%")
        addSlider(root, "Keterlihatan bingkai (0 = sembunyi)", "roi_alpha", 0, 100, 35, "%")
        addSwitch(root, "Mode tahan: overlay tampil selama tombol game ditekan (mati = tampil/sembunyi bergantian)", "hold_mode", false)
        root.addView(TextView(this).apply {
            text = "Bingkai hijau = tombol lepas, merah = terdeteksi ditekan. Pasang kotak tepat menutupi outline putih tombol game."
            textSize = 12f
            setPadding(0, 4, 0, 4)
        })

        heading(root, "Gambar")
        addSlider(root, "Ukuran dasar", "scale", 20, 300, 100, "%")
        addSlider(root, "Zoom (100% - 200%)", "zoom", 100, 200, 100, "%")
        addSlider(root, "Transparansi gambar", "alpha", 5, 100, 100, "%")
        addSlider(root, "Geser horizontal", "offset_x", -1000, 1000, 0, "")
        addSlider(root, "Geser vertikal", "offset_y", -1000, 1000, 0, "")

        heading(root, "Tombol zoom (atas = zoom in, bawah = zoom out)")
        addSlider(root, "Lebar", "zoom_w", 24, 300, 56, " dp")
        addSlider(root, "Tinggi", "zoom_h", 24, 300, 140, " dp")
        addSlider(root, "Keterlihatan (0 = tak terlihat)", "zoom_alpha", 0, 100, 12, "%")

        heading(root, "Posisi")
        addSwitch(root, "Mode atur posisi (kotak ROI & tombol zoom bisa digeser)", "move_mode", false)
        root.addView(TextView(this).apply {
            text = "Tips: tambahkan tile \"Atur tombol\" ke Quick Settings supaya mode atur bisa dinyalakan dari dalam game. " +
                "Posisi tersimpan terpisah untuk layar tegak dan mendatar. Deteksi dijeda selama mode atur menyala."
            textSize = 12f
            setPadding(0, 4, 0, 12)
        })
        root.addView(actionButton("Tampilkan / sembunyikan overlay") {
            val show = !prefs.getBoolean("visible", false)
            prefs.edit().putBoolean("visible", show).apply()
            Toast.makeText(this, if (show) "Overlay diaktifkan" else "Overlay disembunyikan", Toast.LENGTH_SHORT).show()
        })
        root.addView(actionButton("Reset pengaturan") {
            val e = prefs.edit()
            listOf("scale", "zoom", "alpha", "offset_x", "offset_y", "move_mode", "sens", "hold_mode").forEach { e.remove(it) }
            listOf("roi", "zoom").forEach { k ->
                listOf("_w", "_h", "_alpha", "_x_p", "_y_p", "_x_l", "_y_l").forEach { s -> e.remove(k + s) }
            }
            e.apply()
            recreate()
        })

        prefs.getString("uri", null)?.let { runCatching { preview.setImageURI(Uri.parse(it)) } }
        updateStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshers.forEach { it() }
        updateStatus()
    }

    private fun startOverlay() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Izinkan \"tampil di atas aplikasi lain\" dulu (langkah 1)", Toast.LENGTH_LONG).show()
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        projectionLauncher.launch(mpm.createScreenCaptureIntent())
    }

    private fun heading(parent: LinearLayout, text: String) {
        parent.addView(TextView(this).apply {
            this.text = text
            textSize = 16f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(0, 24, 0, 8)
        })
    }

    private fun actionButton(label: String, action: () -> Unit) = Button(this).apply {
        text = label
        setOnClickListener { action() }
    }

    private fun addSwitch(parent: LinearLayout, label: String, key: String, default: Boolean) {
        val sw = Switch(this).apply {
            text = label
            isChecked = prefs.getBoolean(key, default)
            setPadding(0, 12, 0, 12)
            setOnCheckedChangeListener { _, checked -> prefs.edit().putBoolean(key, checked).apply() }
        }
        parent.addView(sw)
        refreshers += { sw.isChecked = prefs.getBoolean(key, default) }
    }

    private fun addSlider(parent: LinearLayout, label: String, key: String, min: Int, max: Int, default: Int, suffix: String) {
        val title = TextView(this).apply { textSize = 14f }
        parent.addView(title)
        val bar = SeekBar(this).apply { this.max = max - min }
        fun show(v: Int) { title.text = "$label: $v$suffix" }
        fun load() {
            val v = prefs.getInt(key, default).coerceIn(min, max)
            bar.progress = v - min
            show(v)
        }
        load()
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val v = progress + min
                show(v)
                if (fromUser) prefs.edit().putInt(key, v).apply()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
        parent.addView(bar)
        refreshers += { load() }
    }

    private fun updateStatus() {
        val hasImage = !prefs.getString("uri", null).isNullOrBlank()
        val visible = prefs.getBoolean("visible", false)
        val running = prefs.getBoolean("running", false)
        status.text = "Izin tampil di atas aplikasi: ${if (Settings.canDrawOverlays(this)) "ya" else "belum"}\n" +
            "Overlay & deteksi: ${if (running) "berjalan" else "berhenti"}\n" +
            "Gambar: ${if (hasImage) "dipilih" else "belum dipilih"}  •  Overlay: ${if (visible) "tampil" else "tersembunyi"}"
    }
}
