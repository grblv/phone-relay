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
    private var yields = false

    /** Runs [block] unless an operation is already running; one that yields makes way for it. */
    fun runIfIdle(block: suspend () -> Unit) {
        if (current?.isActive == true && !yields) return
        current?.cancel()
        yields = false
        current = start(current, block)
    }

    /** Runs [block] once any running operation has finished; never drops it. With [yields], a tap ends it. */
    fun runAfterCurrent(
        yields: Boolean = false,
        block: suspend () -> Unit,
    ) {
        this.yields = yields && (this.yields || current?.isActive != true)
        current = start(current, block)
    }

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
