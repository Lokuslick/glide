package dev.glide.android.core

import dev.glide.android.model.ActionCommand
import dev.glide.android.model.UiSnapshot

/**
 * Zero-key offline heuristic planner so users can try Voice Live + Guide/Dry Run
 * immediately on-device without configuring an API key or Python server.
 */
object DryRunPlanner {
    private val APP_SYNONYMS = mapOf(
        "settings" to "Settings",
        "camera" to "Camera",
        "chrome" to "Chrome",
        "browser" to "Chrome",
        "messages" to "Messages",
        "sms" to "Messages",
        "phone" to "Phone",
        "dialer" to "Phone",
        "clock" to "Clock",
        "alarm" to "Clock",
        "youtube" to "YouTube",
        "maps" to "Maps",
        "calculator" to "Calculator",
        "calendar" to "Calendar",
        "spotify" to "Spotify",
        "whatsapp" to "WhatsApp",
    )

    private val STOP_WORDS = setOf(
        "the", "and", "for", "tap", "click", "press", "please", "can", "you", "this", "to", "on", "in", "it", "my",
    )

    private val TOKEN_REGEX = Regex("[a-z0-9]+")
    private val OPEN_REGEX = Regex("\\b(?:open|launch|start)\\s+([a-z0-9 ]+)")
    private val TYPE_REGEX = Regex("\\b(?:type|enter|search(?: for)?)\\s+\"?([^\"]+)\"?", RegexOption.IGNORE_CASE)

    fun plan(goal: String, snapshot: UiSnapshot): List<ActionCommand> {
        val raw = goal.trim()
        val g = raw.lowercase()
        val dsl = when {
            "go home" in g || "home screen" in g ->
                "SAY \"Going home\"\nHOME\nDONE \"Returned home\""
            "go back" in g || g == "back" ->
                "SAY \"Going back\"\nBACK\nDONE \"Navigated back\""
            "notification" in g ->
                "SAY \"Opening notifications\"\nNOTIFICATIONS\nDONE \"Opened notifications\""
            "quick settings" in g ->
                "SAY \"Opening quick settings\"\nQUICK_SETTINGS\nDONE \"Opened quick settings\""
            "recents" in g || "switch app" in g ->
                "SAY \"Showing recent apps\"\nRECENTS\nDONE \"Opened recent apps\""
            "scroll up" in g ->
                "SAY \"Scrolling up\"\nSCROLL up\nDONE \"Scrolled up\""
            "scroll down" in g || "scroll" in g ->
                "SAY \"Scrolling down\"\nSCROLL down\nDONE \"Scrolled down\""
            else -> planDynamic(raw, g, snapshot)
        }
        return ActionProtocol.parseBlock(dsl)
    }

    private fun planDynamic(raw: String, lower: String, snapshot: UiSnapshot): String {
        OPEN_REGEX.find(lower)?.let { match ->
            val requested = match.groupValues[1].trim()
            APP_SYNONYMS.entries.firstOrNull { (key, _) -> key in requested }?.let { (_, appName) ->
                return "SAY \"Opening $appName\"\nOPEN \"$appName\"\nDONE \"Opening $appName\""
            }
        }

        TYPE_REGEX.find(raw)?.let { match ->
            val query = match.groupValues[1].trim()
            val editable = snapshot.elements.firstOrNull { it.editable && !it.isPassword && !it.redacted }
            if (editable != null) {
                return "SAY \"Typing $query\"\nTYPE #${editable.id} \"$query\"\nDONE \"Typed into #${editable.id}\""
            }
        }

        val queryTokens = TOKEN_REGEX.findAll(lower)
            .map { it.value }
            .filter { it.length >= 2 && it !in STOP_WORDS }
            .toSet()

        val best = snapshot.elements
            .filter { !it.isPassword && !it.redacted }
            .mapNotNull { el ->
                val labelTokens = TOKEN_REGEX.findAll(el.label().lowercase()).map { it.value }.toSet()
                val overlap = (queryTokens intersect labelTokens).size
                if (overlap == 0) return@mapNotNull null
                val score = overlap + if (el.clickable) 1 else 0
                el to score
            }
            .maxByOrNull { it.second }
            ?.first

        if (best != null) {
            val shortLabel = best.label().take(28)
            return "SAY \"Targeting $shortLabel\"\nTAP #${best.id}\nDONE \"Targeted #${best.id} ($shortLabel)\""
        }

        return "SAY \"I couldn't find that control on screen\"\nASK \"Which app or button should I tap?\""
    }
}
