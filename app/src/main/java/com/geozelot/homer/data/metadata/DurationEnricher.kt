package com.geozelot.homer.data.metadata

import android.util.Log
import com.geozelot.homer.data.auth.CredentialStore
import com.geozelot.homer.data.auth.NextcloudCredentials
import com.geozelot.homer.data.db.dao.AudioFileDao
import com.geozelot.homer.data.db.dao.BookDao
import com.geozelot.homer.data.db.dao.BookmarkDao
import com.geozelot.homer.data.db.dao.ChapterDao
import com.geozelot.homer.data.db.entity.ChapterEntity
import com.geozelot.homer.data.db.entity.ChapterTier
import com.geozelot.homer.data.db.entity.bookTotalDurationMs
import com.geozelot.homer.data.download.DownloadStorage
import com.geozelot.homer.data.net.NetworkMonitor
import com.geozelot.homer.data.net.ServerAnswers
import com.geozelot.homer.data.net.SignInGuard
import com.geozelot.homer.data.settings.LibrarySettings
import com.geozelot.homer.data.webdav.WebDavClient
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

/**
 * Fills in per-file playback durations for a book the first time it is opened, then sums
 * them into the book's total. ExoPlayer already reports the *current* chapter's length,
 * but the whole-book total needs each file probed once (see [DurationExtractor]); results
 * cache in Room so this only pays the network cost once per book.
 *
 * Runs per-book (unlike the library-wide [CoverEnricher]) because probing every file of
 * all ~300 books up front would be far too much streaming — durations are only wanted for
 * books the user actually opens.
 */
@Singleton
class DurationEnricher @Inject constructor(
    private val bookDao: BookDao,
    private val audioFileDao: AudioFileDao,
    private val chapterDao: ChapterDao,
    private val bookmarkDao: BookmarkDao,
    private val credentialStore: CredentialStore,
    private val webDavClient: WebDavClient,
    private val durationExtractor: DurationExtractor,
    private val audioHeaderDuration: AudioHeaderDuration,
    private val audioHeaderTags: AudioHeaderTags,
    private val mp4ChapterParser: Mp4ChapterParser,
    private val librarySettings: LibrarySettings,
    private val networkMonitor: NetworkMonitor,
    private val serverAnswers: ServerAnswers,
    private val signInGuard: SignInGuard,
    private val downloadStorage: DownloadStorage,
) {
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO +
            CoroutineExceptionHandler { _, e -> Log.w(TAG, "unhandled duration-enrich error", e) },
    )
    private val inFlight = Collections.synchronizedSet(mutableSetOf<String>())

    /** Process-wide: once we learn this device can't do decoder-free probes, stop paying for it. */
    private val fastProbes = FastProbeGate()

    /** How far a whole-library measure pass has got, in both units the user cares about. */
    data class MeasureProgress(
        val files: Int,
        val fileTotal: Int,
        val books: Int,
        val bookTotal: Int,
    )

    /** How a whole-library pass ended, so the caller can say why it stopped short. */
    enum class MeasureOutcome {
        /** Every book was visited. */
        DONE,

        /** The connection dropped; a later pass resumes where this one stopped. */
        OFFLINE,

        /** The server kept failing ([ServerAnswers.troubles]); nothing more was asked of it. */
        SERVER_TROUBLE,

        /**
         * The server refused the library's sign-in ([SignInGuard]). Nothing changes that but signing
         * in again, so — unlike a failing server — the pass is not worth holding on to.
         */
        SIGN_IN_REFUSED,
    }

    /** Fire-and-forget; no-op if this book is already fully measured or being measured. */
    fun enrich(bookId: String) {
        scope.launch { measure(bookId) }
    }

    /**
     * Measures every book in [bookIds], one at a time, reporting `(done, total)` as it goes.
     *
     * Sequential on purpose. [enrich] returns immediately and does its work on an internal scope,
     * which is right for the one book being opened — but calling it in a loop over a whole library
     * would put hundreds of probe jobs on the network at once. Each book here is awaited before the
     * next begins.
     *
     * Stops early when the connection drops: [measure] declines to record anything as unmeasurable
     * while offline, so continuing would just burn a 30-second timeout per file for nothing.
     *
     * And when the server keeps failing, for the same reason. The phone being online said nothing
     * about the server: one answering HTTP 500 to everything had this pass read all 147 books of a
     * library in turn, seven seconds and a failed player each, and record every one of them as
     * having no genre.
     */
    suspend fun measureAll(
        bookIds: List<String>,
        /**
         * Books whose "no chapters" is to be asked again: read for chapters as if never read, even
         * though a settled tier is otherwise final. See [BookDao.idsChapterlessSingleFile].
         */
        recheckChapters: Set<String> = emptySet(),
        onProgress: suspend (MeasureProgress) -> Unit,
    ): MeasureOutcome {
        // Files as well as books. A "book" here can be a 1020-file complete edition, so book-level
        // progress alone sat on "1 of 226" for the whole of it — which reads as a hang, and was
        // reported as one. Books alone say how much is left; files say that something is moving.
        //
        // The files of THESE books. Counted across the whole table, the total took in every file
        // the caller left out — the books in ignored folders — so the count never reached it, and
        // the "reading tags" line that follows the last file never showed.
        val wanted = bookIds.toHashSet()
        val fileTotal = audioFileDao.bookIdsOfUnmeasuredFiles().count { it in wanted }
        val library = credentialStore.awaitCredentials()
        val server = library?.serverUrl
        // Atomic: measure() runs a book's files concurrently, so this is incremented from several
        // coroutines and a plain var would quietly lose counts.
        val filesDone = AtomicInteger(0)
        // Serialised for the same reason. This callback ends in WorkManager's setForeground and
        // setProgress, which must not be entered from several coroutines at once: doing so failed
        // the foreground promotion, and because that failure is caught and shrugged off, the
        // notification silently vanished for the rest of the pass.
        val publishLock = Mutex()

        suspend fun publish(books: Int) = publishLock.withLock {
            onProgress(MeasureProgress(filesDone.get(), fileTotal, books, bookIds.size))
        }

        publish(0)
        for ((index, bookId) in bookIds.withIndex()) {
            coroutineContext.ensureActive()
            if (!networkMonitor.isOnline()) {
                Log.i(TAG, "measureAll: offline after $index/${bookIds.size} books, stopping")
                return MeasureOutcome.OFFLINE
            }
            if (signInGuard.refuses(library)) {
                Log.i(TAG, "measureAll: the server refused the sign-in; stopping after $index/${bookIds.size} books")
                return MeasureOutcome.SIGN_IN_REFUSED
            }
            if (server != null && !serverAnswers.worthAsking(server)) {
                Log.i(TAG, "measureAll: the server is failing; stopping after $index/${bookIds.size} books")
                return MeasureOutcome.SERVER_TROUBLE
            }
            // Counted as it STARTS. Advanced only by a finished file, the counter skipped every
            // book that needed just a tag read, and sat on the previous book while the first file
            // of the next one was still being read.
            publish(index + 1)
            measure(bookId, recheckChapters = bookId in recheckChapters) {
                filesDone.incrementAndGet()
                publish(index + 1)
            }
        }
        filesDone.set(fileTotal)
        publish(bookIds.size)
        return MeasureOutcome.DONE
    }

    /** The measurement itself. Suspends until this book is done; no-op if it is already in hand. */
    private suspend fun measure(
        bookId: String,
        recheckChapters: Boolean = false,
        onFileDone: suspend () -> Unit = {},
    ) {
        if (!inFlight.add(bookId)) return
        try {
            val credentials = credentialStore.awaitCredentials() ?: return
            val libraryRoot = librarySettings.libraryRoot.first()
            val files = audioFileDao.findForBook(bookId)
            val book = bookDao.findById(bookId)
            // A probe that came back empty is recorded, because nothing else ever settles these
            // questions: a book whose tags simply carry no genre, and a file whose duration
            // can't be read, would otherwise be re-streamed on every single open of the book,
            // forever. A full library refresh clears the flags to allow a retry.
            val metadataTried = book?.metadataAttempted ?: false
            val needsGenre = book?.genre == null && !metadataTried
            // The crawl may already have read a language out of the file names. That is a real
            // answer, so a tag read is only wanted where it found nothing.
            val needsLanguage = book?.language == null && !metadataTried
            // Embedded chapters only apply to single-file books (a multi-file book's file list
            // already is its chapter list). Extract once, when the tier is still undetermined.
            //
            // Or when asked to look again at a book recorded as having none — read at the moment of
            // measuring, so an import that wrote "none" back during the pass cannot make it skip.
            val tier = book?.chapterTier ?: ChapterTier.UNDETERMINED
            val needsChapters = files.size == 1 && (
                (!metadataTried && tier == ChapterTier.UNDETERMINED) ||
                    (recheckChapters && tier == ChapterTier.NONE)
                )
            val missing = files.filter { it.durationMs == null && !it.durationAttempted }
            if (missing.isEmpty() && !needsGenre && !needsLanguage && !needsChapters) return

            // Where each file can be read WITHOUT the network, when it has been downloaded. Asked
            // only now that there is something to measure: every open of an already-measured book
            // used to resolve each of its files in the download folder first — on a SAF folder a
            // directory query per file — and only then find it had nothing to do.
            //
            // The reader underneath is a DefaultDataSource, which dispatches on the scheme — so a
            // content:// or file:// URI is read by exactly the same header parser that reads an
            // http one, only locally and with no round trip. Which makes a downloaded book the
            // cheapest thing there is to measure, and it is the case where measuring matters
            // most: offline is when a chapter list cannot fall back to asking the server.
            val probeLocal = downloadStorage.uriProbe()
            val local = files.associate { it.relativePath to probeLocal(it.relativePath) }
            // Offline, nothing that is not already here can be measured — and crucially nothing may
            // be RECORDED as unmeasurable: probe() returns null both for "this file has no
            // duration" and for "I couldn't reach it", so a single offline open would otherwise
            // mark every file and the book permanently attempted. A book that never becomes fully
            // measured loses its time-left, progress ring and auto-finish until a full re-scan.
            val offline = !networkMonitor.isOnline()
            if (offline && files.none { local[it.relativePath] != null }) return
            if (missing.isNotEmpty()) Log.i(TAG, "measuring ${missing.size}/${files.size} files for book $bookId")

            // Genre + embedded chapters live on the (first) file; captured from a probe if one
            // runs. Guarded by [state] below, because the files are measured concurrently.
            val state = BookMeasureState(total = missing.size, startedAtMs = System.currentTimeMillis())

            // Files are independent, and what is left after the header reader landed is almost
            // entirely round-trip latency on small ranged reads — so the way to go faster is to
            // have several in flight. Book-at-a-time is preserved; only the files inside one book
            // overlap, which keeps the progress denominator and the genre/chapter logic simple.
            coroutineScope {
                val slots = Semaphore(MEASURE_CONCURRENCY)
                // The ExoPlayer tiers stay SERIAL. A device has a small, finite number of hardware
                // decoders, and running several full probes at once would surface as probe
                // failures — which this code records as "unmeasurable". Concurrency must never be
                // able to turn a readable file into a permanently unmeasured one, so the fallback
                // path keeps exactly the behaviour it has today.
                val probeSlot = Semaphore(1)
                missing.map { file ->
                    async {
                        slots.withPermit {
                            ensureActive()
                            val localUri = local[file.relativePath]
                            val url = localUri?.toString()
                                ?: webDavClient.urlFor(credentials, libraryRoot, file.relativePath).toString()
                            // Connectivity can drop part-way through. Every further probe would
                            // only wait out its timeout and be discarded, so stop claiming files
                            // and let a later pass resume — unless this one is on the device, in
                            // which case the network was never in the path at all.
                            if (localUri == null && !serverUsable(url, credentials)) return@withPermit
                            val measured = measureFile(url, file.sizeBytes, probeSlot, state)

                            if (measured.durationMs != null) {
                                audioFileDao.updateDuration(file.relativePath, measured.durationMs)
                            } else if (measured.fileRead || (localUri == null && serverAnswers.answeredGone(url))) {
                                // Only a negative answer we can trust: the file was read and still
                                // held no length, or the server says it is not there to read.
                                // "Online" used to be enough, and a server answering HTTP 500 is
                                // online — so its errors were recorded as files without a length.
                                // So was a read that broke off after the server had said 200, which
                                // is why the reader's own word is asked and not the status code.
                                audioFileDao.markDurationAttempted(file.relativePath)
                            }
                            state.fileDone(bookId)
                            onFileDone()
                        }
                    }
                }.awaitAll()
            }

            var genre: String? = state.genre
            var language: String? = state.language
            var firstProbe: DurationExtractor.Probe? = state.firstProbe
            // null when the book already had its tags and no read was needed at all.
            var tagsSource: String? = null
            // Whether a tag read ran here, and whether it got to read the file — so an empty answer
            // is only recorded as "this book has none" when the file was actually looked at.
            var tagReadRan = false
            var tagsRead = false
            // Set when the read was wanted but not attempted, because the server is failing.
            var tagReadSkipped = false
            val fromHeader = state.fromHeader
            val fromFastProbe = state.fromFastProbe
            val fromFullProbe = state.fromFullProbe

            // Nothing was probed above but genre/chapters are still wanted — read the first
            // file's tags once.
            //
            // This is the path a WORKING duration reader takes: it answers every file, so no probe
            // ever runs and neither genre nor chapters get picked up on the way. That made this
            // block the dominant cost of a sweep — one stream opened per book, one to five
            // seconds, most often to learn the book has no genre. Both answers are in the ID3 tag
            // at the front of the file, so it is read the same way the durations were.
            if ((needsGenre && genre == null) || (needsLanguage && language == null) ||
                (needsChapters && firstProbe == null)
            ) {
                val tagFile = files.firstOrNull()
                val tagLocal = tagFile?.let { local[it.relativePath] }
                val url = tagFile?.let {
                    tagLocal?.toString() ?: webDavClient.urlFor(credentials, libraryRoot, it.relativePath).toString()
                }
                if (url != null && tagLocal == null && !serverUsable(url, credentials)) tagReadSkipped = true
                if (url != null && !tagReadSkipped) {
                    coroutineContext.ensureActive()
                    tagReadRan = true
                    val fromHeaderTag = audioHeaderTags.read(url)
                    if (fromHeaderTag != null) {
                        tagsSource = "header"
                        // An empty result is an answer: the tag was walked in full and holds no
                        // genre and no chapters. Id3Tags returns null rather than empty whenever
                        // it could not see the whole tag, so this can never invent an absence.
                        tagsRead = true
                        if (genre == null) genre = fromHeaderTag.genre
                        if (language == null) language = fromHeaderTag.language
                        if (firstProbe == null) firstProbe = fromHeaderTag
                    } else {
                        // Not ID3, or a tag this cannot walk — MP4-family books land here, and
                        // their chapters still come from Mp4ChapterParser below.
                        tagsSource = "probe"
                        val probe = durationExtractor.probeTags(url)
                            ?: durationExtractor.probe(url).also {
                                Log.i(TAG, "book $bookId: tags needed the full probe")
                            }
                        tagsRead = probe.readOk
                        if (genre == null) genre = probe.genre
                        if (language == null) language = probe.language
                        if (firstProbe == null) firstProbe = probe
                    }
                }
            }
            if (needsGenre && genre != null) bookDao.updateGenre(bookId, genre)
            if (needsLanguage && language != null) bookDao.updateLanguage(bookId, language)
            // Whether an empty answer about this book's tags can be believed: the file it came from
            // was actually read. Not merely "online", and not merely "the server said 200" — see
            // [DurationExtractor.Probe.readOk].
            //
            // When no tag read ran, the answers came from a full duration probe, which is only kept
            // as the book's probe when it read the file (see [BookMeasureState.recordFullProbe]).
            val tagsTrusted = !tagReadSkipped && when {
                tagReadRan -> tagsRead
                else -> firstProbe?.readOk ?: true
            }

            // No genre in the tags: settle it so the next open doesn't stream this book's first file
            // all over again for the same answer. A read that FAILED is not that answer, and is left
            // for the next pass instead of being recorded as a book without a genre.
            if (((needsGenre && genre == null) || (needsLanguage && language == null) ||
                    (needsChapters && firstProbe == null)) &&
                tagsTrusted
            ) {
                bookDao.markMetadataAttempted(bookId)
            }

            // Persist embedded chapters (empty = none found) and settle the tier so we don't
            // re-probe on every open. Only on a read that worked: a settled tier is never probed
            // again, so a server error here would have settled the book as having no chapters.
            if (needsChapters && firstProbe != null && tagsTrusted) {
                var marks = firstProbe.chapters
                // Whether an empty chpl answer is one: the copy was here, or the server delivered it.
                var chplTrusted = true
                // ID3 CHAP covers MP3; for MP4/M4B (no ID3 chapters) fall back to the Nero
                // `chpl` parser over the same authed source.
                val first = files.firstOrNull()
                if (marks.isEmpty() && first != null && first.relativePath.isMp4Family()) {
                    // The downloaded copy when there is one, like every other read in this pass.
                    // Streaming here regardless meant the first OFFLINE open of a downloaded M4B
                    // found no chapters and settled the tier as NONE — for good, since a settled
                    // tier is never probed again.
                    val url = local[first.relativePath]?.toString()
                        ?: webDavClient.urlFor(credentials, libraryRoot, first.relativePath).toString()
                    marks = mp4ChapterParser.parse(url)
                    if (marks.isNotEmpty()) Log.i(TAG, "book $bookId: ${marks.size} chapters from mp4 chpl")
                    chplTrusted = marks.isNotEmpty() || local[first.relativePath] != null || serverAnswers.answeredOk(url)
                }
                // A failed read settles nothing: the tier stays undetermined and the next pass asks again.
                if (chplTrusted) {
                    // Somebody's cuts outrank the tags, as they do on import (FacetMapping.chapterEntities):
                    // the tier still records what the tags hold, but the chapter list stays theirs. A
                    // list that is there although the tags never gave one is cuts from the shared index,
                    // which live only in that table; cuts made here are bookmarks.
                    val cutByHand = bookmarkDao.hasCuts(bookId) ||
                        (tier != ChapterTier.EMBEDDED && tier != ChapterTier.SIDECAR && chapterDao.findForBook(bookId).isNotEmpty())
                    if (!cutByHand) {
                        chapterDao.replaceForBook(
                            bookId,
                            marks.mapIndexed { i, m -> ChapterEntity(bookId = bookId, sortIndex = i, title = m.title, startMs = m.startMs) },
                        )
                    }
                    bookDao.updateChapterTier(bookId, if (marks.isNotEmpty()) ChapterTier.EMBEDDED else ChapterTier.NONE)
                    if (marks.isNotEmpty()) Log.i(TAG, "book $bookId: ${marks.size} embedded chapters")
                }
            }

            // The same rule LibraryScanner applies, from the same function so the two cannot
            // drift: a total once nothing is still coming, counting a proven-unreadable file as
            // arrived rather than waiting on it for ever. See [bookTotalDurationMs].
            val all = audioFileDao.findForBook(bookId)
            val durations = all.mapNotNull { it.durationMs }
            bookTotalDurationMs(all)?.let { bookDao.updateTotalDuration(bookId, it) }
            Log.i(
                TAG,
                "book $bookId: ${durations.size}/${all.size} files measured " +
                    "(header=$fromHeader fast=$fromFastProbe full=$fromFullProbe), " +
                    "tags=${tagsSource ?: "—"}, genre=${genre ?: "—"}",
            )
        } finally {
            inFlight.remove(bookId)
        }
    }

    /**
     * Whether reading from the server is worth trying: the phone is online and the server is not in
     * the middle of failing every request.
     */
    private fun serverUsable(url: String, credentials: NextcloudCredentials): Boolean =
        networkMonitor.isOnline() && serverAnswers.worthAsking(url) && !signInGuard.refuses(credentials)

    /**
     * The shared tallies for one book's concurrent measure pass.
     *
     * Every field is written from several coroutines at once, so all of it sits behind one lock.
     * Nothing here suspends, which is why a plain monitor is enough and a Mutex would be noise.
     */
    private inner class BookMeasureState(private val total: Int, private val startedAtMs: Long) {
        private val lock = Any()
        private var header = 0
        private var fast = 0
        private var full = 0
        private var processed = 0
        private var lastHeartbeatMs = startedAtMs
        private var genreValue: String? = null
        private var languageValue: String? = null
        private var firstProbeValue: DurationExtractor.Probe? = null

        val fromHeader: Int get() = synchronized(lock) { header }
        val fromFastProbe: Int get() = synchronized(lock) { fast }
        val fromFullProbe: Int get() = synchronized(lock) { full }
        val genre: String? get() = synchronized(lock) { genreValue }
        val language: String? get() = synchronized(lock) { languageValue }
        val firstProbe: DurationExtractor.Probe? get() = synchronized(lock) { firstProbeValue }

        fun recordHeader() = synchronized(lock) { header++ }

        fun recordFastProbe() = synchronized(lock) { fast++ }

        /**
         * A full probe also carries the book's genre and any embedded chapters, so whichever file
         * needed one supplies them. Which file that is no longer has a defined order, and it does
         * not matter: genre is a property of the book, and chapters are only ever read for
         * single-file books, where there is exactly one candidate.
         */
        fun recordFullProbe(probe: DurationExtractor.Probe) = synchronized(lock) {
            if (probe.durationMs != null) full++
            // Only a probe that read its file speaks for the book. A failed one used to be kept as
            // the book's probe all the same — empty — and then stood in for the tag read that would
            // have found the chapters, which settled the book as having none.
            if (!probe.readOk) return@synchronized
            if (genreValue == null) genreValue = probe.genre
            if (languageValue == null) languageValue = probe.language
            if (firstProbeValue == null) firstProbeValue = probe
        }

        /** Counts a finished file and, on a beat, says where the book is and which tier is working. */
        fun fileDone(bookId: String) {
            val line = synchronized(lock) {
                processed++
                val now = System.currentTimeMillis()
                // An early one so a rate is known within seconds, then a steady beat.
                if (processed != HEARTBEAT_FIRST_AT && now - lastHeartbeatMs < HEARTBEAT_INTERVAL_MS) return
                lastHeartbeatMs = now
                "book $bookId: $processed/$total at ${(now - startedAtMs) / processed}ms/file " +
                    "(header=$header fast=$fast full=$full)"
            }
            Log.i(TAG, line)
        }
    }

    /**
     * What measuring one file came to: its duration, or none — and in that case, whether the file
     * was read and holds none ([fileRead]), or could not be read and is worth asking about again.
     */
    private data class FileMeasure(val durationMs: Long?, val fileRead: Boolean)

    /**
     * One file, cheapest tier first.
     *
     * [probeSlot] serialises the two ExoPlayer tiers; see the comment at its construction.
     */
    private suspend fun measureFile(
        url: String,
        sizeBytes: Long,
        probeSlot: Semaphore,
        state: BookMeasureState,
    ): FileMeasure {
        // Cheapest first, and concurrent: the duration is a few bytes of container header, so
        // read those rather than streaming the file until a player works it out.
        audioHeaderDuration.durationMs(url, sizeBytes)?.let {
            state.recordHeader()
            return FileMeasure(it, fileRead = true)
        }

        return probeSlot.withPermit {
            if (fastProbes.shouldTryFast()) {
                val fast = durationExtractor.probeDuration(url)
                // Only a fast-probe answer resets the gate. Crediting it with a header read would
                // mean the gate never withdraws on a device where the probe is broken, because the
                // header answers most files and would keep clearing the count.
                if (fast != null) {
                    fastProbes.onFastSuccess()
                    state.recordFastProbe()
                    return@withPermit FileMeasure(fast, fileRead = true)
                }
            }
            // The FULL probe is the authority. Nothing is ever recorded as unmeasurable on the
            // header reader's or the fast probe's word, so a file either of them declines to
            // answer for loses time and never correctness — and the gate stops that loss being
            // unbounded on a device where the fast probe cannot work.
            val full = durationExtractor.probe(url)
            state.recordFullProbe(full)
            when {
                full.durationMs == null -> fastProbes.onBothFailed()
                fastProbes.onFullProbeRescue() ->
                    Log.i(TAG, "decoder-free probes aren't working here; using the full probe from now on")
            }
            FileMeasure(full.durationMs, fileRead = full.readOk)
        }
    }

    private companion object {
        const val TAG = "HomerMeta"
        const val HEARTBEAT_FIRST_AT = 25
        const val HEARTBEAT_INTERVAL_MS = 30_000L

        /**
         * Files measured at once within one book. What remains after the header reader is round
         * trips, so this is the multiplier; kept modest because the other end is one Nextcloud
         * being asked for thousands of ranges.
         */
        const val MEASURE_CONCURRENCY = 6
    }
}

/** MP4-family containers whose chapters live in a `chpl`/track rather than ID3 CHAP. */
private fun String.isMp4Family(): Boolean =
    substringAfterLast('.', "").lowercase() in setOf("m4b", "m4a", "mp4", "aac")
