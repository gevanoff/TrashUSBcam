package com.gevanoff.trashcam

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Executor

class UsbRecordingBarrierTest {
    @Test fun constructorErrorDefersStopUntilStartupReturnsAndKeepsLease() {
        val lease = MediaUpdateGate.begin()
        var continuedStartup = false
        var stops = 0
        var warning: String? = null
        val barrier = UsbRecordingBarrier(
            stopNative = { assertTrue("startup must return before Stop", continuedStartup); stops++ },
            finished = { fail("pre-begin shutdown cannot certify termination") },
            uncertain = { warning = it }
        )
        try {
            // AUSBC's muxer constructor reports an error, then CameraClient starts encoders.
            barrier.onTerminal(UsbRecordingBarrier.Terminal.Error("muxer constructor failed"))
            assertEquals(0, stops)
            assertNull(warning)
            assertTrue(MediaUpdateGate.busy)
            continuedStartup = true
            barrier.onStartReturned()
            assertEquals(1, stops)
            assertEquals("muxer constructor failed", warning)
            assertTrue(MediaUpdateGate.busy)
            // Explicit Stop is still available. A release callback from a failed muxer
            // is not proof that the independently started encoder workers terminated.
            assertFalse(barrier.requestStop())
            assertEquals(2, stops)
            assertFalse(barrier.onBegin())
            barrier.onTerminal(UsbRecordingBarrier.Terminal.Complete("possibly-incomplete.mp4"))
            assertTrue(MediaUpdateGate.busy)
        } finally { lease.finish() } // test cleanup only; production stays fail closed
    }

    @Test fun acknowledgedRecordingStopsAndKeepsLeaseThroughQueuedPublication() {
        val lease = MediaUpdateGate.begin()
        var stops = 0
        var pending: Runnable? = null
        var completed: UsbRecordingBarrier.Terminal? = null
        val barrier = UsbRecordingBarrier(
            stopNative = { stops++ },
            finished = {
                completed = it
                lease.submit(Executor { task -> pending = task }) { assertTrue(MediaUpdateGate.busy) }
            },
            uncertain = { fail(it) }
        )
        try {
            barrier.onStartReturned()
            assertTrue(barrier.onBegin())
            assertTrue(barrier.requestStop())
            assertEquals(1, stops)
            assertTrue(MediaUpdateGate.busy)
            val result = UsbRecordingBarrier.Terminal.Complete("saved.mp4")
            barrier.onTerminal(result)
            assertEquals(result, completed)
            assertEquals(1, stops)
            assertTrue(MediaUpdateGate.busy)
            pending!!.run()
            assertFalse(MediaUpdateGate.busy)
            barrier.onTerminal(result)
            assertEquals(1, stops)
        } finally { lease.finish() }
    }

    @Test fun asyncErrorAfterBeginStopsEncodersBeforeTerminalPublication() {
        val events = mutableListOf<String>()
        val error = UsbRecordingBarrier.Terminal.Error("Mutation of _data")
        val barrier = UsbRecordingBarrier(
            stopNative = { events += "stop" },
            finished = { assertEquals(error, it); events += "finish" },
            uncertain = { fail(it) }
        )
        barrier.onStartReturned()
        assertTrue(barrier.onBegin())
        barrier.onTerminal(error)
        assertEquals(listOf("stop", "finish"), events)
    }

    @Test fun stopFailurePreservesUncertaintyAndExplicitRetry() {
        var stops = 0
        var warnings = 0
        val barrier = UsbRecordingBarrier(
            stopNative = { stops++; if (stops == 1) throw IllegalStateException("stop failed") },
            finished = { fail("cannot prove shutdown") },
            uncertain = { warnings++ }
        )
        barrier.onStartReturned()
        assertTrue(barrier.onBegin())
        assertFalse(barrier.requestStop())
        assertEquals(1, warnings)
        assertFalse(barrier.requestStop())
        assertEquals(2, stops)
        barrier.onTerminal(UsbRecordingBarrier.Terminal.Complete("possibly-incomplete.mp4"))
        assertEquals(1, warnings)
    }
}
