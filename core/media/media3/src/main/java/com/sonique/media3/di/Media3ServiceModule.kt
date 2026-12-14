package com.sonique.media3.di

import android.app.Activity
import android.content.Context
import android.content.Context.BIND_AUTO_CREATE
import android.content.Intent
import android.content.ServiceConnection
import android.os.Looper
import android.os.IBinder
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.DatabaseProvider
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultLoadControl.DEFAULT_MAX_BUFFER_MS
import androidx.media3.exoplayer.DefaultLoadControl.DEFAULT_MIN_BUFFER_MS
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.SilenceSkippingAudioProcessor
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.flac.FlacExtractor
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import com.sonique.common.Config.CANVAS_CACHE
import com.sonique.common.Config.DOWNLOAD_CACHE
import com.sonique.common.Config.MAIN_PLAYER
import com.sonique.common.Config.PLAYER_CACHE
import com.sonique.common.Config.SERVICE_SCOPE
import com.sonique.common.MERGING_DATA_TYPE
import com.sonique.domain.data.player.LiveStreamRegistry
import com.sonique.domain.extension.now
import com.sonique.domain.manager.PlaybackSettingsStore
import com.sonique.domain.manager.DataStoreManager
import com.sonique.domain.mediaservice.handler.DownloadHandler
import com.sonique.domain.mediaservice.handler.MediaPlayerHandler
import com.sonique.domain.mediaservice.player.MediaPlayerInterface
import com.sonique.domain.repository.CacheRepository
import com.sonique.domain.repository.HomeRepository
import com.sonique.domain.repository.LocalPlaylistRepository
import com.sonique.domain.repository.PlaylistRepository
import com.sonique.domain.repository.SearchRepository
import com.sonique.domain.repository.SongRepository
import com.sonique.domain.repository.StreamRepository
import com.sonique.domain.repository.buildPlaybackUrl
import com.sonique.logger.Logger
import com.sonique.media3.datasource.GoogleVideoChunkedDataSource
import com.sonique.media3.exoplayer.CrossfadeExoPlayerAdapter
import com.sonique.media3.extension.isFullyCached
import com.sonique.media3.repository.CacheRepositoryImpl
import com.sonique.media3.service.SimpleMediaService
import com.sonique.media3.service.callback.SimpleMediaSessionCallback
import com.sonique.media3.service.download.DownloadUtils
import com.sonique.media3.service.mediasourcefactory.LiveStreamAwareLoadErrorHandlingPolicy
import com.sonique.media3.service.mediasourcefactory.LiveStreamDetectedException
import com.sonique.media3.service.mediasourcefactory.MergingMediaSourceFactory
import com.sonique.media3.service.mediasourcefactory.liveStreamDataSourceFactory
import com.sonique.media3.utils.CoilBitmapLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.lastOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import org.koin.android.ext.koin.androidApplication
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.loadKoinModules
import org.koin.core.qualifier.named
import org.koin.dsl.module
import java.net.Proxy
import kotlin.time.Duration.Companion.seconds

/**
 * Required repository first initialization
 */
@UnstableApi
private val mediaServiceModule =
    module {
        // Service
        // CoroutineScope for service
        single<CoroutineScope>(
            createdAtStart = true,
            qualifier = named(SERVICE_SCOPE),
        ) {
            CoroutineScope(Dispatchers.Main + SupervisorJob())
        }
        // Cache
        single<DatabaseProvider>(
            createdAtStart = true,
        ) {
            provideDatabaseProvider(androidContext())
        }
        // Settings-dependent resources are initialized only when a loader needs them.
        single {
            val context = androidContext()
            val settings = get<PlaybackSettingsStore>()
            val database = get<DatabaseProvider>()
            val downloadCache = get<SimpleCache>(named(DOWNLOAD_CACHE))
            val streams = get<StreamRepository>()
            val scope = get<CoroutineScope>(named(SERVICE_SCOPE))
            val preferences = get<DataStoreManager>()
            PlaybackResourceProvider(settings,
                createCache = { provideSimpleCache(context, "exoplayer", it.cacheSizeMb, database) },
                createResources = { snapshot, cache ->
                    val proxy = snapshot.proxy?.let {
                        Proxy(if (it.type == DataStoreManager.ProxyType.PROXY_TYPE_HTTP) Proxy.Type.HTTP else Proxy.Type.SOCKS,
                            java.net.InetSocketAddress(it.host, it.port))
                    }
                    val watchVideoEnabled = java.util.concurrent.atomic.AtomicBoolean(false)
                    scope.launch(Dispatchers.IO) {
                        preferences.watchVideoInsteadOfPlayingAudio.collect { value ->
                            watchVideoEnabled.set(value == DataStoreManager.Values.TRUE)
                        }
                    }
                    val dataSource = provideResolvingDataSourceFactory(
                        provideCacheDataSource(downloadCache, cache, context, proxy), downloadCache, cache, preferences, streams, scope,
                    )
                    val defaultMediaSourceFactory =
                        DefaultMediaSourceFactory(dataSource, provideExtractorFactory())
                            .setLoadErrorHandlingPolicy(LiveStreamAwareLoadErrorHandlingPolicy())
                    val liveMediaSourceFactory =
                        provideLiveStreamMediaSourceFactory(context, streams, preferences, proxy)
                    PlaybackResources(
                        cache,
                        MergingMediaSourceFactory(
                            defaultMediaSourceFactory = defaultMediaSourceFactory,
                            dataStoreManager = preferences,
                            liveStreamMediaSourceFactory = liveMediaSourceFactory,
                            context = context,
                            downloadCache = downloadCache,
                            isWatchVideoEnabled = { watchVideoEnabled.get() },
                        ),
                        proxy,
                        dataSource,
                    )
                },
            )
        }
        // Download Cache
        single<SimpleCache>(qualifier = named(DOWNLOAD_CACHE), createdAtStart = true) {
            provideSimpleCache(
                context = androidContext(),
                cacheName = "download",
                cacheSize = -1,
                databaseProvider = get<DatabaseProvider>(),
            )
        }
        // Spotify Canvas Cache
        single<SimpleCache>(qualifier = named(CANVAS_CACHE), createdAtStart = true) {
            provideSimpleCache(
                context = androidContext(),
                cacheName = "spotifyCanvas",
                cacheSize = -1,
                databaseProvider = get<DatabaseProvider>(),
            )
        }
        // DownloadUtils
        single<DownloadHandler>(createdAtStart = true) {
            DownloadUtils(
                context = androidContext(),
                resources = get(),
                downloadCache = get(named(DOWNLOAD_CACHE)),
                dataStoreManager = get(),
                databaseProvider = get(),
                streamRepository = get(),
                songRepository = get(),
            )
        }

        // AudioAttributes
        single<AudioAttributes>(createdAtStart = true) {
            provideAudioAttributes()
        }

        single<DefaultRenderersFactory>(createdAtStart = true) {
            provideRendererFactory(androidContext())
        }

        single<Player>(qualifier = named(MAIN_PLAYER)) {
            (get<MediaPlayerInterface>() as CrossfadeExoPlayerAdapter).forwardingPlayer
        }

        // CoilBitmapLoader
        single<CoilBitmapLoader>(createdAtStart = true) {
            provideCoilBitmapLoader(androidContext(), get(named(SERVICE_SCOPE)))
        }

        single<MediaPlayerInterface>(createdAtStart = true) {
            CrossfadeExoPlayerAdapter(
                context = androidContext(),
                coroutineScope = get(named(SERVICE_SCOPE)),
                dataStoreManager = get(),
                resources = get(),
                settings = get(),
                audioAttributes = get(),
                streamRepository = get(),
            )
        }

        // MediaSession Callback for main player
        single<MediaLibrarySession.Callback>(createdAtStart = true) {
            SimpleMediaSessionCallback(
                androidApplication(),
                get<CoroutineScope>(named(SERVICE_SCOPE)),
                get<MediaPlayerHandler>(),
                get<SearchRepository>(),
                get<SongRepository>(),
                get<LocalPlaylistRepository>(),
                get<PlaylistRepository>(),
                get<HomeRepository>(),
                get<StreamRepository>(),
                get<DataStoreManager>(),
            )
        }

        single<CacheRepository>(createdAtStart = true) {
            CacheRepositoryImpl(
                resources = get(),
                downloadCache = get(named(DOWNLOAD_CACHE)),
                canvasCache = get(named(CANVAS_CACHE)),
            )
        }
    }

@UnstableApi
internal fun provideResolvingDataSourceFactory(
    cacheDataSourceFactory: CacheDataSource.Factory,
    downloadCache: SimpleCache,
    playerCache: SimpleCache,
    dataStoreManager: DataStoreManager,
    streamRepository: StreamRepository,
    coroutineScope: CoroutineScope,
): DataSource.Factory {
    return ResolvingDataSource.Factory(cacheDataSourceFactory) { dataSpec ->
        val mediaId = dataSpec.key ?: error("No media id")
        val videoId = mediaId.removePrefix(MERGING_DATA_TYPE.VIDEO)
        if (LiveStreamRegistry.isLive(videoId)) throw LiveStreamDetectedException(videoId)
        Logger.d("Stream", mediaId)
        Logger.d("Stream", mediaId.startsWith(MERGING_DATA_TYPE.VIDEO).toString())
        if (downloadCache.isFullyCached(mediaId, dataSpec.position)) {
            if (dataSpec.position == 0L) {
                coroutineScope.launch(Dispatchers.IO) {
                    streamRepository.updateFormat(videoId)
                }
            }
            Logger.d("Stream", "Downloaded $mediaId")
            return@Factory dataSpec
        }
        if (playerCache.isFullyCached(mediaId, dataSpec.position)) {
            if (dataSpec.position == 0L) {
                coroutineScope.launch(Dispatchers.IO) {
                    streamRepository.updateFormat(videoId)
                }
            }
            Logger.d("Stream", "Cached $mediaId")
            return@Factory dataSpec
        }
        var dataSpecReturn: DataSpec = dataSpec
        var resolved = false
        check(Looper.myLooper() != Looper.getMainLooper()) { "Stream resolution requires a Media3 worker" }
        runBlocking(Dispatchers.IO) {
            val isVideo = mediaId.contains(MERGING_DATA_TYPE.VIDEO)
            val resolvedUri =
                resolvePlaybackStreamUri(
                    videoId = videoId,
                    isVideo = isVideo,
                    isDownloading = false,
                    dataStoreManager = dataStoreManager,
                    streamRepository = streamRepository,
                )
            if (resolvedUri != null) {
                dataSpecReturn = dataSpec.withUri(resolvedUri.toUri())
                resolved = true
            }
        }
        if (LiveStreamRegistry.isLive(videoId)) throw LiveStreamDetectedException(videoId)
        if (!resolved) {
            Logger.e("Stream", "Failed to resolve stream URL for $mediaId")
            throw java.io.IOException("Failed to resolve stream URL for $mediaId")
        }
        return@Factory dataSpecReturn
    }
}

private const val VERIFIED_URL_CACHE_TTL_MS = 60_000L
private const val STREAM_RESOLUTION_TIMEOUT_MS = 45_000L

private val streamResolutionScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
private val inFlightStreamResolutions = ConcurrentHashMap<String, Deferred<String?>>()
private val verifiedStreamUrlTimestamps = ConcurrentHashMap<String, Long>()

internal fun clearVerifiedStreamUrlCache() {
    verifiedStreamUrlTimestamps.clear()
}

internal suspend fun resolvePlaybackStreamUri(
    videoId: String,
    isVideo: Boolean,
    isDownloading: Boolean,
    dataStoreManager: DataStoreManager,
    streamRepository: StreamRepository,
): String? {
    val repoId = System.identityHashCode(streamRepository)
    val inFlightKey = "$repoId|$videoId|$isVideo|$isDownloading"
    while (true) {
        val existing = inFlightStreamResolutions[inFlightKey]
        if (existing != null && existing.isActive) {
            val result = withTimeoutOrNull(STREAM_RESOLUTION_TIMEOUT_MS) { existing.await() }
            if (result != null) return result
            if (!existing.isActive) return null
        }

        lateinit var created: Deferred<String?>
        created =
            streamResolutionScope.async(start = CoroutineStart.LAZY) {
                try {
                    resolvePlaybackStreamUriUncoalesced(
                        repoId = repoId,
                        videoId = videoId,
                        isVideo = isVideo,
                        isDownloading = isDownloading,
                        dataStoreManager = dataStoreManager,
                        streamRepository = streamRepository,
                    )
                } finally {
                    withContext(NonCancellable) {
                        inFlightStreamResolutions.remove(inFlightKey, created)
                    }
                }
            }
        val race = inFlightStreamResolutions.putIfAbsent(inFlightKey, created)
        if (race == null) {
            return withTimeoutOrNull(STREAM_RESOLUTION_TIMEOUT_MS) { created.await() }
        } else {
            created.cancel()
        }
    }
}

private suspend fun resolvePlaybackStreamUriUncoalesced(
    repoId: Int,
    videoId: String,
    isVideo: Boolean,
    isDownloading: Boolean,
    dataStoreManager: DataStoreManager,
    streamRepository: StreamRepository,
): String? {
    streamRepository.getNewFormat(videoId).lastOrNull()?.let { format ->
        val rawUrl = if (isVideo) format.videoUrl else format.audioUrl
        if (rawUrl != null && format.expiredTime > now()) {
            val playbackUrl = buildPlaybackUrl(rawUrl, format.cpn)
            val cacheKey = "$repoId|$playbackUrl"
            val nowMs = System.currentTimeMillis()
            val lastVerifiedAt = verifiedStreamUrlTimestamps[cacheKey]
            if (lastVerifiedAt != null && nowMs - lastVerifiedAt < VERIFIED_URL_CACHE_TTL_MS) {
                Logger.d("Stream", if (isVideo) "Video from recently verified cached format" else "Audio from recently verified cached format")
                return playbackUrl
            }
            Logger.d("Stream", if (isVideo) "Video from cached format" else "Audio from cached format")
            val is403Url = streamRepository.is403Url(playbackUrl).firstOrNull() != false
            Logger.d("Stream", "is 403 $is403Url")
            if (!is403Url) {
                verifiedStreamUrlTimestamps[cacheKey] = nowMs
                return playbackUrl
            }
            verifiedStreamUrlTimestamps.remove(cacheKey)
        }
    }
    return streamRepository
        .getStream(
            dataStoreManager,
            videoId,
            isDownloading = isDownloading,
            isVideo = isVideo,
        ).lastOrNull()
        ?.also { resolvedUrl ->
            verifiedStreamUrlTimestamps["$repoId|$resolvedUrl"] = System.currentTimeMillis()
            Logger.d("Stream", if (isVideo) "Video" else "Audio")
        }
}

@UnstableApi
internal fun provideExtractorFactory(): ExtractorsFactory =
    ExtractorsFactory {
        arrayOf(
            FlacExtractor(
                FlacExtractor.FLAG_DISABLE_ID3_METADATA,
            ),
            MatroskaExtractor(
                DefaultSubtitleParserFactory(),
            ),
            FragmentedMp4Extractor(
                DefaultSubtitleParserFactory(),
            ),
            Mp4Extractor(
                DefaultSubtitleParserFactory(),
            ),
        )
    }

@UnstableApi
internal fun provideLiveStreamMediaSourceFactory(
    context: Context,
    streamRepository: StreamRepository,
    dataStoreManager: DataStoreManager,
    proxy: Proxy? = null,
): HlsMediaSource.Factory =
    HlsMediaSource.Factory(
        liveStreamDataSourceFactory(provideHttpDataSourceFactory(context, proxy)) { videoId ->
            runBlocking(Dispatchers.IO) {
                streamRepository
                    .getStream(
                        dataStoreManager,
                        videoId,
                        isDownloading = false,
                        isVideo = false,
                    ).lastOrNull()
            }
        },
    )

@OptIn(UnstableApi::class)
internal fun provideHttpDataSourceFactory(
    context: Context,
    proxy: Proxy? = null,
): DataSource.Factory =
    DefaultDataSource.Factory(
        context,
        GoogleVideoChunkedDataSource.Factory(
            OkHttpDataSource.Factory(
                OkHttpClient
                    .Builder()
                    .proxy(proxy)
                    .addInterceptor { chain ->
                        val request = chain.request()
                        val started = System.nanoTime()
                        try {
                            chain.proceed(request).also { response ->
                                Logger.d("PlaybackHttp", "${request.method} ${request.url.host} status=${response.code} durationMs=${(System.nanoTime() - started) / 1_000_000}")
                            }
                        } catch (e: java.io.IOException) {
                            Logger.e("PlaybackHttp", "${request.method} ${request.url.host} failed", e)
                            throw e
                        }
                    }
                    .addInterceptor(
                        HttpLoggingInterceptor().apply {
                            level = HttpLoggingInterceptor.Level.NONE
                        },
                    // Bound stalled I/O below without limiting the lifetime of an active stream.
                    ).callTimeout(0, java.util.concurrent.TimeUnit.MILLISECONDS)
                    .connectTimeout(30.seconds.inWholeMilliseconds, java.util.concurrent.TimeUnit.MILLISECONDS)
                    .readTimeout(30.seconds.inWholeMilliseconds, java.util.concurrent.TimeUnit.MILLISECONDS)
                    .writeTimeout(30.seconds.inWholeMilliseconds, java.util.concurrent.TimeUnit.MILLISECONDS)
                    .build(),
            ),
        ),
    )

@OptIn(UnstableApi::class)
internal fun provideCacheDataSource(
    downloadCache: SimpleCache,
    playerCache: SimpleCache,
    context: Context,
    proxy: Proxy? = null,
): CacheDataSource.Factory {
    val upstreamFactory = provideHttpDataSourceFactory(context, proxy)
    return CacheDataSource
        .Factory()
        .setCache(downloadCache)
        .setUpstreamDataSourceFactory(
            CacheDataSource
                .Factory()
                .setCache(playerCache)
                .setUpstreamDataSourceFactory(upstreamFactory)
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR),
        ).setCacheWriteDataSinkFactory(null)
        .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
}

@UnstableApi
private fun provideRendererFactory(context: Context): DefaultRenderersFactory =
    DefaultRenderersFactory(context).apply {
        setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
    }

@OptIn(UnstableApi::class)
private fun provideAudioAttributes(): AudioAttributes =
    AudioAttributes
        .Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
        .build()

@UnstableApi
private fun provideDatabaseProvider(context: Context): DatabaseProvider = StandaloneDatabaseProvider(context)

@UnstableApi
private fun provideSimpleCache(
    context: Context,
    cacheName: String,
    cacheSize: Int = -1,
    databaseProvider: DatabaseProvider,
) = SimpleCache(
    context.filesDir.resolve(cacheName),
    when (cacheSize) {
        -1 -> NoOpCacheEvictor()
        else -> LeastRecentlyUsedCacheEvictor(cacheSize * 1024 * 1024L)
    },
    databaseProvider,
)

@UnstableApi
private fun provideCoilBitmapLoader(
    context: Context,
    coroutineScope: CoroutineScope,
): CoilBitmapLoader = CoilBitmapLoader(context, coroutineScope)

@UnstableApi
fun loadMediaServiceModule() {
    loadKoinModules(mediaServiceModule)
}

fun bindSimpleMediaService(
    context: Context,
    connection: ServiceConnection,
) {
    val intent = Intent(context, SimpleMediaService::class.java)
    context.bindService(intent, connection, BIND_AUTO_CREATE)
}

fun unbindSimpleMediaService(
    context: Context,
    connection: ServiceConnection,
) {
    context.unbindService(connection)
}

@OptIn(UnstableApi::class)
fun startService(
    context: Context,
    serviceConnection: ServiceConnection,
) {
    val intent = Intent(context, SimpleMediaService::class.java)
    try {
        context.startService(intent)
    } catch (e: IllegalStateException) {
        ContextCompat.startForegroundService(context, intent)
    }
    context.bindService(intent, serviceConnection, BIND_AUTO_CREATE)
    Logger.d("Service", "Service started")
}

@OptIn(UnstableApi::class)
fun stopService(context: Context) {
    context.stopService(Intent(context, SimpleMediaService::class.java))
}

@OptIn(UnstableApi::class)
fun setServiceActivitySession(
    context: Context,
    cls: Class<out Activity>,
    musicService: IBinder?,
) {
    (musicService as? SimpleMediaService.MusicBinder)?.setActivitySession(context, cls)
}
