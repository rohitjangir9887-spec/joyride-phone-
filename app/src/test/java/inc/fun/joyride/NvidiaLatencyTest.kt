package inc.`fun`.joyride

import org.json.JSONArray
import org.json.JSONObject
import java.io.StringReader
import org.junit.Assert.*
import org.junit.Test

class NvidiaLatencyTest {
    @Test fun conciseRequestsPreferAvailableLightweightModelsButComplexCanReusePriorModel() {
        val heavy = "nvidia/nemotron-3-ultra-550b-a55b"
        val fast = "minimaxai/minimax-m3.1-flash"
        val backup = "meta/llama-3.1-8b-instruct"
        assertEquals(fast, NvidiaRouter.planText(setOf(heavy, fast), heavy, true).first().id)
        assertEquals(heavy, NvidiaRouter.planText(setOf(heavy, fast), heavy, false).first().id)
        assertEquals(listOf(backup), NvidiaRouter.planText(setOf(backup, "unverified/random"), null, true).map { it.id })
        assertTrue(NvidiaRouter.planText(null, null, true).any { it.id == backup })
        assertTrue(NvidiaRouter.planText(null, null, true).size <= 5)
        assertTrue(NvidiaRouter.planText(null, null, false).any { it.id == backup })
        val allListed = NvidiaRouter.requested.map { it.id }.toSet() + backup
        assertTrue(NvidiaRouter.planText(allListed, null, true).any { it.id == backup })
    }

    @Test fun screenshotRequiresOneCatalogConfirmedOfficialVisionCandidate() {
        assertNull(NvidiaRouter.planSingleVision(null))
        assertNull(NvidiaRouter.planSingleVision(setOf("minimaxai/minimax-m3.1-flash")))
        val omni = "nvidia/nemotron-3-nano-omni-30b-a3b-reasoning"
        val superVl = "nvidia/nemotron-3.5-super-vl-120b-a12b"
        assertEquals(omni, NvidiaRouter.planSingleVision(setOf(omni))?.id)
        assertTrue(NvidiaRouter.planSingleVision(setOf(omni, superVl))!!.image)
    }

    private fun event(text: String? = null, hidden: String? = null, finish: String? = null): String {
        val delta = JSONObject()
        text?.let { delta.put("content", it) }
        hidden?.let { delta.put("reasoning_content", it) }
        val choice = JSONObject().put("delta", delta).put("finish_reason", finish ?: JSONObject.NULL)
        return "data: " + JSONObject().put("choices", JSONArray().put(choice)).toString() + "\n\n"
    }

    @Test fun streamingOnlyEmitsCumulativeAnswerNotReasoningOrSplitTags() {
        val stream = event(hidden = "private reasoning") + event("<thi") +
            event("nk>hidden") + event("</th") + event("ink>Hel") + event("lo") +
            event(" world", finish = "stop") + "data: [DONE]\n\n"
        val parts = mutableListOf<String>()
        val final = NvidiaSse.read(StringReader(stream), {}) { parts.add(it) }
        assertEquals("Hello world", final)
        assertEquals(listOf("Hel", "Hello", "Hello world"), parts)
        assertTrue(parts.none { "hidden" in it || "reasoning" in it || "think" in it })
        assertEquals("safe", NvidiaSse.visible("<THINK>hidden</THINK>safe"))
    }

    @Test fun interruptedStreamIsNotACompletedAnswerAndCancellationEmitsNothing() {
        val emitted = mutableListOf<String>()
        val interrupted = runCatching {
            NvidiaSse.read(StringReader(event("partial")), {}) { emitted.add(it) }
        }
        assertTrue(interrupted.isFailure)
        assertEquals(listOf("partial"), emitted)
        val cancelled = runCatching {
            NvidiaSse.read(StringReader(event("private", finish = "stop")), { error("cancelled") }) { fail("cancelled emitted") }
        }
        assertTrue(cancelled.isFailure)
    }

    @Test fun filteredOrTruncatedOutputNeverCountsAsCompletedAnswer() {
        for (reason in listOf("length", "content_filter", "tool_calls", "function_call")) {
            val result = runCatching {
                NvidiaSse.read(StringReader(event("incomplete", finish = reason) + "data: [DONE]\n\n"), {}) {}
            }
            assertTrue(reason, result.isFailure)
            val raw = JSONObject().put("choices", JSONArray().put(JSONObject().put("finish_reason", reason)
                .put("message", JSONObject().put("content", "incomplete"))))
            assertNull(NvidiaRouter.output(raw))
        }
        // A stop reason without [DONE] is not a completed SSE response.
        assertTrue(runCatching { NvidiaSse.read(StringReader(event("partial", finish = "stop")), {}) {} }.isFailure)
    }

    @Test fun closingImagePreviewCancelsOnlyItsOwnReservation() {
        val stale = NvidiaCore.reserveRequest()
        val current = NvidiaCore.reserveRequest()
        try {
            NvidiaCore.cancelImage(stale)
            assertEquals(true, NvidiaCore.whileReserved(current) { true })
            NvidiaCore.cancelImage(current)
            assertNull(NvidiaCore.whileReserved(current) { true })
        } finally { NvidiaCore.cancel() }
    }
}
