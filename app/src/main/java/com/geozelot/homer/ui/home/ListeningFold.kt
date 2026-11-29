package com.geozelot.homer.ui.home

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.setValue

/**
 * How far the Currently-listening panel is open: 0 folded, 1 fully open, and anywhere between.
 *
 * It was two states, flipped by thresholds. It follows the finger now — folding as fast as the
 * finger travels into the library, opening exactly as far as the finger pulls against the top —
 * and stays wherever the finger leaves it. Nothing snaps.
 *
 * Pulled out of the composable and made a plain object because the rules are the hard part and they
 * were unverifiable while they lived in a nested-scroll callback: the first attempt read correctly,
 * compiled, passed review, and did nothing on a device. Everything below is decided here and tested
 * in `ListeningFoldTest`; the composable forwards raw finger travel and reads [fraction].
 *
 * ## Driven by finger travel, never by where the list is
 *
 * The panel once resized itself from the list's SCROLL POSITION, and that made it unusable: a list
 * one row taller than the screen could not be scrolled to its end, because shrinking the panel gave
 * the list room, which changed the position, which grew the panel back. Travel has no such loop. A
 * finger moving into the library only ever folds it, wherever the list is; only a pull against the
 * top of the list opens it.
 *
 * The input is the RAW pointer delta before anyone has consumed anything — the mechanism that is
 * confirmed to reach this screen — and whether the list is at its own top. Nothing here depends on
 * who consumes what.
 *
 * ## The rules
 *
 *  - **It starts fully open** wherever there is room. The panel answers "where was I", which is the
 *    question somebody opening an audiobook app is most likely to have. On a viewport too short to
 *    hold it and a library at once — a landscape phone — the caller starts it folded instead.
 *  - **Finger travel into the library folds it**, in proportion: [onScroll]'s `foldTravel` folds it
 *    all the way. Anywhere in the list, every time.
 *  - **Only a pull against the top opens it**, in proportion: `pullTravel` opens it all the way.
 *    Travel while the list is still scrolling home does not count, so scrolling back up is not itself
 *    a pull.
 *  - **Momentum cannot open it**, because momentum is not finger travel and never reaches this. The
 *    composable folds the rest of the way after a fling INTO the library, which is the panel getting
 *    out of the way of a list that is already moving — never the reverse.
 *  - **A tap opens it fully, search folds it**, both animated by the composable through [settle].
 */
internal class ListeningFold(fraction: Float = 1f) {

    /** How far open the panel is, 0..1. Compose state, read in layout and drawing as it moves. */
    var fraction: Float by mutableFloatStateOf(fraction.coerceIn(0f, 1f))
        private set

    /**
     * Fully open. Only then do the covers open books; short of it, the whole panel is one button that
     * opens it, because a cover half its size is not yet one somebody can be sure they are tapping.
     */
    val expanded: Boolean get() = fraction >= FULLY_OPEN

    /**
     * The finger moved over the library.
     *
     * [deltaY] is raw pointer travel — positive when the finger moves down the glass, i.e. back
     * towards the top of the list. [atTop] is whether the list can go no further up. [foldTravel] and
     * [pullTravel] are the distances, in the same units, that take the panel all the way.
     */
    fun onScroll(deltaY: Float, atTop: Boolean, foldTravel: Float, pullTravel: Float) {
        if (deltaY < 0f) {
            fraction = (fraction + deltaY / foldTravel).coerceAtLeast(0f)
            return
        }
        // A downward move away from the top is the list scrolling home, not a pull against its end.
        if (!atTop) return
        fraction = (fraction + deltaY / pullTravel).coerceAtMost(1f)
    }

    /** Sets how far open it is outright — the composable's animations, frame by frame. */
    fun settle(value: Float) {
        fraction = value.coerceIn(0f, 1f)
    }

    companion object {
        /** Close enough to open to count as it: an animation lands on 1 through floating point. */
        const val FULLY_OPEN = 0.999f

        /** How far open it was survives a rotation; a finger on the screen does not. */
        val Saver: Saver<ListeningFold, Float> = Saver(
            save = { it.fraction },
            restore = { ListeningFold(it) },
        )
    }
}
