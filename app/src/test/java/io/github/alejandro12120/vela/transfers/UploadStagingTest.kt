package io.github.alejandro12120.vela.transfers

import java.io.ByteArrayInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UploadStagingTest {
    private data class Node(
        val name: String,
        val directory: Boolean = false,
        val bytes: ByteArray = byteArrayOf(),
        val modified: Long? = null,
        val children: List<Node> = emptyList(),
    )

    private val source = object : TreeSource<Node> {
        override fun document(id: Node) = SourceDocument(id, id.name, id.directory, id.modified)
        override fun children(document: SourceDocument<Node>) = document.id.children.map { this.document(it) }
        override fun input(document: SourceDocument<Node>): InputStream = ByteArrayInputStream(document.id.bytes)
    }

    @Test
    fun keepsSelectedFolderNameNestedContentsEmptyFoldersAndFileMetadata() {
        val root = Files.createTempDirectory("vela-upload-tree").toFile()
        try {
            val modified = 1_700_000_000_000L
            val file = Node(" spaced café.txt ", bytes = "contents".toByteArray(), modified = modified)
            val selected = Node("selected", true, children = listOf(
                Node("nested", true, children = listOf(file, Node("empty", true))),
            ))
            val metadata = mutableMapOf<String, Long?>()
            val progress = mutableListOf<Long>()
            val staged = stageUpload(listOf(selected), root, source, 1024, { false }, { target, time ->
                metadata[target.name] = time
                if (time != null) check(target.setLastModified(time))
            }) { bytes, _ -> progress.add(bytes) }
            val tree = staged.sources.single()
            assertEquals("selected", tree.name)
            assertEquals("contents", File(tree, "nested/ spaced café.txt ").readText())
            assertEquals(modified, File(tree, "nested/ spaced café.txt ").lastModified())
            assertTrue(File(tree, "nested/empty").isDirectory)
            assertEquals(mapOf(file.name to modified), metadata)
            assertEquals(8L, staged.bytes)
            assertEquals(8L, progress.last())
            assertTrue(staged.skipped.isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun isolatesDuplicateSelectedNamesSoBothCanReachRemoteConflicts() {
        val root = Files.createTempDirectory("vela-upload-duplicates").toFile()
        try {
            val selected = listOf(Node("same.txt", bytes = byteArrayOf(1)), Node("same.txt", bytes = byteArrayOf(2)))
            val staged = stageUpload(selected, root, source, 10, { false }, { _, _ -> }) { _, _ -> }
            assertEquals(listOf("same.txt", "same.txt"), staged.sources.map { it.name })
            assertNotEquals(staged.sources[0].parentFile, staged.sources[1].parentFile)
            assertEquals(1, staged.sources[0].readBytes().single().toInt())
            assertEquals(2, staged.sources[1].readBytes().single().toInt())
            assertTrue(staged.skipped.isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun reportsInvalidNamesAndRepeatedSiblingsWithoutRenamingOrOverwriting() {
        val root = Files.createTempDirectory("vela-upload-names").toFile()
        try {
            val invalid = listOf("", ".", "..", "a/b", "a\u0000b")
            val selected = Node("tree", true, children = invalid.map { Node(it) } + listOf(
                Node("good", bytes = byteArrayOf(1)), Node("good", bytes = byteArrayOf(2)),
            ))
            val staged = stageUpload(listOf(selected), root, source, 10, { false }, { _, _ -> }) { _, _ -> }
            assertEquals(invalid + "good", staged.skipped)
            assertEquals(listOf("good"), staged.sources.single().list()?.toList())
            assertEquals(1, File(staged.sources.single(), "good").readBytes().single().toInt())
            val invalidRoot = stageUpload(listOf(Node("..")), File(root, "other").also { check(it.mkdir()) },
                source, 10, { false }, { _, _ -> }) { _, _ -> }
            assertTrue(invalidRoot.sources.isEmpty())
            assertEquals(listOf(".."), invalidRoot.skipped)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun enforcesOneByteBudgetAcrossAllSelectedFilesAndClosesStreams() {
        val root = Files.createTempDirectory("vela-upload-limit").toFile()
        var closed = 0
        val tracked = object : TreeSource<Node> by source {
            override fun input(document: SourceDocument<Node>): InputStream =
                object : FilterInputStream(source.input(document)) {
                    override fun close() { closed++; super.close() }
                }
        }
        try {
            var limited = false
            try {
                stageUpload(listOf(Node("a", bytes = byteArrayOf(1, 2)), Node("b", bytes = byteArrayOf(3, 4))),
                    root, tracked, 3, { false }, { _, _ -> }) { _, _ -> }
            } catch (_: StagingLimitException) {
                limited = true
            }
            assertTrue(limited)
            assertEquals(2, closed)
            assertEquals(2L, File(root, "0000000000/a").length())
            assertEquals(0L, File(root, "0000000001/b").length())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun cancellationBetweenChunksClosesInputAndDoesNotApplyMetadata() {
        val root = Files.createTempDirectory("vela-upload-cancel").toFile()
        var cancelled = false
        var closed = false
        var metadata = false
        val tracked = object : TreeSource<Node> by source {
            override fun input(document: SourceDocument<Node>): InputStream =
                object : FilterInputStream(source.input(document)) {
                    override fun close() { closed = true; super.close() }
                }
        }
        try {
            var stopped = false
            try {
                stageUpload(listOf(Node("large", bytes = ByteArray(256 * 1024))), root, tracked,
                    Long.MAX_VALUE, { cancelled }, { _, _ -> metadata = true }) { bytes, _ ->
                    if (bytes > 0) cancelled = true
                }
            } catch (_: CancellationException) {
                stopped = true
            }
            assertTrue(stopped)
            assertTrue(closed)
            assertFalse(metadata)
            assertTrue(File(root, "0000000000/large").length() < 256 * 1024)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun stopsProviderCyclesAtTheDepthLimit() {
        val root = Files.createTempDirectory("vela-upload-depth").toFile()
        val node = Node("folder", true)
        val cycle = object : TreeSource<Node> by source {
            override fun children(document: SourceDocument<Node>) = listOf(document)
        }
        try {
            var failed = false
            try {
                stageUpload(listOf(node), root, cycle, 10, { false }, { _, _ -> }) { _, _ -> }
            } catch (_: IOException) {
                failed = true
            }
            assertTrue(failed)
        } finally {
            root.deleteRecursively()
        }
    }
}
