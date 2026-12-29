package inc.`fun`.joyride

import java.util.Locale
import java.util.UUID
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Only a literal command from the human user's input may open the consent UI. */
internal object LocalScreenshotRequest {
    private val exact = setOf(
        "screenshot", "take screenshot", "take a screenshot", "capture screenshot", "take screen shot",
        "screenshot lo", "screenshot le lo", "screenshot lena", "sc lo", "sc le lo", "स्क्रीनशॉट लो", "स्क्रीनशॉट ले लो",
        "स्क्रीन शॉट लो", "स्क्रीन का फोटो लो", "स्क्रीन की फोटो लो"
    )
    fun isExplicit(text: String): Boolean =
        text.trim().lowercase(Locale.ROOT).replace(Regex("[.!?।]+$"), "").replace(Regex("\\s+"), " ") in exact
}

internal enum class LocalCapturePhase { AWAITING_CONSENT, APPROVED, CAPTURING, COMPLETE, CANCELLED, FAILED }
internal data class LocalCaptureState(val id: String, val phase: LocalCapturePhase, val notice: String = "")

/** In-memory, process-scoped one-shot reservation. Consent Intent never stored or reused. */
internal class LocalCaptureGate {
    @Volatile var state: LocalCaptureState? = null
        private set
    @Synchronized fun reserve(): String? {
        if (state?.phase in setOf(LocalCapturePhase.AWAITING_CONSENT, LocalCapturePhase.APPROVED, LocalCapturePhase.CAPTURING)) return null
        val id = UUID.randomUUID().toString()
        state = LocalCaptureState(id, LocalCapturePhase.AWAITING_CONSENT)
        return id
    }
    @Synchronized fun approve(id: String): Boolean = transition(id, LocalCapturePhase.AWAITING_CONSENT, LocalCapturePhase.APPROVED)
    @Synchronized fun claim(id: String): Boolean = transition(id, LocalCapturePhase.APPROVED, LocalCapturePhase.CAPTURING)
    @Synchronized fun isCapturing(id: String): Boolean = state?.id == id && state?.phase == LocalCapturePhase.CAPTURING
    @Synchronized fun finish(id: String, success: Boolean, notice: String): Boolean =
        transition(id, LocalCapturePhase.CAPTURING, if (success) LocalCapturePhase.COMPLETE else LocalCapturePhase.FAILED, notice)
    @Synchronized fun cancel(id: String, notice: String = "Capture cancelled."): Boolean {
        val existing = state ?: return false
        if (existing.id != id || existing.phase !in setOf(LocalCapturePhase.AWAITING_CONSENT, LocalCapturePhase.APPROVED, LocalCapturePhase.CAPTURING)) return false
        state = LocalCaptureState(id, LocalCapturePhase.CANCELLED, notice)
        return true
    }
    private fun transition(id: String, expected: LocalCapturePhase, phase: LocalCapturePhase, notice: String = ""): Boolean {
        if (state?.id != id || state?.phase != expected) return false
        state = LocalCaptureState(id, phase, notice)
        return true
    }
}

internal object LocalScreenshotSession {
    val gate = LocalCaptureGate()
}

internal data class CaptureSize(val width: Int, val height: Int)
internal fun boundedCaptureSize(width: Int, height: Int): CaptureSize? {
    if (width <= 0 || height <= 0) return null
    val scale = min(1.0, min(1920.0 / max(width, height), sqrt(2_100_000.0 / (width.toDouble() * height))))
    return CaptureSize((width * scale).toInt().coerceAtLeast(1), (height * scale).toInt().coerceAtLeast(1))
}
internal fun validLocalCaptureId(id: String?): Boolean =
    id != null && id.matches(Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}"))
