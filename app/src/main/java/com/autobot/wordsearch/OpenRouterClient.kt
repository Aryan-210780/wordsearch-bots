package com.autobot.wordsearch

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

data class OrModel(
    val id: String,
    val name: String,
    val isFree: Boolean,
    val isVision: Boolean
) {
    fun displayLabel(): String {
        val tag = if (isFree) "[FREE]" else "[PAID]"
        val vTag = if (isVision) " [IMG]" else ""
        return "$tag$vTag $name\n$id"
    }
}

object OpenRouterClient {

    private const val CHAT_URL = "https://openrouter.ai/api/v1/chat/completions"
    private const val MODELS_URL = "https://openrouter.ai/api/v1/models"
    private const val DEFAULT_MODEL = "google/gemma-3-27b-it:free"

    private val cooldowns = ConcurrentHashMap<String, Long>()

    private class HttpErr(val code: Int, val detail: String) : Exception("HTTP $code: $detail")

    fun parseKeys(raw: String): List<String> {
        return raw.split(Regex("[\\r\\n,\\s]+"))
            .map { it.trim() }
            .filter { it.startsWith("sk-or-") && it.length >= 25 }
            .distinct()
    }

    fun getKeys(context: Context): List<String> {
        val raw = context.getSharedPreferences("bot_prefs", Context.MODE_PRIVATE)
            .getString("openrouter_keys", "") ?: ""
        return parseKeys(raw)
    }

    fun getPrimaryModel(context: Context): String {
        val m = context.getSharedPreferences("bot_prefs", Context.MODE_PRIVATE)
            .getString("openrouter_model", "")?.trim().orEmpty()
        return m.ifEmpty { DEFAULT_MODEL }
    }

    fun getSmartModel(context: Context): String {
        return context.getSharedPreferences("bot_prefs", Context.MODE_PRIVATE)
            .getString("openrouter_model_smart", "")?.trim().orEmpty()
    }

    /**
     * Fetches live models from OpenRouter API and filters by vision/free flags.
     */
    fun fetchModelsSync(rawKeys: String, visionOnly: Boolean = true, freeOnly: Boolean = false): Pair<List<OrModel>, String?> {
        val keys = parseKeys(rawKeys)
        val authKey = keys.firstOrNull()
        return try {
            val conn = (URL(MODELS_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 18_000
                setRequestProperty("Accept", "application/json")
                if (!authKey.isNullOrBlank()) {
                    setRequestProperty("Authorization", "Bearer $authKey")
                }
            }
            val code: Int
            val body: String
            try {
                code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                body = stream?.bufferedReader()?.use { it.readText() } ?: ""
            } finally {
                conn.disconnect()
            }
            if (code !in 200..299) {
                return emptyList<OrModel>() to "HTTP $code: ${GeminiClient.extractErrorMessage(body)}"
            }

            val data = JSONObject(body).optJSONArray("data") ?: return emptyList<OrModel>() to "Empty model list"
            val list = mutableListOf<OrModel>()
            for (i in 0 until data.length()) {
                val obj = data.optJSONObject(i) ?: continue
                val id = obj.optString("id", "").trim()
                if (id.isEmpty()) continue
                val name = obj.optString("name", id).trim().ifEmpty { id }

                val arch = obj.optJSONObject("architecture")
                val modality = arch?.optString("modality", "")?.lowercase().orEmpty()
                val inputMods = arch?.optJSONArray("input_modalities")
                var hasImage = modality.contains("image")
                if (!hasImage && inputMods != null) {
                    for (j in 0 until inputMods.length()) {
                        if (inputMods.optString(j, "").equals("image", ignoreCase = true)) {
                            hasImage = true
                            break
                        }
                    }
                }

                val pricing = obj.optJSONObject("pricing")
                val pPrompt = pricing?.optString("prompt", "1")?.toDoubleOrNull() ?: 1.0
                val pComp = pricing?.optString("completion", "1")?.toDoubleOrNull() ?: 1.0
                val isFree = id.endsWith(":free") || (pPrompt == 0.0 && pComp == 0.0)

                if (visionOnly && !hasImage) continue
                if (freeOnly && !isFree) continue
                list.add(OrModel(id, name, isFree, hasImage))
            }

            // Sort: Free first, then alphabetical by name
            list.sortWith(compareByDescending<OrModel> { it.isFree }.thenBy { it.name.lowercase() })
            list to null
        } catch (t: Throwable) {
            emptyList<OrModel>() to "${t.javaClass.simpleName}: ${t.message ?: ""}"
        }
    }

    fun testFirstKeySync(rawKeys: String, modelId: String): String {
        val keys = parseKeys(rawKeys)
        if (keys.isEmpty()) return "Koi valid sk-or-... OpenRouter key nahi mili."
        val key = keys[0]
        val model = modelId.trim().ifEmpty { "openrouter/auto" }
        val payload = JSONObject().apply {
            put("model", model)
            put("max_tokens", 12)
            put("messages", JSONArray().put(JSONObject().apply {
                put("role", "user")
                put("content", "Reply with OK")
            }))
        }
        return try {
            postJson(key, payload.toString(), 15_000)
            "OpenRouter OK! ($model) • Total ${keys.size} key(s) ready"
        } catch (e: HttpErr) {
            if (e.code == 429) {
                "Key valid hai par 429 limit par hai ($model)"
            } else {
                "OpenRouter HTTP ${e.code} ($model): ${e.detail}"
            }
        } catch (t: Throwable) {
            "Network error: ${t.javaClass.simpleName}"
        }
    }

    fun querySync(
        context: Context,
        jpegBytes: ByteArray,
        ocrRows: List<String>? = null,
        clueOnly: Boolean = false,
        skipWords: Set<String> = emptySet(),
        preferSmart: Boolean = false,
        candidates: List<String> = emptyList()
    ): GeminiOutcome {
        val prefs = context.getSharedPreferences("bot_prefs", Context.MODE_PRIVATE)
        val keys = parseKeys(prefs.getString("openrouter_keys", "") ?: "")
        if (keys.isEmpty()) return GeminiOutcome.NoKeys

        val primary = getPrimaryModel(context)
        val smart = getSmartModel(context)
        val modelList = linkedSetOf<String>().apply {
            if (preferSmart && smart.isNotEmpty()) add(smart)
            add(primary)
            if (!preferSmart && smart.isNotEmpty()) add(smart)
        }.toList()

        val b64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
        val prompt = GeminiClient.buildPrompt(ocrRows, clueOnly, skipWords, candidates)
        val maxOut = if (clueOnly) 280 else 540
        val now = System.currentTimeMillis()
        val startIdx = (prefs.getInt("openrouter_key_idx", 0) % keys.size).coerceAtLeast(0)

        var sawRateLimit = false
        var lastError = "OpenRouter failed"
        var soonestReady = Long.MAX_VALUE

        for (offset in keys.indices) {
            val idx = (startIdx + offset) % keys.size
            val key = keys[idx]
            for (model in modelList) {
                val tag = "OR|$key|$model"
                val readyAt = cooldowns[tag] ?: 0L
                if (readyAt > now) {
                    if (readyAt - now <= 120_000L) sawRateLimit = true
                    if (readyAt < soonestReady) soonestReady = readyAt
                    continue
                }
                try {
                    val puzzle = callOpenRouter(key, model, prompt, b64, maxOut, useJsonMode = true)
                    if (puzzle != null) {
                        prefs.edit().putInt("openrouter_key_idx", (idx + 1) % keys.size).apply()
                        return GeminiOutcome.Success(puzzle)
                    }
                    lastError = "Empty JSON"
                } catch (e: HttpErr) {
                    // Some free/open-source vision models reject response_format: json_object -> retry once without it
                    if (e.code == 400 && (e.detail.contains("response_format", true) || e.detail.contains("json_object", true))) {
                        try {
                            val puzzle = callOpenRouter(key, model, prompt, b64, maxOut, useJsonMode = false)
                            if (puzzle != null) {
                                prefs.edit().putInt("openrouter_key_idx", (idx + 1) % keys.size).apply()
                                return GeminiOutcome.Success(puzzle)
                            }
                        } catch (e2: HttpErr) {
                            lastError = "OR HTTP ${e2.code}"
                        } catch (t2: Throwable) {
                            lastError = t2.javaClass.simpleName
                        }
                        continue
                    }

                    when (e.code) {
                        429 -> {
                            sawRateLimit = true
                            val until = System.currentTimeMillis() + 62_000L
                            cooldowns[tag] = until
                            if (until < soonestReady) soonestReady = until
                            lastError = "OR 429 limit"
                        }
                        404 -> {
                            cooldowns[tag] = System.currentTimeMillis() + 3_600_000L
                            lastError = "OR Model 404"
                        }
                        402 -> {
                            cooldowns[tag] = System.currentTimeMillis() + 1_800_000L
                            lastError = "OR No Credits"
                        }
                        401, 403 -> {
                            cooldowns[tag] = System.currentTimeMillis() + 300_000L
                            lastError = "OR Key err ${e.code}"
                        }
                        else -> lastError = "OR HTTP ${e.code}"
                    }
                } catch (t: Throwable) {
                    lastError = t.javaClass.simpleName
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

    private fun callOpenRouter(
        key: String,
        model: String,
        prompt: String,
        b64: String,
        maxOut: Int,
        useJsonMode: Boolean
    ): GeminiPuzzle? {
        val contentArr = JSONArray()
            .put(JSONObject().put("type", "text").put("text", prompt))
            .put(JSONObject().apply {
                put("type", "image_url")
                put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$b64"))
            })

        val payload = JSONObject().apply {
            put("model", model)
            put("temperature", 0)
            put("max_tokens", maxOut)
            if (useJsonMode) {
                put("response_format", JSONObject().put("type", "json_object"))
            }
            put("messages", JSONArray().put(JSONObject().apply {
                put("role", "user")
                put("content", contentArr)
            }))
        }

        val body = postJson(key, payload.toString(), 28_000)
        val root = JSONObject(body)
        val totalTokens = root.optJSONObject("usage")?.optInt("total_tokens", 0) ?: 0
        val msgObj = root.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message") ?: return null
        val contentAny = msgObj.opt("content")
        val text = when (contentAny) {
            is String -> contentAny
            is JSONArray -> {
                val sb = StringBuilder()
                for (i in 0 until contentAny.length()) {
                    sb.append(contentAny.optJSONObject(i)?.optString("text", "").orEmpty())
                }
                sb.toString()
            }
            else -> ""
        }
        if (text.isBlank()) return null
        return GeminiClient.parsePuzzleJson(text)?.copy(tokens = totalTokens)
    }

    private fun postJson(apiKey: String, jsonBody: String, timeoutMs: Int): String {
        val conn = (URL(CHAT_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 10_000
            readTimeout = timeoutMs
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Authorization", "Bearer $apiKey")
            setRequestProperty("HTTP-Referer", "https://github.com/autobot/wordsearch")
            setRequestProperty("X-Title", "WordSearch AutoBot")
        }
        try {
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(jsonBody) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val resp = stream?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) throw HttpErr(code, GeminiClient.extractErrorMessage(resp))
            return resp
        } finally {
            conn.disconnect()
        }
    }
}

object AiRouter {

    fun getProvider(context: Context): String {
        return context.getSharedPreferences("bot_prefs", Context.MODE_PRIVATE)
            .getString("ai_provider", "auto_gem") ?: "auto_gem"
    }

    fun hasConfiguredKeys(context: Context): Boolean {
        val gem = GeminiClient.getKeys(context).isNotEmpty()
        val or = OpenRouterClient.getKeys(context).isNotEmpty()
        return when (getProvider(context)) {
            "gemini" -> gem
            "openrouter" -> or
            else -> gem || or
        }
    }

    fun querySync(
        context: Context,
        jpegBytes: ByteArray,
        ocrRows: List<String>? = null,
        clueOnly: Boolean = false,
        skipWords: Set<String> = emptySet(),
        preferSmart: Boolean = false,
        candidates: List<String> = emptyList()
    ): GeminiOutcome {
        return when (getProvider(context)) {
            "gemini" -> GeminiClient.querySync(context, jpegBytes, ocrRows, clueOnly, skipWords, preferSmart, candidates)
            "openrouter" -> OpenRouterClient.querySync(context, jpegBytes, ocrRows, clueOnly, skipWords, preferSmart, candidates)
            "auto_or" -> {
                val first = OpenRouterClient.querySync(context, jpegBytes, ocrRows, clueOnly, skipWords, preferSmart, candidates)
                if (first is GeminiOutcome.Success || GeminiClient.getKeys(context).isEmpty()) return first
                GeminiClient.querySync(context, jpegBytes, ocrRows, clueOnly, skipWords, preferSmart, candidates)
            }
            else -> { // "auto_gem"
                val first = GeminiClient.querySync(context, jpegBytes, ocrRows, clueOnly, skipWords, preferSmart, candidates)
                if (first is GeminiOutcome.Success || OpenRouterClient.getKeys(context).isEmpty()) return first
                OpenRouterClient.querySync(context, jpegBytes, ocrRows, clueOnly, skipWords, preferSmart, candidates)
            }
        }
    }
}
