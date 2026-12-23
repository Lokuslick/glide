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
import dev.glide.android.service.GlideForegroundService
import dev.glide.android.voice.VoiceLiveEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong

/**
 * Central orchestrator for Glide v0.2:
 * - Always-on continuous Voice Live listening (ForegroundService + auto re-arm until STOP)
 * - True multi-step autonomous loop: observe -> redact -> plan -> gate -> execute -> waitForUiSettle -> repeat
 * - Stall guard (stops if screen fingerprint + action repeat 3x)
 * - Confirmation pause & resume (Allow executes and continues remaining steps automatically)
 * - Mid-task voice steering (new spoken goal cancels old loop and pivots immediately)
 */
class GlideAgentController(context: Context) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val settingsStore = GlideSettingsStore(appContext)
    private val traceIdSeq = AtomicLong(1L)
    private val runGeneration = AtomicLong(0L)

    private val _settings = MutableStateFlow(settingsStore.load())
    val settings: StateFlow<GlideSettings> = _settings.asStateFlow()

    private val _agentState = MutableStateFlow(AgentState.IDLE)
    val agentState: StateFlow<AgentState> = _agentState.asStateFlow()

    private val _liveTranscript = MutableStateFlow("")
    val liveTranscript: StateFlow<String> = _liveTranscript.asStateFlow()

    private val _lastResponse = MutableStateFlow("Tap the mic orb for continuous Voice Live.")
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

    private val _activeGoal = MutableStateFlow("")
    val activeGoal: StateFlow<String> = _activeGoal.asStateFlow()

    private val _currentStep = MutableStateFlow(0)
    val currentStep: StateFlow<Int> = _currentStep.asStateFlow()

    private val history = mutableListOf<String>()
    private var autonomousJob: Job? = null
    private var pendingStepDeferred: CompletableDeferred<List<ActionCommand>>? = null
    private var pendingStepBuffer: MutableList<ActionCommand> = mutableListOf()
    private var pendingConfirmDeferred: CompletableDeferred<Boolean>? = null
    private var lastCommandStartMs = 0L

    private val voiceEngine = VoiceLiveEngine(
        context = appContext,
        onPartialTranscript = { _liveTranscript.value = it },
        onFinalUtterance = { utterance ->
            val cfg = _settings.value
            val normalized = extractWakeCommand(utterance, cfg.requireWakeWord)
            if (normalized != null) {
                _liveTranscript.value = normalized
                submitCommand(normalized)
            }
        },
        onBargeInStop = { trigger ->
            if (_settings.value.bargeInEnabled) {
                emergencyStop("Voice interrupt: \"$trigger\"")
            }
        },
        onListeningChanged = { listening ->
            if (listening && _agentState.value == AgentState.IDLE) {
                setState(AgentState.LISTENING)
            }
        },
        onSpeakingChanged = { speaking ->
            if (speaking && autonomousJob?.isActive != true && _agentState.value != AgentState.AWAITING_CONFIRM) {
                setState(AgentState.SPEAKING)
            } else if (!speaking && _agentState.value == AgentState.SPEAKING) {
                setState(if (_voiceActive.value) AgentState.LISTENING else AgentState.IDLE)
            }
        },
        onError = { err ->
            _lastResponse.value = err
            setState(AgentState.ERROR, err)
        },
    )

    private val brainClient = BrainWebSocketClient(
        onActionReceived = { cmd, _ ->
            pendingStepBuffer.add(cmd)
        },
        onStepComplete = { model, totalMs ->
            _connectionStatus.value = "Brain ($model) · ${totalMs}ms"
            val result = pendingStepBuffer.toList()
            pendingStepBuffer.clear()
            pendingStepDeferred?.complete(result)
        },
        onStatusChange = { _, status -> _connectionStatus.value = status },
        onError = { err ->
            _lastResponse.value = err
            pendingStepDeferred?.complete(emptyList())
            setState(AgentState.ERROR, err)
        },
    )

    private val geminiLiveClient = GeminiLiveClient(
        onStatusChange = { _, status -> _connectionStatus.value = status },
        onError = { err ->
            _lastResponse.value = err
            appendTrace("GEMINI_ERR", RiskLevel.CAUTION, "ERROR", err, 0L)
            setState(AgentState.ERROR, "API Error")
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
            emergencyStop("Voice Live stopped")
        } else {
            val continuous = _settings.value.continuousListening
            _voiceActive.value = true
            GlideForegroundService.startOrUpdate(appContext, "Listening live — say \"stop\" anytime")
            voiceEngine.startListening(continuous = continuous)
            setState(AgentState.LISTENING, "Listening")
        }
    }

    fun submitCommand(goal: String) {
        val trimmed = goal.trim()
        if (trimmed.isEmpty()) return
        val cfg = _settings.value
        val needsRemote = cfg.providerMode != ProviderMode.DEMO
        if (needsRemote && !cfg.privacyConsentAccepted) {
            val msg = "Accept privacy consent in Providers before sending screen context."
            _lastResponse.value = msg
            appendTrace("CONSENT", RiskLevel.CAUTION, "PAUSED", msg, 0L)
            if (cfg.speakResponses) voiceEngine.speak("Please accept privacy consent first.")
            setState(AgentState.PAUSED)
            return
        }

        // Mid-task voice steering: cancel any previous autonomous loop cleanly.
        cancelActiveLoop()
        val myGen = runGeneration.incrementAndGet()
        _activeGoal.value = trimmed
        _currentStep.value = 0
        _liveTranscript.value = trimmed
        history.clear()

        autonomousJob = scope.launch {
            runAutonomousLoop(trimmed, myGen)
        }
    }

    private suspend fun runAutonomousLoop(goal: String, gen: Long) {
        val maxSteps = if (_settings.value.executionMode == ExecutionMode.ACT) {
            _settings.value.maxAutoSteps.coerceIn(1, 30)
        } else {
            1 // Dry Run / Guide preview a single turn without mutating the screen.
        }

        var lastFingerprint = ""
        var lastActionKey = ""
        var stallCount = 0

        for (step in 1..maxSteps) {
            if (runGeneration.get() != gen) return
            val cfg = _settings.value
            _currentStep.value = step
            setState(AgentState.THINKING, "Step $step/$maxSteps")
            updateForegroundIfActive("Step $step/$maxSteps: $goal")

            lastCommandStartMs = System.currentTimeMillis()
            val snapshot = captureRedactedSnapshot(cfg)
            val currentFingerprint = snapshot.fingerprint()

            val commands = planSingleStep(goal, snapshot, cfg)
            if (runGeneration.get() != gen) return

            val latency = (System.currentTimeMillis() - lastCommandStartMs).coerceAtLeast(1L)
            if (commands.isEmpty()) {
                appendTrace("NO_ACTION", RiskLevel.SAFE, "STOP", "No action returned from planner", latency)
                _lastResponse.value = "Finished — no further actions returned."
                break
            }

            var reachedTerminal = false
            var mutatedScreen = false
            var stepActionKey = ""
            val mutatingCommands = commands.filter { it.verb !in setOf("SAY", "DONE", "ASK", "WAIT") }.take(3)
            val filteredCommands = commands.filter { it.verb in setOf("SAY", "DONE", "ASK", "WAIT") } + mutatingCommands

            for (cmd in filteredCommands) {
                if (runGeneration.get() != gen) return
                when (cmd.verb) {
                    "SAY", "ASK", "DONE" -> {
                        val spoken = cmd.text.orEmpty()
                        _lastResponse.value = spoken
                        if (cfg.speakResponses && spoken.isNotBlank()) {
                            voiceEngine.speak(spoken)
                        }
                        appendTrace(cmd.toDsl(), RiskLevel.SAFE, cmd.verb, spoken, latency)
                        if (cmd.verb == "DONE" || cmd.verb == "ASK") {
                            reachedTerminal = true
                        }
                    }
                    "WAIT" -> {
                        val ms = (cmd.durationMs ?: 500).toLong().coerceIn(100L, 5000L)
                        appendTrace(cmd.toDsl(), RiskLevel.SAFE, "WAIT", "${ms}ms", latency)
                        delay(ms)
                    }
                    else -> {
                        val decision = SafetyGatekeeper.classify(cmd, snapshot, strict = cfg.strictSafety)
                        if (decision.isBlocked) {
                            appendTrace(cmd.toDsl(), decision.level, "BLOCKED", decision.reason, latency)
                            _lastResponse.value = "Blocked: ${decision.reason}"
                            reachedTerminal = true
                            break
                        }

                        val targetBounds = cmd.targetId?.let { snapshot.findElement(it)?.bounds }
                        if (targetBounds != null) {
                            GlideAccessibilityService.instance.value?.overlayHud?.showTargetHighlight(
                                targetBounds,
                                "Step $step · ${cmd.toDsl()}",
                            )
                        }

                        if (cfg.executionMode == ExecutionMode.DRY_RUN || cfg.executionMode == ExecutionMode.GUIDE) {
                            appendTrace(cmd.toDsl(), decision.level, cfg.executionMode.name, "Preview only — no tap sent", latency)
                            history.add("${cmd.toDsl()} [preview]")
                            continue
                        }

                        if (decision.needsConfirmation) {
                            val pending = PendingConfirmation(cmd, decision, snapshot)
                            val confirmDeferred = CompletableDeferred<Boolean>()
                            pendingConfirmDeferred = confirmDeferred
                            _pendingConfirmation.value = pending
                            setState(AgentState.AWAITING_CONFIRM, "Confirm")
                            GlideAccessibilityService.instance.value?.overlayHud?.showConfirmation(pending)
                            appendTrace(cmd.toDsl(), decision.level, "CONFIRM", decision.reason, latency)
                            if (cfg.speakResponses) {
                                voiceEngine.speak("Please confirm ${cmd.verb.lowercase()}.")
                            }
                            val approved = confirmDeferred.await()
                            pendingConfirmDeferred = null
                            _pendingConfirmation.value = null
                            GlideAccessibilityService.instance.value?.overlayHud?.dismissConfirmation()
                            if (runGeneration.get() != gen) return
                            if (!approved) {
                                appendTrace(cmd.toDsl(), decision.level, "DENIED", decision.reason, 0L)
                                _lastResponse.value = "Denied: ${cmd.toDsl()}"
                                if (cfg.speakResponses) voiceEngine.speak("Cancelled that action.")
                                reachedTerminal = true
                                break
                            }
                            if (!executeNow(cmd, snapshot, decision.level, latency)) {
                                reachedTerminal = true
                                break
                            }
                            mutatedScreen = true
                            stepActionKey = cmd.toDsl()
                            if (isSimpleOpenGoal(goal, cmd)) {
                                _lastResponse.value = "Opened ${cmd.text}"
                                reachedTerminal = true
                                break
                            }
                            if (!cfg.autoContinueAfterConfirm) {
                                reachedTerminal = true
                                break
                            }
                        } else {
                            if (!executeNow(cmd, snapshot, decision.level, latency)) {
                                reachedTerminal = true
                                break
                            }
                            mutatedScreen = true
                            stepActionKey = cmd.toDsl()
                            if (isSimpleOpenGoal(goal, cmd)) {
                                _lastResponse.value = "Opened ${cmd.text}"
                                reachedTerminal = true
                                break
                            }
                        }
                    }
                }
            }

            if (reachedTerminal) break

            // Stall detector: guard against repeating identical actions on an unchanged screen.
            if (currentFingerprint == lastFingerprint && stepActionKey.isNotEmpty() && stepActionKey == lastActionKey) {
                stallCount++
                if (stallCount >= 3) {
                    _lastResponse.value = "Paused — screen did not change after 3 attempts."
                    appendTrace("STALL_GUARD", RiskLevel.CAUTION, "PAUSED", _lastResponse.value, 0L)
                    if (cfg.speakResponses) voiceEngine.speak("Paused because the screen isn't changing.")
                    break
                }
            } else {
                stallCount = 0
                lastFingerprint = currentFingerprint
                lastActionKey = stepActionKey
            }

            if (mutatedScreen && step < maxSteps) {
                GlideAccessibilityService.instance.value?.waitForUiSettle(
                    sinceMs = lastCommandStartMs,
                    maxWaitMs = cfg.uiSettleTimeoutMs,
                ) ?: delay(350L)
            }
        }

        if (runGeneration.get() == gen) {
            if (_currentStep.value >= maxSteps && _settings.value.executionMode == ExecutionMode.ACT) {
                appendTrace("MAX_STEPS", RiskLevel.CAUTION, "STOP", "Reached $maxSteps step limit", 0L)
            }
            _activeGoal.value = ""
            _currentStep.value = 0
            updateForegroundIfActive("Listening live — say \"stop\" anytime")
            setState(if (_voiceActive.value) AgentState.LISTENING else AgentState.IDLE)
        }
    }

    private suspend fun captureRedactedSnapshot(cfg: GlideSettings): UiSnapshot {
        val rawSnap = GlideAccessibilityService.instance.value?.captureSnapshot() ?: sampleFallbackSnapshot()
        val redaction = if (cfg.redactSensitive) {
            SecureFieldMask.redact(rawSnap)
        } else {
            SecureFieldMask.RedactionResult(rawSnap, 0, emptyList())
        }
        _maskedFieldCount.value = redaction.maskedCount
        val needsRemote = cfg.providerMode != ProviderMode.DEMO
        val screenshotB64 = if (needsRemote && cfg.sendMaskedScreenshots) {
            GlideAccessibilityService.instance.value?.captureMaskedScreenshot(redaction.maskedBounds)
        } else {
            null
        }
        return redaction.snapshot.copy(screenshotB64 = screenshotB64)
    }

    private suspend fun planSingleStep(
        goal: String,
        snapshot: UiSnapshot,
        cfg: GlideSettings,
    ): List<ActionCommand> {
        return when (cfg.providerMode) {
            ProviderMode.DEMO -> DryRunPlanner.plan(goal, snapshot)
            ProviderMode.BRAIN_SERVER -> {
                val connected = brainClient.awaitConnected(cfg.brainWsUrl)
                if (!connected) {
                    val err = "Cannot reach Brain server at ${cfg.brainWsUrl} (check Mac Firewall / Wi-Fi)"
                    _lastResponse.value = err
                    appendTrace("BRAIN_CONN", RiskLevel.CAUTION, "UNREACHABLE", err, 0L)
                    return emptyList()
                }
                val deferred = CompletableDeferred<List<ActionCommand>>()
                pendingStepBuffer.clear()
                pendingStepDeferred = deferred
                val sent = brainClient.sendStep(goal, snapshot, history, cfg.executionMode)
                if (!sent) {
                    pendingStepDeferred = null
                    _lastResponse.value = "Brain server unreachable at ${cfg.brainWsUrl}"
                    return emptyList()
                }
                withTimeoutOrNull(25_000L) { deferred.await() }.orEmpty().also {
                    pendingStepDeferred = null
                }
            }
            ProviderMode.GEMINI_LIVE -> {
                geminiLiveClient.requestStep(
                    apiKey = cfg.geminiApiKey,
                    model = cfg.geminiLiveModel,
                    goal = goal,
                    snapshot = snapshot,
                    history = history,
                )
            }
        }
    }

    fun resolveConfirmation(approved: Boolean) {
        pendingConfirmDeferred?.complete(approved)
    }

    fun emergencyStop(reason: String = "Stopped by user") {
        runGeneration.incrementAndGet()
        cancelActiveLoop()
        _voiceActive.value = false
        voiceEngine.stopListening()
        voiceEngine.stopSpeaking()
        brainClient.sendCancel()
        GlideForegroundService.stop(appContext)
        _activeGoal.value = ""
        _currentStep.value = 0
        _lastResponse.value = reason
        appendTrace("STOP", RiskLevel.SAFE, "HALTED", reason, 0L)
        setState(AgentState.PAUSED, "Stopped")
    }

    private fun cancelActiveLoop() {
        autonomousJob?.cancel()
        autonomousJob = null
        pendingStepDeferred?.cancel()
        pendingStepDeferred = null
        pendingStepBuffer.clear()
        pendingConfirmDeferred?.complete(false)
        pendingConfirmDeferred = null
        _pendingConfirmation.value = null
        GlideAccessibilityService.instance.value?.overlayHud?.dismissConfirmation()
    }

    fun clearTrace() {
        _trace.value = emptyList()
        history.clear()
    }

    fun destroy() {
        cancelActiveLoop()
        voiceEngine.destroy()
        brainClient.disconnect()
        geminiLiveClient.disconnect()
        GlideForegroundService.stop(appContext)
    }

    private fun executeNow(cmd: ActionCommand, snapshot: UiSnapshot, risk: RiskLevel, latencyMs: Long): Boolean {
        val service = GlideAccessibilityService.instance.value
        if (service == null) {
            appendTrace(cmd.toDsl(), risk, "NO_SERVICE", "Enable Glide Accessibility Service first", latencyMs)
            _lastResponse.value = "Enable Glide in Accessibility Settings to run live actions."
            return false
        }
        setState(AgentState.ACTING, cmd.verb)
        val (ok, detail) = service.executeAction(cmd, snapshot)
        history.add("${cmd.toDsl()} -> $detail")
        appendTrace(cmd.toDsl(), risk, if (ok) "OK" else "FAIL", detail, latencyMs)
        return ok
    }

    private fun updateForegroundIfActive(status: String) {
        if (_voiceActive.value) {
            GlideForegroundService.startOrUpdate(appContext, status)
        }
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
        _trace.value = (listOf(entry) + _trace.value).take(120)
    }

    private fun extractWakeCommand(raw: String, requireWakeWord: Boolean): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val lower = trimmed.lowercase()
        val wakePrefixes = listOf("hey glide ", "hey glide, ", "ok glide ", "glide ", "glide, ")
        for (prefix in wakePrefixes) {
            if (lower.startsWith(prefix)) {
                return trimmed.substring(prefix.length).trim().takeIf { it.isNotEmpty() }
            }
        }
        return if (requireWakeWord) null else trimmed
    }

    private fun isSimpleOpenGoal(goal: String, cmd: ActionCommand): Boolean {
        if (cmd.verb != "OPEN" && cmd.verb != "LAUNCH") return false
        val g = goal.trim().lowercase()
        val multiStepMarkers = listOf(" and ", " then ", "search", "type", "play", "tap", "scroll", "send", "click")
        return (g.startsWith("open ") || g.startsWith("launch ")) && multiStepMarkers.none { it in g }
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
