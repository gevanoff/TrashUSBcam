package com.gevanoff.trashcam

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

class MediaUpdateGateTest {
    @Test fun leaseBridgesRecorderStopAndQueuedPublication() {
        val lease = MediaUpdateGate.begin()
        var queued: Runnable? = null
        try {
            assertTrue(MediaUpdateGate.busy) // recorder starts
            // UI stop does not end this lease. Its terminal callback queues publication.
            lease.submit(Executor { queued = it }) {
                assertTrue(MediaUpdateGate.busy) // inside MediaStore copy
            }
            assertNotNull(queued)
            assertTrue(MediaUpdateGate.busy) // queued, not yet running
            queued!!.run()
            assertFalse(MediaUpdateGate.busy)
            lease.finish() // duplicate terminal callback cannot underflow
            assertFalse(MediaUpdateGate.busy)
        } finally { lease.finish() }
    }

    @Test fun overlappingOperationsAndWorkerFailureReleaseIndependently() {
        val video = MediaUpdateGate.begin()
        val photo = MediaUpdateGate.begin()
        try {
            try {
                video.submit(Executor { it.run() }) { throw IllegalStateException("publication failed") }
                fail("expected worker failure")
            } catch (_: IllegalStateException) {}
            assertTrue(MediaUpdateGate.busy)
            photo.finish()
            assertFalse(MediaUpdateGate.busy)
        } finally { video.finish(); photo.finish() }
    }

    @Test fun rejectedQueueAndCancelledBeforeSubmissionRelease() {
        val rejected = MediaUpdateGate.begin()
        val cancelled = MediaUpdateGate.begin()
        try {
            try {
                rejected.submit(Executor { throw RejectedExecutionException() }) { fail("must not execute") }
                fail("expected rejection")
            } catch (_: RejectedExecutionException) {}
            assertTrue(MediaUpdateGate.busy)
            cancelled.finish()
            assertFalse(MediaUpdateGate.busy)
        } finally { rejected.finish(); cancelled.finish() }
    }
}
