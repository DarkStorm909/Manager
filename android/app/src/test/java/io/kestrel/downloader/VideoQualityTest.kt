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

    @Test fun onlyVideoFormatsWithKnownHeightAreReported() {
        assertEquals(4320, VideoQuality.reportedVideoHeight("4320", "av01.0"))
        assertNull(VideoQuality.reportedVideoHeight("NA", "av01.0"))
        assertNull(VideoQuality.reportedVideoHeight("4320", "none"))
        assertNull(VideoQuality.reportedVideoHeight("4320", "NA"))
        assertNull(VideoQuality.reportedVideoHeight("0", "av01.0"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun invalidQualityDoesNotFallBackSilently() {
        VideoQuality.formatSelector("invalid")
    }
}
