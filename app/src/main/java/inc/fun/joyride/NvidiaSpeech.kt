package inc.`fun`.joyride

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

/** Foreground-only, on-device speech. Never use the default/cloud recognizer. */
internal class NvidiaSpeech(
    private val activity: Activity,
    private val onTranscript: (String) -> Unit,
    private val onStatus: (String) -> Unit,
    private val isForeground: () -> Boolean = { activity.hasWindowFocus() },
    private val onRms: (Float) -> Unit = {},
    private val onRecognitionFailure: (String) -> Unit = onStatus,
) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ready = false
    private var closed = false
    private var readSerial = 0L
    private data class Read(val id: String, val text: String, val done: (Boolean) -> Unit)
    private var read: Read? = null
    private val expires = Runnable { recognitionFailed("Microphone timed out. Tap Mic to start again.") }
    private val readExpires = Runnable {
        val pending = read ?: return@Runnable
        finishRead(pending.id, false, "Voice output timed out. The text reply is available.")
    }

    private fun allowed() = !closed && !activity.isFinishing && !activity.isDestroyed && isForeground()

    private fun stopRecognition() {
        main.removeCallbacks(expires)
        val old = recognizer; recognizer = null
        onRms(-20f)
        old?.let { runCatching { it.cancel() }; runCatching { it.destroy() } }
    }

    private fun recognitionFailed(reason: String) {
        stopRecognition()
        if (!closed) onRecognitionFailure(reason)
    }

    fun start() {
        stop()
        if (!allowed()) return recognitionFailed("Return to Joyride to speak.")
        if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            return recognitionFailed("Enable microphone permission, then tap Mic again.")
        if (!runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(activity) }.getOrDefault(false))
            return recognitionFailed("Offline speech recognition is unavailable. Type your command instead.")
        try {
            val engine = SpeechRecognizer.createOnDeviceSpeechRecognizer(activity)
            recognizer = engine
            engine.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    if (recognizer === engine && allowed()) onStatus("Listening on device…")
                }
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) {
                    if (recognizer === engine && allowed() && rmsdB.isFinite()) onRms(rmsdB)
                }
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() {
                    if (recognizer === engine && allowed()) onStatus("Recognizing on device…")
                }
                override fun onError(error: Int) {
                    if (recognizer !== engine) return
                    recognitionFailed("Speech ended or was not understood. Tap Mic to start again.")
                }
                override fun onResults(results: Bundle?) {
                    if (recognizer !== engine) return
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                    stopRecognition()
                    if (text.isNotEmpty() && allowed()) onTranscript(text.take(8000))
                    else recognitionFailed("No speech recognized. Tap Mic to start again.")
                }
                override fun onPartialResults(partialResults: Bundle?) = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })
            onStatus("Starting offline microphone…")
            engine.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1))
            main.postDelayed(expires, 20_000)
        } catch (_: RuntimeException) {
            recognitionFailed("Offline speech recognition is unavailable. Type instead.")
        }
    }

    private fun finishRead(id: String, success: Boolean, failure: String = "Could not read aloud. The text reply is available.") {
        val pending = read?.takeIf { it.id == id } ?: return
        read = null
        main.removeCallbacks(readExpires)
        if (!success) tts?.stop()
        val completed = success && allowed()
        if (!completed && !closed) onStatus(failure)
        if (!closed) pending.done(completed)
    }

    fun stop() {
        stopRecognition()
        // Invalidate the callback before stop triggers engine events.
        read = null
        main.removeCallbacks(readExpires)
        tts?.stop()
    }

    fun speak(text: String, done: (Boolean) -> Unit = {}) {
        stop()
        if (!allowed() || text.isBlank()) { done(false); return }
        val id = "nvidia_read_${++readSerial}"
        read = Read(id, text.take(3500), done)
        main.postDelayed(readExpires, 90_000)
        if (tts != null && ready) { speakPending(id); return }
        if (tts == null) try {
            tts = TextToSpeech(activity.applicationContext) { status ->
                main.post {
                    if (closed) return@post
                    if (status != TextToSpeech.SUCCESS) {
                        val pending = read
                        tts?.shutdown(); tts = null; ready = false
                        if (pending != null) finishRead(pending.id, false, "Offline voice output is unavailable.")
                    } else {
                        ready = true
                        read?.let { speakPending(it.id) }
                    }
                }
            }
        } catch (_: RuntimeException) { finishRead(id, false, "Offline voice output is unavailable.") }
    }
    private fun speakPending(id: String) {
        val pending = read?.takeIf { it.id == id } ?: return
        if (!allowed()) return finishRead(id, false)
        val engine = tts ?: return finishRead(id, false)
        try {
            val locale = if (pending.text.any { it.code in 0x0900..0x097f }) Locale.forLanguageTag("hi-IN") else Locale.getDefault()
            val voice = engine.voices?.filter { !it.isNetworkConnectionRequired && "notInstalled" !in it.features &&
                it.locale.language == locale.language }?.maxByOrNull { it.quality }
            if (voice == null || engine.setVoice(voice) != TextToSpeech.SUCCESS || engine.voice?.isNetworkConnectionRequired != false)
                return finishRead(id, false, "No installed offline voice for this language. The text reply is available.")
            val registered = engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit
                override fun onDone(utteranceId: String?) { if (utteranceId != null) main.post { finishRead(utteranceId, true) } }
                @Deprecated("Required by Android UtteranceProgressListener")
                override fun onError(utteranceId: String?) { if (utteranceId != null) main.post { finishRead(utteranceId, false) } }
                override fun onError(utteranceId: String?, errorCode: Int) {
                    if (utteranceId != null) main.post { finishRead(utteranceId, false) }
                }
                override fun onStop(utteranceId: String?, interrupted: Boolean) {
                    if (utteranceId != null) main.post { finishRead(utteranceId, false) }
                }
            })
            if (registered != TextToSpeech.SUCCESS) return finishRead(id, false)
            onStatus("Reading reply aloud…")
            if (engine.speak(pending.text, TextToSpeech.QUEUE_FLUSH, null, id) != TextToSpeech.SUCCESS)
                finishRead(id, false)
        } catch (_: RuntimeException) { finishRead(id, false) }
    }
    override fun close() {
        closed = true; stop(); tts?.shutdown(); tts = null; ready = false
    }
}

/** Main-thread state only: no mic, model, or TTS is started by the state machine.
 * A successful, authenticated callback advances exactly one turn. */
internal class NvidiaVoiceSession {
    enum class Phase { IDLE, LISTENING, WAITING_REPLY, SPEAKING }
    var phase = Phase.IDLE
        private set
    private var serial = 0L
    val active get() = phase != Phase.IDLE
    val ticket get() = serial
    fun start(): Long? {
        if (active) return null
        serial++
        phase = Phase.LISTENING
        return serial
    }
    private fun advance(token: Long, from: Phase, to: Phase): Boolean {
        if (token != serial || phase != from) return false
        phase = to
        return true
    }
    fun transcript(token: Long) = advance(token, Phase.LISTENING, Phase.WAITING_REPLY)
    fun reply(token: Long) = advance(token, Phase.WAITING_REPLY, Phase.SPEAKING)
    /** Advance only from an actual successful utterance-completion event. */
    fun spoken(token: Long): Boolean {
        if (!advance(token, Phase.SPEAKING, Phase.LISTENING)) return false
        // Give the next turn a distinct token even within the same session.
        serial++
        return true
    }
    fun isListening(token: Long) = token == serial && phase == Phase.LISTENING
    fun stop() { serial++; phase = Phase.IDLE }
}
