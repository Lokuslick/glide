package dev.glide.android.data

import android.content.Context
import dev.glide.android.model.ExecutionMode
import dev.glide.android.model.ProviderMode

data class GlideSettings(
    val executionMode: ExecutionMode = ExecutionMode.DRY_RUN,
    val providerMode: ProviderMode = ProviderMode.DEMO,
    val brainWsUrl: String = "ws://10.0.2.2:8765/ws",
    val geminiApiKey: String = "",
    val geminiLiveModel: String = "gemini-helium",
    val strictSafety: Boolean = true,
    val redactSensitive: Boolean = true,
    val bargeInEnabled: Boolean = true,
    val speakResponses: Boolean = true,
    val sendMaskedScreenshots: Boolean = false,
    val privacyConsentAccepted: Boolean = false,
    val maxAutoSteps: Int = 12,
    val autoContinueAfterConfirm: Boolean = true,
    val continuousListening: Boolean = true,
    val requireWakeWord: Boolean = false,
    val uiSettleTimeoutMs: Long = 900L,
)

class GlideSettingsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("glide_settings", Context.MODE_PRIVATE)

    fun load(): GlideSettings = GlideSettings(
        executionMode = runCatching {
            ExecutionMode.valueOf(prefs.getString(KEY_EXEC_MODE, ExecutionMode.DRY_RUN.name)!!)
        }.getOrDefault(ExecutionMode.DRY_RUN),
        providerMode = runCatching {
            ProviderMode.valueOf(prefs.getString(KEY_PROVIDER_MODE, ProviderMode.DEMO.name)!!)
        }.getOrDefault(ProviderMode.DEMO),
        brainWsUrl = prefs.getString(KEY_BRAIN_URL, "ws://10.0.2.2:8765/ws").orEmpty(),
        geminiApiKey = prefs.getString(KEY_GEMINI_KEY, "").orEmpty(),
        geminiLiveModel = migrateGeminiModel(prefs.getString(KEY_GEMINI_MODEL, "gemini-helium").orEmpty()),
        strictSafety = prefs.getBoolean(KEY_STRICT_SAFETY, true),
        redactSensitive = prefs.getBoolean(KEY_REDACT, true),
        bargeInEnabled = prefs.getBoolean(KEY_BARGE_IN, true),
        speakResponses = prefs.getBoolean(KEY_SPEAK, true),
        sendMaskedScreenshots = prefs.getBoolean(KEY_SCREENSHOTS, false),
        privacyConsentAccepted = prefs.getBoolean(KEY_CONSENT, false),
        maxAutoSteps = prefs.getInt(KEY_MAX_STEPS, 12).coerceIn(1, 30),
        autoContinueAfterConfirm = prefs.getBoolean(KEY_AUTO_CONTINUE, true),
        continuousListening = prefs.getBoolean(KEY_CONTINUOUS, true),
        requireWakeWord = prefs.getBoolean(KEY_WAKE_WORD, false),
        uiSettleTimeoutMs = prefs.getLong(KEY_SETTLE_MS, 900L).coerceIn(250L, 3000L),
    )

    fun save(settings: GlideSettings) {
        prefs.edit()
            .putString(KEY_EXEC_MODE, settings.executionMode.name)
            .putString(KEY_PROVIDER_MODE, settings.providerMode.name)
            .putString(KEY_BRAIN_URL, settings.brainWsUrl.trim())
            .putString(KEY_GEMINI_KEY, settings.geminiApiKey.trim())
            .putString(KEY_GEMINI_MODEL, settings.geminiLiveModel.trim())
            .putBoolean(KEY_STRICT_SAFETY, settings.strictSafety)
            .putBoolean(KEY_REDACT, settings.redactSensitive)
            .putBoolean(KEY_BARGE_IN, settings.bargeInEnabled)
            .putBoolean(KEY_SPEAK, settings.speakResponses)
            .putBoolean(KEY_SCREENSHOTS, settings.sendMaskedScreenshots)
            .putBoolean(KEY_CONSENT, settings.privacyConsentAccepted)
            .putInt(KEY_MAX_STEPS, settings.maxAutoSteps.coerceIn(1, 30))
            .putBoolean(KEY_AUTO_CONTINUE, settings.autoContinueAfterConfirm)
            .putBoolean(KEY_CONTINUOUS, settings.continuousListening)
            .putBoolean(KEY_WAKE_WORD, settings.requireWakeWord)
            .putLong(KEY_SETTLE_MS, settings.uiSettleTimeoutMs.coerceIn(250L, 3000L))
            .apply()
    }

    private fun migrateGeminiModel(raw: String): String {
        val cleaned = raw.trim().removePrefix("models/")
        return if (cleaned.isBlank() ||
            cleaned.startsWith("gemini-2.0") ||
            cleaned.startsWith("gemini-2.5") ||
            cleaned.startsWith("gemini-1.5")
        ) {
            "gemini-helium"
        } else {
            cleaned
        }
    }

    private companion object {
        const val KEY_EXEC_MODE = "exec_mode"
        const val KEY_PROVIDER_MODE = "provider_mode"
        const val KEY_BRAIN_URL = "brain_url"
        const val KEY_GEMINI_KEY = "gemini_key"
        const val KEY_GEMINI_MODEL = "gemini_model"
        const val KEY_STRICT_SAFETY = "strict_safety"
        const val KEY_REDACT = "redact_sensitive"
        const val KEY_BARGE_IN = "barge_in"
        const val KEY_SPEAK = "speak_responses"
        const val KEY_SCREENSHOTS = "send_masked_screenshots"
        const val KEY_CONSENT = "privacy_consent"
        const val KEY_MAX_STEPS = "max_auto_steps"
        const val KEY_AUTO_CONTINUE = "auto_continue_after_confirm"
        const val KEY_CONTINUOUS = "continuous_listening"
        const val KEY_WAKE_WORD = "require_wake_word"
        const val KEY_SETTLE_MS = "ui_settle_timeout_ms"
    }
}
