package com.autobot.wordsearch

import android.content.Context
import android.graphics.Bitmap
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

data class AiPuzzleResponse(
    val words: List<String>,
    val gridRows: List<String>,
    val box: FloatArray? = null // [top, left, bottom, right] normalized 0..1
)

object AiVisionHelper {

    private val cooldowns = ConcurrentHashMap<String, Long>()
    private val GEMINI_MODELS = listOf("gemini-2.5-flash", "gemini-2.0-flash", "gemini-flash-lite-latest")
    private val GROQ_MODELS = listOf("meta-llama/llama-4-scout-17b-16e-instruct")
    private val MISTRAL_MODELS = listOf("pixtral-12b-2409", "mistral-small-latest")
    private val OPENROUTER_MODELS = listOf("google/gemma-3-27b-it:free", "qwen/qwen2.5-vl-32b-instruct:free")

    private const val PROMPT =
        "You are an expert word search solver. Extract this puzzle and return ONLY valid JSON with keys \"w\", \"g\", and \"box\". " +
        "\"w\": array of UNSOLVED target words to find (skip faded/greyed/crossed-out words). " +
        "If the clue box shows PICTURES/ICONS instead of text, output 1 to 4 possible short uppercase English names per icon separated by \"|\" (example: \"APE|GORILLA|MONKEY\"). " +
        "\"g\": array of grid rows, each row an uppercase A-Z string with NO spaces. Every row MUST have the exact same length. Ignore colored highlight bars and read the black letters underneath. " +
        "\"box\": [top, left, bottom, right] bounding box of the letter grid normalized 0 to 1000."

    fun parseKeys(raw: String): List<String> {
        return raw.split(Regex("[\\r\\n,\\s]+"))
            .map { it.trim().replace(Regex("^gsk_", RegexOption.IGNORE_CASE), "gsk_") }
            .filter { it.length > 12 }
            .distinct()
    }

    fun compressToJpeg(src: Bitmap, maxSide: Int = 960, quality: Int = 82): ByteArray {
        val w = src.width
        val h = src.height
        val scale = minOf(1f, maxSide.toFloat() / maxOf(w, h).toFloat())
        val target = if (scale < 0.99f) {
            Bitmap.createScaledBitmap(src, (w * scale).toInt().coerceAtLeast(1), (h * scale).toInt().coerceAtLeast(1), true)
        } else {
            src
        }
        val baos = ByteArrayOutputStream()
        target.compress(Bitmap.CompressFormat.JPEG, quality, baos)
        if (target !== src && !target.isRecycled) target.recycle()
        return baos.toByteArray()
    }

    fun hasAiConfigured(context: Context): Boolean {
        val prefs = context.getSharedPreferences("bot_prefs", Context.MODE_PRIVATE)
        val customUrl = prefs.getString("custom_ai_url", "")?.trim() ?: ""
        if (customUrl.startsWith("http://") || customUrl.startsWith("https://")) return true
        val raw = prefs.getString("ai_keys", "") ?: ""
        return parseKeys(raw).isNotEmpty()
    }

    fun querySync(context: Context, jpegBytes: ByteArray): AiPuzzleResponse? {
        val prefs = context.getSharedPreferences("bot_prefs", Context.MODE_PRIVATE)
        val b64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
        val now = System.currentTimeMillis()

        // 1. Priority: Custom Unlimited Endpoint (Colab / Ollama / Proxy)
        val customUrl = prefs.getString("custom_ai_url", "")?.trim() ?: ""
        if (customUrl.startsWith("http://") || customUrl.startsWith("https://")) {
            val tag = "CUSTOM|$customUrl"
            if ((cooldowns[tag] ?: 0L) <= now) {
                val customModel = prefs.getString("custom_ai_model", "Qwen/Qwen2.5-VL-7B-Instruct")
                    ?.trim().orEmpty().ifEmpty { "default" }
                try {
                    val res = callOpenAICompat(customUrl, "free", customModel, b64, timeoutMs = 25_000)
                    if (res != null && (res.words.isNotEmpty() || res.gridRows.isNotEmpty())) {
                        return res
                    }
                } catch (_: Throwable) {
                    // Brief cooldown so we can fall back to cloud keys if Colab sleeps
                    cooldowns[tag] = System.currentTimeMillis() + 15_000L
                }
            }
        }

        // 2. Multi-Key Cloud Pool (Round-Robin)
        val keys = parseKeys(prefs.getString("ai_keys", "") ?: "")
        if (keys.isEmpty()) return null

        val startIdx = (prefs.getInt("ai_key_idx", 0) % keys.size).coerceAtLeast(0)

        for (offset in keys.indices) {
            val idx = (startIdx + offset) % keys.size
            val key = keys[idx]
            val provider = when {
                key.startsWith("AIza") -> "GEMINI"
                key.startsWith("gsk_") -> "GROQ"
                key.startsWith("sk-or-") -> "OPENROUTER"
                else -> "MISTRAL"
            }
            val models = when (provider) {
                "GEMINI" -> GEMINI_MODELS
                "GROQ" -> GROQ_MODELS
                "OPENROUTER" -> OPENROUTER_MODELS
                else -> MISTRAL_MODELS
            }

            for (model in models) {
                val tag = "$key|$model"
                if ((cooldowns[tag] ?: 0L) > now) continue
                try {
                    val res = if (provider == "GEMINI") {
                        callGemini(key, model, b64)
                    } else {
                        val endpoint = when (provider) {
                            "GROQ" -> "https://api.groq.com/openai/v1/chat/completions"
                            "OPENROUTER" -> "https://openrouter.ai/api/v1/chat/completions"
                            else -> "https://api.mistral.ai/v1/chat/completions"
                        }
                        callOpenAICompat(endpoint, key, model, b64)
                    }
                    if (res != null && (res.words.isNotEmpty() || res.gridRows.isNotEmpty())) {
                        prefs.edit().putInt("ai_key_idx", (idx + 1) % keys.size).apply()
                        return res
                    }
                } catch (e: HttpErr) {
                    when (e.code) {
                        429 -> cooldowns[tag] = System.currentTimeMillis() + 62_000L
                        404 -> cooldowns[tag] = System.currentTimeMillis() + 3_600_000L
                        400, 401, 403 -> cooldowns[tag] = System.currentTimeMillis() + 300_000L
                    }
                } catch (_: Throwable) {
                    // Timeout or parse error; try next
                }
            }
        }
        return null
    }

    private class HttpErr(val code: Int) : Exception("HTTP $code")

    private fun callGemini(key: String, model: String, b64: String): AiPuzzleResponse? {
        val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$key")
        val payload = JSONObject().apply {
            put("contents", JSONArray().put(JSONObject().apply {
                put("parts", JSONArray()
                    .put(JSONObject().put("text", PROMPT))
                    .put(JSONObject().put("inlineData", JSONObject().apply {
                        put("mimeType", "image/jpeg")
                        put("data", b64)
                    }))
                )
            }))
            put("generationConfig", JSONObject().apply {
                put("temperature", 0)
                put("responseMimeType", "application/json")
            })
        }
        val body = postJson(url, payload.toString(), null, 18_000)
        val root = JSONObject(body)
        val text = root.optJSONArray("candidates")
            ?.optJSONObject(0)
            ?.optJSONObject("content")
            ?.optJSONArray("parts")
            ?.optJSONObject(0)
            ?.optString("text", "") ?: return null
        return parseAiJson(text)
    }

    private fun callOpenAICompat(
        endpoint: String,
        key: String,
        model: String,
        b64: String,
        timeoutMs: Int = 18_000
    ): AiPuzzleResponse? {
        val url = URL(endpoint)
        val payload = JSONObject().apply {
            put("model", model)
            put("temperature", 0)
            put("max_tokens", 1024)
            put("messages", JSONArray().put(JSONObject().apply {
                put("role", "user")
                put("content", JSONArray()
                    .put(JSONObject().put("type", "text").put("text", PROMPT))
                    .put(JSONObject().put("type", "image_url").put("image_url", JSONObject().apply {
                        put("url", "data:image/jpeg;base64,$b64")
                    }))
                )
            }))
        }
        val body = postJson(url, payload.toString(), "Bearer $key", timeoutMs)
        val root = JSONObject(body)
        val text = root.optJSONArray("choices")
            ?.optJSONObject(0)
            ?.optJSONObject("message")
            ?.optString("content", "") ?: return null
        return parseAiJson(text)
    }

    private fun postJson(url: URL, jsonBody: String, authHeader: String?, timeoutMs: Int): String {
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 8_000
            readTimeout = timeoutMs
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            if (authHeader != null) setRequestProperty("Authorization", authHeader)
        }
        try {
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(jsonBody) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val resp = stream?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) throw HttpErr(code)
            return resp
        } finally {
            conn.disconnect()
        }
    }

    private fun parseAiJson(raw: String): AiPuzzleResponse? {
        val cleaned = raw.replace(Regex("^```(?:json)?\\s*|\\s*```$", RegexOption.IGNORE_CASE), "").trim()
        val s = cleaned.indexOf('{')
        val e = cleaned.lastIndexOf('}')
        if (s == -1 || e <= s) return null
        val obj = JSONObject(cleaned.substring(s, e + 1))

        val words = mutableListOf<String>()
        val wArr = obj.optJSONArray("w")
        if (wArr != null) {
            for (i in 0 until wArr.length()) {
                val item = wArr.optString(i, "").trim()
                if (item.isNotEmpty()) words.add(item)
            }
        }
        val rows = mutableListOf<String>()
        val gArr = obj.optJSONArray("g")
        if (gArr != null) {
            for (i in 0 until gArr.length()) {
                val row = gArr.optString(i, "").uppercase().replace(Regex("[^A-Z]"), "")
                if (row.isNotEmpty()) rows.add(row)
            }
        }
        var box: FloatArray? = null
        val bArr = obj.optJSONArray("box")
        if (bArr != null && bArr.length() == 4) {
            val t = bArr.optDouble(0, -1.0) / 1000.0
            val l = bArr.optDouble(1, -1.0) / 1000.0
            val bt = bArr.optDouble(2, -1.0) / 1000.0
            val r = bArr.optDouble(3, -1.0) / 1000.0
            if (t in 0.0..1.0 && l in 0.0..1.0 && bt > t && r > l) {
                box = floatArrayOf(t.toFloat(), l.toFloat(), bt.toFloat(), r.toFloat())
            }
        }
        return AiPuzzleResponse(words, rows, box)
    }
}
