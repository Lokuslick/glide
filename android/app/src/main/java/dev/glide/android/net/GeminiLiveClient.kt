package dev.glide.android.net

import dev.glide.android.core.ActionProtocol
import dev.glide.android.model.ActionCommand
import dev.glide.android.model.UiSnapshot
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Direct Android WebSocket client for Google Gemini Live API (`BidiGenerateContent`).
 * Lets users control their Android phone directly with a Gemini API key — no laptop required!
 */
class GeminiLiveClient(
    private val onActionLine: (ActionCommand) -> Unit,
    private val onTextChunk: (String) -> Unit,
    private val onTurnComplete: () -> Unit,
    private val onStatusChange: (Boolean, String) -> Unit,
    private val onError: (String) -> Unit,
) {
    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private var socket: WebSocket? = null
    private var isOpen = false
    private val lineBuffer = StringBuilder()

    fun isConnected(): Boolean = socket != null && isOpen

    fun connect(apiKey: String, model: String) {
        if (isConnected()) return
        disconnect()
        if (apiKey.isBlank()) {
            onError("Gemini API key is required for Gemini Live mode.")
            return
        }
        val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1alpha.GenerativeService.BidiGenerateContent?key=$apiKey"
        val request = Request.Builder().url(url).build()
        socket = client.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    val setup = JSONObject().put(
                        "setup",
                        JSONObject()
                            .put("model", model.ifBlank { "models/gemini-2.0-flash-live-001" })
                            .put(
                                "generationConfig",
                                JSONObject()
                                    .put("responseModalities", JSONArray().put("TEXT"))
                                    .put("temperature", 0.1),
                            )
                            .put(
                                "systemInstruction",
                                JSONObject().put(
                                    "parts",
                                    JSONArray().put(
                                        JSONObject().put(
                                            "text",
                                            "You are Glide, a voice-first Android screen agent. " +
                                                "Reply ONLY with line-by-line commands: TAP #N, LONG_PRESS #N, " +
                                                "TYPE #N \"text\", SCROLL up|down|left|right, OPEN \"App\", " +
                                                "BACK, HOME, RECENTS, NOTIFICATIONS, QUICK_SETTINGS, SAY \"...\", DONE \"...\". " +
                                                "Never interact with [REDACTED] or password fields.",
                                        ),
                                    ),
                                ),
                            ),
                    )
                    webSocket.send(setup.toString())
                    isOpen = true
                    onStatusChange(true, "Gemini Live connected")
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    handleServerMessage(text)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    isOpen = false
                    socket = null
                    onStatusChange(false, "Gemini Live closed")
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    isOpen = false
                    socket = null
                    onStatusChange(false, "Gemini Live error")
                    onError(t.message ?: "Gemini Live connection failed")
                }
            },
        )
    }

    fun sendTurn(goal: String, snapshot: UiSnapshot, history: List<String> = emptyList()) {
        val ws = socket ?: run {
            onError("Gemini Live session is not connected.")
            return
        }
        lineBuffer.setLength(0)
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
                    "inlineData",
                    JSONObject()
                        .put("mimeType", "image/jpeg")
                        .put("data", snapshot.screenshotB64),
                ),
            )
        }
        val payload = JSONObject().put(
            "clientContent",
            JSONObject()
                .put(
                    "turns",
                    JSONArray().put(
                        JSONObject()
                            .put("role", "user")
                            .put("parts", parts),
                    ),
                )
                .put("turnComplete", true),
        )
        ws.send(payload.toString())
    }

    fun disconnect() {
        isOpen = false
        lineBuffer.setLength(0)
        socket?.close(1000, "disconnect")
        socket = null
    }

    private fun handleServerMessage(raw: String) {
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return
        val serverContent = root.optJSONObject("serverContent") ?: return
        val modelTurn = serverContent.optJSONObject("modelTurn")
        val parts = modelTurn?.optJSONArray("parts")
        if (parts != null) {
            for (i in 0 until parts.length()) {
                val chunk = parts.optJSONObject(i)?.optString("text").orEmpty()
                if (chunk.isNotEmpty()) {
                    onTextChunk(chunk)
                    lineBuffer.append(chunk)
                    flushLines(final = false)
                }
            }
        }
        if (serverContent.optBoolean("turnComplete", false)) {
            flushLines(final = true)
            onTurnComplete()
        }
    }

    private fun flushLines(final: Boolean) {
        while (true) {
            val nl = lineBuffer.indexOf('\n')
            if (nl == -1) break
            val line = lineBuffer.substring(0, nl)
            lineBuffer.delete(0, nl + 1)
            ActionProtocol.parseLine(line)?.let(onActionLine)
        }
        if (final && lineBuffer.isNotEmpty()) {
            val tail = lineBuffer.toString()
            lineBuffer.setLength(0)
            ActionProtocol.parseLine(tail)?.let(onActionLine)
        }
    }
}
