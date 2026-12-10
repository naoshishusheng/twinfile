package app.twinfile.fs

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.ArrayDeque

/** One match found while walking a [FileSource]. Paths retain source-specific path segments. */
data class SearchHit(
    val source: FileSource,
    /** Directory containing [entry]. */
    val parentPath: String,
    val entry: FEntry,
    /** True when any directory between the search root and this item is hidden. */
    val hiddenAncestor: Boolean = false,
    val recentTime: Long? = null,
) {
    val hidden: Boolean get() = hiddenAncestor || entry.hidden
    /** Full source path; do not rebuild this from [entry.name] (ID-backed sources use pathName). */
    val path: String get() = Paths.join(parentPath, entry.pathName)
}

/** Snapshot emitted after each directory has been listed. */
data class SearchProgress(
    val directoriesVisited: Int,
    val entriesVisited: Long,
    val matchesFound: Int,
    val directoriesSkipped: Int,
)

/** Final counters. A non-zero [directoriesSkipped] means the result may be incomplete. */
data class SearchSummary(
    val directoriesVisited: Int,
    val entriesVisited: Long,
    val matchesFound: Int,
    val directoriesSkipped: Int,
)

/**
 * Recursive, name-only search over the common [FileSource] abstraction.
 *
 * This function does not switch dispatchers: callers must invoke it from an I/O context because
 * [FileSource.list] is blocking. Results and progress callbacks run on that same context.
 * The root listing error is propagated; unreadable descendants are skipped and counted so one
 * inaccessible subfolder does not abort the whole search.
 */
object FileSearch {
    suspend fun search(
        source: FileSource,
        rootPath: String,
        keyword: String,
        includeHidden: Boolean,
        onResult: suspend (SearchHit) -> Unit,
        onProgress: suspend (SearchProgress) -> Unit = {},
        maxDepth: Int? = null,
        matchCase: Boolean = false,
    ): SearchSummary {
        val query = keyword.trim()
        require(query.isNotEmpty()) { "搜索关键词不能为空" }

        // The caller passes the pane's already-resolved source path. Do not resolve it again:
        // ID-backed sources (for example cloud drives) would otherwise make an extra request.
        val root = rootPath
        require(maxDepth == null || maxDepth > 0)
        val pending = ArrayDeque<Triple<String, Boolean, Int>>()
        val visited = HashSet<String>()
        pending.addLast(Triple(root, false, 0))

        var directoriesVisited = 0
        var entriesVisited = 0L
        var matchesFound = 0
        var directoriesSkipped = 0

        while (pending.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val (dir, hiddenAncestor, depth) = pending.removeFirst()
            // Use the source's path identity. This also prevents accidental loops if a source
            // exposes the same directory through more than one traversal route.
            if (!visited.add(dir)) continue

            val entries = try {
                source.list(dir)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (dir == root) throw e
                directoriesSkipped++
                onProgress(
                    SearchProgress(directoriesVisited, entriesVisited, matchesFound, directoriesSkipped)
                )
                continue
            }

            directoriesVisited++
            for (entry in entries) {
                currentCoroutineContext().ensureActive()
                entriesVisited++

                // Carry hidden ancestry with each traversal node. This lets the UI toggle
                // hidden visibility against the already collected result snapshot.
                val hidden = hiddenAncestor || entry.hidden
                if (includeHidden || !hidden) {
                    if (entry.name.contains(query, ignoreCase = !matchCase)) {
                        onResult(SearchHit(source, dir, entry, hiddenAncestor))
                        matchesFound++
                    }

                    // Never follow links: a link may point to an ancestor and create a cycle.
                    if (entry.isDir && !entry.isLink && (maxDepth == null || depth < maxDepth)) {
                        pending.addLast(Triple(Paths.join(dir, entry.pathName), hidden, depth + 1))
                    }
                }
            }

            onProgress(
                SearchProgress(directoriesVisited, entriesVisited, matchesFound, directoriesSkipped)
            )
        }

        currentCoroutineContext().ensureActive()
        return SearchSummary(directoriesVisited, entriesVisited, matchesFound, directoriesSkipped)
    }
}
