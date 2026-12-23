package dev.glide.android.model

import org.json.JSONArray
import org.json.JSONObject

enum class ExecutionMode(val label: String, val description: String) {
    ACT("Act", "Executes safe actions live; asks before risky ones."),
    GUIDE("Guide", "Highlights targets on screen without tapping."),
    DRY_RUN("Dry Run", "Zero-key local planner & visual preview only."),
}

enum class ProviderMode(val label: String, val description: String) {
    DEMO("Offline Demo", "Zero-key local heuristic planner for testing."),
    GEMINI_LIVE("Gemini Live", "Direct full-duplex voice + actions via Gemini Live API."),
    BRAIN_SERVER("Brain Server", "Multi-model router (OpenAI, Claude, Gemini, Ollama, etc.)."),
}

enum class AgentState(val label: String) {
    IDLE("Ready"),
    LISTENING("Listening"),
    THINKING("Planning"),
    SPEAKING("Speaking"),
    ACTING("Acting"),
    AWAITING_CONFIRM("Confirm Action"),
    PAUSED("Stopped"),
    ERROR("Error"),
}

enum class RiskLevel {
    SAFE,
    CAUTION,
    CONFIRM_REQUIRED,
    BLOCKED,
}

data class SafetyDecision(
    val level: RiskLevel,
    val reason: String,
    val targetLabel: String = "",
) {
    val needsConfirmation: Boolean get() = level == RiskLevel.CONFIRM_REQUIRED
    val isBlocked: Boolean get() = level == RiskLevel.BLOCKED
}

data class UiBounds(
    val left: Int = 0,
    val top: Int = 0,
    val right: Int = 0,
    val bottom: Int = 0,
) {
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)

    fun toJson(): JSONObject = JSONObject().apply {
        put("left", left)
        put("top", top)
        put("right", right)
        put("bottom", bottom)
    }
}

data class UiElement(
    val id: Int,
    val className: String = "",
    val text: String = "",
    val contentDesc: String = "",
    val viewId: String = "",
    val bounds: UiBounds = UiBounds(),
    val clickable: Boolean = false,
    val editable: Boolean = false,
    val scrollable: Boolean = false,
    val checkable: Boolean = false,
    val checked: Boolean = false,
    val focused: Boolean = false,
    val isPassword: Boolean = false,
    val enabled: Boolean = true,
    val redacted: Boolean = false,
) {
    fun label(): String =
        if (redacted) "[REDACTED]" else listOf(text, contentDesc, viewId, className).firstOrNull { it.isNotBlank() }.orEmpty()

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("class_name", className)
        put("text", text)
        put("content_desc", contentDesc)
        put("view_id", viewId)
        put("bounds", bounds.toJson())
        put("clickable", clickable)
        put("editable", editable)
        put("scrollable", scrollable)
        put("checkable", checkable)
        put("checked", checked)
        put("focused", focused)
        put("is_password", isPassword)
        put("enabled", enabled)
        put("redacted", redacted)
    }

    fun toPromptLine(): String {
        val flags = buildList {
            if (clickable) add("click")
            if (editable) add("edit")
            if (scrollable) add("scroll")
            if (checkable) add(if (checked) "checked" else "unchecked")
            if (focused) add("focused")
            if (isPassword || redacted) add("SENSITIVE")
            if (!enabled) add("disabled")
        }
        val shortClass = className.substringAfterLast('.').ifBlank { "Node" }
        return buildString {
            append("#$id [$shortClass]")
            if (text.isNotBlank()) append(" text=\"$text\"")
            if (contentDesc.isNotBlank() && contentDesc != text) append(" desc=\"$contentDesc\"")
            if (viewId.isNotBlank()) append(" id=${viewId.substringAfterLast('/')}")
            if (flags.isNotEmpty()) append(" (${flags.joinToString(",")})")
            if (bounds.width > 0 && bounds.height > 0) {
                append(" @${bounds.left},${bounds.top}-${bounds.right},${bounds.bottom}")
            }
        }
    }
}

data class UiSnapshot(
    val packageName: String = "",
    val activityName: String = "",
    val screenWidth: Int = 1080,
    val screenHeight: Int = 2400,
    val elements: List<UiElement> = emptyList(),
    val timestampMs: Long = System.currentTimeMillis(),
    val screenshotB64: String? = null,
) {
    fun findElement(id: Int): UiElement? = elements.firstOrNull { it.id == id }

    /** Compact structural signature for detecting when the screen changes or stalls. */
    fun fingerprint(): String {
        val sample = elements.take(12).joinToString("|") { "${it.id}:${it.label().take(16)}" }
        return "$packageName#$activityName#${elements.size}#$sample"
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("package_name", packageName)
        put("activity_name", activityName)
        put("screen_width", screenWidth)
        put("screen_height", screenHeight)
        put("timestamp_ms", timestampMs)
        put("elements", JSONArray().apply { elements.forEach { put(it.toJson()) } })
        if (!screenshotB64.isNullOrBlank()) {
            put("screenshot_b64", screenshotB64)
        }
    }

    fun toPromptText(maxElements: Int = 90): String {
        val slice = elements.take(maxElements)
        return buildString {
            appendLine("APP: ${packageName.ifBlank { "unknown" }}${if (activityName.isNotBlank()) " ($activityName)" else ""}")
            appendLine("SCREEN: ${screenWidth}x$screenHeight")
            appendLine("ELEMENTS (${slice.size}/${elements.size}):")
            slice.forEach { appendLine(it.toPromptLine()) }
        }.trimEnd()
    }
}

data class ActionCommand(
    val verb: String,
    val targetId: Int? = null,
    val x: Int? = null,
    val y: Int? = null,
    val x2: Int? = null,
    val y2: Int? = null,
    val text: String? = null,
    val direction: String? = null,
    val durationMs: Int? = null,
    val rawLine: String = "",
) {
    fun toDsl(): String = when (verb) {
        "BACK", "HOME", "RECENTS", "NOTIFICATIONS", "QUICK_SETTINGS" -> verb
        "TAP", "LONG_PRESS" -> if (targetId != null) "$verb #$targetId" else "$verb ${x ?: 0} ${y ?: 0}"
        "TYPE" -> {
            val escaped = (text ?: "").replace("\\", "\\\\").replace("\"", "\\\"")
            if (targetId != null) "TYPE #$targetId \"$escaped\"" else "TYPE \"$escaped\""
        }
        "SCROLL" -> {
            val base = "SCROLL ${direction ?: "down"}"
            if (targetId != null) "$base #$targetId" else base
        }
        "SWIPE" -> "SWIPE ${x ?: 0} ${y ?: 0} ${x2 ?: 0} ${y2 ?: 0}"
        "LAUNCH", "OPEN", "SAY", "DONE", "ASK" -> {
            val escaped = (text ?: "").replace("\\", "\\\\").replace("\"", "\\\"")
            "$verb \"$escaped\""
        }
        "WAIT" -> "WAIT ${durationMs ?: 500}"
        else -> rawLine
    }
}

data class PendingConfirmation(
    val command: ActionCommand,
    val decision: SafetyDecision,
    val snapshot: UiSnapshot,
)

data class TraceEntry(
    val id: Long,
    val timestampMs: Long,
    val dsl: String,
    val risk: RiskLevel,
    val status: String,
    val detail: String = "",
    val latencyMs: Long = 0L,
)
