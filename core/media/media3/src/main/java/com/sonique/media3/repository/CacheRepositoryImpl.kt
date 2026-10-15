package com.sonique.media3.repository

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.SimpleCache
import com.sonique.media3.di.PlaybackResourceProvider
import com.sonique.common.Config
import com.sonique.domain.repository.CacheRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@UnstableApi
internal class CacheRepositoryImpl(
    private val resources: PlaybackResourceProvider,
    private val downloadCache: SimpleCache,
    private val canvasCache: SimpleCache,
) : CacheRepository {
    private suspend fun cache(name: String): SimpleCache? = when (name) {
        Config.PLAYER_CACHE -> resources.await().cache
        Config.DOWNLOAD_CACHE -> downloadCache
        Config.CANVAS_CACHE -> canvasCache
        else -> null
    }

    override suspend fun getCacheSize(cacheName: String): Long = withContext(Dispatchers.IO) {
        cache(cacheName)?.cacheSpace ?: 0L
    }

    override suspend fun clearCache(cacheName: String): Unit = withContext(Dispatchers.IO) {
        cache(cacheName)?.let { cache -> cache.keys.forEach(cache::removeResource) }
        Unit
    }

    override suspend fun getAllCacheKeys(cacheName: String): List<String> = withContext(Dispatchers.IO) {
        cache(cacheName)?.keys?.toList().orEmpty()
    }
}

