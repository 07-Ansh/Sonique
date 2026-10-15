package com.sonique.app.viewModel

import com.sonique.domain.data.entities.TranslatedLyricsEntity
import com.sonique.domain.data.model.metadata.Lyrics
import com.sonique.domain.manager.DataStoreManager
import com.sonique.domain.repository.LyricsCanvasRepository
import com.sonique.domain.utils.Resource
import com.sonique.domain.utils.toLyrics
import com.sonique.domain.utils.toLyricsEntity
import com.sonique.domain.utils.toSyncedLyrics
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull

internal class RepositoryLyricsBackend(private val settings: DataStoreManager, private val repository: LyricsCanvasRepository) : LyricsBackend {
    override suspend fun preferences() = settings.lyricsProvider.first() to settings.lyricsAutoFallback.first()

    override suspend fun fetch(provider: String, request: LyricsRequest): ResolvedLyrics? {
        if (provider == DataStoreManager.YOUTUBE) {
            val result = repository.getYouTubeCaption(settings.youtubeSubtitleLanguage.first(), request.videoId).firstOrNull()
            return if (result is Resource.Success) result.data?.let { ResolvedLyrics(it.first, LyricsProvider.YOUTUBE, it.second) } else null
        }
        val result = when (provider) {
            DataStoreManager.BETTER_LYRICS -> repository.getBetterLyrics(request.artist, request.title, request.duration).firstOrNull()
            DataStoreManager.LRCLIB -> repository.getLrclibLyricsData(request.artist, request.title, request.duration).firstOrNull()
            DataStoreManager.SPOTIFY -> repository.getSpotifyLyrics(settings, "${request.title} ${request.artist}", request.duration).firstOrNull()
            else -> null
        }
        val source = when (provider) {
            DataStoreManager.BETTER_LYRICS -> LyricsProvider.BETTER_LYRICS
            DataStoreManager.SPOTIFY -> LyricsProvider.SPOTIFY
            else -> LyricsProvider.LRCLIB
        }
        return if (result is Resource.Success) result.data?.let { ResolvedLyrics(it, source) } else null
    }

    override suspend fun saved(videoId: String) = repository.getSavedLyrics(videoId).firstOrNull()?.toLyrics()
    override suspend fun save(videoId: String, lyrics: Lyrics) = repository.insertLyrics(lyrics.toLyricsEntity(videoId))

    override suspend fun translate(videoId: String, lyrics: Lyrics): Lyrics? {
        if (settings.useAITranslation.first() != DataStoreManager.TRUE || settings.aiApiKey.first().isBlank()) return null
        val language = settings.translationLanguage.first()
        repository.getSavedTranslatedLyrics(videoId, language).firstOrNull()?.let { return it.toLyrics() }
        val input = if (lyrics.syncType == "RICH_SYNCED") lyrics.toSyncedLyrics() else lyrics
        val result = repository.getAITranslationLyrics(input, language).firstOrNull { it is Resource.Success && it.data != null }
        return result?.data?.also {
            repository.insertTranslatedLyrics(TranslatedLyricsEntity(videoId = videoId, language = language, error = false, lines = it.lines, syncType = it.syncType))
        }
    }

    override suspend fun removeTranslation(videoId: String) = repository.removeTranslatedLyrics(videoId, settings.translationLanguage.first())
}
