# Glide — Open-Source Voice-Live Control for Android

**Glide** is an MIT-licensed, voice-first Android screen & accessibility agent inspired by [Freefall](https://github.com/walidboulanouar/freefall) (the open-source alternative to OpenAI Skydive).

Talk naturally to your Android phone: Glide listens live, reads the active UI tree (with password and secret fields masked on-device), highlights what it plans to touch, asks before high-impact actions, and lets you interrupt mid-sentence with **"stop"**.

> Zero lock-in. Bring your own model (Gemini Live, OpenAI, Claude, DeepSeek, OpenRouter, Ollama, LM Studio, vLLM) or test safely offline in **Dry Run** mode with no API key.

---

## Architecture

```mermaid
flowchart LR
    U["User Voice / Tap"] --> V["VoiceLiveEngine\n(Speech + TTS + Barge-in)"]
    V --> A["GlideAgentController\n(Android App)"]
    S["GlideAccessibilityService\n(UI Tree + Gestures + Overlay HUD)"] --> M["SecureFieldMask\n(Password / OTP / Card Redaction)"]
    M --> A
    A -->|Offline| D["DryRunPlanner\n(Zero-Key Preview)"]
    A -->|Direct Live| GL["Gemini Live API\n(Bidi WebSocket)"]
    A -->|Multi-Model| B["glide-brain\n(Python WebSocket Server)"]
    B --> P["OpenAI / Claude / Gemini\nDeepSeek / OpenRouter\nOllama / LM Studio / vLLM"]
    MCP["Cursor / Claude Code / MCP"] --> MS["glide-brain mcp"]
    MS --> ADB["ADB Bridge\n(No APK needed)"]
    A --> G["SafetyGatekeeper\n(SAFE / CAUTION / CONFIRM / BLOCKED)"]
    G --> S
```

---

## Key Features

- **Always-On Continuous Voice Live (v0.2)**: Runs in a persistent foreground microphone service (`GlideForegroundService`) so Glide keeps listening across apps until you say **"stop"**, **"wait"**, **"cancel"**, or tap **`STOP`** (on the floating pill, header bar, or notification). Automatically pauses the mic while speaking to prevent self-echo, then resumes listening immediately.
- **Autonomous Multi-Step Loop (v0.2)**: One spoken goal triggers a full `observe → redact → plan → gate → execute → waitForUiSettle → repeat` loop up to your configured step limit (`Max Autonomous Steps`, default `12`) until `DONE` / `ASK`, with a 3× **stall guard**, **mid-task voice steering** (speak a new goal to pivot instantly), and **confirmation pause & resume**.
- **Voice Live with Barge-In**: Continuous voice listening with short spoken `SAY` / `DONE` feedback. Saying **"stop"**, **"wait"**, or **"cancel"** immediately halts TTS and cancels active automation.
- **No Root or ADB Required on Phone**: Native Kotlin `AccessibilityService` reads an indexed UI tree (`#1`, `#2`, ...) and dispatches taps, long-presses, typing, scrolls, swipes, and app launches.
- **Floating HUD & Guide Mode**: Uses `TYPE_ACCESSIBILITY_OVERLAY` (no extra overlay permission prompt) to render a compact Voice Pill with instant `STOP`, animated target reticles over `#N` bounds, and inline Safety Confirmation Cards.
- **Three Execution Modes**:
  | Mode | Behavior |
  | --- | --- |
  | **Dry Run** | Zero-key offline heuristic planner & visual preview — never taps |
  | **Guide** | Calls your configured model and draws target reticles — never taps |
  | **Act** | Executes safe actions live; pauses for confirmation on risky triggers |
- **Privacy First**: `SecureFieldMask` (Android) and `redactor.py` (Python) redact password inputs, OTP codes, card numbers, and API keys *before* UI context or optional Android 11+ screenshots leave the device.
- **Safety Gatekeeper Parity**: Identical deterministic risk classifier on both Kotlin and Python (`SAFE`, `CAUTION`, `CONFIRM_REQUIRED`, `BLOCKED`).
- **Companion Zero-Dependency Python Brain + MCP Server**: Run `glide-brain` with pure Python 3.10+ stdlib (no mandatory `pip install`) to route any provider, drive a phone over USB/Wi-Fi ADB, or expose Android tools via MCP (`android_observe`, `android_act`, `android_status`).

---

## Quickstart

### 1. Try Glide Brain right now (zero API key, zero installs)

```bash
git clone https://github.com/Lokuslick/glide.git
cd glide/brain

# Run an offline Dry Run step on a sample screen
python3 -m glide_brain demo "Tap Network & internet"

# Run the unit test suite
python3 -m unittest tests/test_brain.py -v
```

### 2. Start the Multi-Model Brain Server

```bash
# Local model via Ollama
python3 -m glide_brain serve --model ollama:qwen2.5:7b

# Cloud providers (set the corresponding env var)
GEMINI_API_KEY=... python3 -m glide_brain serve --model gemini:gemini-2.5-flash
OPENAI_API_KEY=... python3 -m glide_brain serve --model openai:gpt-4.1-mini
ANTHROPIC_API_KEY=... python3 -m glide_brain serve --model anthropic:claude-sonnet-4-20250514
OPENROUTER_API_KEY=... python3 -m glide_brain serve --model openrouter:google/gemini-2.5-flash
DEEPSEEK_API_KEY=... python3 -m glide_brain serve --model deepseek:deepseek-chat
```

To allow a physical phone on your local Wi-Fi to connect:

```bash
python3 -m glide_brain serve --host 0.0.0.0 --port 8765 --allow-remote --model demo
```

### 3. Build & Install the Android App

Open `android/` in Android Studio (or run Gradle with Android SDK 36 & JDK 17+):

```bash
cd android
gradle :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

On the phone:
1. Open **Glide** and tap **Enable** next to **Accessibility Service**.
2. Grant **Microphone Permission**.
3. Start in **Dry Run** mode to test commands safely, then switch to **Guide** or **Act** with **Gemini Live** (direct on-device API key) or **Brain Server** (`ws://<laptop-ip>:8765/ws`).

### 4. MCP Server (Cursor / Claude Code / Antigravity)

```json
{
  "mcpServers": {
    "glide": {
      "command": "python3",
      "args": ["-m", "glide_brain", "mcp"],
      "cwd": "/path/to/glide/brain"
    }
  }
}
```

### 5. Control over ADB (without installing the APK)

```bash
# Dry-run plan on connected device/emulator
python3 -m glide_brain adb "Open Settings"

# Execute safe actions
python3 -m glide_brain adb "Scroll down" --execute
```

---

## Line-by-Line Action DSL

Both the Android app (`ActionProtocol.kt`) and Python Brain (`protocol.py`) execute the same compact DSL:

```text
TAP #N | TAP x y
LONG_PRESS #N
TYPE #N "text"
SCROLL up|down|left|right [#N]
SWIPE x1 y1 x2 y2 [ms]
OPEN "App Name"
LAUNCH com.package.name
BACK | HOME | RECENTS | NOTIFICATIONS | QUICK_SETTINGS
SAY "short spoken feedback"
WAIT ms
ASK "clarifying question"
DONE "summary"
```

---

## Safety & Privacy

- **Explicit Consent**: No screen context leaves the device until you accept the in-app privacy consent dialog.
- **Automatic Redaction**: Password fields, OTP codes, credit card numbers, and common API tokens are replaced with `[REDACTED]` locally; optional screenshots black out sensitive bounding boxes before encoding.
- **Hard Blocks**: Interactions with password inputs, lock/biometric screens, package installers, and destructive actions like factory reset are unconditionally blocked.
- **Confirmation Gate**: High-impact triggers (`pay`, `buy`, `send`, `transfer`, `delete`, `uninstall`, `post`, `submit`, etc.) and actions inside banking/wallet apps pause for explicit user approval.
- **Instant Kill Switch**: Tap `STOP` in the app or floating pill, or say `"stop"`, `"wait"`, or `"cancel"`.

---

## Repository Structure

```text
glide/
├── android/                  # Native Kotlin + Jetpack Compose Android app
│   └── app/src/main/java/dev/glide/android/
│       ├── agent/            # GlideAgentController (central loop)
│       ├── core/             # ActionProtocol, SecureFieldMask, SafetyGatekeeper, DryRunPlanner
│       ├── data/             # GlideSettingsStore
│       ├── model/            # Shared UI & action models
│       ├── net/              # BrainWebSocketClient & GeminiLiveClient
│       ├── service/          # GlideAccessibilityService & OverlayHudController
│       ├── ui/               # Dark HUD Compose UI
│       └── voice/            # VoiceLiveEngine (SpeechRecognizer + TTS + barge-in)
└── brain/                    # Zero-dependency Python Brain server, ADB bridge & MCP server
    ├── glide_brain/
    └── tests/
```

---

## Roadmap

- [ ] On-device Wake Word ("Hey Glide") & streaming PCM Gemini Live bidirectional audio playback
- [ ] Encrypted keystore storage (`EncryptedSharedPreferences`) for direct API keys
- [ ] Multi-step task memory & app-specific macro recipes
- [ ] Signed APK releases via GitHub Actions

## License

MIT — see [LICENSE](LICENSE).
