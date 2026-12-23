package dev.glide.android.core

import dev.glide.android.model.UiBounds
import dev.glide.android.model.UiElement
import dev.glide.android.model.UiSnapshot

/**
 * Privacy-first sensitive field & secret redaction.
 * Mirrors `brain/glide_brain/redactor.py` and masks password/OTP/card fields
 * before screen trees or screenshots ever leave the device.
 */
object SecureFieldMask {
    private val SENSITIVE_HINTS = Regex(
        "\\b(password|passcode|passwd|pin\\s*code|secret|cvv|cvc|security\\s*code|" +
            "card\\s*number|credit\\s*card|debit\\s*card|routing\\s*number|iban|" +
            "ssn|social\\s*security|one[- ]time|otp|2fa|verification\\s*code|" +
            "api[- ]?key|private\\s*key|seed\\s*phrase|recovery\\s*phrase)\\b",
        RegexOption.IGNORE_CASE,
    )

    private val CREDIT_CARD_REGEX = Regex("\\b(?:\\d[ -]*?){13,19}\\b")
    private val API_KEY_REGEX = Regex(
        "\\b(?:sk-[A-Za-z0-9_-]{16,}|AIza[0-9A-Za-z_-]{20,}|ghp_[A-Za-z0-9]{20,}|xoxb-[A-Za-z0-9-]+)\\b",
    )
    private val OTP_INLINE_REGEX = Regex(
        "((?:code|otp|pin|passcode)\\s*(?:is|:)\\s*)(\\d{4,8})",
        RegexOption.IGNORE_CASE,
    )

    data class RedactionResult(
        val snapshot: UiSnapshot,
        val maskedCount: Int,
        val maskedBounds: List<UiBounds>,
    )

    fun redactText(input: String): Pair<String, Boolean> {
        if (input.isEmpty()) return input to false
        var changed = false
        var out = API_KEY_REGEX.replace(input) {
            changed = true
            "[REDACTED_KEY]"
        }
        out = CREDIT_CARD_REGEX.replace(out) {
            changed = true
            "[REDACTED_CARD]"
        }
        out = OTP_INLINE_REGEX.replace(out) { match ->
            changed = true
            "${match.groupValues[1]}[REDACTED_OTP]"
        }
        return out to changed
    }

    fun isSensitive(el: UiElement): Boolean {
        if (el.isPassword || el.redacted) return true
        val meta = "${el.viewId} ${el.contentDesc}"
        if (el.editable && SENSITIVE_HINTS.containsMatchIn(meta)) return true
        if (el.editable && SENSITIVE_HINTS.containsMatchIn(el.text)) return true
        return false
    }

    fun redact(snapshot: UiSnapshot): RedactionResult {
        var count = 0
        val bounds = mutableListOf<UiBounds>()
        val cleanElements = snapshot.elements.map { el ->
            if (isSensitive(el)) {
                count++
                if (el.bounds.width > 0 && el.bounds.height > 0) bounds.add(el.bounds)
                el.copy(text = "[REDACTED]", redacted = true)
            } else {
                val (cleanText, textChanged) = redactText(el.text)
                val (cleanDesc, descChanged) = redactText(el.contentDesc)
                if (textChanged || descChanged) {
                    count++
                    if (el.bounds.width > 0 && el.bounds.height > 0) bounds.add(el.bounds)
                    el.copy(text = cleanText, contentDesc = cleanDesc, redacted = true)
                } else {
                    el
                }
            }
        }
        return RedactionResult(
            snapshot = snapshot.copy(elements = cleanElements),
            maskedCount = count,
            maskedBounds = bounds,
        )
    }
}
