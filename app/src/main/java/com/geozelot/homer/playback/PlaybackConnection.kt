package com.geozelot.homer.playback

import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.media3.session.SessionToken
import com.geozelot.homer.data.db.dao.AudioFileDao
import com.geozelot.homer.data.db.dao.BookmarkDao
import com.geozelot.homer.data.db.dao.BookmarkMetaDao
import com.geozelot.homer.data.db.dao.ChapterDao
import com.geozelot.homer.data.db.dao.BookOverrideDao
import com.geozelot.homer.data.db.dao.DownloadDao
import com.geozelot.homer.data.db.dao.PlaybackStateDao
import com.geozelot.homer.data.db.entity.BookmarkEntity
import com.geozelot.homer.data.db.entity.BookmarkKind
import com.geozelot.homer.data.db.entity.BookmarkMetaEntity
import com.geozelot.homer.data.db.entity.BookOverrideEntity
import com.geozelot.homer.data.db.entity.DownloadStatus
import com.geozelot.homer.data.db.entity.PlaybackStateEntity
import com.geozelot.homer.data.download.DownloadManager
import com.geozelot.homer.data.metadata.DurationEnricher
import com.geozelot.homer.data.net.SignInGuard
import com.geozelot.homer.data.settings.PlaybackSettings
import com.geozelot.homer.data.settings.SLEEP_EXTEND_OFF
import com.geozelot.homer.data.storage.LocalMirror
import com.geozelot.homer.data.sync.HomerSyncRepository
import com.geozelot.homer.data.sync.facet.LibraryIndexRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Snapshot of playback state for the UI. */
data class PlaybackUiState(
    val isConnected: Boolean = false,
    val isPlaying: Boolean = false,
    /** Id (folder relpath) of the loaded book, or null when nothing is playing. */
    val bookId: String? = null,
    val bookTitle: String = "",
    val chapterTitle: String = "",
    val chapterIndex: Int = 0,
    val chapterCount: Int = 0,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    /** Whole-book elapsed / total (from measured chapter durations); 0 total when unmeasured. */
    val bookElapsedMs: Long = 0L,
    val bookTotalMs: Long = 0L,
    val playbackSpeed: Float = 1f,
    /** Milliseconds until the sleep timer pauses playback; null when off. */
    val sleepRemainingMs: Long? = null,
    /** Sleep timer set to pause at the end of the current chapter. */
    val sleepEndOfChapter: Boolean = false,
    /** Book-level cover (WebDAV URL string or a cached File), stable across chapters. */
    val coverModel: Any? = null,
    /** Embedded artwork parsed from the current file — fallback before a cover is cached. */
    val artworkData: ArtworkBytes? = null,
    /** Why playback stopped on an error, when it has; the UI says so and offers a retry. */
    val fault: PlaybackFault? = null,
) {
    /** A playback error is stalling the stream; offer a retry. */
    val hasError: Boolean get() = fault != null
}

/**
 * Embedded artwork bytes with **content-based** equality. A bare `ByteArray` in [PlaybackUiState]
 * (a data class backing a `StateFlow`) would compare by reference, defeating the flow's conflation;
 * this makes equal artwork compare equal so identical states don't re-emit.
 */
class ArtworkBytes(val bytes: ByteArray) {
    override fun equals(other: Any?): Boolean = other is ArtworkBytes && bytes.contentEquals(other.bytes)
    override fun hashCode(): Int = bytes.contentHashCode()
}

/**
 * Which player events persist the position, as two rules that have to be read together.
 *
 * A jump lands in BOTH callbacks — a manual chapter skip is a seek, and an automatic rollover is a
 * discontinuity — so whichever pair of answers these give, the sum across one event has to be
 * exactly one. Reacting to everything wrote the same row twice at every chapter change; reacting to
 * too little is what left a seek unsaved until the next fifteen-second poll, and a process death in
 * between resumed at the wrong place. Pure and named so the pairing can be stated in a test rather
 * than only in a comment (see PlaybackSaveRulesTest).
 */
internal fun savesOnDiscontinuity(reason: Int): Boolean =
    reason == Player.DISCONTINUITY_REASON_SEEK

/** @see savesOnDiscontinuity */
internal fun savesOnTransition(reason: Int): Boolean =
    reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO

/**
 * App-side bridge to [PlaybackService]. Lazily connects a [MediaController], exposes playback
 * as observable [state], and offers transport controls. Lives for the app's lifetime
 * (single-user, single playback session).
 *
 * Owns the controller and the derived UI state; the cross-cutting concerns are delegated to
 * focused collaborators — [SleepTimer] (sleep/shake), [PositionSyncer] (position persistence
 * + `.homer` reconciliation), and [DownloadReloadWatcher] (stream ↔ local re-resolution).
 */
@Singleton
class PlaybackConnection @Inject constructor(
    @ApplicationContext private val context: Context,
    private val playlistResolver: PlaylistResolver,
    private val playbackStateDao: PlaybackStateDao,
    private val audioFileDao: AudioFileDao,
    private val durationEnricher: DurationEnricher,
    private val playbackSettings: PlaybackSettings,
    private val bookmarkDao: BookmarkDao,
    private val bookmarkMetaDao: BookmarkMetaDao,
    private val downloadDao: DownloadDao,
    private val bookOverrideDao: BookOverrideDao,
    private val chapterDao: ChapterDao,
    private val downloadManager: DownloadManager,
    private val homerSync: HomerSyncRepository,
    private val libraryIndex: LibraryIndexRepository,
    private val localMirror: LocalMirror,
    private val sleepNotifier: SleepTimerNotifier,
    private val resumePull: ResumePull,
    private val signInGuard: SignInGuard,
) {
    // A handler so an unhandled error in a fire-and-forget launch (e.g. a DAO write hitting a
    // constraint after a concurrent scan pruned the row) is logged, not propagated to the
    // platform's default handler as a process crash.
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main +
            CoroutineExceptionHandler { _, e -> Log.w(TAG, "unhandled playback coroutine error", e) },
    )

    /** Serializes book-switching ([connect]/[playBook]) so their shared-state mutations can't
     *  interleave across suspension points, and so the [MediaController] is only ever built once
     *  (a concurrent cold-start connect + first tap must not each build one and leak a controller). */
    private val switchMutex = Mutex()
    private var controller: MediaController? = null
    private var currentBookId: String? = null
    private var currentCoverModel: Any? = null
    private var currentOffline = false

    /** Measured per-chapter durations (mediaId → ms) for the loaded book, so the scrubber and
     *  time-left reflect the saved position before playback prepares the player. */
    @Volatile
    private var currentDurations: Map<String, Long> = emptyMap()

    /** Sum of [currentDurations], cached so [pushState] doesn't re-sum on every position tick. */
    @Volatile
    private var currentBookTotal = 0L

    /** True while [playBook] is switching to a new book: the state listener must not overwrite
     *  the optimistic new-book state with the still-outgoing controller's state mid-load. */
    @Volatile
    private var loading = false

    /** Seconds to rewind on resume (cached from settings so [playPause] can apply it synchronously). */
    @Volatile
    private var autoRewindMs = 0L

    /** Seconds to rewind when returning to a book rather than resuming it — see [startPlayback]. */
    @Volatile
    private var rewindOnReturnMs = 0L

    /** Whether arming a sleep timer starts it — see [LibrarySettings.playOnSleepTimer]. */
    @Volatile
    private var playOnSleepTimer = false

    /**
     * The last book this PROCESS started playing, and the whole of how a return is recognised.
     *
     * In memory on purpose. "The app was closed" and "another book was played in between" are the
     * same question asked of one field: a fresh process remembers nothing, so the first play of
     * anything is a return; and within a session, playing something else moves this on, so coming
     * back is a return too. Pausing and resuming the same book is neither, and that is the case
     * this must NOT fire on — it is what the ordinary rewind is for.
     */
    @Volatile
    private var lastPlayedBookId: String? = null

    /** Global "download on play" default (cached from settings); a per-book override can flip it. */
    @Volatile
    private var downloadOnPlayGlobal = true

    /** Set when the player reports an error; surfaced in [state] so the UI can offer a retry. */
    @Volatile
    private var playbackFault: PlaybackFault? = null

    /** A play tap that arrived while a book switch was still loading; honoured once the queue is ready. */
    @Volatile
    private var pendingPlay = false

    /** In-flight sleep-timer volume ramp, so a manual play/pause can cancel it. */
    private var fadeJob: Job? = null

    private val _state = MutableStateFlow(PlaybackUiState())
    val state: StateFlow<PlaybackUiState> = _state.asStateFlow()

    init {
        scope.launch {
            playbackSettings.autoRewindSeconds.collect { autoRewindMs = it * 1000L }
        }
        scope.launch {
            playbackSettings.rewindOnReturnSeconds.collect { rewindOnReturnMs = it * 1000L }
        }
        scope.launch {
            playbackSettings.playOnSleepTimer.collect { playOnSleepTimer = it }
        }
        scope.launch {
            playbackSettings.downloadOnPlay.collect { downloadOnPlayGlobal = it }
        }
    }

    /**
     * One tick of the countdown, handed to the notification.
     *
     * The cover pill reads the pushed state; this decides for itself whether the tick is worth a
     * post — see [SleepTimerNotifier.update]. The return type is spelled out because this reads
     * `sleepTimer`, which is declared just below it, and an inferred type sends the compiler round
     * that loop.
     */
    private fun tickSleepTimer(): Unit = sleepNotifier.update(sleepTimer.remainingMs())

    private val sleepTimer = SleepTimer(
        context = context,
        scope = scope,
        onPause = ::fadeOutAndPause,
        onChanged = { tickSleepTimer(); pushState() },
        onShake = ::extendSleepByPreference,
        onResume = ::resumeAfterSleep,
    )
    private val positionSyncer = PositionSyncer(
        scope = scope,
        playbackStateDao = playbackStateDao,
        snapshot = ::positionSnapshot,
        exportMirror = { localMirror.export() },
        syncManifest = { force -> homerSync.sync(force) },
        observeBackgrounding = { onBackground ->
            scope.launch {
                ProcessLifecycleOwner.get().lifecycle.addObserver(
                    object : DefaultLifecycleObserver {
                        override fun onStop(owner: LifecycleOwner) = onBackground()
                    },
                )
            }
        },
    )
    private val downloadReloadWatcher = DownloadReloadWatcher(scope, downloadDao)

    /** A resume waiting on a pull from the other devices; a second tap meanwhile plays at once. */
    private var resumeJob: Job? = null

    /** Books a sync moved to a newer position from another device, not yet applied to the player. */
    private val movedElsewhere = mutableSetOf<String>()

    /**
     * One application of [movedElsewhere] at a time. A pull's own apply and the one its broadcast
     * triggers ran side by side: one took the book off the list and was still reading its row, the
     * other found nothing on the list and pressed Play — and by the time the read came back the book
     * was playing, and the seek was dropped.
     */
    private val applyLock = Mutex()

    init {
        // Coming back to Homer is when another device's position is most likely waiting. Nothing
        // pulled it: the open-time sync is once per process, and a book already loaded never asked.
        scope.launch {
            ProcessLifecycleOwner.get().lifecycle.addObserver(
                object : DefaultLifecycleObserver {
                    override fun onStart(owner: LifecycleOwner) {
                        scope.launch { pullAndApply("foreground") }
                    }
                },
            )
        }
        // Whatever pulled it — the app opening, the delivery worker, a sync after an edit — a newer
        // position for the book loaded here moves the player, so its stale one cannot win later.
        scope.launch {
            homerSync.pulledPositions.collect { books ->
                movedElsewhere += books
                applyPositionFromElsewhere("pulled")
            }
        }
    }

    /** " buffered=12s" — how much audio is in hand, the number that matters during a stall. */
    private fun bufferSuffix(): String {
        val c = controller ?: return ""
        val ahead = (c.bufferedPosition - c.currentPosition).coerceAtLeast(0L)
        return " buffered=${ahead / 1000}s"
    }

    private val listener = object : Player.Listener {
        /**
         * Why playback started or stopped, and how much audio was in hand when it did.
         *
         * Log-only, and here because a background stall is otherwise invisible: the platform's
         * `AudioTrack ... underrun` line says the pipeline ran dry but not why, and a stall that
         * never raises a PlaybackException leaves [onPlayerError] silent. The reason code
         * separates the candidates outright — AUDIO_FOCUS_LOSS means something else took the
         * audio, USER_REQUEST means the pause came from us or the notification, while a drop to
         * BUFFERING with the buffer at zero means the stream simply starved.
         */
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            Log.i(TAG, "playWhenReady=$playWhenReady reason=${playWhenReadyReasonName(reason)}${bufferSuffix()}")
        }

        override fun onPlaybackStateChanged(state: Int) {
            Log.i(TAG, "state=${playbackStateName(state)}${bufferSuffix()}")
        }

        override fun onEvents(player: Player, events: Player.Events) {
            // During a book switch the controller still holds the outgoing book — ignore its
            // events so they don't clobber the optimistic new-book state.
            if (loading) return
            // Playback made progress again ⇒ clear any stale error banner.
            if (player.isPlaying) playbackFault = null
            // Only react to events that change what the UI shows. onEvents also fires for loading
            // and timeline churn several times a second, and each pushState() re-derives whole-book
            // progress and re-emits to flows that fan out across the library — this was the app's
            // heaviest CPU path. The unconditional positionSyncer.save() that used to sit here is
            // gone too: the poll loop persists on a timer, and pausing is handled just below.
            val visible = events.contains(Player.EVENT_IS_PLAYING_CHANGED) ||
                events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION) ||
                events.contains(Player.EVENT_PLAYBACK_STATE_CHANGED) ||
                events.contains(Player.EVENT_POSITION_DISCONTINUITY) ||
                events.contains(Player.EVENT_PLAYBACK_PARAMETERS_CHANGED)
            if (visible) pushState()
            // Pausing is the natural checkpoint: persist and push it out. Forced, so the sync
            // throttle can never swallow the one update another device is waiting for.
            //
            // Keyed on the intent to play, not on whether audio is coming out. `isPlaying` also
            // drops for every buffering stall, so a weak connection — the moment a round trip
            // costs most — forced a full manifest sync each time the stream hiccuped. Reaching the
            // end of the book still counts: playback stops there with the intent unchanged.
            val paused = events.contains(Player.EVENT_PLAY_WHEN_READY_CHANGED) && !player.playWhenReady
            val ended = events.contains(Player.EVENT_PLAYBACK_STATE_CHANGED) && player.playbackState == Player.STATE_ENDED
            if (paused || ended) positionSyncer.flush(force = true)
        }

        override fun onPlayerError(error: PlaybackException) {
            // Surface it so the UI can offer Retry instead of silently freezing on the last frame —
            // and say which error it is: a server error is not a lost connection.
            val fault = PlaybackFault.of(error)
            // A network or server error is one line; its stack trace says nothing the code does not,
            // and a server failing every request filled the whole diagnostics log with them. The
            // rest — a file the decoder cannot read — keeps its trace, because there it matters.
            if (fault == PlaybackFault.Other) {
                Log.w(TAG, "playback error: ${error.errorCodeName}", error)
            } else {
                Log.w(TAG, "playback error: ${error.errorCodeName} ($fault): ${error.cause?.message ?: error.message}")
            }
            playbackFault = fault
            pushState()
        }

        /**
         * A seek — persisted in the event that caused it rather than on the next poll tick, so a
         * process death right after cannot resume at the pre-seek position.
         *
         * Only [Player.DISCONTINUITY_REASON_SEEK], which is the deliberate ones and covers a manual
         * chapter skip (jumping to a chapter IS a seek). An automatic rollover is a discontinuity
         * too, and [onMediaItemTransition] persists that boundary — reacting to both here wrote the
         * same row twice at every chapter change.
         */
        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            if (loading) return
            if (savesOnDiscontinuity(reason)) positionSyncer.save()
            // "End of chapter" means the chapter the reader is in, so a jump re-reads which one.
            if (reason == Player.DISCONTINUITY_REASON_SEEK) inFileChapterEnd = null
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (loading) return
            val auto = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
            // A rebuilt playlist — the download finishing and the book reloading from local files —
            // reports a transition too, and read as a manual skip it disarmed "end of chapter"
            // mid-chapter with nobody having touched anything.
            if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) sleepTimer.onChapterTransition(auto)
            // Persist the boundary LOCALLY only. This used to push to the server on every chapter
            // change — with 5-minute chapters that was a full manifest round trip every few
            // minutes, and the radio ramp-up cost more battery than the bytes did. Pausing,
            // backgrounding and app close still push.
            //
            // Only the AUTO rollover: a manual skip arrives here too, but it is a seek and
            // [onPositionDiscontinuity] has already saved it.
            if (savesOnTransition(reason)) positionSyncer.save()
        }
    }

    /**
     * Eagerly connects to the service so a session already playing (e.g. the service kept running
     * in the background) surfaces in the docked mini-player without the user opening a book first.
     * If the reconnected controller already holds a queue but this process hasn't tracked a book
     * yet, the current book is recovered from its media id. A no-op once a book is loaded.
     */
    fun connect() {
        if (currentBookId != null) return
        scope.launch {
            switchMutex.withLock {
                if (currentBookId != null) return@withLock
                val c = try {
                    awaitController()
                } catch (e: Exception) {
                    Log.w(TAG, "eager connect failed", e)
                    return@withLock
                } ?: return@withLock
                if (currentBookId != null || c.mediaItemCount == 0) return@withLock
                val mediaId = c.currentMediaItem?.mediaId ?: return@withLock
                val bookId = audioFileDao.findBookIdForFile(mediaId) ?: return@withLock
                val playlist = playlistResolver.resolve(bookId)
                currentBookId = bookId
                currentCoverModel = playlist?.coverModel
                currentOffline = playlist?.offline ?: false
                currentDurations = audioFileDao.findForBook(bookId).associate { it.relativePath to (it.durationMs ?: 0L) }
                currentBookTotal = currentDurations.values.sum()
                pushState()
                downloadReloadWatcher.watch(
                    bookId = bookId,
                    isOffline = { currentOffline },
                    onSourceFlip = { reloadCurrentBook(bookId) },
                )
                // A restored session holds the position it was left at; the other devices may have
                // moved on since.
                scope.launch { pullAndApply("restore") }
            }
        }
    }

    /**
     * Pulls the other devices' positions and moves the loaded book to a newer one, if it is paused.
     *
     * Bounded, because it can stand between the user and Play: a server that does not answer costs
     * [timeoutMs] at most, and then playback goes ahead from where it was. Only the wait is bounded
     * — see [ResumePull.pullAndWait] for why that is the only thing that can be.
     */
    private suspend fun pullAndApply(reason: String, timeoutMs: Long = RESUME_SYNC_TIMEOUT_MS, force: Boolean = true) {
        resumePull.pullAndWait(force, timeoutMs)
        applyPositionFromElsewhere(reason)
    }

    /**
     * Moves the loaded book to the position another device saved, when a sync brought one.
     *
     * Only while not listening. Under an active listen the user's own position is the newer one and
     * its next save will say so — the other device's is then old news, and is dropped. A player
     * stopped by an error or at the end of the book is not listening, whatever `playWhenReady` says.
     * Never mid-switch.
     */
    private suspend fun applyPositionFromElsewhere(reason: String) = applyLock.withLock {
        val bookId = currentBookId ?: return@withLock
        if (bookId !in movedElsewhere) return@withLock
        val c = controller ?: return@withLock
        // Left on the list: the switch or the connection finishing is not the position being old news.
        if (loading || c.mediaItemCount == 0) return@withLock
        if (c.isListening()) {
            movedElsewhere.remove(bookId)
            return@withLock
        }
        val stored = playbackStateDao.findByBookId(bookId)
        // The book may have changed while the read was suspended; this one is then still owed.
        if (currentBookId != bookId || loading) return@withLock
        movedElsewhere.remove(bookId)
        if (stored == null || c.isListening()) return@withLock
        if (!c.seekToSaved(stored.currentMediaId, stored.positionMs)) return@withLock
        Log.i(TAG, "$reason: moving '$bookId' to where another device left it")
        positionSyncer.adopt(PositionSnapshot(bookId, stored.currentMediaId, stored.positionMs))
        pushState()
    }

    /** Loads a book and resumes from its saved position (or the start if none). */
    fun playBook(bookId: String) {
        // A Play still waiting to ask the other devices was for the book being left.
        if (bookId != currentBookId) cancelPendingResume()
        scope.launch {
            switchMutex.withLock {
                val c = try {
                    awaitController()
                } catch (e: Exception) {
                    Log.w(TAG, "cannot connect media controller", e)
                    return@withLock
                } ?: run {
                    Log.w(TAG, "media controller unavailable (timed out)")
                    return@withLock
                }
                // Reopening the already-loaded book: just refresh cross-device positions/bookmarks
                // (so they reflect other devices) and leave its queue + play state untouched.
                //
                // Outside the lock, and not forced: this runs on every way back to the player,
                // turning the phone included, and a forced round trip under the switch lock each
                // time held up whatever book was opened next for as long as the server took. The
                // throttle skips it when a sync looked moments ago; coming back to Homer, the moment
                // a newer position is likeliest, has its own forced pull.
                if (currentBookId == bookId && c.mediaItemCount > 0) {
                    scope.launch { pullAndApply("reopen", force = false) }
                    return@withLock
                }

                // Persist the outgoing book's position before we leave it. Switches are serialized
                // by switchMutex, so currentBookId still points at the truly-outgoing book here.
                positionSyncer.persist()

                val playlist = playlistResolver.resolve(bookId) ?: return@withLock

                // Switch to the new book: halt the outgoing one and flip the UI immediately —
                // before the (possibly slow) sync + queue load — so the player never lingers on
                // the previous book. `loading` shields the optimistic state from the listener;
                // try/finally guarantees it clears even if a DAO read in between throws.
                loading = true
                try {
                    playbackFault = null    // a fresh book starts without the previous one's error
                    c.stop()                 // halt outgoing audio; leaves the player IDLE so the new
                    c.playWhenReady = false  // queue won't auto-buffer or auto-play
                    currentBookId = bookId
                    currentCoverModel = playlist.coverModel
                    currentOffline = playlist.offline
                    currentDurations = audioFileDao.findForBook(bookId).associate { it.relativePath to (it.durationMs ?: 0L) }
                    currentBookTotal = currentDurations.values.sum()
                    val saved = playbackStateDao.findByBookId(bookId)
                    val startIndex = saved
                        ?.let { s -> playlist.items.indexOfFirst { it.mediaId == s.currentMediaId } }
                        ?.takeIf { it >= 0 } ?: 0
                    val savedPos = saved?.positionMs ?: 0L
                    val before = (0 until startIndex).sumOf { currentDurations[playlist.items[it].mediaId] ?: 0L }
                    // Load the new queue NOW (at the locally-saved position), before the possibly-slow
                    // cross-device pull — otherwise the previous book's queue lingers in the controller
                    // and a play tap would resume IT for a few seconds. Not prepared/played.
                    c.setMediaItems(playlist.items)
                    c.seekTo(startIndex, savedPos)
                    playlist.items.getOrNull(startIndex)?.mediaId?.let { positionSyncer.adopt(PositionSnapshot(bookId, it, savedPos)) }
                    _state.value = PlaybackUiState(
                        isConnected = true,
                        bookId = bookId,
                        bookTitle = playlist.bookTitle,
                        chapterTitle = playlist.items.getOrNull(startIndex)?.mediaMetadata?.title?.toString().orEmpty(),
                        chapterIndex = startIndex,
                        chapterCount = playlist.items.size,
                        positionMs = savedPos,
                        durationMs = currentDurations[playlist.items.getOrNull(startIndex)?.mediaId] ?: 0L,
                        bookElapsedMs = before + savedPos,
                        bookTotalMs = currentBookTotal,
                        playbackSpeed = _state.value.playbackSpeed,
                        sleepRemainingMs = sleepTimer.remainingMs(),
                        sleepEndOfChapter = sleepTimer.endOfChapter,
                        coverModel = playlist.coverModel,
                    )
                } finally {
                    loading = false
                }
                pushState()
                // A play tap that arrived mid-switch was deferred; honour it now the queue is B's.
                if (pendingPlay) { pendingPlay = false; startPlayback() }
                // Per-file duration total (headless probe; reads headers, no main playback).
                durationEnricher.enrich(bookId)
                watchDurations(bookId)
                // Watch for download-status flips only after the playlist is loaded, so the reload
                // can't race the initial setMediaItems.
                downloadReloadWatcher.watch(
                    bookId = bookId,
                    isOffline = { currentOffline },
                    onSourceFlip = { reloadCurrentBook(bookId) },
                )

                // In the background, pull a possibly-newer cross-device position and apply it — but
                // only if the user hasn't started playing yet, so it never yanks an active listen.
                scope.launch {
                    resumePull.pullAndWait(force = false, RESUME_SYNC_TIMEOUT_MS)
                    if (currentBookId != bookId) return@launch
                    val resumed = playbackStateDao.findByBookId(bookId) ?: return@launch
                    val cc = controller ?: return@launch
                    if (cc.playbackState == Player.STATE_IDLE && !cc.isPlaying) {
                        val index = playlist.items.indexOfFirst { it.mediaId == resumed.currentMediaId }
                        cc.seekTo(if (index >= 0) index else 0, resumed.positionMs)
                        playlist.items.getOrNull(index.coerceAtLeast(0))?.mediaId?.let {
                            positionSyncer.adopt(PositionSnapshot(bookId, it, resumed.positionMs))
                        }
                        pushState()
                    }
                }
            }
        }
    }

    /**
     * Rebuilds [forBook]'s playlist from the latest source, keeping chapter + position.
     *
     * Under [switchMutex], and only if [forBook] is still the book loaded. It took neither, and the
     * outgoing book's download watcher stays alive until the incoming one replaces it — AFTER the
     * switch has loaded the new queue. So a download finishing mid-switch fired a reload that read
     * the NEW book id and seeked it to the OLD book's chapter and position, as a second writer on
     * the queue concurrently with the switch.
     */
    private suspend fun reloadCurrentBook(forBook: String) = switchMutex.withLock {
        val c = controller ?: return@withLock
        if (c.mediaItemCount == 0) return@withLock // nothing loaded yet — playBook is still setting up
        val bookId = currentBookId?.takeIf { it == forBook } ?: return@withLock
        val playlist = playlistResolver.resolve(bookId) ?: return@withLock
        currentOffline = playlist.offline
        currentCoverModel = playlist.coverModel
        val index = c.currentMediaItemIndex
        val position = c.currentPosition.coerceAtLeast(0L)
        val wasPlaying = c.isPlaying
        // If the book was only loaded (never played), keep it that way — a source swap must
        // not start streaming on its own.
        val wasPrepared = c.playbackState != Player.STATE_IDLE
        c.setMediaItems(playlist.items)
        c.seekTo(index, position)
        if (wasPrepared) {
            c.prepare()
            if (wasPlaying) c.play()
        }
        pushState()
    }

    /**
     * Stops playback and forgets the queue.
     *
     * For signing out, where the library the queue points at is about to be deleted. Clearing
     * [currentBookId] is what actually ends it: the mini-player hides on a null book, and
     * [positionSnapshot] returns null, so [PositionSyncer] stops writing positions for a book the
     * database is about to forget.
     *
     * On this class's own scope, not the caller's — sign-out tears down the screen that asked. The
     * job is returned so sign-out can wait for it: the last position is written on the way out, and
     * written after the library is cleared it would be a row for a book nobody has — carried into
     * the next account's progress by its first sync.
     */
    fun stop(): Job {
        cancelPendingResume()
        return scope.launch {
            switchMutex.withLock {
                cancelFade()
                sleepTimer.cancel()
                // Saved while the book is still loaded. The pause below asks for a save too, but that
                // one runs after the queue is cleared and the book forgotten, finds nothing loaded,
                // and saves nothing — so stopping lost everything since the last periodic save.
                if (currentBookId != null) positionSyncer.persist()
                controller?.let { c ->
                    c.pause()
                    c.clearMediaItems()
                    c.stop()
                }
                currentBookId = null
                currentCoverModel = null
                currentOffline = false
                currentDurations = emptyMap()
                currentBookTotal = 0L
                durationsWatch?.cancel()
                loading = false
                pendingPlay = false
                pushState()
            }
        }
    }

    fun playPause() {
        val c = controller ?: return
        // Any manual transport input ends a sleep fade: otherwise the ramp keeps running and
        // pauses the user again seconds after they pressed play.
        cancelFade()
        if (c.isPlaying) {
            c.pause()
            return
        }
        // A book switch is still loading the new queue — defer so we don't start the previous
        // book's leftover queue. [playBook] runs the deferred play once the queue is B's.
        if (loading) {
            pendingPlay = true
            return
        }
        // Pressed again while asking: play now. The answer is a few seconds at most, but a second
        // press says the wait is already too long.
        if (resumeJob?.isActive == true) {
            cancelPendingResume()
            startPlayback()
            return
        }
        // Back after a while: ask the other devices first, so a book continued elsewhere resumes
        // there instead of here — and its old position here never gets saved over the newer one.
        if (resumePull.due()) {
            val pressedFor = currentBookId
            resumeJob = scope.launch {
                pullAndApply("resume", ResumePull.WAIT_MS)
                // Only for the book it was pressed for, and not into a switch: the press was not for
                // whatever has been opened since, and a book opened is not a book started.
                if (currentBookId != pressedFor || loading) return@launch
                startPlayback()
            }
            return
        }
        startPlayback()
    }

    private fun cancelPendingResume() {
        resumeJob?.cancel()
        resumeJob = null
    }

    private fun startPlayback() {
        val c = controller ?: return
        // How far back to step so the listener re-hears some context, and the answer depends on
        // how long they have been away.
        //
        // Returning to a book — the app closed since, or something else played in between — is a
        // different situation from resuming one paused a minute ago: the scene is gone, not just
        // the sentence. So a return uses its own amount, and takes the LARGER of the two rather
        // than replacing one with the other, so a return can never rewind less than an ordinary
        // resume would.
        //
        // Both are skipped on a brand-new start (position ~0, clamped by seekBy anyway).
        val returning = currentBookId != null && currentBookId != lastPlayedBookId
        val rewindMs = if (returning) maxOf(rewindOnReturnMs, autoRewindMs) else autoRewindMs
        if (rewindMs > 0L && c.currentPosition > 0L) {
            if (returning && rewindOnReturnMs > 0L) {
                Log.i(TAG, "returning to '$currentBookId': rewinding ${rewindMs / 1000}s")
            }
            seekBy(-rewindMs)
        }
        // Claimed here rather than in playBook: this is the moment a book actually starts, and
        // loading one without playing it is not a return to it.
        lastPlayedBookId = currentBookId
        // Download-on-play: keep the book offline as it plays (it streams meanwhile; the download
        // watcher swaps to local files once complete). Per-book override wins over the global.
        currentBookId?.let(::maybeAutoDownload)
        // First play after loading: prepare (which begins buffering/streaming) then play.
        if (c.playbackState == Player.STATE_IDLE) c.prepare()
        c.play()
    }

    /** Kicks a background download for [bookId] if the effective play-mode wants it and it isn't
     *  already downloaded or in flight. */
    private fun maybeAutoDownload(bookId: String) {
        scope.launch {
            val enabled = bookOverrideDao.findById(bookId)?.downloadOnPlay ?: downloadOnPlayGlobal
            if (!enabled) return@launch
            val status = downloadDao.findByBookId(bookId)?.status
            // Only start if never downloaded or a prior attempt failed; leave done/in-flight/paused.
            if (status == null || status == DownloadStatus.FAILED) downloadManager.download(bookId)
        }
    }

    /** Re-prepares the current media after a playback error (e.g. a connection was restored). */
    fun retry() {
        val c = controller ?: return
        // A Retry is somebody asking again on purpose: a sign-in refused earlier gets one more try
        // instead of being answered from memory.
        signInGuard.forgetRefusals()
        playbackFault = null
        c.prepare()
        c.play()
        pushState()
    }

    fun seekTo(positionMs: Long) {
        val c = controller ?: return
        c.seekTo(positionMs)
        pushState()
    }

    /**
     * Relative seek by [deltaMs] (negative = back), ACROSS chapter boundaries.
     *
     * ## It used to stop at the edge of the file it was in
     *
     * A multi-file book is one media item per file, and a seek clamped to the current one. Thirty
     * seconds back, ten seconds into a chapter, went to the chapter's start and stopped — losing
     * the twenty seconds you were actually reaching for, which are the twenty at the END of the
     * chapter before. That is not a skip-back; it is a jump-to-top wearing a skip-back's glyph.
     *
     * So the leftover travels. The delta is walked chapter by chapter until it fits, and what
     * remains lands as an offset into the chapter it lands in.
     *
     * ## And only as far as it can actually see
     *
     * Crossing needs to know how long the neighbouring chapter is. The prepared player knows only
     * about the one it is in, so the answer comes from the measured durations this class already
     * holds — the same ones the scrubber falls back to before playback prepares. An UNMEASURED
     * neighbour stops the walk rather than being guessed at: clamping at this chapter's edge is the
     * old behaviour and is merely unhelpful, where treating an unknown length as zero would sail
     * through it to the start of the book.
     *
     * ## It pushes the new position itself
     *
     * The state is otherwise re-derived on a player event, or by the position loop — and the loop
     * only ticks while something is PLAYING. So a seek on a book that was opened and not yet
     * started had nothing to report it: the controller moved and the screen did not, which reads
     * exactly like a button that does nothing.
     */
    fun seekBy(deltaMs: Long) {
        val c = controller ?: return
        // Nothing loaded, nothing to move — and nothing to walk, which is where this used to crash.
        if (c.mediaItemCount == 0) return
        val landing = seekTarget(
            index = c.currentMediaItemIndex,
            positionMs = c.currentPosition,
            deltaMs = deltaMs,
            chapterCount = c.mediaItemCount,
        ) { durationOf(c, it) }
        c.seekTo(landing.index, landing.positionMs)
        pushState()
    }

    /**
     * How long chapter [index] runs — the ONE answer both the scrubber and the skip buttons use.
     *
     * The player's own answer for the chapter it is in, because that one is exact once prepared;
     * the measured value for every other, because a prepared player knows nothing about them and an
     * unprepared one knows nothing at all. Zero means "not measured", which every caller has to
     * treat as "cannot cross this". It was written twice, once here and once in [pushState], and the
     * two had already started to differ in what they did with an empty queue.
     */
    private fun durationOf(c: MediaController, index: Int): Long {
        // Out of range answers "unknown" rather than throwing. An empty queue is a real state — the
        // gap between connecting and a playlist landing, or a book whose files could not be
        // resolved — and `getMediaItemAt` on it is an IndexOutOfBoundsException, which took the
        // app down from a skip button.
        if (index !in 0 until c.mediaItemCount) return 0L
        if (index == c.currentMediaItemIndex) c.duration.takeIf { it > 0 }?.let { return it }
        return currentDurations[c.getMediaItemAt(index).mediaId] ?: 0L
    }

    fun nextChapter() {
        controller?.let {
            if (it.hasNextMediaItem()) {
                it.seekToNextMediaItem()
                pushState()
            }
        }
    }

    fun previousChapter() {
        controller?.let {
            if (it.hasPreviousMediaItem()) {
                it.seekToPreviousMediaItem()
                pushState()
            }
        }
    }

    /** Sets playback speed and remembers it as the global default. */
    fun setSpeed(speed: Float) {
        controller?.setPlaybackSpeed(speed)
        scope.launch { playbackSettings.setSpeed(speed) }
    }

    /** Toggles silence-trimming on the service's player (custom command) and persists it. */
    fun setSkipSilence(enabled: Boolean) {
        controller?.sendCustomCommand(
            PlaybackCommands.SET_SKIP_SILENCE,
            Bundle().apply { putBoolean(PlaybackCommands.KEY_ENABLED, enabled) },
        )
        scope.launch { playbackSettings.setSkipSilence(enabled) }
    }

    /** Sets the volume override (reduced/normal/increased) on the service's player and persists it. */
    fun setVolumeMode(mode: String) {
        controller?.sendCustomCommand(
            PlaybackCommands.SET_VOLUME_MODE,
            Bundle().apply { putString(PlaybackCommands.KEY_VOLUME_MODE, mode) },
        )
        scope.launch { playbackSettings.setVolumeMode(mode) }
    }

    fun startSleepTimer(durationMs: Long) {
        scope.launch {
            playbackSettings.setSleepLastDurationMs(durationMs)
            maybePlayForSleepTimer()
            // Read BEFORE arming, so the accelerometer is never registered for a reader who has the
            // feature off. It used to be registered for every countdown, and there was no off.
            sleepTimer.startCountdown(
                durationMs = durationMs,
                armShake = playbackSettings.sleepExtend.first() != SLEEP_EXTEND_OFF,
            )
        }
    }

    /**
     * Picks playback back up after a shake caught a timer that had just run out.
     *
     * The fade-out owns the volume, and by this point it has finished and restored it — but a shake
     * landing DURING the fade would otherwise resume into a ramp still counting down to a pause.
     * [cancelFade] is what makes the two safe to overlap: it stops the ramp, drops the job and puts
     * the volume back, which is all three of the things a half-finished fade leaves wrong.
     */
    private fun resumeAfterSleep() {
        cancelFade()
        controller?.play()
        pushState()
    }

    fun startSleepTimerEndOfChapter() {
        sleepTimer.startEndOfChapter()
        watchInFileChapterEnd()
        maybePlayForSleepTimer()
    }

    private var durationsWatch: Job? = null

    /**
     * Keeps the loaded book's per-file lengths current while it is open.
     *
     * They were read once, when the book loaded — and the probe that measures them is started right
     * after, so on a first open the scrubber's book length, time left and chapter starts stayed at
     * "unknown" for as long as the book stayed loaded, although the measurements had landed seconds
     * later.
     */
    private fun watchDurations(bookId: String) {
        durationsWatch?.cancel()
        durationsWatch = scope.launch {
            audioFileDao.observeForBook(bookId).collect { files ->
                if (currentBookId != bookId || loading) return@collect
                val fresh = files.associate { it.relativePath to (it.durationMs ?: 0L) }
                if (fresh == currentDurations) return@collect
                currentDurations = fresh
                currentBookTotal = fresh.values.sum()
                pushState()
            }
        }
    }

    /** Where the chapter being listened to ends inside the file; null = work it out on the next tick. */
    private var inFileChapterEnd: Long? = null
    private var inFileChapterWatch: Job? = null

    /**
     * "End of chapter" for a book whose chapters are marks inside ONE file.
     *
     * The timer otherwise waits for the player to move to the next media item, and in a single-file
     * book that never happens until the book is over — so the option was offered, showed as armed,
     * and played on to the last chapter. Embedded marks and hand-made cuts exist only for single-file
     * books, so a book that has them is exactly the case the transition never covers; a multi-file
     * book has none and keeps the transition.
     */
    private fun watchInFileChapterEnd() {
        inFileChapterWatch?.cancel()
        inFileChapterEnd = null
        val bookId = currentBookId ?: return
        inFileChapterWatch = scope.launch {
            val marks = chapterDao.findForBook(bookId).map { it.startMs }.sorted()
            if (marks.size < 2) return@launch
            while (sleepTimer.endOfChapter && currentBookId == bookId) {
                val c = controller ?: break
                val position = c.currentPosition
                // A small margin, so arming right on a boundary counts the chapter just begun.
                val end = inFileChapterEnd
                    ?: marks.firstOrNull { it > position + CHAPTER_EDGE_MS }?.also { inFileChapterEnd = it }
                if (end != null && position >= end) {
                    // Exactly what a rollover into the next file does: fade, pause, disarm.
                    sleepTimer.onChapterTransition(auto = true)
                    break
                }
                delay(CHAPTER_WATCH_TICK_MS)
            }
        }
    }

    /**
     * Starts playback when a timer is armed against a paused book, if the reader asked for that.
     *
     * Guarded on not-already-playing, which is the ordinary case and must stay a no-op: arming a
     * timer mid-chapter would otherwise run the rewind and step backwards for no reason.
     * [cancelFade] first, because a timer armed DURING a fade-out — the reader catching it as it
     * goes quiet — would otherwise resume into a ramp still counting down to a pause.
     */
    private fun maybePlayForSleepTimer() {
        if (!playOnSleepTimer) return
        val c = controller ?: return
        if (c.isPlaying) return
        cancelFade()
        startPlayback()
    }

    fun cancelSleepTimer() = sleepTimer.cancel()

    /**
     * Ramps the volume down over the configured seconds, then pauses (0 = pause abruptly).
     *
     * Tracked so it can be cancelled: if the user hits play during the fade, an unowned ramp would
     * keep going and force-pause them a moment later — with the volume left part-way down. The
     * `finally` puts the volume back however the ramp ends, cancellation included.
     *
     * The ramp is RELATIVE to where the volume already is. It used to run from 1.0 down, which on a
     * reduced-volume setting jumped the audio up to full for the first step before fading it — the
     * one moment in the app where getting louder is the opposite of what was asked for.
     */
    private fun fadeOutAndPause() {
        val c = controller ?: return
        fadeJob?.cancel()
        fadeJob = scope.launch {
            val fadeMs = playbackSettings.sleepFadeOutSeconds.first() * 1000L
            if (fadeMs <= 0L) {
                c.pause()
                return@launch
            }
            // The base volume the mode asks for — NOT `c.volume`. Cancelling the previous fade is
            // cooperative: its `finally` has not run yet when this line executes, so the controller
            // may still be sitting at a half-faded level and this ramp would start from there.
            val from = VolumeMode.playerVolume(playbackSettings.volumeMode.first())
            val steps = 20
            val stepMs = (fadeMs / steps).coerceAtLeast(10L)
            try {
                for (i in steps - 1 downTo 0) {
                    c.volume = from * i / steps
                    delay(stepMs)
                }
                c.pause()
            } finally {
                restoreVolume()
            }
        }
    }

    /**
     * Puts the volume back where the user's setting says it belongs, by re-applying the mode rather
     * than by writing a number.
     *
     * It wrote `1f` before, which is only right for one of the three settings. Combined with
     * [cancelFade] running on every play, that meant a reduced or boosted volume was reset to full
     * the moment playback started — the setting stayed selected on screen and did nothing, which is
     * the worst of the available outcomes.
     */
    private fun restoreVolume() {
        scope.launch {
            val mode = playbackSettings.volumeMode.first()
            controller?.sendCustomCommand(
                PlaybackCommands.SET_VOLUME_MODE,
                Bundle().apply { putString(PlaybackCommands.KEY_VOLUME_MODE, mode) },
            )
        }
    }

    /**
     * Cancels an in-flight sleep fade — any manual transport input.
     *
     * Cancelling the job runs its `finally`, which is what restores the volume; there is nothing to
     * do here beyond that. It used to restore unconditionally, so the common case — no fade running
     * at all, somebody simply pressing play — wrote the volume to full for no reason.
     */
    private fun cancelFade() {
        fadeJob?.cancel()
        fadeJob = null
    }

    /**
     * Applies the user's shake-to-extend preference to whatever the timer is doing.
     *
     * The guard was `!isCountingDown` — written when the detector ran FOR the life of a countdown,
     * and exactly inverted once it moved to the window after one fires. `job` is null by then, so
     * every shake was returning here and the whole feature was unreachable while looking armed.
     *
     * Both states now, because both are moments a shake means something: catching a timer that has
     * just run out (the usual one), and adding to one still running (which nothing currently
     * triggers, but which `extendBy` still handles).
     */
    private fun extendSleepByPreference() {
        if (!sleepTimer.awaitingShake && !sleepTimer.isCountingDown) return
        scope.launch {
            when (val mode = playbackSettings.sleepExtend.first()) {
                // Checked even though the sensor is not armed when off: `else` below falls back to
                // fifteen minutes for anything it does not recognise, so "off" reaching it would
                // have extended by a quarter of an hour — the exact opposite of what it says.
                SLEEP_EXTEND_OFF -> Unit
                "chapter" -> {
                    sleepTimer.startEndOfChapter()
                    watchInFileChapterEnd()
                    resumeAfterSleep()
                }
                "previous" -> {
                    val last = playbackSettings.sleepLastDurationMs.first()
                    sleepTimer.extendBy(if (last > 0L) last else DEFAULT_EXTEND_MS, resume = true)
                }
                else -> sleepTimer.extendBy((mode.toLongOrNull() ?: 15L) * 60_000L, resume = true)
            }
        }
    }

    /** Saves a bookmark at the current chapter + position of the playing book. */
    /**
     * Marks the current position.
     *
     * @param kind [BookmarkKind.NOTE] for a private mark, [BookmarkKind.CUT] for a chapter boundary.
     *   A cut is a claim about the book rather than about the listener, so it also goes out with the
     *   metadata corrections and becomes everybody's chapter list — which is why it publishes and a
     *   note does not.
     */
    fun addBookmark(kind: String = BookmarkKind.NOTE) {
        val c = controller ?: return
        val bookId = currentBookId ?: return
        val mediaId = c.currentMediaItem?.mediaId ?: return
        val chapterTitle = c.mediaMetadata.title?.toString().orEmpty()
        val position = c.currentPosition.coerceAtLeast(0L)
        scope.launch {
            val now = System.currentTimeMillis()
            bookmarkDao.insert(
                BookmarkEntity(
                    bookId = bookId,
                    mediaId = mediaId,
                    chapterTitle = chapterTitle,
                    positionMs = position,
                    label = null,
                    createdAt = now,
                    kind = kind,
                ),
            )
            if (kind == BookmarkKind.CUT) {
                // A cut changes the book's chapter list, so it belongs in the shared index — and
                // only there; the personal manifest carries notes. Coalesced the same way a title
                // edit is: cutting a book is a burst of cuts, not one.
                libraryIndex.publishEdits()
            } else {
                bookmarkMetaDao.upsert(BookmarkMetaEntity(bookId, now))
                homerSync.sync(force = true)
            }
        }
    }

    /** Deletes a bookmark and syncs the change out, to wherever that kind of mark travels. */
    fun deleteBookmark(id: Long, bookId: String) {
        scope.launch {
            val wasCut = bookmarkDao.kindOf(id) == BookmarkKind.CUT
            bookmarkDao.deleteById(id)
            val now = System.currentTimeMillis()
            if (wasCut) {
                // A published correction is stamped by its newest cut, so removing one never made
                // it newer: the shared copy kept the cut, and every pull handed it back. Moving the
                // correction clock is what makes the shorter chapter list the newer claim.
                val existing = bookOverrideDao.findById(bookId)
                bookOverrideDao.upsert(
                    (existing ?: BookOverrideEntity(bookId, title = null, author = null, series = null, seriesIndex = null, hidden = false, updatedAt = 0L))
                        .copy(correctedAt = now),
                )
                libraryIndex.publishEdits()
            } else {
                bookmarkMetaDao.upsert(BookmarkMetaEntity(bookId, now))
                homerSync.sync(force = true)
            }
        }
    }

    /**
     * "Mark as completed": resets a book's saved progress to the very start so it drops off the
     * Currently-listening shelf and reopens fresh. Writes position 0 at the first chapter with a fresh
     * timestamp (so the reset wins cross-device via last-write-wins) and syncs. If it's the
     * currently-loaded book, the controller is paused and rewound first so the position poll can't
     * immediately re-save the old spot.
     */
    fun resetProgress(bookId: String) {
        scope.launch {
            val firstMediaId = audioFileDao.findForBook(bookId).firstOrNull()?.relativePath ?: return@launch
            if (currentBookId == bookId) controller?.let { it.pause(); it.seekTo(0, 0L) }
            playbackStateDao.upsert(PlaybackStateEntity(bookId, firstMediaId, 0L, System.currentTimeMillis()))
            if (currentBookId == bookId) pushState()
            localMirror.export()
            homerSync.sync(force = true)
        }
    }

    /** Jumps to the start of a chapter (media item) by index — multi-file chapter navigation. */
    fun jumpToChapterItem(index: Int) {
        val c = controller ?: return
        if (index in 0 until c.mediaItemCount) c.seekTo(index, 0)
    }

    /** Seeks the current playlist to a bookmark's chapter + position. */
    fun jumpToBookmark(mediaId: String, positionMs: Long) {
        val c = controller ?: return
        val index = (0 until c.mediaItemCount).firstOrNull { c.getMediaItemAt(it).mediaId == mediaId }
            ?: return
        c.seekTo(index, positionMs)
    }

    /**
     * Connects (or reuses) the [MediaController]. Time-boxed: if [PlaybackService] was killed
     * during a long idle and the async connect never completes, this returns null instead of
     * suspending the caller forever (which would leave transport controls dead). The pending
     * connect future is cancelled on timeout via [suspendCancellableCoroutine]'s cancellation.
     */
    // SessionToken(Context, ComponentName) is @UnstableApi in Media3 — accepted deliberately, as
    // it is the documented way to reach a MediaSessionService that is not yet running.
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private suspend fun awaitController(): MediaController? {
        controller?.let { return it }
        return withTimeoutOrNull(CONTROLLER_CONNECT_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
            val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
            val future = MediaController.Builder(context, token)
                .setListener(object : MediaController.Listener {
                    override fun onDisconnected(controller: MediaController) {
                        // Session/service went away — drop the stale controller so the position
                        // loop stops and the next playBook reconnects fresh. Release it as well:
                        // dropping the reference alone leaks its binder connection and listener.
                        if (this@PlaybackConnection.controller === controller) {
                            this@PlaybackConnection.controller = null
                        }
                        controller.removeListener(listener)
                        runCatching { controller.release() }
                    }
                })
                .buildAsync()
            cont.invokeOnCancellation { future.cancel(true) }
            future.addListener({
                try {
                    val c = future.get()
                    controller = c
                    c.addListener(listener)
                    // Apply the persisted global speed to this session.
                    scope.launch { c.setPlaybackSpeed(playbackSettings.speed.first()) }
                    startPositionUpdates(c)
                    pushState()
                    cont.resume(c)
                } catch (e: Exception) {
                    Log.w(TAG, "media controller connect failed", e)
                    if (cont.isActive) cont.resumeWithException(e)
                }
            }, ContextCompat.getMainExecutor(context))
            }
        }
    }

    /**
     * Drives the scrubber and persists the position while playing.
     *
     * Deliberately frugal: it ticks once a second (the UI shows whole seconds), falls back to a
     * slow heartbeat when nothing is playing — it used to wake twice a second for the entire
     * process lifetime, including hours of paused or idle time — and only re-derives UI state when
     * something is actually collecting it, so backgrounded listening with the screen off does no
     * per-tick work at all. The old ~5-minute manifest push from this loop is gone; the network is
     * touched on real events (pause, background, app close, user actions) instead of on a timer.
     */
    private fun startPositionUpdates(c: MediaController) {
        scope.launch {
            var tick = 0
            // Loop only while THIS controller is the active one: if it's replaced by a reconnect,
            // this loop ends instead of running in parallel with the new controller's loop.
            while (controller === c) {
                val playing = !loading && c.isPlaying
                if (playing) {
                    if (_state.subscriptionCount.value > 0) pushState()
                    if (++tick % SAVE_EVERY_TICKS == 0) positionSyncer.save() // local only
                }
                delay(if (playing) POSITION_POLL_MS else IDLE_POLL_MS)
            }
        }
    }

    /** The current playback position, or null when nothing is loaded — used by [PositionSyncer]. */
    private fun positionSnapshot(): PositionSnapshot? {
        val c = controller ?: return null
        val bookId = currentBookId ?: return null
        val mediaId = c.currentMediaItem?.mediaId ?: return null
        return PositionSnapshot(bookId, mediaId, c.currentPosition.coerceAtLeast(0L))
    }

    private fun pushState() {
        val c = controller ?: run {
            _state.value = PlaybackUiState(isConnected = false)
            return
        }
        val metadata = c.mediaMetadata
        val position = c.currentPosition.coerceAtLeast(0L)
        // Whole-book progress from measured chapter durations: sum of chapters before the current
        // one + the current position; total is the sum over all chapters (0 while unmeasured).
        var before = 0L
        for (i in 0 until c.currentMediaItemIndex) {
            before += currentDurations[c.getMediaItemAt(i).mediaId] ?: 0L
        }
        val bookTotal = currentBookTotal
        _state.value = PlaybackUiState(
            isConnected = true,
            isPlaying = c.isPlaying,
            bookId = currentBookId,
            bookTitle = metadata.albumTitle?.toString().orEmpty(),
            chapterTitle = metadata.title?.toString().orEmpty(),
            chapterIndex = c.currentMediaItemIndex,
            chapterCount = c.mediaItemCount,
            positionMs = position,
            // Before playback prepares the player, c.duration is unknown — fall back to the
            // measured chapter duration so the scrubber shows real progress on a resumed book.
            durationMs = durationOf(c, c.currentMediaItemIndex),
            bookElapsedMs = before + position,
            bookTotalMs = bookTotal,
            playbackSpeed = c.playbackParameters.speed,
            sleepRemainingMs = sleepTimer.remainingMs(),
            sleepEndOfChapter = sleepTimer.endOfChapter,
            coverModel = currentCoverModel,
            artworkData = if (currentCoverModel == null) metadata.artworkData?.let(::ArtworkBytes) else null,
            fault = playbackFault,
        )
    }

    private companion object {
        const val TAG = "HomerPlay"

        private fun playbackStateName(state: Int) = when (state) {
            Player.STATE_IDLE -> "IDLE"
            Player.STATE_BUFFERING -> "BUFFERING"
            Player.STATE_READY -> "READY"
            Player.STATE_ENDED -> "ENDED"
            else -> "state$state"
        }

        private fun playWhenReadyReasonName(reason: Int) = when (reason) {
            Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST -> "USER_REQUEST"
            Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS -> "AUDIO_FOCUS_LOSS"
            Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY -> "AUDIO_BECOMING_NOISY"
            Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE -> "REMOTE"
            Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM -> "END_OF_MEDIA_ITEM"
            else -> "reason$reason"
        }
        const val RESUME_SYNC_TIMEOUT_MS = 5_000L
        const val CONTROLLER_CONNECT_TIMEOUT_MS = 10_000L

        /** Scrubber cadence while playing — the UI only shows whole seconds. */
        const val POSITION_POLL_MS = 1_000L

        /** Heartbeat while paused/idle: just enough to notice the controller went away. */
        const val IDLE_POLL_MS = 5_000L

        /** Persist the position locally about every 15s of playback. */
        const val SAVE_EVERY_TICKS = 15
        const val DEFAULT_EXTEND_MS = 15 * 60_000L

        /** How often "end of chapter" looks at the position in a single-file book. */
        const val CHAPTER_WATCH_TICK_MS = 250L

        /** A mark this close ahead of the position is the chapter just begun, not the next one. */
        const val CHAPTER_EDGE_MS = 500L
    }
}
