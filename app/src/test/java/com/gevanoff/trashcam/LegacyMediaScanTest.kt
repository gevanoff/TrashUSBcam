package com.gevanoff.trashcam

import org.junit.Assert.*
import org.junit.Test

class LegacyMediaScanTest {
    @Test fun scannerLeaseSurvivesCaptureCompletionAndNullUri() {
        val capture = MediaUpdateGate.begin()
        var callback: ((String?) -> Unit)? = null
        try {
            trackLegacyMediaScan<String> { completed -> callback = completed }
            capture.finish()
            assertTrue(MediaUpdateGate.busy)
            callback!!(null)
            assertFalse(MediaUpdateGate.busy)
            // Duplicate callbacks never underflow.
            callback!!("content://late")
            assertFalse(MediaUpdateGate.busy)
        } finally { capture.finish(); callback?.invoke(null) }
    }

    @Test fun successfulLegacyScanCompletesAndSynchronousFailureReleases() {
        trackLegacyMediaScan<String> { completed -> completed("content://saved") }
        assertFalse(MediaUpdateGate.busy)
        try {
            trackLegacyMediaScan<String> { throw IllegalStateException("scanner unavailable") }
            fail("expected synchronous failure")
        } catch (_: IllegalStateException) {}
        assertFalse(MediaUpdateGate.busy)
    }
}
