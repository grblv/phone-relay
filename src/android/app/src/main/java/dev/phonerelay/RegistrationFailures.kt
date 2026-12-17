package dev.phonerelay

/** A failed receiver call is worth retrying; only the receiver no longer knowing this phone needs setting up again. */
internal fun connectionProblem(error: Throwable): ConnectionProblem {
    // The receiver answers 401 for an unknown phone or a bad phone signature, apart from a refused login.
    if (failureCauses(error).any { it is ReceiverOperationRejected && it.status == 401 && !it.loginRefused }) return setUpLostProblem
    return ConnectionProblem(failureReason(error), requiresSetup = false, retryable = true)
}
