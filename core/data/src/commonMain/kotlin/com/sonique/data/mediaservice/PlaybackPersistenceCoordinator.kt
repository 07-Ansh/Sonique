package com.sonique.data.mediaservice

import com.sonique.domain.data.model.browse.album.Track
import com.sonique.domain.manager.PlaybackSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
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
    @Volatile
    private var playRequested = false
    private var activeRestore: CompletableDeferred<RestoredPlayback?>? = null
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
        playRequested = false
        restoreJob?.cancel()
        restoreJob = null
        activeRestore?.cancel()
        activeRestore = null
    }

    fun restore(apply: (RestoredPlayback) -> Unit) {
        restoreWithPlayRequest { restored, _ -> apply(restored) }
    }

    fun restoreWithPlayRequest(onReady: suspend (RestoredPlayback, playWhenReady: Boolean) -> Unit) {
        restoreJob?.cancel()
        activeRestore?.cancel()
        val expectedRevision = revision
        val deferred = CompletableDeferred<RestoredPlayback?>()
        activeRestore = deferred
        restoreJob = playerScope.launch {
            try {
                val restored = read()
                if (revision != expectedRevision || restored == null) {
                    deferred.complete(null)
                    return@launch
                }
                restoreJob = null
                activeRestore = null
                onReady(restored, playRequested)
                deferred.complete(restored)
            } catch (e: Exception) {
                if (deferred.isActive) deferred.complete(null)
                if (e is CancellationException) throw e
                onError("Playback restore failed", e)
            } finally {
                if (deferred.isActive) deferred.complete(null)
            }
        }
    }

    suspend fun requestPlayAndAwait(onReady: suspend (RestoredPlayback) -> Unit): Boolean {
        playRequested = true
        val inFlight = activeRestore
        if (inFlight != null) {
            return try {
                inFlight.await() != null
            } catch (_: CancellationException) {
                false
            }
        }
        val expectedRevision = revision
        val restored =
            try {
                read()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                onError("Playback restore failed", e)
                return false
            }
        if (restored == null || revision != expectedRevision) return false
        onReady(restored)
        return true
    }

    fun save(snapshot: PlaybackSnapshot) {
        saves.trySend(snapshot.copy(tracks = snapshot.tracks.toList()))
    }

    /** The app-scoped writer survives service teardown and can accept saves after service recreation. */
    fun finish() {
        supersedeRestoration()
    }
}
