package inc.`fun`.joyride

import org.json.JSONArray
import org.json.JSONObject
import java.io.Reader

internal object NvidiaRouter {
    enum class Input { TEXT, IMAGE }
    data class Candidate(val id: String, val image: Boolean = false)
    val requested = listOf(
        Candidate("minimaxai/minimax-m3.1-flash"),
        Candidate("nvidia/nemotron-3.5-lightning-30b-a3b"),
        Candidate("z-ai/glm-5.3-flash"), Candidate("poolside/laguna-xs-2.1"),
        Candidate("thinkingmachines/inkling-2-mini"), Candidate("thinkingmachines/inkling-2-small"),
        Candidate("nvidia/nemotron-3.5-super-vl-120b-a12b", true),
        Candidate("nvidia/nemotron-3-nano-omni-30b-a3b-reasoning", true),
        Candidate("moonshotai/kimi-k3.1-pro"), Candidate("stepfun-ai/step-5-preview"),
        Candidate("nvidia/nemotron-3-ultra-550b-a55b"),
    )
    // Public NVIDIA-hosted chat model cards; these are backup candidates, not
    // promises of availability or unlimited quota on a particular account.
    private val verifiedBackups = listOf(
        Candidate("meta/llama-3.1-8b-instruct"),
        Candidate("nvidia/nemotron-3-nano-30b-a3b"),
        Candidate("nvidia/llama-3.1-nemotron-nano-8b-v1"),
    )
    private val lightweight = setOf(
        "minimaxai/minimax-m3.1-flash", "nvidia/nemotron-3.5-lightning-30b-a3b",
        "z-ai/glm-5.3-flash", "poolside/laguna-xs-2.1", "thinkingmachines/inkling-2-mini",
    ) + verifiedBackups.map { it.id }
    fun planText(catalog: Set<String>?, previous: String?, concise: Boolean): List<Candidate> {
        val eligible = (requested + verifiedBackups).filter { catalog == null || it.id in catalog }
        val ranked = eligible.sortedBy {
            when {
                concise && it.id == previous && it.id in lightweight -> -2
                concise && it.id in lightweight -> -1
                !concise && it.id == previous -> -1
                else -> 0
            }
        }
        // Reserve one bounded attempt for a documented eligible backup rather
        // than spending all attempts on requested models returning 404/timeouts.
        val first = ranked.take(2)
        val fallback = verifiedBackups.firstOrNull { it in eligible && it !in first }
        return (first + listOfNotNull(fallback) + ranked).distinct().take(5)
    }
    fun planSingleVision(catalog: Set<String>?): Candidate? =
        // A private image is sent only to one account-listed official VLM.
        catalog?.let { ordered(Input.IMAGE, it, null).firstOrNull() }
    enum class Failure { AUTH, THROTTLE, UNAVAILABLE, SERVER, UNSUPPORTED, STOP }
    fun failure(code: Int) = when (code) {
        401, 403 -> Failure.AUTH
        429 -> Failure.THROTTLE // Hosted quota may be shared: do not hammer alternate models.
        404, 410 -> Failure.UNAVAILABLE
        408, 425, 500, 502, 503, 504 -> Failure.SERVER
        400, 415, 422 -> Failure.UNSUPPORTED
        else -> Failure.STOP
    }
    fun catalog(raw: JSONObject): Set<String>? {
        val data = raw.optJSONArray("data") ?: return null
        return (0 until data.length()).mapNotNull { (data.optJSONObject(it)?.opt("id") as? String)?.takeIf { s -> s.isNotBlank() } }.toSet()
    }
    fun ordered(input: Input, catalog: Set<String>?, previous: String?): List<Candidate> =
        requested.filter { (input == Input.TEXT || it.image) && (catalog == null || it.id in catalog) }
            .sortedBy { if (input == Input.TEXT && it.id == previous) -1 else 0 }
    fun attempts(input: Input, catalog: Set<String>?, previous: String?, privateContent: Boolean): List<Candidate> =
        ordered(input, catalog, previous).let { if (privateContent || input == Input.IMAGE) it.take(1) else it }
    fun output(raw: JSONObject): String? {
        val choice = raw.optJSONArray("choices")?.optJSONObject(0) ?: return null
        val finish = choice.opt("finish_reason")
        if (finish is String && finish.isNotBlank() && finish != "stop") return null
        val content = choice.optJSONObject("message")?.opt("content")
        val answer = when (content) {
            is String -> content
            is JSONArray -> (0 until content.length()).mapNotNull { content.optJSONObject(it)?.opt("text") as? String }.joinToString("")
            else -> ""
        }
        val clean = NvidiaSse.visible(answer).trim()
        return clean.takeIf { it.isNotBlank() }
    }
}

/** Bounded parsing of the NVIDIA/OpenAI chat-completions SSE format.
 * Only ordinary content deltas become visible; reasoning fields and <think> blocks never do. */
internal object NvidiaSse {
    private const val maxWire = 384 * 1024
    private const val maxContent = 48_000
    private const val open = "<think>"
    private const val close = "</think>"

    internal fun visible(raw: String): String {
        val out = StringBuilder()
        var i = 0
        var hidden = false
        while (i < raw.length) {
            if (raw.regionMatches(i, open, 0, open.length, ignoreCase = true)) {
                hidden = true; i += open.length; continue
            }
            if (raw.regionMatches(i, close, 0, close.length, ignoreCase = true)) {
                hidden = false; i += close.length; continue
            }
            val tail = raw.length - i
            // Hold back a tag split across events, rather than leaking a partial tag or reasoning.
            if (raw[i] == '<' && ((tail < open.length && open.regionMatches(0, raw, i, tail, true)) ||
                        (tail < close.length && close.regionMatches(0, raw, i, tail, true)))) break
            if (!hidden) out.append(raw[i])
            i++
        }
        return out.toString()
    }

    fun read(reader: Reader, check: () -> Unit, onPartial: (String) -> Unit): String {
        val raw = StringBuilder()
        var previous = ""
        var wire = 0
        var finished = false
        val line = StringBuilder()
        val event = StringBuilder()
        fun dispatch() {
            if (event.isEmpty()) return
            val value = event.toString().trim()
            event.setLength(0)
            if (value == "[DONE]") { finished = true; return }
            val body = JSONObject(value)
            if (body.has("error")) error("NVIDIA stream error")
            val choice = body.optJSONArray("choices")?.optJSONObject(0) ?: return
            val delta = choice.optJSONObject("delta")
            val content = delta?.opt("content") as? String
            if (content != null && content.isNotEmpty()) {
                kotlin.check(raw.length + content.length <= maxContent)
                raw.append(content)
                val safe = visible(raw.toString())
                check()
                if (safe != previous && safe.isNotBlank()) {
                    previous = safe
                    onPartial(safe)
                }
            }
            val finish = choice.opt("finish_reason")
            if (finish is String && finish.isNotBlank() && finish != "stop")
                error("NVIDIA response incomplete: no final answer.")
        }
        fun dispatchLine() {
            val text = line.toString().trimEnd('\r')
            line.setLength(0)
            if (text.isEmpty()) dispatch()
            else if (text.startsWith("data:")) {
                if (event.isNotEmpty()) event.append('\n')
                event.append(text.substring(5).trimStart())
            }
        }
        val buffer = CharArray(4096)
        while (!finished) {
            check()
            val n = reader.read(buffer)
            if (n < 0) break
            wire += n
            kotlin.check(wire <= maxWire)
            for (i in 0 until n) {
                if (buffer[i] == '\n') dispatchLine() else line.append(buffer[i])
                if (finished) break
            }
        }
        if (!finished) {
            if (line.isNotEmpty()) dispatchLine()
            dispatch()
        }
        check()
        kotlin.check(finished) { "NVIDIA stream interrupted before completion." }
        return visible(raw.toString()).trim()
    }
}
