package dev.glide.android.core

import dev.glide.android.model.ActionCommand

/**
 * Line-by-line Action DSL parser.
 * Mirrors `brain/glide_brain/protocol.py` so both runtimes execute identical commands.
 */
object ActionProtocol {
    val VALID_VERBS = setOf(
        "TAP", "LONG_PRESS", "TYPE", "SCROLL", "SWIPE",
        "LAUNCH", "OPEN", "BACK", "HOME", "RECENTS",
        "NOTIFICATIONS", "QUICK_SETTINGS", "SAY", "WAIT", "DONE", "ASK",
    )

    private val VALID_DIRECTIONS = setOf("up", "down", "left", "right")
    private val ID_REGEX = Regex("^#(\\d+)$")
    private val BULLET_REGEX = Regex("^(?:[-*]|\\d+\\.)\\s+")

    fun parseLine(line: String): ActionCommand? {
        var cleaned = line.trim()
        if (cleaned.isEmpty() || cleaned.startsWith("//") || cleaned.startsWith("```")) {
            return null
        }
        cleaned = BULLET_REGEX.replace(cleaned, "").trim()
        if (cleaned.isEmpty()) return null

        val splitIdx = cleaned.indexOfFirst { it.isWhitespace() }
        val rawVerb = if (splitIdx == -1) cleaned else cleaned.substring(0, splitIdx)
        val verb = rawVerb.uppercase().trimEnd(':')
        val rest = if (splitIdx == -1) "" else cleaned.substring(splitIdx).trim()

        if (verb !in VALID_VERBS) return null

        return when (verb) {
            "BACK", "HOME", "RECENTS", "NOTIFICATIONS", "QUICK_SETTINGS" ->
                ActionCommand(verb = verb, rawLine = cleaned)

            "TAP", "LONG_PRESS" -> parseTap(verb, rest, cleaned)
            "TYPE" -> parseType(rest, cleaned)
            "SCROLL" -> parseScroll(rest, cleaned)
            "SWIPE" -> parseSwipe(rest, cleaned)
            "LAUNCH", "OPEN", "SAY", "DONE", "ASK" -> {
                if (rest.isEmpty()) return null
                ActionCommand(verb = verb, text = unquote(rest), rawLine = cleaned)
            }
            "WAIT" -> {
                val ms = rest.toDoubleOrNull()?.toInt() ?: 500
                ActionCommand(verb = "WAIT", durationMs = ms.coerceIn(100, 10_000), rawLine = cleaned)
            }
            else -> null
        }
    }

    fun parseBlock(text: String): List<ActionCommand> =
        text.lineSequence().mapNotNull(::parseLine).toList()

    private fun parseTap(verb: String, rest: String, raw: String): ActionCommand? {
        if (rest.isEmpty()) return null
        val firstToken = rest.split(Regex("\\s+")).first()
        val targetId = parseTargetId(firstToken)
        if (targetId != null) {
            return ActionCommand(verb = verb, targetId = targetId, rawLine = raw)
        }
        val coords = rest.replace(',', ' ').trim().split(Regex("\\s+"))
        if (coords.size >= 2) {
            val x = coords[0].toDoubleOrNull()?.toInt() ?: return null
            val y = coords[1].toDoubleOrNull()?.toInt() ?: return null
            return ActionCommand(verb = verb, x = x, y = y, rawLine = raw)
        }
        return null
    }

    private fun parseType(rest: String, raw: String): ActionCommand? {
        if (rest.isEmpty()) return null
        val firstSpace = rest.indexOfFirst { it.isWhitespace() }
        val firstToken = if (firstSpace == -1) rest else rest.substring(0, firstSpace)
        val targetId = parseTargetId(firstToken)
        return if (targetId != null) {
            val payload = if (firstSpace == -1) "" else unquote(rest.substring(firstSpace).trim())
            ActionCommand(verb = "TYPE", targetId = targetId, text = payload, rawLine = raw)
        } else {
            ActionCommand(verb = "TYPE", text = unquote(rest), rawLine = raw)
        }
    }

    private fun parseScroll(rest: String, raw: String): ActionCommand {
        var direction = "down"
        var targetId: Int? = null
        rest.split(Regex("\\s+")).filter { it.isNotEmpty() }.forEach { token ->
            val low = token.lowercase()
            if (low in VALID_DIRECTIONS) {
                direction = low
            } else {
                parseTargetId(token)?.let { targetId = it }
            }
        }
        return ActionCommand(verb = "SCROLL", direction = direction, targetId = targetId, rawLine = raw)
    }

    private fun parseSwipe(rest: String, raw: String): ActionCommand? {
        val parts = rest.replace(',', ' ').trim().split(Regex("\\s+"))
        if (parts.size < 4) return null
        val x1 = parts[0].toDoubleOrNull()?.toInt() ?: return null
        val y1 = parts[1].toDoubleOrNull()?.toInt() ?: return null
        val x2 = parts[2].toDoubleOrNull()?.toInt() ?: return null
        val y2 = parts[3].toDoubleOrNull()?.toInt() ?: return null
        val duration = parts.getOrNull(4)?.toDoubleOrNull()?.toInt() ?: 300
        return ActionCommand(
            verb = "SWIPE",
            x = x1,
            y = y1,
            x2 = x2,
            y2 = y2,
            durationMs = duration.coerceIn(100, 3_000),
            rawLine = raw,
        )
    }

    private fun parseTargetId(token: String): Int? =
        ID_REGEX.matchEntire(token.trim())?.groupValues?.get(1)?.toIntOrNull()

    private fun unquote(text: String): String {
        val s = text.trim()
        if (s.length >= 2 && ((s.startsWith('"') && s.endsWith('"')) || (s.startsWith('\'') && s.endsWith('\'')))) {
            return s.substring(1, s.length - 1)
                .replace("\\\"", "\"")
                .replace("\\'", "'")
                .replace("\\\\", "\\")
        }
        return s
    }
}
