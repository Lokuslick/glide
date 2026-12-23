package dev.glide.android.net

import dev.glide.android.core.ActionProtocol
import dev.glide.android.model.ActionCommand
import dev.glide.android.model.ExecutionMode
import dev.glide.android.model.UiSnapshot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * WebSocket client for the optional companion Python Brain server (`ws://<host>:8765/ws`).
 * Streams compact line-by-line actions back as soon as each line is ready.
 */
class BrainWebSocketClient(
    private val onActionReceived: (ActionCommand, Long) -> Unit,
    private val onStepComplete: (String, Long) -> Unit,
    private val onStatusChange: (Boolean, String) -> Unit,
    private val onError: (String) -> Unit,
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private var socket: WebSocket? = null
    @Volatile
    private var isOpen = false
    private var currentUrl: String = ""
    private var connectDeferred: CompletableDeferred<Boolean>? = null

    fun isConnected(): Boolean = socket != null && isOpen

    suspend fun awaitConnected(url: String, timeoutMs: Long = 5000L): Boolean {
        val normalized = normalizeWsUrl(url)
        if (isConnected() && currentUrl == normalized) return true
        disconnect()
        val deferred = CompletableDeferred<Boolean>()
        connectDeferred = deferred
        openSocket(normalized)
        return withTimeoutOrNull(timeoutMs) { deferred.await() } ?: false
    }

    fun connect(url: String) {
        val normalized = normalizeWsUrl(url)
        if (isConnected() && currentUrl == normalized) return
        disconnect()
        openSocket(normalized)
    }

    private fun openSocket(url: String) {
        currentUrl = url
        val request = Request.Builder().url(url).build()
        socket = client.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    isOpen = true
                    connectDeferred?.complete(true)
                    connectDeferred = null
                    onStatusChange(true, "Connected to Glide Brain")
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    handleMessage(text)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    isOpen = false
                    socket = null
                    connectDeferred?.complete(false)
                    connectDeferred = null
                    onStatusChange(false, "Disconnected ($code)")
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    isOpen = false
                    socket = null
                    connectDeferred?.complete(false)
                    connectDeferred = null
                    onStatusChange(false, "Brain unreachable")
                    onError(t.message ?: "WebSocket connection failed")
                }
            },
        )
    }

    fun sendStep(
        goal: String,
        snapshot: UiSnapshot,
        history: List<String>,
        mode: ExecutionMode,
    ): Boolean {
        val ws = socket ?: return false
        val payload = JSONObject().apply {
            put("type", "step")
            put("request_id", UUID.randomUUID().toString())
            put("goal", goal)
            put("mode", mode.name.lowercase())
            put("history", JSONArray(history.takeLast(8)))
            put("snapshot", snapshot.toJson())
        }
        return ws.send(payload.toString())
    }

    fun sendCancel() {
        socket?.send(JSONObject().put("type", "cancel").toString())
    }

    fun disconnect() {
        isOpen = false
        connectDeferred?.complete(false)
        connectDeferred = null
        socket?.close(1000, "client closing")
        socket = null
    }

    private fun handleMessage(raw: String) {
        val msg = runCatching { JSONObject(raw) }.getOrNull() ?: return
        when (msg.optString("type")) {
            "hello", "status" -> {
                val provider = msg.optString("provider")
                val model = msg.optString("model")
                onStatusChange(true, "$provider:$model")
            }
            "action" -> {
                val dsl = msg.optString("dsl")
                val latency = msg.optDouble("latency_ms", 0.0).toLong()
                ActionProtocol.parseLine(dsl)?.let { onActionReceived(it, latency) }
            }
            "step_complete" -> {
                val totalMs = msg.optDouble("total_latency_ms", 0.0).toLong()
                val model = msg.optString("model", "brain")
                onStepComplete(model, totalMs)
            }
            "error" -> {
                onError(msg.optString("message", "Brain error"))
            }
        }
    }

    companion object {
        fun normalizeWsUrl(raw: String): String {
            var u = raw.trim()
            if (u.startsWith("http://")) u = "ws://" + u.removePrefix("http://")
            else if (u.startsWith("https://")) u = "wss://" + u.removePrefix("https://")
            else if (!u.startsWith("ws://") && !u.startsWith("wss://")) u = "ws://$u"
            if (!u.endsWith("/ws")) {
                u = u.trimEnd('/') + "/ws"
            }
            return u
        }
    }
}
