package com.sonique.listentogether

internal fun ListenTogetherState.withSyncState(p: SyncStatePayload) = copy(
    currentTrack = p.currentTrack,
    isPlaying = p.isPlaying,
    position = p.position,
    queue = p.queue,
    // The position is already advanced by the server. Never reuse an earlier command's clock.
    lastActionServerTime = p.lastUpdate,
)

internal fun ListenTogetherState.withPlaybackAction(p: PlaybackActionPayload): ListenTogetherState {
    val queueOnly = p.action in setOf(PlaybackActions.SYNC_QUEUE, PlaybackActions.QUEUE_ADD,
        PlaybackActions.QUEUE_REMOVE, PlaybackActions.QUEUE_CLEAR)
    val changesQueue = queueOnly || p.action == PlaybackActions.CHANGE_TRACK
    return copy(
        currentTrack = p.trackInfo?.takeIf { p.action == PlaybackActions.CHANGE_TRACK } ?: currentTrack,
        isPlaying = when (p.action) {
            PlaybackActions.PAUSE -> false
            PlaybackActions.PLAY -> true
            else -> isPlaying
        },
        position = if (queueOnly) position else p.position,
        queue = if (changesQueue) p.queue else queue,
        // The server has already compensated transport latency to serverTime.
        // Queue-only messages do not change the position's reference timestamp.
        lastActionServerTime = if (queueOnly) lastActionServerTime else
            p.serverTime.takeIf { it > 0 } ?: p.capturedAtServerTime,
    )
}
