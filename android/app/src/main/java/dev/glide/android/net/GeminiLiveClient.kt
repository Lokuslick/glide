package dev.glide.android.net

import dev.glide.android.core.ActionProtocol
import dev.glide.android.model.ActionCommand
import dev.glide.android.model.UiSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Direct Android HTTPS client for Google Gemini (`v1beta` generateContent).
 * - Uses `gemini-helium` by default (replaces retired `gemini-2.0-flash-live-001`)
 * - Automatically retries on HTTP 503/429 high-demand spikes and fails over across
 *   fast Gemini models (`gemini-3.5-flash-lite`, `gemini-3.1-flash-lite`, `gemini-4-hydrogen`)
 */
class GeminiLiveClient(
    private val onStatusChange: (Boolean, String) -> Unit,
    private val onError: (String) -> Unit,
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val systemPrompt = """
        You are Glide, a fast autonomous voice-first Android screen agent.
        You receive the user's spoken goal, previous actions, and a compact indexed Android UI tree (#1, #2, ...).
        Respond ONLY with short line-by-line action commands (no markdown fences, no prose).

        Available commands:
        - TAP #N | TAP x y
        - LONG_PRESS #N
        - TYPE #N "text"
        - SCROLL up|down|left|right [#N]
        - SWIPE x1 y1 x2 y2
        - OPEN "App Name"        (launch installed app by display name, e.g. OPEN "Settings")
        - LAUNCH com.pkg.name    (launch by Android package name)
        - BACK | HOME | RECENTS | NOTIFICATIONS | QUICK_SETTINGS
        - SAY "brief update"     (under 12 words)
        - WAIT ms
        - ASK "question"         (if ambiguous)
        - DONE "short summary"   (ONLY when the entire user goal is complete)

        Rules:
        1. Prefer element IDs (#N) over raw coordinates.
        2. Never read or type into [REDACTED] or password fields.
        3. Emit 1 to 3 lines per turn, then wait for the refreshed screen.
    """.trimIndent()

    suspend fun requestStep(
        apiKey: String,
        model: String,
        goal: String,
        snapshot: UiSnapshot,
        history: List<String>,
    ): List<ActionCommand> = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            onStatusChange(false, "Missing Gemini API key")
            onError("Paste your Gemini API key in Providers.")
            return@withContext emptyList()
        }

        val histBlock = if (history.isEmpty()) "(none yet)" else history.takeLast(8).joinToString("\n") { "- $it" }
        val parts = JSONArray().put(
            JSONObject().put(
                "text",
                "USER GOAL: $goal\nPREVIOUS ACTIONS:\n$histBlock\n\n${snapshot.toPromptText()}",
            ),
        )
        if (!snapshot.screenshotB64.isNullOrBlank()) {
            parts.put(
                JSONObject().put(
                    "inline_data",
                    JSONObject()
                        .put("mime_type", "image/jpeg")
                        .put("data", snapshot.screenshotB64),
                ),
            )
        }

        val payloadBytes = JSONObject()
            .put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put(
                "generationConfig",
                JSONObject()
                    .put("temperature", 0.1)
                    .put("maxOutputTokens", 256),
            )
            .toString()

        val candidatesToTry = buildFallbackChain(model)
        var lastError = "Gemini request failed."

        for ((idx, candidateModel) in candidatesToTry.withIndex()) {
            val url = "https://generativelanguage.googleapis.com/v1beta/models/$candidateModel:generateContent"
            val request = Request.Builder()
                .url(url)
                .addHeader("x-goog-api-key", cleanKey)
                .addHeader("Content-Type", "application/json")
                .post(payloadBytes.toRequestBody(jsonMediaType))
                .build()

            try {
                client.newCall(request).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (resp.isSuccessful) {
                        val root = JSONObject(raw)
                        val candidates = root.optJSONArray("candidates")
                        if (candidates == null || candidates.length() == 0) {
                            lastError = "Gemini ($candidateModel) returned no candidates."
                            return@use
                        }
                        val outParts = candidates.optJSONObject(0)
                            ?.optJSONObject("content")
                            ?.optJSONArray("parts")
                        val text = buildString {
                            if (outParts != null) {
                                for (i in 0 until outParts.length()) {
                                    val chunk = outParts.optJSONObject(i)?.optString("text").orEmpty()
                                    if (chunk.isNotEmpty()) appendLine(chunk)
                                }
                            }
                        }.trim()
                        onStatusChange(true, "Gemini ($candidateModel)")
                        return@withContext ActionProtocol.parseBlock(text)
                    }

                    val errMsg = runCatching {
                        JSONObject(raw).optJSONObject("error")?.optString("message").orEmpty()
                    }.getOrDefault("").ifBlank { raw.take(180) }
                    lastError = "Gemini ($candidateModel) HTTP ${resp.code}: $errMsg"

                    // Fail over immediately on high-demand / rate-limit / unavailable model errors.
                    if (resp.code == 503 || resp.code == 429 || resp.code == 500 || resp.code == 404) {
                        onStatusChange(false, "Switching from $candidateModel (${resp.code})…")
                        if (idx < candidatesToTry.lastIndex) {
                            delay(250L)
                            return@use
                        }
                    } else {
                        onStatusChange(false, "Gemini HTTP ${resp.code}")
                        onError(lastError)
                        return@withContext emptyList()
                    }
                }
            } catch (exc: Exception) {
                lastError = "Gemini ($candidateModel) error: ${exc.message ?: exc.javaClass.simpleName}"
                if (idx < candidatesToTry.lastIndex) {
                    delay(250L)
                }
            }
        }

        onStatusChange(false, "All Gemini models busy")
        onError(lastError)
        emptyList()
    }

    fun disconnect() = Unit

    companion object {
        const val DEFAULT_MODEL = "gemini-helium"

        val FALLBACK_MODELS = listOf(
            "gemini-helium",
            "gemini-3.5-flash-lite",
            "gemini-3.1-flash-lite",
            "gemini-4-hydrogen",
        )

        fun normalizeModel(raw: String): String {
            val stripped = raw.trim().removePrefix("models/")
            return when {
                stripped.isBlank() -> DEFAULT_MODEL
                stripped.startsWith("gemini-2.0") -> DEFAULT_MODEL
                stripped.startsWith("gemini-2.5") -> DEFAULT_MODEL
                stripped.startsWith("gemini-1.5") -> DEFAULT_MODEL
                else -> stripped
            }
        }

        fun buildFallbackChain(requested: String): List<String> {
            val primary = normalizeModel(requested)
            // Retry primary once only when falling back across distinct models stays fast.
            return (listOf(primary) + FALLBACK_MODELS).distinct()
        }
    }
}
