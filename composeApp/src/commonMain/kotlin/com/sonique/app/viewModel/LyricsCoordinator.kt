package com.sonique.app.viewModel

import com.sonique.domain.data.model.metadata.Lyrics
import com.sonique.domain.manager.DataStoreManager
import com.sonique.logger.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlin.math.abs

internal data class LyricsRequest(val videoId: String, val title: String, val artist: String, val isVideo: Boolean, val duration: Int, val provider: String? = null)
internal data class ResolvedLyrics(val lyrics: Lyrics, val provider: LyricsProvider, val translated: Lyrics? = null)

internal interface LyricsBackend {
    suspend fun preferences(): Pair<String, Boolean>
    suspend fun fetch(provider: String, request: LyricsRequest): ResolvedLyrics?
    suspend fun saved(videoId: String): Lyrics?
    suspend fun save(videoId: String, lyrics: Lyrics)
    suspend fun translate(videoId: String, lyrics: Lyrics): Lyrics?
    suspend fun removeTranslation(videoId: String)
}

/** One job owns provider selection, fallback, translation, and publication for a request. */
internal class LyricsCoordinator(
    private val scope: CoroutineScope,
    private val backend: LyricsBackend,
    private val currentVideoId: () -> String?,
    private val onError: (String, Throwable) -> Unit = { event, error -> Logger.e("Lyrics", event, error) },
    private val publish: (LyricsRequest, Lyrics, Boolean, LyricsProvider) -> Unit,
) {
    private var generation = 0L
    private var job: Job? = null

    fun cancel() { generation++; job?.cancel(); job = null }

    fun request(request: LyricsRequest) {
        cancel()
        val expected = generation
        fun isCurrent() = generation == expected && currentVideoId() == request.videoId
        job = scope.launch {
            try {
                val (preferred, fallback) = backend.preferences()
                val base = if (request.isVideo) listOf(DataStoreManager.YOUTUBE, DataStoreManager.BETTER_LYRICS, DataStoreManager.LRCLIB, DataStoreManager.SPOTIFY)
                    else listOf(DataStoreManager.BETTER_LYRICS, DataStoreManager.LRCLIB, DataStoreManager.YOUTUBE, DataStoreManager.SPOTIFY)
                val first = request.provider ?: preferred
                val providers = if (fallback) listOf(first) + base.filter { it != first } else listOf(first)
                var resolved: ResolvedLyrics? = null
                for (provider in providers) {
                    currentCoroutineContext().ensureActive()
                    if (!isCurrent()) return@launch
                    try {
                        resolved = backend.fetch(provider, request)?.takeIf { !it.lyrics.lines.isNullOrEmpty() }
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        onError("Provider $provider failed", e)
                    }
                    if (resolved != null) break
                }
                currentCoroutineContext().ensureActive()
                if (!isCurrent()) return@launch
                val result = resolved ?: backend.saved(request.videoId)?.takeIf { !it.lines.isNullOrEmpty() }
                    ?.let { ResolvedLyrics(it, LyricsProvider.OFFLINE) } ?: return@launch
                currentCoroutineContext().ensureActive()
                if (!isCurrent()) return@launch
                publish(request, result.lyrics, false, result.provider)
                backend.save(request.videoId, result.lyrics)
                val translated = result.translated ?: backend.translate(request.videoId, result.lyrics)
                currentCoroutineContext().ensureActive()
                if (!isCurrent() || translated == null) return@launch
                if (translationMatches(result.lyrics, translated)) {
                    publish(request, translated, true, if (result.translated != null) result.provider else LyricsProvider.AI)
                } else backend.removeTranslation(request.videoId)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                onError("Lyrics resolution failed", e)
            }
        }
    }

    private fun translationMatches(original: Lyrics, translated: Lyrics): Boolean {
        val lines = translated.lines ?: return true
        var outOfSync = 0
        original.lines?.forEach { line ->
            val time = line.startTimeMs.toLongOrNull() ?: 0L
            lines.minByOrNull { abs((it.startTimeMs.toLongOrNull() ?: 0L) - time) }?.let {
                if (abs((it.startTimeMs.toLongOrNull() ?: 0L) - time) > 1000L) outOfSync++
                if (it.words == line.words) outOfSync++
            }
        }
        return outOfSync <= 5
    }
}
