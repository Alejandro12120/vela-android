package io.github.alejandro12120.vela.transfers

import io.github.alejandro12120.vela.R
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.util.concurrent.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferLogicTest {
    @Test
    fun stagingReservesTheLargerMarginWithoutOverflow() {
        val mib = 1024L * 1024
        assertEquals(0L, stagingLimit(-1))
        assertEquals(0L, stagingLimit(256 * mib))
        assertEquals(768 * mib, stagingLimit(1024 * mib))
        assertEquals(9_000_000_000, stagingLimit(10_000_000_000))
        assertEquals(Long.MAX_VALUE - (Long.MAX_VALUE / 10 + 1), stagingLimit(Long.MAX_VALUE))
    }

    @Test
    fun namesMimeAndProgressHaveSafeFallbacks() {
        assertEquals(" selected link ", downloadName(" selected link "))
        for (invalid in listOf("", ".", "..", "a/b", "a\u0000b")) assertEquals("download", downloadName(invalid))
        val lookup: (String) -> String? = { if (it == "txt") "text/plain" else null }
        assertEquals("text/plain", mimeForName("README.TXT", lookup))
        for (name in listOf("unknown.xyz", "README", ".env", "file.")) {
            assertEquals(FALLBACK_MIME, mimeForName(name, lookup))
        }
        assertNull(transferFraction(0, null))
        assertEquals(1f, transferFraction(0, 0))
        assertEquals(0.5f, transferFraction(50, 100))
        assertEquals(1f, transferFraction(Long.MAX_VALUE, 1))
        assertEquals(0f, transferFraction(-1, 100))
        assertEquals("0 B", formatBytes(0))
        assertEquals("1.0 KiB", formatBytes(1024))
        assertEquals("1.0 MiB", formatBytes(1024 * 1024))
        assertEquals(R.string.transfer_saving, TransferPhase.SAVING.label())
        assertEquals(R.string.transfer_planning, TransferPhase.PLANNING.label())
        assertEquals(R.string.transfer_queued, TransferPhase.QUEUED.label())
    }

    private val files = object : TreeDestination<File> {
        override fun directory(parent: File, name: String): File = File(parent, name).also { check(it.mkdir()) }
        override fun file(parent: File, name: String): File = File(parent, name).also { check(it.createNewFile()) }
        override fun output(document: File): OutputStream = document.outputStream()
    }

    @Test
    fun copiesNestedAndEmptyFoldersUsingSelectedRootName() {
        val root = Files.createTempDirectory("vela-copy").toFile()
        try {
            val source = File(root, "resolved-target").also { check(it.mkdir()) }
            check(File(source, "nested/empty").mkdirs())
            File(source, "nested/file").writeText("contents")
            val selected = File(root, "selected-link").also { check(it.mkdir()) }
            val progress = mutableListOf<Long>()
            copyStagedTree(source, selected, files, { false }) { progress.add(it) }
            assertEquals("contents", File(selected, "nested/file").readText())
            assertTrue(File(selected, "nested/empty").isDirectory)
            assertEquals(8L, progress.last())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun cancellationBetweenChunksClosesTheStreamAndStopsWriting() {
        val root = Files.createTempDirectory("vela-cancel").toFile()
        try {
            val source = File(root, "source").also { it.writeBytes(ByteArray(256 * 1024) { 7 }) }
            val destination = File(root, "destination")
            var cancelled = false
            var closed = false
            val sink = object : TreeDestination<File> by files {
                override fun output(document: File): OutputStream = object : java.io.FilterOutputStream(document.outputStream()) {
                    override fun close() { closed = true; super.close() }
                }
            }
            var threw = false
            try {
                copyStagedTree(source, destination, sink, { cancelled }) { cancelled = true }
            } catch (_: CancellationException) {
                threw = true
            }
            assertTrue(threw)
            assertTrue(closed)
            assertTrue(destination.length() < source.length())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsUnexpectedStagedSymlinks() {
        val root = Files.createTempDirectory("vela-links").toFile()
        try {
            val source = File(root, "source").also { check(it.mkdir()) }
            val outside = File(root, "outside").also { it.writeText("private") }
            Files.createSymbolicLink(File(source, "link").toPath(), outside.toPath())
            val destination = File(root, "destination").also { check(it.mkdir()) }
            var failed = false
            try {
                copyStagedTree(source, destination, files, { false }) {}
            } catch (_: java.io.IOException) {
                failed = true
            }
            assertTrue(failed)
            assertFalse(File(destination, "link").exists())
        } finally {
            root.deleteRecursively()
        }
    }
}
