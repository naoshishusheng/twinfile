package app.twinfile.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.setValue
import app.twinfile.fs.FEntry
import app.twinfile.fs.FileSource
import app.twinfile.fs.SearchHit
import app.twinfile.fs.SearchProgress
import app.twinfile.fs.SearchSummary
import app.twinfile.fs.SortSpec
import app.twinfile.fs.sortedBy

/** A place a pane has been: which source and which folder. */
data class Loc(val source: String, val path: String)

/** Everything one pane shows; all fields are Compose state. */
enum class PaneMode { DIRECTORY, SEARCH, RECENT, TRASH }

class PaneState(val index: Int, source: FileSource, private val showHidden: () -> Boolean) {
    internal var archiveReturn: ArchiveReturn? = null
    var manualRefreshing by mutableStateOf(false)
    var trashRefreshTick by mutableIntStateOf(0)
    var trashRecords by mutableStateOf(emptyList<app.twinfile.ops.Trash.Item>())
    var trashLoading by mutableStateOf(false)
    var pendingLocate by mutableStateOf<String?>(null)
    var trashView by mutableStateOf(false)
    var trashSort by mutableStateOf(TrashSort.DELETED)
    var trashReverse by mutableStateOf(false)
    var trashList by mutableStateOf(LazyListState())
    var recentView by mutableStateOf(false)
    var recentOpened by mutableStateOf(true)
    var recentModifiedList = LazyListState()
    var recentOpenedList = LazyListState()
    var source by mutableStateOf(source)
    var path by mutableStateOf("")
    var raw by mutableStateOf<List<FEntry>>(emptyList())
    var loading by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var sort by mutableStateOf(SortSpec())
    var filter by mutableStateOf("")
    var filterMatchCase by mutableStateOf(false)

    // Global search is kept separate from [raw] and [filter], which belong to the
    // current-directory listing/filter UI. Each pane owns its own search session.
    var searchMode by mutableStateOf(false)
    val mode: PaneMode get() = if (trashView) PaneMode.TRASH else if (recentView) PaneMode.RECENT else if (searchMode) PaneMode.SEARCH else PaneMode.DIRECTORY
    var searchQuery by mutableStateOf("")
    var searchMatchCase by mutableStateOf(false)
    var searchMaxDepth by mutableStateOf<Int?>(null)
    var searchFilterMatchCase by mutableStateOf(false)
    /** Client-side filter for the current transient search result list. */
    var searchFilter by mutableStateOf("")
    /** Sorting for the transient search result list; never persisted as a folder sort. */
    var searchSort by mutableStateOf(SortSpec())
    val searchResults = mutableStateListOf<SearchHit>()
    /** Search selection uses source-qualified full paths, not display names. */
    var searchSelected by mutableStateOf<Set<String>>(emptySet())
    fun searchKey(hit: SearchHit): String = "${hit.source.id}\u0001${hit.path}"
    fun selectedSearchHits(): List<SearchHit> = searchResults.filter { searchKey(it) in searchSelected }
    val sortedSearchResults by derivedStateOf {
        val hiddenAllowed = showHidden()
        val query = searchFilter.trim()
        searchResults.asSequence()
            .filter { hit -> hiddenAllowed || !hit.hidden }
            .filter { hit -> query.isEmpty() || hit.entry.name.contains(query, ignoreCase = !searchFilterMatchCase) }
            .toList()
            .let { filtered ->
                if (recentView && searchSort.by == app.twinfile.fs.SortBy.DATE) {
                    val ordered = filtered.sortedByDescending { it.recentTime ?: it.entry.mtime }
                    return@let if (searchSort.reverse) ordered.reversed() else ordered
                }
                val orderedEntries = filtered.map { it.entry }.sortedBy(searchSort)
                val hitByEntry = java.util.IdentityHashMap<FEntry, SearchHit>(filtered.size)
                filtered.forEach { hitByEntry[it.entry] = it }
                orderedEntries.mapNotNull { hitByEntry[it] }
            }
    }
    var searchRootPath by mutableStateOf<String?>(null)
    var searchRootSource by mutableStateOf<FileSource?>(null)
    var searchLoading by mutableStateOf(false)
    var searchCancelled by mutableStateOf(false)
    var searchProgress by mutableStateOf<SearchProgress?>(null)
    var searchSummary by mutableStateOf<SearchSummary?>(null)
    var searchError by mutableStateOf<String?>(null)
    /** Invalidates callbacks from an older search when it is cancelled or replaced. */
    internal var searchGeneration = 0

    var selected by mutableStateOf<Set<String>>(emptySet())
    var listState by mutableStateOf(LazyListState())
    /** Scroll state for the transient search list; survives recomposition and pane swaps. */
    var searchListState by mutableStateOf(LazyListState())

    internal val back = ArrayDeque<Loc>()
    internal val forward = ArrayDeque<Loc>()
    /** Bumped whenever the history stacks change, so buttons recompose. */
    var historyVersion by mutableIntStateOf(0)
    internal val scrollMemory = PaneScrollMemory()
    internal var loadGen = 0
    /** Bumped when a different folder's listing lands; drives the slide-in animation. */
    var navTick by mutableIntStateOf(0)
    /** +1 when the last navigation went deeper, -1 when it went up or back. */
    var navDir = 1
    internal var pendingDir = 1
    /** Entry to scroll into view once the next listing lands. */
    internal var reveal: String? = null
    /** Entry that briefly lights up (located from outside, or the folder just left). */
    var flash by mutableStateOf<String?>(null)
    var flashTick by mutableIntStateOf(0)
    /** Row being dragged sideways to start selecting, and how far (px); it follows the finger. */
    var swipeKey by mutableStateOf<String?>(null)
    var swipeOffset by mutableStateOf(0f)

    val loc get() = Loc(source.id, path)
    val canBack get() = historyVersion >= 0 && back.isNotEmpty()
    val canForward get() = historyVersion >= 0 && forward.isNotEmpty()

    var highlightSet by mutableStateOf<Set<String>>(emptySet())
    var highlightTick by mutableIntStateOf(0)

    val visible by derivedStateOf {
        val hidden = showHidden()
        val f = filter.trim()
        raw.asSequence()
            .filter { hidden || !it.hidden }
            .filter { f.isEmpty() || it.name.contains(f, ignoreCase = !filterMatchCase) }
            .toList()
            .sortedBy(sort)
    }

    val selecting get() = if (searchMode) searchSelected.isNotEmpty() else selected.isNotEmpty()

    fun selectedEntries(): List<FEntry> = visible.filter { it.pathName in selected }
}

internal class ArchiveReturn(val archiveId: String, pane: PaneState) {
    val previous = pane.archiveReturn
    val source = pane.source
    val path = pane.path
    val raw = pane.raw
    val sort = pane.sort
    val filter = pane.filter
    val filterMatchCase = pane.filterMatchCase
    val searchFilterMatchCase = pane.searchFilterMatchCase
    val searchMatchCase = pane.searchMatchCase
    val searchMaxDepth = pane.searchMaxDepth
    val listState = pane.listState
    val recentView = pane.recentView
    val selected = pane.selected
    val searchMode = pane.searchMode
    val searchQuery = pane.searchQuery
    val searchFilter = pane.searchFilter
    val searchSort = pane.searchSort
    val hits = pane.searchResults.toList()
    val searchSelected = pane.searchSelected
    val searchRootPath = pane.searchRootPath
    val searchRootSource = pane.searchRootSource
    val searchListState = pane.searchListState
    val searchCancelled = pane.searchCancelled || pane.searchLoading
    val searchProgress = pane.searchProgress
    val searchSummary = pane.searchSummary
    val searchError = pane.searchError
    val back = pane.back.toList()
    val forward = pane.forward.toList()
    fun restore(pane: PaneState) {
        pane.archiveReturn = previous
        pane.source = source; pane.path = path; pane.raw = raw; pane.sort = sort
        pane.filter = filter; pane.filterMatchCase = filterMatchCase; pane.searchFilterMatchCase = searchFilterMatchCase; pane.searchMatchCase = searchMatchCase; pane.searchMaxDepth = searchMaxDepth; pane.listState = listState; pane.recentView = recentView
        pane.selected = selected; pane.loading = false; pane.error = null
        pane.searchMode = searchMode; pane.searchQuery = searchQuery; pane.searchFilter = searchFilter
        pane.searchSort = searchSort; pane.searchResults.clear(); pane.searchResults.addAll(hits)
        pane.searchSelected = searchSelected; pane.searchRootPath = searchRootPath; pane.searchRootSource = searchRootSource
        pane.searchListState = searchListState; pane.searchLoading = false; pane.searchCancelled = searchCancelled
        pane.searchProgress = searchProgress; pane.searchSummary = searchSummary; pane.searchError = searchError
        pane.back.clear(); pane.back.addAll(back); pane.forward.clear(); pane.forward.addAll(forward); pane.historyVersion++
    }
}
