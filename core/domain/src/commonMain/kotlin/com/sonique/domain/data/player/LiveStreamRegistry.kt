package com.sonique.domain.data.player

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * In-memory registry of video IDs known to be broadcasting live during the current session.
 * Updated whenever [com.sonique.domain.repository.StreamRepository] resolves a player response.
 */
object LiveStreamRegistry {
    private val _liveVideoIds = MutableStateFlow<Set<String>>(emptySet())

    val liveVideoIds: StateFlow<Set<String>> = _liveVideoIds.asStateFlow()

    fun isLive(videoId: String): Boolean = videoId in _liveVideoIds.value

    fun recordLiveStatus(
        videoId: String,
        isLive: Boolean,
    ) = _liveVideoIds.update { if (isLive) it + videoId else it - videoId }
}
