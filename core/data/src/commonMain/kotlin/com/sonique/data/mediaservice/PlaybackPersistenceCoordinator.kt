package com.sonique.data.mediaservice

import com.sonique.domain.data.model.browse.album.Track
import com.sonique.domain.manager.PlaybackSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

internal data class PlaybackSnapshot(
    val mediaId: String, val position: Long, val playlistName: String, val tracks: List<Track>,
    val shuffle: Boolean, val repeat: Int, val saveQueue: Boolean, val saveModes: Boolean,
)

internal data class RestoredPlayback(val settings: PlaybackSettings, val track: Track, val tracks: List<Track>) {
    val index: Int get() = tracks.indexOfFirst { it.videoId == track.videoId }.coerceAtLeast(0)
}

/** Player-thread ownership for restore decisions; the writer never reads a player or mutable queue. */
internal class PlaybackPersistenceCoordinator(
    private val playerScope: CoroutineScope,
    writerScope: CoroutineScope,
    private val read: suspend () -> RestoredPlayback?,
    private val write: suspend (PlaybackSnapshot) -> Unit,
    private val onError: (String, Throwable) -> Unit,
) {
    private var revision = 0L
    private var restoreJob: Job? = null
    private val saves = Channel<PlaybackSnapshot>(Channel.CONFLATED)

    init {
        writerScope.launch {
            for (snapshot in saves) {
                try { write(snapshot) }
                catch (e: Exception) {
                    if (e is CancellationException) throw e
                    onError("Playback state save failed", e)
                }
            }
        }
    }

    fun supersedeRestoration() {
        revision++
        restoreJob?.cancel()
        restoreJob = null
    }

    fun restore(apply: (RestoredPlayback) -> Unit) {
        restoreJob?.cancel()
        val expectedRevision = revision
        restoreJob = playerScope.launch {
            try {
                val restored = read() ?: return@launch
                if (revision != expectedRevision) return@launch
                restoreJob = null
                apply(restored)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                onError("Playback restore failed", e)
            }
        }
    }

    fun save(snapshot: PlaybackSnapshot) {
        saves.trySend(snapshot.copy(tracks = snapshot.tracks.toList()))
    }

    /** Drain the latest captured save in the independent writer scope, without waiting on teardown. */
    fun finish() {
        supersedeRestoration()
        saves.close()
    }
}
