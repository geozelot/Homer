package com.geozelot.homer.playback

import android.os.SystemClock
import android.util.Log
import androidx.media3.common.Player
import com.geozelot.homer.data.net.awaitAtMost
import com.geozelot.homer.data.sync.HomerSyncRepository
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async

/**
 * Asking the other devices where a book is before playing it on — for every way Play gets pressed.
 *
 * Homer's own player asks before it resumes a book left paused for a while ([PlaybackConnection]),
 * and so does the service for a press that comes from anywhere else: the media notification, a
 * headset, a car ([PlaybackService]). Only the first did at first, so a book continued on another
 * device and then resumed here from the lock screen played on from the old spot, and its next save
 * overwrote the newer one everywhere.
 *
 * One pull at a time: a caller arriving while one is under way waits for that one rather than
 * starting a second round trip. Main thread only.
 */
@Singleton
class ResumePull @Inject constructor(
    private val homerSync: HomerSyncRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * When playback last stopped, on the elapsed-realtime clock. Starts at process start: a book
     * restored paused into a fresh process has been "paused" at least that long, and the first press
     * of Play from a headset an hour later must ask like any other.
     */
    private var pausedAtMs = SystemClock.elapsedRealtime()

    /** When the latest pull started; 0 for none yet. */
    private var pulledAtMs = 0L

    private var inFlight: Deferred<Unit>? = null
    private var inFlightForced = false

    /** Playback stopped — a pause, the end of a book, a switch to another one. */
    fun notePaused() {
        pausedAtMs = SystemClock.elapsedRealtime()
    }

    /**
     * Whether Play should ask first: stopped for at least [AFTER_MS], with nothing having asked since.
     * A book opened a moment ago was asked about as it opened, and asking again only delays it.
     */
    fun due(): Boolean = SystemClock.elapsedRealtime() - maxOf(pausedAtMs, pulledAtMs) >= AFTER_MS

    /** Starts a pull, or joins the one under way when that one is at least as forceful. */
    fun pull(force: Boolean): Deferred<Unit> {
        inFlight?.takeIf { it.isActive && (inFlightForced || !force) }?.let { return it }
        pulledAtMs = SystemClock.elapsedRealtime()
        inFlightForced = force
        return scope.async {
            try {
                homerSync.sync(force)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "position pull failed: ${e.javaClass.simpleName}: ${e.message}")
            }
            Unit
        }.also { inFlight = it }
    }

    /**
     * Pulls, or joins the pull under way, and waits for it at most [timeoutMs]. A pull that takes
     * longer still lands — in the database, and with whoever listens for moved positions — it just
     * no longer holds anybody up.
     */
    suspend fun pullAndWait(force: Boolean, timeoutMs: Long) {
        awaitAtMost(pull(force), timeoutMs)
    }

    companion object {
        private const val TAG = "HomerProgress"

        /** Away this long, and another device may have moved the book on: ask before playing. */
        const val AFTER_MS = 60_000L

        /** How long a press of Play waits for the answer before playing from where it is. */
        const val WAIT_MS = 3_000L

        /** A position within this of the player's own is where it already is: no seek. */
        const val TOLERANCE_MS = 2_000L
    }
}

/**
 * Whether the player is actually under way: asked to play, and neither failed nor at the end.
 *
 * `playWhenReady` alone stays true through an error and at the end of a book, while nothing plays —
 * and a position another device brought in then was thrown away as if the user were listening.
 */
internal fun Player.isListening(): Boolean =
    playWhenReady && playerError == null &&
        playbackState != Player.STATE_IDLE && playbackState != Player.STATE_ENDED

/** Moves the player to [positionMs] in the item [mediaId], unless it is there already. Whether it moved. */
internal fun Player.seekToSaved(mediaId: String, positionMs: Long): Boolean {
    val index = (0 until mediaItemCount).firstOrNull { getMediaItemAt(it).mediaId == mediaId } ?: return false
    if (index == currentMediaItemIndex && abs(currentPosition - positionMs) < ResumePull.TOLERANCE_MS) return false
    seekTo(index, positionMs)
    return true
}
