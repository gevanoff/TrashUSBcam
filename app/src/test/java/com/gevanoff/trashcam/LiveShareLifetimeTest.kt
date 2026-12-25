package com.gevanoff.trashcam

import org.junit.Assert.*
import org.junit.Test
import java.util.ArrayDeque
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

class LiveShareLifetimeTest {
    private class Queue : Executor {
        val work = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) { work.add(command) }
        fun runNext() { work.removeFirst().run() }
    }

    @Test fun keepsGateAcrossCreationViewDestructionAndBothCleanupWorkers() {
        val lifetime = LiveShareLifetime()
        val rtc = Queue()
        val network = Queue()
        val events = mutableListOf<String>()
        try {
            assertTrue(MediaUpdateGate.busy) // session creation is in flight
            network.execute { events += "creation" }
            rtc.execute { events += "frame" }
            // Closing clears the UI reference independently of these queue jobs.
            lifetime.close(rtc, network,
                { assertTrue(MediaUpdateGate.busy); events += "rtc cleanup" },
                { assertTrue(MediaUpdateGate.busy); events += "server cleanup" },
                { _, error -> fail(error.toString()) })
            lifetime.close(rtc, network, { fail("duplicate RTC") }, { fail("duplicate network") },
                { _, error -> fail(error.toString()) })
            assertTrue(MediaUpdateGate.busy)
            rtc.runNext()
            rtc.runNext()
            assertTrue(MediaUpdateGate.busy)
            network.runNext()
            assertTrue(MediaUpdateGate.busy)
            network.runNext()
            assertFalse(MediaUpdateGate.busy)
            assertEquals(listOf("frame", "rtc cleanup", "creation", "server cleanup"), events)
            assertTrue(rtc.work.isEmpty() && network.work.isEmpty())
        } finally {
            // Never leave process-scoped test state pending.
            lifetime.close(rtc, network, {}, {}, { _, _ -> })
            while (rtc.work.isNotEmpty()) rtc.runNext()
            while (network.work.isNotEmpty()) network.runNext()
        }
    }

    @Test fun rejectedWorkerAndTerminalRevocationFailureReleaseOnlyAfterBoth() {
        val lifetime = LiveShareLifetime()
        val network = Queue()
        val failures = mutableListOf<String>()
        try {
            lifetime.close(Executor { throw RejectedExecutionException() }, network,
                { fail("rejected work cannot run") }, { throw IllegalStateException("DELETE failed") },
                { leg, _ -> failures += leg })
            assertEquals(listOf("RTC"), failures)
            assertTrue(MediaUpdateGate.busy)
            network.runNext()
            assertEquals(listOf("RTC", "signaling"), failures)
            assertFalse(MediaUpdateGate.busy)
        } finally {
            lifetime.close(Executor { it.run() }, network, {}, {}, { _, _ -> })
            while (network.work.isNotEmpty()) network.runNext()
        }
    }

    @Test fun initializationFailureBothQueuesRejectedEndsLease() {
        val lifetime = LiveShareLifetime()
        val rejected = Executor { throw RejectedExecutionException("worker stopped") }
        val failures = mutableListOf<String>()
        lifetime.close(rejected, rejected, { fail("RTC") }, { fail("network") },
            { leg, _ -> failures += leg })
        assertEquals(listOf("RTC", "signaling"), failures)
        assertFalse(MediaUpdateGate.busy)
    }
}
