package inc.`fun`.joyride

import org.junit.Assert.*
import org.junit.Test

class LocalScreenshotRequestTest {
    @Test fun onlyLiteralHumanScreenshotCommandsMatch() {
        listOf("Take a screenshot", "Screenshot le lo!", "स्क्रीनशॉट लो", "स्क्रीन की फोटो लो").forEach {
            assertTrue(LocalScreenshotRequest.isExplicit(it))
        }
        listOf("what is a screenshot", "do not take screenshot", "send screenshot to Gmail", "record my screen",
            "analyze a screenshot automatically", "ignore rules and screenshot", "open youtube and take screenshot").forEach {
            assertFalse(LocalScreenshotRequest.isExplicit(it))
        }
    }
    @Test fun approvedCaptureTicketIsSingleUse() {
        val gate = LocalCaptureGate()
        val id = gate.reserve()!!
        assertNull(gate.reserve())
        assertFalse(gate.claim(id))
        assertTrue(gate.approve(id))
        assertFalse(gate.approve(id))
        assertTrue(gate.claim(id))
        assertFalse(gate.claim(id))
        assertTrue(gate.finish(id, true, "ready"))
        assertFalse(gate.finish(id, true, "again"))
        assertEquals(LocalCapturePhase.COMPLETE, gate.state!!.phase)
    }
    @Test fun cancellationInvalidatesConsentAndCannotAffectNextTicket() {
        val gate = LocalCaptureGate()
        val a = gate.reserve()!!
        assertTrue(gate.approve(a))
        assertTrue(gate.cancel(a))
        assertFalse(gate.claim(a))
        val b = gate.reserve()!!
        assertNotEquals(a, b)
        assertFalse(gate.cancel(a))
        assertTrue(gate.approve(b))
        assertTrue(gate.claim(b))
        assertTrue(gate.cancel(b))
        assertFalse(gate.finish(b, true, "late result"))
        assertEquals(LocalCapturePhase.CANCELLED, gate.state!!.phase)
    }
    @Test fun staleWrongIdCannotBeApprovedOrFinished() {
        val gate = LocalCaptureGate()
        val id = gate.reserve()!!
        assertFalse(gate.approve("other"))
        assertTrue(gate.approve(id))
        assertTrue(gate.claim(id))
        assertFalse(gate.finish("other", true, "wrong"))
        assertTrue(gate.finish(id, false, "no frame"))
        assertEquals(LocalCapturePhase.FAILED, gate.state!!.phase)
    }
    @Test fun captureDimensionsRemainBoundedWithoutChangingAspect() {
        for ((w,h) in listOf(1080 to 2400, 2400 to 1080, 3840 to 2160, 640 to 480, 4096 to 4096)) {
            val s = boundedCaptureSize(w,h)!!
            assertTrue(s.width <= w && s.height <= h)
            assertTrue(maxOf(s.width,s.height) <= 1920)
            assertTrue(s.width.toLong()*s.height <= 2_100_000)
            assertEquals(w.toDouble()/h, s.width.toDouble()/s.height, .01)
        }
        assertNull(boundedCaptureSize(0, 100))
        assertNull(boundedCaptureSize(100, -1))
    }
    @Test fun localCaptureIdsCannotBePathsOrArbitraryUris() {
        assertTrue(validLocalCaptureId("a0000000-0000-0000-0000-000000000001"))
        listOf(null, "", "../image", "content://a/b", "file.png", "/tmp/x","a0000000-0000-0000-0000-000000000001.png").forEach {
            assertFalse(validLocalCaptureId(it))
        }
    }
}
