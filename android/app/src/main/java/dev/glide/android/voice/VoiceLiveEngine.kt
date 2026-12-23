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
 * On-device Voice Live engine combining continuous Android SpeechRecognizer,
 * low-latency TextToSpeech feedback, and verbal barge-in stop triggers
 * ("stop", "wait", "cancel", "halt").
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

    private val stopPhrases = setOf("stop", "halt", "cancel", "wait", "abort", "glide stop")

    init {
        tts = TextToSpeech(appContext) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            if (ttsReady) {
                tts?.language = Locale.US
                tts?.setSpeechRate(1.08f)
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        onSpeakingChanged(true)
                    }

                    override fun onDone(utteranceId: String?) {
                        onSpeakingChanged(false)
                        if (continuousMode) {
                            mainHandler.postDelayed({ startListening(continuous = true) }, 180L)
                        }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        onSpeakingChanged(false)
                    }
                })
            }
        }
    }

    fun startListening(continuous: Boolean = true) {
        continuousMode = continuous
        mainHandler.post {
            if (!SpeechRecognizer.isRecognitionAvailable(appContext)) {
                onError("On-device SpeechRecognizer unavailable on this device.")
                return@post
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
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 900L)
            }
            runCatching {
                recognizer?.startListening(intent)
                onListeningChanged(true)
            }.onFailure {
                onListeningChanged(false)
                onError("Could not start microphone: ${it.message}")
            }
        }
    }

    fun stopListening() {
        continuousMode = false
        mainHandler.post {
            runCatching { recognizer?.stopListening() }
            runCatching { recognizer?.cancel() }
            onListeningChanged(false)
        }
    }

    fun speak(text: String, interrupt: Boolean = true) {
        if (text.isBlank()) return
        if (!ttsReady) return
        val mode = if (interrupt) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        tts?.speak(text, mode, null, UUID.randomUUID().toString())
    }

    fun stopSpeaking() {
        runCatching { tts?.stop() }
        onSpeakingChanged(false)
    }

    fun destroy() {
        continuousMode = false
        mainHandler.post {
            runCatching { recognizer?.destroy() }
            recognizer = null
            runCatching { tts?.shutdown() }
            tts = null
        }
    }

    private fun isStopTrigger(text: String): Boolean {
        val norm = text.trim().lowercase().trimEnd('.', '!', '?')
        return norm in stopPhrases || norm.startsWith("stop ")
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) = onListeningChanged(true)
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = onListeningChanged(false)

        override fun onError(error: Int) {
            onListeningChanged(false)
            if (continuousMode && error != SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                mainHandler.postDelayed({ startListening(continuous = true) }, 450L)
            } else if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                onError("Microphone permission required for Voice Live.")
            }
        }

        override fun onResults(results: Bundle?) {
            onListeningChanged(false)
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
            if (text.isEmpty()) {
                if (continuousMode) mainHandler.postDelayed({ startListening(continuous = true) }, 250L)
                return
            }
            if (isStopTrigger(text)) {
                stopSpeaking()
                onBargeInStop(text)
            } else {
                onFinalUtterance(text)
            }
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
            if (text.isNotEmpty()) {
                if (isStopTrigger(text)) {
                    stopSpeaking()
                    onBargeInStop(text)
                } else {
                    onPartialTranscript(text)
                }
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }
}
