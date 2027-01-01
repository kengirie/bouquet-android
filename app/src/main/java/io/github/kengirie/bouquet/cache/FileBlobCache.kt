package io.github.kengirie.bouquet.cache

import io.github.kengirie.bouquet.core.BlobCacheAdapter
import io.github.kengirie.bouquet.core.CachedBlob
import io.github.kengirie.bouquet.core.sha256Hex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Content-addressed file-backed blob cache.
 *
 * Storage layout (one pair of files per blob):
 *   `<rootDir>/<author>/<sha256>`            raw binary body (exact bytes)
 *   `<rootDir>/<author>/<sha256>.meta.json`  sidecar JSON metadata
 *
 * Path-traversal safety: every caller-supplied author and sha256 must match
 * `^[0-9a-f]{64}$` (case-insensitive). Anything else throws
 * [IllegalArgumentException].
 *
 * A blob that no longer matches its hash, for example because the device lost
 * power while it was written, is treated as missing.
 *
 * No TTL: blobs are immutable by sha256. Once they take up more than
 * [maxBytes], the ones not used for the longest time are deleted. One that would
 * take up more than a quarter of that is not saved at all.
 * `set` is tolerant of overwrites (write-then-rename) even though in
 * production a given sha256 should only ever map to one body.
 */
class FileBlobCache(
    private val rootDir: File,
    private val maxBytes: Long = 200L * 1024 * 1024,
) : BlobCacheAdapter {

    private val writeLock = Mutex()

    /** Bytes of all blobs, or null until the first [set] has counted them. */
    private var totalBytes: Long? = null

    override suspend fun get(author: String, sha256: String): CachedBlob? = withContext(Dispatchers.IO) {
        val blobFile = blobPath(author, sha256)
        val metaFile = metaPath(blobFile)
        if (!metaFile.exists() || !blobFile.exists()) return@withContext null

        try {
            val contentType = Json.parseToJsonElement(metaFile.readText()).jsonObject["contentType"] as? JsonPrimitive
            if (contentType == null || !contentType.isString) {
                System.err.println("[FileBlobCache] meta for $sha256 has no content type")
                return@withContext null
            }
            val body = blobFile.readBytes()
            if (sha256Hex(body) != sha256.lowercase()) {
                System.err.println("[FileBlobCache] $sha256 is damaged")
                return@withContext null
            }
            blobFile.setLastModified(System.currentTimeMillis())
            CachedBlob(body, contentType.content)
        } catch (e: Exception) {
            System.err.println("[FileBlobCache] failed to read $sha256: ${e.message}")
            null
        }
    }

    /** Does nothing if the files cannot be written, for example because the disk is full. */
    override suspend fun set(author: String, sha256: String, body: ByteArray, contentType: String) {
        val blobFile = blobPath(author, sha256)
        if (body.size > maxBytes / 4) return
        withContext(Dispatchers.IO) {
            try {
                writeLock.withLock {
                    blobFile.parentFile?.mkdirs()
                    val replacedBytes = blobFile.length()
                    write(blobFile, body)
                    write(metaPath(blobFile), buildJsonObject { put("contentType", contentType) }.toString().toByteArray())
                    countAndTrim(body.size - replacedBytes)
                }
            } catch (e: IOException) {
                System.err.println("[FileBlobCache] failed to save $sha256: ${e.message}")
            }
        }
    }

    private fun countAndTrim(addedBytes: Long) {
        if (totalBytes == null) deleteAbandonedFiles()
        totalBytes = totalBytes?.plus(addedBytes)
        if ((totalBytes ?: Long.MAX_VALUE) <= maxBytes) return

        // Count again, because Android may have cleared the folder meanwhile.
        val blobs = blobs()
        var left = blobs.sumOf { it.length() }
        totalBytes = left
        if (left <= maxBytes) return

        // Read the dates once: they may change while we sort. And make some room
        // at once, so that not every further blob leads here.
        for ((blob, _) in blobs.map { it to it.lastModified() }.sortedBy { it.second }) {
            if (left <= maxBytes / 4 * 3) break
            left -= blob.length()
            blob.delete()
            metaPath(blob).delete()
        }
        totalBytes = left
    }

    /** Deletes what is left of blobs that were being written when the app was killed. */
    private fun deleteAbandonedFiles() {
        val anHourAgo = System.currentTimeMillis() - 3_600_000
        files().filter { it.name.endsWith(".tmp") && it.lastModified() < anHourAgo }.forEach { it.delete() }
    }

    private fun blobs(): List<File> = files().filter { HASH_REGEX.matches(it.name) }

    private fun files(): List<File> = rootDir.listFiles().orEmpty().flatMap { it.listFiles().orEmpty().toList() }

    /** Test helper: true iff both the blob and its metadata sidecar exist. */
    suspend fun has(author: String, sha256: String): Boolean = withContext(Dispatchers.IO) {
        val blobFile = blobPath(author, sha256)
        blobFile.exists() && metaPath(blobFile).exists()
    }

    private fun blobPath(author: String, sha256: String): File {
        require(HASH_REGEX.matches(author) && HASH_REGEX.matches(sha256)) {
            "[FileBlobCache] expected 64 hex digits each for the author and the blob"
        }
        return File(File(rootDir, author.lowercase()), sha256.lowercase())
    }

    private fun metaPath(blobFile: File) = File(blobFile.path + ".meta.json")

    /** Writes a file in one step, so that nobody ever reads half of it. */
    private fun write(to: File, bytes: ByteArray) {
        val tmp = File.createTempFile(to.name, ".tmp", to.parentFile)
        try {
            tmp.writeBytes(bytes)
            atomicMove(tmp, to)
        } finally {
            tmp.delete()
        }
    }

    private fun atomicMove(from: File, to: File) {
        try {
            Files.move(
                from.toPath(),
                to.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                from.toPath(),
                to.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }

    companion object {
        private val HASH_REGEX = Regex("^[0-9a-f]{64}$", RegexOption.IGNORE_CASE)
    }
}
