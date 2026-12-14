package com.sonique.data.mediaservice

import com.sonique.domain.data.model.browse.album.Track
import com.sonique.domain.manager.PlaybackSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PlaybackPersistenceCoordinatorTest {
    private fun track(id: String) = Track(null, null, null, null, true, false, null, null, id, id, null, null, null, null)
    private fun snapshot(position: Long) = PlaybackSnapshot("b", position, "Saved", listOf(track("a"), track("b")), true, 2, true, true)

    @Test fun restoresQueuePositionAndModes() = runTest {
        val expected = RestoredPlayback(PlaybackSettings(recentPosition = 6543, shuffle = true, repeatMode = 2), track("b"), snapshot(0).tracks)
        var result: RestoredPlayback? = null
        val coordinator = PlaybackPersistenceCoordinator(backgroundScope, backgroundScope, { expected }, {}, { _, e -> throw e })
        coordinator.restore { result = it }
        runCurrent()
        assertEquals(expected, result)
        assertEquals(1, result?.index)
        assertEquals(6543, result?.settings?.recentPosition)
        assertTrue(result!!.settings.shuffle)
        assertEquals(2, result?.settings?.repeatMode)
    }

    @Test fun earlyUserCommandWinsEvenIfDiskReadIgnoresCancellation() = runTest {
        val gate = CompletableDeferred<Unit>()
        var applied = false
        val coordinator = PlaybackPersistenceCoordinator(backgroundScope, backgroundScope, {
            withContext(NonCancellable) { gate.await() }
            RestoredPlayback(PlaybackSettings(), track("old"), listOf(track("old")))
        }, {}, { _, e -> throw e })
        coordinator.restore { applied = true }
        runCurrent()
        coordinator.supersedeRestoration()
        gate.complete(Unit)
        runCurrent()
        assertFalse(applied)
    }

    @Test fun serialWritesRetainNewestSnapshotAndFinishDoesNotWait() = runTest {
        val written = mutableListOf<Long>()
        var concurrent = 0
        val coordinator = PlaybackPersistenceCoordinator(backgroundScope, backgroundScope, { null }, {
            concurrent++
            assertEquals(1, concurrent)
            delay(1000)
            written += it.position
            concurrent--
        }, { _, e -> throw e })
        coordinator.save(snapshot(1))
        runCurrent()
        coordinator.save(snapshot(2))
        coordinator.save(snapshot(3))
        coordinator.finish()
        assertEquals(emptyList(), written)
        testScheduler.advanceTimeBy(2001)
        runCurrent()
        assertEquals(listOf(1L, 3L), written)
    }

    @Test fun failedSaveDoesNotPreventLaterSaves() = runTest {
        val errors = mutableListOf<String>()
        val written = mutableListOf<Long>()
        val coordinator = PlaybackPersistenceCoordinator(backgroundScope, backgroundScope, { null }, {
            if (it.position == 1L) error("disk unavailable")
            written += it.position
        }, { event, _ -> errors += event })
        coordinator.save(snapshot(1)); runCurrent()
        coordinator.save(snapshot(2)); runCurrent()
        assertEquals(listOf("Playback state save failed"), errors)
        assertEquals(listOf(2L), written)
    }

    @Test fun serviceRecreationCanSaveAfterTeardown() = runTest {
        val written = mutableListOf<Long>()
        val coordinator = PlaybackPersistenceCoordinator(backgroundScope, backgroundScope, { null }, { written += it.position }, { _, e -> throw e })
        coordinator.save(snapshot(1)); runCurrent()
        coordinator.finish()
        coordinator.save(snapshot(2)); runCurrent()
        assertEquals(listOf(1L, 2L), written)
    }
}
