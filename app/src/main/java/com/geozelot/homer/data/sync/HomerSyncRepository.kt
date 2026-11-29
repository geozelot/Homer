package com.geozelot.homer.data.sync

import android.content.Context
import android.util.Log
import androidx.room.withTransaction
import com.geozelot.homer.data.auth.CredentialStore
import com.geozelot.homer.data.auth.NextcloudCredentials
import com.geozelot.homer.data.db.HomerDatabase
import com.geozelot.homer.data.db.dao.BookDao
import com.geozelot.homer.data.db.dao.BookmarkDao
import com.geozelot.homer.data.db.dao.BookmarkMetaDao
import com.geozelot.homer.data.db.dao.BookOverrideDao
import com.geozelot.homer.data.db.dao.PlaybackStateDao
import com.geozelot.homer.data.db.entity.BookmarkEntity
import com.geozelot.homer.data.db.entity.BookmarkMetaEntity
import com.geozelot.homer.data.db.entity.BookOverrideEntity
import com.geozelot.homer.data.db.entity.PlaybackStateEntity
import com.geozelot.homer.data.net.NetworkMonitor
import com.geozelot.homer.data.settings.LibrarySettings
import com.geozelot.homer.data.webdav.DavRead
import com.geozelot.homer.data.webdav.HttpStatusException
import com.geozelot.homer.data.webdav.PreconditionFailedException
import com.geozelot.homer.data.webdav.WebDavClient
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Reconciles resume positions, bookmarks and the reader's own per-book flags with the central
 * `.homer` manifest for cross-device sync. One [sync] pass merges the remote manifest and local
 * Room state: the position, the bookmark list and the override are each reconciled by
 * last-write-wins on their own timestamp (SCOPE D3), remote-newer data flows into Room, and
 * the merged result is written back under ETag optimistic concurrency (retry on conflict;
 * final attempt unconditional).
 *
 * **It no longer carries metadata corrections.** Titles, authors, series, collections, genres,
 * languages and tags belong to the library, not to a sync account, and travel in the shared index's
 * `corrections.json`. This manifest carried a strict SUBSET of those fields and nulled the rest on
 * arrival — see [HomerOverride] for the full account of what that cost.
 *
 * Bookmark ties (equal timestamps — notably pre-sync bookmarks at ts 0) union both sides so
 * nothing is dropped; a genuine concurrent edit still resolves last-write-wins.
 *
 * Best-effort: any failure (offline, no account, server hiccup) is logged and swallowed so
 * sync never blocks or breaks playback.
 */
@Singleton
class HomerSyncRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val webDavClient: WebDavClient,
    private val playbackStateDao: PlaybackStateDao,
    private val bookmarkDao: BookmarkDao,
    private val bookmarkMetaDao: BookmarkMetaDao,
    private val bookOverrideDao: BookOverrideDao,
    private val bookDao: BookDao,
    private val db: HomerDatabase,
    private val credentialStore: CredentialStore,
    private val librarySettings: LibrarySettings,
    private val networkMonitor: NetworkMonitor,
    private val json: Json,
) {
    private val mutex = Mutex()
    private var ensuredDir: String? = null

    /**
     * The manifest we last saw or wrote, with its ETag. Holding it lets the next sync validate with
     * a conditional GET (304, no body) and still merge — so a steady-state sync transfers one
     * document instead of two, and an unchanged one transfers none.
     */
    private var cachedBody: String? = null
    private var cachedEtag: String? = null
    private var lastSyncAtMs = 0L

    /** How a [sync] went — for the delivery worker, which retries the two that left work behind. */
    enum class SyncOutcome {
        /** No sync account, or progress sync is off: there is nowhere to sync to. */
        NOT_SYNCING,

        /** Nothing new here and synced moments ago, so the network was left alone. */
        QUIET,

        /** No connection. Anything unsent waits for [ProgressSyncWorker]. */
        OFFLINE,

        /** The round trip failed — a server error, a timeout. Anything unsent waits likewise. */
        FAILED,

        /**
         * The server refused this device (401, 403): the app password was revoked, the account
         * changed. Asking again changes nothing until somebody signs in again.
         */
        REFUSED,

        /** Pulled, merged and, where needed, pushed. */
        SYNCED,
    }

    private val _pulledPositions = MutableSharedFlow<Set<String>>(extraBufferCapacity = 8)

    /**
     * Books whose position a sync has just replaced with a newer one from another device.
     *
     * The database is only half of applying it. The player holds its own position for the book it
     * has loaded, and a paused player left there resumed from the old spot — and its next save,
     * stamped later than the other device's, then overwrote the newer position everywhere. Whoever
     * has that book loaded listens here and moves to it.
     */
    val pulledPositions: SharedFlow<Set<String>> = _pulledPositions.asSharedFlow()

    /**
     * Pull-merge-push in one pass. Private progress is always keyed to the **sync account**, never
     * the library backend — so a share-link library with no personal account stays device-local
     * (this is a no-op). Also a no-op if progress sync is off or the device is offline.
     *
     * [force] bypasses the quiet-period throttle. Use it for the moments that must not be lost —
     * pausing, backgrounding, and explicit user actions — and leave it off for opportunistic
     * triggers like opening a book, which would otherwise sync several times a minute.
     */
    suspend fun sync(force: Boolean = false): SyncOutcome {
        val account = credentialStore.awaitSyncAccount()
        if (account == null) {
            Log.i(TAG, "sync skipped: no sync account (device-local only)")
            return SyncOutcome.NOT_SYNCING
        }
        // Progress sync off = on-device only: never touch the .homer manifest.
        if (!librarySettings.progressSyncEnabled.first()) {
            Log.i(TAG, "sync skipped: progress sync disabled (device-only)")
            return SyncOutcome.NOT_SYNCING
        }
        // Offline: don't burn the connect timeout on a doomed round-trip. Local Room writes have
        // already happened; what they changed is handed to the delivery worker, which sends it once
        // there is a connection — whether or not Homer is still open by then.
        if (!networkMonitor.isOnline()) {
            Log.i(TAG, "sync skipped: offline")
            deliverLaterIfUnsent()
            return SyncOutcome.OFFLINE
        }
        return mutex.withLock {
            val now = System.currentTimeMillis()
            val localRevision = localRevision()
            val pushed = librarySettings.lastPushedRevision.first()
            val dirty = localRevision > pushed
            // Nothing new locally and we looked recently → don't touch the network at all. This is
            // the difference between "a sync costs a round trip" and "a sync costs nothing".
            if (!force && !dirty && now - lastSyncAtMs < QUIET_INTERVAL_MS) {
                return@withLock SyncOutcome.QUIET
            }
            try {
                reconcile(account, localRevision)
                lastSyncAtMs = now
                SyncOutcome.SYNCED
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // One line for a network or server error: a sync fails the same way many times in a
                // row while a server is down, and a stack trace each time pushed everything else out
                // of the diagnostics log. Anything else is a bug here, and keeps its trace.
                if (e is java.io.IOException) {
                    Log.w(TAG, "sync failed: ${e.javaClass.simpleName}: ${e.message}")
                } else {
                    Log.w(TAG, "sync failed", e)
                }
                // The .homer dir may have been removed server-side; re-MKCOL next time. Drop the
                // cached copy too — after a failure we can't assume we know the server's state.
                ensuredDir = null
                cachedBody = null
                cachedEtag = null
                if (e is HttpStatusException && (e.code == 401 || e.code == 403)) {
                    SyncOutcome.REFUSED
                } else {
                    if (dirty) ProgressSyncWorker.schedule(context)
                    SyncOutcome.FAILED
                }
            }
        }
    }

    /** Hands the delivery to [ProgressSyncWorker] when there is anything this device has not sent. */
    private suspend fun deliverLaterIfUnsent() {
        if (hasUnsent()) ProgressSyncWorker.schedule(context)
    }

    /** Whether anything changed here since the last push reached the server. */
    suspend fun hasUnsent(): Boolean = localRevision() > librarySettings.lastPushedRevision.first()

    /**
     * Newest local change across everything the manifest carries. Compared against the last pushed
     * value this answers "is there anything to send?" with three indexed MAX queries instead of a
     * full document round trip — and needs no dirty flag threaded through every writer.
     */
    private suspend fun localRevision(): Long = maxOf(
        playbackStateDao.maxUpdatedAt() ?: 0L,
        bookmarkMetaDao.maxUpdatedAt() ?: 0L,
        bookOverrideDao.maxUpdatedAt() ?: 0L,
    )

    private suspend fun reconcile(account: NextcloudCredentials, localRevision: Long) {
        val dir = DIR
        val path = "$dir/$FILE"

        // One-time migration: earlier builds kept the manifest under the (configurable)
        // library folder, so changing that folder moved the manifest and silently broke
        // sync. It's now pinned to the files-root. If the pinned copy is absent but a
        // legacy per-root copy exists, seed the new location from it so nothing is lost.

        // Read the remote state ONCE, conditionally when we still hold the copy we last saw or
        // wrote: an unchanged manifest answers 304 with no body. The old loop re-downloaded the
        // whole document on every retry attempt, so a server that rewrites ETags turned one sync
        // into three full GETs plus three full PUTs.
        var remoteBody: String
        var remoteEtag: String?
        when (val read = webDavClient.readText(path, cachedEtag.takeIf { cachedBody != null }, account)) {
            is DavRead.Body -> { remoteBody = read.content; remoteEtag = read.etag }
            DavRead.NotModified -> { remoteBody = cachedBody.orEmpty(); remoteEtag = cachedEtag }
            DavRead.Absent -> { remoteBody = ""; remoteEtag = null } // safe to create
        }

        for (attempt in 0 until MAX_ATTEMPTS) {
            val remoteIndex = when {
                remoteBody.isBlank() -> HomerIndex()
                else -> runCatching { json.decodeFromString<HomerIndex>(remoteBody) }.getOrElse {
                    // Present but unparseable (proxy/HTML error page, corruption): do NOT treat
                    // it as empty and overwrite it — abort this pass to avoid clobbering. As a
                    // FAILURE: returning quietly made it a sync that worked, so nothing unsent was
                    // handed on, and the delivery worker stopped asking.
                    cachedBody = null
                    cachedEtag = null
                    throw ManifestUnreadableException()
                }
            }

            val localPos = playbackStateDao.getAll().associateBy { it.bookId }
            // Notes only. A chapter cut is library data and travels in the shared corrections; it
            // used to ride along here as a plain bookmark, so the first pull that won turned every
            // cut on the device into a note and the book lost its chapter list.
            val localBookmarks = bookmarkDao.allNotes().groupBy { it.bookId }
            // Bookmarks are the one table here with a foreign key to the book. A manifest entry for
            // a book this device has not scanned yet (or no longer has) is carried into the merge
            // untouched and written to Room once the book exists.
            val indexedBooks = bookDao.allIds().toHashSet()
            val localBmTs = bookmarkMetaDao.getAll().associate { it.bookId to it.updatedAt }
            val localOverrides = bookOverrideDao.getAll().associateBy { it.bookId }
            Log.i(TAG, "remote=${remoteIndex.books.size} books (etag=${remoteEtag ?: "none"}), local=${localPos.size} positions")

            val merged = LinkedHashMap<String, HomerBookState>()
            val positionPulls = mutableListOf<PlaybackStateEntity>()
            val bookmarkPulls = mutableListOf<Triple<String, Long, List<HomerBookmark>>>()
            val overridePulls = mutableListOf<Pair<String, HomerOverride>>()

            for (id in remoteIndex.books.keys + localPos.keys + localBookmarks.keys + localOverrides.keys) {
                val remote = remoteIndex.books[id]

                // --- position: LWW on updatedAt, deterministic tiebreak on an exact tie so
                //     two same-ms writes converge instead of diverging forever ---
                val lp = localPos[id]
                val rMediaId = if (remote != null && remote.hasPosition) remote.mediaId else null
                var posMediaId: String? = null
                var posMs = 0L
                var posTs = 0L
                if (remote != null && rMediaId != null) {
                    val takeRemote = when {
                        lp == null -> true
                        remote.updatedAt > lp.updatedAt -> true
                        remote.updatedAt == lp.updatedAt -> {
                            // Tie: pick greater (mediaId, then positionMs) — same on both devices.
                            val cmp = rMediaId.compareTo(lp.currentMediaId)
                            if (cmp != 0) cmp > 0 else remote.positionMs > lp.positionMs
                        }
                        else -> false
                    }
                    if (takeRemote) {
                        posMediaId = rMediaId; posMs = remote.positionMs; posTs = remote.updatedAt
                        positionPulls += PlaybackStateEntity(id, rMediaId, remote.positionMs, remote.updatedAt)
                    }
                }
                if (posMediaId == null && lp != null) {
                    posMediaId = lp.currentMediaId; posMs = lp.positionMs; posTs = lp.updatedAt
                }

                // --- bookmarks: LWW on bookmarksUpdatedAt, union on tie ---
                val localList = localBookmarks[id].orEmpty().map { it.toHomer() }
                val localTs = localBmTs[id] ?: 0L
                val remoteList = remote?.bookmarks.orEmpty()
                val remoteTs = remote?.bookmarksUpdatedAt ?: 0L
                val winnerList: List<HomerBookmark>
                val winnerTs: Long
                when {
                    remoteTs > localTs -> {
                        winnerList = remoteList; winnerTs = remoteTs
                        if (id in indexedBooks) bookmarkPulls += Triple(id, winnerTs, remoteList)
                    }
                    localTs > remoteTs -> {
                        winnerList = localList; winnerTs = localTs
                    }
                    else -> {
                        // Equal timestamps: union both sides so nothing is lost, keeping the
                        // tied ts (NOT a fresh one) so the merge is idempotent — both devices
                        // compute the same union@ts and converge instead of ping-ponging.
                        val union = unionBookmarks(localList, remoteList)
                        winnerList = union
                        winnerTs = localTs
                        if (union.keySet() != localList.keySet() && id in indexedBooks) {
                            bookmarkPulls += Triple(id, winnerTs, union)
                        }
                    }
                }

                // --- override: LWW on updatedAt ---
                val localOv = localOverrides[id]
                val remoteOv = remote?.override
                val winnerOv: HomerOverride? = when {
                    remoteOv != null && (localOv == null || remoteOv.updatedAt > localOv.updatedAt) -> {
                        overridePulls += id to remoteOv
                        remoteOv
                    }
                    // Only a row that has said something about the reader. One that exists for its
                    // correction alone has a reader clock of zero, and publishing it would put an
                    // empty claim in the manifest for every corrected book.
                    localOv != null && localOv.updatedAt > 0 -> localOv.toHomer()
                    else -> null
                }

                merged[id] = HomerBookState(posMediaId, posMs, posTs, winnerList, winnerTs, winnerOv)
            }

            // Bring Room forward where the manifest knows more — in one transaction, each pull
            // re-checked against the row as it is NOW. The comparison above ran on a snapshot taken
            // before a network round trip, and the player, the editor and the shared index all write
            // these rows meanwhile: a pause saved during the download, or a book hidden from the
            // details card, was overwritten by the older manifest copy it had already beaten. A pull
            // that has lost its lead is skipped; the next sync sees the newer row and publishes it.
            // The books whose position actually moved, for whoever has one of them loaded.
            val moved = mutableSetOf<String>()
            db.withTransaction {
                for (pull in positionPulls) {
                    val current = playbackStateDao.findByBookId(pull.bookId)
                    if (current == null || current.updatedAt == localPos[pull.bookId]?.updatedAt) {
                        playbackStateDao.upsert(pull)
                        if (current == null || current.currentMediaId != pull.currentMediaId ||
                            current.positionMs != pull.positionMs
                        ) {
                            moved += pull.bookId
                        }
                    }
                }
                for ((bookId, ts, list) in bookmarkPulls) {
                    if ((bookmarkMetaDao.updatedAtFor(bookId) ?: 0L) != (localBmTs[bookId] ?: 0L)) continue
                    bookmarkDao.deleteNotesForBook(bookId)
                    bookmarkDao.insertAll(list.map { it.toEntity(bookId) })
                    bookmarkMetaDao.upsert(BookmarkMetaEntity(bookId, ts))
                }
                for ((bookId, remoteOv) in overridePulls) {
                    // Merged onto the live row, so a correction saved meanwhile keeps its half.
                    val current = bookOverrideDao.findById(bookId)
                    if (current == null || remoteOv.updatedAt > current.updatedAt) {
                        bookOverrideDao.upsert(remoteOv.mergeInto(bookId, current))
                    }
                }
            }
            if (positionPulls.isNotEmpty() || bookmarkPulls.isNotEmpty() || overridePulls.isNotEmpty()) {
                Log.i(TAG, "pulled ${positionPulls.size} positions, ${bookmarkPulls.size} bookmark sets, ${overridePulls.size} overrides")
            }
            if (moved.isNotEmpty()) _pulledPositions.tryEmit(moved)

            // Drop entries that carry no information. Without this the manifest only ever grows:
            // every book ever opened keeps a dead record that costs bytes on every transfer.
            val pruned = merged.filterValues {
                it.mediaId != null || it.bookmarks.isNotEmpty() || it.override != null
            }

            // Push only when we'd actually change what the server has.
            val mergedIndex = HomerIndex(books = pruned)
            if (mergedIndex == remoteIndex) {
                Log.i(TAG, "already in sync, nothing to push")
                cachedBody = remoteBody
                cachedEtag = remoteEtag
                librarySettings.setLastPushedRevision(localRevision)
                return
            }

            ensureDir(dir, account)
            val payload = json.encodeToString(mergedIndex)
            val ifMatch = remoteEtag.takeUnless { attempt == MAX_ATTEMPTS - 1 }
            try {
                val newEtag = webDavClient.putText(path, payload, ifMatch, account)
                val how = if (ifMatch == null) " [unconditional]" else ""
                Log.i(TAG, "pushed manifest (${pruned.size} books)$how")
                // Remember exactly what we wrote: the next sync validates it with a conditional
                // GET (304) instead of downloading the document all over again.
                cachedBody = payload
                cachedEtag = newEtag
                librarySettings.setLastPushedRevision(localRevision)
                return
            } catch (e: PreconditionFailedException) {
                Log.i(TAG, "manifest changed under us; retry ${attempt + 1}/$MAX_ATTEMPTS")
                // A real conflict, or a server that rewrites ETags. Re-read once and let the final
                // attempt write unconditionally — bounded at 2 reads + 2 writes, never 3+3.
                cachedBody = null
                cachedEtag = null
                when (val re = webDavClient.readText(path, null, account)) {
                    is DavRead.Body -> { remoteBody = re.content; remoteEtag = re.etag }
                    else -> { remoteBody = ""; remoteEtag = null }
                }
            }
        }
    }


    private suspend fun ensureDir(dir: String, account: NextcloudCredentials) {
        if (ensuredDir == dir) return
        webDavClient.mkcol(dir, account)
        ensuredDir = dir
    }

    private companion object {
        /**
         * The PERSONAL manifest — position, bookmarks, the reader's own flags.
         *
         * Named for what it carries now that the bibliographic half has moved to the shared index.
         * It shared "HomerSync" with `LibraryIndexRepository` and `FacetStore`, which made a sync
         * log unreadable at exactly the moment somebody needs to read one.
         */
        const val TAG = "HomerProgress"
        const val DIR = ".homer"
        const val FILE = "index.json"

        /** One read + one write, then one bounded retry. Never the old 3×(GET+PUT). */
        const val MAX_ATTEMPTS = 2

        /** Skip an opportunistic sync when nothing changed locally and we looked this recently. */
        const val QUIET_INTERVAL_MS = 60_000L
    }
}

/** Bookmark identity for dedup: same chapter + offset + creation time. */
private fun HomerBookmark.key() = "$mediaId|$positionMs|$createdAt"

private fun List<HomerBookmark>.keySet() = mapTo(HashSet()) { it.key() }

private fun unionBookmarks(a: List<HomerBookmark>, b: List<HomerBookmark>): List<HomerBookmark> {
    val seen = HashSet<String>()
    return (a + b).filter { seen.add(it.key()) }.sortedBy { it.createdAt }
}

private fun BookmarkEntity.toHomer() =
    HomerBookmark(mediaId = mediaId, positionMs = positionMs, chapterTitle = chapterTitle, label = label, createdAt = createdAt)

private fun HomerBookmark.toEntity(bookId: String) =
    BookmarkEntity(
        bookId = bookId,
        mediaId = mediaId,
        chapterTitle = chapterTitle,
        positionMs = positionMs,
        label = label,
        createdAt = createdAt,
    )

/** The reader's half of an override. The book's half belongs to `corrections.json` — see [HomerOverride]. */
internal fun BookOverrideEntity.toHomer() =
    HomerOverride(
        finished = finished,
        downloadOnPlay = downloadOnPlay,
        hidden = hidden,
        updatedAt = updatedAt,
    )

/**
 * Folds an incoming manifest override onto the row this device already has.
 *
 * A MERGE, not a construction, and that is the whole fix. Its predecessor built a fresh
 * [BookOverrideEntity] from the manifest's fields — so every field the manifest could not carry
 * (`collection`, `collectionIndex`, `language`) was written as null whenever the remote copy won
 * the last-write-wins compare. Nothing about it looked wrong: the fields were simply absent from
 * one of the two formats describing the same row.
 *
 * The bibliographic half now comes from [existing] unconditionally, because this file no longer has
 * an opinion about it. An older manifest that still carries those fields is ignored rather than
 * trusted — it cannot be newer than what is already here in any way that matters, since the shared
 * index is the channel that carries them.
 */
internal fun HomerOverride.mergeInto(bookId: String, existing: BookOverrideEntity?) =
    (existing ?: BookOverrideEntity(bookId = bookId, title = null, author = null, series = null, seriesIndex = null, hidden = false, updatedAt = 0L))
        .copy(
            finished = finished,
            downloadOnPlay = downloadOnPlay,
            hidden = hidden,
            updatedAt = updatedAt,
        )

/** The manifest is there but is not one — an HTML error page from a proxy, a damaged file. */
private class ManifestUnreadableException : java.io.IOException("manifest present but unparseable")
