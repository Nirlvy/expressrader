package com.expressradar.hyper.tracking

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class SingleFlight<T> {
    private val mutex = Mutex()
    private var current: CompletableDeferred<T>? = null

    suspend fun run(work: suspend () -> T): T {
        while (true) {
            val (result, owner) = mutex.withLock {
                current?.let { it to false } ?: CompletableDeferred<T>().also { current = it }.let { it to true }
            }
            if (owner) {
                val completed = runCatching { work() }
                withContext(NonCancellable) {
                    mutex.withLock {
                        current = null
                        completed.fold(result::complete, result::completeExceptionally)
                    }
                }
                return completed.getOrThrow()
            }
            try {
                return result.await()
            } catch (_: CancellationException) {
                // A cancelled owner leaves the remaining trigger free to run.
                currentCoroutineContext().ensureActive()
            }
        }
    }
}