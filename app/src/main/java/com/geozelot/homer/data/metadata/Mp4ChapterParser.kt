package com.geozelot.homer.data.metadata

import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Best-effort extractor for embedded chapters in MP4/M4B/M4A files — the case ExoPlayer's track
 * metadata doesn't surface (only ID3 CHAP comes free from the duration probe). Reads Nero-style
 * `moov/udta/chpl` chapter markers via small ranged reads over the same authenticated data source
 * that streams audio, so it works for both streamed and downloaded books without pulling the whole
 * file.
 *
 * Scope + safety: it targets the common `chpl` box (written by ffmpeg, mp4v2, and many audiobook
 * tools). QuickTime chapter *text tracks* are not parsed. Anything it can't confidently read yields
 * an empty list, so it can only ever *add* chapters — never break playback or duration probing.
 */
@OptIn(UnstableApi::class)
@Singleton
class Mp4ChapterParser @Inject constructor(
    dataSourceFactory: DataSource.Factory,
) {
    private val boxes = Mp4Boxes(RangedReader(dataSourceFactory))

    /** Chapter marks in start order, or empty if none / unreadable. */
    suspend fun parse(mediaUri: String): List<DurationExtractor.ChapterMark> = withContext(Dispatchers.IO) {
        runCatching { parseInternal(mediaUri.toUri()) }
            .getOrElse {
                Log.d(TAG, "mp4 chapter parse failed for $mediaUri", it)
                emptyList()
            }
    }

    private fun parseInternal(uri: Uri): List<DurationExtractor.ChapterMark> {
        val moov = boxes.findBox(uri, 0L, Long.MAX_VALUE, "moov") ?: return emptyList()
        val udta = boxes.findBox(uri, moov.contentStart, moov.end, "udta") ?: return emptyList()
        val chpl = boxes.findBox(uri, udta.contentStart, udta.end, "chpl") ?: return emptyList()
        if (chpl.contentSize <= 0 || chpl.contentSize > MAX_CHPL_BYTES) return emptyList()
        val payload = boxes.readAt(uri, chpl.contentStart, chpl.contentSize) ?: return emptyList()
        return parseChplPayload(payload)
    }

    private companion object {
        const val TAG = "HomerMeta"
        const val MAX_CHPL_BYTES = 1L shl 20 // 1 MB is plenty for a chapter list
    }
}

/**
 * The chapter marks in a `chpl` box's content, in start order.
 *
 * Laid out the way FFmpeg reads it (`mov_read_chpl`), which is the reader every file in the wild has
 * to satisfy: a version byte and three bytes of flags; four more bytes, unexplained, when the version
 * is 1; then a one-byte count, and per chapter a 64-bit start in 100 ns units, a one-byte title length
 * and the title in UTF-8. FFmpeg writes version 1 (`mov_write_chpl_tag`), as do most tools that use it.
 *
 * For version 1 the count is read as the 32-bit number in bytes 5 to 8. That is FFmpeg's one byte
 * at 8 — it writes bytes 5 to 7 as zeros — and it is also mp4v2's layout (a reserved byte, then a
 * 32-bit count), which can say more than 255: read as one byte, 300 chapters came out as 44.
 *
 * The count used to be read at byte 5 whatever the version — where neither layout keeps it. A
 * version 1 box has its count at byte 8, and bytes 5 to 7 are zeros, so every chapter list FFmpeg
 * wrote came back empty and the book was recorded as having no chapters.
 *
 * A box cut short keeps the chapters read before the cut.
 */
internal fun parseChplPayload(p: ByteArray): List<DurationExtractor.ChapterMark> {
    if (p.size < 5) return emptyList()
    val version = p[0].toInt() and 0xFF
    val count: Long
    var i: Int
    if (version == 0) {
        count = (p[4].toInt() and 0xFF).toLong()
        i = 5
    } else {
        if (p.size < 9) return emptyList()
        count = u32(p, 5)
        i = 9
    }
    // Not sized by the count: a damaged one can claim four billion. The loop ends where the data does.
    val marks = ArrayList<DurationExtractor.ChapterMark>()
    var left = count
    while (left-- > 0) {
        if (i + 9 > p.size) break
        val start100ns = u64(p, i); i += 8
        val titleLen = p[i].toInt() and 0xFF; i += 1
        if (i + titleLen > p.size) break
        val title = String(p, i, titleLen, Charsets.UTF_8).trim().ifBlank { null }
        i += titleLen
        marks += DurationExtractor.ChapterMark(startMs = start100ns / 10_000L, title = title)
    }
    return marks.distinctBy { it.startMs }.sortedBy { it.startMs }
}

private fun u32(b: ByteArray, o: Int): Long {
    var v = 0L
    for (k in 0 until 4) v = (v shl 8) or (b[o + k].toLong() and 0xFF)
    return v
}

private fun u64(b: ByteArray, o: Int): Long {
    var v = 0L
    for (k in 0 until 8) v = (v shl 8) or (b[o + k].toLong() and 0xFF)
    return v
}
