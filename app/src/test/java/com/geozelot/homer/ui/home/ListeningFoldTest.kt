package com.geozelot.homer.ui.home

import androidx.compose.runtime.saveable.SaverScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The listening panel's fold rules.
 *
 * These exist because the first version of this logic lived in a nested-scroll callback, read
 * correctly, compiled, and did not work on a device — and nothing could be asserted about it without
 * one. Every rule the panel is supposed to obey is a test.
 */
class ListeningFoldTest {

    private val foldTravel = 100f
    private val pullTravel = 200f

    /** One finger-drag delta. Positive travels back towards the top of the list. */
    private fun ListeningFold.drag(dy: Float, atTop: Boolean = true) =
        onScroll(dy, atTop = atTop, foldTravel = foldTravel, pullTravel = pullTravel)

    private fun assertOpen(expected: Float, fold: ListeningFold, message: String? = null) =
        assertEquals(message, expected, fold.fraction, 0.0001f)

    // ── where it starts ──────────────────────────────────────────────────────────────────────

    @Test
    fun `it starts fully open`() {
        val fold = ListeningFold()
        assertOpen(1f, fold)
        assertTrue(fold.expanded)
    }

    // ── folding follows the finger ──────────────────────────────────────────────────────────

    @Test
    fun `travel into the library folds it in proportion`() {
        val fold = ListeningFold()
        fold.drag(-30f)
        assertOpen(0.7f, fold)
        assertFalse("part-way is not open", fold.expanded)
        fold.drag(-40f, atTop = false)
        assertOpen(0.3f, fold)
    }

    @Test
    fun `it folds anywhere in the list, and no further than folded`() {
        val fold = ListeningFold()
        fold.drag(-500f, atTop = false)
        assertOpen(0f, fold)
    }

    // ── opening: only a pull against the top ─────────────────────────────────────────────────

    @Test
    fun `a pull at the top opens it by how far it pulls`() {
        val fold = ListeningFold(0f)
        fold.drag(50f)
        assertOpen(0.25f, fold)
        fold.drag(50f)
        assertOpen(0.5f, fold, "and stays there — nothing snaps")
    }

    @Test
    fun `a pull opens it no further than fully`() {
        val fold = ListeningFold(0.9f)
        fold.drag(500f)
        assertOpen(1f, fold)
        assertTrue(fold.expanded)
    }

    @Test
    fun `scrolling home is not itself a pull`() {
        val fold = ListeningFold()
        fold.drag(-100f)
        repeat(10) { fold.drag(200f, atTop = false) }
        assertOpen(0f, fold, "2000 of scrolling home must not open it")
    }

    @Test
    fun `travel before reaching the top does not count, travel after it does`() {
        val fold = ListeningFold(0f)
        fold.drag(60f, atTop = false)
        fold.drag(20f, atTop = true)
        assertOpen(0.1f, fold)
    }

    @Test
    fun `a pull and a fold in one gesture net out`() {
        val fold = ListeningFold(0f)
        fold.drag(100f)
        fold.drag(-25f)
        assertOpen(0.25f, fold)
    }

    // ── the composable's animations ──────────────────────────────────────────────────────────

    @Test
    fun `settling sets it outright, within bounds`() {
        val fold = ListeningFold(0.4f)
        fold.settle(1f)
        assertTrue(fold.expanded)
        fold.settle(-1f)
        assertOpen(0f, fold)
    }

    @Test
    fun `an animation landing a hair short of open counts as open`() {
        val fold = ListeningFold()
        fold.settle(0.9995f)
        assertTrue(fold.expanded)
    }

    // ── what survives a rotation ─────────────────────────────────────────────────────────────

    @Test
    fun `how far open it was is saved`() {
        val fold = ListeningFold()
        fold.drag(-45f)
        val saved = with(ListeningFold.Saver) { SaverScope { true }.save(fold) }!!
        val restored = ListeningFold.Saver.restore(saved)!!
        assertOpen(0.55f, restored)
        restored.drag(90f)
        assertOpen(1f, restored)
    }
}
