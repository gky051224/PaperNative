package org.papernative.document

import org.papernative.model.*
import java.io.*
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.zip.*

/** Portable archive with bounded metadata/non-PDF assets. Entry names are never filesystem paths. */
object NotebookArchive {
    private const val VERSION = 2
    private const val MAX_V1 = 64 * 1024 * 1024
    private const val MAX_METADATA = 32 * 1024 * 1024
    private const val MAX_ASSET = 128L * 1024 * 1024
    private const val MAX_PAGES = 2000
    private const val MAX_STROKES = 100_000
    private const val MAX_ELEMENTS = 20_000
    private const val MAX_ENTRIES = 10_000
    private const val MAX_STROKE_BYTES = 3_000_000
    private const val MAX_ORDER = Long.MAX_VALUE - 100_000
    private val shaPattern = Regex("[a-fA-F0-9]{64}")
    private val mimePattern = Regex("[a-zA-Z0-9!#$&^_.+\\-]+/[a-zA-Z0-9!#$&^_.+\\-]+")

    /**
     * Optional synchronous hooks. Throw (for example CancellationException) to abort; hooks do not
     * own either stream. Progress counts verified/copied attachment bytes, not ZIP/metadata bytes.
     * checkAvailableSpace, when supplied by a filesystem-aware caller, receives remaining declared
     * attachment bytes at preflight and at least every 4 MiB. Generic streams have no space API;
     * stageAsset must also protect the actual staging volume (AttachmentStore does this).
     */
    data class TransferHooks(
        val checkCancelled: () -> Unit = {},
        val onProgress: (completedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
        val checkAvailableSpace: (remainingBytes: Long) -> Unit = {},
    )

    /**
     * Exact expanded document.bin + manifest.bin size, using the same encoders as write.
     * Throws on invalid/unbackupable content, including the combined 32 MiB metadata limit.
     * No attachments are opened and no complete metadata byte array is retained. Individual
     * strokes/text are still encoded to validate their canonical wire representation.
     * Call against the complete proposed snapshot before committing an import/page addition;
     * this is a preflight, not a reservation against subsequent concurrent edits.
     */
    fun metadataSize(notebook: ArchivedNotebook): Int {
        // Match write's historical duplicate-stroke behavior; read remains stricter.
        validate(notebook, uniqueStrokes = false)
        val counter = MetadataCounter()
        DataOutputStream(counter).use { out ->
            writeDocument(notebook, out)
            // A document hash occupies exactly 32 bytes regardless of its value.
            writeManifest(notebook.assets, ByteArray(32), out)
        }
        return counter.size
    }

    /** Asset-free convenience API; attachments must never be silently omitted. */
    fun write(notebook: ArchivedNotebook, output: OutputStream) {
        require(notebook.assets.isEmpty()) { "Attachments require openAsset" }
        write(notebook, output) { throw IllegalArgumentException("Attachments require openAsset") }
    }

    /**
     * Writes v2 metadata and streams one attachment at a time. For example, openAsset can return
     * AttachmentStore.file(id).inputStream(). This function closes each opened asset stream.
     */
    fun write(notebook: ArchivedNotebook, output: OutputStream, openAsset: (String) -> InputStream) =
        write(notebook, output, TransferHooks(), openAsset)

    // Keep openAsset last, and keep the original overload for positional function arguments too.
    fun write(notebook: ArchivedNotebook, output: OutputStream, hooks: TransferHooks, openAsset: (String) -> InputStream) {
        hooks.checkCancelled()
        // Historically write accepted duplicate stroke IDs and read rejected them. Keep that contract.
        validate(notebook, uniqueStrokes = false)
        val transfer = Transfer(notebook.assets, hooks)
        val document = metadata { out -> writeDocument(notebook, out) }
        val manifest = metadata(MAX_METADATA - document.size) { out ->
            writeManifest(notebook.assets, hash(document), out)
        }
        ZipOutputStream(output).use { zip ->
            hooks.checkCancelled()
            writeEntry(zip, "manifest.bin", manifest)
            hooks.checkCancelled()
            writeEntry(zip, "document.bin", document)
            notebook.assets.forEachIndexed { index, asset ->
                hooks.checkCancelled()
                zip.putNextEntry(ZipEntry(assetEntry(index)))
                openAsset(asset.id).use { input ->
                    val digest = MessageDigest.getInstance("SHA-256")
                    val chunk = ByteArray(64 * 1024)
                    var count = 0L
                    while (count < asset.bytes) {
                        hooks.checkCancelled()
                        // Never add one to a potentially Long.MAX_VALUE declaration.
                        val length = minOf(chunk.size.toLong(), asset.bytes - count).toInt()
                        val n = input.read(chunk, 0, length)
                        require(n > 0) { if (n < 0) "Truncated asset" else "Asset stream made no progress" }
                        require(n <= length) { "Invalid asset read count" }
                        count = checkedAdd(count, n.toLong())
                        digest.update(chunk, 0, n); zip.write(chunk, 0, n)
                        transfer.advance(n)
                    }
                    hooks.checkCancelled()
                    require(input.read() == -1) { "Asset exceeds declared size" }
                    require(hex(digest.digest()).equals(asset.sha256, ignoreCase = true)) { "Asset checksum mismatch" }
                }
                zip.closeEntry()
            }
        }
    }

    fun read(input: InputStream): ArchivedNotebook = read(input) { _, _ ->
        throw IllegalArgumentException("Attachments require stageAsset")
    }

    /**
     * Accepts strict v1 document.bin + sha256.bin, or streaming v2. V2 metadata must precede assets;
     * asset entries themselves may be in any order. stageAsset receives original metadata and a
     * bounded, non-closing stream, which it MUST consume completely before returning. Its returned
     * Asset may have a new ID, but MIME, byte count and SHA-256 must match the verified content.
     * PDF/image references are remapped only after every attachment and archive entry is verified.
     *
     * Staging happens before the repository transaction. A later checksum/ZIP/callback failure can
     * leave staged files behind: the caller owns orphan retention/cleanup. No database work, folder
     * selection or filesystem extraction is performed here. Notebook/page/element/stroke/group IDs
     * are consistently regenerated, preserving the historical independent-copy read contract.
     */
    fun read(input: InputStream, stageAsset: (Asset, InputStream) -> Asset): ArchivedNotebook =
        read(input, TransferHooks(), stageAsset)

    // stageAsset stays last so read(input, hooks) { metadata, stream -> ... } remains natural.
    fun read(input: InputStream, hooks: TransferHooks, stageAsset: (Asset, InputStream) -> Asset): ArchivedNotebook {
        hooks.checkCancelled()
        // V2 compressed bytes are counted with overflow checks, not a fixed attachment budget.
        // V1 keeps its historical compressed cap as soon as its version becomes known.
        val source = LimitedInputStream(input, hooks)
        var transfer: Transfer? = null
        var document: ByteArray? = null
        var manifest: Manifest? = null
        var checksum: ByteArray? = null
        var documentVersion: Int? = null
        var metadataBytes = 0
        var decoded: ArchivedNotebook? = null
        val seen = hashSetOf<String>()
        val staged = linkedMapOf<String, Asset>()
        val stagedIds = hashSetOf<String>()

        fun decodeV2(): ArchivedNotebook {
            decoded?.let { return it }
            val bytes = requireNotNull(document) { "Missing document" }
            val info = requireNotNull(manifest) { "Missing manifest" }
            require(documentVersion == VERSION && checksum == null) { "Mixed archive versions" }
            require(metadataBytes <= MAX_METADATA) { "Metadata exceeds 32 MiB" }
            require(MessageDigest.isEqual(hash(bytes), info.documentHash)) { "Backup checksum mismatch" }
            return readDocument(bytes, info.assets).also {
                transfer = Transfer(info.assets, hooks)
                decoded = it
            }
        }

        ZipInputStream(source).use { zip ->
            while (true) {
                hooks.checkCancelled()
                val entry = zip.nextEntry ?: break
                require(!entry.isDirectory && seen.size < MAX_ENTRIES) { "Invalid archive entry count or directory" }
                require(seen.add(entry.name)) { "Duplicate archive entry" }
                when (entry.name) {
                    "manifest.bin" -> {
                        require(checksum == null && documentVersion != 1) { "Mixed archive versions" }
                        val bytes = readBytes(zip, MAX_METADATA - metadataBytes, hooks)
                        metadataBytes += bytes.size
                        manifest = readManifest(bytes)
                    }
                    "document.bin" -> {
                        val version = DataInputStream(zip).readInt()
                        require(version == 1 || version == VERSION) { "Unsupported backup version" }
                        require(version != 1 || manifest == null) { "Mixed archive versions" }
                        require(version != VERSION || checksum == null) { "Mixed archive versions" }
                        if (version == 1) source.limitV1()
                        val prefix = ByteArrayOutputStream().also { DataOutputStream(it).writeInt(version) }.toByteArray()
                        val limit = if (version == 1) MAX_V1 else MAX_METADATA - metadataBytes
                        require(limit >= 4) { "Metadata exceeds limit" }
                        document = prefix + readBytes(zip, limit - 4, hooks)
                        documentVersion = version
                        metadataBytes += document!!.size
                    }
                    "sha256.bin" -> {
                        require(manifest == null && documentVersion != VERSION) { "Mixed archive versions" }
                        source.limitV1()
                        checksum = readBytes(zip, 32, hooks)
                        require(checksum!!.size == 32) { "Invalid checksum length" }
                    }
                    else -> {
                        val archive = decodeV2() // Authenticate and validate all references before staging.
                        val info = requireNotNull(manifest)
                        val index = info.entries[entry.name]
                        require(index != null) { "Unexpected archive entry" }
                        val asset = archive.assets[index]
                        if (entry.size >= 0) require(entry.size == asset.bytes) { "Asset size mismatch" }
                        val bounded = AssetInputStream(zip, asset.bytes, requireNotNull(transfer), hooks)
                        val published = try {
                            val result = stageAsset(asset, bounded)
                            bounded.verify(asset.sha256)
                            validateAsset(result)
                            require(result.mime == asset.mime && result.bytes == asset.bytes &&
                                result.sha256.equals(asset.sha256, ignoreCase = true)) { "Staged asset metadata mismatch" }
                            require(stagedIds.add(result.id)) { "Duplicate staged asset ID" }
                            result
                        } finally {
                            bounded.active = false
                        }
                        staged[asset.id] = published
                    }
                }
                zip.closeEntry()
            }
        }
        if (documentVersion == 1) {
            require(manifest == null && seen == setOf("document.bin", "sha256.bin")) { "Invalid v1 entries" }
            require(source.count <= MAX_V1) { "Compressed v1 archive too large" }
            val bytes = requireNotNull(document) { "Missing document" }
            require(MessageDigest.isEqual(hash(bytes), requireNotNull(checksum) { "Missing checksum" })) { "Backup checksum mismatch" }
            return remap(readV1(bytes), emptyMap())
        }
        val archive = decodeV2()
        require(staged.size == archive.assets.size) { "Missing asset entries" }
        return remap(archive, staged)
    }

    private data class Manifest(val documentHash: ByteArray, val assets: List<Asset>) {
        val entries = assets.indices.associateBy { assetEntry(it) }
    }

    private fun readManifest(bytes: ByteArray): Manifest = DataInputStream(ByteArrayInputStream(bytes)).use { data ->
        require(data.readInt() == VERSION) { "Unsupported manifest version" }
        val documentHash = ByteArray(32); data.readFully(documentHash)
        val count = data.readInt(); require(count in 0..MAX_ENTRIES - 2) { "Too many assets" }
        val assets = List(count) { Asset(data.readUTF(), data.readUTF(), data.readLong(), data.readUTF()) }
        validateAssets(assets)
        require(data.read() == -1) { "Trailing manifest data" }
        Manifest(documentHash, assets)
    }

    private fun writeManifest(assets: List<Asset>, documentHash: ByteArray, out: DataOutputStream) {
        out.writeInt(VERSION)
        out.write(documentHash)
        out.writeInt(assets.size)
        assets.forEach { asset ->
            out.writeUTF(asset.id); out.writeUTF(asset.mime)
            out.writeLong(asset.bytes); out.writeUTF(asset.sha256)
        }
    }

    private fun writeDocument(archive: ArchivedNotebook, out: DataOutputStream) {
        val notebook = archive.notebook
        out.writeInt(VERSION); out.writeUTF(notebook.id); out.writeUTF(notebook.title)
        out.writeLong(notebook.updatedAt); out.writeBoolean(notebook.trashed); out.nullable(notebook.folderId)
        out.writeInt(archive.pages.size)
        archive.pages.forEach { entry ->
            val page = entry.page
            out.writeUTF(page.id); out.writeUTF(page.notebookId); out.writeInt(page.position)
            out.writeUTF(page.paper.name); out.writeLong(page.revision); out.writeBoolean(page.trashed)
            out.nullable(page.pdfAssetId); out.writeInt(page.pdfPageIndex)
            out.writeInt(entry.strokes.size)
            entry.strokes.forEach { stroke ->
                val bytes = StrokeCodec.encode(stroke)
                require(bytes.size <= MAX_STROKE_BYTES)
                out.writeInt(bytes.size); out.write(bytes)
            }
            out.writeInt(entry.elements.size)
            entry.elements.forEach { element ->
                out.writeUTF(element.id); out.writeUTF(element.kind.name)
                out.writeFloat(element.x); out.writeFloat(element.y)
                out.writeFloat(element.width); out.writeFloat(element.height)
                out.writeLong(element.paintOrder); out.nullable(element.assetId)
                val text = Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).encode(java.nio.CharBuffer.wrap(element.text))
                out.writeInt(text.remaining())
                val bytes = ByteArray(text.remaining()); text.get(bytes); out.write(bytes)
                out.writeFloat(element.fontSize); out.writeInt(element.color)
            }
        }
    }

    private fun readDocument(bytes: ByteArray, assets: List<Asset>): ArchivedNotebook =
        DataInputStream(ByteArrayInputStream(bytes)).use { data ->
            require(data.readInt() == VERSION) { "Unsupported document version" }
            val notebook = Notebook(data.readUTF(), data.readUTF(), data.readLong(), data.readBoolean(), data.nullable())
            val count = data.readInt(); require(count in 1..MAX_PAGES) { "Invalid page count" }
            var strokes = 0
            var elements = 0
            val pages = List(count) {
                val page = NotePage(data.readUTF(), data.readUTF(), data.readInt(), Paper.valueOf(data.readUTF()),
                    data.readLong(), data.readBoolean(), data.nullable(), data.readInt())
                val strokeCount = data.readInt(); require(strokeCount in 0..MAX_STROKES - strokes)
                strokes += strokeCount
                val ink = List(strokeCount) { readStroke(data) }
                val elementCount = data.readInt(); require(elementCount in 0..MAX_ELEMENTS - elements)
                elements += elementCount
                val objects = List(elementCount) {
                    val id = data.readUTF(); val kind = ElementKind.valueOf(data.readUTF())
                    val x = data.readFloat(); val y = data.readFloat()
                    val width = data.readFloat(); val height = data.readFloat()
                    val order = data.readLong(); val assetId = data.nullable()
                    val size = data.readInt(); require(size in 0..80_000 && size <= data.available()) { "Invalid text length" }
                    val textBytes = ByteArray(size); data.readFully(textBytes)
                    val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(textBytes)).toString()
                    PageElement(id, kind, x, y, width, height, order, assetId, text, data.readFloat(), data.readInt())
                }
                ArchivedPage(page, ink, objects)
            }
            require(data.read() == -1) { "Trailing document data" }
            ArchivedNotebook(notebook, pages, assets).also { validate(it) }
        }

    /** The original v1 payload layout, including StrokeCodec's PNS1 support, is deliberately retained. */
    private fun readV1(bytes: ByteArray): ArchivedNotebook = DataInputStream(ByteArrayInputStream(bytes)).use { data ->
        require(data.readInt() == 1) { "Unsupported backup version" }
        val title = data.readUTF(); require(title.isNotBlank() && title.length <= 200)
        val updated = data.readLong(); require(updated >= 0)
        val notebookId = newId()
        val count = data.readInt(); require(count in 1..MAX_PAGES)
        var totalStrokes = 0
        val pages = List(count) { position ->
            val paper = Paper.valueOf(data.readUTF())
            val strokeCount = data.readInt(); require(strokeCount in 0..MAX_STROKES - totalStrokes)
            totalStrokes += strokeCount
            ArchivedPage(NotePage(newId(), notebookId, position, paper), List(strokeCount) { readStroke(data) })
        }
        require(data.read() == -1) { "Trailing backup data" }
        ArchivedNotebook(Notebook(notebookId, title, updated), pages).also { validate(it) }
    }

    private fun readStroke(data: DataInputStream): Stroke {
        val size = data.readInt(); require(size in 1..MAX_STROKE_BYTES && size <= data.available())
        val bytes = ByteArray(size); data.readFully(bytes)
        return StrokeCodec.decode(bytes)
    }

    private fun validate(archive: ArchivedNotebook, uniqueStrokes: Boolean = true) {
        validId(archive.notebook.id)
        require(archive.notebook.title.isNotBlank() && archive.notebook.title.length <= 200)
        require(archive.notebook.updatedAt >= 0)
        archive.notebook.folderId?.let { validId(it) }
        require(archive.pages.size in 1..MAX_PAGES)
        validateAssets(archive.assets)
        val assets = archive.assets.associateBy { it.id }
        val pageIds = hashSetOf<String>(); val positions = hashSetOf<Int>()
        val strokeIds = hashSetOf<String>(); val elementIds = hashSetOf<String>()
        var strokes = 0L; var elements = 0L
        archive.pages.forEach { entry ->
            val page = entry.page
            validId(page.id)
            require(pageIds.add(page.id) && positions.add(page.position)) { "Duplicate page" }
            require(page.notebookId == archive.notebook.id && page.position >= 0 && page.revision >= 0 && page.pdfPageIndex >= 0)
            page.pdfAssetId?.let { id ->
                require(assets[id]?.mime.equals("application/pdf", ignoreCase = true)) { "Invalid PDF asset reference" }
            }
            require(page.pdfAssetId != null || page.pdfPageIndex == 0)
            strokes = checkedAdd(strokes, entry.strokes.size.toLong())
            elements = checkedAdd(elements, entry.elements.size.toLong())
            require(strokes <= MAX_STROKES && elements <= MAX_ELEMENTS) { "Too many strokes or elements" }
            entry.strokes.forEach { stroke ->
                validId(stroke.id); validId(stroke.groupId)
                if (uniqueStrokes) require(strokeIds.add(stroke.id)) { "Duplicate stroke ID" }
                require(stroke.paintOrder in 0..MAX_ORDER)
                // Re-run model validation even if a caller mutated a points list after construction.
                Stroke(stroke.id, stroke.tool, stroke.color, stroke.width, stroke.points, stroke.paintOrder, stroke.groupId, stroke.segmentIndex)
                stroke.points.forEach { InkPoint(it.x, it.y, it.pressure, it.timeMillis, it.tilt, it.orientation) }
            }
            entry.elements.forEach { element ->
                validId(element.id); require(elementIds.add(element.id)) { "Duplicate element ID" }
                require(element.paintOrder in 0..MAX_ORDER)
                element.copy() // Validate all finite geometry, text length and font constraints.
                element.assetId?.let { require(it in assets) { "Missing element asset" } }
                if (element.kind == ElementKind.IMAGE) {
                    require(assets[element.assetId]?.mime?.startsWith("image/", ignoreCase = true) == true) { "Invalid image asset reference" }
                }
            }
        }
    }

    private fun validateAssets(assets: List<Asset>) {
        require(assets.size <= MAX_ENTRIES - 2) { "Too many assets" }
        val ids = hashSetOf<String>()
        var total = 0L
        assets.forEach { asset ->
            validateAsset(asset)
            require(ids.add(asset.id)) { "Duplicate asset ID" }
            total = checkedAdd(total, asset.bytes)
        }
    }

    private fun validateAsset(asset: Asset) {
        validId(asset.id)
        require(asset.mime.length in 1..200 && mimePattern.matches(asset.mime)) { "Invalid MIME type" }
        require(asset.bytes > 0 && (asset.mime.equals("application/pdf", ignoreCase = true) || asset.bytes <= MAX_ASSET)) {
            "Invalid asset size (non-PDF maximum 128 MiB)"
        }
        require(shaPattern.matches(asset.sha256)) { "Invalid asset checksum" }
    }

    private fun validId(id: String) {
        require(id.length in 1..100 && id.isNotBlank() && id.none { it.isISOControl() }) { "Invalid ID" }
    }

    private fun remap(archive: ArchivedNotebook, assets: Map<String, Asset>): ArchivedNotebook {
        val ids = mutableMapOf<String, String>()
        fun id(original: String) = ids.getOrPut(original) { newId() }
        val notebook = archive.notebook.copy(id = id(archive.notebook.id))
        val pages = archive.pages.map { entry ->
            val page = entry.page.copy(id = id(entry.page.id), notebookId = notebook.id,
                pdfAssetId = entry.page.pdfAssetId?.let { assets.getValue(it).id })
            val strokes = entry.strokes.map { it.copy(id = id(it.id), groupId = id(it.groupId)) }
            val elements = entry.elements.map { it.copy(id = id(it.id), assetId = it.assetId?.let { original -> assets.getValue(original).id }) }
            ArchivedPage(page, strokes, elements)
        }
        return ArchivedNotebook(notebook, pages, archive.assets.map { assets.getValue(it.id) })
    }

    private fun DataOutputStream.nullable(value: String?) {
        writeBoolean(value != null); if (value != null) writeUTF(value)
    }
    private fun DataInputStream.nullable(): String? = if (readBoolean()) readUTF() else null
    private fun assetEntry(index: Int) = "assets/$index.bin"
    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
    private fun writeEntry(zip: ZipOutputStream, name: String, bytes: ByteArray) {
        zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry()
    }

    private fun metadata(limit: Int = MAX_METADATA, write: (DataOutputStream) -> Unit): ByteArray {
        val buffer = BoundedBuffer(limit)
        DataOutputStream(buffer).use(write)
        return buffer.toByteArray()
    }

    private fun readBytes(input: InputStream, limit: Int, hooks: TransferHooks): ByteArray {
        require(limit >= 0) { "Metadata exceeds limit" }
        val buffer = BoundedBuffer(limit)
        val chunk = ByteArray(64 * 1024)
        while (true) {
            hooks.checkCancelled()
            if (buffer.size() == limit) {
                require(input.read() == -1) { "Expanded metadata exceeds limit" }
                break
            }
            val requested = minOf(chunk.size, limit - buffer.size())
            val n = input.read(chunk, 0, requested)
            if (n < 0) break
            require(n > 0) { "Archive stream made no progress" }
            require(n <= requested) { "Invalid metadata read count" }
            buffer.write(chunk, 0, n)
        }
        return buffer.toByteArray()
    }

    private class MetadataCounter : OutputStream() {
        var size = 0
            private set
        override fun write(value: Int) = add(1)
        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            if (offset < 0 || length < 0 || offset > bytes.size - length) throw IndexOutOfBoundsException()
            add(length)
        }
        private fun add(length: Int) {
            require(length >= 0 && length <= MAX_METADATA - size) { "Metadata exceeds 32 MiB" }
            size += length
        }
    }

    private class BoundedBuffer(private val limit: Int) : ByteArrayOutputStream() {
        init { require(limit >= 0) }
        override fun write(value: Int) {
            require(count < limit) { "Expanded metadata exceeds limit" }; super.write(value)
        }
        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            require(checkedAdd(count.toLong(), length.toLong()) <= limit) { "Expanded metadata exceeds limit" }
            super.write(bytes, offset, length)
        }
    }

    private fun checkedAdd(left: Long, right: Long): Long {
        require(left >= 0 && right >= 0 && left <= Long.MAX_VALUE - right) { "Byte/count total overflow" }
        return left + right
    }

    private class Transfer(assets: List<Asset>, private val hooks: TransferHooks) {
        private val total = assets.fold(0L) { sum, asset -> checkedAdd(sum, asset.bytes) }
        private var completed = 0L
        private var sinceSpaceCheck = 0L
        init {
            hooks.checkCancelled()
            hooks.checkAvailableSpace(total)
            hooks.onProgress(0, total)
        }
        fun advance(bytes: Int) {
            completed = checkedAdd(completed, bytes.toLong())
            require(completed <= total) { "Attachment total exceeds declaration" }
            sinceSpaceCheck = checkedAdd(sinceSpaceCheck, bytes.toLong())
            if (sinceSpaceCheck >= 4L * 1024 * 1024 || completed == total) {
                hooks.checkAvailableSpace(total - completed)
                sinceSpaceCheck = 0
            }
            hooks.onProgress(completed, total)
        }
    }

    private class LimitedInputStream(input: InputStream, private val hooks: TransferHooks) : FilterInputStream(input) {
        private var max = Long.MAX_VALUE
        var count = 0L
            private set
        fun limitV1() {
            max = MAX_V1.toLong()
            require(count <= max) { "Compressed v1 archive too large" }
        }
        override fun read(): Int {
            hooks.checkCancelled()
            val value = `in`.read(); if (value >= 0) checkCount(1); return value
        }
        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            hooks.checkCancelled()
            val n = `in`.read(bytes, offset, length)
            require(length == 0 || n != 0) { "Archive stream made no progress" }
            require(n <= length) { "Invalid archive read count" }
            if (n > 0) checkCount(n)
            return n
        }
        private fun checkCount(n: Int) {
            count = checkedAdd(count, n.toLong())
            require(count <= max) { "Compressed archive too large" }
        }
    }

    /** Does not own the ZIP stream, including when the callback calls use/close/skip. */
    private class AssetInputStream(
        private val zip: InputStream,
        private val size: Long,
        private val transfer: Transfer,
        private val hooks: TransferHooks,
    ) : InputStream() {
        private val digest = MessageDigest.getInstance("SHA-256")
        private var count = 0L
        private var ended = false
        var active = true
        override fun read(): Int {
            val bytes = ByteArray(1)
            return if (read(bytes, 0, 1) == -1) -1 else bytes[0].toInt() and 0xff
        }
        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            check(active) { "Asset stream is no longer valid" }
            hooks.checkCancelled()
            if (offset < 0 || length < 0 || offset > bytes.size - length) throw IndexOutOfBoundsException()
            if (length == 0) return 0
            if (ended) return -1
            if (count == size) {
                require(zip.read() == -1) { "Trailing asset bytes" }
                ended = true
                return -1
            }
            val requested = minOf(length.toLong(), size - count, 64L * 1024).toInt()
            val n = zip.read(bytes, offset, requested)
            require(n > 0) { if (n < 0) "Truncated asset" else "Asset stream made no progress" }
            require(n <= requested) { "Invalid asset read count" }
            digest.update(bytes, offset, n)
            count = checkedAdd(count, n.toLong())
            transfer.advance(n)
            return n
        }
        override fun skip(n: Long): Long {
            val bytes = ByteArray(64 * 1024)
            var skipped = 0L
            while (skipped < n) {
                val count = read(bytes, 0, minOf(bytes.size.toLong(), n - skipped).toInt())
                if (count < 0) break
                skipped = checkedAdd(skipped, count.toLong())
            }
            return skipped
        }
        override fun available(): Int = if (active) minOf(size - count, zip.available().toLong()).toInt() else 0
        override fun close() = Unit
        fun verify(expectedHash: String) {
            require(count == size) { "stageAsset must consume the entire asset" }
            require(read() == -1) { "Trailing asset bytes" }
            require(hex(digest.digest()).equals(expectedHash, ignoreCase = true)) { "Asset checksum mismatch" }
        }
    }
}
