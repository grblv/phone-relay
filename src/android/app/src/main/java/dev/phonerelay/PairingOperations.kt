package dev.phonerelay

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Runs the pairing screen's operations one at a time. A tap while an operation runs is
 * ignored, so a button cannot submit twice; a scanned code waits its turn instead, because
 * the camera has already closed and a dropped scan would vanish without a trace.
 */
internal class PairingOperations(
    private val scope: CoroutineScope,
    private val failed: () -> Unit,
) {
    private var current: Job? = null

    /** Runs [block] unless an operation is already running. */
    fun runIfIdle(block: suspend () -> Unit) {
        if (current?.isActive == true) return
        current = start(null, block)
    }

    /** Runs [block] once any running operation has finished; never drops it. */
    fun runAfterCurrent(block: suspend () -> Unit) {
        current = start(current, block)
    }

    /** Whether [cancel] stopped the last operation before it finished. */
    val interrupted get() = current?.isCancelled == true

    fun cancel() {
        current?.cancel()
    }

    private fun start(
        previous: Job?,
        block: suspend () -> Unit,
    ) = scope.launch {
        previous?.join()
        try {
            block()
        } catch (exception: Exception) {
            if (exception is CancellationException) throw exception
            failed()
        }
    }
}
