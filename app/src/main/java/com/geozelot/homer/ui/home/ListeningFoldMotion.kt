package com.geozelot.homer.ui.home

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The listening panel moving on its own, when no finger is moving it: opening fully on a tap,
 * folding when search opens, and folding the rest of the way when a fling carries the library on
 * after the finger has lifted.
 *
 * One movement at a time, and a finger always wins: the gesture calls [stop] on touch-down, so the
 * panel follows the finger from wherever an animation had got it to.
 */
internal class ListeningFoldMotion(
    private val fold: ListeningFold,
    private val scope: CoroutineScope,
) {
    private var job: Job? = null

    /** Lets go of the panel — a finger has it now. */
    fun stop() {
        job?.cancel()
        job = null
    }

    /** Moves the panel to [target] (0 folded, 1 open) over a short, eased animation. */
    fun animateTo(target: Float) {
        stop()
        job = scope.launch { settleTo(target) }
    }

    /**
     * After a finger lifted from a move into the library: if the list carries on moving — a fling —
     * the panel folds the rest of the way with it, rather than being left half-open while the library
     * flies past underneath. A drag that simply stopped leaves the panel where the finger left it.
     */
    fun foldIfFlung(grid: LazyGridState) {
        stop()
        job = scope.launch {
            // Two frames: the list starts its fling when it handles the lift, which is after this
            // gesture saw it, and a drag that ended without one has stopped scrolling by then.
            withFrameNanos { }
            withFrameNanos { }
            if (grid.isScrollInProgress) settleTo(0f)
        }
    }

    private suspend fun settleTo(target: Float) {
        if (fold.fraction == target) return
        animate(
            initialValue = fold.fraction,
            targetValue = target,
            animationSpec = tween(durationMillis = DURATION_MS, easing = FastOutSlowInEasing),
        ) { value, _ -> fold.settle(value) }
    }

    private companion object {
        const val DURATION_MS = 220
    }
}
