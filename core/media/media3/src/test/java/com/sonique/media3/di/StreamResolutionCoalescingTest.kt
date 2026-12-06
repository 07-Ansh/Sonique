package com.sonique.media3.di

import com.sonique.domain.data.entities.NewFormatEntity
import com.sonique.domain.extension.now
import com.sonique.domain.extension.plusSeconds
import com.sonique.domain.manager.DataStoreManager
import com.sonique.domain.repository.StreamRepository
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger

class StreamResolutionCoalescingTest {
    @Before
    fun setUp() {
        clearVerifiedStreamUrlCache()
    }

    private val dummyDataStoreManager: DataStoreManager =
        Proxy.newProxyInstance(
            DataStoreManager::class.java.classLoader,
            arrayOf(DataStoreManager::class.java),
        ) { _, method, _ ->
            error("Unexpected DataStoreManager call: ${method.name}")
        } as DataStoreManager

    @Test
    fun concurrentUncachedResolutionsCoalesceSingleGetStreamCall() =
        runBlocking {
            val getStreamCalls = AtomicInteger(0)
            val repo =
                Proxy.newProxyInstance(
                    StreamRepository::class.java.classLoader,
                    arrayOf(StreamRepository::class.java),
                ) { _, method, _ ->
                    when (method.name) {
                        "getNewFormat" -> flowOf<NewFormatEntity?>(null)
                        "getStream" ->
                            flow<String?> {
                                getStreamCalls.incrementAndGet()
                                delay(120)
                                emit("https://cdn.example.com/audio?itag=251")
                            }
                        else -> error("Unexpected method ${method.name}")
                    }
                } as StreamRepository

            val results =
                (1..4)
                    .map {
                        async {
                            resolvePlaybackStreamUri(
                                videoId = "vid_coalesce",
                                isVideo = false,
                                isDownloading = false,
                                dataStoreManager = dummyDataStoreManager,
                                streamRepository = repo,
                            )
                        }
                    }.awaitAll()

            assertEquals(1, getStreamCalls.get())
            assertEquals(
                listOf(
                    "https://cdn.example.com/audio?itag=251",
                    "https://cdn.example.com/audio?itag=251",
                    "https://cdn.example.com/audio?itag=251",
                    "https://cdn.example.com/audio?itag=251",
                ),
                results,
            )
        }

    @Test
    fun recentlyVerifiedCachedUrlSkipsRepeatedIs403HeadProbe() =
        runBlocking {
            val is403Calls = AtomicInteger(0)
            var currentFormat: NewFormatEntity? =
                NewFormatEntity(
                    videoId = "vid_cached",
                    itag = 251,
                    mimeType = "audio/webm",
                    codecs = "opus",
                    bitrate = 128_000,
                    sampleRate = 48_000,
                    contentLength = 1_000_000L,
                    loudnessDb = null,
                    lengthSeconds = 200,
                    playbackTrackingVideostatsPlaybackUrl = null,
                    playbackTrackingAtrUrl = null,
                    playbackTrackingVideostatsWatchtimeUrl = null,
                    cpn = "cpn123",
                    expiredTime = now().plusSeconds(3_600),
                    audioUrl = "https://cdn.example.com/cached251",
                    videoUrl = null,
                )

            val repo =
                Proxy.newProxyInstance(
                    StreamRepository::class.java.classLoader,
                    arrayOf(StreamRepository::class.java),
                ) { _, method, _ ->
                    when (method.name) {
                        "getNewFormat" -> flowOf<NewFormatEntity?>(currentFormat)
                        "is403Url" ->
                            flow<Boolean> {
                                is403Calls.incrementAndGet()
                                emit(false)
                            }
                        "getStream" ->
                            flowOf<String?>("https://cdn.example.com/fresh251")
                        else -> error("Unexpected method ${method.name}")
                    }
                } as StreamRepository

            val first =
                resolvePlaybackStreamUri(
                    videoId = "vid_cached",
                    isVideo = false,
                    isDownloading = false,
                    dataStoreManager = dummyDataStoreManager,
                    streamRepository = repo,
                )
            val second =
                resolvePlaybackStreamUri(
                    videoId = "vid_cached",
                    isVideo = false,
                    isDownloading = false,
                    dataStoreManager = dummyDataStoreManager,
                    streamRepository = repo,
                )

            assertEquals(1, is403Calls.get())
            assertEquals("https://cdn.example.com/cached251?cpn=cpn123", first)
            assertEquals(first, second)

            // Once invalidated (expiredTime in the past), resolution refreshes from getStream.
            currentFormat = currentFormat?.copy(expiredTime = now().plusSeconds(-10))
            val refreshed =
                resolvePlaybackStreamUri(
                    videoId = "vid_cached",
                    isVideo = false,
                    isDownloading = false,
                    dataStoreManager = dummyDataStoreManager,
                    streamRepository = repo,
                )
            assertEquals("https://cdn.example.com/fresh251", refreshed)
        }
}
