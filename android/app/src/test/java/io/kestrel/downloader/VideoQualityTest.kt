package io.kestrel.downloader

import org.junit.Assert.*
import org.junit.Test

class VideoQualityTest {
    @Test fun explicitQualityDoesNotFallBackToAnyHeight() {
        assertEquals("bestvideo*[height=4320]+bestaudio/best[height=4320]", VideoQuality.formatSelector("4320"))
        assertEquals("bestvideo*[height=8640]+bestaudio/best[height=8640]", VideoQuality.formatSelector("8640"))
        assertEquals("bestvideo*+bestaudio/best", VideoQuality.formatSelector("best"))
    }

    @Test fun fallbackChainPrefersExactThenLowerThenBest() {
        assertEquals("bestvideo*[height=4320]+bestaudio/best[height=4320]/bestvideo*[height<4320]+bestaudio/best[height<4320]/bestvideo*+bestaudio/best", VideoQuality.formatSelector("4320", allowFallback = true))
        assertEquals("bestvideo[height=8640]/bestvideo[height<8640]/bestvideo", VideoQuality.formatSelector("8640", videoOnly = true, allowFallback = true))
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

    @Test fun videoOnlySelectorNeverFallsBackToMuxedVideo() {
        assertEquals("bestvideo", VideoQuality.formatSelector("best", videoOnly = true))
        assertEquals("bestvideo[height=1080]", VideoQuality.formatSelector("1080", videoOnly = true))
    }

    @Test fun validatesTrimTimes() {
        assertEquals(30.5, VideoQuality.trimSeconds("30.5")!!, 0.001)
        assertEquals(75.0, VideoQuality.trimSeconds("01:15")!!, 0.001)
        assertEquals(3723.0, VideoQuality.trimSeconds("01:02:03")!!, 0.001)
        assertNull(VideoQuality.trimSeconds("00:99"))
        assertNull(VideoQuality.trimSeconds("nope"))
        assertNull(VideoQuality.trimSeconds("-1"))
    }

    @Test fun fetchedSourceSizesShowRangeAndUnknowns() {
        val range = VideoQuality.sourceSizeRange(listOf(SourceSize(100, false), SourceSize(250, true), null))!!
        assertEquals(100L, range.min)
        assertEquals(250L, range.max)
        assertTrue(range.approximate)
        assertTrue(range.incomplete)
        assertNull(VideoQuality.sourceSizeRange(listOf(null)))
        val exact = VideoQuality.sourceSizeRange(listOf(SourceSize(42, false)))!!
        assertEquals(42L, exact.min)
        assertFalse(exact.approximate)
        assertFalse(exact.incomplete)
    }

    @Test(expected = IllegalArgumentException::class)
    fun invalidQualityDoesNotFallBackSilently() {
        VideoQuality.formatSelector("invalid")
    }
}
