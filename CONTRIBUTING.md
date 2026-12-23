# Contributing to Glide

Thanks for helping build open-source voice-live control for Android!

## Development Setup

- **Python Brain (`brain/`)**: Requires Python 3.10+. Zero mandatory runtime dependencies.
  ```bash
  cd brain
  python3 -m unittest tests/test_brain.py -v
  ```
- **Android App (`android/`)**: Requires JDK 17+ and Android SDK 36.
  ```bash
  cd android
  gradle :app:testDebugUnitTest :app:assembleDebug
  ```

## Parity Guideline

Glide mirrors core protocol, redaction, and safety policy between Kotlin and Python:
- `android/.../core/ActionProtocol.kt` ↔ `brain/glide_brain/protocol.py`
- `android/.../core/SecureFieldMask.kt` ↔ `brain/glide_brain/redactor.py`
- `android/.../core/SafetyGatekeeper.kt` ↔ `brain/glide_brain/gatekeeper.py`

When changing DSL verbs, redaction regexes, or safety rules, please update both sides and add matching unit tests.

## Pull Requests

- Keep PRs focused and small.
- Never commit API keys, keystores, or device captures containing personal data.
- By contributing, you agree your code is licensed under the MIT License.
