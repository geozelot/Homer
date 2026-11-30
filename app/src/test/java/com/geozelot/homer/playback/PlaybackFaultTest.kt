package com.geozelot.homer.playback

import androidx.media3.common.PlaybackException
import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackFaultTest {

    private fun error(code: Int, causeMessage: String? = null) =
        PlaybackException("Source error", causeMessage?.let { RuntimeException(it) }, code)

    @Test
    fun `a server error says which, read from the cause the session kept`() {
        assertEquals(
            PlaybackFault.Server(500),
            PlaybackFault.of(error(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, "Response code: 500")),
        )
    }

    @Test
    fun `a refused sign-in and a missing file are their own faults`() {
        assertEquals(PlaybackFault.SignIn, PlaybackFault.of(error(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, "Response code: 401")))
        assertEquals(PlaybackFault.SignIn, PlaybackFault.of(error(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, "Response code: 403")))
        assertEquals(PlaybackFault.Missing, PlaybackFault.of(error(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, "Response code: 404")))
    }

    @Test
    fun `a network turned away is its own fault, not a server error`() {
        assertEquals(PlaybackFault.Throttled, PlaybackFault.of(error(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, "Response code: 429")))
    }

    @Test
    fun `a bad status whose code cannot be read is still a server error`() {
        assertEquals(PlaybackFault.Server(0), PlaybackFault.of(error(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)))
    }

    @Test
    fun `only a failed or timed-out connection is called unreachable`() {
        assertEquals(PlaybackFault.Network, PlaybackFault.of(error(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)))
        assertEquals(PlaybackFault.Network, PlaybackFault.of(error(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT)))
        assertEquals(PlaybackFault.Other, PlaybackFault.of(error(PlaybackException.ERROR_CODE_DECODING_FAILED)))
    }
}
