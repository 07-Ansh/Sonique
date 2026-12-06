package com.sonique.media3.extension

import android.content.Context
import android.os.Bundle
import androidx.core.net.toUri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.session.CommandButton
import androidx.media3.session.SessionCommand
import com.sonique.common.MEDIA_CUSTOM_COMMAND
import com.sonique.common.MERGING_DATA_TYPE
import com.sonique.domain.data.entities.SongEntity
import com.sonique.domain.data.model.browse.album.Track
import com.sonique.domain.data.player.GenericCommandButton
import com.sonique.domain.data.player.PlayerConstants
import com.sonique.domain.mediaservice.handler.RepeatState
import com.sonique.domain.utils.connectArtists
import com.sonique.domain.utils.isVideoThumbnailUrl
import com.sonique.domain.utils.toHighResThumbnailUrl
import com.sonique.domain.utils.toListName
import com.sonique.media3.R

fun MediaItem?.toSongEntity(): SongEntity? =
    if (this != null) {
        SongEntity(
            videoId = this.mediaId,
            albumId = null,
            albumName = this.mediaMetadata.albumTitle.toString(),
            artistId = null,
            artistName = listOf(this.mediaMetadata.artist.toString()),
            duration = "",
            durationSeconds = 0,
            isAvailable = true,
            isExplicit = false,
            likeStatus = "INDIFFERENT",
            thumbnails = this.mediaMetadata.artworkUri.toString(),
            title = this.mediaMetadata.title.toString(),
            videoType = "",
            category = "",
            resultType = "",
            liked = false,
            totalPlayTime = 0,
            downloadState = 0,
        )
    } else {
        null
    }

@JvmName("MediaItemtoSongEntity")
@UnstableApi
fun SongEntity.toMediaItem(): MediaItem {
    val highResThumb = this.thumbnails?.toHighResThumbnailUrl()
    val isSong = !isVideoThumbnailUrl(highResThumb)
    return MediaItem
        .Builder()
        .setMediaId(this.videoId)
        .setUri(this.videoId)
        .setCustomCacheKey(this.videoId)
        .setMediaMetadata(
            MediaMetadata
                .Builder()
                .setTitle(this.title)
                .setArtist(this.artistName?.connectArtists())
                .setArtworkUri(highResThumb?.toUri())
                .setAlbumTitle(this.albumName)
                .setDescription(
                    if (isSong) MERGING_DATA_TYPE.SONG else MERGING_DATA_TYPE.VIDEO,
                ).build(),
        ).build()
}

@JvmName("TracktoMediaItem")
@UnstableApi
fun Track.toMediaItem(): MediaItem {
    val thumbUrl =
        (this.thumbnails?.lastOrNull()?.url
            ?: "https://i.ytimg.com/vi/${this.videoId}/maxresdefault.jpg").toHighResThumbnailUrl()
    val artistName: String = this.artists.toListName().connectArtists()
    val isSong =
        (
            this.thumbnails?.lastOrNull()?.height != 0 &&
                this.thumbnails?.lastOrNull()?.height == this.thumbnails?.lastOrNull()?.width &&
                this.thumbnails?.lastOrNull()?.height != null
        ) && !isVideoThumbnailUrl(thumbUrl)
    return MediaItem
        .Builder()
        .setMediaId(this.videoId)
        .setUri(this.videoId)
        .setCustomCacheKey(this.videoId)
        .setMediaMetadata(
            MediaMetadata
                .Builder()
                .setTitle(this.title)
                .setArtist(this.artists.toListName().connectArtists())
                .setArtworkUri(thumbUrl.toUri())
                .setAlbumTitle(this.album?.name)
                .setDescription(
                    if (isSong) MERGING_DATA_TYPE.SONG else MERGING_DATA_TYPE.VIDEO,
                ).build(),
        ).build()
}

@androidx.annotation.OptIn(UnstableApi::class)
fun List<Track>.toMediaItems(): List<MediaItem> {
    val listMediaItem = mutableListOf<MediaItem>()
    for (item in this) {
        listMediaItem.add(item.toMediaItem())
    }
    return listMediaItem
}

@UnstableApi
fun Cache.isFullyCached(
    key: String,
    position: Long,
): Boolean {
    val total = ContentMetadata.getContentLength(getContentMetadata(key))
    return total > 0L && position < total && isCached(key, 0L, total)
}

@UnstableApi
fun MediaItem.isSong(): Boolean = this.mediaMetadata.description?.contains(MERGING_DATA_TYPE.SONG) == true

@UnstableApi
fun MediaItem.isVideo(): Boolean = this.mediaMetadata.description?.contains(MERGING_DATA_TYPE.VIDEO) == true

fun GenericCommandButton.toCommandButton(context: Context): CommandButton =
    when (this) {
        is GenericCommandButton.Like -> {
            val liked = this.isLiked
            CommandButton
                .Builder(
                    if (liked) {
                        CommandButton.ICON_HEART_FILLED
                    } else {
                        CommandButton.ICON_HEART_UNFILLED
                    },
                ).setDisplayName(
                    if (liked) {
                        context.getString(R.string.liked)
                    } else {
                        context.getString(
                            R.string.like,
                        )
                    },
                ).setSessionCommand(SessionCommand(MEDIA_CUSTOM_COMMAND.LIKE, Bundle()))
                .build()
        }
        GenericCommandButton.Radio -> {
            CommandButton
                .Builder(
                    CommandButton.ICON_RADIO,
                ).setDisplayName(context.getString(R.string.radio))
                .setSessionCommand(
                    SessionCommand(
                        MEDIA_CUSTOM_COMMAND.RADIO,
                        Bundle(),
                    ),
                ).build()
        }
        is GenericCommandButton.Repeat -> {
            val repeatMode = this.repeatState
            CommandButton
                .Builder(
                    when (repeatMode) {
                        RepeatState.One -> CommandButton.ICON_REPEAT_ONE

                        RepeatState.All -> CommandButton.ICON_REPEAT_ALL

                        else -> CommandButton.ICON_REPEAT_OFF
                    },
                ).setDisplayName(
                    when (repeatMode) {
                        RepeatState.One -> context.getString(R.string.repeat_one)

                        RepeatState.All -> context.getString(R.string.repeat_all)

                        else -> context.getString(R.string.repeat_off)
                    },
                ).setSessionCommand(
                    SessionCommand(
                        MEDIA_CUSTOM_COMMAND.REPEAT,
                        Bundle(),
                    ),
                ).build()
        }
        is GenericCommandButton.Shuffle -> {
            CommandButton
                .Builder(
                    if (this.isShuffled) {
                        CommandButton.ICON_SHUFFLE_ON
                    } else {
                        CommandButton.ICON_SHUFFLE_OFF
                    },
                ).setDisplayName(context.getString(R.string.shuffle))
                .setSessionCommand(
                    SessionCommand(
                        MEDIA_CUSTOM_COMMAND.SHUFFLE,
                        Bundle(),
                    ),
                ).build()
        }
    }

internal fun mapPlaybackErrorCode(errorCode: Int): Int =
    when (errorCode) {
        PlaybackException.ERROR_CODE_TIMEOUT -> PlayerConstants.ERROR_CODE_TIMEOUT
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED -> PlayerConstants.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> PlayerConstants.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> PlayerConstants.ERROR_CODE_IO_BAD_HTTP_STATUS
        else -> errorCode
    }

