package org.papernative.document

import org.junit.Assert.*
import org.junit.Test
import org.papernative.model.*
import java.io.*
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.*

/** Generated sources/sinks only: no attachment-sized byte arrays or temporary files. */
class ArchiveLargeAttachmentTest {
    private val chunkSize = 64 * 1024
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
    private fun sha(size: Long): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val chunk = ByteArray(chunkSize) { 42 }
        var remaining = size
        while (remaining > 0) {
            val n = minOf(remaining, chunk.size.toLong()).toInt()
            digest.update(chunk, 0, n); remaining -= n
        }
        return hex(digest.digest())
    }
    private fun book(assets: List<Asset>) = ArchivedNotebook(
        Notebook("book", "Large PDFs", 123),
        listOf(ArchivedPage(NotePage("page", "book", 0, Paper.BLANK), emptyList())), assets,
    )
    private fun generated(size: Long, onRequest: (Int) -> Unit = {}): InputStream = object : InputStream() {
        private var remaining = size
        override fun read(): Int = if (remaining == 0L) -1 else { remaining--; 42 }
        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            onRequest(length)
            if (length == 0) return 0
            if (remaining == 0L) return -1
            val n = minOf(length.toLong(), remaining).toInt()
            bytes.fill(42, offset, offset + n); remaining -= n
            return n
        }
    }
    private fun consume(input: InputStream): Long {
        val buffer = ByteArray(chunkSize)
        var total = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) return total
            assertTrue(n > 0 && n <= chunkSize)
            total = Math.addExact(total, n.toLong())
        }
    }
    private fun reject(block: () -> Unit) {
        try { block(); fail("Expected rejection") }
        catch (_: IllegalArgumentException) { }
        catch (_: IOException) { }
    }
    // A bounded pipe avoids both a 560 MiB file and a 560 MiB ByteArray. Consumer failure closes
    // the pipe; producer failure is surfaced by Future.get, never silently lost on a thread.
    private fun <T> piped(write: (OutputStream) -> Unit, read: (InputStream) -> T): T {
        val input = PipedInputStream(chunkSize * 2)
        val output = PipedOutputStream(input)
        val executor = Executors.newSingleThreadExecutor()
        val future = executor.submit { output.use(write) }
        try {
            val result = input.use(read)
            future.get(120, TimeUnit.SECONDS)
            return result
        } finally {
            input.close(); output.close()
            future.cancel(true); executor.shutdownNow()
            assertTrue("ZIP producer must stop", executor.awaitTermination(10, TimeUnit.SECONDS))
        }
    }

    @Test fun pdfAbove128MiBRoundTripsWithProgressAndBoundedReads() {
        val size = 128L * 1024 * 1024 + 1
        val asset = Asset("pdf", "application/pdf", size, sha(size))
        var previousWrite = -1L
        var previousRead = -1L
        var writeChecks = 0
        var readChecks = 0
        var spaceChecks = 0
        val writer = NotebookArchive.TransferHooks(
            checkCancelled = { writeChecks++ },
            onProgress = { done, total ->
                assertEquals(size, total); assertTrue(done >= previousWrite); previousWrite = done
            },
        )
        val reader = NotebookArchive.TransferHooks(
            checkCancelled = { readChecks++ },
            onProgress = { done, total ->
                assertEquals(size, total); assertTrue(done >= previousRead); previousRead = done
            },
            checkAvailableSpace = { remaining -> assertTrue(remaining in 0..size); spaceChecks++ },
        )
        val restored = piped({ output ->
            NotebookArchive.write(book(listOf(asset)), output, writer) {
                generated(size) { requested -> assertTrue(requested in 1..chunkSize) }
            }
        }) { input ->
            NotebookArchive.read(input, reader) { metadata, stream ->
                assertEquals(size, consume(stream)); metadata.copy(id = "restored")
            }
        }
        assertEquals(size, restored.assets.single().bytes)
        assertEquals(size, previousWrite); assertEquals(size, previousRead)
        assertTrue(writeChecks > size / chunkSize && readChecks > size / chunkSize)
        assertTrue(spaceChecks >= 33)
    }

    @Test fun combinedPdfsAbove512MiBAndOldCompressedBudgetAreAccepted() {
        val size = 140L * 1024 * 1024
        val digest = sha(size)
        val assets = List(4) { Asset("pdf-$it", "application/pdf", size, digest) }
        // Generate the real small v2 metadata once, then force NO_COMPRESSION on the wire. This
        // exceeds the former 512 MiB + 32 MiB + entry-overhead *compressed* cap as well as 512 MiB.
        val metadataZip = ByteArrayOutputStream().also { NotebookArchive.write(book(emptyList()), it) }.toByteArray()
        val entries = linkedMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(metadataZip)).use { zip ->
            while (true) { val entry = zip.nextEntry ?: break; entries[entry.name] = zip.readBytes() }
        }
        val document = entries.getValue("document.bin")
        val manifest = ByteArrayOutputStream().also { buffer ->
            DataOutputStream(buffer).use { out ->
                out.writeInt(2); out.write(MessageDigest.getInstance("SHA-256").digest(document)); out.writeInt(assets.size)
                assets.forEach { out.writeUTF(it.id); out.writeUTF(it.mime); out.writeLong(it.bytes); out.writeUTF(it.sha256) }
            }
        }.toByteArray()
        var finalProgress = 0L
        val restored = piped({ output ->
            ZipOutputStream(output).use { zip ->
                zip.setLevel(Deflater.NO_COMPRESSION)
                for ((name, bytes) in listOf("manifest.bin" to manifest, "document.bin" to document)) {
                    zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry()
                }
                assets.forEachIndexed { index, _ ->
                    zip.putNextEntry(ZipEntry("assets/$index.bin"))
                    generated(size).use { it.copyTo(zip, chunkSize) }; zip.closeEntry()
                }
            }
        }) { input ->
            NotebookArchive.read(input, NotebookArchive.TransferHooks(onProgress = { done, total ->
                assertEquals(4 * size, total); finalProgress = done
            })) { metadata, stream ->
                assertEquals(size, consume(stream)); metadata.copy(id = "staged-${metadata.id}")
            }
        }
        assertEquals(assets.map { it.bytes }, restored.assets.map { it.bytes })
        assertEquals(4 * size, finalProgress)
        // Exercise export's removed combined cap too, without retaining the compressed output.
        NotebookArchive.write(book(assets), object : OutputStream() {
            override fun write(value: Int) = Unit
            override fun write(bytes: ByteArray, offset: Int, length: Int) = Unit
        }) { generated(size) }
    }

    @Test fun longMaxDeclarationRequestsPositiveChunksAndRejectsTruncationNotOverflow() {
        val asset = Asset("huge", "application/pdf", Long.MAX_VALUE, "0".repeat(64))
        var opened = false
        reject {
            NotebookArchive.write(book(listOf(asset)), ByteArrayOutputStream()) {
                opened = true
                generated(1) { requested -> assertTrue(requested in 1..chunkSize) }
            }
        }
        assertTrue("A valid Long declaration must reach the streaming source", opened)
        var reachedCallback = false
        val metadata = metadataWithAsset(asset)
        reject { NotebookArchive.read(ByteArrayInputStream(metadata)) { original, stream ->
            reachedCallback = true
            consume(stream); original
        } }
        assertTrue(reachedCallback)
    }

    // Tiny malicious archive with a huge manifest length and a one-byte data entry.
    private fun metadataWithAsset(asset: Asset): ByteArray = metadataWithAssets(listOf(asset))
    private fun metadataWithAssets(assets: List<Asset>): ByteArray {
        val base = ByteArrayOutputStream().also { NotebookArchive.write(book(emptyList()), it) }.toByteArray()
        var document = byteArrayOf()
        ZipInputStream(ByteArrayInputStream(base)).use { zip ->
            while (true) { val entry = zip.nextEntry ?: break
                if (entry.name == "document.bin") document = zip.readBytes() else consume(zip)
            }
        }
        val manifest = ByteArrayOutputStream().also { buffer -> DataOutputStream(buffer).use { out ->
            out.writeInt(2); out.write(MessageDigest.getInstance("SHA-256").digest(document)); out.writeInt(assets.size)
            assets.forEach { asset ->
                out.writeUTF(asset.id); out.writeUTF(asset.mime); out.writeLong(asset.bytes); out.writeUTF(asset.sha256)
            }
        } }.toByteArray()
        return ByteArrayOutputStream().also { buffer -> ZipOutputStream(buffer).use { zip ->
            for ((name, bytes) in listOf("manifest.bin" to manifest, "document.bin" to document, "assets/0.bin" to byteArrayOf(42))) {
                zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry()
            }
        } }.toByteArray()
    }

    @Test fun overflowingPdfTotalsFailBeforeOpenOrStageButExactLongMaxTotalDoesNot() {
        val huge = Asset("huge", "application/pdf", Long.MAX_VALUE - 1, "0".repeat(64))
        val tail = huge.copy(id = "tail", bytes = 2)
        var opened = false
        reject { NotebookArchive.write(book(listOf(huge, tail)), ByteArrayOutputStream()) {
            opened = true; generated(1)
        } }
        assertFalse(opened)
        var staged = false
        reject { NotebookArchive.read(ByteArrayInputStream(metadataWithAssets(listOf(huge, tail)))) { metadata, stream ->
            staged = true; consume(stream); metadata
        } }
        assertFalse(staged)
        reject { NotebookArchive.write(book(listOf(huge, tail.copy(bytes = 1))), ByteArrayOutputStream()) {
            opened = true; generated(1)
        } }
        assertTrue("Exact Long.MAX_VALUE combined declaration is not itself overflow", opened)
    }

    @Test fun explicitPdfMimeOnlyReceivesTheLargeFileExemption() {
        for (mime in listOf("image/png", "image/jpeg", "application/octet-stream", "application/pdfx")) {
            val asset = Asset("large", mime, 128L * 1024 * 1024 + 1, "0".repeat(64))
            var opened = false
            reject { NotebookArchive.write(book(listOf(asset)), ByteArrayOutputStream()) { opened = true; generated(1) } }
            assertFalse(opened)
        }
        val upper = Asset("large", "APPLICATION/PDF", Long.MAX_VALUE, "0".repeat(64))
        var opened = false
        reject { NotebookArchive.write(book(listOf(upper)), ByteArrayOutputStream()) { opened = true; generated(1) } }
        assertTrue(opened)
    }

    @Test fun exactLengthWriterProbesEofWithSingleByteReadOnly() {
        val asset = Asset("pdf", "application/pdf", 1, sha(1))
        var probes = 0
        NotebookArchive.write(book(listOf(asset)), ByteArrayOutputStream()) {
            object : InputStream() {
                var served = false
                override fun read(): Int { assertTrue(served); probes++; return -1 }
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                    assertFalse("No bulk read after declared length", served)
                    assertEquals(1, length); bytes[offset] = 42; served = true; return 1
                }
            }
        }
        assertEquals(1, probes)
    }

    @Test fun cancellationAndSpaceHookFailuresPropagateAndCloseWriterSource() {
        val asset = Asset("pdf", "application/pdf", chunkSize.toLong() * 3, sha(chunkSize.toLong() * 3))
        var closed = false
        var copied = 0L
        try {
            NotebookArchive.write(book(listOf(asset)), ByteArrayOutputStream(), NotebookArchive.TransferHooks(
                checkCancelled = { if (copied > 0) throw CancellationException("test cancel") },
                onProgress = { done, _ -> copied = done },
            )) { object : FilterInputStream(generated(asset.bytes)) {
                override fun close() { closed = true; super.close() }
            } }
            fail("Expected cancellation")
        } catch (_: CancellationException) { }
        assertTrue(closed)
        var opened = false
        reject { NotebookArchive.write(book(listOf(asset)), ByteArrayOutputStream(), NotebookArchive.TransferHooks(
            checkAvailableSpace = { throw IOException("No space") },
        )) { opened = true; generated(asset.bytes) } }
        assertFalse(opened)
        val bytes = ByteArrayOutputStream().also { output ->
            NotebookArchive.write(book(listOf(asset)), output) { generated(asset.bytes) }
        }.toByteArray()
        var staged = false
        reject { NotebookArchive.read(ByteArrayInputStream(bytes), NotebookArchive.TransferHooks(
            checkAvailableSpace = { throw IOException("No staging space") },
        )) { metadata, _ -> staged = true; metadata } }
        assertFalse(staged)
        var readBytes = 0L
        try {
            NotebookArchive.read(ByteArrayInputStream(bytes), NotebookArchive.TransferHooks(
                checkCancelled = { if (readBytes > 0) throw CancellationException("read cancel") },
                onProgress = { done, _ -> readBytes = done },
            )) { metadata, stream -> consume(stream); metadata }
            fail("Expected read cancellation")
        } catch (_: CancellationException) { }
    }

    @Test fun v1ExpandedAndCompressed64MiBProtectionsRemainInForce() {
        val size = 64L * 1024 * 1024 + 1
        // Highly compressed v1 entry still cannot expand beyond its original 64 MiB cap.
        val compressed = ByteArrayOutputStream().also { output -> ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry("document.bin"))
            DataOutputStream(zip).writeInt(1)
            generated(size - 4).use { it.copyTo(zip, chunkSize) }
            zip.closeEntry()
        } }.toByteArray()
        try {
            NotebookArchive.read(ByteArrayInputStream(compressed))
            fail("Expected expanded v1 limit")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message.orEmpty().contains("metadata", ignoreCase = true))
        }
        // A generated STORED local entry exceeds the compressed budget, without holding a 64 MiB
        // ZIP in memory. Its dummy CRC is never reached: the compressed cap must fire first.
        val header = java.nio.ByteBuffer.allocate(30).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x04034b50); putShort(20); putShort(0); putShort(0); putShort(0); putShort(0)
            putInt(0); putInt(size.toInt()); putInt(size.toInt()); putShort(12); putShort(0)
        }.array()
        val prefix = header + "document.bin".toByteArray() + byteArrayOf(0, 0, 0, 1)
        val input = SequenceInputStream(ByteArrayInputStream(prefix), generated(size - 4))
        try {
            NotebookArchive.read(input)
            fail("Expected compressed v1 limit")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message.orEmpty().contains("Compressed", ignoreCase = true))
        }
    }

    @Test fun periodicSpaceCheckCanAbortBeforeTheWholeAssetIsCopied() {
        val size = 8L * 1024 * 1024
        val asset = Asset("pdf", "application/pdf", size, sha(size))
        var checks = 0
        var copied = 0L
        reject { NotebookArchive.write(book(listOf(asset)), ByteArrayOutputStream(), NotebookArchive.TransferHooks(
            checkAvailableSpace = { if (++checks > 1) throw IOException("Volume filled") },
            onProgress = { done, _ -> copied = done },
        )) { generated(size) } }
        assertEquals(2, checks)
        assertTrue(copied in 1 until size)
    }
}
