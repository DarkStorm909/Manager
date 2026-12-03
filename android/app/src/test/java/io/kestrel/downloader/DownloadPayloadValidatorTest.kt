package io.kestrel.downloader

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class DownloadPayloadValidatorTest {
    private fun invalid(name: String, content: ByteArray): Boolean {
        val dir = createTempDir(prefix = "payload-test-")
        return try {
            val file = File(dir, name).apply { writeBytes(content) }
            DownloadPayloadValidator.isInvalid(file)
        } finally { dir.deleteRecursively() }
    }

    @Test fun rejectsDisguisedHtmlAndErrors() {
        assertTrue(invalid("image.jpg", "\uFEFF  <!DOCTYPE html><html>login</html>".toByteArray()))
        assertTrue(invalid("image.png.part", "{\"error\":\"denied\"}".toByteArray()))
        assertTrue(invalid("archive.zip", "Forbidden".toByteArray()))
        assertTrue(invalid("file.pdf", byteArrayOf()))
    }

    @Test fun acceptsKnownBinarySignatures() {
        assertFalse(invalid("a.jpg", byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0)))
        assertFalse(invalid("a.png.part", byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)))
        assertFalse(invalid("a.gif", "GIF89a".toByteArray()))
        assertFalse(invalid("a.webp", "RIFF0000WEBP".toByteArray()))
        assertFalse(invalid("a.pdf", "%PDF-1.7".toByteArray()))
        assertFalse(invalid("a.zip", byteArrayOf(0x50, 0x4b, 0x05, 0x06)))
        assertFalse(invalid("page.html", "<!doctype html>".toByteArray()))
    }
}
