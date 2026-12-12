package dev.silver.burble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The one line each server session logs at its end, which a problem report carries. */
@RunWith(RobolectricTestRunner::class)
class SessionLogTest {
    @Test fun aFailureSaysItsCauses() {
        val e = java.io.IOException("stream was reset: CANCEL", java.net.SocketTimeoutException("timeout"))
        assertEquals("IOException: stream was reset: CANCEL <- SocketTimeoutException: timeout", describe(e))
    }

    @Test fun theLineSaysWhatFailedAndHoldsNoWords() {
        val s = Stats().apply { audioBytes = 4096; responses = 2; connection = "reused"; protocol = "h2" }
        val failed = s.line(Result.failure(S3Exception(14, "unavailable")))
        assertTrue(failed, failed.startsWith("session ended: S3Exception: gRPC 14: unavailable;"))
        assertTrue(failed, failed.contains("4096 bytes of audio queued, 2 responses; connection reused h2; network "))
        val ok = s.line(Result.success("my secret words"))
        assertTrue(ok, ok.startsWith("session ended: text;"))
        assertFalse(ok, ok.contains("secret"))
    }
}
