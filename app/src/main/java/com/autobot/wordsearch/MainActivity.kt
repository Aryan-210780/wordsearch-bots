package com.autobot.wordsearch

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    companion object {
        private const val REQ_CAPTURE = 5001
    }

    private lateinit var tvStatus: TextView
    private lateinit var tvDictStatus: TextView
    private lateinit var btnCapture: Button
    private lateinit var etPackage: EditText
    private lateinit var etLoadWait: EditText
    private lateinit var etSwipeMs: EditText
    private lateinit var cbTurbo: CheckBox
    private lateinit var cbAutoSweep: CheckBox

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        tvDictStatus = findViewById(R.id.tvDictStatus)
        btnCapture = findViewById(R.id.btnCapture)
        etPackage = findViewById(R.id.etPackage)
        etLoadWait = findViewById(R.id.etLoadWait)
        etSwipeMs = findViewById(R.id.etSwipeMs)
        cbTurbo = findViewById(R.id.cbTurbo)
        cbAutoSweep = findViewById(R.id.cbAutoSweep)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            btnCapture.visibility = View.GONE
        }

        DictionaryManager.init(this) {
            runOnUiThread {
                val count = DictionaryManager.wordCount()
                tvDictStatus.text = if (count > 0) {
                    "Dictionary: %,d words ready (Offline)".format(count)
                } else {
                    "Dictionary: Not bundled (fallback mode)"
                }
            }
        }

        val prefs = getSharedPreferences("bot_prefs", Context.MODE_PRIVATE)
        etPackage.setText(prefs.getString("pkg", "in.playsimple.wordsearch"))
        etLoadWait.setText(prefs.getInt("load_wait", 5).toString())
        etSwipeMs.setText(prefs.getInt("swipe_ms", 200).toString())
        cbTurbo.isChecked = prefs.getBoolean("turbo_mode", true)
        cbAutoSweep.isChecked = prefs.getBoolean("auto_sweep", true)

        findViewById<Button>(R.id.btnAccessibility).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        btnCapture.setOnClickListener {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            @Suppress("DEPRECATION")
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
        }

        findViewById<Button>(R.id.btnSave).setOnClickListener {
            val pkg = etPackage.text.toString().trim().ifEmpty { "in.playsimple.wordsearch" }
            val wait = etLoadWait.text.toString().toIntOrNull()?.coerceIn(2, 20) ?: 5
            val swipe = etSwipeMs.text.toString().toIntOrNull()?.coerceIn(100, 800) ?: 200
            prefs.edit()
                .putString("pkg", pkg)
                .putInt("load_wait", wait)
                .putInt("swipe_ms", swipe)
                .putBoolean("turbo_mode", cbTurbo.isChecked)
                .putBoolean("auto_sweep", cbAutoSweep.isChecked)
                .apply()
            Toast.makeText(this, "Settings saved!", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.btnLaunchGame).setOnClickListener {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R && !ScreenCaptureService.isReady) {
                Toast.makeText(this, "Pehle Step 2 (Screen Capture) allow karein!", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val pkg = etPackage.text.toString().trim().ifEmpty { "in.playsimple.wordsearch" }
            val intent = packageManager.getLaunchIntentForPackage(pkg)
            if (intent != null) {
                startActivity(intent)
            } else {
                Toast.makeText(this, "Game install nahi mila: $pkg", Toast.LENGTH_LONG).show()
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CAPTURE) {
            if (resultCode == Activity.RESULT_OK && data != null) {
                val svc = Intent(this, ScreenCaptureService::class.java).apply {
                    putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, resultCode)
                    putExtra(ScreenCaptureService.EXTRA_DATA, data)
                }
                ContextCompat.startForegroundService(this, svc)
                Toast.makeText(this, "Screen Capture ON!", Toast.LENGTH_SHORT).show()
                updateStatus()
            } else {
                Toast.makeText(this, "Screen Capture permission deny ho gayi.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updateStatus()
    }

    private fun updateStatus() {
        val accOn = isAccessibilityEnabled()
        val needCap = Build.VERSION.SDK_INT < Build.VERSION_CODES.R
        val capOn = !needCap || ScreenCaptureService.isReady

        if (accOn && capOn) {
            tvStatus.text = "Status: READY (Sab ON hai)"
            tvStatus.setTextColor(Color.parseColor("#059669"))
        } else if (!accOn && !capOn) {
            tvStatus.text = "Status: Accessibility & Screen Capture OFF"
            tvStatus.setTextColor(Color.parseColor("#DC2626"))
        } else if (!accOn) {
            tvStatus.text = "Status: Accessibility OFF (Step 1 ON karein)"
            tvStatus.setTextColor(Color.parseColor("#DC2626"))
        } else {
            tvStatus.text = "Status: Screen Capture OFF (Step 2 ON karein)"
            tvStatus.setTextColor(Color.parseColor("#D97706"))
        }
    }

    private fun isAccessibilityEnabled(): Boolean {
        val expected = "${packageName}/${BotAccessibilityService::class.java.canonicalName}"
        val enabled = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val splitter = TextUtils.SimpleStringSplitter(':')
        splitter.setString(enabled)
        while (splitter.hasNext()) {
            if (splitter.next().equals(expected, ignoreCase = true)) return true
        }
        return false
    }
}
