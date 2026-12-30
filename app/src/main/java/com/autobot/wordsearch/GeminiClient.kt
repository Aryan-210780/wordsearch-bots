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

data class GeminiPuzzle(
    val status: String, // "PUZZLE", "COMPLETE", "BUTTON", "WAIT"
    val words: List<String>,
    val gridRows: List<String>,
    val box: FloatArray? = null, // [top, left, bottom, right] normalized 0..1
    val btn: FloatArray? = null, // [y, x] normalized 0..1
    val tokens: Int = 0
)

sealed class GeminiOutcome {
    data class Success(val puzzle: GeminiPuzzle) : GeminiOutcome()
    data class RateLimited(val retrySec: Int) : GeminiOutcome()
    object NoKeys : GeminiOutcome()
    data class Error(val message: String) : GeminiOutcome()
}

object GeminiClient {

    private val cooldowns = ConcurrentHashMap<String, Long>()
    private val MODELS_LITE = listOf(
        "gemini-3.5-flash-lite",
        "gemini-3.5-flash",
        "gemini-3-flash",
        "gemini-2.5-flash-lite",
        "gemini-2.5-flash"
    )
    private val MODELS_SMART = listOf(
        "gemini-3.5-flash",
        "gemini-3-flash",
        "gemini-3.5-flash-lite",
        "gemini-2.5-flash",
        "gemini-2.5-flash-lite"
    )
    private val MODELS = MODELS_LITE

    internal fun buildPrompt(ocrRows: List<String>?, clueOnly: Boolean, skipWords: Set<String>): String {
        val gridBlock = if (!ocrRows.isNullOrEmpty()) {
            "GRID(${ocrRows.size}x${ocrRows[0].length}, UPPER=unsolved, lower=already highlighted):\n" +
                ocrRows.joinToString("\n") + "\n"
        } else ""
        val skipBlock = if (skipWords.isNotEmpty()) {
            "DO NOT REPEAT (already tried/found): " + skipWords.take(25).joinToString(",") + "\n"
        } else ""

        return if (clueOnly && !ocrRows.isNullOrEmpty()) {
            gridBlock + skipBlock +
                "Image: top clue panel ONLY. Return ONLY JSON: {\"status\":\"PUZZLE\",\"w\":[\"...\"]}\n" +
                "List ALL remaining unsolved clues in ONE shot (skip faded/greyed text or icons).\n" +
                "- Text: exact dark uppercase words.\n" +
                "- Icons/photos: 3-5 likely uppercase names per active icon joined by '|'.\n" +
                "- Gold-coin hidden words: count coins for EXACT length, read banner theme, search GRID in all 8 straight dirs prioritizing UPPERCASE letters, return 3-5 verified matches joined by '|'.\n" +
                "No g, box, btn, or explanations."
        } else {
            gridBlock + skipBlock +
                "Word Search Explorer solver. Return ONLY JSON: {\"status\":\"PUZZLE|COMPLETE|BUTTON|WAIT\",\"btn\":[y,x],\"w\":[...],\"g\":[...],\"box\":[t,l,b,r]}\n" +
                "- PUZZLE: list ONLY remaining unsolved clues in w (skip faded & DO NOT REPEAT list). Text: dark words. Icons: 3-5 names/icon joined by '|'. Gold-coin hidden words: count exact coins, use theme, prioritize UPPERCASE letters in GRID (8 dirs), give 3-5 verified matches joined by '|'. " +
                (if (!ocrRows.isNullOrEmpty()) {
                    "Omit g/box unless GRID has OCR errors (then full uppercase A-Z rows, equal length).\n"
                } else {
                    "g: all grid rows uppercase A-Z, equal length, no spaces (ignore highlights). box: grid [t,l,b,r] 0..1000.\n"
                }) +
                "- COMPLETE: celebration screen, no grid.\n" +
                "- BUTTON: popup/CLAIM/COLLECT/X/PLAY/NEXT/SKIP/NO THANKS, btn [y,x] 0..1000.\n" +
                "- WAIT: loading/animation."
        }
    }

    fun parseKeys(raw: String): List<String> {
        return raw.split(Regex("[\\r\\n,\\s]+"))
            .map { it.trim() }
            .filter { (it.startsWith("AIza") || it.startsWith("AQ.")) && it.length >= 25 }
            .distinct()
    }

    fun getKeys(context: Context): List<String> {
        val raw = context.getSharedPreferences("bot_prefs", Context.MODE_PRIVATE)
            .getString("gemini_keys", "") ?: ""
        return parseKeys(raw)
    }

    private fun endpointsFor(key: String, model: String): List<Pair<String, String>> {
        val aiStudio = "AIStudio" to "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
        val vertex = "Vertex" to "https://aiplatform.googleapis.com/v1/publishers/google/models/$model:generateContent"
        return if (key.startsWith("AQ.")) listOf(aiStudio, vertex) else listOf(aiStudio)
    }

    fun compressCropToJpeg(
        src: Bitmap,
        topFrac: Float = 0f,
        bottomFrac: Float = 1f,
        maxSide: Int = 1280,
        quality: Int = 85
    ): ByteArray {
        val w = src.width
        val h = src.height
        val y0 = (h * topFrac).toInt().coerceIn(0, h - 1)
        val y1 = (h * bottomFrac).toInt().coerceIn(y0 + 1, h)
        val cropH = y1 - y0
        val cropped = if (y0 > 0 || y1 < h) Bitmap.createBitmap(src, 0, y0, w, cropH) else src

        val cw = cropped.width
        val ch = cropped.height
        val scale = minOf(1f, maxSide.toFloat() / maxOf(cw, ch).toFloat())
        val target = if (scale < 0.99f) {
            Bitmap.createScaledBitmap(
                cropped,
                (cw * scale).toInt().coerceAtLeast(1),
                (ch * scale).toInt().coerceAtLeast(1),
                true
            )
        } else {
            cropped
        }
        val baos = ByteArrayOutputStream()
        target.compress(Bitmap.CompressFormat.JPEG, quality, baos)
        if (target !== cropped && target !== src && !target.isRecycled) target.recycle()
        if (cropped !== src && !cropped.isRecycled) cropped.recycle()
        return baos.toByteArray()
    }

    fun querySync(context: Context, jpegBytes: ByteArray, ocrRows: List<String>? = null, clueOnly: Boolean = false, skipWords: Set<String> = emptySet(), preferSmart: Boolean = false): GeminiOutcome {
        val prefs = context.getSharedPreferences("bot_prefs", Context.MODE_PRIVATE)
        val keys = parseKeys(prefs.getString("gemini_keys", "") ?: "")
        if (keys.isEmpty()) return GeminiOutcome.NoKeys

        val b64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
        val prompt = buildPrompt(ocrRows, clueOnly, skipWords)
        val maxOut = if (clueOnly) 260 else 520
        val modelList = if (preferSmart) MODELS_SMART else MODELS_LITE
        val now = System.currentTimeMillis()
        val startIdx = (prefs.getInt("gemini_key_idx", 0) % keys.size).coerceAtLeast(0)

        var sawRateLimit = false
        var lastError = "Request failed"
        var soonestReady = Long.MAX_VALUE

        for (offset in keys.indices) {
            val idx = (startIdx + offset) % keys.size
            val key = keys[idx]
            for (model in modelList) {
                for ((epName, epUrl) in endpointsFor(key, model)) {
                    val tag = "$key|$model|$epName"
                    val readyAt = cooldowns[tag] ?: 0L
                    if (readyAt > now) {
                        if (readyAt - now <= 120_000L) sawRateLimit = true
                        if (readyAt < soonestReady) soonestReady = readyAt
                        continue
                    }
                    try {
                        val puzzle = callGemini(epUrl, key, prompt, b64, maxOut)
                        if (puzzle != null) {
                            prefs.edit().putInt("gemini_key_idx", (idx + 1) % keys.size).apply()
                            return GeminiOutcome.Success(puzzle)
                        }
                        lastError = "Empty JSON"
                    } catch (e: HttpErr) {
                        when (e.code) {
                            429 -> {
                                sawRateLimit = true
                                val until = System.currentTimeMillis() + 62_000L
                                cooldowns[tag] = until
                                if (until < soonestReady) soonestReady = until
                                lastError = "429 limit"
                            }
                            404 -> {
                                cooldowns[tag] = System.currentTimeMillis() + 3_600_000L
                                lastError = "Model 404"
                            }
                            403 -> {
                                // Vertex billing-off 403 shouldn't waste time every 5 minutes
                                val cd = if (epName == "Vertex") 86_400_000L else 300_000L
                                cooldowns[tag] = System.currentTimeMillis() + cd
                                lastError = "$epName err 403"
                            }
                            400, 401 -> {
                                cooldowns[tag] = System.currentTimeMillis() + 300_000L
                                lastError = "$epName err ${e.code}"
                            }
                            else -> lastError = "HTTP ${e.code}"
                        }
                    } catch (t: Throwable) {
                        lastError = t.javaClass.simpleName
                    }
                }
            }
        }

        if (sawRateLimit) {
            val waitSec = if (soonestReady in (now + 1)..(now + 120_000L)) {
                ((soonestReady - now) / 1000L).toInt().coerceIn(5, 60)
            } else {
                15
            }
            return GeminiOutcome.RateLimited(waitSec)
        }
        return GeminiOutcome.Error(lastError)
    }

    fun testFirstKeySync(rawKeys: String): String {
        val keys = parseKeys(rawKeys)
        if (keys.isEmpty()) return "Koi valid AIza... ya AQ.... key nahi mili."
        val key = keys[0]
        val payload = JSONObject().apply {
            put("contents", JSONArray().put(JSONObject().apply {
                put("parts", JSONArray().put(JSONObject().put("text", "Reply with OK")))
            }))
        }
        val errors = linkedMapOf<String, String>()
        for (model in MODELS) {
            for ((epName, epUrl) in endpointsFor(key, model)) {
                try {
                    postJson(URL(epUrl), payload.toString(), 10_000, key)
                    return "Key OK! ($epName / $model) • Total ${keys.size} key(s) ready"
                } catch (e: HttpErr) {
                    if (e.code == 429) return "Key valid hai par 429 limit par hai ($epName / $model)"
                    errors.putIfAbsent(epName, "[$epName $model] HTTP ${e.code}: ${e.detail}")
                } catch (t: Throwable) {
                    errors.putIfAbsent(epName, "[$epName] ${t.javaClass.simpleName}: ${t.message ?: ""}")
                }
            }
        }
        return if (errors.isEmpty()) "Test fail hua. Internet ya key check karo." else errors.values.joinToString("\n\n")
    }

    private class HttpErr(val code: Int, val detail: String) : Exception("HTTP $code: $detail")

    private fun callGemini(endpointUrl: String, apiKey: String, prompt: String, b64: String, maxOut: Int): GeminiPuzzle? {
        val url = URL(endpointUrl)
        val payload = JSONObject().apply {
            put("contents", JSONArray().put(JSONObject().apply {
                put("parts", JSONArray()
                    .put(JSONObject().put("text", prompt))
                    .put(JSONObject().put("inlineData", JSONObject().apply {
                        put("mimeType", "image/jpeg")
                        put("data", b64)
                    }))
                )
            }))
            put("generationConfig", JSONObject().apply {
                put("temperature", 0)
                put("responseMimeType", "application/json")
                put("maxOutputTokens", maxOut)
            })
        }
        val body = postJson(url, payload.toString(), 22_000, apiKey)
        val root = JSONObject(body)
        val totalTokens = root.optJSONObject("usageMetadata")?.optInt("totalTokenCount", 0) ?: 0
        val text = root.optJSONArray("candidates")
            ?.optJSONObject(0)
            ?.optJSONObject("content")
            ?.optJSONArray("parts")
            ?.optJSONObject(0)
            ?.optString("text", "") ?: return null
        return parsePuzzleJson(text)?.copy(tokens = totalTokens)
    }

    internal fun extractErrorMessage(resp: String): String {
        return try {
            val err = JSONObject(resp).optJSONObject("error")
            val msg = err?.optString("message", "")?.trim().orEmpty()
            val status = err?.optString("status", "")?.trim().orEmpty()
            when {
                msg.isNotEmpty() && status.isNotEmpty() -> "$status - $msg"
                msg.isNotEmpty() -> msg
                else -> resp.take(220)
            }
        } catch (_: Throwable) {
            resp.take(220)
        }
    }

    private fun postJson(url: URL, jsonBody: String, timeoutMs: Int, apiKey: String? = null): String {
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 10_000
            readTimeout = timeoutMs
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            if (!apiKey.isNullOrBlank()) {
                setRequestProperty("x-goog-api-key", apiKey)
            }
        }
        try {
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(jsonBody) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val resp = stream?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) throw HttpErr(code, extractErrorMessage(resp))
            return resp
        } finally {
            conn.disconnect()
        }
    }

    internal fun parsePuzzleJson(raw: String): GeminiPuzzle? {
        val cleaned = raw.replace(Regex("^```(?:json)?\\s*|\\s*```$", RegexOption.IGNORE_CASE), "").trim()
        val s = cleaned.indexOf('{')
        val e = cleaned.lastIndexOf('}')
        if (s == -1 || e <= s) return null
        val obj = JSONObject(cleaned.substring(s, e + 1))

        val status = obj.optString("status", "PUZZLE").uppercase().trim()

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

        var btn: FloatArray? = null
        val btnArr = obj.optJSONArray("btn")
        if (btnArr != null && btnArr.length() == 2) {
            val y = btnArr.optDouble(0, -1.0) / 1000.0
            val x = btnArr.optDouble(1, -1.0) / 1000.0
            if (y in 0.0..1.0 && x in 0.0..1.0) {
                btn = floatArrayOf(y.toFloat(), x.toFloat())
            }
        }

        return GeminiPuzzle(status, words, rows, box, btn)
    }
}
