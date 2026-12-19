package com.example.overlaybutton

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    private val pickImage =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
                getSharedPreferences("cfg", MODE_PRIVATE)
                    .edit().putString("uri", uri.toString()).apply()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (24 * resources.displayMetrics.density).toInt()
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(TextView(context).apply {
                text = "1. Pilih gambar\n2. Aktifkan layanan \"Overlay Button\" di Aksesibilitas\n\n" +
                        "Tap tombol = tampil/sembunyi gambar\nGeser tombol zoom naik/turun = zoom\n" +
                        "Tahan 3 detik lalu geser = pindah posisi"
            })
            addView(Button(context).apply {
                text = "Pilih gambar"
                setOnClickListener { pickImage.launch(arrayOf("image/*")) }
            })
            addView(Button(context).apply {
                text = "Aktifkan layanan"
                setOnClickListener {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
            })
        })
    }
}
