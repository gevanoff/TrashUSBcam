package com.gevanoff.trashcam

import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Covers live-share creation, active streaming and both independent terminal
 * cleanup paths, even after the view is destroyed or onEnded clears its reference.
 * A terminal revocation failure is not evidence of successful server deletion.
 */
internal class LiveShareLifetime {
    private val lease = MediaUpdateGate.begin()
    private val closed = AtomicBoolean(false)
    private val legs = AtomicInteger(2)

    fun close(
        rtcWorker: Executor, networkWorker: Executor,
        disposeRtc: () -> Unit, revokeSession: () -> Unit,
        onFailure: (String, Throwable) -> Unit
    ) {
        if (!closed.compareAndSet(false, true)) return
        finishOn(rtcWorker, "RTC", disposeRtc, onFailure)
        finishOn(networkWorker, "signaling", revokeSession, onFailure)
    }

    private fun finishOn(
        worker: Executor, leg: String, work: () -> Unit,
        onFailure: (String, Throwable) -> Unit
    ) {
        val done = AtomicBoolean(false)
        fun finish() {
            if (done.compareAndSet(false, true) && legs.decrementAndGet() == 0) lease.finish()
        }
        fun report(error: Throwable) {
            // Diagnostics must not prevent the other cleanup leg from being queued.
            runCatching { onFailure(leg, error) }
        }
        try {
            worker.execute {
                try { work() }
                catch (error: Exception) { report(error) }
                catch (error: LinkageError) { report(error) }
                finally { finish() }
            }
        } catch (error: RuntimeException) {
            report(error)
            finish()
        } catch (error: LinkageError) {
            report(error)
            finish()
        }
    }
}
