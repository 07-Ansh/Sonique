package com.sonique.app.viewModel

import com.sonique.domain.data.model.metadata.Line
import com.sonique.domain.data.model.metadata.Lyrics
import com.sonique.domain.manager.DataStoreManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class LyricsCoordinatorTest {
    private fun lyrics(text: String) = Lyrics(lines = listOf(Line("1000", "0", words = text)), syncType = "LINE_SYNCED")
    private fun request(id: String = "a", video: Boolean = false) = LyricsRequest(id, "Title", "Artist", video, 180)
    private open inner class Backend : LyricsBackend {
        var preferred = DataStoreManager.LRCLIB
        var fallback = true
        val calls = mutableListOf<String>()
        override suspend fun preferences() = preferred to fallback
        override suspend fun fetch(provider: String, request: LyricsRequest): ResolvedLyrics? { calls += provider; return null }
        override suspend fun saved(videoId: String): Lyrics? = null
        override suspend fun save(videoId: String, lyrics: Lyrics) {}
        override suspend fun translate(videoId: String, lyrics: Lyrics): Lyrics? = null
        override suspend fun removeTranslation(videoId: String) {}
    }

    @Test fun preferredSuccessStopsFallbackAndPublishesTranslation() = runTest {
        val backend = object : Backend() {
            override suspend fun fetch(provider: String, request: LyricsRequest): ResolvedLyrics {
                calls += provider
                return ResolvedLyrics(lyrics("original"), LyricsProvider.LRCLIB)
            }
            override suspend fun translate(videoId: String, lyrics: Lyrics) = lyrics("translated")
        }
        val published = mutableListOf<Pair<String, Boolean>>()
        LyricsCoordinator(backgroundScope, backend, { "a" }) { _, text, translated, _ -> published += text.lines!!.first().words to translated }.request(request())
        runCurrent()
        assertEquals(listOf(DataStoreManager.LRCLIB), backend.calls)
        assertEquals(listOf("original" to false, "translated" to true), published)
    }

    @Test fun disabledFallbackUsesOnlyPreferredThenOfflineCache() = runTest {
        val backend = object : Backend() { override suspend fun saved(videoId: String) = lyrics("offline") }.apply { fallback = false }
        val providers = mutableListOf<LyricsProvider>()
        LyricsCoordinator(backgroundScope, backend, { "a" }) { _, _, _, provider -> providers += provider }.request(request())
        runCurrent()
        assertEquals(listOf(DataStoreManager.LRCLIB), backend.calls)
        assertEquals(listOf(LyricsProvider.OFFLINE), providers)
    }

    @Test fun failuresContinueInConfiguredVideoOrder() = runTest {
        val backend = object : Backend() {
            override suspend fun fetch(provider: String, request: LyricsRequest): ResolvedLyrics? {
                calls += provider
                if (provider == DataStoreManager.LRCLIB) error("provider unavailable")
                return if (provider == DataStoreManager.SPOTIFY) ResolvedLyrics(lyrics("found"), LyricsProvider.SPOTIFY) else null
            }
        }
        val published = mutableListOf<LyricsProvider>()
        val failures = mutableListOf<String>()
        LyricsCoordinator(backgroundScope, backend, { "a" }, { event, _ -> failures += event }) { _, _, _, provider -> published += provider }.request(request(video = true))
        runCurrent()
        assertEquals(listOf(DataStoreManager.LRCLIB, DataStoreManager.YOUTUBE, DataStoreManager.BETTER_LYRICS, DataStoreManager.SPOTIFY), backend.calls)
        assertEquals(listOf(LyricsProvider.SPOTIFY), published)
        assertEquals(listOf("Provider lrclib failed"), failures)
    }

    @Test fun cancellationDoesNotTryMoreProviders() = runTest {
        val backend = object : Backend() {
            override suspend fun fetch(provider: String, request: LyricsRequest): ResolvedLyrics? { calls += provider; awaitCancellation() }
        }
        val coordinator = LyricsCoordinator(backgroundScope, backend, { "a" }) { _, _, _, _ -> error("must not publish") }
        coordinator.request(request()); runCurrent(); coordinator.cancel(); runCurrent()
        assertEquals(listOf(DataStoreManager.LRCLIB), backend.calls)
    }

    @Test fun lateTranslationCannotPublishAfterRapidTrackChange() = runTest {
        val gate = CompletableDeferred<Unit>()
        val backend = object : Backend() {
            override suspend fun fetch(provider: String, request: LyricsRequest) = ResolvedLyrics(lyrics(request.videoId), LyricsProvider.LRCLIB)
            override suspend fun translate(videoId: String, lyrics: Lyrics): Lyrics? {
                if (videoId == "a") withContext(NonCancellable) { gate.await() }
                return lyrics("translation-$videoId")
            }
        }
        var active = "a"
        val published = mutableListOf<String>()
        val coordinator = LyricsCoordinator(backgroundScope, backend, { active }) { _, text, _, _ -> published += text.lines!!.first().words }
        coordinator.request(request()); runCurrent()
        active = "b"; coordinator.request(request("b")); runCurrent()
        gate.complete(Unit); runCurrent()
        assertEquals(listOf("a", "b", "translation-b"), published)
    }

    @Test fun staleProviderResultCannotPublishForSameTrackAfterNewRequest() = runTest {
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val backend = object : Backend() {
            override suspend fun fetch(provider: String, request: LyricsRequest): ResolvedLyrics {
                val call = ++calls
                if (call == 1) withContext(NonCancellable) { gate.await() }
                return ResolvedLyrics(lyrics("result-$call"), LyricsProvider.LRCLIB)
            }
        }
        val published = mutableListOf<String>()
        val coordinator = LyricsCoordinator(backgroundScope, backend, { "a" }) { _, text, _, _ -> published += text.lines!!.first().words }
        coordinator.request(request()); runCurrent()
        coordinator.request(request()); runCurrent()
        gate.complete(Unit); runCurrent()
        assertEquals(listOf("result-2"), published)
    }
}
