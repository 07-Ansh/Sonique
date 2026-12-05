package com.sonique.media3.service.mediasourcefactory

import android.net.Uri
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import java.io.IOException

/**
 * Thrown by the progressive stream resolver when the track is detected to be a live broadcast,
 * signaling [com.sonique.media3.exoplayer.CrossfadeExoPlayerAdapter] to rebuild the source as HLS.
 */
class LiveStreamDetectedException(
    val videoId: String,
) : IOException("$videoId is a live stream; it has to be rebuilt as an HLS source")

internal fun Throwable.isLiveStreamDetected(): Boolean =
    generateSequence(this) { it.cause }.take(8).any { it is LiveStreamDetectedException }

/**
 * Skips backoff retries when [LiveStreamDetectedException] is thrown so the adapter switches
 * immediately to an HLS MediaSource.
 */
@UnstableApi
internal class LiveStreamAwareLoadErrorHandlingPolicy : DefaultLoadErrorHandlingPolicy() {
    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long =
        if (loadErrorInfo.exception.isLiveStreamDetected()) C.TIME_UNSET else super.getRetryDelayMsFor(loadErrorInfo)
}

internal object LiveStreamPlaylistUri {
    private const val SCHEME = "sonique-live"

    fun forVideo(videoId: String): Uri = "$SCHEME://playlist/$videoId".toUri()

    fun videoIdOf(uri: Uri): String? = uri.takeIf { it.scheme == SCHEME }?.lastPathSegment
}

@UnstableApi
internal fun liveStreamDataSourceFactory(
    httpDataSourceFactory: DataSource.Factory,
    resolveLiveHlsUrl: (videoId: String) -> String?,
): DataSource.Factory =
    ResolvingDataSource.Factory(httpDataSourceFactory) { dataSpec ->
        val videoId = LiveStreamPlaylistUri.videoIdOf(dataSpec.uri) ?: return@Factory dataSpec
        val playlistUrl = resolveLiveHlsUrl(videoId) ?: throw IOException("No live HLS playlist found for $videoId")
        dataSpec.withUri(playlistUrl.toUri())
    }
