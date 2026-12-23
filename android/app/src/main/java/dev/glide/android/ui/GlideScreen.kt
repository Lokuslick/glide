package dev.glide.android.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.AlertDialog
import androidx.compose.material.Button
import androidx.compose.material.ButtonDefaults
import androidx.compose.material.Card
import androidx.compose.material.Icon
import androidx.compose.material.IconButton
import androidx.compose.material.OutlinedButton
import androidx.compose.material.OutlinedTextField
import androidx.compose.material.Surface
import androidx.compose.material.Switch
import androidx.compose.material.SwitchDefaults
import androidx.compose.material.Tab
import androidx.compose.material.TabRow
import androidx.compose.material.TabRowDefaults
import androidx.compose.material.TabRowDefaults.tabIndicatorOffset
import androidx.compose.material.Text
import androidx.compose.material.TextButton
import androidx.compose.material.TextFieldDefaults
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Stop
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.glide.android.agent.GlideAgentController
import dev.glide.android.data.GlideSettings
import dev.glide.android.model.AgentState
import dev.glide.android.model.ExecutionMode
import dev.glide.android.model.ProviderMode
import dev.glide.android.model.RiskLevel
import dev.glide.android.model.TraceEntry
import dev.glide.android.service.GlideAccessibilityService

@Composable
fun GlideScreen(
    controller: GlideAgentController,
    hasMicPermission: Boolean,
    onRequestMicPermission: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
) {
    val settings by controller.settings.collectAsState()
    val state by controller.agentState.collectAsState()
    val transcript by controller.liveTranscript.collectAsState()
    val lastResponse by controller.lastResponse.collectAsState()
    val statusText by controller.connectionStatus.collectAsState()
    val trace by controller.trace.collectAsState()
    val pending by controller.pendingConfirmation.collectAsState()
    val maskedCount by controller.maskedFieldCount.collectAsState()
    val voiceActive by controller.voiceActive.collectAsState()
    val activeGoal by controller.activeGoal.collectAsState()
    val currentStep by controller.currentStep.collectAsState()
    val serviceConnected = GlideAccessibilityService.instance.collectAsState().value != null

    var selectedTab by remember { mutableIntStateOf(0) }
    var showConsentDialog by remember { mutableStateOf(false) }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = GlidePalette.Bg,
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            HeaderBar(
                state = state,
                statusText = statusText,
                onEmergencyStop = { controller.emergencyStop() },
            )

            TabRow(
                selectedTabIndex = selectedTab,
                backgroundColor = GlidePalette.Bg,
                contentColor = GlidePalette.Cyan,
                indicator = { positions ->
                    TabRowDefaults.Indicator(
                        modifier = Modifier.tabIndicatorOffset(positions[selectedTab]),
                        color = GlidePalette.Cyan,
                        height = 2.dp,
                    )
                },
            ) {
                listOf("Console", "Providers", "Trace (${trace.size})").forEachIndexed { idx, title ->
                    Tab(
                        selected = selectedTab == idx,
                        onClick = { selectedTab = idx },
                        text = {
                            Text(
                                text = title,
                                fontSize = 13.sp,
                                fontWeight = if (selectedTab == idx) FontWeight.Bold else FontWeight.Medium,
                                color = if (selectedTab == idx) GlidePalette.Cyan else GlidePalette.TextSecondary,
                            )
                        },
                    )
                }
            }

            when (selectedTab) {
                0 -> ConsoleTab(
                    settings = settings,
                    state = state,
                    voiceActive = voiceActive,
                    activeGoal = activeGoal,
                    currentStep = currentStep,
                    transcript = transcript,
                    lastResponse = lastResponse,
                    maskedCount = maskedCount,
                    serviceConnected = serviceConnected,
                    hasMicPermission = hasMicPermission,
                    onToggleVoice = {
                        if (!hasMicPermission) {
                            onRequestMicPermission()
                        } else if (settings.providerMode != ProviderMode.DEMO && !settings.privacyConsentAccepted) {
                            showConsentDialog = true
                        } else {
                            controller.toggleVoiceLive()
                        }
                    },
                    onSubmitCommand = { cmd ->
                        if (settings.providerMode != ProviderMode.DEMO && !settings.privacyConsentAccepted) {
                            showConsentDialog = true
                        } else {
                            controller.submitCommand(cmd)
                        }
                    },
                    onSelectMode = { mode -> controller.updateSettings { it.copy(executionMode = mode) } },
                    onOpenAccessibility = onOpenAccessibilitySettings,
                    onRequestMic = onRequestMicPermission,
                    onOpenConsent = { showConsentDialog = true },
                )
                1 -> ProvidersTab(
                    settings = settings,
                    onUpdate = { transform -> controller.updateSettings(transform) },
                    onReviewConsent = { showConsentDialog = true },
                )
                2 -> TraceTab(
                    trace = trace,
                    onClear = { controller.clearTrace() },
                )
            }
        }
    }

    pending?.let { confirmation ->
        AlertDialog(
            onDismissRequest = { controller.resolveConfirmation(false) },
            backgroundColor = GlidePalette.Surface,
            title = {
                Text(
                    "Confirm Sensitive Action",
                    color = GlidePalette.Amber,
                    fontWeight = FontWeight.Bold,
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        confirmation.command.toDsl(),
                        color = GlidePalette.TextPrimary,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 13.sp,
                    )
                    Text(confirmation.decision.reason, color = GlidePalette.TextSecondary, fontSize = 13.sp)
                }
            },
            confirmButton = {
                Button(
                    onClick = { controller.resolveConfirmation(true) },
                    colors = ButtonDefaults.buttonColors(backgroundColor = GlidePalette.Emerald),
                ) { Text("Allow Once", color = GlidePalette.Bg, fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { controller.resolveConfirmation(false) }) {
                    Text("Deny", color = GlidePalette.Red)
                }
            },
        )
    }

    if (showConsentDialog) {
        AlertDialog(
            onDismissRequest = { showConsentDialog = false },
            backgroundColor = GlidePalette.Surface,
            title = {
                Text("Screen Context Privacy Consent", color = GlidePalette.TextPrimary, fontWeight = FontWeight.Bold)
            },
            text = {
                Text(
                    "Before sending UI layout data (and optional masked screenshots) to a remote provider, Glide automatically redacts password, OTP, card, and API key fields on-device. You can pause or stop at any time with the overlay STOP button or by saying \"stop\".",
                    color = GlidePalette.TextSecondary,
                    fontSize = 13.sp,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        controller.updateSettings { it.copy(privacyConsentAccepted = true) }
                        showConsentDialog = false
                    },
                    colors = ButtonDefaults.buttonColors(backgroundColor = GlidePalette.Cyan),
                ) { Text("Accept & Continue", color = GlidePalette.Bg, fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { showConsentDialog = false }) {
                    Text("Cancel", color = GlidePalette.TextSecondary)
                }
            },
        )
    }
}

@Composable
private fun HeaderBar(
    state: AgentState,
    statusText: String,
    onEmergencyStop: () -> Unit,
) {
    val dotColor = when (state) {
        AgentState.IDLE -> GlidePalette.TextMuted
        AgentState.LISTENING -> GlidePalette.Cyan
        AgentState.THINKING -> GlidePalette.Violet
        AgentState.SPEAKING -> GlidePalette.Emerald
        AgentState.ACTING -> GlidePalette.Cyan
        AgentState.AWAITING_CONFIRM -> GlidePalette.Amber
        AgentState.PAUSED -> GlidePalette.Red
        AgentState.ERROR -> GlidePalette.Red
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("GLIDE", color = GlidePalette.TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 2.sp)
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(dotColor),
                )
                Text(state.label, color = dotColor, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
            Text(statusText, color = GlidePalette.TextSecondary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }

        OutlinedButton(
            onClick = onEmergencyStop,
            border = BorderStroke(1.dp, GlidePalette.Red.copy(alpha = 0.6f)),
            colors = ButtonDefaults.outlinedButtonColors(backgroundColor = GlidePalette.Red.copy(alpha = 0.12f)),
            shape = RoundedCornerShape(20.dp),
        ) {
            Icon(Icons.Default.Stop, contentDescription = "Stop", tint = GlidePalette.Red, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(4.dp))
            Text("STOP", color = GlidePalette.Red, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun ConsoleTab(
    settings: GlideSettings,
    state: AgentState,
    voiceActive: Boolean,
    activeGoal: String,
    currentStep: Int,
    transcript: String,
    lastResponse: String,
    maskedCount: Int,
    serviceConnected: Boolean,
    hasMicPermission: Boolean,
    onToggleVoice: () -> Unit,
    onSubmitCommand: (String) -> Unit,
    onSelectMode: (ExecutionMode) -> Unit,
    onOpenAccessibility: () -> Unit,
    onRequestMic: () -> Unit,
    onOpenConsent: () -> Unit,
) {
    var typedGoal by remember { mutableStateOf("") }
    val pulse = rememberInfiniteTransition(label = "orb")
    val scale by pulse.animateFloat(
        initialValue = 1f,
        targetValue = if (voiceActive || state == AgentState.THINKING) 1.08f else 1f,
        animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
        label = "orbScale",
    )

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item { Spacer(Modifier.height(2.dp)) }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ExecutionMode.entries.forEach { mode ->
                    val selected = settings.executionMode == mode
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (selected) GlidePalette.Cyan.copy(alpha = 0.18f) else GlidePalette.Surface)
                            .border(
                                width = 1.dp,
                                color = if (selected) GlidePalette.Cyan else GlidePalette.Border,
                                shape = RoundedCornerShape(12.dp),
                            )
                            .clickable { onSelectMode(mode) }
                            .padding(vertical = 10.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            mode.label,
                            color = if (selected) GlidePalette.Cyan else GlidePalette.TextSecondary,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp,
                        )
                    }
                }
            }
        }

        if (settings.executionMode != ExecutionMode.ACT) {
            item {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onSelectMode(ExecutionMode.ACT) },
                    backgroundColor = GlidePalette.Amber.copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, GlidePalette.Amber.copy(alpha = 0.65f)),
                    shape = RoundedCornerShape(12.dp),
                    elevation = 0.dp,
                ) {
                    Text(
                        "${settings.executionMode.label} mode is preview-only (won't tap or open apps). Tap here to switch to Act.",
                        color = GlidePalette.Amber,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }
        }

        if (settings.providerMode != ProviderMode.DEMO && !settings.privacyConsentAccepted) {
            item {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onOpenConsent() },
                    backgroundColor = GlidePalette.Violet.copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, GlidePalette.Violet.copy(alpha = 0.65f)),
                    shape = RoundedCornerShape(12.dp),
                    elevation = 0.dp,
                ) {
                    Text(
                        "Privacy consent required before calling Gemini / Brain. Tap here to accept.",
                        color = GlidePalette.Violet,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }
        }

        item {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(
                    modifier = Modifier
                        .size(136.dp)
                        .scale(scale)
                        .clip(CircleShape)
                        .background(
                            Brush.radialGradient(
                                listOf(
                                    if (voiceActive) GlidePalette.Cyan.copy(alpha = 0.5f) else GlidePalette.Violet.copy(alpha = 0.35f),
                                    GlidePalette.SurfaceAlt,
                                ),
                            ),
                        )
                        .border(
                            width = 2.dp,
                            color = if (voiceActive) GlidePalette.Cyan else GlidePalette.Border,
                            shape = CircleShape,
                        )
                        .clickable { onToggleVoice() },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = if (voiceActive) Icons.Default.Mic else Icons.Default.MicOff,
                        contentDescription = "Toggle Voice Live",
                        tint = if (voiceActive) GlidePalette.Cyan else GlidePalette.TextPrimary,
                        modifier = Modifier.size(44.dp),
                    )
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    if (voiceActive) "Listening live — say \"stop\" to interrupt" else "Tap orb for Voice Live",
                    color = GlidePalette.TextSecondary,
                    fontSize = 12.sp,
                )
            }
        }

        if (activeGoal.isNotBlank()) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    backgroundColor = GlidePalette.Violet.copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, GlidePalette.Violet.copy(alpha = 0.6f)),
                    shape = RoundedCornerShape(14.dp),
                    elevation = 0.dp,
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "AUTONOMOUS STEP $currentStep / ${if (settings.executionMode == ExecutionMode.ACT) settings.maxAutoSteps else 1}",
                                color = GlidePalette.Violet,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 1.sp,
                            )
                            Text(activeGoal, color = GlidePalette.TextPrimary, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }

        item {
            HudCard {
                Text("LIVE TRANSCRIPT", color = GlidePalette.TextMuted, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
                Spacer(Modifier.height(4.dp))
                Text(
                    transcript.ifBlank { "Waiting for speech or text command…" },
                    color = if (transcript.isBlank()) GlidePalette.TextMuted else GlidePalette.TextPrimary,
                    fontSize = 15.sp,
                )
                Spacer(Modifier.height(10.dp))
                Text("AGENT", color = GlidePalette.TextMuted, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
                Spacer(Modifier.height(4.dp))
                Text(lastResponse, color = GlidePalette.Emerald, fontSize = 14.sp)
                if (maskedCount > 0) {
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Icon(Icons.Default.Security, contentDescription = null, tint = GlidePalette.Amber, modifier = Modifier.size(14.dp))
                        Text("$maskedCount sensitive field(s) masked on-device", color = GlidePalette.Amber, fontSize = 11.sp)
                    }
                }
            }
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = typedGoal,
                    onValueChange = { typedGoal = it },
                    modifier = Modifier.weight(1f),
                    placeholder = { Text("Try: Tap Wi-Fi or Open Settings", color = GlidePalette.TextMuted, fontSize = 13.sp) },
                    singleLine = true,
                    colors = glideFieldColors(),
                    shape = RoundedCornerShape(14.dp),
                )
                IconButton(
                    onClick = {
                        if (typedGoal.isNotBlank()) {
                            onSubmitCommand(typedGoal)
                            typedGoal = ""
                        }
                    },
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(GlidePalette.Cyan),
                ) {
                    Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send", tint = GlidePalette.Bg)
                }
            }
        }

        item {
            HudCard {
                Text("SETUP CHECKLIST", color = GlidePalette.TextMuted, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
                Spacer(Modifier.height(8.dp))
                ChecklistRow(
                    title = "Accessibility Service",
                    ok = serviceConnected,
                    actionLabel = "Enable",
                    onAction = onOpenAccessibility,
                )
                Spacer(Modifier.height(8.dp))
                ChecklistRow(
                    title = "Microphone Permission",
                    ok = hasMicPermission,
                    actionLabel = "Grant",
                    onAction = onRequestMic,
                )
                Spacer(Modifier.height(8.dp))
                ChecklistRow(
                    title = "Active Mode: ${settings.executionMode.label}",
                    ok = true,
                    subtitle = settings.executionMode.description,
                )
            }
        }

        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
private fun ProvidersTab(
    settings: GlideSettings,
    onUpdate: ((GlideSettings) -> GlideSettings) -> Unit,
    onReviewConsent: () -> Unit,
) {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text("MODEL BACKEND", color = GlidePalette.TextMuted, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
        }
        items(ProviderMode.entries) { mode ->
            val selected = settings.providerMode == mode
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onUpdate { it.copy(providerMode = mode) } },
                backgroundColor = if (selected) GlidePalette.SurfaceAlt else GlidePalette.Surface,
                border = BorderStroke(1.dp, if (selected) GlidePalette.Cyan else GlidePalette.Border),
                shape = RoundedCornerShape(14.dp),
                elevation = 0.dp,
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Text(
                        mode.label,
                        color = if (selected) GlidePalette.Cyan else GlidePalette.TextPrimary,
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(mode.description, color = GlidePalette.TextSecondary, fontSize = 12.sp)
                }
            }
        }

        if (settings.providerMode == ProviderMode.BRAIN_SERVER) {
            item {
                HudCard {
                    Text("BRAIN SERVER WEBSOCKET", color = GlidePalette.TextMuted, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(6.dp))
                    OutlinedTextField(
                        value = settings.brainWsUrl,
                        onValueChange = { url -> onUpdate { it.copy(brainWsUrl = url) } },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        colors = glideFieldColors(),
                        placeholder = { Text("ws://10.0.2.2:8765/ws", color = GlidePalette.TextMuted) },
                    )
                    Spacer(Modifier.height(6.dp))
                    Text("Run `python3 -m glide_brain serve` on your laptop to route OpenAI, Claude, Gemini, DeepSeek, or Ollama.", color = GlidePalette.TextSecondary, fontSize = 11.sp)
                }
            }
        }

        if (settings.providerMode == ProviderMode.GEMINI_LIVE) {
            item {
                HudCard {
                    Text("GEMINI LIVE DIRECT API", color = GlidePalette.TextMuted, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(6.dp))
                    OutlinedTextField(
                        value = settings.geminiApiKey,
                        onValueChange = { key -> onUpdate { it.copy(geminiApiKey = key) } },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        colors = glideFieldColors(),
                        placeholder = { Text("Paste Gemini API key (stored locally)", color = GlidePalette.TextMuted) },
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = settings.geminiLiveModel,
                        onValueChange = { m -> onUpdate { it.copy(geminiLiveModel = m) } },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        colors = glideFieldColors(),
                    )
                    Spacer(Modifier.height(8.dp))
                    Text("Quick presets (auto-fails over on HTTP 503/429):", color = GlidePalette.TextSecondary, fontSize = 11.sp)
                    Spacer(Modifier.height(4.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        listOf("gemini-helium", "gemini-3.5-flash-lite", "gemini-3.1-flash-lite").forEach { preset ->
                            val active = settings.geminiLiveModel.trim().removePrefix("models/") == preset
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (active) GlidePalette.Cyan.copy(alpha = 0.2f) else GlidePalette.SurfaceAlt)
                                    .border(1.dp, if (active) GlidePalette.Cyan else GlidePalette.Border, RoundedCornerShape(8.dp))
                                    .clickable { onUpdate { it.copy(geminiLiveModel = preset) } }
                                    .padding(vertical = 6.dp, horizontal = 4.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    preset.removePrefix("gemini-"),
                                    color = if (active) GlidePalette.Cyan else GlidePalette.TextSecondary,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }

        item {
            HudCard {
                Text("AUTONOMY & CONTINUOUS VOICE", color = GlidePalette.TextMuted, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
                ToggleRow("Continuous Listening", "Keep listening across apps until STOP", settings.continuousListening) { v ->
                    onUpdate { it.copy(continuousListening = v) }
                }
                ToggleRow("Require \"Glide\" Wake Word", "Ignore room chatter unless you say \"Glide ...\"", settings.requireWakeWord) { v ->
                    onUpdate { it.copy(requireWakeWord = v) }
                }
                ToggleRow("Auto-Continue After Confirm", "Resume remaining steps after tapping Allow", settings.autoContinueAfterConfirm) { v ->
                    onUpdate { it.copy(autoContinueAfterConfirm = v) }
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Max Autonomous Steps", color = GlidePalette.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        Text("Stops safely after ${settings.maxAutoSteps} steps per command", color = GlidePalette.TextSecondary, fontSize = 11.sp)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { onUpdate { it.copy(maxAutoSteps = (it.maxAutoSteps - 2).coerceAtLeast(2)) } }) {
                            Icon(Icons.Default.Remove, contentDescription = "Decrease", tint = GlidePalette.Cyan)
                        }
                        Text("${settings.maxAutoSteps}", color = GlidePalette.TextPrimary, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        IconButton(onClick = { onUpdate { it.copy(maxAutoSteps = (it.maxAutoSteps + 2).coerceAtMost(30)) } }) {
                            Icon(Icons.Default.Add, contentDescription = "Increase", tint = GlidePalette.Cyan)
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                Text("SAFETY & VOICE", color = GlidePalette.TextMuted, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
                ToggleRow("Strict Safety Gatekeeper", "Confirm pay/send/delete & sensitive apps", settings.strictSafety) { v ->
                    onUpdate { it.copy(strictSafety = v) }
                }
                ToggleRow("Mask Passwords & Secrets", "Redact password, OTP, card & API key fields", settings.redactSensitive) { v ->
                    onUpdate { it.copy(redactSensitive = v) }
                }
                ToggleRow("Verbal Barge-In Stop", "Say \"stop\" anytime to halt voice & actions", settings.bargeInEnabled) { v ->
                    onUpdate { it.copy(bargeInEnabled = v) }
                }
                ToggleRow("Speak Responses (TTS)", "Read short SAY/DONE updates aloud", settings.speakResponses) { v ->
                    onUpdate { it.copy(speakResponses = v) }
                }
                ToggleRow("Send Masked Screenshots", "Android 11+ visual context (sensitive boxes blacked out)", settings.sendMaskedScreenshots) { v ->
                    onUpdate { it.copy(sendMaskedScreenshots = v) }
                }
                Spacer(Modifier.height(6.dp))
                TextButton(onClick = onReviewConsent) {
                    Text(
                        if (settings.privacyConsentAccepted) "Privacy consent accepted (review)" else "Review & accept privacy consent",
                        color = if (settings.privacyConsentAccepted) GlidePalette.Emerald else GlidePalette.Amber,
                    )
                }
            }
        }
    }
}

@Composable
private fun TraceTab(trace: List<TraceEntry>, onClear: () -> Unit) {
    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("ACTION TRACE & SAFETY LOG", color = GlidePalette.TextMuted, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
            TextButton(onClick = onClear) {
                Icon(Icons.Default.Delete, contentDescription = null, tint = GlidePalette.TextSecondary, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("Clear", color = GlidePalette.TextSecondary, fontSize = 12.sp)
            }
        }
        if (trace.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("No actions traced yet.", color = GlidePalette.TextMuted, fontSize = 13.sp)
            }
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(trace, key = { it.id }) { entry ->
                    val riskColor = when (entry.risk) {
                        RiskLevel.SAFE -> GlidePalette.Emerald
                        RiskLevel.CAUTION -> GlidePalette.Cyan
                        RiskLevel.CONFIRM_REQUIRED -> GlidePalette.Amber
                        RiskLevel.BLOCKED -> GlidePalette.Red
                    }
                    HudCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                entry.dsl,
                                color = GlidePalette.TextPrimary,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                "${entry.status} · ${entry.latencyMs}ms",
                                color = riskColor,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                        if (entry.detail.isNotBlank()) {
                            Spacer(Modifier.height(4.dp))
                            Text(entry.detail, color = GlidePalette.TextSecondary, fontSize = 11.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HudCard(content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        backgroundColor = GlidePalette.Surface,
        border = BorderStroke(1.dp, GlidePalette.Border),
        shape = RoundedCornerShape(16.dp),
        elevation = 0.dp,
    ) {
        Column(modifier = Modifier.padding(14.dp)) { content() }
    }
}

@Composable
private fun ChecklistRow(
    title: String,
    ok: Boolean,
    subtitle: String = "",
    actionLabel: String = "",
    onAction: (() -> Unit)? = null,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(if (ok) GlidePalette.Emerald else GlidePalette.Amber),
                )
                Text(title, color = GlidePalette.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            }
            if (subtitle.isNotBlank()) {
                Text(subtitle, color = GlidePalette.TextSecondary, fontSize = 11.sp, modifier = Modifier.padding(start = 16.dp))
            }
        }
        if (!ok && onAction != null && actionLabel.isNotBlank()) {
            TextButton(onClick = onAction) {
                Text(actionLabel, color = GlidePalette.Cyan, fontWeight = FontWeight.Bold, fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun ToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, color = GlidePalette.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            Text(subtitle, color = GlidePalette.TextSecondary, fontSize = 11.sp)
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = GlidePalette.Cyan,
                checkedTrackColor = GlidePalette.Cyan.copy(alpha = 0.4f),
            ),
        )
    }
}

@Composable
private fun glideFieldColors() = TextFieldDefaults.outlinedTextFieldColors(
    textColor = GlidePalette.TextPrimary,
    cursorColor = GlidePalette.Cyan,
    focusedBorderColor = GlidePalette.Cyan,
    unfocusedBorderColor = GlidePalette.Border,
    backgroundColor = GlidePalette.SurfaceAlt,
)
