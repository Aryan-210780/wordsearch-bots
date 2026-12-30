package com.autobot.wordsearch

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    companion object {
        private const val REQ_CAPTURE = 5001
    }

    private lateinit var tvStatus: TextView
    private lateinit var tvKeyStatus: TextView
    private lateinit var tvOrModelsStatus: TextView
    private lateinit var btnCapture: Button
    private lateinit var btnTestKey: Button
    private lateinit var btnTestOr: Button
    private lateinit var btnFetchModels: Button
    private lateinit var rgProvider: RadioGroup
    private lateinit var rbAutoGem: RadioButton
    private lateinit var rbAutoOr: RadioButton
    private lateinit var rbGeminiOnly: RadioButton
    private lateinit var rbOrOnly: RadioButton
    private lateinit var etApiKeys: EditText
    private lateinit var etOrKeys: EditText
    private lateinit var etOrModel: EditText
    private lateinit var etOrModelSmart: EditText
    private lateinit var cbOrVision: CheckBox
    private lateinit var cbOrFree: CheckBox
    private lateinit var etPackage: EditText
    private lateinit var etLoadWait: EditText
    private lateinit var cbOfflineOnly: CheckBox
    private lateinit var cbTurbo: CheckBox
    private lateinit var cbAutoRestart: CheckBox

    private var fetchedModels: List<OrModel> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        DictionaryEngine.preloadAsync(this)

        tvStatus = findViewById(R.id.tvStatus)
        tvKeyStatus = findViewById(R.id.tvKeyStatus)
        tvOrModelsStatus = findViewById(R.id.tvOrModelsStatus)
        btnCapture = findViewById(R.id.btnCapture)
        btnTestKey = findViewById(R.id.btnTestKey)
        btnTestOr = findViewById(R.id.btnTestOr)
        btnFetchModels = findViewById(R.id.btnFetchModels)
        rgProvider = findViewById(R.id.rgProvider)
        rbAutoGem = findViewById(R.id.rbAutoGem)
        rbAutoOr = findViewById(R.id.rbAutoOr)
        rbGeminiOnly = findViewById(R.id.rbGeminiOnly)
        rbOrOnly = findViewById(R.id.rbOrOnly)
        etApiKeys = findViewById(R.id.etApiKeys)
        etOrKeys = findViewById(R.id.etOrKeys)
        etOrModel = findViewById(R.id.etOrModel)
        etOrModelSmart = findViewById(R.id.etOrModelSmart)
        cbOrVision = findViewById(R.id.cbOrVision)
        cbOrFree = findViewById(R.id.cbOrFree)
        etPackage = findViewById(R.id.etPackage)
        etLoadWait = findViewById(R.id.etLoadWait)
        cbOfflineOnly = findViewById(R.id.cbOfflineOnly)
        cbTurbo = findViewById(R.id.cbTurbo)
        cbAutoRestart = findViewById(R.id.cbAutoRestart)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            btnCapture.visibility = View.GONE
        }

        val prefs = getSharedPreferences("bot_prefs", Context.MODE_PRIVATE)
        when (prefs.getString("ai_provider", "auto_gem")) {
            "auto_or" -> rbAutoOr.isChecked = true
            "gemini" -> rbGeminiOnly.isChecked = true
            "openrouter" -> rbOrOnly.isChecked = true
            else -> rbAutoGem.isChecked = true
        }
        etApiKeys.setText(prefs.getString("gemini_keys", ""))
        etOrKeys.setText(prefs.getString("openrouter_keys", ""))
        etOrModel.setText(prefs.getString("openrouter_model", ""))
        etOrModelSmart.setText(prefs.getString("openrouter_model_smart", ""))
        cbOrVision.isChecked = prefs.getBoolean("or_vision_only", true)
        cbOrFree.isChecked = prefs.getBoolean("or_free_only", true)
        etPackage.setText(prefs.getString("pkg", "in.playsimple.wordsearch"))
        etLoadWait.setText(prefs.getInt("load_wait", 5).toString())
        cbOfflineOnly.isChecked = prefs.getBoolean("offline_only", true)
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
            val provider = when (rgProvider.checkedRadioButtonId) {
                R.id.rbAutoOr -> "auto_or"
                R.id.rbGeminiOnly -> "gemini"
                R.id.rbOrOnly -> "openrouter"
                else -> "auto_gem"
            }
            val rawGem = etApiKeys.text.toString().trim()
            val rawOr = etOrKeys.text.toString().trim()
            val orModel = etOrModel.text.toString().trim()
            val orModelSmart = etOrModelSmart.text.toString().trim()
            val pkg = etPackage.text.toString().trim().ifEmpty { "in.playsimple.wordsearch" }
            val wait = etLoadWait.text.toString().toIntOrNull()?.coerceIn(2, 20) ?: 5

            prefs.edit()
                .putString("ai_provider", provider)
                .putString("gemini_keys", rawGem)
                .putString("openrouter_keys", rawOr)
                .putString("openrouter_model", orModel)
                .putString("openrouter_model_smart", orModelSmart)
                .putBoolean("or_vision_only", cbOrVision.isChecked)
                .putBoolean("or_free_only", cbOrFree.isChecked)
                .putString("pkg", pkg)
                .putInt("load_wait", wait)
                .putBoolean("offline_only", cbOfflineOnly.isChecked)
                .putBoolean("turbo_mode", cbTurbo.isChecked)
                .putBoolean("auto_restart", cbAutoRestart.isChecked)
                .apply()

            updateStatus()
            val gCount = GeminiClient.parseKeys(rawGem).size
            val oCount = OpenRouterClient.parseKeys(rawOr).size
            Toast.makeText(this, "Saved! Gemini: $gCount | OpenRouter: $oCount", Toast.LENGTH_SHORT).show()
        }

        btnTestKey.setOnClickListener {
            val rawKeys = etApiKeys.text.toString().trim()
            btnTestKey.isEnabled = false
            btnTestKey.text = "Testing..."
            Thread {
                val msg = GeminiClient.testFirstKeySync(rawKeys)
                runOnUiThread {
                    btnTestKey.isEnabled = true
                    btnTestKey.text = "Test Gemini Key"
                    showTestResult("Gemini Test", msg)
                }
            }.start()
        }

        btnTestOr.setOnClickListener {
            val rawKeys = etOrKeys.text.toString().trim()
            val model = etOrModel.text.toString().trim()
            btnTestOr.isEnabled = false
            btnTestOr.text = "Testing..."
            Thread {
                val msg = OpenRouterClient.testFirstKeySync(rawKeys, model)
                runOnUiThread {
                    btnTestOr.isEnabled = true
                    btnTestOr.text = "Test OpenRouter"
                    showTestResult("OpenRouter Test", msg)
                }
            }.start()
        }

        btnFetchModels.setOnClickListener {
            fetchModels(openPickerFor = null)
        }

        findViewById<Button>(R.id.btnPickModel).setOnClickListener {
            if (fetchedModels.isNotEmpty()) {
                showModelPicker(etOrModel, "Select Primary Model")
            } else {
                fetchModels(openPickerFor = etOrModel)
            }
        }

        findViewById<Button>(R.id.btnPickModelSmart).setOnClickListener {
            if (fetchedModels.isNotEmpty()) {
                showModelPicker(etOrModelSmart, "Select Retry / Smart Model")
            } else {
                fetchModels(openPickerFor = etOrModelSmart)
            }
        }

        findViewById<Button>(R.id.btnLaunchGame).setOnClickListener {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R && !ScreenCaptureService.isReady) {
                Toast.makeText(this, "Pehle Step 2 (Screen Capture) allow karein!", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!AiRouter.hasConfiguredKeys(this)) {
                Toast.makeText(this, "No AI key — Offline Dictionary Mode me start ho raha hai!", Toast.LENGTH_SHORT).show()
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

    private fun fetchModels(openPickerFor: EditText?) {
        val rawKeys = etOrKeys.text.toString().trim()
        val visionOnly = cbOrVision.isChecked
        val freeOnly = cbOrFree.isChecked
        btnFetchModels.isEnabled = false
        btnFetchModels.text = "Loading..."
        tvOrModelsStatus.text = "OpenRouter se models load ho rahe hain..."

        Thread {
            val (models, err) = OpenRouterClient.fetchModelsSync(rawKeys, visionOnly, freeOnly)
            runOnUiThread {
                btnFetchModels.isEnabled = true
                btnFetchModels.text = "Fetch Models"
                if (err != null) {
                    tvOrModelsStatus.text = "Fetch error: $err"
                    Toast.makeText(this, "Error: $err", Toast.LENGTH_LONG).show()
                } else {
                    fetchedModels = models
                    tvOrModelsStatus.text = "Loaded ${models.size} model(s). Select button dabakar choose karo."
                    if (openPickerFor != null && models.isNotEmpty()) {
                        val title = if (openPickerFor === etOrModel) "Select Primary Model" else "Select Retry / Smart Model"
                        showModelPicker(openPickerFor, title)
                    } else if (models.isEmpty()) {
                        Toast.makeText(this, "Is filter me koi model nahi mila. Free Only uncheck karke try karo.", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }.start()
    }

    private fun showModelPicker(targetField: EditText, title: String) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 20, 32, 12)
        }
        val searchBox = EditText(this).apply {
            hint = "Search model (e.g. gemma, qwen, gemini, llama)..."
            isSingleLine = true
            textSize = 13f
        }
        val listView = ListView(this)
        val filtered = fetchedModels.toMutableList()
        val labels = filtered.map { it.displayLabel() }.toMutableList()
        val adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, labels)
        listView.adapter = adapter

        searchBox.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val q = s?.toString()?.trim()?.lowercase().orEmpty()
                filtered.clear()
                labels.clear()
                for (m in fetchedModels) {
                    if (q.isEmpty() || m.id.lowercase().contains(q) || m.name.lowercase().contains(q)) {
                        filtered.add(m)
                        labels.add(m.displayLabel())
                    }
                }
                adapter.notifyDataSetChanged()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        container.addView(searchBox)
        container.addView(listView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            (resources.displayMetrics.heightPixels * 0.50f).toInt()
        ))

        val dialog = AlertDialog.Builder(this)
            .setTitle("$title (${fetchedModels.size})")
            .setView(container)
            .setNegativeButton("Close", null)
            .create()

        listView.setOnItemClickListener { _, _, position, _ ->
            val picked = filtered.getOrNull(position) ?: return@setOnItemClickListener
            targetField.setText(picked.id)
            Toast.makeText(this, "Selected: ${picked.id}", Toast.LENGTH_SHORT).show()
            dialog.dismiss()
        }

        dialog.show()
    }

    private fun showTestResult(title: String, msg: String) {
        tvKeyStatus.text = msg.lineSequence().firstOrNull() ?: msg
        if (msg.contains("OK!") || msg.startsWith("Key valid")) {
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        } else {
            val tv = TextView(this).apply {
                text = msg
                setPadding(48, 32, 48, 16)
                setTextIsSelectable(true)
                textSize = 13f
            }
            AlertDialog.Builder(this)
                .setTitle(title)
                .setView(tv)
                .setPositiveButton("OK", null)
                .show()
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
        val gemCount = GeminiClient.getKeys(this).size
        val orCount = OpenRouterClient.getKeys(this).size
        val hasKeys = AiRouter.hasConfiguredKeys(this)

        val dictTag = if (DictionaryEngine.isLoaded) "${DictionaryEngine.wordCount / 1000}k words" else "loading..."
        tvKeyStatus.text = "Gemini: $gemCount | OpenRouter: $orCount | Dict: $dictTag"

        if (accOn && capOn) {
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
            tvStatus.text = "Status: Selected provider ki API key missing"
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
