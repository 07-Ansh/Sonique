package com.sonique.domain.mediaservice.handler

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RadioQueueTrimTest {
    @Test
    fun leavesQueueUntouchedUntilHistoryCrossesTrimThreshold() {
        for (currentIndex in 0..RadioQueueTrim.TRIM_ABOVE_HISTORY) {
            assertEquals(0, RadioQueueTrim.countToDropFromFront(currentIndex, queueSize = 300))
        }
        assertEquals(0, RadioQueueTrim.countToDropFromFront(currentIndex = 160, queueSize = 90))
    }

    @Test
    fun trimsOnlyRealRadiosAndNeverPickedLists() {
        assertTrue(RadioQueueTrim.appliesTo(PlaylistType.RADIO, "RDAMVMdQw4w9WgXcQ"))
        assertTrue(RadioQueueTrim.appliesTo(PlaylistType.RADIO, "RDEMabc"))
        assertTrue(RadioQueueTrim.appliesTo(PlaylistType.RADIO, "RDATabc"))
        assertFalse(RadioQueueTrim.appliesTo(PlaylistType.RADIO, null))
        assertFalse(RadioQueueTrim.appliesTo(PlaylistType.RADIO, "PLabc"))
        assertFalse(RadioQueueTrim.appliesTo(PlaylistType.RADIO, "RDCLAK5uy_abc"))
        assertFalse(RadioQueueTrim.appliesTo(PlaylistType.RADIO, "VLRDCLAK5uy_abc"))
        assertFalse(RadioQueueTrim.appliesTo(PlaylistType.PLAYLIST, "RDAMVMabc"))
        assertFalse(RadioQueueTrim.appliesTo(null, "RDAMVMabc"))
    }

    @Test
    fun cutsMirroredQueueOnlyWhenRemovedTracksLeadIt() {
        val queue = listOf("a", "b", "a", "c", "d")
        assertEquals(
            listOf("a", "c", "d"),
            RadioQueueTrim.afterFrontRemoved(queue, listOf("a", "b")) { it },
        )
        assertEquals(
            listOf("c", "d"),
            RadioQueueTrim.afterFrontRemoved(queue, listOf("a", "b", "a")) { it },
        )
        assertNull(RadioQueueTrim.afterFrontRemoved(queue, listOf("b", "a")) { it })
        assertNull(RadioQueueTrim.afterFrontRemoved(queue, listOf("a", "c")) { it })
        assertNull(RadioQueueTrim.afterFrontRemoved(listOf("a"), listOf("a", "b")) { it })
    }

    @Test
    fun keepsPlayingTrackAndKeptHistoryBehindIt() {
        for (currentIndex in 121..400) {
            val queueSize = currentIndex + 50
            val drop = RadioQueueTrim.countToDropFromFront(currentIndex, queueSize)
            assertEquals(currentIndex - RadioQueueTrim.KEEP_HISTORY, drop)
            assertTrue(currentIndex - drop == RadioQueueTrim.KEEP_HISTORY)
        }
    }
}
