package io.kestrel.downloader

/** Quality is a requested video height, not a claim about a finished file. */
object VideoQuality {
    fun requestedHeight(quality: String): Int? = quality.toIntOrNull()?.takeIf { it in 1..16384 }

    /** Exact height only: never silently fall through to a lower resolution. */
    fun formatSelector(quality: String): String {
        if (quality == "best") return "bestvideo*+bestaudio/best"
        val height = requireNotNull(requestedHeight(quality)) { "Invalid requested video quality: $quality" }
        return "bestvideo*[height=$height]+bestaudio/best[height=$height]"
    }

    /** Null means no trustworthy video height was reported for this format. */
    fun reportedVideoHeight(height: String?, codec: String?): Int? {
        if (codec.isNullOrBlank() || codec.equals("none", true) || codec.equals("NA", true)) return null
        return height?.trim()?.toIntOrNull()?.takeIf { it in 1..16384 }
    }

    fun lowerHeight(requested: Int, available: List<Int>): Int? =
        available.filter { it in 1 until requested }.maxOrNull()
}
