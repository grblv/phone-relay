package dev.phonerelay

import java.io.IOException
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException

fun failureReason(error: Throwable): String {
    val reasons = mutableListOf<String>()
    for (current in failureCauses(error)) {
        val wrapper = current is ExecutionException || current is CompletionException
        if (!wrapper || current.cause == null) {
            val message = current.localizedMessage?.takeIf { it.isNotBlank() } ?: current.javaClass.simpleName
            val code =
                when (current) {
                    is ReceiverOperationRejected -> "HTTP ${current.status}"
                    else -> null
                }
            reasons += if (code != null && !message.contains(code)) "$message [$code]" else message
        }
    }
    return reasons.distinct().joinToString("\nCaused by: ")
}

/** What went wrong with a sync, to keep and to show. Any other exception may quote a notification, so only its type is told. */
internal fun syncFailure(error: Exception): String =
    if (error is IOException || error is ReceiverOperationRejected) failureReason(error) else error.javaClass.simpleName

internal fun failureCauses(error: Throwable): List<Throwable> {
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    val causes = mutableListOf<Throwable>()
    var current: Throwable? = error
    while (current != null && seen.add(current)) {
        causes += current
        current = current.cause
    }
    return causes
}
