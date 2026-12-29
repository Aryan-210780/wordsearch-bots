package com.autobot.wordsearch

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var etPackage: EditText
    private lateinit var etLoadWait: EditText
    private lateinit var etSwipeMs: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        etPackage = findViewById(R.id.etPackage)
        etLoadWait = findViewById(R.id.etLoadWait)
        etSwipeMs = findViewById(R.id.etSwipeMs)

        val prefs = getSharedPreferences("bot_prefs", Context.MODE_PRIVATE)
        etPackage.setText(prefs.getString("pkg", "com.playsimple.wordsearch"))
        etLoadWait.setText(prefs.getInt("load_wait", 6).toString())
        etSwipeMs.setText(prefs.getInt("swipe_ms", 320).toString())

        findViewById<Button>(R.id.btnAccessibility).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        findViewById<Button>(R.id.btnSave).setOnClickListener {
            val pkg = etPackage.text.toString().trim().ifEmpty { "com.playsimple.wordsearch" }
            val wait = etLoadWait.text.toString().toIntOrNull()?.coerceIn(2, 20) ?: 6
            val swipe = etSwipeMs.text.toString().toIntOrNull()?.coerceIn(150, 800) ?: 320
            prefs.edit()
                .putString("pkg", pkg)
                .putInt("load_wait", wait)
                .putInt("swipe_ms", swipe)
                .apply()
            Toast.makeText(this, "Settings saved!", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.btnLaunchGame).setOnClickListener {
            val pkg = etPackage.text.toString().trim().ifEmpty { "com.playsimple.wordsearch" }
            val intent = packageManager.getLaunchIntentForPackage(pkg)
            if (intent != null) {
                startActivity(intent)
            } else {
                Toast.makeText(this, "Game install nahi mila: $pkg", Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (isAccessibilityEnabled()) {
            tvStatus.text = "Status: Accessibility ON (Ready)"
            tvStatus.setTextColor(Color.parseColor("#059669"))
        } else {
            tvStatus.text = "Status: Accessibility OFF"
            tvStatus.setTextColor(Color.parseColor("#DC2626"))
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
