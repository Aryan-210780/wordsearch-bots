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
    val btn: FloatArray? = null  // [y, x] normalized 0..1
)

sealed class GeminiOutcome {
    data class Success(val puzzle: GeminiPuzzle) : GeminiOutcome()
    data class RateLimited(val retrySec: Int) : GeminiOutcome()
    object NoKeys : GeminiOutcome()
    data class Error(val message: String) : GeminiOutcome()
}

object GeminiClient {

    private val cooldowns = ConcurrentHashMap<String, Long>()
    private val MODELS = listOf(
        "gemini-3.5-flash-lite",
        "gemini-3.5-flash",
        "gemini-3-flash",
        "gemini-2.5-flash-lite",
        "gemini-2.5-flash"
    )

    private const val PROMPT =
        "You are an expert Word Search Explorer solver. Analyze this Android screenshot and return ONLY valid JSON.\n" +
        "JSON schema:\n" +
        "{\n" +
        "  \"status\": \"PUZZLE\" | \"COMPLETE\" | \"BUTTON\" | \"WAIT\",\n" +
        "  \"btn\": [y, x],\n" +
        "  \"w\": [\"WORD1\", \"ALT1|ALT2\"],\n" +
        "  \"g\": [\"ROW1\", \"ROW2\"],\n" +
        "  \"box\": [top, left, bottom, right]\n" +
        "}\n" +
        "Rules:\n" +
        "1. If the screen shows a letter grid puzzle, set status=\"PUZZLE\".\n" +
        "   - \"g\": array of grid rows, each an uppercase A-Z string with NO spaces. Every row MUST have the exact same length. Ignore colored highlight bars and read the black letters underneath.\n" +
        "   - \"box\": tight bounding box [top, left, bottom, right] of the letter grid normalized 0 to 1000.\n" +
        "   - \"w\": array of UNSOLVED target words to find.\n" +
        "     * For text word banks: SKIP faded/greyed/already-solved words. Include only dark unsolved words.\n" +
        "     * For photo/icon clues (like animals/objects): skip faded icons; for each active icon return 1 to 4 likely uppercase English names separated by \"|\" (e.g. \"BOXER|DOG\").\n" +
        "     * For hidden gold-coin mystery words: count the coins for each hidden word's exact length, read the theme title banner, and return the matching hidden English words you can verify exist in the grid \"g\" (or pipe-separated candidates).\n" +
        "2. If the screen shows a level-complete celebration (GREAT, AWESOME, WELL DONE, LEVEL COMPLETE, etc.) with no active puzzle grid, set status=\"COMPLETE\".\n" +
        "3. If a popup, ad close button (X), or action button (PLAY, NEXT, CONTINUE, COLLECT, CLAIM, NO THANKS, SKIP, OK) is blocking, set status=\"BUTTON\" and \"btn\": [y, x] center normalized 0 to 1000.\n" +
        "4. Otherwise (loading screen, animation), set status=\"WAIT\"."

    fun parseKeys(raw: String): List<String> {
        return raw.split(Regex("[\\r\\n,\\s]+"))
            .map { it.trim() }
            .filter { (it.startsWith("AIza") || it.startsWith("AQ.")) && it.length >= 25 }
            .distinct()
    }

    private fun endpointsFor(key: String, model: String): List<Pair<String, String>> {
        val aiStudio = "AIStudio" to "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
        val vertex = "Vertex" to "https://aiplatform.googleapis.com/v1/publishers/google/models/$model:generateContent"
        return if (key.startsWith("AQ.")) listOf(aiStudio, vertex) else listOf(aiStudio)
    }

    fun getKeys(context: Context): List<String> {
        val raw = context.getSharedPreferences("bot_prefs", Context.MODE_PRIVATE)
            .getString("gemini_keys", "") ?: ""
        return parseKeys(raw)
    }

    fun compressToJpeg(src: Bitmap, maxSide: Int = 960, quality: Int = 82): ByteArray {
        val w = src.width
        val h = src.height
        val scale = minOf(1f, maxSide.toFloat() / maxOf(w, h).toFloat())
        val target = if (scale < 0.99f) {
            Bitmap.createScaledBitmap(
                src,
                (w * scale).toInt().coerceAtLeast(1),
                (h * scale).toInt().coerceAtLeast(1),
                true
            )
        } else {
            src
        }
        val baos = ByteArrayOutputStream()
        target.compress(Bitmap.CompressFormat.JPEG, quality, baos)
        if (target !== src && !target.isRecycled) target.recycle()
        return baos.toByteArray()
    }

    fun querySync(context: Context, jpegBytes: ByteArray): GeminiOutcome {
        val prefs = context.getSharedPreferences("bot_prefs", Context.MODE_PRIVATE)
        val keys = parseKeys(prefs.getString("gemini_keys", "") ?: "")
        if (keys.isEmpty()) return GeminiOutcome.NoKeys

        val b64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
        val now = System.currentTimeMillis()
        val startIdx = (prefs.getInt("gemini_key_idx", 0) % keys.size).coerceAtLeast(0)

        var sawRateLimit = false
        var lastError = "Request failed"
        var soonestReady = Long.MAX_VALUE

        for (offset in keys.indices) {
            val idx = (startIdx + offset) % keys.size
            val key = keys[idx]
            for (model in MODELS) {
                for ((epName, epUrl) in endpointsFor(key, model)) {
                    val tag = "$key|$model|$epName"
                    val readyAt = cooldowns[tag] ?: 0L
                    if (readyAt > now) {
                        sawRateLimit = true
                        if (readyAt < soonestReady) soonestReady = readyAt
                        continue
                    }
                    try {
                        val puzzle = callGemini(epUrl, key, b64)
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
                            400, 401, 403 -> {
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

    private fun callGemini(endpointUrl: String, apiKey: String, b64: String): GeminiPuzzle? {
        val url = URL(endpointUrl)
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
        val body = postJson(url, payload.toString(), 22_000, apiKey)
        val root = JSONObject(body)
        val text = root.optJSONArray("candidates")
            ?.optJSONObject(0)
            ?.optJSONObject("content")
            ?.optJSONArray("parts")
            ?.optJSONObject(0)
            ?.optString("text", "") ?: return null
        return parsePuzzleJson(text)
    }

    private fun extractErrorMessage(resp: String): String {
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

    private fun parsePuzzleJson(raw: String): GeminiPuzzle? {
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
