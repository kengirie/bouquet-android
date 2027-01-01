package io.github.kengirie.bouquet.core

import org.junit.Assert.assertEquals
import org.junit.Test

/** Unit tests for [getContentType]. */
class MimeTest {

    @Test
    fun `known extension with no blossom hint returns mapped MIME`() {
        assertEquals(
            "text/html; charset=utf-8",
            getContentType("/index.html", null),
        )
    }

    @Test
    fun `known extension with octet-stream hint prefers mapped MIME`() {
        assertEquals(
            "text/html; charset=utf-8",
            getContentType("/index.html", "application/octet-stream"),
        )
    }

    @Test
    fun `known extension wins over a different blossom hint`() {
        // Pairs that real Blossom servers send.
        assertEquals("text/html; charset=utf-8", getContentType("/index.html", "text/plain; charset=utf-8"))
        assertEquals("text/css; charset=utf-8", getContentType("/assets/style.css", "text/x-asm"))
        assertEquals("application/javascript; charset=utf-8", getContentType("/app.js", "text/x-java"))
        assertEquals("text/plain; charset=utf-8", getContentType("/llms.txt", "text/html"))
        assertEquals("image/png", getContentType("/logo.png", "text/html"))
    }

    @Test
    fun `blossom hint of the same type is kept with its charset`() {
        assertEquals("text/html; charset=Shift_JIS", getContentType("/index.html", "text/html; charset=Shift_JIS"))
        assertEquals("Text/HTML;charset=utf-8", getContentType("/index.html", "Text/HTML;charset=utf-8"))
        assertEquals("text/css", getContentType("/style.css", "text/css"))
    }

    @Test
    fun `dot in a directory name is not an extension`() {
        assertEquals("text/x-readme", getContentType("/site.html/README", "text/x-readme"))
        assertEquals("text/x-readme", getContentType("/html", "text/x-readme"))
    }

    @Test
    fun `unknown extension with no blossom hint returns octet-stream`() {
        assertEquals(
            "application/octet-stream",
            getContentType("/file.xyz", null),
        )
    }

    @Test
    fun `unknown extension with real blossom hint returns blossom hint`() {
        assertEquals(
            "application/x-custom",
            getContentType("/file.xyz", "application/x-custom"),
        )
    }

    @Test
    fun `path with no extension and no blossom hint returns octet-stream`() {
        assertEquals(
            "application/octet-stream",
            getContentType("/foo", null),
        )
    }

    @Test
    fun `case-insensitive extension lookup`() {
        assertEquals(
            "text/html; charset=utf-8",
            getContentType("/foo.HTML", null),
        )
    }

    @Test
    fun `multiple dots only checks last segment`() {
        // .gz is not in the map, so we expect the octet-stream fallback.
        assertEquals(
            "application/octet-stream",
            getContentType("/archive.tar.gz", null),
        )
    }

    @Test
    fun `jpg extension maps to image jpeg`() {
        assertEquals(
            "image/jpeg",
            getContentType("/photo.jpg", null),
        )
    }

    @Test
    fun `jpeg extension maps to image jpeg`() {
        assertEquals(
            "image/jpeg",
            getContentType("/photo.jpeg", null),
        )
    }
}
