package dev.glide.android.data

import android.content.Context
import dev.glide.android.model.ExecutionMode
import dev.glide.android.model.ProviderMode

data class GlideSettings(
    val executionMode: ExecutionMode = ExecutionMode.DRY_RUN,
    val providerMode: ProviderMode = ProviderMode.DEMO,
    val brainWsUrl: String = "ws://10.0.2.2:8765/ws",
    val geminiApiKey: String = "",
    val geminiLiveModel: String = "models/gemini-2.0-flash-live-001",
    val strictSafety: Boolean = true,
    val redactSensitive: Boolean = true,
    val bargeInEnabled: Boolean = true,
    val speakResponses: Boolean = true,
    val sendMaskedScreenshots: Boolean = false,
    val privacyConsentAccepted: Boolean = false,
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
        geminiLiveModel = prefs.getString(KEY_GEMINI_MODEL, "models/gemini-2.0-flash-live-001").orEmpty(),
        strictSafety = prefs.getBoolean(KEY_STRICT_SAFETY, true),
        redactSensitive = prefs.getBoolean(KEY_REDACT, true),
        bargeInEnabled = prefs.getBoolean(KEY_BARGE_IN, true),
        speakResponses = prefs.getBoolean(KEY_SPEAK, true),
        sendMaskedScreenshots = prefs.getBoolean(KEY_SCREENSHOTS, false),
        privacyConsentAccepted = prefs.getBoolean(KEY_CONSENT, false),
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
            .apply()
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
    }
}
