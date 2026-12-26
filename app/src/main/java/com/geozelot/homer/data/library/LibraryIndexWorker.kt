package com.geozelot.homer.data.library

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.geozelot.homer.R
import com.geozelot.homer.data.db.dao.BookDao
import com.geozelot.homer.data.metadata.CoverEnricher
import com.geozelot.homer.data.metadata.DurationEnricher
import com.geozelot.homer.data.settings.LibrarySettings
import com.geozelot.homer.data.sync.facet.LibraryIndexRepository
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Foreground (data-sync) worker that drains the queue of requested [IndexPass]es, so the work
 * survives the app being backgrounded or killed and shows a progress notification. It reuses
 * WorkManager's SystemForegroundService (data-sync type already declared in the manifest).
 *
 * It takes no input: the queue in [IndexPassStore] says what to do. That is what makes a pass
 * resumable — a run the system stops leaves its token behind, and WorkManager re-running the
 * worker picks up the same pass.
 */
@HiltWorker
class LibraryIndexWorker @AssistedInject constructor(
    @Assisted private val appContext: Context,
    @Assisted params: WorkerParameters,
    private val libraryRepository: LibraryRepository,
    private val coverEnricher: CoverEnricher,
    private val durationEnricher: DurationEnricher,
    private val bookDao: BookDao,
    private val libraryIndex: LibraryIndexRepository,
    private val passes: IndexPassStore,
    private val maintenance: LibraryMaintenance,
    private val ignoredFolders: IgnoredFolders,
    private val librarySettings: LibrarySettings,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        ensureChannel()
        var failed = false
        while (true) {
            val request = passes.next() ?: break
            val held = try {
                runPass(request)
            } catch (e: CancellationException) {
                // Stopped, not finished. The token stays, so the pass resumes on the next run —
                // which is what lets an hours-long sweep complete across several sittings.
                throw e
            } catch (e: Exception) {
                // Dropped rather than left queued: a pass that cannot run now would otherwise be
                // retried immediately, for ever, with nothing to show for it. The user can ask
                // again, and the log says what happened.
                Log.w(TAG, "${request.pass} pass failed", e)
                failed = true
                false
            }
            if (held) {
                // Its token stays, so the pass picks up where it stopped, and WorkManager's backoff
                // decides when to ask the server again. Dropped, it waited for somebody to ask for
                // it — and a pass stopped by a server that recovered a minute later never ran.
                Log.i(TAG, "${request.pass} pass held until the server answers again")
                return Result.retry()
            }
            passes.done(request)
        }
        return if (failed) Result.failure() else Result.success()
    }

    /**
     * One pass, start to finish.
     *
     * The order passes run in is [IndexPass]'s own; this only says what each one does. Each ends by
     * publishing the facets it could have changed, because the alternative — publishing only after
     * a crawl — meant an hour-long duration sweep shared nothing until something later triggered a
     * scan.
     *
     * Returns true when the pass stopped short because the server kept failing, and wants to run
     * again later rather than be dropped.
     */
    private suspend fun runPass(request: PassRequest): Boolean {
        // Asked again here, not only where the pass was requested. A token is durable: one queued
        // before a library was adopted survives the adoption, and the library adopted may be one
        // this device is only a reader of. Refusing at the point of request and not at the point of
        // work is the shape of every "why did it do that anyway" bug in this app.
        if (request.pass.needsMaintainer) {
            val standing = maintenance.standingNow()
            if (!standing.maintains) {
                Log.i(
                    TAG,
                    "dropping the queued ${request.pass} pass: ${standing.role}" +
                        (standing.restriction?.let { " ($it)" } ?: ""),
                )
                return false
            }
        }
        var held = false
        when (request.pass) {
            IndexPass.BOOKS -> {
                report(request.pass)
                setForegroundSafely(foregroundInfo(appContext.getString(R.string.index_notification_scanning), 0, 0))
                // Re-posted as the crawl walks, on the same throttle as the other two passes.
                //
                // Not only for the progress, though a crawl of a large library sat on a static
                // "Scanning library…" for minutes. A notification posted before the user has
                // granted POST_NOTIFICATIONS is dropped and does not appear retroactively, and on a
                // first run with a share account the crawl is enqueued in the same frame as the
                // permission dialog — so the one post above could be made while the dialog was
                // still on screen, and that crawl would then show nothing at all however long it
                // ran. Re-posting means it appears as soon as the permission lands.
                coroutineScope {
                    val progress = launch {
                        var lastNotifyMs = 0L
                        libraryRepository.scanState.collect { state ->
                            if (state !is ScanState.Scanning) return@collect
                            val now = System.currentTimeMillis()
                            if (now - lastNotifyMs < PROGRESS_NOTIFY_INTERVAL_MS) return@collect
                            lastNotifyMs = now
                            setForegroundSafely(
                                foregroundInfo(
                                    text = appContext.getString(R.string.index_notification_scanning),
                                    done = 0,
                                    total = 0,
                                    detail = scanProgressLine(
                                        appContext.resources, state.directoriesVisited, state.booksFound,
                                    ),
                                ),
                            )
                            report(request.pass, books = state.booksFound)
                        }
                    }
                    // Deep means a full crawl: every folder re-read rather than unchanged subtrees
                    // skipped on their ETag. Only a full crawl may stamp the marker that authorises
                    // another device to prune.
                    try {
                        libraryRepository.scan(incremental = !request.deep)
                    } finally {
                        progress.cancel()
                    }
                }
                publish(appContext.getString(R.string.index_notification_publishing))
            }

            IndexPass.ARTWORK -> {
                // A reader device gets the shared cache and nothing else — and a DEEP artwork pass
                // is entirely about re-creating art, so for a reader there is nothing to do at all.
                val readerOnly = !maintenance.maintainsNow()
                if (readerOnly && request.deep) {
                    Log.i(TAG, "skipping deep artwork pass: this device reads an index it cannot write")
                    return false
                }
                if (request.deep) libraryRepository.resetCoverArt()
                // Nothing to fetch: finish without ever showing a notification.
                //
                // LOGGED, because the silence was the bug. "Try missing covers" asked for this pass
                // on a library where every art-less book had already been probed, so it returned
                // here — no notification, no progress, no log line — and the only way to tell it
                // from a crash was to read the source. A pass that decides to do nothing has to say
                // so; that is the whole difference between "working as designed" and "broken".
                val pending = coverEnricher.pendingCount()
                if (pending == 0) {
                    // Two very different silences, and telling them apart matters: a library that
                    // has nothing in it yet is a pass that arrived too early, which is exactly what
                    // happened when this was asked for before the shared index had been read.
                    Log.i(
                        TAG,
                        if (bookDao.count() == 0) {
                            "no covers to fetch: there are no books yet"
                        } else {
                            "no covers to fetch: every book without art has already been probed"
                        },
                    )
                    return false
                }
                Log.i(TAG, "fetching covers for $pending book(s)${if (readerOnly) " (shared cache only)" else ""}")
                report(request.pass)
                // Throttle the notification: one update per book overran Android's ~5/s notify
                // budget on a large library, so the framework shed the updates and flooded the log
                // with "rate limit exceeded" instead of showing progress. Once a second is plenty
                // for a progress bar, and the final call always lands so it never ends mid-way.
                var lastNotifyMs = 0L
                coverEnricher.enrich(sharedOnly = readerOnly) { done, total ->
                    val now = System.currentTimeMillis()
                    if (done >= total || now - lastNotifyMs >= PROGRESS_NOTIFY_INTERVAL_MS) {
                        lastNotifyMs = now
                        setForegroundSafely(foregroundInfo(appContext.getString(R.string.index_notification_covers), done, total))
                        report(request.pass, done, total)
                    }
                }
                // Cover art lands in the shared cache, and `derived` records which books have one
                // — neither of which a reader has anything to say about.
                if (!readerOnly) publish(appContext.getString(R.string.index_notification_publishing))
            }

            IndexPass.LENGTHS -> {
                // A stored length is never discarded — a duration is a fact about bytes. Deep only
                // re-arms what was tried and could not be measured, plus the tag read that rides
                // along with it.
                if (request.deep) libraryRepository.rearmDurations()
                // Not the books in ignored folders. They are out of the library — nobody sees them —
                // and measuring them read their files off the server anyway, and kept the pass and
                // its count going for books the library did not show.
                val ignored = ignoredFolders.folders.first()
                // Books recorded as having no chapters, to be read again: all of them on a deep pass —
                // that is what asking again means — and, once after updating to 2.2.6, the M4Bs the
                // broken chpl reader settled wrongly, so their chapters come back without anybody
                // having to know to ask.
                val repairDone = librarySettings.chapterRepairDone.first()
                val recheck = when {
                    request.deep -> bookDao.idsChapterlessSingleFile()
                    !repairDone -> bookDao.idsChapterlessMp4()
                    else -> emptyList()
                }.filterNot { IgnoredFolders.covers(ignored, it) }.toSet()
                val pending = (bookDao.idsWithPendingProbe() + recheck).distinct().sorted()
                    .filterNot { IgnoredFolders.covers(ignored, it) }
                Log.i(TAG, "measuring lengths for ${pending.size} book(s)" + if (recheck.isEmpty()) "" else ", ${recheck.size} for chapters again")
                report(request.pass)
                var lastMeasureNotifyMs = 0L
                val outcome = durationEnricher.measureAll(pending, recheck) { p ->
                    val now = System.currentTimeMillis()
                    // The final update always lands. It used to be "every file is done", which a
                    // pass that also reads tags reaches long before its last book — and from then on
                    // every book passed the test, one notification each.
                    val finished = p.books >= p.bookTotal && p.files >= p.fileTotal
                    if (finished || now - lastMeasureNotifyMs >= PROGRESS_NOTIFY_INTERVAL_MS) {
                        lastMeasureNotifyMs = now
                        // The bar runs on books, which every kind of work in this pass belongs to.
                        // It ran on files, so a pass with 45 files to measure and 140 books' tags to
                        // read stood at 100% for nearly all of its run. Files still say that
                        // something is moving inside a big book, while there are any left.
                        val detail = if (p.files < p.fileTotal) {
                            appContext.getString(R.string.sync_measuring, p.books, p.bookTotal, p.files, p.fileTotal)
                        } else {
                            appContext.getString(R.string.sync_measuring_tags, p.books, p.bookTotal)
                        }
                        setForegroundSafely(
                            foregroundInfo(
                                text = appContext.getString(R.string.index_notification_lengths),
                                done = p.books,
                                total = p.bookTotal,
                                detail = detail,
                            ),
                        )
                        report(request.pass, p.files, p.fileTotal, p.books, p.bookTotal)
                    }
                }
                when (outcome) {
                    DurationEnricher.MeasureOutcome.DONE -> Unit
                    DurationEnricher.MeasureOutcome.OFFLINE -> Log.i(TAG, "lengths pass stopped: offline")
                    DurationEnricher.MeasureOutcome.SERVER_TROUBLE -> Log.i(TAG, "lengths pass stopped: the server is failing")
                    DurationEnricher.MeasureOutcome.SIGN_IN_REFUSED -> Log.i(TAG, "lengths pass dropped: the server refused the sign-in")
                }
                // A server that is failing would only fail the publish too.
                when (outcome) {
                    DurationEnricher.MeasureOutcome.SERVER_TROUBLE -> held = true
                    // Nothing to publish with: the same refused sign-in would carry it.
                    DurationEnricher.MeasureOutcome.SIGN_IN_REFUSED -> Unit
                    else -> publish(appContext.getString(R.string.index_notification_publishing))
                }
                // Only once every book has been through: a pass stopped part-way asks again next time,
                // and a book read already has left the set by then.
                if (outcome == DurationEnricher.MeasureOutcome.DONE && !repairDone) {
                    librarySettings.setChapterRepairDone(true)
                }
            }
        }
        return held
    }

    /**
     * Publishes this device's view, when this device is one of the devices that may.
     *
     * The predicate is [LibraryMaintenance]'s, not a local reading of the sharing switch. It used to
     * be the latter, which meant this gate and `LibraryIndexRepository.canPublish` were two
     * different tests of the same thing — and only one of them knew about the owner's rules.
     */
    private suspend fun publish(text: String) {
        if (!maintenance.standingNow().mayPublishIndex) return
        setForegroundSafely(foregroundInfo(text, 0, 0))
        libraryIndex.push()
    }

    /**
     * Mirrors the notification's progress into WorkManager, so the library screen can show the same
     * thing inline. A long measure pass is otherwise invisible unless the user pulls down the
     * notification shade — and it is the one pass that can run for many minutes.
     *
     * Called once with no counts as each pass starts, so the row for the running pass can say so
     * before there is anything to count.
     */
    private suspend fun report(
        pass: IndexPass,
        done: Int = 0,
        total: Int = 0,
        books: Int = 0,
        bookTotal: Int = 0,
    ) {
        setProgress(
            workDataOf(
                KEY_PASS to pass.name,
                KEY_DONE to done,
                KEY_TOTAL to total,
                KEY_BOOKS to books,
                KEY_BOOK_TOTAL to bookTotal,
            ),
        )
    }

    private suspend fun setForegroundSafely(info: ForegroundInfo) {
        try {
            setForeground(info)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "setForeground failed; continuing as background worker", e)
        }
    }

    private fun ensureChannel() {
        val manager = appContext.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, appContext.getString(R.string.library_channel_name), NotificationManager.IMPORTANCE_LOW),
            )
        }
    }

    private fun foregroundInfo(
        text: String,
        done: Int,
        total: Int,
        detail: String? = null,
    ): ForegroundInfo {
        // What Homer is doing is the title, and how far it has got is the line under it. The title
        // used to be "Homer" — which the system prints above every notification anyway — and a
        // detail line replaced the action outright, so a measure pass read "Book 3 of 147 · 45 of
        // 60 files…" with nothing to say what was being counted.
        val progress = detail ?: if (total > 0) "$done/$total" else null
        val notification = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(text)
            .apply { progress?.let(::setContentText) }
            .setOngoing(true)
            .setProgress(total, done, total == 0)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIF_ID, notification)
        }
    }

    companion object {
        /** Progress reported back to the UI while the worker runs. */
        const val KEY_PASS = "pass"
        const val KEY_DONE = "done"
        const val KEY_TOTAL = "total"
        const val KEY_BOOKS = "books"
        const val KEY_BOOK_TOTAL = "book_total"
        const val WORK_NAME = "library-index"
        private const val TAG = "HomerScan"
        private const val CHANNEL_ID = "library"
        private const val NOTIF_ID = 42

        /** Minimum gap between progress notifications (the platform sheds updates above ~5/s). */
        private const val PROGRESS_NOTIFY_INTERVAL_MS = 1_000L
    }
}
