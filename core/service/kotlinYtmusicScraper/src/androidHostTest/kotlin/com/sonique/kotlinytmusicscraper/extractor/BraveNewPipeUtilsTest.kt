package com.sonique.kotlinytmusicscraper.extractor

import com.sonique.common.ITAG
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BraveNewPipeUtilsTest {
    @Test
    fun hasRequiredItagsAcceptsAudioOnlyStreamsWithoutVideo() {
        val audioOnly = listOf(ITAG.AUDIO_OPUS_MEDIUM to "https://example.com/251")
        assertTrue(audioOnly.hasRequiredItags())

        val lowAudioOnly = listOf(ITAG.AUDIO_OPUS_LOW to "https://example.com/250")
        assertTrue(lowAudioOnly.hasRequiredItags())
    }

    @Test
    fun hasRequiredItagsRejectsVideoOnlyOrEmptyStreams() {
        val videoOnly = listOf(ITAG.VIDEO_720P to "https://example.com/136")
        assertFalse(videoOnly.hasRequiredItags())
        assertFalse(emptyList<Pair<Int, String>>().hasRequiredItags())
    }
}
