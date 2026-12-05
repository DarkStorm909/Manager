package io.kestrel.downloader

/** Quality is a requested video height, not a claim about a finished file. */
object VideoQuality {
    fun requestedHeight(quality: String): Int? = quality.toIntOrNull()?.takeIf { it in 1..16384 }

    /** Exact height only: never silently fall through to a lower resolution. */
    fun formatSelector(quality: String, videoOnly: Boolean = false): String {
        if (quality == "best") return if (videoOnly) "bestvideo" else "bestvideo*+bestaudio/best"
        val height = requireNotNull(requestedHeight(quality)) { "Invalid requested video quality: $quality" }
        return if (videoOnly) "bestvideo[height=$height]" else "bestvideo*[height=$height]+bestaudio/best[height=$height]"
    }

    /** Accept seconds, MM:SS or HH:MM:SS, including a fractional seconds component. */
    fun trimSeconds(value: String): Double? {
        val parts = value.trim().split(':')
        if (parts.size !in 1..3 || parts.any { it.isEmpty() }) return null
        if (parts.dropLast(1).any { !it.matches(Regex("[0-9]+")) }) return null
        if (!parts.last().matches(Regex("[0-9]+(?:\\.[0-9]+)?"))) return null
        val nums = parts.map { it.toDoubleOrNull() ?: return null }
        if (nums.any { !it.isFinite() } || (nums.size > 1 && nums.last() >= 60) ||
            (nums.size == 3 && nums[1] >= 60)) return null
        return nums.fold(0.0) { acc, n -> acc * 60 + n }
    }

    /** Null means no trustworthy video height was reported for this format. */
    fun reportedVideoHeight(height: String?, codec: String?): Int? {
        if (codec.isNullOrBlank() || codec.equals("none", true) || codec.equals("NA", true)) return null
        return height?.trim()?.toIntOrNull()?.takeIf { it in 1..16384 }
    }

    fun lowerHeight(requested: Int, available: List<Int>): Int? =
        available.filter { it in 1 until requested }.maxOrNull()
}
