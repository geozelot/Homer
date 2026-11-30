package com.geozelot.homer.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DownloadDone
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.geozelot.homer.R
import com.geozelot.homer.ui.components.HomerIcons
import com.geozelot.homer.ui.theme.Parchment
import com.geozelot.homer.ui.theme.Studio

/**
 * The furniture that sits ON a cover: small translucent areas carrying one fact each.
 *
 * A cover is the largest thing on a library card and the only part of it with room to spare, so the
 * facts that used to need a line of text underneath — is it downloaded, how long is it, how many
 * volumes — are drawn into its corners instead. That buys the text block below back for the title.
 *
 * Each area is **cut to an edge of the cover**: two of its sides are the cover's own edges, and the
 * side facing into the artwork is slanted. A plain rectangle floating in a corner reads as a sticker
 * dropped on top of the picture; one that runs off the edge reads as part of the card. The slant is
 * what keeps it from looking like a crop bar — it gives the area a direction, away from the corner
 * it is anchored to.
 *
 * Everything here is deliberately monochrome on a dark scrim: the cover underneath is already
 * carrying colour, and a second palette on top of it competes. Meaning is carried by the glyph.
 */

/** Which edge-corner an area is cut to. */
internal enum class CoverCorner {
    TOP_START,
    TOP_END,
    BOTTOM_START,
    BOTTOM_END,
    ;

    /** Whether this corner hangs from the cover's top edge or stands on its bottom one. */
    internal val atTop: Boolean get() = this == TOP_START || this == TOP_END

    /** Whether the slanted side faces left — true when the badge is anchored to the right edge. */
    internal val slantsLeft: Boolean get() = this == TOP_END || this == BOTTOM_END
}

/**
 * How large a piece of cover furniture is.
 *
 * A size, not a `compact` flag: the top corners of a grid card carry the two facts somebody reads at
 * arm's length and were the ones asked to grow; the bottom corner carries a duration and was
 * explicitly left where it was.
 *
 * A list row's 46dp cover carries ONE: whether the book is on this device, in [SMALL]. Two of them —
 * the number as well — took a third of the cover, so the number stays beside the row's menu
 * (`RowMarks`). The offline mark came back here because out there it shared that slot with the
 * number and with a shelf's kind mark, and the marks changed places from row to row.
 */
internal enum class BadgeSize(
    val glyph: Dp,
    val text: TextUnit,
    val lineHeight: TextUnit,
    /** Breathing room on the un-slanted side. */
    val flatPad: Dp,
    /** Clearance for the diagonal, which eats into the box as it crosses. */
    val slantPad: Dp,
    val verticalPad: Dp,
    val gap: Dp,
    /** How far the slanted inner edge leans, as a fraction of the area's height. */
    val slant: Float,
) {
    /** The top corners of a grid card. */
    LARGE(17.dp, 13.5.sp, 16.sp, 9.dp, 15.dp, 5.dp, 4.dp, 0.55f),

    /** The bottom corner of a grid card — a duration, and no glyph to make legible. */
    MEDIUM(15.dp, 12.sp, 14.sp, 8.dp, 13.dp, 4.dp, 4.dp, 0.55f),

    /**
     * A list row's cover, which has room for one glyph in one corner and nothing else.
     *
     * The glyph is drawn at 14dp, not the 11dp it started at: the tick sits inside its icon's own
     * margins, and at 11dp it came out a few pixels wide — barely there on a high-density screen.
     * The padding is trimmed to match, so the larger mark takes hardly more of the cover.
     */
    SMALL(14.dp, 10.sp, 12.sp, 3.dp, 7.dp, 1.dp, 2.dp, 0.55f),
}

/** The scrim behind cover furniture: dark enough to read on any artwork, light enough to see through. */
private val BadgeScrim = Studio.copy(alpha = 0.78f)

/**
 * A quadrilateral with two sides on the cover's edges and one slanted side facing the artwork.
 *
 * **The long edge always lies along the cover's border.** A badge hanging from the top edge is
 * widest at the top and tapers downward; one standing on the bottom edge is widest at the bottom and
 * tapers upward. Get that backwards and the shape reads as peeling away from the edge it is supposed
 * to be part of — which is what the top-right and bottom-right ones were doing, both tapering the
 * wrong way because the geometry was written per corner by hand instead of derived from it.
 *
 * The slant then leans away from the corner it anchors to: leftward for a badge on the right edge,
 * rightward for one on the left.
 */
private fun cutShape(corner: CoverCorner, lean: Float): Shape = GenericShape { size, _ ->
    val slant = size.height * lean
    val w = size.width
    val h = size.height
    // The inset is on the edge OPPOSITE the border the badge hangs from, on the slanted side.
    if (corner.atTop) {
        // Full width along the top; the bottom edge is pulled in on the slanted side.
        moveTo(0f, 0f)
        lineTo(w, 0f)
        lineTo(if (corner.slantsLeft) w else w - slant, h)
        lineTo(if (corner.slantsLeft) slant else 0f, h)
    } else {
        // Full width along the bottom; the top edge is pulled in on the slanted side.
        moveTo(if (corner.slantsLeft) slant else 0f, 0f)
        lineTo(if (corner.slantsLeft) w else w - slant, 0f)
        lineTo(w, h)
        lineTo(0f, h)
    }
    close()
}

/**
 * One area of cover furniture.
 *
 * [content] is laid out in a row and is expected to be an icon, a short string, or both. Nothing
 * here is announced to a screen reader: the card that owns the cover already reads out its title and
 * its state, and a handful of extra nodes in the middle of the artwork only interrupt that.
 */
@Composable
internal fun CoverBadge(
    corner: CoverCorner,
    modifier: Modifier = Modifier,
    size: BadgeSize = BadgeSize.MEDIUM,
    content: @Composable () -> Unit,
) {
    Box(
        modifier = modifier
            .clip(cutShape(corner, size.slant))
            .background(BadgeScrim)
            // Asymmetric on purpose. The slanted side eats into the box as it crosses, so content
            // set the same distance from both sides collides with the diagonal on one of them —
            // which is what had the duration touching its own edge, since the bottom-right badge
            // was getting no slant allowance at all. Derived from where the slant IS rather than
            // listed per corner.
            .padding(
                start = if (corner.slantsLeft) size.slantPad else size.flatPad,
                end = if (corner.slantsLeft) size.flatPad else size.slantPad,
                top = size.verticalPad,
                bottom = size.verticalPad,
            ),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(size.gap),
        ) {
            content()
        }
    }
}

/**
 * A glyph sized for cover furniture.
 *
 * Everything is [Parchment] — the same tone the interface's own headings and primary text use.
 * Colour-coding the offline mark green made it the loudest thing on a cover that is already carrying
 * artwork, and the corners read as one set of markings rather than a traffic light now that they
 * share a tint.
 */
@Composable
internal fun BadgeIcon(icon: ImageVector, size: BadgeSize, tint: Color = Parchment, override: Dp? = null) {
    Icon(
        icon,
        contentDescription = null,
        tint = tint,
        modifier = Modifier.size(override ?: size.glyph),
    )
}

/** A short string sized for cover furniture — a duration, a volume count, an index. */
@Composable
internal fun BadgeText(text: String, size: BadgeSize, color: Color = Parchment) {
    Text(
        text,
        color = color,
        fontSize = size.text,
        fontWeight = FontWeight.SemiBold,
        // Set explicitly, because Material's own body styles carry a 24sp line height and a Text
        // overriding only fontSize is laid out in a 24dp line box whatever size the letters are.
        lineHeight = size.lineHeight,
    )
}

/**
 * "Downloaded".
 *
 * A tick over a bar — `DownloadDone`: the bar of the menu's download arrow, with the arrow replaced
 * by the tick that says it has happened.
 *
 * It was the plain download arrow for a while, to match the menu items that put a book here. On a
 * cover that read as the command rather than the state — "download this", on a book that already
 * was — which is the misreading the tick was there to prevent in the first place. The menu keeps the
 * arrow, because there it IS the command; the cover says the result.
 */
@Composable
internal fun OfflineBadge(
    corner: CoverCorner,
    modifier: Modifier = Modifier,
    count: String? = null,
    size: BadgeSize = BadgeSize.LARGE,
) {
    CoverBadge(corner, modifier, size) {
        BadgeIcon(Icons.Filled.DownloadDone, size)
        count?.let { BadgeText(it, size) }
    }
}

/**
 * That this card is a SHELF rather than a book, and — where there is room — how many books are on it.
 *
 * ## One mark for a series and for a collection
 *
 * It was two marks, then one, and is two again — and the difference is what the marks are made OF.
 *
 * The first pair was a shelf of books and an open book: two pictures whose distinction lived in
 * detail that had already dissolved at this size, and one of which read as a single book being
 * read, the opposite of what a shelf badge claims. So it collapsed to [HomerIcons.Spines] for both,
 * on the grounds that the question a badge answers is "one thing or several", which both kinds
 * answer the same way.
 *
 * The pair here is not a second attempt at pictures. A series is a bracket holding a book; a
 * collection is a bracket holding a bracket holding a book. The distinction is structural — one
 * nesting level against two — so it survives on silhouette, which is the only thing that does
 * survive at 13dp. What a picture could not carry, a shape can.
 *
 * Drawn by Homer rather than taken from the Material set. The first pair shipped as
 * `CollectionsBookmark` on the strength of the name matching the description of the reviewed mark,
 * and that icon is a different shape — so what was on the device was never what was approved. See
 * [HomerIcons].
 */
@Composable
internal fun ShelfBadge(
    isCollection: Boolean,
    modifier: Modifier = Modifier,
    count: Int? = null,
    corner: CoverCorner = CoverCorner.TOP_START,
    size: BadgeSize = BadgeSize.LARGE,
) {
    CoverBadge(corner, modifier, size) {
        BadgeIcon(if (isCollection) HomerIcons.CollectionShelf else HomerIcons.SeriesShelf, size)
        count?.let { BadgeText(it.toString(), size) }
    }
}

/**
 * Where one book sits in the thing it belongs to — "#3" of its series, or of its collection.
 *
 * WHICH number is not decided here — see `volumeIndexFor`, which answers it from how the library is
 * currently arranged. The corner never says which of the two it is showing, and does not try to:
 * the shelf a book is sitting on is the context that answers that, and when there is no such shelf
 * there is no number worth showing.
 *
 * Draws nothing when there is nothing to draw, rather than a bare "#" or a zero — a badge that
 * appears on every cover to say nothing is worse than no badge.
 */
@Composable
internal fun VolumeIndexBadge(
    /** Which number to show, or null to draw nothing — see `volumeIndexFor`. */
    index: Int?,
    modifier: Modifier = Modifier,
    corner: CoverCorner = CoverCorner.TOP_START,
    size: BadgeSize = BadgeSize.LARGE,
) {
    if (index == null) return
    // A "#", not a glyph. The book/shelf icons said WHICH of the two numbers this is, at the cost of
    // the corner reading as an icon with a number stuck to it rather than as a number — and the
    // distinction was never the question being asked here. "#3" is what a volume number looks like.
    CoverBadge(corner, modifier, size) { BadgeText("#$index", size) }
}

/**
 * The overflow menu on a cover: a floating disc, inset from the corner.
 *
 * Not one of the cut corner panels, and not the bare glyph either — both were tried. The panel made
 * a control look like a third label in a row of labels, in the corner a reader is meant to reach for
 * rather than scan. The bare glyph fixed that and lost the other half of what the panel was doing:
 * a scrim, without which three light dots vanish into light artwork.
 *
 * A disc keeps the scrim and drops the panel's meaning. The corner areas are anchored to the cover's
 * edges — that is what makes them read as part of the card's furniture — so a shape that floats
 * clear of the edge is legible as something else: a control sitting ON the artwork rather than a
 * label cut into it.
 */
@Composable
internal fun CoverMenuButton(modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        // The inset is the whole difference between floating and anchored. Applied outside the
        // circle so the shape keeps its own clean edge and the gap is real space, not padding the
        // scrim paints over.
        //
        // The TAP is taken out here rather than on the disc, which makes the target the disc plus
        // its inset — 38dp instead of 28 — for a control that is otherwise a small circle floating
        // on a cover that opens the book when missed. Clipped to a circle first, so the ripple is a
        // disc concentric with the visible one rather than a square appearing around it.
        modifier = modifier
            .clip(CircleShape)
            .clickable(onClick = onClick)
            .padding(5.dp),
    ) {
        Box(
            modifier = Modifier
                .size(CoverMenuDisc)
                .clip(CircleShape)
                .background(BadgeScrim),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Filled.MoreVert,
                // Named like every other ⋮ in the app. Silent, a screen reader announced the grid's
                // only per-book menu as an unlabelled button on every cover.
                contentDescription = stringResource(R.string.action_more),
                tint = Parchment,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

/**
 * The disc's diameter.
 *
 * Under the 48dp guideline, deliberately: a grid cell is about 100dp across and a compliant target
 * in its corner would cover a quarter of the artwork. Long-pressing the card opens the same menu,
 * so the disc is the shortcut and not the only way in — the same trade the footer button made when
 * it was 32dp wide, for the same reason.
 */
private val CoverMenuDisc = 28.dp

/** How long a book or a whole shelf runs. */
@Composable
internal fun DurationBadge(
    text: String,
    modifier: Modifier = Modifier,
    corner: CoverCorner = CoverCorner.BOTTOM_END,
    size: BadgeSize = BadgeSize.MEDIUM,
) {
    CoverBadge(corner, modifier, size) { BadgeText(text, size) }
}
