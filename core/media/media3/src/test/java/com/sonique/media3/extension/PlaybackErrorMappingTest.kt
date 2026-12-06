package com.sonique.media3.extension

import androidx.media3.common.PlaybackException
import com.sonique.domain.data.player.PlayerConstants
import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackErrorMappingTest {
    @Test
    fun mapsMedia3TimeoutAndIoErrorsToDomainConstants() {
        assertEquals(
            PlayerConstants.ERROR_CODE_TIMEOUT,
            mapPlaybackErrorCode(PlaybackException.ERROR_CODE_TIMEOUT),
        )
        assertEquals(
            PlayerConstants.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            mapPlaybackErrorCode(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED),
        )
        assertEquals(
            PlayerConstants.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            mapPlaybackErrorCode(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT),
        )
        assertEquals(
            PlayerConstants.ERROR_CODE_IO_BAD_HTTP_STATUS,
            mapPlaybackErrorCode(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS),
        )
    }

    @Test
    fun preservesOtherPlaybackErrorCodes() {
        assertEquals(
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            mapPlaybackErrorCode(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED),
        )
    }
}
