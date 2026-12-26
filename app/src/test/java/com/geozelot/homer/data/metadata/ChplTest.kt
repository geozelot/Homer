package com.geozelot.homer.data.metadata

import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Nero `chpl` chapter list in M4B files, read the way FFmpeg reads it.
 *
 * The layouts are built byte for byte from FFmpeg's own writer (`mov_write_chpl_tag` in
 * libavformat/movenc.c) and reader (`mov_read_chpl` in libavformat/mov.c).
 */
class ChplTest {

    private class Chapter(val startMs: Long, val title: String?)

    /** A `chpl` box's content as FFmpeg writes it: version 1, four zero bytes, then the count. */
    private fun ffmpeg(vararg chapters: Chapter) = box(version = 1, chapters = chapters.toList())

    private fun box(version: Int, chapters: List<Chapter>, count: Int = chapters.size): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(version)
        out.write(byteArrayOf(0, 0, 0))                     // flags
        if (version != 0) out.write(byteArrayOf(0, 0, 0, 0)) // FFmpeg's "unknown"
        out.write(count)
        for (c in chapters) {
            val start100ns = c.startMs * 10_000L
            for (shift in 56 downTo 0 step 8) out.write(((start100ns shr shift) and 0xFF).toInt())
            val title = c.title?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
            out.write(title.size)
            out.write(title)
        }
        return out.toByteArray()
    }

    @Test
    fun `the chapters FFmpeg writes are found`() {
        // The reviewer's file: three chapters, made with FFmpeg. Read at byte 5, its count was one of
        // the four zero bytes, and Homer showed "Chapter 1 of 1".
        val marks = parseChplPayload(
            ffmpeg(Chapter(0, "Opening"), Chapter(61_500, "The Road"), Chapter(3_725_250, "Home")),
        )
        assertEquals(listOf(0L, 61_500L, 3_725_250L), marks.map { it.startMs })
        assertEquals(listOf("Opening", "The Road", "Home"), marks.map { it.title })
    }

    @Test
    fun `a version 0 box has no extra bytes before its count`() {
        val marks = parseChplPayload(box(version = 0, chapters = listOf(Chapter(0, "One"), Chapter(90_000, "Two"))))
        assertEquals(listOf("One", "Two"), marks.map { it.title })
    }

    @Test
    fun `titles are UTF-8, and a blank one is no title`() {
        val marks = parseChplPayload(ffmpeg(Chapter(0, "Kapitel Eins – Überfahrt"), Chapter(5_000, "  ")))
        assertEquals("Kapitel Eins – Überfahrt", marks[0].title)
        assertNull(marks[1].title)
    }

    @Test
    fun `out of order and repeated starts come back in order, once each`() {
        val marks = parseChplPayload(ffmpeg(Chapter(20_000, "B"), Chapter(0, "A"), Chapter(20_000, "B again")))
        assertEquals(listOf(0L, 20_000L), marks.map { it.startMs })
    }

    @Test
    fun `mp4v2's 32-bit count is read whole`() {
        // mp4v2 writes version 1 with a reserved byte and then a 32-bit count, which can pass 255.
        // Read as FFmpeg reads it — one byte, at offset 8 — 300 chapters came out as 44.
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(1, 0, 0, 0))      // version 1, flags
        out.write(0)                            // reserved
        out.write(byteArrayOf(0, 0, 0x01, 0x2C)) // 300
        repeat(300) { n ->
            val start100ns = n * 60_000L * 10_000L
            for (shift in 56 downTo 0 step 8) out.write(((start100ns shr shift) and 0xFF).toInt())
            out.write(0)                        // no title
        }
        assertEquals(300, parseChplPayload(out.toByteArray()).size)
    }

    @Test
    fun `a box cut short keeps the chapters before the cut`() {
        val whole = ffmpeg(Chapter(0, "One"), Chapter(60_000, "Two"))
        val marks = parseChplPayload(whole.copyOf(whole.size - 2))
        assertEquals(listOf("One"), marks.map { it.title })
    }

    @Test
    fun `a count larger than the chapters present stops at the last one`() {
        val marks = parseChplPayload(box(version = 1, chapters = listOf(Chapter(0, "Only")), count = 9))
        assertEquals(listOf("Only"), marks.map { it.title })
    }

    @Test
    fun `an empty or truncated header is no chapters, not a crash`() {
        assertTrue(parseChplPayload(ByteArray(0)).isEmpty())
        assertTrue(parseChplPayload(byteArrayOf(1, 0, 0, 0, 0, 0)).isEmpty())
        assertTrue(parseChplPayload(ffmpeg()).isEmpty())
    }
}
