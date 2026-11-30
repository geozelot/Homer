package com.geozelot.homer.data.net

import com.geozelot.homer.data.auth.NextcloudCredentials
import okhttp3.Credentials
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SignInGuardTest {

    private var clock = 0L
    private val guard = SignInGuard { clock }

    /** What the fake server answers, and how many requests actually reached it. */
    private var status = 401
    private var reached = 0

    private val client = OkHttpClient.Builder()
        .addInterceptor(guard)
        .addInterceptor(Interceptor { chain ->
            reached++
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(status)
                .message("status $status")
                .body("".toResponseBody())
                .build()
        })
        .build()

    private val revoked = NextcloudCredentials("https://cloud.test", "andre", "revoked-app-password")
    private val renewed = revoked.copy(appPassword = "new-app-password")

    private fun get(credentials: NextcloudCredentials): Response =
        client.newCall(
            Request.Builder()
                .url("https://cloud.test/remote.php/dav/files/andre/book.mp3")
                .header("Authorization", Credentials.basic(credentials.loginName, credentials.appPassword, Charsets.UTF_8))
                .build(),
        ).execute().also { it.close() }

    @Test
    fun `a refused sign-in is not sent again`() {
        // Every one of these used to reach the server, and each waited out its brute-force delay.
        repeat(5) { assertEquals(401, get(revoked).code) }
        assertEquals(1, reached)
        assertTrue(guard.refuses(revoked))
    }

    @Test
    fun `what it answers itself is marked as not sent`() {
        get(revoked)
        val second = get(revoked)
        assertNotNull(second.header(SignInGuard.NOT_SENT_HEADER))
    }

    @Test
    fun `signing in again goes through at once`() {
        get(revoked)
        status = 207
        assertEquals(207, get(renewed).code)
        assertEquals(2, reached)
        assertFalse(guard.refuses(renewed))
    }

    @Test
    fun `a retry asks again, and an accepted sign-in is no longer held back`() {
        get(revoked)
        guard.forgetRefusals()
        status = 207
        assertEquals(207, get(revoked).code)
        assertFalse(guard.refuses(revoked))
        get(revoked)
        assertEquals(3, reached)
    }

    @Test
    fun `after a while one request is let through to see whether the refusal stands`() {
        get(revoked)
        clock += SignInGuard.RECHECK_AFTER_MS
        get(revoked)
        assertEquals(2, reached)
        assertTrue(guard.refuses(revoked))
        get(revoked)
        assertEquals("held back again", 2, reached)
    }

    @Test
    fun `a throttled answer says nothing about the password`() {
        // Nextcloud turns a throttled address away before it looks at the password at all.
        get(revoked)
        clock += SignInGuard.RECHECK_AFTER_MS
        status = 429
        get(revoked)
        assertTrue(guard.refuses(revoked))
        get(revoked)
        assertEquals("held back for another wait", 2, reached)
        clock += SignInGuard.RECHECK_AFTER_MS
        status = 207
        get(revoked)
        assertFalse(guard.refuses(revoked))
    }

    @Test
    fun `requests without a sign-in pass untouched`() {
        status = 401
        repeat(3) {
            client.newCall(Request.Builder().url("https://cloud.test/status.php").build()).execute().close()
        }
        assertEquals(3, reached)
    }
}
