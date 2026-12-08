package org.papernative.notes.data

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import org.papernative.model.*
import java.io.*
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive

class AttachmentStore(private val context: Context) {
    private val root = File(context.filesDir, "assets").apply { mkdirs() }
    fun file(id: String): File {
        require(id.matches(Regex("[a-f0-9-]{36}")))
        return File(root, id)
    }
    fun displayName(uri: Uri): String {
        val queried = try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (_: Exception) { null }
        return (queried?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: "Document").take(200)
    }

    /** knownBytes is an exact length, if available; null means streaming until EOF. */
    suspend fun copy(
        uri: Uri,
        mime: String,
        knownBytes: Long? = null,
        onProgress: (completedBytes: Long, totalBytes: Long?) -> Unit = { _, _ -> },
    ): Asset = context.contentResolver.openInputStream(uri).use {
        publish(requireNotNull(it), mime, knownBytes, onProgress)
    }

    /**
     * Only an explicit PDF MIME is exempt from the 128 MiB guard. In particular, octet-stream
     * imports remain bounded before the existing caller's PNG/JPEG sniff-and-relabel step.
     * Does not close input; failures/cancellation remove the unpublished temporary file.
     * Progress callbacks run synchronously and may throw to abort. Available space is checked on
     * the actual staging volume, initially and every 4 MiB, reserving a small 1 MiB margin.
     */
    suspend fun publish(
        input: InputStream,
        mime: String,
        knownBytes: Long? = null,
        onProgress: (completedBytes: Long, totalBytes: Long?) -> Unit = { _, _ -> },
    ): Asset {
        coroutineContext.ensureActive()
        require(knownBytes == null || knownBytes > 0) { "Invalid declared file length" }
        val maximum = if (mime.equals("application/pdf", ignoreCase = true)) Long.MAX_VALUE else MAX_NON_PDF
        require(knownBytes == null || knownBytes <= maximum) { "Non-PDF file exceeds 128 MiB" }
        val limit = knownBytes ?: maximum
        checkSpace(knownBytes ?: SPACE_INTERVAL)
        onProgress(0, knownBytes)
        val id = newId()
        val temp = File(root, "$id.tmp")
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        var sinceSpaceCheck = 0L
        try {
            FileOutputStream(temp).use { out ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    coroutineContext.ensureActive()
                    // Avoid limit - total + 1 (overflows at Long.MAX_VALUE). Probe EOF separately.
                    if (total == limit) {
                        require(input.read() == -1) { "File exceeds declared length or non-PDF 128 MiB limit" }
                        break
                    }
                    val requested = minOf(buffer.size.toLong(), limit - total).toInt()
                    val n = input.read(buffer, 0, requested)
                    if (n < 0) break
                    require(n > 0) { "File stream made no progress" }
                    require(n <= requested) { "Invalid file read count" }
                    total = checkedAdd(total, n.toLong())
                    sinceSpaceCheck = checkedAdd(sinceSpaceCheck, n.toLong())
                    out.write(buffer, 0, n)
                    digest.update(buffer, 0, n)
                    if (sinceSpaceCheck >= SPACE_INTERVAL) {
                        checkSpace(knownBytes?.let { it - total } ?: SPACE_INTERVAL)
                        sinceSpaceCheck = 0
                    }
                    onProgress(total, knownBytes)
                }
                require(total > 0) { "Empty file" }
                require(knownBytes == null || total == knownBytes) { "Truncated file" }
                coroutineContext.ensureActive()
                checkSpace(0)
                out.fd.sync()
            }
            coroutineContext.ensureActive()
            val asset = Asset(id, mime, total, digest.digest().joinToString("") { "%02x".format(it) })
            check(temp.renameTo(file(id))) { "Cannot publish attachment" }
            return asset
        } finally {
            temp.delete()
        }
    }

    private fun checkSpace(remaining: Long) {
        val available = root.usableSpace
        // Subtract rather than adding reserve to an untrusted Long length.
        require(remaining >= 0 && available >= SPACE_RESERVE && remaining <= available - SPACE_RESERVE) {
            "Not enough available space for attachment"
        }
    }
    private fun checkedAdd(left: Long, right: Long): Long {
        require(left >= 0 && right >= 0 && left <= Long.MAX_VALUE - right) { "File byte count overflow" }
        return left + right
    }
    fun deleteUnreferenced(asset: Asset) { file(asset.id).delete() }

    private companion object {
        const val MAX_NON_PDF = 128L * 1024 * 1024
        const val SPACE_INTERVAL = 4L * 1024 * 1024
        const val SPACE_RESERVE = 1024L * 1024
    }
}
