package com.geozelot.homer.ui.settings

import android.text.format.DateUtils
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.geozelot.homer.R
import com.geozelot.homer.data.library.IndexPass
import com.geozelot.homer.data.library.LibraryIndexManager
import com.geozelot.homer.data.library.LibraryStanding
import com.geozelot.homer.data.library.Restriction
import com.geozelot.homer.data.library.ScanState
import com.geozelot.homer.data.library.scanProgressLine
import com.geozelot.homer.data.net.ServerAnswers
import com.geozelot.homer.data.sync.facet.CrawlSummary
import com.geozelot.homer.data.sync.facet.IndexActivity
import com.geozelot.homer.ui.components.ConfirmDialog
import com.geozelot.homer.ui.components.HomerTextButton
import com.geozelot.homer.ui.components.SettingsActionPadding
import com.geozelot.homer.ui.components.SettingsDivider
import com.geozelot.homer.ui.components.SettingsExplanation
import com.geozelot.homer.ui.components.SettingsNavRow
import com.geozelot.homer.ui.components.SettingsRow
import com.geozelot.homer.ui.components.SettingsSectionHeader
import com.geozelot.homer.ui.components.SettingsSwitchRow
import com.geozelot.homer.ui.components.rememberActionWidth
import com.geozelot.homer.ui.home.HomeViewModel
import com.geozelot.homer.ui.home.WorklistBook
import com.geozelot.homer.ui.theme.Amber
import com.geozelot.homer.ui.theme.Faint
import com.geozelot.homer.ui.theme.Muted
import com.geozelot.homer.ui.theme.Parchment
import kotlinx.coroutines.delay

/**
 * Upkeep: what Homer has managed to read about the library, and the two ways to make it read again.
 *
 * Split out of the Library page, which had grown to cover two different subjects — where the books
 * come from (now Sync) and what has been read about them (here). The seam is real: the first is
 * something you set once, the second is something you come back to.
 *
 * A device that only READS the shared index gets the stated version instead of the actionable one.
 * Its crawl, measure and correction passes are refused in LibraryIndexManager, so offering the
 * buttons was offering four controls that silently did nothing — and the gaps are still worth
 * naming, because a shelf with 40 art-less books is not broken, it is waiting for whoever maintains
 * the index.
 */
@Composable
fun LibraryUpkeepScreen(
    viewModel: HomeViewModel,
    onOpenTemplates: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bookCount by viewModel.bookCount.collectAsStateWithLifecycle()
    val scanState by viewModel.scanState.collectAsStateWithLifecycle()
    val showHidden by viewModel.showHidden.collectAsStateWithLifecycle()
    val standing by viewModel.standing.collectAsStateWithLifecycle()
    val readsOnly by viewModel.readsSharedIndex.collectAsStateWithLifecycle()
    val queued by viewModel.indexQueued.collectAsStateWithLifecycle()
    val indexActive by viewModel.indexActive.collectAsStateWithLifecycle()
    val indexProgress by viewModel.indexProgress.collectAsStateWithLifecycle()
    val indexWaiting by viewModel.indexWaiting.collectAsStateWithLifecycle()
    val indexActivity by viewModel.indexActivity.collectAsStateWithLifecycle()
    val wifiOnly by viewModel.wifiOnlyDownloads.collectAsStateWithLifecycle()
    val unmeasured by viewModel.unmeasuredCount.collectAsStateWithLifecycle()
    val chapterless by viewModel.chapterlessCount.collectAsStateWithLifecycle()
    val serverTrouble by viewModel.serverTrouble.collectAsStateWithLifecycle()
    val artless by viewModel.artlessCount.collectAsStateWithLifecycle()
    val corrections by viewModel.correctionCount.collectAsStateWithLifecycle()
    val unpublished by viewModel.unpublishedCorrections.collectAsStateWithLifecycle()
    val lastScannedAt by viewModel.lastScannedAt.collectAsStateWithLifecycle()
    val lastFullCrawl by viewModel.lastFullCrawl.collectAsStateWithLifecycle()
    val onlineCovers by viewModel.onlineCoverLookup.collectAsStateWithLifecycle()
    val maintains by viewModel.maintainsLibrary.collectAsStateWithLifecycle()

    val hidden by viewModel.hiddenBooks.collectAsStateWithLifecycle()
    val undetected by viewModel.undetectedBooks.collectAsStateWithLifecycle()

    var showHiddenList by remember { mutableStateOf(false) }
    var showUndetected by remember { mutableStateOf(false) }
    var confirmRebuild by remember { mutableStateOf(false) }
    var confirmRecheck by remember { mutableStateOf(false) }

    // Re-reads the clock so "scanned 12 minutes ago" keeps counting while the screen stays open.
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(30_000)
            now = System.currentTimeMillis()
        }
    }

    SettingsScaffold(
        title = stringResource(R.string.set_upkeep_title),
        onBack = onBack,
        modifier = modifier,
        // Under the title, because it qualifies every count on the page rather than belonging to any
        // one group: until a full crawl has run, a book removed on the server is kept rather than
        // pruned. It used to sit at the very bottom, under the last action, where it read as a
        // footnote to Sync.
        status = crawlStatus(lastFullCrawl, now),
    ) {
        SettingsSectionHeader(stringResource(R.string.lib_section_contents))

        if (readsOnly) {
            SettingsExplanation(stringResource(R.string.lib_contents_reader_lead))
            ReaderContents(
                bookCount = bookCount,
                artless = artless,
                unmeasured = unmeasured,
                reading = indexActivity == IndexActivity.READING,
                onRefresh = viewModel::syncLibrary,
            )
        } else {
            SettingsExplanation(stringResource(R.string.lib_contents_lead))

            // TWO rows, where there were four. Scan and Sync are the two things that happen to a
            // library, and the four passes underneath them are an implementation of those two —
            // asking somebody to run a crawl, then covers, then lengths, in that order, was asking
            // them to hold a model of the pass queue in order to keep their own shelf up to date.
            //
            // Nothing was removed: the three passes Scan drives report their progress into its one
            // row, and asking for any of them alone is still possible further down the page.
            ScanRow(
                queued = queued,
                progress = indexProgress,
                scanState = scanState,
                serverTrouble = serverTrouble,
                bookCount = bookCount,
                lastScannedAt = lastScannedAt,
                now = now,
                onScan = viewModel::scan,
            )
            SettingsDivider()
            SyncRow(
                activity = indexActivity,
                count = corrections,
                unpublished = unpublished,
                standing = standing,
                onSync = viewModel::syncLibrary,
            )

            // Queued but not started: without saying so, the Wi-Fi-only rule is indistinguishable
            // from a hang — a row reads "waiting its turn" and nothing ever happens.
            if (indexWaiting) {
                Box(modifier = Modifier.fillMaxWidth().padding(top = 8.dp), contentAlignment = Alignment.Center) {
                    Text(
                        stringResource(
                            if (wifiOnly) R.string.sync_waiting_wifi else R.string.sync_waiting_network,
                        ),
                        color = Muted,
                        fontSize = 11.sp,
                        textAlign = TextAlign.Center,
                    )
                }
            }

            // One Stop for the whole queue. Every pass picks up where it stopped when it is next
            // asked for, which is why this is a plain Stop and not a pause.
            if (indexActive) {
                Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    HomerTextButton(onClick = viewModel::stopIndexing) {
                        Text(stringResource(R.string.sync_stop), color = Amber, fontSize = 13.sp)
                    }
                }
            }
        }

        // ── cover art ────────────────────────────────────────────────────────
        //
        // Here, beside the passes that fetch covers, rather than on the Library page where it sat
        // among facts about the library: it is a choice about how cover art gets MADE, which is
        // upkeep, and it only does anything on a device that maintains the library. Disabled with
        // the reason rather than hidden where it cannot act, as it was before the move.
        SettingsDivider()
        SettingsSectionHeader(stringResource(R.string.set_sync_covers_header))
        SettingsSwitchRow(
            label = stringResource(R.string.settings_online_covers),
            checked = onlineCovers,
            onCheckedChange = viewModel::setOnlineCoverLookup,
            enabled = maintains,
            description = stringResource(
                if (maintains) R.string.settings_online_covers_desc else R.string.settings_online_covers_reader,
            ),
        )

        // Not a reader's to change: a pattern rewrites what the shared index says about every
        // book, which is the maintainer's half of the split.
        if (!readsOnly) {
            SettingsDivider()
            SettingsSectionHeader(stringResource(R.string.set_upkeep_organising_header))
            SettingsNavRow(
                label = stringResource(R.string.set_templates_title),
                summary = stringResource(R.string.set_templates_summary),
                onClick = onOpenTemplates,
            )
            // Two worklists. Both are "here is what is wrong, in one place" — which beats finding
            // it by scrolling a library of three hundred and noticing.
            SettingsRow(
                label = stringResource(R.string.set_upkeep_undetected),
                summary = if (undetected.isEmpty()) {
                    stringResource(R.string.set_upkeep_undetected_none)
                } else {
                    pluralStringResource(R.plurals.set_upkeep_undetected_some, undetected.size, undetected.size)
                },
                enabled = undetected.isNotEmpty(),
                onClick = { showUndetected = true },
            )
            SettingsRow(
                label = stringResource(R.string.set_upkeep_hidden),
                summary = if (hidden.isEmpty()) {
                    stringResource(R.string.set_upkeep_hidden_none)
                } else {
                    pluralStringResource(R.plurals.set_upkeep_hidden_some, hidden.size, hidden.size)
                },
                enabled = hidden.isNotEmpty(),
                onClick = { showHiddenList = true },
            )
        }

        SettingsDivider()

        // Labelled, though it is one switch. It sits between two labelled groups, and a group that
        // is the only unlabelled thing on a page reads as an omission rather than a choice. A view
        // preference rather than an edit, which is why a reader gets it too.
        SettingsSectionHeader(stringResource(R.string.set_upkeep_view_header))
        SettingsSwitchRow(
            label = stringResource(R.string.sync_show_hidden),
            checked = showHidden,
            onCheckedChange = viewModel::setShowHidden,
        )

        // ── When something is still missing ──────────────────────────────────
        // The second tier: three ways to have another go at one thing, for when Scan has run and
        // the gap is still there. Each does something Scan does not — Scan tries the covers and
        // lengths it has never tried, so what is left to ask for is trying them WITHOUT a crawl,
        // re-arming the probes that failed, and throwing the whole answer away. None is a reader's
        // to ask for.
        if (!readsOnly) {
            SettingsDivider()
            SettingsSectionHeader(stringResource(R.string.lib_section_retry))
            SettingsRow(
                label = stringResource(R.string.lib_try_covers),
                summary = if (artless == 0) {
                    stringResource(R.string.lib_artwork_complete)
                } else {
                    stringResource(R.string.lib_artwork_missing, artless)
                },
                // `artless` is an honest gate now that the action re-arms: every book with no
                // cached art becomes a target again. It was NOT honest before — the count asks
                // `localCoverPath IS NULL` while the pass asks `... AND coverAttempted = 0`, so the
                // button was live in exactly the state where the pass had nothing to do.
                enabled = IndexPass.ARTWORK !in queued && artless > 0,
                onClick = viewModel::retryMissingCovers,
            )
            SettingsDivider()
            SettingsRow(
                label = stringResource(R.string.lib_try_lengths),
                summary = if (unmeasured == 0) {
                    stringResource(R.string.lib_lengths_complete)
                } else {
                    stringResource(R.string.lib_lengths_missing, unmeasured)
                },
                // The DEEP variant, because the shallow one already ran as part of Scan: what is
                // left to offer is re-arming the files whose probe failed, which is the only reason
                // asking a second time can change the answer.
                //
                // A file that failed has no length, so it is counted in `unmeasured`. None
                // outstanding therefore means there is nothing to re-try, and offering it anyway
                // buys a pass that reports "measuring lengths for 0 books" and does nothing.
                //
                // Unless there are books recorded as having no chapters, which the deep pass reads
                // again too. A library of M4Bs has every length from the header, so gated on lengths
                // alone this was disabled for exactly the books it now has something to do for.
                enabled = IndexPass.LENGTHS !in queued && (unmeasured > 0 || chapterless > 0),
                onClick = { confirmRecheck = true },
            )
            SettingsDivider()
            SettingsRow(
                label = stringResource(R.string.lib_rebuild),
                summary = stringResource(R.string.lib_rebuild_desc),
                enabled = IndexPass.BOOKS !in queued,
                onClick = { confirmRebuild = true },
            )
        }
    }

    if (showHiddenList) {
        WorklistDialog(
            title = stringResource(R.string.set_upkeep_hidden),
            lead = stringResource(R.string.set_upkeep_hidden_lead),
            books = hidden,
            actionLabel = stringResource(R.string.set_upkeep_unhide),
            onAction = viewModel::unhide,
            onDismiss = { showHiddenList = false },
        )
    }
    if (showUndetected) {
        WorklistDialog(
            title = stringResource(R.string.set_upkeep_undetected),
            lead = stringResource(R.string.set_upkeep_undetected_lead),
            books = undetected,
            // Nothing to do per book here: what fixes these is a pattern or an edit, and both live
            // elsewhere. The list exists so you know WHICH books to go and look at.
            actionLabel = null,
            onAction = {},
            onDismiss = { showUndetected = false },
        )
    }
    if (confirmRebuild) {
        ConfirmDialog(
            title = stringResource(R.string.set_full_rescan_confirm_title),
            body = stringResource(R.string.set_full_rescan_confirm_body),
            confirmLabel = stringResource(R.string.set_full_rescan_confirm_action),
            onConfirm = viewModel::fullScan,
            onDismiss = { confirmRebuild = false },
        )
    }
    if (confirmRecheck) {
        ConfirmDialog(
            title = stringResource(R.string.lib_recheck_confirm_title),
            body = stringResource(R.string.lib_recheck_confirm_body),
            confirmLabel = stringResource(R.string.lib_recheck_confirm_action),
            onConfirm = viewModel::remeasureBookLengths,
            onDismiss = { confirmRecheck = false },
        )
    }
}

// ── the two contents rows ────────────────────────────────────────────────────────────────────
//
// Each answers the same two questions in the same shape — how complete is this, and what would
// close the gap. Neither is disabled because the other is running: asking while something else runs
// is exactly what queues it.

/**
 * The crawl and the two passes that finish the job on what it finds, as one row.
 *
 * It reports whichever of the three is running, in the order they run, because that is what somebody
 * watching wants to know — "scanning", then "fetching covers", then "measuring". Three rows each
 * saying "waiting its turn" while one worked was three quarters of a queue's internals on a page
 * about a library.
 */
@Composable
private fun ScanRow(
    queued: Set<IndexPass>,
    progress: LibraryIndexManager.IndexProgress?,
    scanState: ScanState,
    serverTrouble: ServerAnswers.Trouble?,
    bookCount: Int,
    lastScannedAt: Long?,
    now: Long,
    onScan: () -> Unit,
) {
    val scanning = scanState as? ScanState.Scanning
    val busy = queued.any { it == IndexPass.BOOKS || it == IndexPass.ARTWORK || it == IndexPass.LENGTHS }
    PassRow(
        label = stringResource(R.string.lib_row_books),
        // Each line opens with what is happening. The row is called "Books" whatever runs, and a
        // bare "Book 3 of 120 · 5 of 6 files" under it read as more of the crawl rather than as a
        // length sweep. A pass that has started but has nothing to count yet names itself too —
        // it used to fall through to "Waiting its turn", which is what a pass NOT running says.
        summary = when {
            scanning != null -> stringResource(
                R.string.lib_scan_now_crawling,
                scanProgressLine(LocalResources.current, scanning.directoriesVisited, scanning.booksFound),
            )
            progress?.pass == IndexPass.BOOKS -> stringResource(R.string.index_notification_scanning)
            progress?.pass == IndexPass.ARTWORK -> if (progress.total > 0) {
                stringResource(R.string.lib_scan_now_covers, progress.done, progress.total)
            } else {
                stringResource(R.string.index_notification_covers)
            }
            // Files while there are files; the books after that are tag reads, and say so. Keyed on
            // files alone, a pass with 140 tags to read and no files left showed nothing but
            // "Measuring lengths" — or a finished file count — for most of its run.
            progress?.pass == IndexPass.LENGTHS -> when {
                progress.total > 0 && progress.done < progress.total -> stringResource(
                    R.string.lib_scan_now_lengths,
                    progress.books, progress.bookTotal, progress.done, progress.total,
                )
                progress.bookTotal > 0 -> stringResource(R.string.lib_scan_now_tags, progress.books, progress.bookTotal)
                else -> stringResource(R.string.index_notification_lengths)
            }
            // Said before "waiting its turn" and before the last scan: while the server fails every
            // request, the passes stop, and the honest status is why.
            serverTrouble is ServerAnswers.Trouble.ServerError ->
                stringResource(R.string.server_trouble_error, serverTrouble.code)
            serverTrouble == ServerAnswers.Trouble.Unreachable -> stringResource(R.string.server_trouble_unreachable)
            serverTrouble == ServerAnswers.Trouble.Throttled -> stringResource(R.string.server_trouble_throttled)
            serverTrouble == ServerAnswers.Trouble.SignInRefused -> stringResource(R.string.server_trouble_sign_in)
            busy -> stringResource(R.string.sync_pass_queued)
            bookCount == 0 -> stringResource(R.string.lib_books_none)
            else -> statusLine(bookCount, lastScannedAt, now)
        },
        action = stringResource(R.string.lib_action_scan),
        // A crawl is the one pass with nothing to be complete about — the folder may always have
        // changed — so its action is never withheld.
        actionEnabled = !busy,
        busy = busy,
        onAction = onScan,
    )
}

/**
 * Reading the shared index and telling it what this device knows, as one row.
 *
 * It was "Corrections", with a Publish that went live only when something was outstanding. Two
 * things were wrong with that. The row named an internal facet rather than the thing a person wants,
 * and Publish is half of an exchange — there was no way at all to ask for the OTHER half, so a
 * device whose shelf looked stale had nothing to press.
 *
 * The action is therefore always live: a sync always has something to do, because it always reads.
 * The summary still speaks about corrections, since that is the part with a count worth reporting.
 */
@Composable
private fun SyncRow(
    activity: IndexActivity,
    count: Int,
    /** Of those, the ones the shared index has not been told about. */
    unpublished: Int,
    /**
     * Where this device stands, rather than the two booleans this used to take.
     *
     * It read `libraryWritable`, which does not know about the owner's rules — so a library that
     * accepts no published edits reported them as shared, and the row said everything was fine
     * about corrections that were going nowhere.
     */
    standing: LibraryStanding,
    onSync: () -> Unit,
) {
    val counted = pluralStringResource(R.plurals.sync_books_count, count, count)
    val busy = activity != IndexActivity.IDLE
    PassRow(
        label = stringResource(R.string.lib_row_sync),
        summary = when {
            activity == IndexActivity.READING -> stringResource(R.string.home_reading_index)
            activity == IndexActivity.PUBLISHING -> stringResource(R.string.lib_index_publishing)
            !standing.usesSharedIndex -> stringResource(R.string.lib_sync_off)
            count == 0 -> stringResource(R.string.lib_corrections_none)
            // Named, where the reason is a rule rather than this device's access: "kept on this
            // device" is true of both, and only one of them is something the reader could change.
            standing.editRestriction is Restriction.EditsLocked ->
                stringResource(R.string.lib_corrections_locked, counted)
            !standing.mayPublishEdits -> stringResource(R.string.lib_corrections_local, counted)
            // Corrections publish themselves a few seconds after an edit, so "all shared" is the
            // normal resting state — and while the row could only ever say "N corrections" with a
            // live button, a working publish was indistinguishable from one silently failing.
            unpublished == 0 -> stringResource(R.string.lib_corrections_all_shared, counted)
            else -> stringResource(
                R.string.lib_corrections_pending,
                pluralStringResource(R.plurals.sync_books_count, unpublished, unpublished),
            )
        },
        action = stringResource(R.string.lib_action_sync),
        // Live even with nothing to publish, and even when sharing is off — with sharing off it is
        // the one control that tells you so, and with sharing on there is always an index to read.
        actionEnabled = !busy,
        busy = busy,
        onAction = onSync,
    )
}

/**
 * What a reader device shows instead of the Contents actions: what the index says is here, and how
 * complete it is.
 *
 * Stated rather than actionable, because none of it is this device's to change. The gaps are worth
 * naming anyway — a shelf with 40 art-less books is not broken, it is waiting for whoever maintains
 * the index, and saying so is the difference between patience and a bug report.
 */
@Composable
private fun ReaderContents(
    bookCount: Int,
    artless: Int,
    unmeasured: Int,
    reading: Boolean,
    onRefresh: () -> Unit,
) {
    val lines = listOfNotNull(
        pluralStringResource(R.plurals.sync_books_count, bookCount, bookCount),
        stringResource(R.string.lib_artwork_missing, artless).takeIf { artless > 0 },
        stringResource(R.string.lib_reader_unmeasured, unmeasured).takeIf { unmeasured > 0 },
    )
    Text(
        lines.joinToString(" · "),
        color = Muted,
        fontSize = 12.sp,
        lineHeight = 17.sp,
        modifier = Modifier.padding(vertical = 4.dp),
    )
    SettingsDivider()
    // The ONE thing a reading device can actually do here. Homer reads the index on its own when the
    // app is opened or brought forward, so this is not the only way changes arrive — but it is the
    // only way to ask, and a shelf that looks stale with nothing to press invites a force-stop.
    SettingsRow(
        label = stringResource(R.string.lib_reader_refresh),
        summary = stringResource(R.string.lib_reader_refresh_summary),
    ) {
        Box(modifier = Modifier.width(passActionWidth()), contentAlignment = Alignment.Center) {
            if (reading) {
                RowSpinner()
            } else {
                HomerTextButton(onClick = onRefresh, contentPadding = SettingsActionPadding) {
                    Text(stringResource(R.string.lib_action_refresh))
                }
            }
        }
    }
}

/**
 * One job in the queue: what it knows, and the one thing that would close the gap.
 *
 * The action is drawn to [passActionWidth] — one width shared by all four passes — with its label
 * CENTRED in it. Sized to its own word, each button was a different width at the trailing edge of
 * its row, so the four of them made a ragged column that had to be read one row at a time. Equal
 * width settles the box edges, which was the whole problem; left-anchoring the label as well made
 * the words line up at the cost of every button looking like text that had slipped.
 *
 * The spinner takes the same slot rather than replacing the button with something narrower, so
 * starting a pass no longer makes the row twitch.
 */
@Composable
private fun PassRow(
    label: String,
    summary: String,
    action: String,
    actionEnabled: Boolean,
    busy: Boolean,
    onAction: () -> Unit,
) {
    val width = passActionWidth()
    SettingsRow(label = label, summary = summary) {
        Box(modifier = Modifier.width(width), contentAlignment = Alignment.Center) {
            if (busy) {
                RowSpinner()
            } else {
                HomerTextButton(
                    onClick = onAction,
                    enabled = actionEnabled,
                    contentPadding = SettingsActionPadding,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(action)
                }
            }
        }
    }
}

/**
 * The width every row action shares — the widest of them, in whatever language is running.
 *
 * Resolved here rather than passed down from the screen so the set stays next to the rows that use
 * it: add a row with an action and its label goes in this list, or it will be the one button that
 * does not line up.
 */
@Composable
private fun passActionWidth(): Dp = rememberActionWidth(
    listOf(
        stringResource(R.string.lib_action_scan),
        stringResource(R.string.lib_action_sync),
        stringResource(R.string.lib_action_refresh),
    ),
)

/**
 * "Last full crawl 2 days ago, from Pixel 7" — or the fact that none has run.
 *
 * Worth a line of its own because it is the only thing that authorises deletion: books absent from
 * a complete crawl that post-dates them are pruned, and nothing else can prune them. Before the
 * first one, a book deleted on the server stays on the shelf for ever, which looks like a bug.
 */
@Composable
private fun crawlStatus(crawl: CrawlSummary?, now: Long): String = if (crawl == null) {
    stringResource(R.string.lib_crawl_never)
} else {
    val ago = DateUtils.getRelativeTimeSpanString(crawl.at, now, DateUtils.MINUTE_IN_MILLIS).toString()
    when {
        crawl.byThisDevice -> stringResource(R.string.lib_crawl_this_device, ago)
        crawl.deviceName != null -> stringResource(R.string.lib_crawl_named_device, ago, crawl.deviceName)
        else -> stringResource(R.string.lib_crawl_other_device, ago)
    }
}

/** "309 books · scanned 12 minutes ago" — the relative part left to the platform to localise. */
@Composable
private fun statusLine(bookCount: Int, lastScannedAt: Long?, now: Long): String {
    val books = pluralStringResource(R.plurals.sync_books_count, bookCount, bookCount)
    // `now` is ticked by the caller rather than read here: composing it would freeze the phrase at
    // whatever it said when the screen opened, which is a poor showing for the one line whose whole
    // job is saying how stale the index is.
    val when_ = lastScannedAt?.takeIf { it > 0 }?.let {
        DateUtils.getRelativeTimeSpanString(it, now, DateUtils.MINUTE_IN_MILLIS).toString()
    } ?: stringResource(R.string.sync_scanned_never)
    return stringResource(R.string.sync_status_line, books, when_)
}

@Composable
private fun RowSpinner() {
    Box(modifier = Modifier.padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(modifier = Modifier.size(18.dp), color = Amber, strokeWidth = 2.dp)
    }
}

/**
 * One of Upkeep's worklists: the books, their paths, and optionally one action each.
 *
 * The path is shown because it is what identifies a book when its metadata is the problem — for the
 * undetected list it is the only thing Homer knows, and for the hidden list it is how you tell two
 * volumes with the same title apart.
 */
@Composable
private fun WorklistDialog(
    title: String,
    lead: String,
    books: List<WorklistBook>,
    actionLabel: String?,
    onAction: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text(lead, color = Muted, fontSize = 12.sp, lineHeight = 16.sp)
                books.forEach { book ->
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(book.title, color = Parchment, fontSize = 13.sp)
                            Text(
                                book.id,
                                color = Faint,
                                fontSize = 10.sp,
                                lineHeight = 14.sp,
                                modifier = Modifier.padding(top = 1.dp),
                            )
                        }
                        actionLabel?.let { label ->
                            HomerTextButton(
                                onClick = { onAction(book.id) },
                                contentPadding = SettingsActionPadding,
                            ) { Text(label, color = Amber, fontSize = 12.sp) }
                        }
                    }
                }
            }
        },
        // The way out sits in the confirm slot, in the accent — the same place and the same colour
        // in every dialog that exists to be read. See DetailsCard for the rule.
        confirmButton = {
            HomerTextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close), color = Amber) }
        },
    )
}
