package inc.`fun`.joyride

import org.junit.Assert.*
import org.junit.Test

/** Pure display state only; no key, model, network, mic, or encrypted record. */
class NvidiaVisibleTurnsTest {
    private fun turn(value: Int, remembered: Boolean = false) =
        NvidiaVisibleTurn("request $value", "reply $value", "synthetic/model", remembered)

    @Test fun mixesSavedAndUnsavedRepliesInExactArrivalOrderAndClears() {
        val cache = NvidiaVisibleTurns()
        val expected = listOf(turn(1, true), turn(2), turn(3, true))
        expected.forEach(cache::add)
        assertEquals(expected, cache.snapshot())
        cache.clear()
        assertTrue(cache.isEmpty())
        assertEquals(emptyList<NvidiaVisibleTurn>(), cache.snapshot())
    }

    @Test fun boundedCacheEvictsOldestAndKeepsLatestActualResponse() {
        val cache = NvidiaVisibleTurns(maxTurns = 3, maxChars = 100)
        (1..6).forEach { cache.add(turn(it)) }
        assertEquals(listOf(turn(4), turn(5), turn(6)), cache.snapshot())
        val last = NvidiaVisibleTurn("latest", "z".repeat(140), null, false)
        cache.add(last)
        assertEquals(listOf(last), cache.snapshot())
        cache.clear()
        assertTrue(cache.isEmpty())
    }
}
