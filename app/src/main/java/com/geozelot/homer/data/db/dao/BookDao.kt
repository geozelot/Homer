package com.geozelot.homer.data.db.dao

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import com.geozelot.homer.data.db.entity.BookEntity
import com.geozelot.homer.data.db.entity.ChapterTier
import kotlinx.coroutines.flow.Flow

@Dao
interface BookDao {

    @Query("SELECT * FROM books ORDER BY author IS NULL, author, series, seriesIndex, title")
    fun observeAll(): Flow<List<BookEntity>>

    @Query("SELECT COUNT(*) FROM books")
    fun observeCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM books")
    suspend fun count(): Int

    @Query("SELECT * FROM books WHERE id = :id")
    suspend fun findById(id: String): BookEntity?

    @Query("SELECT * FROM books")
    suspend fun getAll(): List<BookEntity>

    @Query("SELECT id FROM books")
    suspend fun allIds(): List<String>

    @Query("SELECT * FROM books WHERE id = :id")
    fun observeById(id: String): Flow<BookEntity?>

    /**
     * Books with no *locally cached* cover yet and not yet tried — enrichment targets.
     *
     * Note this deliberately includes books that have a `coverFilePath` (a cover image sitting in
     * the book's folder on the server). Those used to be excluded, which meant their art was
     * streamed from WebDAV every single time it was displayed and was unavailable offline.
     * Caching them locally is one small GET each and takes them off the hot path for good.
     */
    @Query("SELECT * FROM books WHERE localCoverPath IS NULL AND coverAttempted = 0")
    suspend fun booksNeedingCover(): List<BookEntity>

    /** All books still without cached art (ignores the attempted flag) — shared-cache targets. */
    @Query("SELECT * FROM books WHERE localCoverPath IS NULL")
    suspend fun booksWithoutArt(): List<BookEntity>

    /**
     * How many books have no cached art, so the artwork row can say how complete it is.
     *
     * Counts what is MISSING rather than what is fetchable: a book already tried and found to have
     * no art is still a gap the user can see on the shelf, and a row that ignored those would read
     * "nothing to do" in front of a wall of blank covers.
     */
    @Query("SELECT COUNT(*) FROM books WHERE localCoverPath IS NULL")
    fun observeCountWithoutArt(): Flow<Int>

    @Query("UPDATE books SET localCoverPath = :path WHERE id = :bookId")
    suspend fun updateLocalCover(bookId: String, path: String)

    /** Sets (or clears, with null) a user-chosen custom cover path. */
    @Query("UPDATE books SET customCoverPath = :path WHERE id = :bookId")
    suspend fun updateCustomCover(bookId: String, path: String?)

    /** Marks a book's cover as tried (whether or not art was found) so it isn't re-probed. */
    @Query("UPDATE books SET coverAttempted = 1 WHERE id = :bookId")
    suspend fun markCoverAttempted(bookId: String)

    /** Clears cached extracted art + the attempted flag so covers are re-fetched. */
    @Query("UPDATE books SET localCoverPath = NULL, coverAttempted = 0")
    suspend fun resetCoverArt()

    /** Marks a book's tag/chapter probe as tried and fruitless, so it isn't repeated on every open. */
    @Query("UPDATE books SET metadataAttempted = 1 WHERE id = :bookId")
    suspend fun markMetadataAttempted(bookId: String)

    /** Re-arms the tag/chapter probe (a full refresh — the user's way to retry a failed probe). */
    @Query("UPDATE books SET metadataAttempted = 0")
    suspend fun resetMetadataAttempted()

    /**
     * The single-file books recorded as having no chapters — the ones a lengths pass can be asked to
     * read again (see DurationEnricher.measureAll's `recheckChapters`).
     *
     * "None" is settled for good otherwise, so a reader that got a format wrong left its books
     * chapterless for good too. That happened: until 2.2.6 the `chpl` reader looked for its count in
     * the wrong place and found no chapters in any M4B FFmpeg wrote.
     *
     * Asked again inside the pass rather than by resetting the tier here: an import of the shared
     * index during the pass writes its "none" back over a reset, and the book was then skipped.
     */
    @Query(
        """
        SELECT b.id FROM books b
        WHERE b.chapterTier = ${ChapterTier.NONE}
        AND (SELECT COUNT(*) FROM audio_files af WHERE af.bookId = b.id) = 1
        ORDER BY b.id
        """,
    )
    suspend fun idsChapterlessSingleFile(): List<String>

    /** [idsChapterlessSingleFile], watched — what tells the upkeep row it has something to re-check. */
    @Query(
        """
        SELECT b.id FROM books b
        WHERE b.chapterTier = ${ChapterTier.NONE}
        AND (SELECT COUNT(*) FROM audio_files af WHERE af.bookId = b.id) = 1
        """,
    )
    fun observeIdsChapterlessSingleFile(): Flow<List<String>>

    /**
     * [idsChapterlessSingleFile], only the MP4-family files (`.m4b`, `.m4a`, `.mp4`, `.aac`) — the
     * books the broken `chpl` reader settled wrongly, which updating to 2.2.6 re-reads once by itself.
     */
    @Query(
        """
        SELECT b.id FROM books b
        WHERE b.chapterTier = ${ChapterTier.NONE}
        AND (SELECT COUNT(*) FROM audio_files af WHERE af.bookId = b.id) = 1
        AND EXISTS (
            SELECT 1 FROM audio_files af WHERE af.bookId = b.id AND (
                lower(af.relativePath) LIKE '%.m4b' OR lower(af.relativePath) LIKE '%.m4a'
                OR lower(af.relativePath) LIKE '%.mp4' OR lower(af.relativePath) LIKE '%.aac'
            )
        )
        ORDER BY b.id
        """,
    )
    suspend fun idsChapterlessMp4(): List<String>

    /** Re-arms cover enrichment for books that still have no art (e.g. after enabling online
     *  lookup), without disturbing books that already have a cover. */
    @Query("UPDATE books SET coverAttempted = 0 WHERE localCoverPath IS NULL AND coverFilePath IS NULL")
    suspend fun retryCoversWithoutArt()

    /**
     * Re-arms cover enrichment for EVERY book with no cached art, keeping the art that exists.
     *
     * The cover half of [resetMetadataAttempted]'s bargain, and the reason "Try missing covers" used
     * to do nothing at all: [booksNeedingCover] is `localCoverPath IS NULL AND coverAttempted = 0`,
     * so once a book has been probed once it is never a target again, and a pass asked for a second
     * time finished silently without so much as a notification.
     *
     * Wider than [retryCoversWithoutArt] by one clause. That one skips books with a `coverFilePath`,
     * which is right for its own caller (online lookup can only help books with no art anywhere) and
     * wrong here: a folder cover that failed to cache — a timeout, a truncated read — is exactly the
     * case somebody is asking to retry.
     *
     * Cached art is deliberately NOT cleared, unlike [resetCoverArt]. A cover already fetched is not
     * what a person means by "missing".
     */
    @Query("UPDATE books SET coverAttempted = 0 WHERE localCoverPath IS NULL")
    suspend fun rearmMissingCovers()

    @Query("UPDATE books SET totalDurationMs = :totalDurationMs WHERE id = :bookId")
    suspend fun updateTotalDuration(bookId: String, totalDurationMs: Long)

    @Query("UPDATE books SET genre = :genre WHERE id = :bookId")
    suspend fun updateGenre(bookId: String, genre: String)

    @Query("UPDATE books SET language = :language WHERE id = :bookId")
    suspend fun updateLanguage(bookId: String, language: String)

    @Query("UPDATE books SET chapterTier = :tier WHERE id = :bookId")
    suspend fun updateChapterTier(bookId: String, tier: Int)

    /**
     * Ids of books at or beneath [path] (used to preserve skipped subtrees on rescan).
     *
     * `LIKE` and `COLLATE NOCASE` are both deliberate: the path comes from the server's listing and
     * the ids come from this table, and two spellings differing only in case must still match —
     * dropping out of the keep-set means being pruned. [descendants] is a LIKE pattern with its own
     * wildcards already neutralised (see `likeDescendantsOf`), because `_` is a single-character
     * wildcard and folder names are full of underscores: `The_Hobbit` would otherwise also claim
     * the books under `TheXHobbit`.
     */
    @Query("SELECT id FROM books WHERE id = :path COLLATE NOCASE OR id LIKE :descendants ESCAPE '\\'")
    suspend fun idsUnder(path: String, descendants: String): List<String>

    /**
     * The work list for a lengths pass: every book that still has something to read off its files.
     *
     * TWO kinds of pending, and the second used to be missing. A book with no total has files left
     * to measure — that much was always here. A book with no detected genre and no settled attempt
     * has a TAG left to read, and the pass reads tags as well as durations.
     *
     * Leaving the second out meant a book whose files were all measured could never have its tags
     * looked at again, whatever cleared its flags: re-tagged on the server, the crawl re-armed the
     * probe and the pass that performs it was never given the book. Nothing was broken in either
     * half; they simply did not meet.
     *
     * It costs no extra work on a settled library. A genre found puts a book out of this set, and
     * so does a probe that came back empty — that is what `metadataAttempted` records — so the set
     * empties exactly as it did before.
     *
     * The first kind is asked of the FILES, not of the book's missing total. A book whose files were
     * all tried and none could be read keeps a null total for good, so it was handed to every pass,
     * which then had nothing to do with it — and the progress line counted it anyway, one book more
     * than there were files to measure. Re-arming those files is the deep pass's job, and a re-armed
     * file is probe-able again, so the book comes back here exactly when there is work for it.
     *
     * And a third kind, the same question for chapters: a single-file book whose chapter marks have
     * not been read. That was left to the book being opened, so a book with a genre and its lengths
     * in hand was never handed to a pass for its chapters. It settles the same way: chapters found or
     * none, or a tag read that recorded its attempt, and the book leaves the set. (Books already
     * recorded as having none are asked again only on request — see [idsChapterlessSingleFile].)
     */
    @Query(
        """
        SELECT b.id FROM books b
        WHERE EXISTS (
            SELECT 1 FROM audio_files af
            WHERE af.bookId = b.id AND af.durationMs IS NULL AND af.durationAttempted = 0
        )
        OR (b.genre IS NULL AND b.metadataAttempted = 0)
        OR (
            b.chapterTier = ${ChapterTier.UNDETERMINED} AND b.metadataAttempted = 0
            AND (SELECT COUNT(*) FROM audio_files af WHERE af.bookId = b.id) = 1
        )
        ORDER BY b.id
        """,
    )
    suspend fun idsWithPendingProbe(): List<String>

    /**
     * The books with no length yet, so the settings row can say whether a pass is worth tapping.
     *
     * Ids rather than a count, because the count has to leave out the books in ignored folders —
     * the pass does, and a row counting them promised work no pass would ever do — and those are
     * matched by path prefix in Kotlin (`IgnoredFolders.covers`), not in SQL.
     */
    @Query("SELECT id FROM books WHERE totalDurationMs IS NULL")
    fun observeIdsWithoutDuration(): Flow<List<String>>

    @Upsert
    suspend fun upsert(books: List<BookEntity>)

    /**
     * Removes the given books (folders no longer present). Callers must chunk: every id is one SQL
     * host parameter and SQLite caps those at 999 — which is why the prune can't be expressed as a
     * single `NOT IN (:keepIds)` over a whole library (see `LibraryScanner.idsToPrune`).
     */
    @Query("DELETE FROM books WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<String>)
}
