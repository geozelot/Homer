package com.geozelot.homer.data.net

import android.util.Log
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer

/**
 * What the server actually answered — per address, and whether a server is failing as a whole.
 *
 * Every request to the user's servers passes through the one authenticated client, playback and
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
 * Kept per server, because the books and the progress can live on two different ones: a library
 * opened from a share link on a friend's Nextcloud, progress synced to the user's own. One of them
 * failing says nothing about the other.
 *
 * Callers ask [answeredOk] before treating an empty read as a fact about a file, [answeredGone]
 * for a file the server says is not there, [worthAsking] before sending work to a server that has
 * been failing, and watch [troubles] to say so.
 */
@Singleton
class ServerAnswers @Inject constructor() : Interceptor {

    /** Why a server is not answering usefully right now. */
    sealed interface Trouble {
        /** It answers, with an error: [code] is the most recent HTTP status (5xx). */
        data class ServerError(val code: Int) : Trouble

        /** Nothing came back at all: connection refused, timed out, name not found. */
        data object Unreachable : Trouble

        /**
         * It is turning this network away (HTTP 429): Nextcloud's brute-force protection, after
         * too many failed sign-ins from the address. Not Homer's alone to cause, nor to fix.
         */
        data object Throttled : Trouble

        /**
         * It refused Homer's sign-in. Not recorded here — see [SignInGuard] — but said in the same
         * place, so it is one of these.
         */
        data object SignInRefused : Trouble
    }

    private val lock = Any()

    /** Last status per address, [TRANSPORT_FAILURE] for none. Access-ordered, so it forgets the oldest. */
    private val lastStatus = object : LinkedHashMap<String, Int>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>?) = size > MAX_REMEMBERED
    }

    /** A run of failed answers from one server; any answer that is not a failure ends it. */
    private class Streak {
        var failures = 0
        var lastCode = 0
        var sinceMs = 0L
        var lastFailureAtMs = 0L

        /** Which addresses failed in this run — one file failing over and over is that file's problem. */
        val addresses = HashSet<String>()
    }

    /** Per server, keyed by [serverOf]. */
    private val streaks = HashMap<String, Streak>()

    private val _troubles = MutableStateFlow<Map<String, Trouble>>(emptyMap())

    /**
     * The servers that have failed [FAILURES_FOR_TROUBLE] requests in a row, across more than one
     * address, keyed by [serverOf]. Stays until that server answers again.
     */
    val troubles: StateFlow<Map<String, Trouble>> = _troubles.asStateFlow()

    /** The trouble of the server [url] lives on, if it has any. */
    fun troubleFor(url: String): Trouble? = serverOf(url)?.let { _troubles.value[it] }

    /**
     * Whether to send [url]'s server more work now. Yes unless it is in trouble — and yes again once
     * it has been quiet for [RETRY_AFTER_MS] even so, because work held back sends nothing, and a
     * server that recovered would otherwise never get the request that shows it.
     */
    fun worthAsking(url: String): Boolean {
        val server = serverOf(url) ?: return true
        synchronized(lock) {
            val trouble = _troubles.value[server] ?: return true
            val streak = streaks[server] ?: return true
            // A throttled address stays throttled for as long as its failures are recent — half an
            // hour for the refusals — so it is left alone for longer.
            val rest = if (trouble == Trouble.Throttled) THROTTLED_REST_MS else RETRY_AFTER_MS
            return System.currentTimeMillis() - streak.lastFailureAtMs >= rest
        }
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val url = request.url
        val response = try {
            chain.proceed(request)
        } catch (e: IOException) {
            // A cancelled call is Homer changing its mind — a seek, a closed player, a pass that
            // stopped — and says nothing about the server. Nor about the file: whatever was last
            // heard about this address is no longer the latest word on it.
            if (chain.call().isCanceled()) forget(url) else record(url, TRANSPORT_FAILURE)
            throw e
        }
        // Answered here, not by the server — see SignInGuard. It says nothing about the server.
        if (response.header(SignInGuard.NOT_SENT_HEADER) != null) return response
        record(url, response.code)
        // The status arrives with the headers, and the file after them. A body that then stalls
        // or breaks off is a read that failed, whatever the status said.
        return response.newBuilder().body(WatchedBody(response.body, url, chain.call())).build()
    }

    /**
     * Whether the last request to [url] was answered with a success and its body was not cut short
     * — so that a reader which came back empty-handed saw the file and genuinely found nothing in it.
     * False for a server error, an authentication refusal, a file that is no longer there, a failed
     * connection or body, and for an address this has never seen: an answer nobody received is not a
     * fact about the file.
     */
    fun answeredOk(url: String): Boolean = lastCode(url)?.let { it in 200..399 } ?: false

    /**
     * Whether the server said [url] is not there for us: gone (404, 410) or refused for this one file
     * (403). An answer about the file, which no amount of asking again will change.
     */
    fun answeredGone(url: String): Boolean = lastCode(url)?.let { it == 403 || it == 404 || it == 410 } ?: false

    private fun lastCode(url: String): Int? {
        val key = url.toHttpUrlOrNull()?.toString() ?: url
        return synchronized(lock) { lastStatus[key] }
    }

    private fun forget(url: HttpUrl) {
        synchronized(lock) { lastStatus.remove(url.toString()) }
    }

    /** A body read that failed — or that Homer itself broke off, which says nothing about the server. */
    private fun bodyFailed(url: HttpUrl, call: Call, closedByUs: Boolean, e: IOException) {
        val ours = closedByUs || call.isCanceled() || (e is InterruptedIOException && e !is SocketTimeoutException)
        if (ours) forget(url) else record(url, TRANSPORT_FAILURE)
    }

    private fun record(url: HttpUrl, code: Int) {
        val key = url.toString()
        val server = serverKey(url)
        // 2xx and 3xx (304 Not Modified, a redirect) are the server doing its job, and so are the
        // 4xx answers that mean "this request, not the server": 404 for a file that is gone, 412 for
        // a conflicting write. 501 (a method it does not offer) and 507 (the account is full) are
        // answers too. The rest of 5xx and no answer at all say the server itself is in trouble.
        val serverFailed = code == TRANSPORT_FAILURE || (code >= 500 && code != 501 && code != 507)
        var started: Trouble? = null
        var ended: Pair<Int, Long>? = null
        synchronized(lock) {
            lastStatus[key] = code
            val now = System.currentTimeMillis()
            if (code == 429) {
                // One is enough: it is not a hiccup but the server saying "not from you, not now".
                val streak = streaks.getOrPut(server) { Streak() }
                if (streak.failures == 0) streak.sinceMs = now
                streak.failures++
                streak.lastCode = code
                streak.lastFailureAtMs = now
                if (_troubles.value[server] != Trouble.Throttled) {
                    if (_troubles.value[server] == null) started = Trouble.Throttled
                    _troubles.value = _troubles.value + (server to Trouble.Throttled)
                }
            } else if (serverFailed) {
                val streak = streaks.getOrPut(server) { Streak() }
                if (streak.failures == 0) streak.sinceMs = now
                streak.failures++
                streak.lastCode = code
                streak.lastFailureAtMs = now
                streak.addresses += key
                if (streak.failures >= FAILURES_FOR_TROUBLE && streak.addresses.size >= ADDRESSES_FOR_TROUBLE) {
                    val trouble = if (code == TRANSPORT_FAILURE) Trouble.Unreachable else Trouble.ServerError(code)
                    val before = _troubles.value[server]
                    if (before != trouble) {
                        if (before == null) started = trouble
                        _troubles.value = _troubles.value + (server to trouble)
                    }
                }
            } else {
                val streak = streaks.remove(server)
                if (server in _troubles.value) {
                    ended = (streak?.failures ?: 0) to (streak?.sinceMs ?: now)
                    _troubles.value = _troubles.value - server
                }
            }
        }
        // One line when it starts and one when it ends, instead of one stack trace per request.
        started?.let { Log.w(TAG, "a server is ${describe(it)}; holding back work that needs it") }
        ended?.let { (count, since) ->
            Log.i(TAG, "server answering again after $count failed requests over ${(System.currentTimeMillis() - since) / 1000}s")
        }
    }

    private fun describe(trouble: Trouble) = when (trouble) {
        is Trouble.ServerError -> "answering with HTTP ${trouble.code}"
        Trouble.Unreachable -> "not reachable"
        Trouble.Throttled -> "turning this network away (HTTP 429, brute-force protection)"
        Trouble.SignInRefused -> "refusing the sign-in"
    }

    /**
     * The response body, watched for a read that fails part-way. Closing it is the reader's own
     * doing — a seek, a player let go, a probe that has what it needs — and a read that a close cut
     * short is not the server's failure.
     */
    private inner class WatchedBody(
        private val delegate: ResponseBody,
        private val url: HttpUrl,
        private val call: Call,
    ) : ResponseBody() {
        @Volatile
        private var closed = false

        private val source: BufferedSource by lazy {
            object : ForwardingSource(delegate.source()) {
                override fun read(sink: Buffer, byteCount: Long): Long = try {
                    super.read(sink, byteCount)
                } catch (e: IOException) {
                    bodyFailed(url, call, closed, e)
                    throw e
                }
            }.buffer()
        }

        override fun contentType(): MediaType? = delegate.contentType()

        override fun contentLength(): Long = delegate.contentLength()

        override fun source(): BufferedSource = source

        override fun close() {
            closed = true
            delegate.close()
        }
    }

    companion object {
        private const val TAG = "HomerNet"
        private const val TRANSPORT_FAILURE = 0
        private const val MAX_REMEMBERED = 512

        /**
         * Three in a row. One failure is a hiccup the caller retries; a run of them across different
         * requests is the server, and every further request until it recovers is wasted.
         */
        private const val FAILURES_FOR_TROUBLE = 3

        /**
         * Across at least two addresses. A player retries a file the server cannot serve several
         * times over, and that one broken file stopped every length pass at the book it belongs to.
         */
        private const val ADDRESSES_FOR_TROUBLE = 2

        /** How long a failing server is left alone before one more request is let through to it. */
        const val RETRY_AFTER_MS = 60_000L

        /** The same for one that is throttling this network — see [Trouble.Throttled]. */
        const val THROTTLED_REST_MS = 5 * 60_000L

        /** The server part of [url] — scheme, host and port — or null for one that is not http(s). */
        fun serverOf(url: String): String? = url.toHttpUrlOrNull()?.let(::serverKey)

        private fun serverKey(url: HttpUrl) = "${url.scheme}://${url.host}:${url.port}"
    }
}
