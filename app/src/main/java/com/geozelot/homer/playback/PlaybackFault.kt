package com.geozelot.homer.playback

import androidx.media3.common.PlaybackException

/**
 * Why playback stopped on an error, so the player can say so.
 *
 * It used to say "Can't reach the server" for every error. Most of the time the server had been
 * reached perfectly well and had answered — with HTTP 500, or with a sign-in refusal, or with "that
 * file is not here" — and someone on a good connection was told to check it.
 */
sealed interface PlaybackFault {
    /** No answer at all: the connection failed or timed out. */
    data object Network : PlaybackFault

    /** The server answered with an error. [code] is the HTTP status, 0 when it could not be read. */
    data class Server(val code: Int) : PlaybackFault

    /** The server refused Homer's sign-in (HTTP 401 or 403). */
    data object SignIn : PlaybackFault

    /**
     * The server is turning this network away (HTTP 429): Nextcloud's brute-force protection, after
     * too many failed sign-ins from the address. Retrying sooner only adds to it.
     */
    data object Throttled : PlaybackFault

    /** The file is not on the server, or not where the library says it is (HTTP 404 or 410). */
    data object Missing : PlaybackFault

    /** Anything else: a file the decoder cannot read, a local file gone, an unexpected failure. */
    data object Other : PlaybackFault

    companion object {
        /**
         * Classifies [error] as the media controller delivers it.
         *
         * The controller receives the exception through the media session, which keeps its error code
         * and its cause's message but not the cause's type — so the HTTP status is read back out of
         * that message ("Response code: 500"), which is what Media3's response-code exception says.
         */
        fun of(error: PlaybackException): PlaybackFault = when (error.errorCode) {
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            -> Network

            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> when (val code = httpStatus(error)) {
                401, 403 -> SignIn
                404, 410 -> Missing
                429 -> Throttled
                null -> Server(0)
                else -> Server(code)
            }

            else -> Other
        }

        private val RESPONSE_CODE = Regex("""Response code: (\d{3})""")

        private fun httpStatus(error: Throwable): Int? = generateSequence(error) { it.cause }
            .take(MAX_CAUSES)
            .firstNotNullOfOrNull { t -> t.message?.let { RESPONSE_CODE.find(it) }?.groupValues?.get(1)?.toInt() }

        private const val MAX_CAUSES = 8
    }
}
