package com.geozelot.homer.ui.home

import android.net.Uri
import android.util.Log
import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.geozelot.homer.R
import com.geozelot.homer.data.auth.AuthRepository
import com.geozelot.homer.data.auth.NextcloudCredentials
import com.geozelot.homer.data.auth.SignOut
import com.geozelot.homer.data.auth.WebDavKind
import com.geozelot.homer.data.db.dao.BookDao
import com.geozelot.homer.data.db.dao.BookOverrideDao
import com.geozelot.homer.data.db.dao.BookmarkDao
import com.geozelot.homer.data.db.dao.CrawlDirDao
import com.geozelot.homer.data.db.dao.DownloadDao
import com.geozelot.homer.data.db.dao.PlaybackStateDao
import com.geozelot.homer.data.db.entity.BookmarkEntity
import com.geozelot.homer.data.db.entity.DownloadStatus
import com.geozelot.homer.data.download.DownloadManager
import com.geozelot.homer.data.library.BookCover
import com.geozelot.homer.data.library.BookEditor
import com.geozelot.homer.data.library.IgnoredFolders
import com.geozelot.homer.data.net.ServerAnswers
import com.geozelot.homer.data.net.SignInGuard
import com.geozelot.homer.data.library.IndexPass
import com.geozelot.homer.data.library.LibraryIndexManager
import com.geozelot.homer.data.library.LibraryMaintenance
import com.geozelot.homer.data.library.LibraryRepository
import com.geozelot.homer.data.library.LibraryStanding
import com.geozelot.homer.data.library.ScanState
import com.geozelot.homer.data.library.TemplateApplier
import com.geozelot.homer.data.library.applyOverride
import com.geozelot.homer.data.runCatchingUnlessCancelled
import com.geozelot.homer.data.settings.LEGACY_AUTHOR_LAST
import com.geozelot.homer.data.settings.LibrarySettings
import com.geozelot.homer.data.settings.PinningBlock
import com.geozelot.homer.data.settings.PlaybackSettings
import com.geozelot.homer.data.settings.SLEEP_EXTEND_OFF
import com.geozelot.homer.data.settings.SLEEP_FADE_DEFAULT_SECONDS
import com.geozelot.homer.data.storage.LocalMirror
import com.geozelot.homer.data.storage.StorageMigrator
import com.geozelot.homer.data.sync.HomerSyncRepository
import com.geozelot.homer.data.sync.facet.CrawlSummary
import com.geozelot.homer.data.sync.facet.IndexActivity
import com.geozelot.homer.data.sync.facet.LibraryIndexRepository
import com.geozelot.homer.data.sync.facet.LibraryPolicyRepository
import com.geozelot.homer.data.webdav.WebDavClient
import com.geozelot.homer.playback.PlaybackConnection
import com.geozelot.homer.playback.PlaybackUiState
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * A library row: enough to render without touching the DB entity in the UI.
 *
 * [Immutable] is load-bearing, not decoration. Every saved playback position rebuilds this whole
 * list, so each row arrives as a new instance that is `equals` to the old one for every book but
 * the one playing. Compose skips a card whose arguments are unchanged only if its parameter types
 * are stable — and `coverModel: Any?` plus `tags: List<String>` are both inferred unstable, which
 * dropped that guarantee and recomposed the entire visible library on every position save. The
 * annotation is honest here: all properties are `val`s, and the cover model is only ever an
 * immutable Uri, File or String.
 */
@Immutable
data class BookListItem(
    val id: String,
    val title: String,
    /**
     * Every author, primary first, as the name is SPOKEN — "Terry Pratchett". Read [author] for the
     * one the book files under.
     *
     * This is the form everything that COMPARES reads: search, filter tokens, suggestions, the
     * grouping and sort keys, the edit field. It never changes with a display setting, and that is
     * the point of keeping it apart from [shownAuthors]. It used to be both at once, so switching
     * names to "Pratchett, Terry" also changed what search indexed and what a filter chip held — a
     * name typed the spoken way stopped matching, and a chip made before the switch matched nothing
     * after it.
     */
    val authors: List<String> = emptyList(),
    /**
     * The same authors, the way this device DRAWS them. Equal to [authors] unless names are set to
     * be shown filed — see `AuthorFiling`. Only ever painted; never compared.
     */
    val shownAuthors: List<String> = authors,
    val isMultiFile: Boolean,
    val fileCount: Int,
    val coverModel: Any?,
    /** Whether a user-chosen custom cover is set (so the edit dialog can offer to clear it). */
    val hasCustomCover: Boolean,
    val series: String?,
    val seriesIndex: Int?,
    /** Parent grouping above the series, override applied; null for almost every book. */
    val collection: String? = null,
    /** Position within the collection; its presence means the collection also has a reading order. */
    val collectionIndex: Int? = null,
    /** Every genre this book carries, in order, primary first. Empty when it has none. */
    val genres: List<String> = emptyList(),
    /** ISO 639-1 code, override applied; null when nothing has established one. */
    val language: String?,
    /** User tags (from the override layer); empty if none. */
    val tags: List<String>,
    /**
     * Library-root-relative paths of the PDFs that belong to this book — booklet, libretto, map,
     * score. Empty for almost every book.
     */
    val documents: List<String> = emptyList(),
    /** Whether somebody has corrected any of this book's fields — the `is:edited` filter. */
    val hasEdits: Boolean = false,
    val totalDurationMs: Long?,
    /** Remaining time from the saved position; null if not started or not yet measured. */
    val timeLeftMs: Long?,
    /** Fraction of the book listened (0f–1f); null if not started or duration unmeasured. */
    val progress: Float?,
    /** When this book was last played, for currently-listening recency; null if never. */
    val lastPlayedAt: Long?,
    /** Whether the book has real listening progress (a saved position past the very start), so
     *  merely opening a book doesn't put it on the Currently-listening shelf. */
    val started: Boolean,
    /** Forced finished flag: null = auto-derive, true/false = user override (legacy; kept for
     *  cross-device compat and to hide already-marked books, but no longer set from the UI). */
    val finishedOverride: Boolean?,
    /** Per-book play mode: null = follow global, true = download on play, false = stream. */
    val downloadOnPlayOverride: Boolean?,
    /** Offline-download status ([com.geozelot.homer.data.db.entity.DownloadStatus]) or null. */
    val downloadStatus: String?,
    val downloadedFiles: Int,
    val hidden: Boolean,
) {
    /**
     * Finished either because the user marked it (legacy flag), or it ran to the end. `timeLeftMs`
     * is null unless the book is fully measured, so an unmeasured book is never auto-finished.
     * The tolerance lets a book that stops a few seconds short still count as done.
     */
    val finished: Boolean get() = finishedOverride ?: (timeLeftMs != null && timeLeftMs <= FINISHED_TOLERANCE_MS)

    /** Fully downloaded for offline playback. */
    val isDownloaded: Boolean get() = downloadStatus == DownloadStatus.DONE

    /**
     * The genre this book SHELVES and displays under — the first of the ones it carries.
     *
     * Computed rather than stored beside [genres], so the two cannot disagree. They did, briefly,
     * and every genre filter in the test suite went silently empty: a caller that set only the
     * primary left the list blank, which no type checked and no name suggested.
     *
     * A book can carry several genres and every one of them filters. Only one can be the heading it
     * sits under, or the genre shelf stops being a partition — the count above a heading would no
     * longer sum to the library, a reader scrolling would meet the same book three times, and the
     * grid's item keys would collide. The first is that one, so the choice is made by typing.
     */
    /**
     * The author the book files and displays under: the first it carries.
     *
     * A property rather than a field, so every card, shelf heading and comparator that asked for
     * "the author" goes on asking and goes on getting one answer — the same trick genres played.
     */
    val author: String? get() = authors.firstOrNull()

    /** The primary author as it is drawn — see [shownAuthors]. */
    val shownAuthor: String? get() = shownAuthors.firstOrNull()

    val genre: String? get() = genres.firstOrNull()
}

/** How close to the end still counts as finished (playback often stops a moment short). */
private const val FINISHED_TOLERANCE_MS = 15_000L

/**
 * A library row: a section header, a standalone book, or a collapsible series shelf.
 *
 * [Immutable] for the same reason as [BookListItem] — `Series.books` is a `List`, so without it
 * an unchanged shelf recomposes whenever the list is rebuilt.
 */
@Immutable
sealed interface LibraryEntry {
    /**
     * A shelf heading.
     *
     * [titleRes] is set only for a fallback heading ("Unknown author", "No genre") — the two
     * headings whose text Homer writes rather than reads off a book. It travels as a resource id
     * and is resolved when the row draws, not when the list is built: a ViewModel survives the
     * activity recreation a language change causes, so a heading whose words were baked in would
     * still be in the old language afterwards.
     */
    data class Header(
        val title: String,
        @StringRes val titleRes: Int? = null,
        /**
         * What to DRAW, when that is not [title].
         *
         * An author shelf is keyed and filed by the spoken name, and shown filed — "Pratchett,
         * Terry" — only when the device asks for that. Keeping the drawn text out of [title] keeps
         * the heading's identity (and the grid key built from it) stable when the setting flips.
         */
        val shown: String? = null,
        /**
         * The value this heading was FILED under — what decided its place among the others.
         *
         * Usually the title itself, and deliberately not always: an author shelf filed by surname
         * sits under "Pratchett" while reading "Terry Pratchett", and a genre shelf is ordered by
         * its canonical key while reading the reader's own language for it.
         *
         * Carried rather than re-derived because the fast-scroll lane offers an initial per
         * heading, and an initial taken from the drawn title would put T where the shelf sits
         * under P — a lane whose letters run out of order and whose jumps land somewhere nobody
         * asked for. One value, set where the ordering happens.
         */
        val fileKey: String = title,
        /**
         * An ISO language code whose NAME is the heading — resolved when the row draws, for the
         * same reason [titleRes] is. `title` keeps the code, so the header's identity (and the
         * grid's duplicate-title key) does not move when the interface language does.
         */
        /**
         * A genre whose translated LABEL is the heading, on exactly the same terms.
         *
         * The value is whatever the books carry — a canonical key from `BookGenre`, or free text a
         * tag supplied that the vocabulary does not know. `BookGenre.display` handles both: the
         * known one becomes "Kurzgeschichten" or "Short Stories" as the reader's language demands,
         * the unknown one is shown as written.
         */
        val genre: String? = null,
    ) : LibraryEntry
    data class Standalone(val book: BookListItem) : LibraryEntry

    // Annotated on the class as well as the interface: stability is inferred per concrete type,
    // and this is the one passed to composables (the series banner and card) as itself.
    @Immutable
    data class Series(
        val key: String,
        val name: String,
        /**
         * Every author the shelf's books are credited to, primary first.
         *
         * The whole list and not just the primary, because the shelf EDIT dialog writes this value
         * back over every member: prefilled with one name, saving would have quietly dropped the
         * co-authors off forty-one books at once.
         */
        val authors: List<String> = emptyList(),
        val books: List<BookListItem>,
        /**
         * Whether this shelf is a real COLLECTION — a parent grouping somebody expressed — rather
         * than an ordinary series.
         *
         * False for a series standing in as its own collection, which is most of them: that
         * fallback exists to keep a plain series stacked at collection depth, not to relabel it.
         */
        val isCollection: Boolean = false,
        /**
         * [authors] as they are drawn — the same split [BookListItem] makes, for the same reason.
         * Last in the list so every existing positional construction keeps its meaning.
         */
        val shownAuthors: List<String> = authors,
    ) : LibraryEntry {
        /** The author the shelf files under — its books' primary. */
        val author: String? get() = authors.firstOrNull()
    }
}

/** How the library list is ordered (within each shelf). */
enum class LibrarySort(val key: String, @StringRes val label: Int) {
    RECENT("recent", R.string.sort_recent),
    TITLE("title", R.string.sort_title),
    AUTHOR("author", R.string.sort_author),

    DURATION("duration", R.string.sort_duration);

    companion object {
        fun from(key: String?) = values().firstOrNull { it.key == key } ?: AUTHOR

        /**
         * The sorts worth offering for a given shelving. Sorting by the very thing the list is
         * already sectioned by orders the shelves and does nothing inside them, so it is dropped
         * rather than left as an option that appears to do nothing.
         */
        fun offeredFor(shelving: LibraryShelving): List<LibrarySort> =
            values().filterNot { it == AUTHOR && shelving.isByAuthor }
    }
}

/**
 * How authors file, and whether they are shown that way.
 *
 * Not a [LibrarySort] and not a [LibraryShelving], which is the correction this represents: filing
 * by surname was briefly a fourth shelving, in a menu about what the library is broken INTO, when
 * it is a question about how names are ordered whether anything is shelved or not. It is a device
 * preference now, and the sort, the shelf headings and the fast-scroll lane all read it.
 */
data class AuthorFiling(val bySurname: Boolean = false, val showFiled: Boolean = false)

/**
 * Everything that decides the SHAPE of the list, as one value.
 *
 * Bundled because `combine` runs out of typed arities at five and the alternative was threading a
 * sixth flow through as an untyped array. Naming the bundle is the better answer anyway: what the
 * library is sorted by, broken into, stacked to, and how its names file are one question asked
 * four ways, and the arrange control asks them together.
 */
private data class Arrangement(
    val sort: LibrarySort,
    val shelving: LibraryShelving,
    val depth: LibraryDepth,
    val filing: AuthorFiling,
)

/**
 * How the library list is sectioned into shelves.
 *
 * SERIES used to live here and no longer does: collapsing a series into one card is a way of
 * DRAWING the list, not an axis to section it by, and it was the only value here that produced no
 * headers at all — which is why it read as doing nothing. It is [LibraryDepth] now, an
 * independent control, so a series stays stacked (or doesn't) whichever way the list is shelved.
 *
 * ITEM keeps the stored key "none" so nobody's saved preference resets; a stored "series" from
 * before the split falls through [from] to ITEM.
 */
enum class LibraryShelving(val key: String, @StringRes val label: Int) {
    ITEM("none", R.string.shelve_item),
    AUTHOR("author", R.string.shelve_author),
    GENRE("genre", R.string.shelve_genre);

    /**
     * Shelved by author.
     *
     * Kept as a name rather than an `== AUTHOR` at four call sites, because it briefly WAS two
     * values — a second entry for filing by surname — and that was the wrong place for it: how
     * names are ordered is a question whether or not anything is shelved at all. It is a setting
     * now (see [com.geozelot.homer.data.settings.LibrarySettings.authorBySurname]), and this stays
     * because the four places that ask are asking the right question.
     */
    val isByAuthor: Boolean get() = this == AUTHOR

    companion object {
        /**
         * Tolerant of a key this build does not have, which is what carries the removal of
         * shelving by language: an install that had it stored falls back to the unshelved list
         * rather than to an empty screen, and never sees the option again.
         */
        fun from(key: String?) = when (key) {
            // Filing by surname was briefly a shelving of its own. A reader who chose it chose to
            // shelve BY AUTHOR — the surname half is carried over by `authorBySurname` — and
            // falling through to ITEM would have silently unshelved their library on update.
            LEGACY_AUTHOR_LAST -> AUTHOR
            else -> entries.firstOrNull { it.key == key } ?: ITEM
        }
    }
}

@HiltViewModel
class HomeViewModel @Inject constructor(
    private val authRepository: AuthRepository,
    private val signOut: SignOut,
    private val libraryRepository: LibraryRepository,
    private val libraryIndexManager: LibraryIndexManager,
    private val maintenance: LibraryMaintenance,
    private val libraryPolicy: LibraryPolicyRepository,
    private val librarySettings: LibrarySettings,
    private val webDavClient: WebDavClient,
    private val homerSync: HomerSyncRepository,
    private val downloadManager: DownloadManager,
    private val playbackSettings: PlaybackSettings,
    private val bookOverrideDao: BookOverrideDao,
    private val bookmarkDao: BookmarkDao,
    private val bookDao: BookDao,
    private val crawlDirDao: CrawlDirDao,
    private val connection: PlaybackConnection,
    private val libraryIndex: LibraryIndexRepository,
    private val localMirror: LocalMirror,
    playbackStateDao: PlaybackStateDao,
    private val downloadDao: DownloadDao,
    private val filterEngine: LibraryFilterEngine,
    private val storage: StorageCoordinator,
    private val bookEdit: BookEditCoordinator,
    private val ignoredFolderStore: IgnoredFolders,
    serverAnswers: ServerAnswers,
    signInGuard: SignInGuard,
) : ViewModel() {

    /**
     * Non-null while the library's server keeps failing requests — the upkeep rows say so instead of
     * counting. The library's, not any: progress can sync to a different server, and that one being
     * down holds back no library work.
     */
    val serverTrouble: StateFlow<ServerAnswers.Trouble?> =
        combine(serverAnswers.troubles, signInGuard.refused, authRepository.credentials) { troubles, _, library ->
            when {
                library == null -> null
                // First: while the sign-in is refused, nothing else gets as far as the server.
                signInGuard.refuses(library) -> ServerAnswers.Trouble.SignInRefused
                else -> ServerAnswers.serverOf(library.serverUrl)?.let(troubles::get)
            }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Whether the server refused the progress account's sign-in, so progress has stopped syncing. */
    val syncSignInRefused: StateFlow<Boolean> =
        combine(signInGuard.refused, authRepository.syncAccount) { _, account -> signInGuard.refuses(account) }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val account: StateFlow<NextcloudCredentials?> = authRepository.credentials

    /** True when the library backend is a public share (vs a signed-in account). */
    val libraryIsShare: StateFlow<Boolean> = account
        .map { it?.kind == WebDavKind.SHARE }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** The account private progress syncs to (null = device-local). */
    val syncAccount: StateFlow<NextcloudCredentials?> = authRepository.syncAccount

    /**
     * Whether this device maintains the library, or only reads it — what every expensive action on
     * the Library screen is offered on.
     */
    val maintainsLibrary: StateFlow<Boolean> = maintenance.maintains
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    /** Whether this device reads an index somebody else keeps. */
    val readsSharedIndex: StateFlow<Boolean> = maintenance.readsOnly
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** Whether the library backend is writable (a read-write share, or an account). */
    val libraryWritable: StateFlow<Boolean> = librarySettings.libraryWritable
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    /**
     * Where this device stands in this library, whole.
     *
     * [maintainsLibrary], [readsSharedIndex] and [libraryWritable] are all views of it, kept as
     * their own flows because that is what their call sites ask. The Library settings page wants
     * the whole thing: it states what the library IS, and every one of those facts is a field here.
     */
    val standing: StateFlow<LibraryStanding> = maintenance.standing
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), LibraryStanding.NONE)

    /**
     * Whether the last attempt to write the rules failed, until another is made.
     *
     * Bound to a line under the switches. Without it a refused write was completely silent: the
     * switches are fed by [standing], which is fed by the resolution the write updates, so offline
     * the switch flicks under the finger and settles back where it was with nothing said. That
     * reads as a broken control rather than as a failed write, and the two want different actions.
     */
    private val _ruleWriteFailed = MutableStateFlow(false)
    val ruleWriteFailed: StateFlow<Boolean> = _ruleWriteFailed.asStateFlow()

    /**
     * Writes this library's rules. Owner only, and refused by
     * [com.geozelot.homer.data.sync.facet.LibraryPolicyRepository] if it turns out not to be.
     *
     * The switches on the page are bound to [standing], which is fed by the resolution the write
     * updates — so a failed write leaves them where they were rather than showing a state the
     * server does not hold, and [ruleWriteFailed] says so.
     */
    fun setLibraryRules(sharedIndexRequired: Boolean, editsAllowed: Boolean) {
        viewModelScope.launch {
            _ruleWriteFailed.value = false
            val result = libraryPolicy.write(sharedIndexRequired, editsAllowed)
            _ruleWriteFailed.value = result != LibraryPolicyRepository.WriteResult.Written
        }
    }

    /**
     * Re-reads this library's rules now, because a page that states them is open.
     *
     * The ordinary resolve is throttled to hours, which is right for the gates that ask it on every
     * pass and wrong for a page whose whole subject it is.
     */
    fun refreshLibraryRules() {
        viewModelScope.launch {
            // Whatever failed last time is answered by what the server says now.
            _ruleWriteFailed.value = false
            libraryPolicy.refresh(force = true)
        }
    }

    /** Live playback snapshot for the docked mini-player. */
    val playback: StateFlow<PlaybackUiState> = connection.state

    /** Stored, not held: in memory alone it reset itself on every restart and every update. */
    val showHidden: StateFlow<Boolean> = librarySettings.showHidden
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** Library folders Homer does not read — see [IgnoredFolders]. */
    val ignoredFolders: StateFlow<List<String>> = ignoredFolderStore.folders
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    // Detection with user overrides applied (D2), hidden books filtered unless shown, plus the
    // resolved cover model. All the inputs here change rarely, so the per-book cover resolution
    // does NOT re-run on the ~5s playback-position ticks that drive `books` below. Ordering is
    // left to `arrange` / `listening`, which always sort, so no sort is needed here. The cover
    // model is resolved HERE (it needs credentials and the WebDAV client) and handed to the
    // otherwise pure engine as a lambda.
    private val effectiveBooks: Flow<List<EffectiveBook>> =
        combine(
            libraryRepository.books,
            bookOverrideDao.observeAll(),
            combine(librarySettings.showHidden, ignoredFolderStore.folders, ::Pair),
            authRepository.credentials,
            libraryRepository.libraryRoot,
        ) { books, overrides, (showHidden, ignored), credentials, libraryRoot ->
            filterEngine.effective(books, overrides, showHidden, ignored) { book ->
                BookCover.model(book, credentials, webDavClient, libraryRoot)
            }
        }

    /**
     * How authors are ordered and shown on this device.
     *
     * One value because the two travel together: showing a name the way it files only makes sense
     * in a list that IS in that order, so the display half is switched off here rather than being
     * left for every reader of it to remember.
     */
    val authorFiling: StateFlow<AuthorFiling> =
        combine(librarySettings.authorBySurname, librarySettings.authorShowFiled) { bySurname, filed ->
            AuthorFiling(bySurname = bySurname, showFiled = filed && bySurname)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AuthorFiling())

    /** Every book, or null until Room has delivered — the seeded empty list is not an empty library. */
    private val loadedBooks: StateFlow<List<BookListItem>?> =
        combine(
            effectiveBooks,
            playbackStateDao.observeProgress(),
            downloadDao.observeAll(),
            authorFiling,
        ) { effective, progress, downloads, filing ->
            filterEngine.rows(effective, progress, downloads, filedNames = filing.showFiled)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /**
     * Every book on the shelf, before any filter. What a card or dialog about ONE book looks it up
     * in: the filtered [entries] lost the book the moment a filter stopped matching it — an edit,
     * a hide, a filter applied from the library — and the open card vanished, or the player's
     * Details button went dead for a book being listened to.
     */
    val books: StateFlow<List<BookListItem>> = loadedBooks
        .map { it.orEmpty() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /**
     * The active sort, clamped to what the current shelving actually offers.
     *
     * Clamped on read rather than corrected on write, for two reasons. A stored pair that predates
     * the clamp — shelve=author with sort=author, the natural combination before sorting by the
     * shelved field became pointless — would never pass through a write-side fix, and the chip
     * would show a value its own menu no longer lists. And leaving the STORED sort alone means
     * shelving by author borrows Title for the duration and hands the user's real preference back
     * the moment they shelve some other way.
     */
    val sortMode: StateFlow<LibrarySort> =
        combine(librarySettings.sortMode, librarySettings.shelfMode) { sortKey, shelfKey ->
            val stored = LibrarySort.from(sortKey)
            if (stored in LibrarySort.offeredFor(LibraryShelving.from(shelfKey))) stored else LibrarySort.TITLE
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), LibrarySort.AUTHOR)

    val shelfMode: StateFlow<LibraryShelving> = librarySettings.shelfMode
        .map(LibraryShelving::from)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), LibraryShelving.ITEM)

    val seriesMode: StateFlow<LibraryDepth> = librarySettings.seriesMode
        .map(LibraryDepth::from)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), LibraryDepth.SERIES)

    /**
     * Everything the input box is currently asking for: committed facet tokens, plus free text.
     *
     * Deliberately NOT persisted. A filter you have forgotten is a library that looks broken, and
     * the previous language filter — which was stored — needed a validation pass purely to stop a
     * saved value naming a language nobody had any more from silently emptying the shelf. Held for
     * the process and cleared with it, that whole class of problem does not arise.
     */
    // Held as two flows rather than one, because the TEXT half feeds a fully controlled TextField
    // and therefore has to update synchronously with the keystroke that caused it. Derived through
    // `map`/`stateIn` it went round a coroutine hop, and a controlled field whose value comes back
    // a beat late drops characters and jumps the cursor under fast or gesture typing. The tokens
    // have no such constraint, so only the text needs its own flow.
    private val _filterTokens = MutableStateFlow<List<FilterToken>>(emptyList())
    private val _filterText = MutableStateFlow("")

    val filter: StateFlow<LibraryFilter> =
        combine(_filterTokens, _filterText) { tokens, text -> LibraryFilter(tokens, text) }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), LibraryFilter())

    /** The free-text half of [filter], for the input box's own value. Synchronous, deliberately. */
    val searchQuery: StateFlow<String> = _filterText.asStateFlow()

    /** What the box would offer for what is typed, read off the loaded shelf rather than an index. */
    val suggestions: StateFlow<List<FilterSuggestion>> =
        combine(books, _filterText, _filterTokens) { list, text, tokens -> suggest(list, text, tokens) }
            // OFF the main thread. `viewModelScope` is Main.immediate, so without this the whole
            // library was walked once per facet per keystroke on the frame the keystroke arrived —
            // and matching now folds accents and can measure an edit distance, so what used to be a
            // cheap `contains` is no longer something to do while a frame is waiting.
            .flowOn(Dispatchers.Default)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())


    fun addFilterToken(token: FilterToken) {
        // Committing a suggestion consumes the text that produced it: leaving it behind would go on
        // narrowing the very shelf the new pill just selected.
        if (token !in _filterTokens.value) _filterTokens.value = _filterTokens.value + token
        _filterText.value = ""
    }

    /**
     * Keeps what is typed as a chip and empties the box for the next word.
     *
     * What pressing enter should do. Before this, a query lived only as long as the box held it, so
     * narrowing by two unrelated words meant typing both together and keeping them together — and
     * clearing one of them meant retyping the other.
     *
     * Blank text commits nothing rather than an empty chip that would match everything.
     */
    fun commitSearchText() {
        val typed = _filterText.value.trim()
        if (typed.isEmpty()) return
        addFilterToken(FilterToken(FilterFacet.TEXT, typed))
    }

    fun removeFilterToken(token: FilterToken) {
        _filterTokens.value = _filterTokens.value - token
    }

    fun clearFilter() {
        _filterTokens.value = emptyList()
        _filterText.value = ""
    }

    /** Library list, filtered by [filter], ordered by [sortMode], sectioned by [shelfMode]. */
    private val arrangement: Flow<Arrangement> =
        combine(sortMode, shelfMode, seriesMode, authorFiling, ::Arrangement)

    /**
     * The arranged shelf, or null until it has been arranged from real data at least once.
     *
     * Null rather than empty is what keeps the empty-shelf panel from flashing on every launch.
     * "Has Room delivered" was its own flag, and it turned true one hop ahead of the arrangement it
     * fed: for that hop the shelf read as delivered AND empty, which is precisely the panel that
     * tells somebody to choose a different folder. One value now answers both questions together.
     */
    val shelf: StateFlow<List<LibraryEntry>?> =
        combine(loadedBooks.filterNotNull(), filter, arrangement) { list, filter, a ->
            filterEngine.arrange(
                list, filter, a.sort, a.shelving, a.depth,
                bySurname = a.filing.bySurname,
                filedNames = a.filing.showFiled,
            )
        }
            // Filtering AND grouping the whole library, per keystroke, was running on
            // Main.immediate. Both are pure functions of their inputs and the result is a plain
            // list, so there is nothing here that wants the main thread — see `suggestions`.
            .flowOn(Dispatchers.Default)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** [shelf], with "not arranged yet" read as nothing to show. */
    val entries: StateFlow<List<LibraryEntry>> = shelf
        .map { it.orEmpty() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /**
     * How many books the filter leaves, and how many there are — the "41 of 313" line.
     *
     * Declared AFTER [entries], and it has to be: property initialisers run top to bottom, and
     * `combine(entries, …)` above it would capture a null and throw on every construction.
     */
    val filterCount: StateFlow<Pair<Int, Int>> =
        // Counted off the ARRANGED list rather than by matching the library again. `entries` has
        // already applied exactly this filter to exactly these books, so a second walk with the same
        // matcher on every keystroke was pure repetition — one of three full passes per character.
        combine(entries, books) { arranged, list -> arranged.bookCount() to list.size }
            // Walks the library with the same matcher as `entries` — same reason.
            .flowOn(Dispatchers.Default)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0 to 0)

    /**
     * The currently-playing book as its live library row, so the docked mini-player shows an
     * up-to-date cover/title (the playback snapshot's cover is captured at play time and doesn't
     * reflect a later refresh/edit). Null when nothing is playing or the row isn't loaded yet.
     */
    val miniPlayerBook: StateFlow<BookListItem?> =
        combine(playback, books) { state, list ->
            state.bookId?.let { id -> list.firstOrNull { it.id == id } }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** In-progress books: actually started (real progress), not finished/at-end, not hidden;
     *  most-recently-played first. Merely opening a book (position 0) does NOT qualify. */
    val listeningShelf: StateFlow<List<BookListItem>> = books
        .map(filterEngine::listening)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /**
     * The collections the reader has asked to see as one numbered run.
     *
     * Presentational, and local for that reason — the same kind of preference as the grid toggle
     * beneath it, not a claim about the library that other devices should adopt.
     */
    val flatCollections: StateFlow<Set<String>> = librarySettings.flatCollections
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    fun setCollectionFlat(collection: String, flat: Boolean) {
        viewModelScope.launch { librarySettings.setCollectionFlat(collection, flat) }
    }

    /** Whether the alphabetical lane appears while the library scrolls; persisted. */
    val fastScroll: StateFlow<Boolean> = librarySettings.fastScroll
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    fun setFastScroll(value: Boolean) {
        viewModelScope.launch { librarySettings.setFastScroll(value) }
    }

    /** Cover grid (true) vs. scannable list (false); persisted. */
    val gridView: StateFlow<Boolean> = librarySettings.gridView
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    /** Sync my listening progress to my account (cross-device for me). */
    val progressSyncEnabled: StateFlow<Boolean> = librarySettings.progressSyncEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    /** Use the shared library catalog + cover cache at the library root. */
    val sharedCatalogEnabled: StateFlow<Boolean> = librarySettings.sharedCatalogEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val wifiOnlyDownloads: StateFlow<Boolean> = playbackSettings.wifiOnlyDownloads
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** Opt-in Open Library cover lookup for art-less books. */
    val onlineCoverLookup: StateFlow<Boolean> = librarySettings.onlineCoverLookup
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** Seconds the player's skip buttons jump (default 15). */
    val seekSeconds: StateFlow<Int> = playbackSettings.seekSeconds
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 15)

    /** Seconds to rewind on resume; 0 = off (default). */
    val autoRewindSeconds: StateFlow<Int> = playbackSettings.autoRewindSeconds
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    /** Global default: press Play downloads the book (true) vs streams only (false). */
    val downloadOnPlay: StateFlow<Boolean> = playbackSettings.downloadOnPlay
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    /** Configured custom storage folder Uri (null = app-external default). */
    val customStorageUri: StateFlow<String?> = librarySettings.customStorageUri
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Configured all-files storage folder path (null = not using an all-files path). */
    val customStoragePath: StateFlow<String?> = librarySettings.customStoragePath
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Whether the app currently holds all-files access (for the storage folder browser). */
    fun hasAllFilesAccess(): Boolean = storage.hasAllFilesAccess()

    /** True when a custom storage folder is configured but Homer can no longer reach it. */
    val storageAccessLost: StateFlow<Boolean> = storage.storageAccessLost

    /** Re-asks whether the chosen storage folder is still reachable. Cheap; call it on entry. */
    fun refreshStorageAccess() {
        viewModelScope.launch { storage.refreshAccess() }
    }

    /** Whether opening/resuming the app requires a biometric / device-credential unlock. */
    val appLockEnabled: StateFlow<Boolean> = librarySettings.appLockEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** Whether the server's TLS certificate is pinned (trust-on-first-use). */
    val certPinningEnabled: StateFlow<Boolean> = librarySettings.certPinningEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /**
     * The server whose certificate the pin is currently refusing, or null when nothing is refused.
     *
     * Worth a screen of its own attention: while this is set, NOTHING reaches the server — not the
     * progress sync, not the rules, not a published edit — and the app otherwise looks perfectly
     * healthy, because everything it shows came from the database.
     */
    val pinningBlocked: StateFlow<PinningBlock?> = librarySettings.pinningBlocked
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /**
     * Accepts the certificate the server is presenting now, in place of what was pinned.
     *
     * The user's decision, never the app's. A renewed certificate and an intercepted connection are
     * the same event to a pin, and the only party who can tell them apart is the person who knows
     * whether their server was due to renew.
     *
     * Adopting the whole offered chain rather than its leaf is what stops this recurring: the next
     * renewal presents a new leaf under the same intermediate, and that still matches.
     */
    fun trustPresentedCertificate() {
        viewModelScope.launch {
            val block = librarySettings.pinningBlocked.first() ?: return@launch
            librarySettings.addPinnedServerCerts(block.offered)
            librarySettings.setPinningBlocked(null)
            Log.i(TAG_NET, "adopted the certificate presented by '${block.host}'")
        }
    }

    /** Live progress of a storage move (null when none is running) — drives a blocking overlay. */
    val migrationProgress: StateFlow<StorageMigrator.Progress?> = storage.migrationProgress

    /** Set when a chosen folder already holds a Homer library and the user must pick load vs replace. */
    val pendingStorageChange: StateFlow<PendingStorageChange?> = storage.pendingChange

    val bookCount: StateFlow<Int> = libraryRepository.bookCount
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    val scanState: StateFlow<ScanState> = libraryRepository.scanState

    /**
     * The configured library root, live from settings.
     *
     * It was a one-shot COPY, filled by an async read in `init` and written back to settings on
     * every Scan and Rebuild. Nothing ever edited the copy, so the write-back only ever did harm:
     * a Scan tapped before that read landed persisted `""` as the root, and the next crawl walked
     * the whole WebDAV account. Read-only now, and the scan takes the root from where it lives.
     */
    val libraryRoot: StateFlow<String> = libraryRepository.libraryRoot
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), "")

    init {
        // One-time relocation to the siloed Homer/ storage root — see the coordinator.
        viewModelScope.launch { storage.relocateLegacyDownloadsOnce() }
        // Surface an already-running playback session in the mini-player on cold start, before the
        // user opens a book (recovers the current book from the restored queue if present).
        connection.connect()
        // Pull cross-device resume positions from the .homer manifest on open.
        viewModelScope.launch { homerSync.sync() }
        // Shared index in use: pull it so the library is present without scanning. In the same
        // coroutine as the crawl decision below rather than beside it — that decision is made on
        // the book count, and racing the pull would have it look at an empty database that is
        // about to fill.
        viewModelScope.launch {
            if (maintenance.standingNow().usesSharedIndex) {
                // pull() reports whether a shared index exists, so this needs no second probe.
                libraryIndex.pull()
            }
            // Nothing here and nothing has ever looked: read the folder. Setup has already settled
            // WHICH folder — this is the crawl that follows from it, and it is also what covers a
            // first launch after setup finished offline.
            if (bookDao.count() == 0 && crawlDirDao.lastScanned() == null) {
                libraryIndexManager.scan()
            } else {
                // Something is on the shelf, so nothing has looked at the storage folder — and
                // after a sign-out and back in, or a reinstall over the same folder, the audio is
                // often already sitting there. Claim it rather than re-downloading it.
                localMirror.adoptDownloads()
                // Covers for whatever has no art — and only now, AFTER the pull. Asked for in
                // `init` alongside it, this raced the pull and lost: on the first launch after
                // adopting a shared index the pass ran against an empty database, found nothing to
                // do, said so, and nothing ever asked again. The whole library stayed grey until
                // the app was restarted. (The crawl branch above needs no such call — `scan()`
                // already runs the cover pass in its own order.)
                libraryIndexManager.fetchMissingCovers()
            }
        }
    }

    /**
     * Scan + covers (+ shared-index publish), in the foreground worker so they survive the app being
     * backgrounded. The worker reads the root from settings, where it lives — this used to write a
     * cached copy back first, which is how a Scan tapped too early persisted an empty root.
     */
    fun scan() = libraryIndexManager.scan()

    /** Deep re-scan: rebuild the library and re-fetch all cover art. */
    fun fullScan() = libraryIndexManager.fullScan()

    /**
     * Try again for the books that still have no artwork.
     *
     * **Re-arms first, and that is the whole fix.** A cover pass targets
     * `localCoverPath IS NULL AND coverAttempted = 0`, so a book probed once is never a target
     * again — and Scan already runs the shallow pass every time. Asking for it a second time
     * therefore found nothing to do and returned before it even showed a notification: a live
     * button, no work, no feedback, no log line. Indistinguishable from broken, and reported as
     * such.
     *
     * Clearing the attempted flag on the art-less books gives the same pass something to find. The
     * pattern is not new here — `setOnlineCoverLookup` has always re-armed before asking — it just
     * was not applied to the button whose whole purpose is retrying.
     */
    fun retryMissingCovers() {
        viewModelScope.launch {
            libraryRepository.rearmCovers()
            libraryIndexManager.fetchMissingCovers()
        }
    }

    /** Measure the books with no length, re-arming the files whose probe failed before. */
    fun remeasureBookLengths() = libraryIndexManager.remeasureDurations()

    /** Stops everything queued or running. Every pass resumes where it stopped. */
    fun stopIndexing() = libraryIndexManager.cancel()

    /**
     * How many books still have no length, so the settings row can say whether it is worth a tap.
     * Not counting ignored folders, which the pass leaves alone too.
     */
    val unmeasuredCount: StateFlow<Int> = combine(bookDao.observeIdsWithoutDuration(), ignoredFolderStore.folders) { ids, ignored ->
        if (ignored.isEmpty()) ids.size else ids.count { !IgnoredFolders.covers(ignored, it) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    /**
     * How many single-file books are recorded as having no chapters — books the deep lengths pass
     * reads again, so the row offering it has something to do even with every length known.
     */
    val chapterlessCount: StateFlow<Int> =
        combine(bookDao.observeIdsChapterlessSingleFile(), ignoredFolderStore.folders) { ids, ignored ->
            if (ignored.isEmpty()) ids.size else ids.count { !IgnoredFolders.covers(ignored, it) }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    /** How many books still have no cached art — the artwork row's completeness. */
    val artlessCount: StateFlow<Int> = bookDao.observeCountWithoutArt()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    /** How many books carry a correction worth sharing (the personal flags are not counted). */
    val correctionCount: StateFlow<Int> = bookOverrideDao.observeCorrectionCount()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    /**
     * Corrections the shared index has not been told about — overrides and chapter cuts together.
     *
     * The count of corrections never falls, because a published edit is still an edit. Keying the
     * Publish control on it meant the control read as permanently pending however many times it had
     * run, which is indistinguishable from a publish that is silently failing.
     *
     * `flatMapLatest` is the experimental one, opted into here rather than left as the build's only
     * compiler warning. Its contract is exactly what this needs: when the published-at mark moves,
     * the count being collected for the OLD mark is cancelled rather than raced against.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val unpublishedCorrections: StateFlow<Int> = librarySettings.correctionsPublishedAt
        .flatMapLatest { since ->
            combine(
                bookOverrideDao.observeUnpublishedCount(since),
                bookmarkDao.observeCutsSince(since),
            ) { edits, cuts -> edits + cuts }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    /**
     * The last crawl that saw the whole tree, and whose it was.
     *
     * On the screen because it is what authorises deletion — until one has run, a book removed on
     * the server is kept rather than pruned, and that is otherwise invisible.
     */
    val lastFullCrawl: StateFlow<CrawlSummary?> = libraryIndex.lastFullCrawl
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** When the library was last crawled; null before the first scan. */
    val lastScannedAt: StateFlow<Long?> = crawlDirDao.observeLastScanned()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Live progress of the pass running now, for the row that asked for it. */
    val indexProgress: StateFlow<LibraryIndexManager.IndexProgress?> = libraryIndexManager.progress
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /**
     * Which passes are outstanding — running or waiting their turn.
     *
     * Each row reads its own state from this. It is deliberately not a reason to refuse a tap:
     * asking for a second pass queues it now, where it used to cancel the one in flight.
     */
    val indexQueued: StateFlow<Set<IndexPass>> = libraryIndexManager.queued
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    /** Whether anything at all is outstanding — what Stop is offered on. */
    val indexActive: StateFlow<Boolean> = libraryIndexManager.active
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /**
     * What the shared index is doing, so a slow read is not silence.
     *
     * Converting a v1 catalog is tens of seconds on the path that fills an empty shelf, and it used
     * to look exactly like an empty library.
     */
    val indexActivity: StateFlow<IndexActivity> = libraryIndex.activity
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), IndexActivity.IDLE)

    /** Queued but not running: constraints (a metered connection, usually) are not met yet. */
    val indexWaiting: StateFlow<Boolean> = libraryIndexManager.waiting
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** How many books are downloaded, so the row that deletes them can say what it would cost. */
    val downloadedCount: StateFlow<Int> = downloadDao.observeAll()
        .map { downloads -> downloads.count { it.status == DownloadStatus.DONE } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    /**
     * Deletes every downloaded file and forgets the download state.
     *
     * The only way to reclaim the space, and the only way to be rid of files left behind by a
     * library this device no longer has — signing into a different account orphans them, and
     * nothing else on disk knows they are orphans. Files first, rows second: a process death in
     * between then leaves a row still pointing at what is left, for a later pass to finish.
     */
    fun deleteAllDownloads() {
        viewModelScope.launch { storage.deleteAllDownloads() }
    }

    fun download(bookId: String) = downloadManager.download(bookId)
    fun deleteDownload(bookId: String) = downloadManager.delete(bookId)

    /** Take a whole series offline (or drop it) — the series menu's one switch. */
    fun downloadAll(bookIds: List<String>) = bookIds.forEach(downloadManager::download)
    fun deleteDownloads(bookIds: List<String>) = bookIds.forEach(downloadManager::delete)
    fun pauseDownload(bookId: String) = downloadManager.pause(bookId)
    fun resumeDownload(bookId: String) = downloadManager.resume(bookId)
    fun setWifiOnlyDownloads(value: Boolean) {
        viewModelScope.launch { playbackSettings.setWifiOnlyDownloads(value) }
    }

    /** What a shake does to a running sleep timer. */
    val sleepExtend: StateFlow<String> = playbackSettings.sleepExtend
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SLEEP_EXTEND_OFF)

    /** How long the volume ramps down for when the sleep timer ends; 0 = stop outright. */
    val sleepFadeOutSeconds: StateFlow<Int> = playbackSettings.sleepFadeOutSeconds
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SLEEP_FADE_DEFAULT_SECONDS)

    fun setSleepExtend(mode: String) {
        viewModelScope.launch { playbackSettings.setSleepExtend(mode) }
    }

    fun setSleepFadeOutSeconds(seconds: Int) {
        viewModelScope.launch { playbackSettings.setSleepFadeOutSeconds(seconds) }
    }

    fun setSeekSeconds(value: Int) {
        viewModelScope.launch { playbackSettings.setSeekSeconds(value) }
    }

    /** Whether a running sleep timer gets its own notification. */
    val sleepTimerNotification: StateFlow<Boolean> = playbackSettings.sleepTimerNotification
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    fun setSleepTimerNotification(value: Boolean) {
        viewModelScope.launch { playbackSettings.setSleepTimerNotification(value) }
    }

    /** Whether arming a sleep timer starts playback — see [LibrarySettings.playOnSleepTimer]. */
    val playOnSleepTimer: StateFlow<Boolean> = playbackSettings.playOnSleepTimer
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    fun setPlayOnSleepTimer(value: Boolean) {
        viewModelScope.launch { playbackSettings.setPlayOnSleepTimer(value) }
    }

    /** Seconds to rewind when RETURNING to a book — see [LibrarySettings.rewindOnReturnSeconds]. */
    val rewindOnReturnSeconds: StateFlow<Int> = playbackSettings.rewindOnReturnSeconds
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    fun setRewindOnReturnSeconds(seconds: Int) {
        viewModelScope.launch { playbackSettings.setRewindOnReturnSeconds(seconds) }
    }

    fun setAutoRewindSeconds(value: Int) {
        viewModelScope.launch { playbackSettings.setAutoRewindSeconds(value) }
    }

    fun setDownloadOnPlay(value: Boolean) {
        viewModelScope.launch { playbackSettings.setDownloadOnPlay(value) }
    }

    fun setAppLock(value: Boolean) {
        viewModelScope.launch { librarySettings.setAppLockEnabled(value) }
    }

    fun setCertPinning(value: Boolean) {
        viewModelScope.launch { librarySettings.setCertPinningEnabled(value) }
    }

    /** Toggles online cover lookup; enabling it re-arms art-less books and kicks a cover pass. */
    fun setOnlineCoverLookup(value: Boolean) {
        viewModelScope.launch {
            librarySettings.setOnlineCoverLookup(value)
            if (value) {
                bookDao.retryCoversWithoutArt()
                libraryIndexManager.fetchMissingCovers()
            }
        }
    }

    fun setShowHidden(value: Boolean) {
        viewModelScope.launch { librarySettings.setShowHidden(value) }
    }

    /**
     * Stops Homer reading [folder]. Shared like a template, so another device's crawl does not
     * bring it straight back; takes effect on the shelf at once and in the index at the next scan.
     */
    fun ignoreFolder(folder: String) {
        viewModelScope.launch {
            ignoredFolderStore.add(folder)
            libraryIndex.publishEdits()
        }
    }

    /** Reads [folder] again from the next scan; its books already in the library reappear at once. */
    fun stopIgnoringFolder(folder: String) {
        viewModelScope.launch {
            ignoredFolderStore.remove(folder)
            libraryIndex.publishEdits()
        }
    }

    /**
     * The folders directly inside [folder] (library-relative; "" for the root), straight from the
     * server, or null when it could not be reached.
     *
     * From the server rather than the index, because the folders worth ignoring are exactly the
     * ones the index has never seen. Homer's own `.homer` and anything else hidden are left out.
     */
    suspend fun listLibraryFolders(folder: String): List<String>? {
        val root = librarySettings.libraryRoot.first().trim('/')
        val path = listOf(root, folder.trim('/')).filter { it.isNotEmpty() }.joinToString("/")
        return runCatchingUnlessCancelled { webDavClient.propfind(path, depth = 1) }
            .onFailure { Log.w(TAG_NET, "could not list '$folder'", it) }
            .getOrNull()
            ?.filter { it.isCollection && it.path.trim('/') != path && !it.name.startsWith(".") }
            ?.map { it.name }
            ?.sortedBy { it.lowercase() }
    }

    fun setSearchQuery(query: String) {
        _filterText.value = query
    }

    /** Saves metadata corrections + hidden flag; blank fields revert to detection. */
    fun saveOverride(
        bookId: String,
        title: String,
        author: String,
        series: String,
        seriesIndex: String,
        collection: String,
        collectionIndex: String,
        genres: List<String>,
        language: String,
        tags: String,
        hidden: Boolean,
        downloadOnPlay: Boolean?,
    ) {
        viewModelScope.launch {
            bookEdit.saveOverride(
                bookId, title, author, series, seriesIndex, collection, collectionIndex,
                genres, language, tags, hidden, downloadOnPlay,
            )
        }
    }

    /**
     * Applies a shelf-level edit (name, author, genre) to every member book (see
     * [BookEditor.saveShelfOverride]). Members re-group under the new name; the change syncs like
     * any override.
     *
     * [namesCollection] is passed through rather than inferred, because only the caller drawing the
     * card knows which level it drew.
     */
    fun saveShelfOverride(
        bookIds: List<String>,
        name: String,
        author: String,
        genres: List<String>,
        namesCollection: Boolean,
        collection: String,
    ) {
        viewModelScope.launch {
            bookEdit.saveShelfOverride(bookIds, name, author, genres, namesCollection, collection)
        }
    }

    /** Reverts a book to pure detection (see [BookEditor.clearOverride]). */
    fun clearOverride(bookId: String) {
        viewModelScope.launch { bookEdit.clearOverride(bookId) }
    }

    fun setGridView(grid: Boolean) {
        viewModelScope.launch { librarySettings.setGridView(grid) }
    }

    /** Copies a user-picked image into the cover cache and sets it as the book's custom cover. */
    fun setCustomCover(bookId: String, uri: Uri) {
        viewModelScope.launch { bookEdit.setCustomCover(bookId, uri) }
    }

    /** Clears a custom cover, reverting to detected/extracted/online art. */
    fun clearCustomCover(bookId: String) {
        viewModelScope.launch { bookEdit.clearCustomCover(bookId) }
    }

    /**
     * Points storage at a user-picked SAF folder. If the folder already holds a Homer library the
     * user is asked what to do ([pendingStorageChange]); otherwise everything is moved into it.
     */
    fun setCustomStorageFolder(uri: Uri) {
        viewModelScope.launch { storage.requestChange(uri.toString()) }
    }

    /** Reverts storage to the default app-external location, moving data back (or asking). */
    fun useDefaultStorage() {
        viewModelScope.launch { storage.requestChange(null) }
    }

    /** Points storage at an absolute folder path via all-files access (bypasses SAF). */
    fun setCustomStoragePath(path: String) {
        viewModelScope.launch { storage.requestChange(path) }
    }

    /** Adopt the library already in the chosen folder (merge progress, keep its downloads). */
    fun loadPendingStorage() {
        viewModelScope.launch { storage.loadPending() }
    }

    /** Overwrite the chosen folder's Homer data with this device's (switch now, move in background). */
    fun replacePendingStorage() {
        viewModelScope.launch { storage.replacePending() }
    }

    /** Abandon a pending storage change, releasing the SAF grant taken to probe the folder. */
    fun cancelPendingStorage() {
        viewModelScope.launch { storage.cancelPending() }
    }

    fun setSortMode(sort: LibrarySort) {
        viewModelScope.launch { librarySettings.setSortMode(sort.key) }
    }

    fun setShelfMode(shelving: LibraryShelving) {
        // No sort correction here on purpose — `sortMode` clamps on read, which covers a stored
        // pair this write path would never see, and keeps the user's choice for later.
        viewModelScope.launch { librarySettings.setShelfMode(shelving.key) }
    }

    /**
     * One book's bookmarks, for the library's own bookmark list.
     *
     * Read straight from the DAO rather than held in a StateFlow: the list is opened from a menu on
     * one card at a time, and keeping every book's bookmarks warm for the one that might be tapped
     * is a subscription per book on the shelf.
     */
    fun bookmarksFor(bookId: String): Flow<List<BookmarkEntity>> = bookmarkDao.observeForBook(bookId)

    /** Removes a bookmark from the library-side list. */
    /**
     * Through the playback connection, like the player's own delete: that path also stamps the
     * book's bookmark timestamp and pushes the manifest. Deleting the row alone left the server's
     * copy the newer one, and the next pull put the bookmark straight back.
     */
    fun deleteBookmark(id: Long, bookId: String) = connection.deleteBookmark(id, bookId)

    // ── the two worklists Upkeep offers ──────────────────────────────────────────────────────

    /**
     * Books somebody has hidden, whether or not the library is currently showing them.
     *
     * Built off the override table rather than off `books`, which filters them out — the whole point
     * of the list is to be able to review what you have hidden without first turning the shelf-wide
     * "show hidden" switch on and hunting for the faded rows.
     */
    val hiddenBooks: StateFlow<List<WorklistBook>> =
        combine(libraryRepository.books, bookOverrideDao.observeAll()) { books, overrides ->
            val byBook = overrides.associateBy { it.bookId }
            books.mapNotNull { book ->
                val override = byBook[book.id]?.takeIf { it.hidden } ?: return@mapNotNull null
                // Through the override layer, like every other screen. Listing the DETECTED title
                // meant a book somebody had renamed appeared under the name they replaced — in the
                // one list whose entire job is recognising it.
                val effective = book.applyOverride(override)
                WorklistBook(id = effective.id, title = effective.title, author = effective.author)
            }.sortedBy { it.title.lowercase() }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /**
     * Books whose path told Homer nothing but a title.
     *
     * A worklist rather than a warning: these are the books a template would fix, and finding them
     * by scrolling a library of three hundred looking for a missing author is the job this replaces.
     * Keyed on the AUTHOR being absent, because that is the field every conventional layout supplies
     * and its absence means no pattern matched anything useful.
     */
    val undetectedBooks: StateFlow<List<WorklistBook>> =
        // Off the raw list and the override table rather than off `books`, which drops hidden books
        // unless the shelf-wide switch is on. Somebody hides a badly-parsed book BECAUSE it looks
        // broken, and it would then be missing from the worklist built to find exactly those.
        combine(libraryRepository.books, bookOverrideDao.observeAll()) { books, overrides ->
            val byBook = overrides.associateBy { it.bookId }
            books.map { it.applyOverride(byBook[it.id]) }
                .filter { it.author.isNullOrBlank() }
                .sortedBy { it.id.lowercase() }
                .map { WorklistBook(id = it.id, title = it.title, author = it.author) }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Unhides a book from the review list. */
    fun unhide(bookId: String) {
        viewModelScope.launch { bookEdit.setHidden(bookId, hidden = false) }
    }

    // ── path templates ───────────────────────────────────────────────────────────────────────

    // The template draft's state and rules live in [BookEditCoordinator]; the ViewModel only
    // supplies the scope its flows are shared in.

    /** The templates being EDITED, which is not the same as the ones in force. */
    val templateDraft: StateFlow<List<String>> = bookEdit.templateDraft
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Whether the draft differs from what is stored — what Apply is enabled by. */
    val templateDraftDirty: StateFlow<Boolean> = bookEdit.templateDraftDirty
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** Which draft row is being edited, so the preview can show the books IT is about. */
    val templateFocus: StateFlow<Int?> = bookEdit.templateFocus

    fun focusTemplateRow(index: Int?) = bookEdit.focusTemplateRow(index)

    /** What the draft would make of a sample of the library — changed books first. */
    val templatePreview: StateFlow<List<TemplateApplier.Preview>> = bookEdit.templatePreview
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /**
     * Every book's folder path, for the template editor's folder picker.
     *
     * Off the raw list: the picker browses the library's SHAPE, and a hidden book still occupies a
     * folder that a rule may need to name.
     */
    val libraryPaths: StateFlow<List<String>> = libraryRepository.books
        .map { books -> books.map { it.id } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun setTemplateDraft(lines: List<String>) = bookEdit.setTemplateDraft(lines)

    /**
     * Starts a template for the folder [bookId] sits in, seeded with the pattern currently reading
     * it — see [BookEditCoordinator.seedTemplateFor].
     */
    fun seedTemplateFor(bookId: String, scopeOverride: String? = null) {
        viewModelScope.launch { bookEdit.seedTemplateFor(bookId, scopeOverride) }
    }

    /**
     * Stores the draft, re-derives every book under it, and shares both halves.
     *
     * BOTH halves, because applying a template changes two different things that live in two
     * different facets: the patterns themselves ride `corrections.json`, and the fields they
     * re-derived ride `structure`. Publishing only the patterns would leave every other device to
     * work the books out again for itself — and a reader device never re-derives at all, so for the
     * people the library is shared with the fix would simply not arrive.
     */
    fun applyTemplates() {
        viewModelScope.launch { bookEdit.applyTemplates() }
    }

    /**
     * Reads the shared index again, now, because the user asked.
     *
     * Unthrottled, unlike the foreground pull that shares the same code path: an explicit press is
     * exactly the case the throttle must not apply to. It is the only actionable thing a device that
     * merely READS the index has on this screen — every pass but artwork is refused to it — so
     * without this a reader whose shelf was stale could only force-stop the app.
     */
    /**
     * Sync now: read the shared index and publish what this device knows.
     *
     * Homer does this on its own — when the app is opened, when an edit is saved, when a library is
     * discovered — so this is not the only way changes move. It is the only way to ASK, and a shelf
     * that looks stale with nothing to press invites a force-stop.
     *
     * Not a worker pass. Both halves are conditional round trips measured in hundreds of bytes, so
     * putting it behind WorkManager would buy durability for something that finishes in the time it
     * takes to notice it started. The `CORRECTIONS` pass remains the durable way to ask for the push
     * alone, which is what a retry after a failure needs.
     */
    fun syncLibrary() {
        viewModelScope.launch {
            // Only a DEFINITE yes moves the flag. `sync` returns false both for "there is no shared
            // index" and for "I could not look" — offline, or no credentials — and the two are not
            // the same claim. Reporting the second as the first is the mistake `pullNow` already
            // warns about for 304s: it told the settings screen the library had vanished. Absence is
            // established by `libraryIndex.exists()`, which asks that question and only that one.
            libraryIndex.sync()
        }
    }

    /** Throws the draft away, reverting the editor to what is stored. */
    fun discardTemplateDraft() = bookEdit.discardTemplateDraft()

    fun setAuthorBySurname(value: Boolean) {
        viewModelScope.launch { librarySettings.setAuthorBySurname(value) }
    }

    fun setAuthorShowFiled(value: Boolean) {
        viewModelScope.launch { librarySettings.setAuthorShowFiled(value) }
    }

    fun setSeriesMode(mode: LibraryDepth) {
        viewModelScope.launch { librarySettings.setSeriesMode(mode.key) }
    }

    /** Quick hide/show from the context menu, preserving any existing metadata override. */
    fun setHidden(bookId: String, hidden: Boolean) {
        viewModelScope.launch { bookEdit.setHidden(bookId, hidden) }
    }

    /** "Mark as completed": resets the book's progress so it drops off the listening shelf and reopens fresh. */
    fun markCompleted(bookId: String) = connection.resetProgress(bookId)

    /** Toggle play/pause on the currently-loaded book (docked mini-player). */
    fun playPause() = connection.playPause()

    /** Chapter steps for the docked mini-player; the player screen drives its own. */
    fun previousChapter() = connection.previousChapter()

    fun nextChapter() = connection.nextChapter()

    /** Retry a stalled stream from the docked mini-player (after a connection error). */
    fun retry() = connection.retry()

    /**
     * Signs out, and clears the library with it — which is what the confirmation has always said.
     *
     * Delegated to [SignOut] rather than done here because clearing the credentials tears this
     * ViewModel down; work launched in [viewModelScope] would be cancelled part-way through.
     */
    fun logout() {
        // Before the library goes: the queue points at books that are about to stop existing, and
        // a downloaded one would otherwise keep playing out of a library the user just left.
        signOut(after = connection.stop())
    }

    private companion object {
        const val TAG_NET = "HomerNet"
    }
}
