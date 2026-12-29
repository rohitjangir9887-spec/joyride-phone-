package inc.`fun`.joyride

import org.junit.Assert.*
import org.junit.Test

class NvidiaVoiceSessionTest {
    @Test fun successfulTurnsRearmOnlyAfterRealReplyAndTtsCompletion() {
        val session = NvidiaVoiceSession()
        val ticket = requireNotNull(session.start())
        assertNull(session.start())
        assertFalse(session.spoken(ticket))
        assertTrue(session.transcript(ticket))
        assertFalse(session.transcript(ticket))
        assertFalse(session.spoken(ticket))
        assertTrue(session.reply(ticket))
        assertFalse(session.reply(ticket))
        assertTrue(session.spoken(ticket))
        val next = session.ticket
        assertNotEquals(ticket, next)
        assertFalse(session.isListening(ticket))
        assertTrue(session.isListening(next))
        assertTrue(session.transcript(next))
        assertTrue(session.reply(next))
        assertFalse(session.spoken(ticket))
        session.stop()
        assertFalse(session.active)
        assertFalse(session.reply(ticket))
        assertFalse(session.spoken(ticket))
    }
    @Test fun oldCallbacksCannotRearmNewSessionAfterStopOrError() {
        val session = NvidiaVoiceSession()
        val old = requireNotNull(session.start())
        assertTrue(session.transcript(old)); assertTrue(session.reply(old))
        session.stop()
        val fresh = requireNotNull(session.start())
        assertNotEquals(old, fresh)
        assertFalse(session.spoken(old)); assertFalse(session.transcript(old))
        assertTrue(session.isListening(fresh))
        session.stop()
        assertFalse(session.isListening(fresh))
    }
    @Test fun fiveSecondHoldIsSingleUseAndShortTapsCannotComplete() {
        val gate = NvidiaHoldGate()
        assertFalse(gate.complete(20000L))
        gate.down(100L)
        assertFalse(gate.complete(5099L))
        gate.cancel()
        assertFalse(gate.complete(7000L))
        gate.down(8000L)
        assertTrue(gate.complete(13000L))
        assertFalse(gate.complete(13001L))
    }
    @Test fun cancelledAndNewTouchCannotInheritOldHoldTime() {
        val gate = NvidiaHoldGate()
        gate.down(50L); gate.cancel()
        gate.down(4500L)
        assertFalse(gate.complete(5050L))
        assertFalse(gate.complete(9499L))
        assertTrue(gate.complete(9500L))
    }
}
