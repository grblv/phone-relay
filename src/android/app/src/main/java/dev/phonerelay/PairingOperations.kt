package dev.phonerelay

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
    private val mutableWorking = MutableStateFlow(false)

    /** An operation that makes no way for a tap is running. */
    val working: StateFlow<Boolean> = mutableWorking.asStateFlow()

    /** Runs [block] unless an operation is already running; one that yields makes way for it. */
    fun runIfIdle(block: suspend () -> Unit) {
        if (current?.isActive == true && !yields) return
        current?.cancel()
        yields = false
        start(block)
    }

    /** Runs [block] once any running operation has finished; never drops it. With [yields], a tap ends it. */
    fun runAfterCurrent(
        yields: Boolean = false,
        block: suspend () -> Unit,
    ) {
        this.yields = yields && (this.yields || current?.isActive != true)
        start(block)
    }

    fun cancel() {
        current?.cancel()
    }

    private fun start(block: suspend () -> Unit) {
        val previous = current
        val job =
            scope.launch {
                previous?.join()
                try {
                    block()
                } catch (exception: Exception) {
                    if (exception is CancellationException) throw exception
                    failed()
                }
            }
        current = job
        showWorking()
        job.invokeOnCompletion { showWorking() }
    }

    private fun showWorking() {
        mutableWorking.value = current?.isActive == true && !yields
    }
}
