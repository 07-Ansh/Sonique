package com.sonique.media3

import android.net.Uri
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.sonique.domain.data.model.network.ProxyConfiguration
import com.sonique.domain.data.player.GenericMediaItem
import com.sonique.domain.data.player.GenericMediaMetadata
import com.sonique.domain.data.player.PlayerError
import com.sonique.domain.manager.DataStoreManager
import com.sonique.domain.manager.PlaybackSettings
import com.sonique.domain.manager.PlaybackSettingsState
import com.sonique.domain.manager.PlaybackSettingsStore
import com.sonique.domain.mediaservice.player.MediaPlayerListener
import com.sonique.domain.repository.StreamRepository
import com.sonique.logger.Logger
import com.sonique.media3.di.PlaybackResourceProvider
import com.sonique.media3.di.PlaybackResources
import com.sonique.media3.exoplayer.CrossfadeExoPlayerAdapter
import com.sonique.media3.service.download.DeferredDataSource
import com.sonique.media3.service.mediasourcefactory.MergingMediaSourceFactory
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.PI
import kotlin.math.sin

/** Uses real loopers, ExoPlayers, Media3 sessions and files; no provider/network dependency. */
@UnstableApi
@RunWith(AndroidJUnit4::class)
class PlaybackDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val root = File(context.cacheDir, "playback-test-${UUID.randomUUID()}").apply { mkdirs() }
    private val origins = mutableListOf<ToneHttpServer>()
    private val caches = mutableListOf<SimpleCache>()
    private val players = mutableListOf<CrossfadeExoPlayerAdapter>()
    private val sessions = mutableListOf<MediaSession>()
    private val controllers = mutableListOf<MediaController>()
    private val errors = CopyOnWriteArrayList<PlayerError>()
    private val preferences = stub<DataStoreManager> { name ->
        when (name) {
            "getCrossfadeEnabled" -> flowOf(DataStoreManager.FALSE)
            else -> throw AssertionError("Unexpected preference read: $name")
        }
    }
    private val streams = stub<StreamRepository> { name ->
        when (name) {
            "getNewFormat", "getFormatFlow" -> flowOf(null)
            else -> throw AssertionError("Unexpected stream call: $name")
        }
    }

    private inline fun <reified T> stub(crossinline answer: (String) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            when (method.name) {
                "toString" -> "DeviceTestStub"
                "hashCode" -> 1
                "equals" -> false
                else -> answer(method.name)
            }
        } as T

    private fun provider(store: PlaybackSettingsStore, sourceFactory: ((SimpleCache) -> DataSource.Factory)? = null, beforeCreate: () -> Unit = {}): PlaybackResourceProvider =
        PlaybackResourceProvider(store, {
            assertNotEquals(Looper.getMainLooper(), Looper.myLooper())
            SimpleCache(File(root, UUID.randomUUID().toString()), NoOpCacheEvictor(), StandaloneDatabaseProvider(context))
                .also { synchronized(caches) { caches += it } }
        }, { _, cache ->
            assertNotEquals(Looper.getMainLooper(), Looper.myLooper())
            beforeCreate()
            val source = sourceFactory?.invoke(cache) ?: DefaultDataSource.Factory(context)
            PlaybackResources(cache, MergingMediaSourceFactory(DefaultMediaSourceFactory(source), preferences), null, source)
        })

    private suspend fun player(store: PlaybackSettingsStore, resources: PlaybackResourceProvider = provider(store)) =
        withContext(Dispatchers.Main) {
            Logger.configure(true)
            CrossfadeExoPlayerAdapter(context, scope, preferences, resources, store, AudioAttributes.DEFAULT, streams).also {
                players += it
                it.addListener(object : MediaPlayerListener {
                    override fun onPlayerError(error: PlayerError) { errors += error }
                })
            }
        }

    private suspend fun until(timeout: Long = 15_000, condition: () -> Boolean) {
        withTimeout(timeout) { while (!withContext(Dispatchers.Main) { condition() }) delay(20) }
    }

    private fun tone(id: String, hz: Double = 330.0, seconds: Int = 12): GenericMediaItem {
        val samples = 44_100 * seconds
        val bytes = ByteBuffer.allocate(44 + samples * 2).order(ByteOrder.LITTLE_ENDIAN)
        bytes.put("RIFF".toByteArray()).putInt(36 + samples * 2).put("WAVEfmt ".toByteArray())
        bytes.putInt(16).putShort(1).putShort(1).putInt(44_100).putInt(88_200).putShort(2).putShort(16)
        bytes.put("data".toByteArray()).putInt(samples * 2)
        repeat(samples) { bytes.putShort((sin(2 * PI * hz * it / 44_100) * 6553).toInt().toShort()) }
        val file = File(root, "$id.wav").apply { writeBytes(bytes.array()) }
        return GenericMediaItem(id, Uri.fromFile(file).toString(), GenericMediaMetadata(title = id))
    }

    @After fun cleanup(): Unit = runBlocking {
        withContext(Dispatchers.Main) {
            controllers.forEach { it.release() }
            sessions.forEach { it.release() }
            players.forEach { it.release() }
            scope.cancel()
        }
        withContext(Dispatchers.IO) { origins.forEach { it.close() }; caches.forEach { it.release() }; root.deleteRecursively() }
        Unit
    }

    @Test fun delayedSettingsKeepSessionResponsiveAndApplyBeforePreparation() = runBlocking {
        val gate = CompletableDeferred<PlaybackSettings>()
        val store = PlaybackSettingsStore(flow { emit(gate.await()); awaitCancellation() }, scope)
        val player = player(store)
        val session = withContext(Dispatchers.Main) {
            MediaSession.Builder(context, player.forwardingPlayer).setId(UUID.randomUUID().toString()).build().also { sessions += it }
        }
        val controllerFuture = withContext(Dispatchers.Main) { MediaController.Builder(context, session.token).buildAsync() }
        val controller = controllerFuture.get(5, TimeUnit.SECONDS).also { controllers += it }
        withContext(Dispatchers.Main) {
            assertTrue(controller.isConnected)
            player.setMediaItem(tone("saved"))
            player.setMediaItem(tone("explicit"))
            player.play()
        }
        // A main-looper round trip must complete while the preferences emission is still suspended.
        withTimeout(1_000) { withContext(Dispatchers.Main) { assertFalse(gate.isCompleted) } }
        assertEquals(0, caches.size)
        gate.complete(PlaybackSettings(speed = 1.25f, pitch = 3, skipSilence = true, savePlaybackState = true, shuffle = true, repeatMode = 2))
        until { player.forwardingPlayer.playbackState == Player.STATE_READY }
        withContext(Dispatchers.Main) {
            assertEquals("explicit", player.currentMediaItem?.mediaId)
            assertEquals(1.25f, player.forwardingPlayer.playbackParameters.speed, 0.001f)
            assertEquals(1.1892f, player.forwardingPlayer.playbackParameters.pitch, 0.001f)
            assertTrue(player.skipSilenceEnabled)
            assertTrue(player.shuffleModeEnabled)
            assertEquals(2, player.repeatMode)
            assertTrue(player.playWhenReady)
        }
        assertTrue(errors.toString(), errors.isEmpty())
    }

    @Test fun resourceFailureIsRecoverableAndDoesNotPrepareWithDefaults() = runBlocking {
        val store = PlaybackSettingsStore(flowOf(PlaybackSettings(speed = 1.4f)), scope)
        var unavailable = true
        val resources = provider(store) { if (unavailable) throw IOException("synthetic-private-detail") }
        val player = player(store, resources)
        withContext(Dispatchers.Main) { player.setMediaItem(tone("retry")); player.play() }
        until { errors.isNotEmpty() }
        assertEquals("PLAYBACK_RESOURCES_UNAVAILABLE", errors.first().errorCodeName)
        withContext(Dispatchers.Main) { assertNotEquals(Player.STATE_READY, player.forwardingPlayer.playbackState) }
        unavailable = false
        withContext(Dispatchers.Main) { player.prepare(); player.play() }
        until { player.forwardingPlayer.playbackState == Player.STATE_READY }
        withContext(Dispatchers.Main) { assertEquals(1.4f, player.playbackParameters.speed, 0.001f) }
        assertEquals(1, caches.size)
    }

    @Test fun bufferingDoesNotReportPlayingAndPauseSurvivesPreparation(): Unit = runBlocking {
        val opened = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val store = PlaybackSettingsStore(flowOf(PlaybackSettings()), scope)
        val resources = provider(store, sourceFactory = {
            DataSource.Factory {
                val source = FileDataSource()
                object : DataSource by source {
                    override fun open(dataSpec: DataSpec): Long {
                        opened.countDown()
                        check(resume.await(10, TimeUnit.SECONDS))
                        return source.open(dataSpec)
                    }
                }
            }
        })
        val player = player(store, resources)
        try {
            withContext(Dispatchers.Main) { player.setMediaItem(tone("buffering")); player.play() }
            assertTrue(opened.await(5, TimeUnit.SECONDS))
            withContext(Dispatchers.Main) {
                assertFalse("Buffering is not audible playback", player.isPlaying)
                assertTrue(player.playWhenReady)
                player.pause()
            }
            resume.countDown()
            until { player.forwardingPlayer.playbackState == Player.STATE_READY }
            withContext(Dispatchers.Main) { assertFalse(player.isPlaying); assertFalse(player.playWhenReady); player.play() }
            until { player.isPlaying }
        } finally { resume.countDown() }
    }

    @Test fun concurrentResourceRequestsShareOneCacheAndRejectInvalidProxy() = runBlocking {
        val source = MutableStateFlow(PlaybackSettings(proxy = ProxyConfiguration("", 1080, DataStoreManager.ProxyType.PROXY_TYPE_SOCKS)))
        val store = PlaybackSettingsStore(source, scope)
        val creates = AtomicInteger()
        val resources = provider(store) { creates.incrementAndGet() }
        try { resources.await(); fail("Invalid proxy was silently accepted") } catch (_: IllegalArgumentException) { }
        assertTrue(caches.isEmpty())
        source.value = PlaybackSettings()
        until { store.current?.proxy == null }
        val ready = coroutineScope { (1..8).map { async { resources.await() } }.awaitAll() }
        assertEquals(1, creates.get())
        assertTrue(ready.all { it === ready.first() })
    }

    @Test fun deferredDataSourceRejectsMainThreadAndReadsOnWorker() = runBlocking {
        val item = tone("worker", seconds = 1)
        val source = DeferredDataSource { FileDataSource() }
        withContext(Dispatchers.Main) {
            try { source.open(DataSpec(Uri.parse(item.uri))); fail("Main-thread open succeeded") }
            catch (_: IllegalStateException) { }
        }
        withContext(Dispatchers.IO) {
            assertTrue(source.open(DataSpec(Uri.parse(item.uri))) > 0)
            assertEquals(4, source.read(ByteArray(4), 0, 4))
            source.close()
        }
    }

    @Test fun sessionCanReconnectAfterReleaseWithoutWaitingForSettings() = runBlocking {
        val store = PlaybackSettingsStore(flow { awaitCancellation() }, scope)
        repeat(2) {
            val player = player(store)
            val session = withContext(Dispatchers.Main) {
                MediaSession.Builder(context, player.forwardingPlayer).setId(UUID.randomUUID().toString()).build()
            }
            val future = withContext(Dispatchers.Main) { MediaController.Builder(context, session.token).buildAsync() }
            val controller = future.get(5, TimeUnit.SECONDS)
            withContext(Dispatchers.Main) {
                assertTrue(controller.isConnected)
                assertEquals(Player.STATE_IDLE, controller.playbackState)
                controller.release(); session.release(); player.release(); players.remove(player)
            }
        }
        assertTrue(caches.isEmpty())
    }

    @Test fun controllerSeesReadyAfterAutomaticPlayerSwap(): Unit = runBlocking {
        val store = PlaybackSettingsStore(flowOf(PlaybackSettings()), scope)
        val player = player(store)
        val session = withContext(Dispatchers.Main) {
            MediaSession.Builder(context, player.forwardingPlayer).setId(UUID.randomUUID().toString()).build().also { sessions += it }
        }
        val future = withContext(Dispatchers.Main) { MediaController.Builder(context, session.token).buildAsync() }
        val controller = future.get(5, TimeUnit.SECONDS).also { controllers += it }
        withContext(Dispatchers.Main) {
            player.setMediaItem(tone("first", seconds = 4))
            player.addMediaItem(tone("second", 660.0, 12))
            player.play()
        }
        until(15_000) { controller.currentMediaItem?.mediaId == "second" && player.isPlaying }
        withContext(Dispatchers.Main) {
            assertEquals(Player.STATE_READY, controller.playbackState)
            assertTrue(controller.isPlaying)
            assertNull(controller.playerError)
        }
    }

    @Test fun sessionSeekPositionIsVisibleWithoutWaitingForThePollingCache(): Unit = runBlocking {
        val player = player(PlaybackSettingsStore(flowOf(PlaybackSettings()), scope))
        withContext(Dispatchers.Main) { player.setMediaItem(tone("position")) }
        until { player.forwardingPlayer.playbackState == Player.STATE_READY }
        withContext(Dispatchers.Main) {
            player.forwardingPlayer.seekTo(3456)
            assertEquals(3456L, player.currentPosition)
            assertEquals(3456L, player.contentPosition)
        }
    }

    @Test fun pausedSessionSeeksNotifyTheHandlerWithoutPlaybackProgress(): Unit = runBlocking {
        val player = player(PlaybackSettingsStore(flowOf(PlaybackSettings()), scope))
        withContext(Dispatchers.Main) { player.setMediaItem(tone("paused-seek")) }
        until { player.forwardingPlayer.playbackState == Player.STATE_READY }
        withContext(Dispatchers.Main) { player.pause() }
        until { !player.playWhenReady && !player.isPlaying }
        val seeks = CopyOnWriteArrayList<Long>()
        val session = withContext(Dispatchers.Main) {
            player.addListener(object : MediaPlayerListener {
                override fun onSeek(positionMs: Long) { seeks += positionMs }
            })
            MediaSession.Builder(context, player.forwardingPlayer).setId(UUID.randomUUID().toString()).build().also { sessions += it }
        }
        val future = withContext(Dispatchers.Main) { MediaController.Builder(context, session.token).buildAsync() }
        val controller = future.get(5, TimeUnit.SECONDS).also { controllers += it }
        withContext(Dispatchers.Main) { controller.seekTo(3456) }
        until { seeks.lastOrNull() == 3456L }
        withContext(Dispatchers.Main) { controller.seekTo(4000) }
        until { seeks.lastOrNull() == 4000L }
        withContext(Dispatchers.Main) {
            assertEquals(listOf(3456L, 4000L), seeks.toList())
            assertEquals(4000L, player.currentPosition)
            assertFalse(player.playWhenReady)
            assertFalse(player.isPlaying)
        }
    }

    private suspend fun crossfade(dj: Boolean, pauseAndSeek: Boolean = false, network: Boolean = false, cached: Boolean = false, threeTracks: Boolean = false) {
        val store = PlaybackSettingsStore(flowOf(PlaybackSettings(crossfadeEnabled = true, crossfadeDurationMs = 3000, crossfadeDjMode = dj)), scope)
        val origin = if (network) ToneHttpServer(root).also { origins += it } else null
        val resources = provider(store, sourceFactory = { cache ->
            CacheDataSource.Factory().setCache(cache).setUpstreamDataSourceFactory(DefaultDataSource.Factory(context))
        })
        val first = tone("tone-a", seconds = 30).let { if (origin != null) it.copy(uri = origin.url("tone-a")) else it }
        val second = tone("tone-b", 660.0, 30).let { if (origin != null) it.copy(uri = origin.url("tone-b")) else it }
        if (cached) {
            val source = resources.await().dataSourceFactory as CacheDataSource.Factory
            withContext(Dispatchers.IO) {
                listOf(first, second).forEach { CacheWriter(source.createDataSource(), DataSpec(Uri.parse(it.uri)), null, null).cache() }
                origin!!.close()
            }
        }
        val player = player(store, resources)
        val transitions = CopyOnWriteArrayList<Boolean>()
        withContext(Dispatchers.Main) {
            player.addListener(object : MediaPlayerListener { override fun onCrossfadeStateChanged(isCrossfading: Boolean) { transitions += isCrossfading } })
            // The real player intentionally excludes tracks shorter than 20 seconds from crossfade.
            player.setMediaItem(first); player.addMediaItem(second)
            if (threeTracks) player.addMediaItem(tone("tone-c", 990.0, 30))
            // Start near the fade before audio is prepared, so the recording contains no setup seek gap.
            player.seekTo(22_000); player.play()
        }
        until { player.forwardingPlayer.playbackState == Player.STATE_READY }
        Logger.i("DeviceValidation", "AUDIO_START dj=$dj")
        until(20_000) { transitions.contains(true) }
        if (pauseAndSeek) {
            withContext(Dispatchers.Main) { player.pause() }
            delay(300)
            withContext(Dispatchers.Main) { assertFalse(player.isPlaying); player.seekTo(0); player.play() }
        }
        until(30_000) { player.currentMediaItem?.mediaId == "tone-b" && transitions.lastOrNull() == false }
        until { player.forwardingPlayer.isPlaying }
        val position = withContext(Dispatchers.Main) { player.forwardingPlayer.currentPosition }
        delay(1_000)
        withContext(Dispatchers.Main) {
            assertTrue(player.isPlaying)
            assertTrue("Outgoing stop must not clear the incoming play intent", player.playWhenReady)
            assertEquals("tone-b", player.currentMediaItem?.mediaId)
            assertTrue("Incoming player must survive cancellation and continue decoding", player.forwardingPlayer.currentPosition > position + 500)
            player.pause()
        }
        Logger.i("DeviceValidation", "AUDIO_END dj=$dj")
        assertTrue(errors.toString(), errors.isEmpty())
        if (network) assertTrue("HTTP fixture must be requested", origin!!.requests.get() >= 2)
        if (origin != null && !cached) withContext(Dispatchers.IO) { origin.close() }
    }

    @Test fun normalLiveCrossfade() = runBlocking { crossfade(false, network = true) }
    @Test fun outgoingEndDoesNotSkipTheIncomingTrack() = runBlocking { crossfade(false, threeTracks = true) }
    @Test fun djLiveCrossfade() = runBlocking { crossfade(true, network = true) }
    @Test fun normalCachedCrossfadeWithOriginOffline() = runBlocking { crossfade(false, network = true, cached = true) }
    @Test fun djCachedCrossfadeWithOriginOffline() = runBlocking { crossfade(true, network = true, cached = true) }

    @Test fun normalCrossfadePlaysTwoDistinctTracks() = runBlocking { crossfade(false) }
    @Test fun djCrossfadePlaysTwoDistinctTracks() = runBlocking { crossfade(true) }
    @Test fun pauseAndSeekDuringCrossfadeCanResume() = runBlocking { crossfade(false, true) }
}
