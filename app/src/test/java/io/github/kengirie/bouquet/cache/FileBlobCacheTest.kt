package io.github.kengirie.bouquet.cache

import io.github.kengirie.bouquet.core.sha256Hex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.random.Random

/** Unit tests for [FileBlobCache]. */
class FileBlobCacheTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val body = "<html>hello</html>".toByteArray()
    private val sha = sha256(body)

    private val author = "a".repeat(64)
    private fun folder() = File(tempFolder.root, "blobs/$author")

    private fun sha256(bytes: ByteArray) = sha256Hex(bytes)

    private fun newCache(maxBytes: Long = 1_000_000) =
        FileBlobCache(rootDir = File(tempFolder.root, "blobs"), maxBytes = maxBytes)

    // ── 1. Empty cache ────────────────────────────────────────────────────

    @Test
    fun `get on empty cache returns null`() = runTest {
        val cache = newCache()
        assertNull(cache.get(author, "0".repeat(64)))
    }

    // ── 2. Set → get round-trip ───────────────────────────────────────────

    @Test
    fun `set then get returns the same body and content type`() = runTest {
        val cache = newCache()
        cache.set(author, sha, body, "text/html; charset=utf-8")
        val got = cache.get(author, sha)
        assertNotNull(got)
        assertArrayEquals(body, got!!.body)
        assertEquals("text/html; charset=utf-8", got.contentType)
    }

    // ── 3. has() reflects state ──────────────────────────────────────────

    @Test
    fun `has reflects state across set`() = runTest {
        val cache = newCache()
        assertFalse(cache.has(author, sha))
        cache.set(author, sha, body, "text/plain")
        assertTrue(cache.has(author, sha))
    }

    @Test
    fun `authors do not see each other's blobs`() = runTest {
        val cache = newCache()
        cache.set(author, sha, body, "text/html")
        assertNull(cache.get("b".repeat(64), sha))
        cache.set("b".repeat(64), sha, body, "text/plain")
        assertEquals("text/html", cache.get(author, sha)?.contentType)
    }

    // ── 5. Path traversal blocked ────────────────────────────────────────

    @Test
    fun `path traversal sha256 throws on get`() = runTest {
        val cache = newCache()
        try {
            cache.get(author, "../etc/passwd")
            fail("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun `path traversal sha256 throws on set`() = runTest {
        val cache = newCache()
        try {
            cache.set(author, "../etc/passwd", "x".toByteArray(), "text/plain")
            fail("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun `path traversal author throws`() = runTest {
        for (author in listOf("..", "", "a".repeat(63), "../" + "a".repeat(61), "a".repeat(64) + "\n")) {
            for (use in listOf<suspend (FileBlobCache) -> Any?>({ it.get(author, sha) }, { it.set(author, sha, body, "text/plain") })) {
                try {
                    use(newCache())
                    fail("expected IllegalArgumentException for '$author'")
                } catch (_: IllegalArgumentException) {
                }
            }
        }
    }

    // ── 6. Invalid hex blocked ────────────────────────────────────────────

    @Test
    fun `non-hex chars are rejected`() = runTest {
        val cache = newCache()
        try {
            cache.get(author, "Z".repeat(64))
            fail("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
        }
    }

    // ── 7. Wrong length blocked ───────────────────────────────────────────

    @Test
    fun `length 63 sha256 is rejected`() = runTest {
        val cache = newCache()
        try {
            cache.get(author, "a".repeat(63))
            fail("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun `length 65 sha256 is rejected`() = runTest {
        val cache = newCache()
        try {
            cache.get(author, "a".repeat(65))
            fail("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
        }
    }

    // ── 8. Mixed case allowed ────────────────────────────────────────────

    @Test
    fun `uppercase hex sha256 is accepted`() = runTest {
        val cache = newCache()
        // Must not throw; result is just null (no entry).
        assertNull(cache.get(author, "ABCDEF0123456789".repeat(4)))
    }

    // ── 9. Missing meta file → null ───────────────────────────────────────

    @Test
    fun `body without meta returns null`() = runTest {
        val root = File(tempFolder.root, "blobs")
        folder().mkdirs()
        File(folder(), sha).writeBytes(body)
        // No meta sidecar.
        val cache = FileBlobCache(root)
        assertNull(cache.get(author, sha))
    }

    // ── 10. Corrupt meta file → null ──────────────────────────────────────

    @Test
    fun `corrupt meta returns null`() = runTest {
        val root = File(tempFolder.root, "blobs")
        folder().mkdirs()
        File(folder(), sha).writeBytes(body)
        File(folder(), "$sha.meta.json").writeText("not json", Charsets.UTF_8)

        val cache = FileBlobCache(root)
        assertNull(cache.get(author, sha))
    }

    // ── 11. Atomic write leaves no .tmp ───────────────────────────────────

    @Test
    fun `set leaves no tmp files behind`() = runTest {
        val root = File(tempFolder.root, "blobs")
        val cache = FileBlobCache(root)
        cache.set(author, sha, body, "text/plain")
        val tmpFiles = folder().listFiles()?.filter { it.name.endsWith(".tmp") } ?: emptyList()
        assertTrue("no tmp files expected, found: $tmpFiles", tmpFiles.isEmpty())
    }

    // ── 12. Random binary bytes round-trip exactly ────────────────────────

    @Test
    fun `random binary bytes round-trip byte-for-byte`() = runTest {
        val cache = newCache()
        val random = Random(0xCAFEBABE)
        val body = ByteArray(8192).also { random.nextBytes(it) }
        cache.set(author, sha256(body), body, "application/octet-stream")
        val got = cache.get(author, sha256(body))
        assertNotNull(got)
        assertArrayEquals(body, got!!.body)
        assertEquals("application/octet-stream", got.contentType)
    }

    // ── 13. Wrong-shape meta JSON → null ──────────────────────────────────

    @Test
    fun `meta with wrong shape returns null`() = runTest {
        val root = File(tempFolder.root, "blobs")
        folder().mkdirs()
        File(folder(), sha).writeBytes(body)
        val cache = FileBlobCache(root)
        for (meta in listOf("{}", "[]", "1", """{"contentType":null}""", """{"contentType":5}""", """{"a":"text/html"}""")) {
            File(folder(), "$sha.meta.json").writeText(meta)
            assertNull(meta, cache.get(author, sha))
        }
    }

    @Test
    fun `a damaged blob is treated as missing until it is saved again`() = runTest {
        val root = File(tempFolder.root, "blobs")
        val cache = FileBlobCache(root)
        for (damaged in listOf(ByteArray(0), body.copyOf(5), body + 0)) {
            cache.set(author, sha, body, "text/html")
            assertNotNull(cache.get(author, sha))
            File(folder(), sha).writeBytes(damaged)
            assertNull("${damaged.size} bytes", cache.get(author, sha))
        }
        cache.set(author, sha, body, "text/html")
        assertArrayEquals(body, cache.get(author, sha)?.body)
    }

    @Test
    fun `upper and lower case spell the same hash`() = runTest {
        val cache = newCache()
        cache.set(author, sha.uppercase(), body, "text/html")
        assertArrayEquals(body, cache.get(author, sha.uppercase())?.body)
    }

    // ── Size limit ────────────────────────────────────────────────────────

    /** 100 bytes that differ for every [i]. */
    private fun blob(i: Int) = ByteArray(100) { i.toByte() }
    private fun hash(i: Int) = sha256(blob(i))

    @Test
    fun `the blobs not used for the longest time make room for new ones`() = runTest {
        val root = File(tempFolder.root, "blobs")
        val cache = FileBlobCache(root, maxBytes = 1_000)
        for (i in 1..10) {
            cache.set(author, hash(i), blob(i), "text/html")
            // Long ago, and the higher the number the more recently.
            File(folder(), hash(i)).setLastModified(1_000_000_000L + i * 60_000L)
        }
        assertEquals(10, (1..10).count { cache.has(author, hash(it)) })
        assertNotNull(cache.get(author, hash(1)))

        cache.set(author, hash(11), blob(11), "text/html")
        val left = (1..11).filter { cache.has(author, hash(it)) }
        assertEquals("the one just read and the newest stay", listOf(1, 6, 7, 8, 9, 10, 11), left)
        assertEquals("nothing else is left behind", left.size * 2, folder().listFiles()!!.size)
    }

    @Test
    fun `blobs from earlier runs count towards the limit`() = runTest {
        val root = File(tempFolder.root, "blobs")
        for (i in 1..20) FileBlobCache(root, maxBytes = 10_000).set(author, hash(i), blob(i), "text/html")
        FileBlobCache(root, maxBytes = 1_000).set(author, hash(21), blob(21), "text/html")
        val blobs = folder().listFiles { f -> f.name.length == 64 }!!
        assertTrue("${blobs.size} blobs", blobs.size <= 10)
        assertTrue(FileBlobCache(root).has(author, hash(21)))
    }

    @Test
    fun `saving the same blob again does not count twice`() = runTest {
        val cache = newCache(maxBytes = 1_000)
        for (i in 1..8) cache.set(author, hash(i), blob(i), "text/html")
        repeat(20) { cache.set(author, hash(1), blob(1), "text/html") }
        assertEquals(8, (1..8).count { cache.has(author, hash(it)) })
    }

    @Test
    fun `the limit is for all authors together`() = runTest {
        val cache = newCache(maxBytes = 1_000)
        val authors = (1..20).map { "%064x".format(it) }
        for ((i, author) in authors.withIndex()) cache.set(author, hash(i), blob(i), "text/html")
        val left = authors.withIndex().count { (i, author) -> cache.has(author, hash(i)) }
        assertTrue("$left left", left in 5..10)
    }

    @Test
    fun `a huge blob does not push out everything else`() = runTest {
        val cache = newCache(maxBytes = 1_000)
        cache.set(author, hash(1), blob(1), "text/html")
        val huge = ByteArray(900)
        cache.set(author, sha256(huge), huge, "video/mp4")
        assertNull(cache.get(author, sha256(huge)))
        assertNotNull(cache.get(author, hash(1)))
    }

    @Test
    fun `saving the same blob many times at once does not count it more than once`() = runBlocking(Dispatchers.IO) {
        val cache = newCache(maxBytes = 1_000)
        for (i in 1..9) cache.set(author, hash(i), blob(i), "text/html")
        List(20) { async { cache.set(author, hash(10), blob(10), "text/html") } }.awaitAll()
        assertEquals(10, (1..10).count { cache.has(author, hash(it)) })
    }

    // ── Trouble with the disk ─────────────────────────────────────────────

    @Test
    fun `what is left of an interrupted write is deleted, but not one in progress`() = runTest {
        folder().mkdirs()
        val abandoned = File(folder(), "${sha}123.tmp").apply { writeText("x"); setLastModified(1_000_000_000L) }
        val inProgress = File(folder(), "${sha}456.tmp").apply { writeText("x") }
        newCache().set(author, sha, body, "text/html")
        assertFalse(abandoned.exists())
        assertTrue(inProgress.exists())
    }

    @Test
    fun `the cache can be cleared while the app runs`() = runTest {
        val cache = newCache()
        cache.set(author, sha, body, "text/html")
        File(tempFolder.root, "blobs").deleteRecursively()
        assertNull(cache.get(author, sha))
        cache.set(author, sha, body, "text/html")
        assertNotNull(cache.get(author, sha))
    }

    @Test
    fun `a cache that cannot be written does not fail`() = runTest {
        val notADirectory = tempFolder.newFile("blobs")
        val cache = FileBlobCache(notADirectory)
        cache.set(author, sha, body, "text/html")
        assertNull(cache.get(author, sha))
    }

    @Test
    fun `the same blob can be saved and read many times at once`() = runBlocking(Dispatchers.IO) {
        val cache = newCache()
        val body = Random(1).nextBytes(200_000)
        val sha = sha256(body)
        cache.set(author, sha, body, "text/html")
        List(40) { i ->
            async {
                if (i % 2 == 0) cache.set(author, sha, body, "text/html")
                assertArrayEquals(body, cache.get(author, sha)?.body)
            }
        }.awaitAll()
        assertEquals(2, folder().listFiles()!!.size)
    }
}
