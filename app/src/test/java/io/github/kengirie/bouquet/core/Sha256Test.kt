package io.github.kengirie.bouquet.core

import org.junit.Assert.assertEquals
import org.junit.Test

class Sha256Test {
    @Test
    fun `hashes as in FIPS 180-2`() {
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", sha256Hex(ByteArray(0)))
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", sha256Hex("abc".toByteArray()))
    }
}
