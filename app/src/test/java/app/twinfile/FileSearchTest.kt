package app.twinfile

import app.twinfile.fs.FileSearch
import app.twinfile.fs.LocalSource
import app.twinfile.fs.Root
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FileSearchTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun source() = LocalSource({ listOf(Root("test", tmp.root.path)) })

    @Test fun searchesRecursivelyAndMatchesCaseInsensitively() = runBlocking {
        val root = tmp.newFolder("root")
        File(root, "top_IMAGE.jpg").writeText("x")
        File(root, "sub/deep").mkdirs()
        File(root, "sub/image.png").writeText("x")
        File(root, "sub/deep/IMAGE.txt").writeText("x")
        File(root, "sub/other.txt").writeText("x")

        val hits = mutableListOf<String>()
        val summary = FileSearch.search(source(), root.path, " image ", includeHidden = true, onResult = { hits += it.path })

        assertEquals(3, summary.matchesFound)
        assertEquals(3, hits.size)
        assertTrue(hits.any { it.endsWith("/top_IMAGE.jpg") })
        assertTrue(hits.any { it.endsWith("/sub/image.png") })
        assertTrue(hits.any { it.endsWith("/sub/deep/IMAGE.txt") })
    }

    @Test fun hiddenEntriesCanBeExcluded() = runBlocking {
        val root = tmp.newFolder("root")
        File(root, ".hidden-dir").mkdirs()
        File(root, ".hidden-dir/needle.txt").writeText("x")
        File(root, ".needle.txt").writeText("x")
        File(root, "visible-needle.txt").writeText("x")

        val hits = mutableListOf<String>()
        val summary = FileSearch.search(
            source(), root.path, "needle", includeHidden = false, onResult = { hits += it.path }
        )

        assertEquals(1, summary.matchesFound)
        assertEquals(1, hits.size)
        assertTrue(hits.single().endsWith("/visible-needle.txt"))
    }

    @Test fun doesNotFollowSymbolicLinks() = runBlocking {
        val root = tmp.newFolder("root")
        File(root, "sub").mkdir()
        val link = File(root, "sub/link-back")
        try {
            java.nio.file.Files.createSymbolicLink(link.toPath(), root.toPath())
        } catch (_: Exception) {
            return@runBlocking // The test environment may not permit creating symlinks.
        }
        File(root, "needle.txt").writeText("x")

        val hits = mutableListOf<String>()
        val summary = FileSearch.search(source(), root.path, "needle", includeHidden = true, onResult = { hits += it.path })

        assertEquals(1, summary.matchesFound)
        assertEquals(2, summary.directoriesVisited)
        assertEquals(1, hits.size)
    }
    @Test fun shallowSearchAndCaseMatching() = runBlocking {
        val root = tmp.newFolder("root")
        File(root, "a/b").mkdirs()
        File(root, "Needle.txt").writeText("x")
        File(root, "a/Needle.txt").writeText("x")
        File(root, "a/needle.txt").writeText("x")
        File(root, "a/b/Needle.txt").writeText("x")
        val hits = mutableListOf<String>()
        val summary = FileSearch.search(source(), root.path, "Needle", true,
            onResult = { hits += it.path }, maxDepth = 1, matchCase = true)
        assertEquals(2, summary.directoriesVisited)
        assertEquals(listOf(File(root, "Needle.txt").path, File(root, "a/Needle.txt").path), hits)
    }
}
