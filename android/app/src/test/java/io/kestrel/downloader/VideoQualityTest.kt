package io.kestrel.downloader

import org.junit.Assert.*
import org.junit.Test

class VideoQualityTest {
    @Test fun explicitQualityDoesNotFallBackToAnyHeight() {
        assertEquals("bestvideo*[height=4320]+bestaudio/best[height=4320]", VideoQuality.formatSelector("4320"))
        assertEquals("bestvideo*[height=8640]+bestaudio/best[height=8640]", VideoQuality.formatSelector("8640"))
        assertEquals("bestvideo*+bestaudio/best", VideoQuality.formatSelector("best"))
    }

    @Test fun findsOnlyTheClosestKnownLowerHeight() {
        assertEquals(2160, VideoQuality.lowerHeight(4320, listOf(360, 2160, 1080, 8640)))
        assertNull(VideoQuality.lowerHeight(4320, listOf(8640, 4320)))
        assertNull(VideoQuality.lowerHeight(4320, emptyList()))
    }

    @Test(expected = IllegalArgumentException::class)
    fun invalidQualityDoesNotFallBackSilently() {
        VideoQuality.formatSelector("invalid")
    }
}
