package com.geozelot.homer.data.net

import java.io.IOException
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerAnswersTest {

    private val answers = ServerAnswers()

    /** What the fake server answers next: an HTTP status, or a thrown failure. */
    private var next: (Interceptor.Chain) -> Response = { respond(it, 200) }

    // The recorder sits where it does in the app, outermost; the fake server stands in for the network.
    private val client = OkHttpClient.Builder()
        .addInterceptor(answers)
        .addInterceptor(Interceptor { chain -> next(chain) })
        .build()

    private fun respond(chain: Interceptor.Chain, code: Int): Response = Response.Builder()
        .request(chain.request())
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("status $code")
        .body("".toResponseBody())
        .build()

    private fun get(url: String, answer: (Interceptor.Chain) -> Response) {
        next = answer
        runCatching { client.newCall(Request.Builder().url(url).build()).execute().close() }
    }

    private fun status(url: String, code: Int) = get(url) { respond(it, code) }

    private fun noAnswer(url: String) = get(url) { throw IOException("connection refused") }

    @Test
    fun `a delivered file is an answer that can be believed`() {
        status("https://cloud.test/a.mp3", 206)
        assertTrue(answers.answeredOk("https://cloud.test/a.mp3"))
        assertNull(answers.trouble.value)
    }

    @Test
    fun `a server error is not an answer about the file`() {
        status("https://cloud.test/a.mp3", 500)
        assertFalse(answers.answeredOk("https://cloud.test/a.mp3"))
    }

    @Test
    fun `an address never asked is not an answer either`() {
        assertFalse(answers.answeredOk("https://cloud.test/never.mp3"))
    }

    @Test
    fun `three server errors in a row are trouble, and one success ends it`() {
        status("https://cloud.test/1", 500)
        status("https://cloud.test/2", 500)
        assertNull("two can still be a hiccup", answers.trouble.value)
        status("https://cloud.test/3", 503)
        assertEquals(ServerAnswers.Trouble.ServerError(503), answers.trouble.value)

        status("https://cloud.test/4", 200)
        assertNull(answers.trouble.value)
    }

    @Test
    fun `no answer at all is trouble of its own kind`() {
        repeat(3) { noAnswer("https://cloud.test/$it") }
        assertEquals(ServerAnswers.Trouble.Unreachable, answers.trouble.value)
        assertFalse(answers.answeredOk("https://cloud.test/0"))
    }

    @Test
    fun `a missing file or a conflicting write is the request, not the server`() {
        status("https://cloud.test/gone", 404)
        status("https://cloud.test/index.json", 412)
        status("https://cloud.test/gone", 404)
        assertNull(answers.trouble.value)
        assertFalse(answers.answeredOk("https://cloud.test/gone"))
    }

    @Test
    fun `a call Homer cancelled says nothing about the server`() {
        repeat(3) {
            get("https://cloud.test/seek$it") { chain ->
                chain.call().cancel()
                throw IOException("Canceled")
            }
        }
        assertNull(answers.trouble.value)
        assertFalse(answers.answeredOk("https://cloud.test/seek0"))
    }

    @Test
    fun `an address is matched however its caller spelled it`() {
        status("https://cloud.test/Die%20Nebel%20von%20Avalon/01.mp3", 200)
        assertTrue(answers.answeredOk("https://cloud.test/Die%20Nebel%20von%20Avalon/01.mp3"))
    }
}
