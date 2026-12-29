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
    private lateinit var tvKeyStatus: TextView
    private lateinit var btnCapture: Button
    private lateinit var btnTestKey: Button
    private lateinit var etApiKeys: EditText
    private lateinit var etPackage: EditText
    private lateinit var etLoadWait: EditText
    private lateinit var cbTurbo: CheckBox
    private lateinit var cbAutoRestart: CheckBox

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        tvKeyStatus = findViewById(R.id.tvKeyStatus)
        btnCapture = findViewById(R.id.btnCapture)
        btnTestKey = findViewById(R.id.btnTestKey)
        etApiKeys = findViewById(R.id.etApiKeys)
        etPackage = findViewById(R.id.etPackage)
        etLoadWait = findViewById(R.id.etLoadWait)
        cbTurbo = findViewById(R.id.cbTurbo)
        cbAutoRestart = findViewById(R.id.cbAutoRestart)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            btnCapture.visibility = View.GONE
        }

        val prefs = getSharedPreferences("bot_prefs", Context.MODE_PRIVATE)
        etApiKeys.setText(prefs.getString("gemini_keys", ""))
        etPackage.setText(prefs.getString("pkg", "in.playsimple.wordsearch"))
        etLoadWait.setText(prefs.getInt("load_wait", 5).toString())
        cbTurbo.isChecked = prefs.getBoolean("turbo_mode", true)
        cbAutoRestart.isChecked = prefs.getBoolean("auto_restart", true)

        findViewById<Button>(R.id.btnAccessibility).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        btnCapture.setOnClickListener {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            @Suppress("DEPRECATION")
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
        }

        findViewById<Button>(R.id.btnSave).setOnClickListener {
            val rawKeys = etApiKeys.text.toString().trim()
            val pkg = etPackage.text.toString().trim().ifEmpty { "in.playsimple.wordsearch" }
            val wait = etLoadWait.text.toString().toIntOrNull()?.coerceIn(2, 20) ?: 5
            prefs.edit()
                .putString("gemini_keys", rawKeys)
                .putString("pkg", pkg)
                .putInt("load_wait", wait)
                .putBoolean("turbo_mode", cbTurbo.isChecked)
                .putBoolean("auto_restart", cbAutoRestart.isChecked)
                .apply()
            updateStatus()
            val count = GeminiClient.parseKeys(rawKeys).size
            Toast.makeText(this, "Saved! ($count valid Gemini key)", Toast.LENGTH_SHORT).show()
        }

        btnTestKey.setOnClickListener {
            val rawKeys = etApiKeys.text.toString().trim()
            btnTestKey.isEnabled = false
            btnTestKey.text = "Testing..."
            Thread {
                val msg = GeminiClient.testFirstKeySync(rawKeys)
                runOnUiThread {
                    btnTestKey.isEnabled = true
                    btnTestKey.text = "Test Key"
                    tvKeyStatus.text = msg.lineSequence().firstOrNull() ?: msg
                    if (msg.startsWith("Key OK") || msg.startsWith("Key valid")) {
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    } else {
                        val tv = TextView(this).apply {
                            text = msg
                            setPadding(48, 32, 48, 16)
                            setTextIsSelectable(true)
                            textSize = 13f
                        }
                        androidx.appcompat.app.AlertDialog.Builder(this)
                            .setTitle("Test Key Error Details")
                            .setView(tv)
                            .setPositiveButton("OK", null)
                            .show()
                    }
                }
            }.start()
        }

        findViewById<Button>(R.id.btnLaunchGame).setOnClickListener {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R && !ScreenCaptureService.isReady) {
                Toast.makeText(this, "Pehle Step 2 (Screen Capture) allow karein!", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (GeminiClient.getKeys(this).isEmpty()) {
                Toast.makeText(this, "Pehle Gemini API key paste karke Save karein!", Toast.LENGTH_LONG).show()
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
        val keyCount = GeminiClient.getKeys(this).size

        tvKeyStatus.text = if (keyCount > 0) {
            "Gemini Keys: $keyCount valid key(s) ready"
        } else {
            "Gemini Keys: 0 saved (AIza... ya AQ.... key daalein)"
        }

        if (accOn && capOn && keyCount > 0) {
            tvStatus.text = "Status: READY (Sab ON hai)"
            tvStatus.setTextColor(Color.parseColor("#059669"))
        } else if (!accOn && !capOn) {
            tvStatus.text = "Status: Accessibility & Screen Capture OFF"
            tvStatus.setTextColor(Color.parseColor("#DC2626"))
        } else if (!accOn) {
            tvStatus.text = "Status: Accessibility OFF (Step 1 ON karein)"
            tvStatus.setTextColor(Color.parseColor("#DC2626"))
        } else if (!capOn) {
            tvStatus.text = "Status: Screen Capture OFF (Step 2 ON karein)"
            tvStatus.setTextColor(Color.parseColor("#D97706"))
        } else {
            tvStatus.text = "Status: Gemini API Key missing"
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
