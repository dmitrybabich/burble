package dev.silver.burble

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.util.concurrent.TimeUnit

/**
 * Lightweight Gemini REST client for reworking or translating dictated text.
 */
object GeminiClient {
    val MODELS = listOf(
        "gemini-2.5-flash",
        "gemini-2.5-flash-lite",
        "gemini-3.5-flash-lite",
    )

    private val client = OkHttpClient.Builder()
        .dns(object : Dns {
            override fun lookup(hostname: String) =
                Dns.SYSTEM.lookup(hostname).sortedBy { if (it is Inet4Address) 0 else 1 }
        })
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .callTimeout(18, TimeUnit.SECONDS)
        .build()

    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    fun effectiveApiKey(settings: Settings): String =
        settings.geminiApiKey.trim().ifEmpty { BuildConfig.GEMINI_API_KEY.trim() }

    suspend fun rework(
        text: String,
        instruction: String,
        apiKey: String,
        model: String = "gemini-2.5-flash",
    ): Result<String> = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) {
            return@withContext Result.failure(IllegalStateException("Gemini API key is not set"))
        }
        val safeModel = model.trim().ifEmpty { MODELS.first() }
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$safeModel:generateContent?key=$apiKey"
        val payload = JSONObject().apply {
            put("systemInstruction", JSONObject().apply {
                put("parts", JSONArray().put(JSONObject().put(
                    "text",
                    "You are a fast dictation post-processor. Follow the user's instruction strictly and output ONLY the resulting text with no quotes, markdown fences, or commentary."
                )))
            })
            put("contents", JSONArray().put(JSONObject().apply {
                put("role", "user")
                put("parts", JSONArray().put(JSONObject().put(
                    "text",
                    "Instruction: $instruction\n\nText:\n$text"
                )))
            }))
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.2)
                if (safeModel.startsWith("gemini-2.5")) {
                    put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
                }
            })
        }
        val req = Request.Builder()
            .url(url)
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()
        runCatching {
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val msg = runCatching {
                        JSONObject(body).optJSONObject("error")?.optString("message")
                    }.getOrNull()?.takeIf { it.isNotBlank() } ?: "HTTP ${resp.code}"
                    error(msg)
                }
                val root = JSONObject(body)
                val out = root.optJSONArray("candidates")
                    ?.optJSONObject(0)
                    ?.optJSONObject("content")
                    ?.optJSONArray("parts")
                    ?.optJSONObject(0)
                    ?.optString("text")
                    ?.trim()
                if (out.isNullOrBlank()) error("Empty response from Gemini")
                out
            }
        }
    }
}
