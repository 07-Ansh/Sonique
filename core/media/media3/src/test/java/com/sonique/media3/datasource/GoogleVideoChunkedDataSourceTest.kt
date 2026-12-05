package com.sonique.media3.datasource

import androidx.media3.common.C
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GoogleVideoChunkedDataSourceTest {
    @Test
    fun parseContentRangeTotalParsesBoundedRangesAndRejectsWildcards() {
        assertEquals(79835562L, parseContentRangeTotal("bytes 0-4194303/79835562"))
        assertEquals(3347570L, parseContentRangeTotal("BYTES 0-3347569/3347570"))
        assertNull(parseContentRangeTotal("bytes 0-100/*"))
        assertNull(parseContentRangeTotal("bytes 0-100/0"))
        assertNull(parseContentRangeTotal(null))
    }

    @Test
    fun detectsOnlyUnboundedProgressiveGoogleVideoUrls() {
        val progressive = "https://rr3---sn-qxaeen7l.googlevideo.com/videoplayback?itag=251&cpn=abc"
        assertTrue(isGoogleVideoProgressiveUrl(progressive, C.LENGTH_UNSET.toLong()))
        assertFalse(isGoogleVideoProgressiveUrl(progressive, 1024L))
        assertFalse(isGoogleVideoProgressiveUrl("https://manifest.googlevideo.com/api/manifest/hls_variant/x.m3u8", C.LENGTH_UNSET.toLong()))
        assertFalse(isGoogleVideoProgressiveUrl("https://127.0.0.1:8080/continuous-stream", C.LENGTH_UNSET.toLong()))
        assertFalse(isGoogleVideoProgressiveUrl("file:///sdcard/song.webm", C.LENGTH_UNSET.toLong()))
    }
}
