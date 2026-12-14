package com.sonique.domain.mediaservice.player

import com.sonique.domain.data.player.AudioEffects
import com.sonique.domain.data.player.EightDEffect
import com.sonique.domain.data.player.GenericMediaItem
import com.sonique.domain.data.player.GenericPlaybackParameters
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

 
interface MediaPlayerInterface {
     
    fun play()

    fun pause()

    fun stop()

    fun seekTo(positionMs: Long)

    fun seekTo(
        mediaItemIndex: Int,
        positionMs: Long,
    )

    fun seekBack()

    fun seekForward()

    fun seekToNext()

    fun seekToPrevious()

    fun seekToPreviousMediaItem()

    fun prepare()

     
    fun setMediaItem(mediaItem: GenericMediaItem)

    fun addMediaItem(mediaItem: GenericMediaItem)

    fun addMediaItems(mediaItems: List<GenericMediaItem>) {
        mediaItems.forEach { addMediaItem(it) }
    }

    fun addMediaItem(
        index: Int,
        mediaItem: GenericMediaItem,
    )

    fun removeMediaItem(index: Int)

    /**
     * Removes `[fromIndex, toIndex)` of already-played tracks as a single operation, invoking [onRemoved]
     * with the list of removed media IDs (or empty list when refused).
     */
    fun removeMediaItems(
        fromIndex: Int,
        toIndex: Int,
        onRemoved: (removedIds: List<String>) -> Unit = {},
    ) {
        onRemoved(emptyList())
    }

    fun moveMediaItem(
        fromIndex: Int,
        toIndex: Int,
    )

    fun moveShuffledItem(
        fromShuffledIndex: Int,
        toShuffledIndex: Int,
    ) = Unit

    fun clearMediaItems()

    fun replaceMediaItem(
        index: Int,
        mediaItem: GenericMediaItem,
    )

    fun getMediaItemAt(index: Int): GenericMediaItem?

    fun getCurrentMediaTimeLine(): List<GenericMediaItem>

    fun getUnshuffledIndex(shuffledIndex: Int): Int

     
    val isPlaying: Boolean
    val currentPosition: Long
    val duration: Long
    val bufferedPosition: Long
    val bufferedPercentage: Int
    val currentMediaItem: GenericMediaItem?
    val currentMediaItemIndex: Int
    val mediaItemCount: Int
    val contentPosition: Long
    val playbackState: Int

     
    fun hasNextMediaItem(): Boolean

    fun hasPreviousMediaItem(): Boolean

     
    var shuffleModeEnabled: Boolean
    var repeatMode: Int
    var playWhenReady: Boolean
    var playbackParameters: GenericPlaybackParameters

     
    val audioSessionId: Int
    var volume: Float
    var skipSilenceEnabled: Boolean

    fun setAudioEffects(effects: AudioEffects) = Unit

    fun setEightD(effect: EightDEffect?) = Unit

    val eightDAvailable: StateFlow<Boolean>
        get() = MutableStateFlow(false)

    var albumTrackIds: Set<String>
        get() = emptySet()
        set(_) {}

    var crossfadeSuppressed: Boolean
        get() = false
        set(_) {}

     
    fun addListener(listener: MediaPlayerListener)

    fun removeListener(listener: MediaPlayerListener)

     
    fun release()
}

