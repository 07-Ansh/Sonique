package com.sonique.domain.manager

import com.sonique.domain.data.model.network.ProxyConfiguration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** A consistent view of one preferences emission. Keys and defaults live in DataStoreManagerImpl. */
data class PlaybackSettings(
    val skipSilence: Boolean = false,
    val normalizeVolume: Boolean = false,
    val savePlaybackState: Boolean = false,
    val shuffle: Boolean = false,
    val repeatMode: Int = 0,
    val speed: Float = 1f,
    val pitch: Int = 0,
    val cacheSizeMb: Int = 2048,
    val proxy: ProxyConfiguration? = null,
    val saveRecentSong: Boolean = true,
    val recentMediaId: String = "",
    val recentPosition: Long = 0,
    val playlistName: String = "",
    val endlessQueue: Boolean = false,
    val killServiceOnExit: Boolean = true,
    val keepServiceAlive: Boolean = false,
    val autoCheckForUpdates: Boolean = true,
    val combineLiked: Boolean = false,
    val crossfadeEnabled: Boolean = false,
    val crossfadeDurationMs: Int = 5000,
    val crossfadeDjMode: Boolean = true,
    val crossfadeSkipAlbum: Boolean = false,
    val audioEffects: com.sonique.domain.data.player.AudioEffects = com.sonique.domain.data.player.AudioEffects.NONE,
)

sealed interface PlaybackSettingsState {
    data object Loading : PlaybackSettingsState
    data class Ready(val settings: PlaybackSettings) : PlaybackSettingsState
    data class Failed(val cause: Throwable) : PlaybackSettingsState
}

/** Never reads disk from callers. Failed reads are observable and retried without substituting defaults. */
class PlaybackSettingsStore(source: Flow<PlaybackSettings>, scope: CoroutineScope) {
    private val mutableState = MutableStateFlow<PlaybackSettingsState>(PlaybackSettingsState.Loading)
    val state: StateFlow<PlaybackSettingsState> = mutableState.asStateFlow()
    val current: PlaybackSettings? get() = (state.value as? PlaybackSettingsState.Ready)?.settings

    init {
        scope.launch {
            while (true) {
                try {
                    source.collect { mutableState.value = PlaybackSettingsState.Ready(it) }
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    mutableState.value = PlaybackSettingsState.Failed(e)
                    delay(1_000)
                }
            }
        }
    }

    suspend fun awaitLoaded(): PlaybackSettings = when (val result = state.first { it !is PlaybackSettingsState.Loading }) {
        is PlaybackSettingsState.Ready -> result.settings
        is PlaybackSettingsState.Failed -> throw result.cause
        PlaybackSettingsState.Loading -> error("Settings still loading")
    }
}
