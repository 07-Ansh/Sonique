package com.sonique.data.listentogether

import com.sonique.domain.mediaservice.handler.SimpleMediaState
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RoomSeekDetectionTest {
    @Test fun explicitPausedSeekPublishesWithoutAProgressBaseline() {
        assertTrue(shouldPublishRoomSeek(SimpleMediaState.Progress(30_000, isSeek = true), null, 0, false))
    }

    @Test fun explicitSmallSeekIsNotDiscardedByTheJumpThreshold() {
        assertTrue(shouldPublishRoomSeek(SimpleMediaState.Progress(30_500, isSeek = true), 30_000, 100, false))
    }

    @Test fun ordinaryProgressDoesNotPublishASeek() {
        assertFalse(shouldPublishRoomSeek(SimpleMediaState.Progress(30_100), 30_000, 100, true))
        assertFalse(shouldPublishRoomSeek(SimpleMediaState.Progress(30_000), null, 100, false))
    }

    @Test fun platformsWithoutExplicitEventsRetainLargeJumpDetection() {
        assertTrue(shouldPublishRoomSeek(SimpleMediaState.Progress(40_000), 30_000, 100, true))
        assertFalse(shouldPublishRoomSeek(SimpleMediaState.Progress(30_000), 30_000, 5_000, false))
    }
}
