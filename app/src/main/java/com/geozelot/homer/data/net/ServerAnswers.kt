package com.geozelot.homer.data.net

import android.util.Log
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Response

/**
 * What the server actually answered — per address, and whether it is failing as a whole.
 *
 * Every request to the user's server passes through the one authenticated client, playback and
 * downloads and the length and tag reads included, so this sees all of it. It exists because
 * "the phone is online" and "the server answered" are different facts, and code that only had
 * the first one drew the wrong conclusions from the second:
 *
 *  - The length pass recorded a file as having NO length, and a book as having NO genre, whenever
 *    a read failed while the phone was online. A server answering HTTP 500 to everything for twenty
 *    minutes marked a whole library that way, and the pass kept going book after book, each one a
 *    fresh failed read, for as long as the server stayed broken.
 *  - The player said "Can't reach the server" for every error, a server error included, while the
 *    connection was perfectly good.
 *
 * Callers ask [answeredOk] before treating an empty read as a fact about a file, and watch [trouble]
 * to stop work, and to say so, while the server is failing.
 */
@Singleton
class ServerAnswers @Inject constructor() : Interceptor {

    /** Why the server is not answering usefully right now. */
    sealed interface Trouble {
        /** It answers, with an error: [code] is the most recent HTTP status (5xx). */
        data class ServerError(val code: Int) : Trouble

        /** Nothing came back at all: connection refused, timed out, name not found. */
        data object Unreachable : Trouble
    }

    private val lock = Any()

    /** Last status per address, [TRANSPORT_FAILURE] for none. Access-ordered, so it forgets the oldest. */
    private val lastStatus = object : LinkedHashMap<String, Int>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>?) = size > MAX_REMEMBERED
    }

    /** Consecutive failed answers across all addresses; any success ends the run. */
    private var failures = 0
    private var lastFailureCode = 0
    private var failingSinceMs = 0L

    private val _trouble = MutableStateFlow<Trouble?>(null)

    /** Non-null while the server has failed [FAILURES_FOR_TROUBLE] requests in a row. */
    val trouble: StateFlow<Trouble?> = _trouble.asStateFlow()

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val key = request.url.toString()
        val response = try {
            chain.proceed(request)
        } catch (e: IOException) {
            // A cancelled call is Homer changing its mind — a seek, a closed player, a pass that
            // stopped — and says nothing about the server.
            if (!chain.call().isCanceled()) record(key, TRANSPORT_FAILURE)
            throw e
        }
        record(key, response.code)
        return response
    }

    /**
     * Whether the last request to [url] was answered with a success — so that a reader which came
     * back empty-handed saw the file and genuinely found nothing in it. False for a server error, an
     * authentication refusal, a file that is no longer there, a failed connection, and for an
     * address this has never seen: an answer nobody received is not a fact about the file.
     */
    fun answeredOk(url: String): Boolean {
        val key = url.toHttpUrlOrNull()?.toString() ?: url
        val code = synchronized(lock) { lastStatus[key] } ?: return false
        return code in 200..399
    }

    private fun record(key: String, code: Int) {
        // 2xx and 3xx (304 Not Modified, a redirect) are the server doing its job, and so are the
        // 4xx answers that mean "this request, not the server": 404 for a file that is gone, 412 for
        // a conflicting write. Only 5xx and no answer at all say the server itself is in trouble.
        val serverFailed = code == TRANSPORT_FAILURE || code >= 500
        var started: Trouble? = null
        var ended: Pair<Int, Long>? = null
        synchronized(lock) {
            lastStatus[key] = code
            if (serverFailed) {
                if (failures == 0) failingSinceMs = System.currentTimeMillis()
                failures++
                lastFailureCode = code
                if (failures >= FAILURES_FOR_TROUBLE) {
                    val now = if (code == TRANSPORT_FAILURE) Trouble.Unreachable else Trouble.ServerError(code)
                    if (_trouble.value != now) {
                        if (_trouble.value == null) started = now
                        _trouble.value = now
                    }
                }
            } else {
                if (_trouble.value != null) ended = failures to failingSinceMs
                failures = 0
                _trouble.value = null
            }
        }
        // One line when it starts and one when it ends, instead of one stack trace per request.
        started?.let { Log.w(TAG, "server is ${describe(it)}; holding back work that needs it") }
        ended?.let { (count, since) ->
            Log.i(TAG, "server answering again after $count failed requests over ${(System.currentTimeMillis() - since) / 1000}s")
        }
    }

    private fun describe(trouble: Trouble) = when (trouble) {
        is Trouble.ServerError -> "answering with HTTP ${trouble.code}"
        Trouble.Unreachable -> "not reachable"
    }

    private companion object {
        const val TAG = "HomerNet"
        const val TRANSPORT_FAILURE = 0
        const val MAX_REMEMBERED = 512

        /**
         * Three in a row. One failure is a hiccup the caller retries; a run of them across different
         * requests is the server, and every further request until it recovers is wasted.
         */
        const val FAILURES_FOR_TROUBLE = 3
    }
}
