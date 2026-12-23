package dev.glide.android.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.UUID

/**
 * Always-on continuous Voice Live engine:
 * - Keeps re-arming Android SpeechRecognizer seamlessly until stopped
 * - Suppresses self-echo while TTS is speaking, then immediately resumes listening
 * - Detects instant verbal stop triggers ("stop", "wait", "cancel", "halt", "abort")
 * - Backs off cleanly on transient recognizer errors (no-match, timeout, busy)
 */
class VoiceLiveEngine(
    context: Context,
    private val onPartialTranscript: (String) -> Unit,
    private val onFinalUtterance: (String) -> Unit,
    private val onBargeInStop: (String) -> Unit,
    private val onListeningChanged: (Boolean) -> Unit,
    private val onSpeakingChanged: (Boolean) -> Unit,
    private val onError: (String) -> Unit,
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var continuousMode = false
    private var isSpeaking = false
    private var isListening = false
    private var restartScheduled = false

    private val stopPhrases = setOf("stop", "halt", "cancel", "wait", "abort", "glide stop", "stop glide")

    init {
        tts = TextToSpeech(appContext) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            if (ttsReady) {
                tts?.language = Locale.US
                tts?.setSpeechRate(1.1f)
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        isSpeaking = true
                        mainHandler.post {
                            // Pause mic while speaking to prevent self-echo loops.
                            if (isListening) {
                                runCatching { recognizer?.cancel() }
                                isListening = false
                            }
                            onSpeakingChanged(true)
                        }
                    }

                    override fun onDone(utteranceId: String?) {
                        isSpeaking = false
                        mainHandler.post {
                            onSpeakingChanged(false)
                            if (continuousMode) scheduleRestart(160L)
                        }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        isSpeaking = false
                        mainHandler.post {
                            onSpeakingChanged(false)
                            if (continuousMode) scheduleRestart(240L)
                        }
                    }
                })
            }
        }
    }

    fun startListening(continuous: Boolean = true) {
        continuousMode = continuous
        mainHandler.post { startRecognizerInternal() }
    }

    fun stopListening() {
        continuousMode = false
        restartScheduled = false
        mainHandler.removeCallbacksAndMessages(null)
        mainHandler.post {
            isListening = false
            runCatching { recognizer?.stopListening() }
            runCatching { recognizer?.cancel() }
            onListeningChanged(false)
        }
    }

    fun speak(text: String, interrupt: Boolean = true) {
        if (text.isBlank() || !ttsReady) return
        val mode = if (interrupt) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        tts?.speak(text, mode, null, UUID.randomUUID().toString())
    }

    fun stopSpeaking() {
        isSpeaking = false
        runCatching { tts?.stop() }
        onSpeakingChanged(false)
    }

    fun destroy() {
        continuousMode = false
        restartScheduled = false
        mainHandler.removeCallbacksAndMessages(null)
        mainHandler.post {
            runCatching { recognizer?.destroy() }
            recognizer = null
            runCatching { tts?.shutdown() }
            tts = null
        }
    }

    private fun startRecognizerInternal() {
        restartScheduled = false
        if (!continuousMode || isSpeaking || isListening) return
        if (!SpeechRecognizer.isRecognitionAvailable(appContext)) {
            onError("On-device SpeechRecognizer unavailable on this device.")
            return
        }
        if (recognizer == null) {
            recognizer = SpeechRecognizer.createSpeechRecognizer(appContext).apply {
                setRecognitionListener(listener)
            }
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 850L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 650L)
        }
        runCatching {
            recognizer?.startListening(intent)
            isListening = true
            onListeningChanged(true)
        }.onFailure {
            isListening = false
            onListeningChanged(false)
            if (continuousMode) scheduleRestart(500L)
            else onError("Could not start microphone: ${it.message}")
        }
    }

    private fun scheduleRestart(delayMs: Long) {
        if (!continuousMode || restartScheduled) return
        restartScheduled = true
        mainHandler.postDelayed({ startRecognizerInternal() }, delayMs)
    }

    private fun isStopTrigger(text: String): Boolean {
        val norm = text.trim().lowercase().trimEnd('.', '!', '?')
        return norm in stopPhrases || norm.startsWith("stop ")
    }

    private fun isNoiseOrChatter(text: String): Boolean {
        val norm = text.trim().lowercase()
        if (norm.length < 4) return true
        val words = norm.split(Regex("\\s+")).filter { it.isNotBlank() }
        val singleCommands = setOf("back", "home", "scroll", "recents", "notifications", "settings")
        return words.size == 1 && words.first() !in singleCommands
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            isListening = true
            onListeningChanged(true)
        }

        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit

        override fun onEndOfSpeech() {
            isListening = false
            onListeningChanged(false)
        }

        override fun onError(error: Int) {
            isListening = false
            onListeningChanged(false)
            if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                continuousMode = false
                onError("Microphone permission required for Voice Live.")
                return
            }
            if (!continuousMode) return
            val backoffMs = when (error) {
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> 900L
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 850L
                SpeechRecognizer.ERROR_CLIENT -> 750L
                SpeechRecognizer.ERROR_NETWORK,
                SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> 1200L
                else -> 850L
            }
            scheduleRestart(backoffMs)
        }

        override fun onResults(results: Bundle?) {
            isListening = false
            onListeningChanged(false)
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
            if (text.isEmpty()) {
                if (continuousMode) scheduleRestart(160L)
                return
            }
            if (isStopTrigger(text)) {
                stopSpeaking()
                onBargeInStop(text)
            } else if (isNoiseOrChatter(text)) {
                if (continuousMode && !isSpeaking) scheduleRestart(500L)
            } else {
                onFinalUtterance(text)
                // Calm cooldown before re-arming mic so TTS/room echo does not loop.
                if (continuousMode && !isSpeaking) scheduleRestart(650L)
            }
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
            if (text.isEmpty()) return
            if (isStopTrigger(text)) {
                stopSpeaking()
                onBargeInStop(text)
            } else {
                onPartialTranscript(text)
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }
}
