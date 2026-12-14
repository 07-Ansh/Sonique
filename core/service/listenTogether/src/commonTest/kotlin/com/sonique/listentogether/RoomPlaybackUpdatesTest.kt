package com.sonique.listentogether

import kotlin.test.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.*

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class RoomPlaybackUpdatesTest {
    @Test fun resumeUsesSnapshotTimeInsteadOfAdvancingOldCommandAgain() {
        var elapsed = 1_000L
        val clock = ServerClock { elapsed }
        clock.recordPong(1_000, 100_000, 100_000)
        val old = ListenTogetherState(position = 60_000, lastActionServerTime = 100_000)
        val resumed = old.withSyncState(SyncStatePayload(isPlaying = true, position = 111_000, lastUpdate = 151_000))
        elapsed = 52_100
        assertEquals(111_100, clock.positionAt(resumed.position, resumed.lastActionServerTime, resumed.isPlaying))
    }

    @Test fun broadcastDoesNotCompensateClientToServerTransitTwice() {
        val state = ListenTogetherState().withPlaybackAction(PlaybackActionPayload(
            action = PlaybackActions.PLAY, position = 10_300, capturedAtServerTime = 100_000, serverTime = 100_300))
        assertEquals(100_300, state.lastActionServerTime)
        assertTrue(state.isPlaying)
    }

    @Test fun queueOnlyUpdatesKeepTransportClockAndCanClearQueue() {
        val old = ListenTogetherState(queue = listOf(TrackInfo(id = "a")), position = 12_000,
            lastActionServerTime = 100_000, isPlaying = true)
        val cleared = old.withPlaybackAction(PlaybackActionPayload(action = PlaybackActions.SYNC_QUEUE,
            position = 0, serverTime = 150_000))
        assertTrue(cleared.queue.isEmpty())
        assertEquals(12_000, cleared.position)
        assertEquals(100_000, cleared.lastActionServerTime)
        assertTrue(cleared.isPlaying)
    }

    @Test fun queueAddDoesNotReplaceThePlayingTrack() {
        val old = ListenTogetherState(currentTrack = TrackInfo(id = "playing"))
        val added = TrackInfo(id = "next")
        val state = old.withPlaybackAction(PlaybackActionPayload(action = PlaybackActions.QUEUE_ADD,
            trackInfo = added, queue = listOf(added)))
        assertEquals("playing", state.currentTrack?.id)
        assertEquals(listOf(added), state.queue)
    }

    @Test fun delayedTrackSendCannotBeOvertakenByPlayOrQueue() = runTest {
        val gate = CompletableDeferred<Unit>()
        val sent = mutableListOf<String>()
        val sender = OrderedPlaybackSender(backgroundScope) {
            if (it.action == PlaybackActions.CHANGE_TRACK) gate.await()
            sent += it.action
            true
        }
        listOf(PlaybackActions.CHANGE_TRACK, PlaybackActions.PLAY, PlaybackActions.SYNC_QUEUE).forEach {
            sender.submit(PlaybackActionPayload(action = it))
        }
        runCurrent()
        assertTrue(sent.isEmpty())
        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf("change_track", "play", "sync_queue"), sent)
    }

    @Test fun leavingDiscardsPendingCommandsBeforeAnotherRoom() = runTest {
        val gate = CompletableDeferred<Unit>()
        val sent = mutableListOf<String>()
        val sender = OrderedPlaybackSender(backgroundScope) {
            if (it.trackId == "old") gate.await()
            sent += it.trackId
            true
        }
        sender.submit(PlaybackActionPayload(trackId = "old"))
        sender.submit(PlaybackActionPayload(trackId = "queued"))
        runCurrent()
        sender.clear()
        sender.submit(PlaybackActionPayload(trackId = "new"))
        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf("new"), sent)
    }
}
