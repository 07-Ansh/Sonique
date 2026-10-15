package com.sonique.media3.di

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.SimpleCache
import com.sonique.domain.manager.PlaybackSettings
import com.sonique.domain.manager.PlaybackSettingsStore
import com.sonique.media3.service.mediasourcefactory.MergingMediaSourceFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.Proxy

@UnstableApi
internal data class PlaybackResources(
    val cache: SimpleCache,
    val mediaSourceFactory: MergingMediaSourceFactory,
    val proxy: Proxy?,
    val dataSourceFactory: androidx.media3.datasource.DataSource.Factory,
)

/** One cache owner; factory construction waits for settings and runs off the player looper. */
@UnstableApi
internal class PlaybackResourceProvider(
    private val settings: PlaybackSettingsStore,
    private val createCache: (PlaybackSettings) -> SimpleCache,
    private val createResources: (PlaybackSettings, SimpleCache) -> PlaybackResources,
) {
    private val mutex = Mutex()
    private var cache: SimpleCache? = null
    private var resources: PlaybackResources? = null
    private var configuredProxy: com.sonique.domain.data.model.network.ProxyConfiguration? = null

    suspend fun await(): PlaybackResources = withContext(Dispatchers.IO) {
        mutex.withLock {
            val snapshot = settings.awaitLoaded()
            snapshot.proxy?.let {
                require(it.host.isNotBlank() && it.port in 1..65535) { "Invalid playback proxy configuration" }
            }
            val currentCache = cache ?: createCache(snapshot).also { cache = it }
            if (resources == null || configuredProxy != snapshot.proxy) {
                resources = createResources(snapshot, currentCache)
                configuredProxy = snapshot.proxy
            }
            checkNotNull(resources)
        }
    }
}
