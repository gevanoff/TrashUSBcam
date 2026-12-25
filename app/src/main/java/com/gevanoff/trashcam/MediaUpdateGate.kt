package com.gevanoff.trashcam

import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** A lease starts before a media operation is queued or the recorder starts.
 * It remains active across UI stop, recorder drain and MediaStore publication.
 * Process scope also protects an operation still finishing after view recreation.
 */
internal object MediaUpdateGate {
    private val pending = AtomicInteger()
    val busy: Boolean get() = pending.get() != 0
    private val unresolvedUsb = AtomicBoolean(false)
    val usbShutdownUncertain: Boolean get() = unresolvedUsb.get()
    fun markUsbShutdownUncertain() { unresolvedUsb.set(true) }

    fun begin(): Lease {
        pending.incrementAndGet()
        return Lease()
    }

    internal class Lease internal constructor() {
        private val finished = AtomicBoolean(false)
        fun finish() {
            if (finished.compareAndSet(false, true)) MediaUpdateGate.pending.decrementAndGet()
        }

        fun submit(executor: Executor, work: () -> Unit) {
            try {
                executor.execute { try { work() } finally { finish() } }
            } catch (error: RuntimeException) {
                finish()
                throw error
            }
        }
    }
}
