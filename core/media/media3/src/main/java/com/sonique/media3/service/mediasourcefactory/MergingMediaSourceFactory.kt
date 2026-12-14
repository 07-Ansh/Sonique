package com.sonique.media3.service.mediasourcefactory

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.Cache
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import com.sonique.common.MERGING_DATA_TYPE
import com.sonique.domain.data.player.LiveStreamRegistry
import com.sonique.domain.manager.DataStoreManager
import com.sonique.logger.Logger
import com.sonique.media3.extension.isFullyCached
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

@UnstableApi
internal class MergingMediaSourceFactory(
    private val defaultMediaSourceFactory: DefaultMediaSourceFactory,
    private val dataStoreManager: DataStoreManager,
    private val liveStreamMediaSourceFactory: MediaSource.Factory? = null,
    private val context: Context? = null,
    private val downloadCache: Cache? = null,
    private val isWatchVideoEnabled: (() -> Boolean)? = null,
) : MediaSource.Factory {
    override fun setDrmSessionManagerProvider(drmSessionManagerProvider: DrmSessionManagerProvider): MediaSource.Factory {
        defaultMediaSourceFactory.setDrmSessionManagerProvider(drmSessionManagerProvider)
        liveStreamMediaSourceFactory?.setDrmSessionManagerProvider(drmSessionManagerProvider)
        return this
    }

    override fun setLoadErrorHandlingPolicy(loadErrorHandlingPolicy: LoadErrorHandlingPolicy): MediaSource.Factory {
        defaultMediaSourceFactory.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
        liveStreamMediaSourceFactory?.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
        return this
    }

    override fun getSupportedTypes(): IntArray = defaultMediaSourceFactory.supportedTypes

    override fun createMediaSource(mediaItem: MediaItem): MediaSource {
        if (LiveStreamRegistry.isLive(mediaItem.mediaId) && liveStreamMediaSourceFactory != null) {
            Logger.w("Merging Media Source", "${mediaItem.mediaId} is live; building an HLS source")
            return liveStreamMediaSourceFactory.createMediaSource(
                mediaItem
                    .buildUpon()
                    .setUri(LiveStreamPlaylistUri.forVideo(mediaItem.mediaId))
                    .setMimeType(MimeTypes.APPLICATION_M3U8)
                    .build(),
            )
        }
        val getVideo =
            isWatchVideoEnabled?.invoke()
                ?: (
                    runBlocking(Dispatchers.IO) {
                        dataStoreManager.watchVideoInsteadOfPlayingAudio.first()
                    } == DataStoreManager.Values.TRUE
                )
        if (mediaItem.mediaMetadata.description == MERGING_DATA_TYPE.VIDEO && getVideo && !isVideoUnreachable(mediaItem.mediaId)) {
            val videoItem =
                mediaItem
                    .buildUpon()
                    .setMediaId("${MERGING_DATA_TYPE.VIDEO}${mediaItem.mediaId}")
                    .setCustomCacheKey("${MERGING_DATA_TYPE.VIDEO}${mediaItem.mediaId}")
                    .build()
            return MergingMediaSource(
                defaultMediaSourceFactory.createMediaSource(videoItem),
                defaultMediaSourceFactory.createMediaSource(mediaItem),
            )
        }
        return defaultMediaSourceFactory.createMediaSource(mediaItem)
    }

    private fun isVideoUnreachable(mediaId: String): Boolean {
        val cache = downloadCache ?: return false
        return cache.isFullyCached(mediaId, 0L) &&
            !cache.isFullyCached("${MERGING_DATA_TYPE.VIDEO}$mediaId", 0L) &&
            !isOnline()
    }

    private fun isOnline(): Boolean {
        val ctx = context ?: return true
        val connectivityManager = ctx.getSystemService(ConnectivityManager::class.java) ?: return true
        return connectivityManager
            .getNetworkCapabilities(connectivityManager.activeNetwork)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }
}
