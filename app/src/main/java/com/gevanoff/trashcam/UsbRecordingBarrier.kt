package com.gevanoff.trashcam

/**
 * Serialized on the main thread, as AUSBC 3.2.7 calls back inside its constructor
 * or posts to its main Handler. An early error is not proof that startup stopped:
 * CameraClient continues launching encoders after Mp4Muxer reports that error.
 *
 * The pinned stopEncode requests asynchronous shutdown. Before onBegin (both
 * muxer tracks ready), startup may still reset its encode state after Stop was
 * requested. There is no public encoder-join receipt. Keep the update lease
 * blocked in this uncertain case; never release it merely on a timeout.
 */
internal class UsbRecordingBarrier(
    private val stopNative: () -> Unit,
    private val finished: (Terminal) -> Unit,
    private val uncertain: (String) -> Unit
) {
    sealed class Terminal {
        data class Error(val message: String?) : Terminal()
        data class Complete(val path: String?) : Terminal()
    }

    private var startReturned = false
    private var began = false
    private var stopping = false
    private var stopSucceeded = false
    private var delivered = false
    private var unresolved = false
    private var pending: Terminal? = null

    fun onBegin(): Boolean {
        if (delivered || unresolved || stopSucceeded || pending != null) return false
        began = true
        return true
    }

    fun onStartReturned() {
        startReturned = true
        settle()
    }

    fun onTerminal(terminal: Terminal) {
        if (delivered || unresolved || pending != null) return
        pending = terminal
        settle()
    }

    /** A user can retry Stop in the uncertain state. It still cannot certify
     * termination of a worker whose startup was not acknowledged. */
    fun requestStop(): Boolean {
        if (delivered) return true
        if (unresolved) {
            try { stopNative() } catch (_: RuntimeException) {}
            return false
        }
        val stopped = ensureStopped()
        settle()
        return stopped && !unresolved
    }

    private fun ensureStopped(): Boolean {
        if (!startReturned || stopping || unresolved) return false
        if (!stopSucceeded) {
            stopping = true
            try {
                stopNative()
                stopSucceeded = true
            } catch (error: RuntimeException) {
                markUncertain(error.localizedMessage ?: "USB stop failed")
            } finally {
                stopping = false
            }
        }
        if (!unresolved && !began) {
            val message = (pending as? Terminal.Error)?.message ?: "USB startup was not acknowledged"
            markUncertain(message)
        }
        return stopSucceeded && !unresolved
    }

    private fun settle() {
        val result = pending ?: return
        if (!startReturned || stopping || delivered || unresolved) return
        if (!ensureStopped()) return
        delivered = true
        finished(result)
    }

    private fun markUncertain(reason: String) {
        if (unresolved) return
        unresolved = true
        uncertain(reason)
    }
}
