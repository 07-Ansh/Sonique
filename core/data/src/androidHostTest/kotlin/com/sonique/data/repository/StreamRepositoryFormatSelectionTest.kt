package com.sonique.data.repository

import com.sonique.common.ITAG
import com.sonique.kotlinytmusicscraper.models.response.PlayerResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class StreamRepositoryFormatSelectionTest {
    private fun format(
        itag: Int,
        bitrate: Int,
        width: Int? = null,
        url: String? = "https://example.com/$itag",
    ) = PlayerResponse.StreamingData.Format(
        itag = itag,
        url = url,
        mimeType = if (width == null) "audio/webm" else "video/mp4",
        bitrate = bitrate,
        width = width,
        height = if (width != null) 720 else null,
        contentLength = null,
        quality = "",
        fps = if (width == null) null else 30,
        qualityLabel = null,
        averageBitrate = bitrate,
        audioQuality = if (width == null) "AUDIO_QUALITY_MEDIUM" else null,
        approxDurationMs = null,
        audioSampleRate = if (width == null) 48_000 else null,
        audioChannels = if (width == null) 2 else null,
        loudnessDb = null,
        lastModified = null,
        signatureCipher = null,
    )

    @Test
    fun highQualitySelectionWithoutPremiumFallsBackToHighestBitrateAudioInsteadOfVideoOnlyOr48k() {
        val formats =
            listOf(
                format(itag = 139, bitrate = 48_000, width = null),
                format(itag = ITAG.AUDIO_OPUS_MEDIUM, bitrate = 128_000, width = null),
                format(itag = ITAG.AUDIO_OPUS_LOW, bitrate = 64_000, width = null),
                format(itag = ITAG.VIDEO_1080P, bitrate = 2_500_000, width = 1920),
            )

        val selected = selectAudioFormat(formats, preferredAudioItag = ITAG.AUDIO_OPUS_HIGH)
        assertEquals(ITAG.AUDIO_OPUS_MEDIUM, selected?.itag)
    }

    @Test
    fun highQualitySelectionPrefersTwinItagBeforeLowerBitrateAudio() {
        val formats =
            listOf(
                format(itag = ITAG.AUDIO_OPUS_MEDIUM, bitrate = 128_000, width = null),
                format(itag = ITAG.AUDIO_AAC_HIGH, bitrate = 256_000, width = null),
            )

        val selected = selectAudioFormat(formats, preferredAudioItag = ITAG.AUDIO_OPUS_HIGH)
        assertEquals(ITAG.AUDIO_AAC_HIGH, selected?.itag)
    }

    @Test
    fun exactPreferredAudioItagWinsWhenPresent() {
        val formats =
            listOf(
                format(itag = ITAG.AUDIO_OPUS_LOW, bitrate = 64_000, width = null),
                format(itag = ITAG.AUDIO_OPUS_MEDIUM, bitrate = 128_000, width = null),
            )

        val selected = selectAudioFormat(formats, preferredAudioItag = ITAG.AUDIO_OPUS_LOW)
        assertEquals(ITAG.AUDIO_OPUS_LOW, selected?.itag)
    }

    @Test
    fun fallbackForAudioNeverSelectsVideoOnlyOverMuxed() {
        val formats =
            listOf(
                format(itag = ITAG.VIDEO_1080P, bitrate = 2_500_000, width = 1920),
                format(itag = ITAG.MUXED_360P, bitrate = 500_000, width = 640),
            )

        val selected = selectFallbackFormat(formats, isVideo = false)
        assertEquals(ITAG.MUXED_360P, selected?.itag)
    }

    @Test
    fun videoFormatFallsBackFromPreferredTo720pAndIgnoresNullUrls() {
        val formats =
            listOf(
                format(itag = ITAG.VIDEO_1080P, bitrate = 2_500_000, width = 1920, url = null),
                format(itag = ITAG.VIDEO_360P, bitrate = 500_000, width = 640),
                format(itag = ITAG.VIDEO_720P, bitrate = 1_200_000, width = 1280),
            )

        val selected = selectVideoFormat(formats, preferredVideoItag = ITAG.VIDEO_1080P)
        assertEquals(ITAG.VIDEO_720P, selected?.itag)
        assertNull(selectAudioFormat(listOf(format(itag = ITAG.VIDEO_720P, bitrate = 1_200_000, width = 1280)), ITAG.AUDIO_OPUS_MEDIUM))
    }
}
