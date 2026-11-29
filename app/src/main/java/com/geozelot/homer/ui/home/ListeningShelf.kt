package com.geozelot.homer.ui.home

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.offset
import androidx.compose.ui.unit.sp
import com.geozelot.homer.R
import com.geozelot.homer.ui.formatCompactDuration
import com.geozelot.homer.ui.theme.Amber
import com.geozelot.homer.ui.theme.Line
import com.geozelot.homer.ui.theme.Muted
import com.geozelot.homer.ui.theme.Parchment
import com.geozelot.homer.ui.theme.Surface0
import com.geozelot.homer.ui.theme.Surface2
import kotlin.math.roundToInt

// ── Currently-listening shelf ─────────────────────────────────────────────────────────

/**
 * The Currently-listening shelf, pinned above the library list.
 *
 * It opens and folds continuously, following the finger: [fraction] is how far open it is, 0 to 1,
 * and every size in it — the covers, the gaps between them, the title and time-left lines fading in
 * under them — is drawn from that number. **When** it moves is all in [ListeningFold], which is a
 * plain object with tests; this composable only draws a fraction and reports taps.
 *
 * [fraction] is a function, not a value, and is read only in layout and drawing. It changes on every
 * frame of a drag, and read in composition it would recompose the whole strip at that rate; read
 * here, a drag costs a re-layout and nothing more. [expanded] — fully open — is the one thing that
 * changes what is composed, and it changes twice a gesture at most.
 *
 * **Short of fully open, the whole panel is one button that opens it.** Nothing inside is tappable
 * then, so the covers are part of the target rather than dead space beside the header, and a cover
 * half its size can never open a book the reader could not yet identify from it. Fully open, the
 * panel itself is not clickable: the covers open books, and there is no manual fold for a tap to do.
 *
 * All of which is subordinate to the search-dismiss gesture the caller hands in. While the box is
 * open EVERY tap on this panel closes it and does nothing else, because that is the rule for the
 * screen's chrome and a panel that quietly opened instead would be the one place a tap meant
 * something different. Handed in as a [modifier] and applied outside the clickables, so it consumes
 * on the Initial pass before either of them is offered the gesture.
 *
 * [rowState] is hoisted by the caller so the horizontal position survives both the fold and
 * scrolling the library.
 */
@Composable
internal fun ListeningShelf(
    books: List<BookListItem>,
    fraction: () -> Float,
    expanded: Boolean,
    onExpand: () -> Unit,
    rowState: LazyListState,
    onOpen: (String) -> Unit,
    actions: BookActions,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        // A grid cover, exactly: the cell less the card's inset either side. Derived from the grid's
        // own arithmetic rather than a literal, so the two cannot drift apart when its padding or
        // column count changes. Fully open, the covers up here stand over the covers below.
        val coverWidth = gridCellWidth(maxWidth) - GridCardInset * 2

        Column(
            modifier = Modifier
                .fillMaxWidth()
                // A flat, quiet surface, and the exact tone the band's wash starts from, so the
                // whole pinned block reads as one raised region rather than two tinted strips
                // that happen to sit together.
                .background(Surface0)
                .then(if (expanded) Modifier else Modifier.clickable(onClick = onExpand)),
        ) {
            // The header is a LABEL, and carries no glyph at all. There is no manual fold, so a
            // chevron would advertise an action that does not exist.
            Row(modifier = Modifier.fillMaxWidth().padding(horizontal = LibraryGridPadding)) {
                Box(modifier = Modifier.weight(1f)) {
                    SectionLabelRow(
                        pluralStringResource(R.plurals.home_section_listening, books.size, books.size),
                        topPadding = 8.dp,
                        bottomPadding = 2.dp,
                        // Small, unlike the library header below it. That one titles the list being
                        // scrolled; this titles a strip that is deliberately not the subject.
                        large = false,
                    )
                }
            }
            LazyRow(
                state = rowState,
                // The gaps are each card's own margins (see [listeningMargins]), so they can follow
                // the fraction in layout. This is the outer edge less half a gap, so the first card
                // lands where the grid's first cover does.
                contentPadding = PaddingValues(horizontal = LibraryGridPadding - LibraryGridSpacing / 2),
                modifier = Modifier.fillMaxWidth(),
            ) {
                items(books, key = { "cont:${it.id}" }) { book ->
                    ListeningCard(book, coverWidth, fraction, expanded, onOpen, actions)
                }
            }
        }
    }
}

/**
 * One book on the listening shelf, at any point between folded and open.
 *
 * Folded, it is a cover at a list row's size with its progress under it. Open, it is a grid cover
 * with its title and time left. Between, it is both on the way: the cover grows, the gaps widen, the
 * two lines of text unroll and fade in under it.
 *
 * Single-line title and meta on purpose. The panel is pinned, so every line an item adds is a line
 * of library pushed out of view for as long as it stays open — and a fixed line count keeps every
 * card exactly the same height, which is what stops the strip going ragged when one title is long.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ListeningCard(
    book: BookListItem,
    coverWidth: Dp,
    fraction: () -> Float,
    expanded: Boolean,
    onOpen: (String) -> Unit,
    actions: BookActions,
) {
    var menuOpen by remember { mutableStateOf(false) }
    Box(modifier = Modifier.listeningMargins(fraction)) {
        Column(
            modifier = Modifier
                .listeningWidth(coverWidth, fraction)
                .then(
                    if (expanded) {
                        Modifier.combinedClickable(
                            onClick = { onOpen(book.id) },
                            onLongClick = { menuOpen = true },
                        )
                    } else {
                        // Not clickable — the panel is — but still named, or the folded strip is a
                        // row of unlabelled images to a screen reader.
                        Modifier.semantics { contentDescription = book.title }
                    },
                ),
        ) {
            ScaledCover(book, coverWidth, fraction)
            ProgressBar(
                fraction = book.progress ?: 0f,
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            )
            // Folded, the text is still composed — rolled up to nothing, faded out — and the folded
            // panel is one button that reads out everything inside it. A screen reader announced
            // each book's title twice and its time left, none of it on screen. Hidden is hidden.
            Column(
                modifier = Modifier
                    .unrolling(fraction)
                    .then(if (expanded) Modifier else Modifier.clearAndSetSemantics { }),
            ) {
                Text(
                    book.title,
                    color = Parchment,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    lineHeight = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 4.dp),
                )
                // The time left is what this shelf is FOR — it is the "where was I" panel — so it
                // wins the one remaining line. The author only stands in when there is no position.
                val timeLeftMs = book.timeLeftMs
                val meta = when {
                    timeLeftMs == null -> book.shownAuthor ?: stringResource(R.string.unknown_author)
                    timeLeftMs <= 0 -> stringResource(R.string.status_finished)
                    else -> stringResource(R.string.time_left, formatCompactDuration(timeLeftMs))
                }
                Text(
                    text = meta,
                    color = Muted,
                    fontSize = 10.sp,
                    lineHeight = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 1.dp),
                )
            }
        }
        if (expanded) BookMenu(book, menuOpen, actions) { menuOpen = false }
    }
}

/**
 * The cover, laid out ONCE at its full open size and drawn scaled to wherever the fold has it.
 *
 * Laid out at the shown size instead, the image would be requested at whatever size the panel had
 * when it first appeared — a folded panel's 46dp — and then stretched, blurred, to three times that
 * as it opened. Scaling on the GPU also keeps a drag to a re-layout: the image itself never changes.
 * The corner and the hairline scale with it, which is the right way round — a smaller card, smaller
 * corners.
 */
@Composable
private fun ScaledCover(book: BookListItem, coverWidth: Dp, fraction: () -> Float) {
    Box(
        modifier = Modifier.layout { measurable, _ ->
            val full = coverWidth.roundToPx()
            val placeable = measurable.measure(Constraints.fixed(full, full))
            val shown = lerp(ListeningFoldedCover, coverWidth, fraction()).roundToPx().coerceAtLeast(1)
            val scale = shown / full.toFloat()
            layout(shown, shown) {
                placeable.placeWithLayer(0, 0) {
                    scaleX = scale
                    scaleY = scale
                    transformOrigin = TransformOrigin(0f, 0f)
                }
            }
        },
    ) {
        CoverArt(
            model = book.coverModel,
            modifier = Modifier
                .fillMaxSize()
                .clip(RoundedCornerShape(10.dp))
                .border(1.dp, Line, RoundedCornerShape(10.dp)),
        )
    }
}

/** A card's width: a list row's cover folded, a grid cover open. */
private fun Modifier.listeningWidth(coverWidth: Dp, fraction: () -> Float) = layout { measurable, constraints ->
    val width = lerp(ListeningFoldedCover, coverWidth, fraction()).roundToPx()
    val placeable = measurable.measure(
        Constraints(minWidth = width, maxWidth = width, minHeight = 0, maxHeight = constraints.maxHeight),
    )
    layout(width, placeable.height) { placeable.place(0, 0) }
}

/**
 * Half a gap either side of a card, and a little air above and below.
 *
 * Folded, the gap is the list row's spacing. Open, it is the grid's cell inset either side as well,
 * which is what puts each cover over the cover of the grid column under it.
 */
private fun Modifier.listeningMargins(fraction: () -> Float) = layout { measurable, constraints ->
    val t = fraction()
    val side = (LibraryGridSpacing / 2 + GridCardInset * t).roundToPx()
    val vertical = lerp(4.dp, 6.dp, t).roundToPx()
    val placeable = measurable.measure(constraints.offset(-2 * side, -2 * vertical))
    layout(placeable.width + 2 * side, placeable.height + 2 * vertical) { placeable.place(side, vertical) }
}

/**
 * The text under a cover, rolled up while folded: its height and its opacity both follow the fold,
 * the opacity a little behind, so the lines are already most of the way out when they start to show.
 */
private fun Modifier.unrolling(fraction: () -> Float) = this
    .graphicsLayer { alpha = textShown(fraction()) }
    .clipToBounds()
    .layout { measurable, constraints ->
        val placeable = measurable.measure(constraints)
        layout(placeable.width, (placeable.height * fraction()).roundToInt()) { placeable.place(0, 0) }
    }

/** How visible the text is at [fraction]: nothing for the first third of the way, then all of it. */
private fun textShown(fraction: Float): Float = ((fraction - 0.35f) / 0.65f).coerceIn(0f, 1f)

/**
 * How far a finger travels INTO the library to fold the panel all the way. Short, so it is out of the
 * way within the first flick of a scroll.
 */
internal val ListeningFoldTravel = 96.dp

/**
 * How far a pull against the top of the library opens it all the way. Longer than the fold, because
 * opening is the deliberate direction: a couple of pixels of stray travel at the top barely move it.
 */
internal val ListeningPullTravel = 160.dp

/** The folded cover, at exactly the size [BookListRow] draws its own. */
private val ListeningFoldedCover = 46.dp

@Composable
internal fun ProgressBar(fraction: Float, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .height(4.dp)
            .clip(RoundedCornerShape(3.dp))
            .background(Surface2),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(fraction.coerceIn(0f, 1f))
                .height(4.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(Amber),
        )
    }
}
