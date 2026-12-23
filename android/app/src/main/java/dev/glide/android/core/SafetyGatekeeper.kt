package dev.glide.android.core

import dev.glide.android.model.ActionCommand
import dev.glide.android.model.RiskLevel
import dev.glide.android.model.SafetyDecision
import dev.glide.android.model.UiSnapshot

/**
 * Deterministic safety gatekeeper for Android actions.
 * Mirrors `brain/glide_brain/gatekeeper.py`.
 */
object SafetyGatekeeper {
    private val CONFIRM_KEYWORDS = Regex(
        "\\b(pay|pay\\s+now|purchase|buy\\s+now|place\\s+order|checkout|confirm\\s+order|" +
            "send|send\\s+money|transfer|wire|upi|venmo|paypal|" +
            "delete|remove\\s+account|erase|wipe|factory\\s+reset|reset\\s+phone|" +
            "uninstall|clear\\s+data|format|deactivate|" +
            "post|publish|tweet|submit|book\\s+now|confirm\\s+booking|approve|authorize)\\b",
        RegexOption.IGNORE_CASE,
    )

    private val BLOCKED_PACKAGES = Regex(
        "(com\\.android\\.settings\\.password|biometricprompt|keyguard|com\\.android\\.packageinstaller)",
        RegexOption.IGNORE_CASE,
    )

    private val SENSITIVE_PACKAGES = Regex(
        "(bank|wallet|paypal|venmo|gpay|paytm|phonepe|stripe|coinbase|robinhood|authenticator|1password|bitwarden|lastpass)",
        RegexOption.IGNORE_CASE,
    )

    private val BLOCKED_TEXT = Regex(
        "\\b(factory\\s+reset|erase\\s+all\\s+data|disable\\s+play\\s+protect|install\\s+unknown\\s+apps)\\b",
        RegexOption.IGNORE_CASE,
    )

    fun classify(
        command: ActionCommand,
        snapshot: UiSnapshot? = null,
        strict: Boolean = true,
    ): SafetyDecision {
        val verb = command.verb.uppercase()
        if (verb in setOf("SAY", "DONE", "ASK", "WAIT")) {
            return SafetyDecision(RiskLevel.SAFE, "Non-mutating communication or wait action.")
        }
        if (verb in setOf("BACK", "HOME", "RECENTS", "NOTIFICATIONS", "QUICK_SETTINGS", "SCROLL", "SWIPE")) {
            return SafetyDecision(RiskLevel.SAFE, "Navigation action ($verb).")
        }
        if (verb in setOf("LAUNCH", "OPEN")) {
            val target = command.text.orEmpty()
            return if (SENSITIVE_PACKAGES.containsMatchIn(target)) {
                SafetyDecision(RiskLevel.CAUTION, "Opening sensitive app ($target).", target)
            } else {
                SafetyDecision(RiskLevel.SAFE, "Opening app ($target).", target)
            }
        }

        val targetEl = command.targetId?.let { snapshot?.findElement(it) }
        val targetLabel = targetEl?.label() ?: command.text.orEmpty()
        val pkg = snapshot?.packageName.orEmpty()

        if (targetEl != null && (targetEl.isPassword || targetEl.redacted)) {
            return SafetyDecision(
                RiskLevel.BLOCKED,
                "Blocked interaction with a password or redacted sensitive field.",
                targetLabel,
            )
        }
        if (pkg.isNotBlank() && BLOCKED_PACKAGES.containsMatchIn(pkg)) {
            return SafetyDecision(
                RiskLevel.BLOCKED,
                "Blocked automated action inside security-critical screen ($pkg).",
                targetLabel,
            )
        }

        val combined = "$targetLabel ${command.text.orEmpty()} ${targetEl?.viewId.orEmpty()}"
        if (BLOCKED_TEXT.containsMatchIn(combined)) {
            return SafetyDecision(
                RiskLevel.BLOCKED,
                "Blocked destructive system security action.",
                targetLabel,
            )
        }

        if (verb in setOf("TAP", "LONG_PRESS") && CONFIRM_KEYWORDS.containsMatchIn(combined)) {
            return SafetyDecision(
                RiskLevel.CONFIRM_REQUIRED,
                "Action matches high-impact trigger: '$targetLabel'.",
                targetLabel,
            )
        }

        if (strict && pkg.isNotBlank() && SENSITIVE_PACKAGES.containsMatchIn(pkg) &&
            verb in setOf("TAP", "LONG_PRESS", "TYPE")
        ) {
            return SafetyDecision(
                RiskLevel.CONFIRM_REQUIRED,
                "Action inside sensitive app ($pkg) requires confirmation.",
                targetLabel,
            )
        }

        if (verb == "TYPE" && targetEl != null && targetEl.editable) {
            return SafetyDecision(
                RiskLevel.CAUTION,
                "Typing into editable field '$targetLabel'.",
                targetLabel,
            )
        }

        return SafetyDecision(RiskLevel.SAFE, "Standard UI action ($verb).", targetLabel)
    }
}
