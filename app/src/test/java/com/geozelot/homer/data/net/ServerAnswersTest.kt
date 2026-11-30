package com.geozelot.homer.data.net

import java.io.IOException
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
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

    private fun respond(chain: Interceptor.Chain, code: Int, body: ResponseBody = "".toResponseBody()): Response =
        Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("status $code")
            .body(body)
            .build()

    /** Asks for [url] and reads the whole answer, the way a reader would. */
    private fun get(url: String, answer: (Interceptor.Chain) -> Response) {
        next = answer
        runCatching { client.newCall(Request.Builder().url(url).build()).execute().use { it.body.bytes() } }
    }

    private fun status(url: String, code: Int) = get(url) { respond(it, code) }

    private fun noAnswer(url: String) = get(url) { throw IOException("connection refused") }

    private fun trouble() = answers.troubleFor("https://cloud.test/")

    @Test
    fun `a delivered file is an answer that can be believed`() {
        status("https://cloud.test/a.mp3", 206)
        assertTrue(answers.answeredOk("https://cloud.test/a.mp3"))
        assertNull(trouble())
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
        assertNull("two can still be a hiccup", trouble())
        status("https://cloud.test/3", 503)
        assertEquals(ServerAnswers.Trouble.ServerError(503), trouble())

        status("https://cloud.test/4", 200)
        assertNull(trouble())
    }

    @Test
    fun `no answer at all is trouble of its own kind`() {
        repeat(3) { noAnswer("https://cloud.test/$it") }
        assertEquals(ServerAnswers.Trouble.Unreachable, trouble())
        assertFalse(answers.answeredOk("https://cloud.test/0"))
    }

    @Test
    fun `a missing file or a conflicting write is the request, not the server`() {
        status("https://cloud.test/gone", 404)
        status("https://cloud.test/index.json", 412)
        status("https://cloud.test/gone", 404)
        assertNull(trouble())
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
        assertNull(trouble())
        assertFalse(answers.answeredOk("https://cloud.test/seek0"))
    }

    @Test
    fun `an address is matched however its caller spelled it`() {
        status("https://cloud.test/Die%20Nebel%20von%20Avalon/01.mp3", 200)
        assertTrue(answers.answeredOk("https://cloud.test/Die%20Nebel%20von%20Avalon/01.mp3"))
    }

    // ── one broken file, two servers ─────────────────────────────────────────────────────────

    @Test
    fun `one file failing over and over is that file's problem, not the server's`() {
        // A player retries a file the server cannot serve several times over; taken for the server
        // failing, it stopped every length pass at the book that file belongs to.
        repeat(5) { status("https://cloud.test/broken.mp3", 500) }
        assertNull(trouble())
    }

    @Test
    fun `a failing server is trouble for that server only`() {
        // The books on a friend's share, the progress on the user's own Nextcloud.
        repeat(3) { status("https://sync.test/$it", 502) }
        assertEquals(ServerAnswers.Trouble.ServerError(502), answers.troubleFor("https://sync.test/"))
        assertNull(trouble())
        assertTrue(answers.worthAsking("https://cloud.test/book.mp3"))
    }

    @Test
    fun `a full account or an unsupported method is an answer, not a failure`() {
        status("https://cloud.test/cover1.jpg", 507)
        status("https://cloud.test/cover2.jpg", 507)
        status("https://cloud.test/x", 501)
        assertNull(trouble())
    }

    @Test
    fun `a failing server is held back from, until it has had a rest`() {
        repeat(3) { status("https://cloud.test/$it", 500) }
        assertFalse(answers.worthAsking("https://cloud.test/next.mp3"))
    }

    // ── a network turned away ────────────────────────────────────────────────────────────────

    @Test
    fun `one 429 is the server turning this network away`() {
        // Nextcloud's brute-force protection: not a hiccup to retry three times first.
        status("https://cloud.test/book.mp3", 429)
        assertEquals(ServerAnswers.Trouble.Throttled, trouble())
        assertFalse(answers.worthAsking("https://cloud.test/next.mp3"))
        assertFalse(answers.answeredOk("https://cloud.test/book.mp3"))
        assertFalse(answers.answeredGone("https://cloud.test/book.mp3"))

        status("https://cloud.test/book.mp3", 206)
        assertNull(trouble())
    }

    @Test
    fun `a refusal the sign-in guard answered itself is not the server's answer`() {
        repeat(3) { status("https://cloud.test/$it", 500) }
        get("https://cloud.test/held.mp3") {
            respond(it, 401).newBuilder().header(SignInGuard.NOT_SENT_HEADER, "1").build()
        }
        assertEquals("still failing: nothing reached it", ServerAnswers.Trouble.ServerError(500), trouble())
        assertFalse(answers.answeredOk("https://cloud.test/held.mp3"))
    }

    // ── what the answers say about a file ────────────────────────────────────────────────────

    @Test
    fun `gone and forbidden are answers about the file`() {
        status("https://cloud.test/gone.mp3", 404)
        status("https://cloud.test/removed.mp3", 410)
        status("https://cloud.test/blocked.mp3", 403)
        status("https://cloud.test/broken.mp3", 500)
        assertTrue(answers.answeredGone("https://cloud.test/gone.mp3"))
        assertTrue(answers.answeredGone("https://cloud.test/removed.mp3"))
        assertTrue(answers.answeredGone("https://cloud.test/blocked.mp3"))
        assertFalse(answers.answeredGone("https://cloud.test/broken.mp3"))
        assertFalse(answers.answeredGone("https://cloud.test/never.mp3"))
    }

    @Test
    fun `a body that breaks off after a 200 is not a delivered file`() {
        get("https://cloud.test/stalled.mp3") { respond(it, 200, brokenBody()) }
        assertFalse(answers.answeredOk("https://cloud.test/stalled.mp3"))
    }

    /** A body whose first read fails, the way a stalled or reset connection does. */
    private fun brokenBody() = object : ResponseBody() {
        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = -1

        override fun source(): BufferedSource = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long = throw IOException("stream was reset")

            override fun timeout(): Timeout = Timeout.NONE

            override fun close() = Unit
        }.buffer()
    }
}
