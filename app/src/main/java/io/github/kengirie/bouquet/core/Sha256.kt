package io.github.kengirie.bouquet.core

import java.security.MessageDigest

/** The SHA-256 hash of [bytes] in lowercase hex. */
internal fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
