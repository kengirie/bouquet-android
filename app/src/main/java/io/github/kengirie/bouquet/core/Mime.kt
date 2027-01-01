package io.github.kengirie.bouquet.core

/**
 * Extension → MIME type lookup, ported verbatim from
 * `bouquet-desktop/src/core/mime.ts`.
 *
 * Keys include the leading dot and are matched case-insensitively against
 * the path's last `.<ext>` segment.
 */
private val MIME_MAP: Map<String, String> = mapOf(
    ".html" to "text/html; charset=utf-8",
    ".htm" to "text/html; charset=utf-8",
    ".css" to "text/css; charset=utf-8",
    ".js" to "application/javascript; charset=utf-8",
    ".mjs" to "application/javascript; charset=utf-8",
    ".json" to "application/json; charset=utf-8",
    ".xml" to "application/xml; charset=utf-8",
    ".svg" to "image/svg+xml",
    ".png" to "image/png",
    ".jpg" to "image/jpeg",
    ".jpeg" to "image/jpeg",
    ".gif" to "image/gif",
    ".webp" to "image/webp",
    ".avif" to "image/avif",
    ".ico" to "image/x-icon",
    ".woff" to "font/woff",
    ".woff2" to "font/woff2",
    ".ttf" to "font/ttf",
    ".otf" to "font/otf",
    ".pdf" to "application/pdf",
    ".wasm" to "application/wasm",
    ".txt" to "text/plain; charset=utf-8",
    ".md" to "text/markdown; charset=utf-8",
    ".webmanifest" to "application/manifest+json",
)

/**
 * Determine the Content-Type for the manifest entry at [path].
 *
 * A known extension decides, and [blossomContentType] is used for the rest.
 * NIP-5A says to forward the Blossom header, but servers often send just
 * `text/plain` for HTML, CSS and JavaScript, which breaks the site. The path is
 * also signed by the site's author, while the header is not. nsite-gateway, by
 * the author of NIP-5A, prefers the extension too.
 *
 * If the header names the same type as the extension, it is forwarded as is,
 * to keep its charset.
 */
fun getContentType(path: String, blossomContentType: String?): String {
    val fromExtension = MIME_MAP["." + path.substringAfterLast('.', "").lowercase()]
    return when {
        fromExtension == null -> blossomContentType ?: "application/octet-stream"
        blossomContentType != null && mediaType(blossomContentType) == mediaType(fromExtension) -> blossomContentType
        else -> fromExtension
    }
}

/** The type without parameters such as the charset. */
private fun mediaType(contentType: String) = contentType.substringBefore(';').trim().lowercase()
