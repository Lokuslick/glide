package dev.glide.android.agent

import android.content.Context
import dev.glide.android.core.DryRunPlanner
import dev.glide.android.core.SafetyGatekeeper
import dev.glide.android.core.SecureFieldMask
import dev.glide.android.data.GlideSettings
import dev.glide.android.data.GlideSettingsStore
import dev.glide.android.model.ActionCommand
import dev.glide.android.model.AgentState
import dev.glide.android.model.ExecutionMode
import dev.glide.android.model.PendingConfirmation
import dev.glide.android.model.ProviderMode
import dev.glide.android.model.RiskLevel
import dev.glide.android.model.TraceEntry
import dev.glide.android.model.UiBounds
import dev.glide.android.model.UiElement
import dev.glide.android.model.UiSnapshot
import dev.glide.android.net.BrainWebSocketClient
import dev.glide.android.net.GeminiLiveClient
import dev.glide.android.service.GlideAccessibilityService
import dev.glide.android.voice.VoiceLiveEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/**
 * Central orchestrator linking VoiceLiveEngine, AccessibilityService,
 * SecureFieldMask, SafetyGatekeeper, and pluggable planning backends.
 */
class GlideAgentController(context: Context) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val settingsStore = GlideSettingsStore(appContext)
    private val traceIdSeq = AtomicLong(1L)

    private val _settings = MutableStateFlow(settingsStore.load())
    val settings: StateFlow<GlideSettings> = _settings.asStateFlow()

    private val _agentState = MutableStateFlow(AgentState.IDLE)
    val agentState: StateFlow<AgentState> = _agentState.asStateFlow()

    private val _liveTranscript = MutableStateFlow("")
    val liveTranscript: StateFlow<String> = _liveTranscript.asStateFlow()

    private val _lastResponse = MutableStateFlow("Tap the mic or type a command to start.")
    val lastResponse: StateFlow<String> = _lastResponse.asStateFlow()

    private val _connectionStatus = MutableStateFlow("Offline Demo ready")
    val connectionStatus: StateFlow<String> = _connectionStatus.asStateFlow()

    private val _trace = MutableStateFlow<List<TraceEntry>>(emptyList())
    val trace: StateFlow<List<TraceEntry>> = _trace.asStateFlow()

    private val _pendingConfirmation = MutableStateFlow<PendingConfirmation?>(null)
    val pendingConfirmation: StateFlow<PendingConfirmation?> = _pendingConfirmation.asStateFlow()

    private val _maskedFieldCount = MutableStateFlow(0)
    val maskedFieldCount: StateFlow<Int> = _maskedFieldCount.asStateFlow()

    private val _voiceActive = MutableStateFlow(false)
    val voiceActive: StateFlow<Boolean> = _voiceActive.asStateFlow()

    private val history = mutableListOf<String>()
    private var activeSnapshot: UiSnapshot = UiSnapshot()
    private var lastCommandStartMs = 0L

    private val voiceEngine = VoiceLiveEngine(
        context = appContext,
        onPartialTranscript = { _liveTranscript.value = it },
        onFinalUtterance = { utterance ->
            _liveTranscript.value = utterance
            submitCommand(utterance)
        },
        onBargeInStop = { trigger ->
            if (_settings.value.bargeInEnabled) {
                emergencyStop("Voice interrupt: \"$trigger\"")
            }
        },
        onListeningChanged = { listening ->
            if (listening && _agentState.value != AgentState.AWAITING_CONFIRM) {
                setState(AgentState.LISTENING)
            }
        },
        onSpeakingChanged = { speaking ->
            if (speaking) {
                setState(AgentState.SPEAKING)
            } else if (_agentState.value == AgentState.SPEAKING) {
                setState(if (_voiceActive.value) AgentState.LISTENING else AgentState.IDLE)
            }
        },
        onError = { err ->
            _lastResponse.value = err
            setState(AgentState.ERROR, err)
        },
    )

    private val brainClient = BrainWebSocketClient(
        onActionReceived = { cmd, latencyMs ->
            scope.launch { handlePlannedCommand(cmd, activeSnapshot, latencyMs) }
        },
        onStepComplete = { model, totalMs ->
            _connectionStatus.value = "Brain ($model) · ${totalMs}ms"
            if (_agentState.value == AgentState.THINKING) {
                setState(if (_voiceActive.value) AgentState.LISTENING else AgentState.IDLE)
            }
        },
        onStatusChange = { _, status -> _connectionStatus.value = status },
        onError = { err ->
            _lastResponse.value = err
            setState(AgentState.ERROR, err)
        },
    )

    private val geminiLiveClient = GeminiLiveClient(
        onActionLine = { cmd ->
            val latency = (System.currentTimeMillis() - lastCommandStartMs).coerceAtLeast(1L)
            scope.launch { handlePlannedCommand(cmd, activeSnapshot, latency) }
        },
        onTextChunk = { /* parsed line-by-line above */ },
        onStatusChange = { _, status -> _connectionStatus.value = status },
        onError = { err ->
            _lastResponse.value = err
            setState(AgentState.ERROR, err)
        },
    )

    fun updateSettings(transform: (GlideSettings) -> GlideSettings) {
        val updated = transform(_settings.value)
        _settings.value = updated
        settingsStore.save(updated)
        if (updated.providerMode == ProviderMode.DEMO) {
            _connectionStatus.value = "Offline Demo ready"
        }
    }

    fun toggleVoiceLive() {
        if (_voiceActive.value) {
            _voiceActive.value = false
            voiceEngine.stopListening()
            setState(AgentState.IDLE)
        } else {
            _voiceActive.value = true
            voiceEngine.startListening(continuous = true)
            setState(AgentState.LISTENING)
        }
    }

    fun submitCommand(goal: String) {
        val trimmed = goal.trim()
        if (trimmed.isEmpty()) return
        val cfg = _settings.value
        val needsRemote = cfg.providerMode != ProviderMode.DEMO
        if (needsRemote && !cfg.privacyConsentAccepted) {
            _lastResponse.value = "Accept privacy consent before sending screen context remotely."
            setState(AgentState.PAUSED)
            return
        }

        lastCommandStartMs = System.currentTimeMillis()
        _liveTranscript.value = trimmed
        setState(AgentState.THINKING)

        scope.launch {
            val rawSnap = GlideAccessibilityService.instance.value?.captureSnapshot() ?: sampleFallbackSnapshot()
            val redaction = if (cfg.redactSensitive) {
                SecureFieldMask.redact(rawSnap)
            } else {
                SecureFieldMask.RedactionResult(rawSnap, 0, emptyList())
            }
            _maskedFieldCount.value = redaction.maskedCount

            val screenshotB64 = if (needsRemote && cfg.sendMaskedScreenshots) {
                GlideAccessibilityService.instance.value?.captureMaskedScreenshot(redaction.maskedBounds)
            } else {
                null
            }
            val finalSnapshot = redaction.snapshot.copy(screenshotB64 = screenshotB64)
            activeSnapshot = finalSnapshot

            when (cfg.providerMode) {
                ProviderMode.DEMO -> {
                    val commands = DryRunPlanner.plan(trimmed, finalSnapshot)
                    val latency = (System.currentTimeMillis() - lastCommandStartMs).coerceAtLeast(1L)
                    commands.forEach { cmd ->
                        handlePlannedCommand(cmd, finalSnapshot, latency)
                    }
                    if (_agentState.value == AgentState.THINKING) {
                        setState(if (_voiceActive.value) AgentState.LISTENING else AgentState.IDLE)
                    }
                }
                ProviderMode.BRAIN_SERVER -> {
                    brainClient.connect(cfg.brainWsUrl)
                    val sent = brainClient.sendStep(trimmed, finalSnapshot, history, cfg.executionMode)
                    if (!sent) {
                        _lastResponse.value = "Connecting to Brain server… retry once connected."
                    }
                }
                ProviderMode.GEMINI_LIVE -> {
                    geminiLiveClient.connect(cfg.geminiApiKey, cfg.geminiLiveModel)
                    geminiLiveClient.sendTurn(trimmed, finalSnapshot)
                }
            }
        }
    }

    fun resolveConfirmation(approved: Boolean) {
        val pending = _pendingConfirmation.value ?: return
        _pendingConfirmation.value = null
        GlideAccessibilityService.instance.value?.overlayHud?.dismissConfirmation()
        if (!approved) {
            appendTrace(pending.command.toDsl(), pending.decision.level, "DENIED", pending.decision.reason, 0L)
            _lastResponse.value = "Denied: ${pending.command.toDsl()}"
            setState(AgentState.IDLE)
            return
        }
        executeNow(pending.command, pending.snapshot, pending.decision.level, 0L)
    }

    fun emergencyStop(reason: String = "Stopped by user") {
        _voiceActive.value = false
        voiceEngine.stopListening()
        voiceEngine.stopSpeaking()
        brainClient.sendCancel()
        _pendingConfirmation.value = null
        GlideAccessibilityService.instance.value?.overlayHud?.dismissConfirmation()
        _lastResponse.value = reason
        appendTrace("STOP", RiskLevel.SAFE, "HALTED", reason, 0L)
        setState(AgentState.PAUSED, "Stopped")
    }

    fun clearTrace() {
        _trace.value = emptyList()
        history.clear()
    }

    fun destroy() {
        voiceEngine.destroy()
        brainClient.disconnect()
        geminiLiveClient.disconnect()
    }

    private fun handlePlannedCommand(cmd: ActionCommand, snapshot: UiSnapshot, latencyMs: Long) {
        val cfg = _settings.value
        if (cmd.verb == "SAY" || cmd.verb == "ASK" || cmd.verb == "DONE") {
            val spoken = cmd.text.orEmpty()
            _lastResponse.value = spoken
            if (cfg.speakResponses && spoken.isNotBlank()) {
                voiceEngine.speak(spoken)
            }
            appendTrace(cmd.toDsl(), RiskLevel.SAFE, cmd.verb, spoken, latencyMs)
            return
        }

        val decision = SafetyGatekeeper.classify(cmd, snapshot, strict = cfg.strictSafety)
        if (decision.isBlocked) {
            appendTrace(cmd.toDsl(), decision.level, "BLOCKED", decision.reason, latencyMs)
            _lastResponse.value = "Blocked: ${decision.reason}"
            return
        }

        val targetBounds = cmd.targetId?.let { snapshot.findElement(it)?.bounds }
        if (targetBounds != null) {
            GlideAccessibilityService.instance.value?.overlayHud?.showTargetHighlight(
                targetBounds,
                cmd.toDsl(),
            )
        }

        if (cfg.executionMode == ExecutionMode.DRY_RUN || cfg.executionMode == ExecutionMode.GUIDE) {
            appendTrace(cmd.toDsl(), decision.level, cfg.executionMode.name, "Preview only — no tap sent", latencyMs)
            history.add("${cmd.toDsl()} [preview]")
            return
        }

        if (decision.needsConfirmation) {
            val pending = PendingConfirmation(cmd, decision, snapshot)
            _pendingConfirmation.value = pending
            setState(AgentState.AWAITING_CONFIRM)
            GlideAccessibilityService.instance.value?.overlayHud?.showConfirmation(pending)
            appendTrace(cmd.toDsl(), decision.level, "CONFIRM", decision.reason, latencyMs)
            if (cfg.speakResponses) {
                voiceEngine.speak("Confirmation required before ${cmd.verb.lowercase()}.")
            }
            return
        }

        executeNow(cmd, snapshot, decision.level, latencyMs)
    }

    private fun executeNow(cmd: ActionCommand, snapshot: UiSnapshot, risk: RiskLevel, latencyMs: Long) {
        val service = GlideAccessibilityService.instance.value
        if (service == null) {
            appendTrace(cmd.toDsl(), risk, "NO_SERVICE", "Enable Glide Accessibility Service first", latencyMs)
            _lastResponse.value = "Enable Glide in Accessibility Settings to run live actions."
            return
        }
        setState(AgentState.ACTING)
        val (ok, detail) = service.executeAction(cmd, snapshot)
        history.add("${cmd.toDsl()} -> $detail")
        appendTrace(cmd.toDsl(), risk, if (ok) "OK" else "FAIL", detail, latencyMs)
        setState(if (_voiceActive.value) AgentState.LISTENING else AgentState.IDLE)
    }

    private fun setState(state: AgentState, subtitle: String = "") {
        _agentState.value = state
        GlideAccessibilityService.instance.value?.overlayHud?.updateState(state, subtitle)
    }

    private fun appendTrace(dsl: String, risk: RiskLevel, status: String, detail: String, latencyMs: Long) {
        val entry = TraceEntry(
            id = traceIdSeq.getAndIncrement(),
            timestampMs = System.currentTimeMillis(),
            dsl = dsl,
            risk = risk,
            status = status,
            detail = detail,
            latencyMs = latencyMs,
        )
        _trace.value = (listOf(entry) + _trace.value).take(80)
    }

    private fun sampleFallbackSnapshot(): UiSnapshot = UiSnapshot(
        packageName = "com.android.settings",
        activityName = ".Settings",
        screenWidth = 1080,
        screenHeight = 2400,
        elements = listOf(
            UiElement(1, "android.widget.EditText", "Search settings", clickable = true, editable = true, bounds = UiBounds(60, 180, 1020, 300)),
            UiElement(2, "android.widget.TextView", "Network & internet", clickable = true, bounds = UiBounds(60, 380, 1020, 520)),
            UiElement(3, "android.widget.TextView", "Wi-Fi", clickable = true, bounds = UiBounds(60, 540, 1020, 680)),
            UiElement(4, "android.widget.TextView", "Connected devices", clickable = true, bounds = UiBounds(60, 700, 1020, 840)),
            UiElement(5, "android.widget.EditText", "sample-password", viewId = "id/password", editable = true, isPassword = true, bounds = UiBounds(60, 860, 1020, 980)),
            UiElement(6, "android.widget.Button", "Pay now", clickable = true, bounds = UiBounds(60, 1020, 500, 1140)),
        ),
    )
}
