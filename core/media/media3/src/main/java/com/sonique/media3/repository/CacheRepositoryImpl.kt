package com.sonique.media3.repository

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.SimpleCache
import com.sonique.media3.di.PlaybackResourceProvider
import com.sonique.common.Config
import com.sonique.common.MERGING_DATA_TYPE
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

    override suspend fun getFullyCachedSongIds(cacheName: String): List<String> = withContext(Dispatchers.IO) {
        val c = cache(cacheName) ?: return@withContext emptyList()
        c.keys.filter { key ->
            val total = ContentMetadata.getContentLength(c.getContentMetadata(key))
            (total > 0L && c.isCached(key, 0L, total)) || c.getCachedBytes(key, 0L, Long.MAX_VALUE) > 500_000L
        }.map { key ->
            if (key.startsWith(MERGING_DATA_TYPE.VIDEO)) key.removePrefix(MERGING_DATA_TYPE.VIDEO) else key
        }.distinct()
    }

    override suspend fun removeCachedSong(cacheName: String, mediaId: String): Unit = withContext(Dispatchers.IO) {
        val c = cache(cacheName) ?: return@withContext
        c.removeResource(mediaId)
        c.removeResource("${MERGING_DATA_TYPE.VIDEO}$mediaId")
        Unit
    }
}

