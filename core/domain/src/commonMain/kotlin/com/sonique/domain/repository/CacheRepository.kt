package com.sonique.domain.repository

interface CacheRepository {
    suspend fun getCacheSize(cacheName: String): Long

    suspend fun clearCache(cacheName: String)

    suspend fun getAllCacheKeys(cacheName: String): List<String>

    suspend fun getFullyCachedSongIds(cacheName: String): List<String>

    suspend fun removeCachedSong(cacheName: String, mediaId: String)
}

