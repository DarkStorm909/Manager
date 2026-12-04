package io.kestrel.downloader

import java.io.File
import java.util.Locale

/** Reject common web error pages and invalid payloads for known binary file types. */
internal object DownloadPayloadValidator {
    fun isInvalid(file: File): Boolean {
        if (!file.isFile) return true
        val ext = file.name.removeSuffix(".part").substringAfterLast('.', "").lowercase(Locale.ROOT)
        return try {
            val bytes = ByteArray(4096)
            val count = file.inputStream().use { it.read(bytes) }
            if (count <= 0) return true
            if (ext == "html" || ext == "htm") return false
            val text = String(bytes, 0, count, Charsets.UTF_8)
                .removePrefix("\uFEFF").trimStart().lowercase(Locale.ROOT)
            if (text.startsWith("<!doctype html") || text.startsWith("<html") ||
                (text.startsWith("<!--") && text.contains("<html")) ||
                (text.contains("<head") && text.contains("<body"))) return true
            fun starts(vararg prefix: Int): Boolean = count >= prefix.size &&
                prefix.indices.all { (bytes[it].toInt() and 255) == prefix[it] }
            val valid = when (ext) {
                "jpg", "jpeg" -> starts(0xff, 0xd8, 0xff)
                "png" -> starts(0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
                "gif" -> starts(0x47, 0x49, 0x46, 0x38) && count >= 6 &&
                    (bytes[4] == '7'.code.toByte() || bytes[4] == '9'.code.toByte()) && bytes[5] == 'a'.code.toByte()
                "webp" -> starts(0x52, 0x49, 0x46, 0x46) && count >= 12 &&
                    String(bytes, 8, 4, Charsets.US_ASCII) == "WEBP"
                "pdf" -> starts(0x25, 0x50, 0x44, 0x46, 0x2d)
                "zip", "apk" -> starts(0x50, 0x4b, 0x03, 0x04) || starts(0x50, 0x4b, 0x05, 0x06) || starts(0x50, 0x4b, 0x07, 0x08)
                else -> true
            }
            !valid
        } catch (_: Exception) {
            true
        }
    }
}
