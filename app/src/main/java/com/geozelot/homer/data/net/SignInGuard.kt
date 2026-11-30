package com.geozelot.homer.data.net

import android.util.Log
import com.geozelot.homer.data.auth.NextcloudCredentials
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.Credentials
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

/**
 * Stops asking a server with a sign-in it has already refused.
 *
 * Nextcloud answers a run of failed sign-ins from one address by slowing that address down: every
 * request signed in with an app password first waits 0.1 s × 2^(failures in the last twelve hours),
 * up to 25 s, and more than ten failures in half an hour refuse it outright with HTTP 429. That is
 * every request from the address, correct passwords included — playback, the browser, the other
 * devices in the house.
 *
 * Homer with a revoked app password kept asking regardless: each length probe, each sync, each
 * cover and each stream sent the refused password again and waited out the delay, holding one of
 * the server's workers while it did. So once a sign-in is refused (HTTP 401), requests carrying it
 * are answered here, with the same 401, without going out — until the password changes (signing in
 * again sends a different one), somebody asks again on purpose ([forgetRefusals]), or
 * [RECHECK_AFTER_MS] has passed, after which one is let through to see whether the refusal still
 * stands. A refusal of the same name and password is only counted once by the server, so that check
 * costs nothing against the limit.
 *
 * Sits after the interceptor that signs requests in, so it sees the sign-in each request finally
 * carries — the library's, or the one a caller set itself, like the sync account's.
 */
@Singleton
class SignInGuard internal constructor(
    /** The clock, which a test turns by hand. */
    private val now: () -> Long,
) : Interceptor {

    @Inject
    constructor() : this(System::currentTimeMillis)

    private val lock = Any()

    /** When each refused sign-in was last refused, by [fingerprint]. */
    private val refusedAt = HashMap<String, Long>()

    private val _refused = MutableStateFlow<Set<String>>(emptySet())

    /** The fingerprints of the sign-ins a server has refused — see [refuses]. */
    val refused: StateFlow<Set<String>> = _refused.asStateFlow()

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val auth = request.header("Authorization") ?: return chain.proceed(request)
        val print = fingerprint(auth)
        val holdBack = synchronized(lock) {
            refusedAt[print]?.let { now() - it < RECHECK_AFTER_MS } ?: false
        }
        if (holdBack) {
            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(401)
                .message("Sign-in refused earlier; not sent")
                .header(NOT_SENT_HEADER, "1")
                .body("".toResponseBody())
                .build()
        }
        val response = chain.proceed(request)
        when {
            response.code == 401 -> refuse(print)
            // Turned away before the password was looked at: the refusal, if there is one, stands —
            // and the next look is a whole wait away again, not one request after another.
            response.code == 429 -> synchronized(lock) { if (print in refusedAt) refusedAt[print] = now() }
            // Past the sign-in: the server took it. Not a 429 — Nextcloud refuses a throttled
            // address before it looks at the password at all — and not a server error, which says
            // nothing either way.
            response.code < 500 && response.code != 429 -> accept(print)
        }
        return response
    }

    /** Whether the server has refused [credentials] and Homer is holding them back. */
    fun refuses(credentials: NextcloudCredentials?): Boolean =
        credentials != null && fingerprint(credentials) in _refused.value

    /** Asks again with every refused sign-in: somebody pressed Retry. */
    fun forgetRefusals() {
        synchronized(lock) {
            refusedAt.clear()
            _refused.value = emptySet()
        }
    }

    private fun refuse(print: String) {
        val first = synchronized(lock) {
            val first = print !in refusedAt
            refusedAt[print] = now()
            if (first) _refused.value = _refused.value + print
            first
        }
        if (first) Log.w(TAG, "the server refused a sign-in; holding back requests that carry it")
    }

    private fun accept(print: String) {
        val was = synchronized(lock) {
            val was = refusedAt.remove(print) != null
            if (was) _refused.value = _refused.value - print
            was
        }
        if (was) Log.i(TAG, "a sign-in the server had refused is accepted again")
    }

    companion object {
        private const val TAG = "HomerNet"

        /** How long a refused sign-in is held back before one request with it is let through again. */
        const val RECHECK_AFTER_MS = 10 * 60_000L

        /** Marks an answer given here rather than by the server, so it is not taken for the server's. */
        const val NOT_SENT_HEADER = "X-Homer-Not-Sent"

        /** The fingerprint of the sign-in [credentials] send — the same as the request's own. */
        fun fingerprint(credentials: NextcloudCredentials): String =
            fingerprint(Credentials.basic(credentials.loginName, credentials.appPassword, Charsets.UTF_8))

        /** A digest, not the header: the password is not kept anywhere it does not have to be. */
        private fun fingerprint(authorization: String): String =
            MessageDigest.getInstance("SHA-256").digest(authorization.toByteArray())
                .joinToString("") { "%02x".format(it) }
    }
}
