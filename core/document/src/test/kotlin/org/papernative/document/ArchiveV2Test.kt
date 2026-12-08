package org.papernative.document

import org.junit.Assert.*
import org.junit.Test
import org.papernative.model.*
import java.io.*
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.*

class ArchiveV2Test {
    private val imageBytes = byteArrayOf(1, 2, 3, 4, 5)
    private val pdfBytes = "%PDF-1.7\nfixture".toByteArray()
    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
    private fun asset(id: String, mime: String, bytes: ByteArray) = Asset(id, mime, bytes.size.toLong(), hex(digest(bytes)))
    private fun stroke(id: String = "stroke", group: String = id, segment: Int = 0) = Stroke(
        id, Tool.HIGHLIGHTER, 0xff123456.toInt(), 4f,
        listOf(InkPoint(10f, 20f, 0.5f, 1, 0.2f, 0.3f), InkPoint(30f, 40f, 1f, 2)),
        7, group, segment,
    )
    private fun book() = ArchivedNotebook(
        Notebook("book", "笔记 Test", 123),
        listOf(ArchivedPage(NotePage("page", "book", 0, Paper.GRID), listOf(stroke()))),
    )
    private fun attachments(): ArchivedNotebook {
        val image = asset("image", "image/png", imageBytes)
        val pdf = asset("pdf", "application/pdf", pdfBytes)
        return book().let { original -> original.copy(
            pages = listOf(original.pages.single().copy(
                page = original.pages.single().page.copy(revision = 9, pdfAssetId = pdf.id, pdfPageIndex = 3),
                elements = listOf(
                    PageElement("picture", ElementKind.IMAGE, 20f, 30f, 80f, 90f, 11, image.id),
                    PageElement("text", ElementKind.TEXT, 0f, 0f, 100f, 50f, 12,
                        text = "汉".repeat(20_000), fontSize = 32f, color = 0xffabcdef.toInt()),
                ),
            )),
            assets = listOf(image, pdf),
        ) }
    }
    private fun content(id: String): ByteArray = when (id) {
        "image" -> imageBytes
        "pdf" -> pdfBytes
        else -> error("Unexpected asset $id")
    }
    private fun write(archive: ArchivedNotebook = book()): ByteArray = ByteArrayOutputStream().also { output ->
        NotebookArchive.write(archive, output) { ByteArrayInputStream(content(it)) }
    }.toByteArray()
    private fun read(bytes: ByteArray): ArchivedNotebook = NotebookArchive.read(ByteArrayInputStream(bytes))
    private fun stage(bytes: ByteArray, callback: (Asset, InputStream) -> Asset = { metadata, input ->
        val body = input.use { it.readBytes() }
        asset("new-${metadata.id}", metadata.mime, body)
    }): ArchivedNotebook = NotebookArchive.read(ByteArrayInputStream(bytes), callback)
    private fun reject(block: () -> Unit) {
        try { block(); fail("Expected invalid archive to fail") }
        catch (_: IllegalArgumentException) { }
        catch (_: IOException) { }
    }
    private fun entries(bytes: ByteArray): LinkedHashMap<String, ByteArray> {
        val result = linkedMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                result[entry.name] = zip.readBytes()
            }
        }
        return result
    }
    private fun zip(entries: Map<String, ByteArray>): ByteArray = ByteArrayOutputStream().also { output ->
        ZipOutputStream(output).use { zip ->
            entries.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry()
            }
        }
    }.toByteArray()
    private fun editDocument(bytes: ByteArray, edit: (ByteArray) -> Unit): ByteArray {
        val entries = entries(bytes)
        val document = entries.getValue("document.bin")
        edit(document)
        digest(document).copyInto(entries.getValue("manifest.bin"), 4)
        return zip(entries)
    }
    private fun locate(bytes: ByteArray, sequence: ByteArray): Int =
        (0..bytes.size - sequence.size).first { offset -> sequence.indices.all { bytes[offset + it] == sequence[it] } }
    private fun intAt(bytes: ByteArray, offset: Int, value: Int) { ByteBuffer.wrap(bytes).putInt(offset, value) }
    private fun longAt(bytes: ByteArray, offset: Int, value: Long) { ByteBuffer.wrap(bytes).putLong(offset, value) }
    private fun utf(value: String) = ByteArrayOutputStream().also { DataOutputStream(it).writeUTF(value) }.toByteArray()
    private fun manifest(document: ByteArray, assets: List<Asset>, version: Int = 2): ByteArray =
        ByteArrayOutputStream().also { buffer -> DataOutputStream(buffer).use { out ->
            out.writeInt(version); out.write(digest(document)); out.writeInt(assets.size)
            assets.forEach { out.writeUTF(it.id); out.writeUTF(it.mime); out.writeLong(it.bytes); out.writeUTF(it.sha256) }
        } }.toByteArray()

    @Test fun metadataPreflightExactlyMatchesEncodedV2WithoutOpeningAttachments() {
        for (archive in listOf(book(), attachments())) {
            val encoded = entries(write(archive))
            val expected = encoded.getValue("document.bin").size + encoded.getValue("manifest.bin").size
            assertEquals(expected, NotebookArchive.metadataSize(archive))
        }
        val missingSource = book().copy(assets = listOf(
            Asset("large-pdf", "application/pdf", Long.MAX_VALUE, "0".repeat(64)),
        ))
        assertTrue(NotebookArchive.metadataSize(missingSource) < 1024)
    }

    @Test fun metadataPreflightSupportsTwoThousandPdfPages() {
        val notebookId = "00000000-0000-0000-0000-000000000000"
        val pdfId = "10000000-0000-0000-0000-000000000000"
        val archive = ArchivedNotebook(
            Notebook(notebookId, "汉".repeat(200), 123, folderId = "20000000-0000-0000-0000-000000000000"),
            List(2000) { index -> ArchivedPage(
                NotePage("page-${index.toString().padStart(31, '0')}", notebookId, index, Paper.BLANK,
                    pdfAssetId = pdfId, pdfPageIndex = index), emptyList(),
            ) },
            listOf(Asset(pdfId, "application/pdf", Long.MAX_VALUE, "0".repeat(64))),
        )
        assertTrue(NotebookArchive.metadataSize(archive) < 1024 * 1024)
        reject { NotebookArchive.metadataSize(archive.copy(pages = archive.pages + archive.pages.last().copy(
            page = archive.pages.last().page.copy(id = "extra-page", position = 2000),
        ))) }
    }

    @Test fun metadataPreflightRejectsComplexContentInsteadOfDroppingIt() {
        val text = "汉".repeat(20_000)
        val elements = List(560) { index ->
            PageElement("text-$index", ElementKind.TEXT, 0f, 0f, 100f, 100f, index.toLong(), text = text)
        }
        val complex = book().copy(pages = listOf(book().pages.single().copy(elements = elements)))
        try {
            NotebookArchive.metadataSize(complex)
            fail("Expected explicit metadata overflow")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message.orEmpty().contains("32 MiB"))
        }
        val output = ByteArrayOutputStream()
        reject { NotebookArchive.write(complex, output) }
        assertEquals("Rejected content must not produce a partial ZIP", 0, output.size())
        assertEquals(560, complex.pages.single().elements.size)
        assertEquals(text, complex.pages.single().elements.last().text)
    }

    @Test fun metadataPreflightUsesTheSameStrictTextEncoderAsWrite() {
        val element = PageElement("text", ElementKind.TEXT, 0f, 0f, 100f, 100f, 1, text = "\uD800")
        reject { NotebookArchive.metadataSize(book().copy(pages = listOf(
            book().pages.single().copy(elements = listOf(element)),
        ))) }
    }

    @Test fun v2RoundTripPreservesElementsPdfAndUnicodeAndRemapsAssets() {
        val original = attachments()
        val seen = mutableListOf<String>()
        val restored = stage(write(original)) { metadata, stream ->
            seen += metadata.id
            assertEquals(original.assets.first { it.id == metadata.id }, metadata)
            val body = stream.use { it.readBytes() } // Closing must not close the enclosing ZIP.
            assertArrayEquals(content(metadata.id), body)
            asset("new-${metadata.id}", metadata.mime, body)
        }
        assertEquals(listOf("image", "pdf"), seen)
        assertEquals(original.notebook.title, restored.notebook.title)
        assertNotEquals(original.notebook.id, restored.notebook.id)
        val page = restored.pages.single()
        assertEquals(restored.notebook.id, page.page.notebookId)
        assertNotEquals(original.pages.single().page.id, page.page.id)
        assertEquals(9L, page.page.revision)
        assertEquals(3, page.page.pdfPageIndex)
        assertEquals("new-pdf", page.page.pdfAssetId)
        assertEquals("new-image", page.elements[0].assetId)
        original.pages.single().elements.zip(page.elements).forEach { (before, after) ->
            assertNotEquals(before.id, after.id)
            assertEquals(before.copy(id = after.id, assetId = after.assetId), after)
        }
        assertEquals(original.assets.map { it.copy(id = "new-${it.id}") }, restored.assets)
        assertEquals(original.pages.single().strokes.single().points, page.strokes.single().points)
    }

    @Test fun existingAssetFreeApisProduceV2AndIndependentIds() {
        val output = ByteArrayOutputStream()
        NotebookArchive.write(book(), output)
        val bytes = output.toByteArray()
        assertEquals(setOf("manifest.bin", "document.bin"), entries(bytes).keys)
        assertEquals(2, ByteBuffer.wrap(entries(bytes).getValue("document.bin")).int)
        val restored = read(bytes)
        assertNotEquals("book", restored.notebook.id)
        assertNotEquals("stroke", restored.pages.single().strokes.single().id)
        assertEquals(emptyList<Asset>(), restored.assets)
    }

    @Test fun idsAndGroupsAreRemappedConsistentlyAcrossPages() {
        val original = book().copy(pages = listOf(
            ArchivedPage(NotePage("p1", "book", 0, Paper.BLANK), listOf(stroke("leader"), stroke("segment", "leader", 1))),
            ArchivedPage(NotePage("p2", "book", 1, Paper.RULED), listOf(stroke("third", "leader", 2))),
        ))
        val restored = read(write(original))
        val strokes = restored.pages.flatMap { it.strokes }
        assertEquals(3, strokes.map { it.id }.toSet().size)
        assertEquals(1, strokes.map { it.groupId }.toSet().size)
        assertEquals(strokes[0].id, strokes[0].groupId)
        assertEquals(listOf(0, 1, 2), strokes.map { it.segmentIndex })
        assertFalse(strokes.any { it.groupId == "leader" || it.id in setOf("leader", "segment", "third") })
    }

    @Test fun literalOriginalV1ZipAndPns1StrokeRemainReadable() {
        // Frozen literal ZIP, NOT produced by NotebookArchive.write or the v2 codec during this test.
        val fixture = Base64.getDecoder().decode(
            "UEsDBBQAAAAAAAAAIVB2dsEudgAAAHYAAAAMAAAAZG9jdW1lbnQuYmluAAAAAQAOTGVnYWN5IGZpeHR1cmUAAAAAAAAAewAAAAEABEdSSUQAAAABAAAASFBOUzEADWxlZ2FjeS1zdHJva2UAA1BFTv8SNFZAQAAAAAAAAAAAAAcAAAABQSAAAEGgAAA/AAAAAAAAAAAAAAEAAAAAAAAAAFBLAwQUAAAAAAAAACFQGvswxCAAAAAgAAAACgAAAHNoYTI1Ni5iaW5Lu3sQ5+CJulj12bTtSn0046w7MlbnNOkX8g86HRU8hVBLAQIUABQAAAAAAAAAIVB2dsEudgAAAHYAAAAMAAAAAAAAAAAAAACAAQAAAABkb2N1bWVudC5iaW5QSwECFAAUAAAAAAAAACFQGvswxCAAAAAgAAAACgAAAAAAAAAAAAAAgAGgAAAAc2hhMjU2LmJpblBLBQYAAAAAAgACAHIAAADoAAAAAAA=",
        )
        val restored = read(fixture)
        assertEquals("Legacy fixture", restored.notebook.title)
        assertEquals(123L, restored.notebook.updatedAt)
        assertEquals(Paper.GRID, restored.pages.single().page.paper)
        val stroke = restored.pages.single().strokes.single()
        assertNotEquals("legacy-stroke", stroke.id)
        assertEquals(stroke.id, stroke.groupId)
        assertEquals(0, stroke.segmentIndex)
        assertEquals(7L, stroke.paintOrder)
        assertEquals(listOf(InkPoint(10f, 20f, 0.5f, 1)), stroke.points)
        assertTrue(restored.assets.isEmpty())
        // Original v1 accepted either order, but exactly these two names and a valid hash.
        val legacyEntries = entries(fixture)
        assertEquals("Legacy fixture", read(zip(legacyEntries.entries.reversed().associate { it.toPair() })).notebook.title)
        reject { read(zip(legacyEntries.filterKeys { it != "sha256.bin" })) }
        reject { read(zip(legacyEntries + ("other.bin" to byteArrayOf(1)))) }
        reject { read(zip(legacyEntries + ("sha256.bin" to ByteArray(32)))) }
        reject { read(zip(legacyEntries + ("sha256.bin" to ByteArray(33)))) }
        reject { read(zip(legacyEntries + ("manifest.bin" to ByteArray(40)))) }
        val trailing = legacyEntries.getValue("document.bin") + byteArrayOf(0)
        reject { read(zip(mapOf("document.bin" to trailing, "sha256.bin" to digest(trailing)))) }
    }

    @Test fun noCallbackOverloadsRefuseAttachmentsInsteadOfDroppingThem() {
        reject { NotebookArchive.write(attachments(), ByteArrayOutputStream()) }
        reject { read(write(attachments())) }
        val noAssets = attachments().copy(assets = emptyList())
        reject { NotebookArchive.write(noAssets, ByteArrayOutputStream()) }
    }

    @Test fun metadataMayBeReorderedButAssetsMustFollowVerifiedMetadata() {
        val data = entries(write(attachments()))
        val reversed = linkedMapOf("document.bin" to data.getValue("document.bin"), "manifest.bin" to data.getValue("manifest.bin"),
            "assets/1.bin" to data.getValue("assets/1.bin"), "assets/0.bin" to data.getValue("assets/0.bin"))
        assertEquals(listOf("new-image", "new-pdf"), stage(zip(reversed)).assets.map { it.id })
        reject { stage(zip(linkedMapOf("assets/0.bin" to imageBytes) + data)) }
    }

    @Test fun missingExtraDirectoryAndTraversalEntriesAreRejected() {
        val original = entries(write(attachments()))
        reject { stage(zip(original.filterKeys { it != "assets/1.bin" })) }
        reject { stage(zip(original.filterKeys { it != "document.bin" })) }
        reject { stage(zip(original.filterKeys { it != "manifest.bin" })) }
        for (name in listOf("unexpected", "../escape", "/assets/0.bin", "assets\\0.bin", "assets/../0.bin", "assets/00.bin", "assets/")) {
            reject { stage(zip(original + (name to byteArrayOf(1)))) }
        }
        reject { stage(zip(original + ("sha256.bin" to ByteArray(32)))) }
    }

    @Test fun duplicateZipEntriesAreRejected() {
        // ZipOutputStream disallows duplicates. Replace an equal-length distinct name in the raw ZIP.
        val original = entries(write(attachments()))
        val bytes = zip(original + ("assets/2.bin" to imageBytes))
        val from = "assets/2.bin".toByteArray(); val to = "assets/0.bin".toByteArray()
        for (offset in 0..bytes.size - from.size) {
            if (from.indices.all { bytes[offset + it] == from[it] }) to.copyInto(bytes, offset)
        }
        reject { stage(bytes) }
        val metadata = entries(write())
        val duplicateDocument = zip(metadata + ("document.xxx" to metadata.getValue("document.bin")))
        val old = "document.xxx".toByteArray(); val replacement = "document.bin".toByteArray()
        for (offset in 0..duplicateDocument.size - old.size) {
            if (old.indices.all { duplicateDocument[offset + it] == old[it] }) replacement.copyInto(duplicateDocument, offset)
        }
        reject { read(duplicateDocument) }
    }

    @Test fun checksumFailuresTruncationAndTrailingAssetDataAreRejected() {
        val original = entries(write(attachments()))
        val badDocument = original.getValue("document.bin").clone().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        var called = false
        reject { stage(zip(original + ("document.bin" to badDocument))) { metadata, _ -> called = true; metadata } }
        assertFalse(called)
        for (bad in listOf(imageBytes.dropLast(1).toByteArray(), imageBytes + byteArrayOf(0), ByteArray(imageBytes.size))) {
            reject { stage(zip(original + ("assets/0.bin" to bad))) }
        }
        val truncated = write(attachments())
        // End inside an entry, not merely inside the unused ZIP central directory.
        reject { stage(truncated.copyOf(truncated.size / 3)) }
    }

    @Test fun crcFailuresAreRejectedEvenWhenTheAssetHashMatches() {
        val original = entries(write(attachments()))
        val bytes = ByteArrayOutputStream().also { output ->
            ZipOutputStream(output).use { zip ->
                original.forEach { (name, body) ->
                    zip.putNextEntry(ZipEntry(name).apply {
                        method = ZipEntry.STORED
                        size = body.size.toLong()
                        crc = CRC32().apply { update(body) }.value
                    })
                    zip.write(body); zip.closeEntry()
                }
            }
        }.toByteArray()
        // Alter only the local header's CRC. Content and SHA-256 remain correct.
        val header = locate(bytes, "assets/0.bin".toByteArray()) - 30
        bytes[header + 14] = (bytes[header + 14].toInt() xor 1).toByte()
        reject { stage(bytes) }
    }

    @Test fun zeroProgressInputAndAssetSourcesAreRejected() {
        val zero = object : InputStream() {
            override fun read(): Int = 0
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int = 0
        }
        reject { NotebookArchive.read(zero) }
        reject { NotebookArchive.write(attachments(), ByteArrayOutputStream()) { zero } }
    }

    @Test fun callbacksMustConsumeEverythingAndReturnVerifiedMetadata() {
        val bytes = write(attachments())
        reject { stage(bytes) { metadata, input -> input.read(); metadata } }
        reject { stage(bytes) { metadata, input -> input.readBytes(); metadata.copy(bytes = metadata.bytes + 1) } }
        reject { stage(bytes) { metadata, input -> input.readBytes(); metadata.copy(mime = "image/jpeg") } }
        reject { stage(bytes) { metadata, input -> input.readBytes(); metadata.copy(sha256 = "0".repeat(64)) } }
        reject { stage(bytes) { metadata, input -> input.readBytes(); metadata.copy(id = "") } }
        reject { stage(bytes) { metadata, input -> input.readBytes(); metadata.copy(id = "same") } }
        var callbacks = 0
        stage(bytes) { metadata, input ->
            // Reading exactly the declared length without probing EOF is also a full consumption.
            repeat(metadata.bytes.toInt()) { assertTrue(input.read() >= 0) }
            input.close(); callbacks++
            metadata.copy(id = "new-${metadata.id}")
        }
        assertEquals(2, callbacks)
    }

    @Test fun callbackSkipStillParticipatesInChecksumsAndStreamsExpireAfterCallback() {
        var leaked: InputStream? = null
        stage(write(attachments())) { metadata, input ->
            assertEquals(metadata.bytes, input.skip(metadata.bytes + 10))
            assertEquals(-1, input.read())
            leaked = input
            metadata.copy(id = "new-${metadata.id}")
        }
        try { leaked!!.read(); fail("Callback stream must expire") } catch (_: IllegalStateException) { }
        val data = entries(write(attachments()))
        reject { stage(zip(data + ("assets/0.bin" to ByteArray(imageBytes.size)))) { metadata, input ->
            input.skip(metadata.bytes); metadata
        } }
    }

    @Test fun writerVerifiesClosesAndStreamsEachSourceOneAtATime() {
        var open = false
        var closed = 0
        val output = ByteArrayOutputStream()
        NotebookArchive.write(attachments(), output) { id ->
            assertFalse(open); open = true
            object : ByteArrayInputStream(content(id)) {
                override fun close() { super.close(); assertTrue(open); open = false; closed++ }
            }
        }
        assertEquals(2, closed)
        assertFalse(open)
        for (bad in listOf(ByteArray(imageBytes.size), imageBytes.dropLast(1).toByteArray(), imageBytes + byteArrayOf(0))) {
            reject { NotebookArchive.write(attachments(), ByteArrayOutputStream()) { id ->
                ByteArrayInputStream(if (id == "image") bad else pdfBytes)
            } }
        }
    }

    @Test fun generatedLargeAssetIsStreamedWithoutRequiringAnAssetByteArray() {
        val size = 4 * 1024 * 1024
        val chunk = ByteArray(8192) { 42 }
        val digest = MessageDigest.getInstance("SHA-256")
        repeat(size / chunk.size) { digest.update(chunk) }
        val asset = Asset("large", "image/png", size.toLong(), hex(digest.digest()))
        val archive = book().copy(assets = listOf(asset))
        var largestRead = 0
        val output = ByteArrayOutputStream()
        NotebookArchive.write(archive, output) {
            object : InputStream() {
                var remaining = size
                override fun read(): Int = if (remaining == 0) -1 else { remaining--; 42 }
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                    largestRead = maxOf(largestRead, length)
                    if (remaining == 0) return -1
                    val n = minOf(remaining, length)
                    bytes.fill(42, offset, offset + n); remaining -= n; return n
                }
            }
        }
        assertTrue(largestRead <= 64 * 1024)
        stage(output.toByteArray()) { metadata, input ->
            val scratch = ByteArray(4096)
            var total = 0L
            while (true) { val n = input.read(scratch); if (n < 0) break; total += n }
            assertEquals(size.toLong(), total)
            metadata.copy(id = "staged-large")
        }
    }

    @Test fun futureVersionsAndTrailingMetadataAreRejected() {
        val original = entries(write())
        for (name in listOf("manifest.bin", "document.bin")) {
            val changed = original.getValue(name).clone().also { intAt(it, 0, 3) }
            reject { read(zip(original + (name to changed))) }
        }
        reject { read(editDocument(write()) { intAt(it, 0, 3) }) }
        reject { read(zip(original + ("manifest.bin" to (original.getValue("manifest.bin") + byteArrayOf(0))))) }
        val trailing = original.getValue("document.bin") + byteArrayOf(0)
        reject { read(zip(mapOf("manifest.bin" to manifest(trailing, emptyList()), "document.bin" to trailing))) }
    }

    @Test fun missingAndWrongTypeReferencesFailBeforeAnyCallback() {
        val original = entries(write(attachments()))
        val document = original.getValue("document.bin")
        var callbacks = 0
        val callback: (Asset, InputStream) -> Asset = { metadata, input -> callbacks++; input.readBytes(); metadata }
        reject { stage(zip(original + ("manifest.bin" to manifest(document, emptyList()))), callback) }
        val assets = attachments().assets
        reject { stage(zip(original + ("manifest.bin" to manifest(document, assets.map { it.copy(mime = "application/pdf") }))), callback) }
        reject { stage(zip(original + ("manifest.bin" to manifest(document, assets.map { it.copy(mime = "image/png") }))), callback) }
        reject { stage(editDocument(write(attachments())) { data ->
            val index = locate(data, utf("image")); data[index + 2] = 'x'.code.toByte()
        }, callback) }
        assertEquals(0, callbacks)
        reject { write(attachments().copy(assets = listOf(assets[0]))) }
    }

    @Test fun invalidAssetMetadataAndAllDeclaredLimitsAreRejectedBeforeStaging() {
        val base = entries(write())
        val document = base.getValue("document.bin")
        val valid = asset("asset", "image/png", imageBytes)
        val invalid = listOf(
            listOf(valid.copy(id = "")), listOf(valid.copy(mime = "not-a-mime")),
            listOf(valid.copy(sha256 = "x".repeat(64))), listOf(valid.copy(bytes = 0)),
            listOf(valid.copy(bytes = -1)), listOf(valid.copy(bytes = 128L * 1024 * 1024 + 1)),
            listOf(valid, valid),
            listOf(valid.copy(id = "pdf-1", mime = "application/pdf", bytes = Long.MAX_VALUE),
                valid.copy(id = "pdf-2", mime = "application/pdf", bytes = 1)),
            listOf(valid.copy(mime = "application/pdf", bytes = Long.MIN_VALUE)),
            listOf(valid.copy(mime = "application/pdf", bytes = -1)),
            listOf(valid.copy(mime = "application/pdf", bytes = 0)),
            listOf(valid.copy(mime = "application/octet-stream", bytes = 128L * 1024 * 1024 + 1)),
            listOf(valid.copy(mime = "application/pdf; charset=binary", bytes = 128L * 1024 * 1024 + 1)),
            List(9999) { valid.copy(id = "asset-$it", bytes = 1) },
        )
        invalid.forEach { assets ->
            reject { read(zip(base + ("manifest.bin" to manifest(document, assets)))) }
            reject { NotebookArchive.write(book().copy(assets = assets), ByteArrayOutputStream()) }
        }
        for (count in listOf(-1, 0, 2001, Int.MAX_VALUE)) {
            reject { read(editDocument(write()) { bytes ->
                // version + notebook ID/title + timestamp + trashed + nullable folder marker.
                val input = DataInputStream(ByteArrayInputStream(bytes))
                input.readInt(); input.readUTF(); input.readUTF(); input.readLong(); input.readBoolean(); input.readBoolean()
                intAt(bytes, bytes.size - input.available(), count)
            }) }
        }
        for (count in listOf(-1, 100_001, Int.MAX_VALUE)) {
            reject { read(editDocument(write()) { bytes ->
                val offset = locate(bytes, utf("GRID")) + utf("GRID").size + 8 + 1 + 1 + 4
                intAt(bytes, offset, count)
            }) }
        }
        for (count in listOf(-1, 20_001, Int.MAX_VALUE)) {
            reject { read(editDocument(write()) { bytes -> intAt(bytes, bytes.size - 4, count) }) }
        }
    }

    @Test fun expandedAndCombinedMetadataAreBoundedAt32MiB() {
        val document = entries(write()).getValue("document.bin")
        fun bomb(name: String, length: Int): ByteArray = ByteArrayOutputStream().also { output ->
            ZipOutputStream(output).use { zip ->
                zip.putNextEntry(ZipEntry(name))
                var written = 0
                if (name == "document.bin") { zip.write(byteArrayOf(0, 0, 0, 2)); written = 4 }
                val chunk = ByteArray(8192)
                while (written < length) { val n = minOf(chunk.size, length - written); zip.write(chunk, 0, n); written += n }
                zip.closeEntry()
            }
        }.toByteArray()
        reject { read(bomb("manifest.bin", 32 * 1024 * 1024 + 1)) }
        reject { read(bomb("document.bin", 32 * 1024 * 1024 + 1)) }
        // Small manifest + document can never evade the total metadata cap by using separate entries.
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.bin")); zip.write(manifest(document, emptyList())); zip.closeEntry()
            zip.putNextEntry(ZipEntry("document.bin")); zip.write(byteArrayOf(0, 0, 0, 2))
            val chunk = ByteArray(8192)
            var remaining = 32 * 1024 * 1024 - 4
            while (remaining > 0) { val n = minOf(chunk.size, remaining); zip.write(chunk, 0, n); remaining -= n }
            zip.closeEntry()
        }
        reject { read(output.toByteArray()) }
    }

    @Test fun nonfiniteInvalidGeometryAndModelValuesAreRejectedEvenWithValidDocumentHash() {
        val base = write(attachments())
        val elementMarker = utf("picture") + utf("IMAGE")
        for (bits in listOf(Float.NaN.toRawBits(), Float.POSITIVE_INFINITY.toRawBits(), (-1f).toRawBits())) {
            reject { stage(editDocument(base) { bytes -> intAt(bytes, locate(bytes, elementMarker) + elementMarker.size, bits) }) }
        }
        val strokeMarker = utf("stroke") + utf("HIGHLIGHTER")
        for (bits in listOf(Float.NaN.toRawBits(), Float.NEGATIVE_INFINITY.toRawBits(), 0)) {
            reject { stage(editDocument(base) { bytes ->
                intAt(bytes, locate(bytes, strokeMarker) + strokeMarker.size + 4, bits)
            }) }
        }
        reject { stage(editDocument(base) { bytes ->
            longAt(bytes, locate(bytes, strokeMarker) + strokeMarker.size + 8, -1)
        }) }
        reject { read(editDocument(write()) { bytes ->
            val offset = locate(bytes, utf("GRID")) + utf("GRID").size
            longAt(bytes, offset, -1) // page revision
        }) }
        reject { read(editDocument(write()) { bytes ->
            val offset = locate(bytes, utf("笔记 Test")) + utf("笔记 Test").size
            longAt(bytes, offset, -1) // notebook timestamp
        }) }
    }

    @Test fun duplicateIdsAndBrokenNotebookReferencesAreRejected() {
        val duplicate = book().copy(pages = listOf(book().pages.single().copy(strokes = listOf(stroke(), stroke()))))
        reject { read(write(duplicate)) } // Preserve legacy write-then-reject-on-read behavior.
        val original = attachments()
        reject { write(original.copy(pages = listOf(original.pages.single(), original.pages.single()))) }
        reject { write(original.copy(pages = listOf(original.pages.single().copy(
            page = original.pages.single().page.copy(notebookId = "wrong"),
        )))) }
        reject { write(original.copy(pages = listOf(original.pages.single().copy(
            elements = listOf(original.pages.single().elements[0], original.pages.single().elements[0]),
        )))) }
    }

    @Test fun textUsesBoundedStrictUtf8RatherThanModifiedUtfAndRejectsInvalidLengths() {
        // 20,000 CJK characters fit the model. Astral characters also work at the UTF-16 length limit.
        val original = book().copy(pages = listOf(book().pages.single().copy(elements = listOf(
            PageElement("text", ElementKind.TEXT, 0f, 0f, 100f, 100f, 1, text = "汉".repeat(20_000)),
            PageElement("emoji", ElementKind.TEXT, 0f, 0f, 100f, 100f, 2, text = "😀".repeat(10_000)),
        ))))
        assertEquals(original.pages.single().elements.map { it.text }, read(write(original)).pages.single().elements.map { it.text })
        val base = write(original)
        for (length in listOf(-1, 80_001, Int.MAX_VALUE)) {
            reject { read(editDocument(base) { bytes ->
                val textOffset = locate(bytes, "汉汉".toByteArray(Charsets.UTF_8))
                intAt(bytes, textOffset - 4, length)
            }) }
        }
        reject { read(editDocument(base) { bytes ->
            val index = locate(bytes, "汉汉".toByteArray(Charsets.UTF_8)); bytes[index] = 0xff.toByte()
        }) }
        val invalidText = original.pages.single().elements[0].copy(text = "\uD800")
        reject { write(original.copy(pages = listOf(original.pages.single().copy(elements = listOf(invalidText))))) }
    }
}
