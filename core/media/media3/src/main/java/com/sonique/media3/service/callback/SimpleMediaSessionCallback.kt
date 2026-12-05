package com.sonique.media3.service.callback

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Bundle
import androidx.annotation.DrawableRes
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player.COMMAND_SEEK_TO_NEXT
import androidx.media3.common.Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM
import androidx.media3.common.Player.COMMAND_SEEK_TO_PREVIOUS
import androidx.media3.common.Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import com.sonique.common.Config
import com.sonique.common.MEDIA_CUSTOM_COMMAND
import com.sonique.domain.data.entities.SongEntity
import com.sonique.domain.data.model.browse.album.Track
import com.sonique.domain.data.model.home.HomeItem
import com.sonique.domain.manager.DataStoreManager
import com.sonique.domain.mediaservice.handler.MediaPlayerHandler
import com.sonique.domain.mediaservice.handler.PlayerEvent
import com.sonique.domain.mediaservice.handler.PlaylistType
import com.sonique.domain.mediaservice.handler.QueueData
import com.sonique.domain.mediaservice.handler.ToastType
import com.sonique.domain.repository.HomeRepository
import com.sonique.domain.repository.LocalPlaylistRepository
import com.sonique.domain.repository.PlaylistRepository
import com.sonique.domain.repository.SearchRepository
import com.sonique.domain.repository.SongRepository
import com.sonique.domain.repository.StreamRepository
import com.sonique.domain.utils.Resource
import com.sonique.domain.utils.connectArtists
import com.sonique.domain.utils.toArrayListTrack
import com.sonique.domain.utils.toListName
import com.sonique.domain.utils.toListTrack
import com.sonique.domain.utils.toPlaylistEntity
import com.sonique.domain.utils.toSongEntity
import com.sonique.domain.utils.toTrack
import com.sonique.logger.Logger
import com.sonique.media3.R
import com.sonique.media3.extension.toMediaItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.lastOrNull
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger

private const val TAG = "AndroidAuto"

@UnstableApi
internal class SimpleMediaSessionCallback(
    private val context: Context,
    private val scope: CoroutineScope,
    private val mediaPlayerHandler: MediaPlayerHandler,
    private val searchRepository: SearchRepository,
    private val songRepository: SongRepository,
    private val localPlaylistRepository: LocalPlaylistRepository,
    private val playlistRepository: PlaylistRepository,
    private val homeRepository: HomeRepository,
    private val streamRepository: StreamRepository,
    private val dataStoreManager: DataStoreManager,
) : MediaLibrarySession.Callback {
    var toggleLike: () -> Unit = {
        mediaPlayerHandler.toggleLike()
    }
    var toggleRadio: () -> Unit = {
        mediaPlayerHandler.toggleRadio()
    }
    @Volatile
    private var lastSearch: Pair<String, List<Track>> = "" to emptyList()
    private val searchCalls = AtomicInteger()
    @Volatile
    private var newestQuery = ""
    @Volatile
    private var lastSearchAt = 0L
    @Volatile
    private var searchingQuery: String? = null
    private val listHomeItem = mutableListOf<HomeItem>()

    override fun onConnect(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
    ): MediaSession.ConnectionResult {
        Logger.w(TAG, "onConnect: ${controller.packageName}")
        val sessionCommands =
            MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS
                .buildUpon()
                .add(SessionCommand(MEDIA_CUSTOM_COMMAND.LIKE, Bundle()))
                .add(SessionCommand(MEDIA_CUSTOM_COMMAND.REPEAT, Bundle()))
                .add(SessionCommand(MEDIA_CUSTOM_COMMAND.RADIO, Bundle()))
                .add(SessionCommand(MEDIA_CUSTOM_COMMAND.SHUFFLE, Bundle()))
                .build()
        val playerCommands =
            MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS
                .buildUpon()
                .add(androidx.media3.common.Player.COMMAND_SEEK_TO_NEXT)
                .add(androidx.media3.common.Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                .add(androidx.media3.common.Player.COMMAND_SEEK_TO_PREVIOUS)
                .add(androidx.media3.common.Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                .build()
        return MediaSession.ConnectionResult
            .AcceptedResultBuilder(session)
            .setAvailableSessionCommands(sessionCommands)
            .setAvailablePlayerCommands(playerCommands)
            .build()
    }

    @UnstableApi
    override fun onCustomCommand(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
        customCommand: SessionCommand,
        args: Bundle,
    ): ListenableFuture<SessionResult> {
        when (customCommand.customAction) {
            MEDIA_CUSTOM_COMMAND.LIKE -> {
                scope.launch(Dispatchers.Main) {
                    mediaPlayerHandler.onPlayerEvent(com.sonique.domain.mediaservice.handler.PlayerEvent.ToggleLike)
                }
            }

            MEDIA_CUSTOM_COMMAND.REPEAT -> {
                scope.launch(Dispatchers.Main) {
                    mediaPlayerHandler.onPlayerEvent(com.sonique.domain.mediaservice.handler.PlayerEvent.Repeat)
                }
            }

            MEDIA_CUSTOM_COMMAND.RADIO -> {
                scope.launch(Dispatchers.Main) {
                    toggleRadio()
                }
            }

            MEDIA_CUSTOM_COMMAND.SHUFFLE -> {
                scope.launch(Dispatchers.Main) {
                    mediaPlayerHandler.onPlayerEvent(com.sonique.domain.mediaservice.handler.PlayerEvent.Shuffle)
                }
            }
        }
        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
    }

    override fun onPlayerCommandRequest(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
        playerCommand: Int,
    ): Int {
        Logger.w(TAG, "Player Command $playerCommand")
        val event =
            when (playerCommand) {
                COMMAND_SEEK_TO_NEXT, COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> PlayerEvent.Next
                COMMAND_SEEK_TO_PREVIOUS -> PlayerEvent.Previous
                COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> PlayerEvent.SkipToPrevious
                else -> null
            }
        if (event != null) {
            scope.launch { mediaPlayerHandler.onPlayerEvent(event) }
            return SessionResult.RESULT_INFO_SKIPPED
        }
        return super.onPlayerCommandRequest(session, controller, playerCommand)
    }

    /**
     * Handles headset / Bluetooth / routine play requests when the service starts with an empty
     * player, preventing background foreground-service deadline ANRs while delegating queue restoration
     * to [MediaPlayerHandler].
     */
    override fun onPlaybackResumption(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        isForPlayback: Boolean,
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
        Logger.w(TAG, "onPlaybackResumption: ${controller.packageName}, isForPlayback=$isForPlayback")
        if (isForPlayback) resumeSavedQueue()
        return Futures.immediateFuture(
            MediaSession.MediaItemsWithStartPosition(emptyList(), C.INDEX_UNSET, C.TIME_UNSET),
        )
    }

    private fun resumeSavedQueue() {
        scope.launch {
            if (mediaPlayerHandler.restoreQueueAndPlay()) return@launch
            val recent =
                songRepository
                    .getRecentSong(1, 0)
                    .firstOrNull()
                    ?.toTrack()
            if (recent == null) {
                Logger.w(TAG, "onPlaybackResumption: nothing to resume")
                return@launch
            }
            mediaPlayerHandler.setQueueData(
                QueueData.Data(
                    listTracks = arrayListOf(recent),
                    firstPlayedTrack = recent,
                    playlistId = "RDAMVM${recent.videoId}",
                    playlistName = "\"${recent.title}\" Radio",
                    playlistType = PlaylistType.RADIO,
                    continuation = null,
                ),
            )
            mediaPlayerHandler.loadMediaItem(recent, Config.SONG_CLICK, 0)
        }
    }

    override fun onGetLibraryRoot(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        params: MediaLibraryService.LibraryParams?,
    ): ListenableFuture<LibraryResult<MediaItem>> =
        Futures.immediateFuture(
            LibraryResult.ofItem(
                MediaItem
                    .Builder()
                    .setMediaId(ROOT)
                    .setMediaMetadata(
                        MediaMetadata
                            .Builder()
                            .setIsPlayable(false)
                            .setIsBrowsable(true)
                            .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                            .build(),
                    ).build(),
                params,
            ),
        )

    override fun onSearch(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        query: String,
        params: MediaLibraryService.LibraryParams?,
    ): ListenableFuture<LibraryResult<Void>> {
        newestQuery = query
        val call = searchCalls.incrementAndGet()
        return scope.future(Dispatchers.IO) {
            delay(SEARCH_DEBOUNCE_MS)
            if (call != searchCalls.get()) {
                if (query != newestQuery) session.notifySearchResultChanged(browser, query, 0, params)
                return@future LibraryResult.ofVoid()
            }
            if (searchingQuery == query) return@future LibraryResult.ofVoid()
            val (previousQuery, previousTracks) = lastSearch
            if (previousQuery == query && System.currentTimeMillis() - lastSearchAt < SEARCH_REUSE_MS) {
                session.notifySearchResultChanged(browser, query, previousTracks.size, params)
                return@future LibraryResult.ofVoid()
            }
            searchingQuery = query
            try {
                val resource = searchRepository.getSearchDataSong(query).lastOrNull()
                if (call != searchCalls.get() && query != newestQuery) {
                    session.notifySearchResultChanged(browser, query, 0, params)
                    return@future LibraryResult.ofVoid()
                }
                if (resource !is Resource.Success) {
                    session.notifySearchResultChanged(browser, query, 0, params)
                    return@future LibraryResult.ofVoid()
                }
                val tracks = resource.data?.toListTrack().orEmpty()
                lastSearch = query to tracks
                lastSearchAt = System.currentTimeMillis()
                session.notifySearchResultChanged(browser, query, tracks.size, params)
            } finally {
                if (searchingQuery == query) searchingQuery = null
            }
            LibraryResult.ofVoid()
        }
    }

    @UnstableApi
    override fun onGetSearchResult(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        query: String,
        page: Int,
        pageSize: Int,
        params: MediaLibraryService.LibraryParams?,
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> =
        scope.future(Dispatchers.IO) {
            val (lastQuery, tracks) = lastSearch
            LibraryResult.ofItemList(
                if (lastQuery == query) tracks.map { it.toMediaItemWithoutPath() } else emptyList(),
                params,
            )
        }

    @UnstableApi
    override fun onGetChildren(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        parentId: String,
        page: Int,
        pageSize: Int,
        params: MediaLibraryService.LibraryParams?,
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> =
        scope.future(Dispatchers.IO) {
            val rootExtras =
                Bundle().apply {
                    putBoolean(
                        MEDIA_SEARCH_SUPPORTED,
                        true,
                    )
                }
            val libraryParams =
                MediaLibraryService.LibraryParams
                    .Builder()
                    .setExtras(rootExtras)
                    .build()
            return@future LibraryResult.ofItemList(
                when (parentId) {
                    ROOT ->
                        listOf(
                            browsableMediaItem(
                                HOME,
                                context.getString(R.string.home),
                                context.getString(R.string.available_online),
                                drawableUri(R.drawable.home_android_auto),
                                MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
                            ),
                            browsableMediaItem(
                                SONG,
                                context.getString(R.string.songs),
                                null,
                                drawableUri(R.drawable.baseline_album_24),
                                MediaMetadata.MEDIA_TYPE_PLAYLIST,
                            ),
                            browsableMediaItem(
                                RECENTS,
                                "Recents",
                                null,
                                drawableUri(R.drawable.baseline_album_24),
                                MediaMetadata.MEDIA_TYPE_PLAYLIST,
                            ),
                            browsableMediaItem(
                                PLAYLIST,
                                context.getString(R.string.playlists),
                                null,
                                drawableUri(R.drawable.baseline_playlist_add_24),
                                MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS,
                            ),
                        )

                    SONG ->
                        songRepository
                            .getAllSongs(1000)
                            .last()
                            .sortedBy { it.inLibrary }
                            .map { it.toMediaItem(parentId) }

                    RECENTS ->
                        songRepository
                            .getRecentSong(limit = 50, offset = 0)
                            .map { it.toMediaItem(parentId) }

                    PLAYLIST ->
                        localPlaylistRepository
                            .getAllLocalPlaylists()
                            .first()
                            .sortedBy { it.inLibrary }
                            .map {
                                browsableMediaItem(
                                    "$PLAYLIST/${it.id}",
                                    it.title,
                                    "${it.tracks?.size ?: 0} ${context.getString(R.string.track)}",
                                    it.thumbnail?.toUri(),
                                    MediaMetadata.MEDIA_TYPE_PLAYLIST,
                                )
                            }

                    HOME -> {
                        val temp =
                            homeRepository
                                .getHomeData(
                                    viewString = context.getString(R.string.view_count),
                                    songString = context.getString(R.string.song),
                                ).lastOrNull()
                                ?.data
                        listHomeItem.clear()
                        listHomeItem.addAll(temp?.second ?: emptyList())
                        if (!temp?.first.isNullOrEmpty()) {
                            var continueParam = temp.first
                            while (continueParam != null) {
                                homeRepository
                                    .getHomeDataContinue(
                                        continueParam,
                                        viewString = context.getString(R.string.view_count),
                                        songString = context.getString(R.string.song),
                                    ).lastOrNull()
                                    .let {
                                        listHomeItem.addAll(it?.data?.second ?: emptyList())
                                        continueParam = it?.data?.first
                                    }
                            }
                        }
                        listHomeItem.map {
                            browsableMediaItem(
                                "$HOME/${it.title}",
                                it.title,
                                it.subtitle,
                                null,
                                MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
                            )
                        }
                    }

                    else -> {
                        when {
                            parentId.startsWith("$HOME/") -> {
                                if (parentId.split("/").size == 2) {
                                    val homeItem =
                                        listHomeItem.find {
                                            it.title == parentId.split("/").getOrNull(1)
                                        }
                                    homeItem
                                        ?.contents
                                        ?.filter { it?.playlistId != null || it?.videoId != null }
                                        ?.mapNotNull {
                                            if (it?.playlistId != null) {
                                                browsableMediaItem(
                                                    id = "$HOME/${homeItem.title}/$PLAYLIST/${it.playlistId}",
                                                    title = it.title,
                                                    subtitle = it.description,
                                                    iconUri =
                                                        it.thumbnails
                                                            .lastOrNull()
                                                            ?.url
                                                            ?.toUri(),
                                                    mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST,
                                                )
                                            } else if (it?.videoId != null) {
                                                it
                                                    .toTrack()
                                                    .toSongEntity()
                                                    .toMediaItem("$HOME/${homeItem.title}/$SONG")
                                            } else {
                                                null
                                            }
                                        }
                                        ?: emptyList()
                                } else {
                                    val playlistId = parentId.split("/").getOrNull(3)
                                    if (playlistId != null) {
                                        val playlist =
                                            playlistRepository
                                                .getFullPlaylistData(playlistId, context.getString(R.string.view_count))
                                                .lastOrNull()
                                        if (playlist?.data?.tracks.isNullOrEmpty()) {
                                            emptyList()
                                        } else {
                                            playlist.data?.toPlaylistEntity()?.let { playlistRepository.insertAndReplacePlaylist(it) }
                                            playlist.data?.tracks?.map { track ->
                                                track
                                                    .toSongEntity()
                                                    .also {
                                                        songRepository.insertSong(it).first()
                                                    }.toMediaItem(parentId)
                                            } ?: emptyList()
                                        }
                                    } else {
                                        emptyList()
                                    }
                                }
                            }

                            parentId.startsWith("$PLAYLIST/") -> {
                                val playlistId = parentId.split("/").getOrNull(1)
                                if (playlistId != null) {
                                    val playlist =
                                        localPlaylistRepository.getLocalPlaylist(playlistId.toLong()).lastOrNull()?.data
                                    if (playlist != null) {
                                        Logger.w(TAG, "onGetChildren: $playlist")
                                        val tracks = playlist.tracks
                                        if (tracks.isNullOrEmpty()) {
                                            emptyList()
                                        } else {
                                            songRepository
                                                .getSongsByListVideoId(tracks)
                                                .lastOrNull()
                                                ?.map { it.toMediaItem(parentId) } ?: emptyList()
                                        }
                                    } else {
                                        emptyList()
                                    }
                                } else {
                                    emptyList()
                                }
                            }

                            else -> emptyList()
                        }
                    }
                },
                libraryParams,
            )
        }

    @UnstableApi
    override fun onGetItem(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        mediaId: String,
    ): ListenableFuture<LibraryResult<MediaItem>> =
        scope.future(Dispatchers.IO) {
            songRepository.getSongById(mediaId).first()?.let {
                LibraryResult.ofItem(it.toMediaItem(), null)
            } ?: streamRepository.getFullMetadata(mediaId).lastOrNull()?.data?.let {
                LibraryResult.ofItem(it.toMediaItemWithoutPath(), null)
            } ?: LibraryResult.ofError(SessionError.ERROR_UNKNOWN)
        }

    @UnstableApi
    override fun onSetMediaItems(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        mediaItems: MutableList<MediaItem>,
        startIndex: Int,
        startPositionMs: Long,
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
        mediaPlayerHandler.cancelPendingRestoration()
        val mediaId = mediaItems.firstOrNull()?.mediaId
        return Futures.transformAsync(
            scope.future {
                if (playFromCar(mediaId)) {
                    MediaSession.MediaItemsWithStartPosition(emptyList(), startIndex, startPositionMs)
                } else {
                    null
                }
            },
            { result ->
                result?.let { Futures.immediateFuture(it) } ?: run {
                    Logger.w(TAG, "onSetMediaItems: nothing to play for $mediaId")
                    Futures.immediateFailedFuture(IllegalStateException("Nothing to play for $mediaId"))
                }
            },
            MoreExecutors.directExecutor(),
        )
    }

    private suspend fun playFromCar(mediaId: String?): Boolean {
        val path = mediaId?.split("/") ?: return false
        return when (path.firstOrNull()) {
            SONG -> {
                val songId = path.getOrNull(1) ?: return false
                playRadio(resolveTrack(songId) ?: return false)
            }

            RECENTS -> {
                val songId = path.getOrNull(1) ?: return false
                val recentSongs = songRepository.getRecentSong(limit = 50, offset = 0)
                playList(recentSongs, songId, null, "Recents")
            }

            PLAYLIST -> {
                val playlistId = path.getOrNull(1) ?: return false
                val songId = path.getOrNull(2) ?: return false
                val playlist = localPlaylistRepository.getLocalPlaylist(playlistId.toLong()).lastOrNull()?.data ?: return false
                val tracks = playlist.tracks
                if (tracks.isNullOrEmpty()) return false
                val songs =
                    songRepository
                        .getSongsByListVideoId(tracks)
                        .lastOrNull()
                        ?.sortedBy { tracks.indexOf(it.videoId) }
                        ?: return false
                playList(songs, songId, playlistId, "${context.getString(R.string.playlists)} \"${playlist.title}\"")
            }

            HOME -> {
                val type = path.getOrNull(2) ?: return false
                val content = listHomeItem.find { it.title == path.getOrNull(1) }?.contents
                when (type) {
                    SONG -> {
                        val songId = path.getOrNull(3) ?: return false
                        val songs =
                            content
                                ?.filter { it?.videoId != null }
                                ?.mapNotNull { item -> item?.let { it.toTrack().copy(isExplicit = it.isExplicit == true) } }
                                .orEmpty()
                        val firstQueue = songs.firstOrNull { it.videoId == songId }
                            ?: return playRadio(resolveTrack(songId) ?: return false)
                        if (!allowed(firstQueue)) return false
                        songs.forEach {
                            songRepository.insertSong(it.toSongEntity()).first()
                        }
                        mediaPlayerHandler.setQueueData(
                            QueueData.Data(
                                listTracks = ArrayList(songs),
                                firstPlayedTrack = firstQueue,
                                playlistId = "RDAMVM$songId",
                                playlistName = "\"${firstQueue.title}\" Radio",
                                playlistType = PlaylistType.RADIO,
                                continuation = null,
                            ),
                        )
                        mediaPlayerHandler.loadMediaItem(firstQueue, Config.SONG_CLICK, 0)
                        true
                    }

                    PLAYLIST -> {
                        val songId = path.getOrNull(4) ?: return false
                        val playlistId = path.getOrNull(3) ?: return false
                        val playlistEntity = playlistRepository.getPlaylist(playlistId).first()
                        val tracks = playlistEntity?.tracks
                        if (tracks.isNullOrEmpty()) return false
                        val songs =
                            songRepository
                                .getSongsByListVideoId(tracks)
                                .first()
                                .sortedBy { tracks.indexOf(it.videoId) }
                        playList(songs, songId, playlistId, "${context.getString(R.string.playlists)} \"${playlistEntity.title}\"")
                    }

                    else -> false
                }
            }

            else -> false
        }
    }

    private suspend fun resolveTrack(songId: String): Track? =
        songRepository.getSongById(songId).first()?.toTrack()
            ?: lastSearch.second.firstOrNull { it.videoId == songId }
            ?: streamRepository.getFullMetadata(songId).lastOrNull()?.data

    private suspend fun allowed(track: Track): Boolean {
        if (!track.isExplicit || dataStoreManager.explicitContentEnabled.first() != DataStoreManager.Values.FALSE) {
            return true
        }
        mediaPlayerHandler.showToast(ToastType.ExplicitContent)
        return false
    }

    private suspend fun playRadio(track: Track): Boolean {
        if (!allowed(track)) return false
        mediaPlayerHandler.setQueueData(
            QueueData.Data(
                listTracks = arrayListOf(track),
                firstPlayedTrack = track,
                playlistId = "RDAMVM${track.videoId}",
                playlistName = "\"${track.title}\" Radio",
                playlistType = PlaylistType.RADIO,
                continuation = null,
            ),
        )
        mediaPlayerHandler.loadMediaItem(track, Config.SONG_CLICK, 0)
        return true
    }

    private suspend fun playList(
        songs: List<SongEntity>,
        songId: String,
        playlistId: String?,
        playlistName: String,
    ): Boolean {
        val index = songs.indexOfFirst { it.videoId == songId }
        val clickedSong = songs.getOrNull(index)?.toTrack() ?: return false
        if (!allowed(clickedSong)) return false
        mediaPlayerHandler.setQueueData(
            QueueData.Data(
                listTracks = songs.toArrayListTrack(),
                firstPlayedTrack = clickedSong,
                playlistId = playlistId,
                playlistName = playlistName,
                playlistType = PlaylistType.LOCAL_PLAYLIST,
                continuation = null,
            ),
        )
        mediaPlayerHandler.loadMediaItem(clickedSong, Config.PLAYLIST_CLICK, index)
        return true
    }

    private fun drawableUri(
        @DrawableRes id: Int,
    ) = Uri
        .Builder()
        .scheme(ContentResolver.SCHEME_ANDROID_RESOURCE)
        .authority(context.resources.getResourcePackageName(id))
        .appendPath(context.resources.getResourceTypeName(id))
        .appendPath(context.resources.getResourceEntryName(id))
        .build()

    private fun browsableMediaItem(
        id: String,
        title: String,
        subtitle: String?,
        iconUri: Uri?,
        mediaType: Int = MediaMetadata.MEDIA_TYPE_MUSIC,
    ) = MediaItem
        .Builder()
        .setMediaId(id)
        .setMediaMetadata(
            MediaMetadata
                .Builder()
                .setTitle(title)
                .setSubtitle(subtitle)
                .setArtist(subtitle)
                .setArtworkUri(iconUri)
                .setIsPlayable(false)
                .setIsBrowsable(true)
                .setMediaType(mediaType)
                .build(),
        ).build()

    private fun SongEntity.toMediaItem(path: String) =
        MediaItem
            .Builder()
            .setMediaId("$path/${this.videoId}")
            .setMediaMetadata(
                MediaMetadata
                    .Builder()
                    .setTitle(this.title)
                    .setSubtitle(this.artistName?.joinToString(", "))
                    .setArtist(this.artistName?.joinToString(" "))
                    .setArtworkUri(this.thumbnails?.toUri())
                    .setIsPlayable(true)
                    .setIsBrowsable(false)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                    .build(),
            ).build()

    private fun Track.toMediaItemWithoutPath(path: String? = SONG) =
        MediaItem
            .Builder()
            .setMediaId(if (path == null) this.videoId else "$path/${this.videoId}")
            .setMediaMetadata(
                MediaMetadata
                    .Builder()
                    .setTitle(this.title)
                    .setSubtitle(this.artists?.toListName()?.connectArtists())
                    .setArtist(this.artists?.toListName()?.connectArtists())
                    .setArtworkUri(
                        this.thumbnails
                            ?.lastOrNull()
                            ?.url
                            ?.toUri(),
                    ).setIsPlayable(true)
                    .setIsBrowsable(false)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                    .build(),
            ).build()

    companion object {
        const val ROOT = "root"
        const val SONG = "song"
        const val RECENTS = "recents"
        const val HOME = "home"
        const val ONLINE_PLAYLIST = "online_playlist"
        const val PLAYLIST = "playlist"
        const val SEARCH_DEBOUNCE_MS = 800L
        const val SEARCH_REUSE_MS = 10_000L
        const val MEDIA_SEARCH_SUPPORTED = "android.media.browse.SEARCH_SUPPORTED"
    }
}

