package com.geozelot.homer.data.net

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Waits at most [timeoutMs] for [work], and returns null if it has not finished by then.
 *
 * `withTimeoutOrNull` around the work itself does not do this. Every request Homer makes ends in
 * OkHttp's blocking `execute()` inside `withContext(Dispatchers.IO)`, which no coroutine
 * cancellation interrupts — the timeout fires, and then waits for the request to finish anyway.
 * A three-second cap on a Play tap took as long as the server did: half a minute and more.
 *
 * So the work runs on its own in [scope], and only the WAITING is timed — waiting can be cancelled.
 * Work that misses the deadline goes on to its own end and its answer is dropped, which makes this
 * only for work that is safe to finish unobserved: a read, a sync whose result lands in the
 * database anyway. Work with an effect the caller must be able to call off — signing in, saving
 * credentials — keeps that effect out of [work] and applies it after this returns.
 */
suspend fun <T> awaitAtMost(scope: CoroutineScope, timeoutMs: Long, work: suspend CoroutineScope.() -> T): T? =
    awaitAtMost(scope.async(block = work), timeoutMs)

/** [awaitAtMost] for work already under way — several waiters can share one. */
suspend fun <T> awaitAtMost(work: Deferred<T>, timeoutMs: Long): T? = try {
    withTimeoutOrNull(timeoutMs) { work.await() }
} catch (e: CancellationException) {
    // Either this waiter was cancelled, which must go on up, or the WORK was — its scope closing,
    // say — which is only "no answer" to a waiter that is itself still running. Let through, it
    // would end the waiter as quietly as a cancellation of its own.
    currentCoroutineContext().ensureActive()
    null
}
