package com.sonique.app.viewModel

import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.viewModelScope
import com.sonique.app.expect.startWorker
import com.sonique.common.Config.ALBUM_CLICK
import com.sonique.common.Config.DOWNLOAD_CACHE
import com.sonique.common.Config.PLAYLIST_CLICK
import com.sonique.common.Config.RECOVER_TRACK_QUEUE
import com.sonique.common.Config.SHARE
import com.sonique.common.Config.SONG_CLICK
import com.sonique.common.SELECTED_LANGUAGE
import com.sonique.common.SUPPORTED_LANGUAGE
import com.sonique.common.STATUS_DONE
import com.sonique.domain.data.entities.AlbumEntity
import com.sonique.domain.data.entities.DownloadState
import com.sonique.domain.data.entities.LocalPlaylistEntity
import com.sonique.domain.data.entities.LyricsEntity
import com.sonique.domain.data.entities.NewFormatEntity
import com.sonique.domain.data.entities.NotificationEntity
import com.sonique.domain.data.entities.PlaylistEntity
import com.sonique.domain.data.entities.SongEntity
import com.sonique.domain.data.entities.SongInfoEntity
import com.sonique.domain.data.model.browse.album.Track
import com.sonique.domain.data.model.canvas.CanvasResult
import com.sonique.domain.data.model.download.DownloadProgress
import com.sonique.domain.data.model.intent.GenericIntent
import com.sonique.domain.data.model.metadata.Lyrics
import com.sonique.domain.data.model.streams.TimeLine
import com.sonique.domain.extension.isSong
import com.sonique.domain.extension.isVideo
import com.sonique.domain.extension.toGenericMediaItem
import com.sonique.domain.manager.DataStoreManager
import com.sonique.domain.manager.DataStoreManager.Values.TRUE
import com.sonique.domain.mediaservice.handler.ControlState
import com.sonique.domain.mediaservice.handler.DownloadHandler
import com.sonique.domain.mediaservice.handler.NowPlayingTrackState
import com.sonique.domain.mediaservice.handler.PlayerEvent
import com.sonique.domain.mediaservice.handler.PlaylistType
import com.sonique.domain.mediaservice.handler.QueueData
import com.sonique.domain.mediaservice.handler.RepeatState
import com.sonique.domain.mediaservice.handler.SimpleMediaState
import com.sonique.domain.mediaservice.handler.SleepTimerState
import com.sonique.domain.repository.AlbumRepository
import com.sonique.domain.repository.CacheRepository
import com.sonique.domain.repository.CommonRepository
import com.sonique.domain.repository.LocalPlaylistRepository
import com.sonique.domain.repository.LyricsCanvasRepository
import com.sonique.domain.repository.PlaylistRepository
import com.sonique.domain.repository.SongRepository
import com.sonique.domain.repository.StreamRepository
import com.sonique.domain.repository.UpdateRepository
import com.sonique.domain.data.entities.TranslatedLyricsEntity
import com.sonique.domain.utils.Resource
import com.sonique.domain.utils.toListName
import com.sonique.domain.utils.toLyrics
import com.sonique.domain.utils.toLyricsEntity
import com.sonique.domain.utils.toSongEntity
import com.sonique.domain.utils.toSyncedLyrics
import com.sonique.domain.utils.toTrack
import com.sonique.domain.utils.isVideoThumbnailUrl
import com.sonique.domain.utils.toHighResThumbnailUrl
import com.sonique.logger.LogLevel
import com.sonique.logger.Logger
import com.sonique.app.Platform
import com.sonique.app.expect.preloadImage
import com.sonique.app.expect.getDownloadFolderPath
import com.sonique.app.expect.ui.toByteArray
import com.sonique.app.getPlatform
import com.sonique.app.utils.VersionManager
import com.sonique.app.viewModel.base.BaseViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.cancellable
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.lastOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import sonique.composeapp.generated.resources.Res
import sonique.composeapp.generated.resources.added_to_queue
import sonique.composeapp.generated.resources.added_to_youtube_liked
import sonique.composeapp.generated.resources.error
import sonique.composeapp.generated.resources.play_next
import sonique.composeapp.generated.resources.removed_from_youtube_liked
import sonique.composeapp.generated.resources.shared
import sonique.composeapp.generated.resources.updated
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.reflect.KClass

@OptIn(ExperimentalCoroutinesApi::class)
class SharedViewModel(
    private val dataStoreManager: DataStoreManager,
    private val streamRepository: StreamRepository,
    private val updateRepository: UpdateRepository,
    private val songRepository: SongRepository,
    private val albumRepository: AlbumRepository,
    private val localPlaylistRepository: LocalPlaylistRepository,
    private val playlistRepository: PlaylistRepository,
    private val lyricsCanvasRepository: LyricsCanvasRepository,
    private val cacheRepository: CacheRepository,
    private val commonRepository: CommonRepository,
) : BaseViewModel() {
    var isFirstLiked: Boolean = false
    var isFirstMiniplayer: Boolean = false
    var isFirstSuggestions: Boolean = false
    var showedUpdateDialog: Boolean = false

    private val _isCheckingUpdate = MutableStateFlow(false)
    val isCheckingUpdate: StateFlow<Boolean> = _isCheckingUpdate

    private var _liked: MutableStateFlow<Boolean> = MutableStateFlow(false)
    val liked: SharedFlow<Boolean> = _liked.asSharedFlow()

    var isServiceRunning: Boolean = false

    private var _sleepTimerState = MutableStateFlow<SleepTimerState>(SleepTimerState(false, 0))
    val sleepTimerState: StateFlow<SleepTimerState> = _sleepTimerState.asStateFlow()
    private var regionCode: String? = null
    private var language: String? = null
    private var quality: String? = null

    private var _format: MutableStateFlow<NewFormatEntity?> = MutableStateFlow(null)
    val format: SharedFlow<NewFormatEntity?> = _format.asSharedFlow()

    private val _extractSource: MutableStateFlow<String?> = MutableStateFlow(null)
    val extractSource: StateFlow<String?> = _extractSource.asStateFlow()

    private var _canvas: MutableStateFlow<CanvasResult?> = MutableStateFlow(null)
    val canvas: StateFlow<CanvasResult?> = _canvas

    private var canvasJob: Job? = null

    sealed class DownloadStatus {
        data object Idle : DownloadStatus()
        data class Downloading(val progress: Float) : DownloadStatus()
        data object Verifying : DownloadStatus()
        data class Downloaded(val path: String) : DownloadStatus()
    }

    private val _downloadStatus = MutableStateFlow<DownloadStatus>(DownloadStatus.Idle)
    val downloadStatus = _downloadStatus.asStateFlow()

    private val _showInstallPrompt = MutableStateFlow(false)
    val showInstallPrompt = _showInstallPrompt.asStateFlow()

    fun updateDownloadStatus(status: DownloadStatus) {
        _downloadStatus.value = status
        if (status is DownloadStatus.Downloaded) {
            _showInstallPrompt.value = true
        }
    }

    fun dismissInstallPrompt() {
        _showInstallPrompt.value = false
    }
    
    fun cancelDownload() {
        viewModelScope.launch {
            onUIEvent(UIEvent.CancelDownload)
            _downloadStatus.value = DownloadStatus.Idle
        }
    }
    
    fun installUpdate(path: String) {
        viewModelScope.launch {
            onUIEvent(UIEvent.InstallUpdate(path))
        }
    }

    private val _showChangelog = MutableStateFlow(false)
    val showChangelog = _showChangelog.asStateFlow()
    private val _showChangelogSheet = MutableStateFlow(false)
    val showChangelogSheet = _showChangelogSheet.asStateFlow()
    private val _changelogText = MutableStateFlow("")
    val changelogText = _changelogText.asStateFlow()
    private val _changelogVersionName = MutableStateFlow("")
    val changelogVersionName = _changelogVersionName.asStateFlow()

    fun openChangelogSheet() {
        _showChangelogSheet.value = true
    }

    fun dismissChangelogSheet() {
        _showChangelogSheet.value = false
        viewModelScope.launch {
            dataStoreManager.setLastVersionCode(VersionManager.getVersionCode())
        }
    }

    fun fetchAndShowChangelog(forceShow: Boolean = true) {
        viewModelScope.launch {
            val versionName = VersionManager.getVersionName()
            val cleanVersion = versionName.removePrefix("v").trim()

            // 1. Try fetching release notes for current version tag from GitHub
            val specificResult = try {
                updateRepository.fetchChangelog(cleanVersion)
            } catch (e: Exception) {
                null
            }

            if (!specificResult.isNullOrBlank()) {
                _changelogText.value = specificResult
                _changelogVersionName.value = cleanVersion
                if (forceShow) {
                    _showChangelog.value = true
                }
                return@launch
            }

            // 2. If tag not found on GitHub yet (e.g. pre-release development build),
            // dynamically fetch all published releases and display the latest one
            val allReleases = updateRepository.fetchAllReleases().getOrNull()
            val latest = allReleases?.firstOrNull()
            if (latest != null && latest.changelog.isNotBlank()) {
                _changelogText.value = latest.changelog
                _changelogVersionName.value = latest.version.removePrefix("v").trim()
                if (forceShow) {
                    _showChangelog.value = true
                }
            } else {
                _changelogText.value = ""
                _changelogVersionName.value = cleanVersion
                if (forceShow) {
                    _showChangelog.value = true
                }
            }
        }
    }

    private fun checkChangelog() {
        viewModelScope.launch {
            val lastVersion = dataStoreManager.lastVersionCode.first()
            val currentVersion = VersionManager.getVersionCode()
            if (currentVersion > lastVersion) {
                if (lastVersion == 0) {
                    // First time or restore - mark it as seen silently
                    dataStoreManager.setLastVersionCode(currentVersion)
                } else {
                    fetchAndShowChangelog(forceShow = true)
                    dataStoreManager.setLastVersionCode(currentVersion)
                }
            }
        }
    }

    fun viewFullChangelogFromWhatsNew() {
        _showChangelog.value = false
        _showChangelogSheet.value = true
    }

    fun dismissChangelog() {
        _showChangelog.value = false
        _showChangelogSheet.value = false
        viewModelScope.launch {
            dataStoreManager.setLastVersionCode(VersionManager.getVersionCode())
        }
    }

    private val _showGitHubPopup = MutableStateFlow<Boolean>(false)
    val showGitHubPopup: StateFlow<Boolean> = _showGitHubPopup.asStateFlow()

    private val _getVideo = MutableStateFlow<Boolean>(false)
    val getVideo: StateFlow<Boolean> = _getVideo.asStateFlow()

    private val _intent: MutableStateFlow<GenericIntent?> = MutableStateFlow(null)
    val intent: StateFlow<GenericIntent?> = _intent

    private var getFormatFlowJob: Job? = null

    var playlistId: MutableStateFlow<String?> = MutableStateFlow(null)

    var isFullScreen: Boolean = false

    private var _nowPlayingState = MutableStateFlow<NowPlayingTrackState?>(null)
    val nowPlayingState: StateFlow<NowPlayingTrackState?> = _nowPlayingState

    fun getQueueDataState() = mediaPlayerHandler.queueData
    val queueData = mediaPlayerHandler.queueData

    private var _controllerState =
        MutableStateFlow<ControlState>(
            ControlState(
                isPlaying = false,
                isShuffle = false,
                repeatState = RepeatState.None,
                isLiked = false,
                isNextAvailable = false,
                isPreviousAvailable = false,
                isCrossfading = false,
                volume = 1f,
            ),
        )
    val controllerState: StateFlow<ControlState> = _controllerState

    private var _timeline =
        MutableStateFlow<TimeLine>(
            TimeLine(
                current = -1L,
                total = -1L,
                bufferedPercent = 0,
                loading = false,
            ),
        )
    val timeline: StateFlow<TimeLine> = _timeline

    private var _nowPlayingScreenData =
        MutableStateFlow<NowPlayingScreenData>(
            NowPlayingScreenData.initial(),
        )
    val nowPlayingScreenData: StateFlow<NowPlayingScreenData> = _nowPlayingScreenData

    private var _likeStatus = MutableStateFlow<Boolean>(false)
    val likeStatus: StateFlow<Boolean> = _likeStatus

    val ambienceMode: StateFlow<Boolean> = dataStoreManager.ambienceMode
        .map { it == DataStoreManager.TRUE }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), false)


    val enableLiquidGlass: StateFlow<Boolean> = dataStoreManager.enableLiquidGlass
        .map { it == DataStoreManager.TRUE }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), false)

    val enablePageTransitions: StateFlow<Boolean> = dataStoreManager.enablePageTransitions
        .map { it == DataStoreManager.TRUE }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), false)


    val continueListeningLayout: StateFlow<String> = dataStoreManager.getString("continue_listening_layout")
        .map { it ?: "list" }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), "list")

    val playerScreenStyle: StateFlow<String> = dataStoreManager.playerScreenStyle
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), "modern")

    val liquidGlassGlassiness: StateFlow<Float> = dataStoreManager.liquidGlassGlassiness
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), 0.5f)

    val openAppTime: StateFlow<Int> = dataStoreManager.openAppTime.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), 0)

    val showMostPlayed: StateFlow<Boolean> = dataStoreManager.showMostPlayed
        .map { it == DataStoreManager.TRUE }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), true)

    private val _shareSavedLyrics: MutableStateFlow<Boolean> = MutableStateFlow(true)
    val shareSavedLyrics: StateFlow<Boolean> get() = _shareSavedLyrics

    private val viewModelInitTimestamp = TimeSource.Monotonic.markNow()

    init {
        viewModelScope.launch {
            log("SharedViewModel init")
            if (dataStoreManager.appVersion.first() != VersionManager.getVersionName()) {
                dataStoreManager.resetOpenAppTime()
                dataStoreManager.setAppVersion(
                    VersionManager.getVersionName(),
                )
            }
            dataStoreManager.openApp()
            dataStoreManager.getString("miniplayer_guide").first().let {
                isFirstMiniplayer = it != STATUS_DONE
            }
            dataStoreManager.getString("suggest_guide").first().let {
                isFirstSuggestions = it != STATUS_DONE
            }
            dataStoreManager.getString("liked_guide").first().let {
                isFirstLiked = it != STATUS_DONE
            }

            dataStoreManager.getString("liked_guide").first().let {
                isFirstLiked = it != STATUS_DONE
            }
            checkChangelog()
            checkGitHubPopup()

                    nowPlayingState
                        .filterNotNull()
                        .flatMapLatest { nowPlayingState ->
                            timeline.map { timeLine ->
                                Pair(timeLine, nowPlayingState)
                            }
                        }.distinctUntilChanged { old, new ->
                            val oldId = old.second.mediaItem.mediaId.removePrefix("Video")
                            val newId = new.second.mediaItem.mediaId.removePrefix("Video")
                            (old.first.total.toString() + oldId).hashCode() ==
                                (new.first.total.toString() + newId).hashCode()
                        }.collectLatest {
                            log("Timeline job ${(it.first.total.toString() + it.second.mediaItem.mediaId).hashCode()}")
                            val nowPlaying = it.second
                            val timeline = it.first
                            if (timeline.total > 0) {
                                val currentVid = nowPlaying.mediaItem.mediaId.removePrefix("Video")
                                if (nowPlayingScreenData.value.canvasData == null && currentVid.isNotBlank()) {
                                    Logger.w(tag, "Duration is ${timeline.total}")
                                    Logger.w(tag, "MediaId is $currentVid")
                                    getCanvas(currentVid, (timeline.total / 1000).toInt())
                                }
                                if (nowPlayingScreenData.value.lyricsData == null) {
                                    Logger.w(tag, "Get lyrics on timeline update")
                                    setLyricsProvider()
                                }
                            }
                        }

            launch {
                dataStoreManager.lyricsProvider.distinctUntilChanged().collectLatest {
                    setLyricsProvider()
                }
            }
            launch {
                dataStoreManager.lyricsAutoFallback.distinctUntilChanged().collectLatest {
                    setLyricsProvider()
                }
            }
            launch {
                dataStoreManager.spotifyCanvas.distinctUntilChanged().collectLatest { enabled ->
                    if (enabled == TRUE) {
                        val nowPlaying = nowPlayingState.value
                        val tl = timeline.value
                        if (nowPlaying != null && tl.total > 0 && nowPlaying.mediaItem.isSong() && nowPlayingScreenData.value.canvasData == null) {
                            getCanvas(nowPlaying.mediaItem.mediaId, (tl.total / 1000).toInt())
                        }
                    } else {
                        _canvas.value = null
                        _nowPlayingScreenData.update { it.copy(canvasData = null) }
                    }
                }
            }
        }
        viewModelScope.launch {
            var lastMediaIdForLyrics: String? = null
            mediaPlayerHandler.nowPlayingState
                .collectLatest { state ->
                    Logger.w(tag, "NowPlayingState is $state")
                    canvasJob?.cancel()
                    _nowPlayingState.value = state

                    val videoId = if (state.mediaItem.isVideo()) {
                        state.mediaItem.mediaId.removePrefix("Video")
                    } else {
                        state.mediaItem.mediaId
                    }
                    val currentSongEntity = if (state.songEntity?.videoId == videoId) {
                        state.songEntity
                    } else {
                        null
                    }

                    val resolvedTitle = state.track?.title
                        ?: currentSongEntity?.title
                        ?: state.mediaItem.metadata.title?.toString()
                        ?: ""
                    val resolvedArtist = state.track?.artists?.toListName()?.joinToString(", ")
                        ?: currentSongEntity?.artistName?.joinToString(", ")
                        ?: state.mediaItem.metadata.artist?.toString()
                        ?: ""
                    val resolvedThumbnail = currentSongEntity?.thumbnails
                        ?: state.track?.thumbnails?.lastOrNull()?.url
                        ?: state.mediaItem.metadata.artworkUri?.toString()

                    val isVideoTrack = state.mediaItem.isVideo() || isVideoThumbnailUrl(resolvedThumbnail)
                    val isArtAlreadyResolved = (!resolvedThumbnail.isNullOrBlank() && !isVideoThumbnailUrl(resolvedThumbnail)) ||
                        (currentSongEntity?.thumbnails?.let { !isVideoThumbnailUrl(it) } == true)
                    val isArtworkLoading = isVideoTrack && !isArtAlreadyResolved
                    val displayThumbnail = if (isArtworkLoading) {
                        null
                    } else {
                        resolvedThumbnail?.toHighResThumbnailUrl()
                    }

                    val isNewTrack = videoId.isNotEmpty() && videoId != lastMediaIdForLyrics
                    if (isNewTrack) {
                        lastMediaIdForLyrics = videoId
                        _canvas.value = null
                        canvasJob?.cancel()
                    }

                    _nowPlayingScreenData.update { currentData ->
                        currentData.copy(
                            nowPlayingTitle = resolvedTitle,
                            artistName = resolvedArtist,
                            isVideo = false,
                            thumbnailURL = displayThumbnail,
                            isArtworkLoading = isArtworkLoading,
                            isExplicit = currentSongEntity?.isExplicit ?: false,
                            playlistName =
                                mediaPlayerHandler.queueData.value
                                    ?.data
                                    ?.playlistName ?: "",
                            lyricsData = if (isNewTrack) null else currentData.lyricsData,
                            canvasData = if (isNewTrack) null else currentData.canvasData,
                        )
                    }

                    if (isNewTrack) {
                        setLyricsProvider()
                    }

                    if (currentSongEntity != null) {
                        _liked.value = currentSongEntity.liked == true
                    }

                    state.mediaItem.let { now ->
                        _canvas.value = null
                        if (now.mediaId.isNotEmpty()) {
                            launch { getLikeStatus(now.mediaId) }
                            launch { getSongInfo(now.mediaId) }
                            launch { getFormat(now.mediaId) }
                            if (isArtworkLoading) {
                                launch { resolveAndApplyAudioArtwork(now, resolvedTitle, resolvedArtist, resolvedThumbnail) }
                            }
                            val currentQueue = mediaPlayerHandler.queueData.value?.data?.listTracks
                            if (!currentQueue.isNullOrEmpty()) {
                                prefetchQueueArtwork(currentQueue, now.mediaId)
                            }
                        }
                    }
                }
        }
        viewModelScope.launch {
            val job1 =
                launch {
                    mediaPlayerHandler.simpleMediaState.collect { mediaState ->
                        when (mediaState) {
                            is SimpleMediaState.Buffering -> {
                                _timeline.update {
                                    it.copy(
                                        loading = true,
                                    )
                                }
                            }

                            SimpleMediaState.Initial -> {
                                _timeline.update { it.copy(loading = false) }
                            }

                            SimpleMediaState.Ended -> {
                                _timeline.update {
                                    it.copy(
                                        current = it.total.coerceAtLeast(0L),
                                        bufferedPercent = 0,
                                        loading = false,
                                    )
                                }
                            }

                            is SimpleMediaState.Progress -> {
                                if (mediaState.progress >= 0L && mediaState.progress != _timeline.value.current) {
                                    if (_timeline.value.total > 0L) {
                                        _timeline.update {
                                            it.copy(
                                                current = mediaState.progress,
                                                loading = false,
                                            )
                                        }
                                    } else {
                                        _timeline.update {
                                            it.copy(
                                                current = mediaState.progress,
                                                loading = true,
                                                total = mediaPlayerHandler.getPlayerDuration(),
                                            )
                                        }
                                    }
                                } else {
                                    _timeline.update {
                                        it.copy(
                                            loading = true,
                                        )
                                    }
                                }
                            }

                            is SimpleMediaState.Loading -> {
                                _timeline.update {
                                    it.copy(
                                        bufferedPercent = mediaState.bufferedPercentage,
                                        total = mediaState.duration,
                                    )
                                }
                            }

                            is SimpleMediaState.Ready -> {
                                _timeline.update {
                                    it.copy(
                                        current = mediaPlayerHandler.getProgress(),
                                        loading = false,
                                        total = mediaState.duration,
                                    )
                                }
                            }
                        }
                    }
                }
            val controllerJob =
                launch {
                    Logger.w(tag, "ControllerJob is running")
                    mediaPlayerHandler.controlState.collectLatest {
                        Logger.w(tag, "ControlState is $it")
                        _controllerState.value = it
                    }
                }
            val sleepTimerJob =
                launch {
                    mediaPlayerHandler.sleepTimerState.collectLatest {
                        _sleepTimerState.value = it
                    }
                }
            val playlistNameJob =
                launch {
                    mediaPlayerHandler.queueData.collectLatest { queueData ->
                        _nowPlayingScreenData.update {
                            it.copy(playlistName = it.playlistName)
                        }
                        val tracks = queueData?.data?.listTracks
                        if (!tracks.isNullOrEmpty()) {
                            prefetchQueueArtwork(tracks, _nowPlayingState.value?.mediaItem?.mediaId)
                        }
                    }
                }
        }
         
        checkAllDownloadingSongs()
        checkAllDownloadingPlaylists()
        checkAllDownloadingLocalPlaylists()
        
        runWorker()
    }

    fun setIntent(intent: GenericIntent?) {
        _intent.value = intent
    }

    private fun getLikeStatus(videoId: String?) {
        viewModelScope.launch {
            if (videoId != null) {
                val cleanId = videoId.removePrefix("Video")
                songRepository.getLikeStatus(cleanId).collectLatest { status ->
                    _likeStatus.value = status
                }
            }
        }
    }

    private fun getCanvas(
        videoId: String,
        duration: Int,
    ) {
        Logger.w(tag, "Start getCanvas: $videoId $duration")

        canvasJob = viewModelScope.launch {
            if (dataStoreManager.spotifyCanvas.first() == TRUE) {
                lyricsCanvasRepository.getCanvas(dataStoreManager, videoId, duration).cancellable().collect { response ->
                    val cleanTargetId = videoId.removePrefix("Video")
                    val currentMediaId = nowPlayingState.value?.mediaItem?.mediaId?.removePrefix("Video")
                    if (currentMediaId != cleanTargetId) {
                        Logger.w(tag, "Ignoring canvas response for stale track: $cleanTargetId (current: $currentMediaId)")
                        return@collect
                    }
                    val data = response.data
                    when (response) {
                        is Resource.Success -> {
                            if (data != null) {
                                _canvas.value = data
                                _nowPlayingScreenData.update {
                                    it.copy(
                                        canvasData =
                                            NowPlayingScreenData.CanvasData(
                                                isVideo = data.isVideo,
                                                url = data.canvasUrl,
                                            ),
                                    )
                                }

                                if (data.isVideo) lyricsCanvasRepository.updateCanvasUrl(videoId, data.canvasUrl)

                                data.canvasThumbUrl?.let { lyricsCanvasRepository.updateCanvasThumbUrl(videoId, it) }
                            }
                        }

                        else -> {
                            log("Get canvas error: ${response.message}", LogLevel.WARN)
                            val cachedUrl = nowPlayingState.value?.songEntity?.canvasUrl
                            if (currentMediaId == cleanTargetId && !cachedUrl.isNullOrBlank()) {
                                _nowPlayingScreenData.update {
                                    it.copy(
                                        canvasData =
                                            NowPlayingScreenData.CanvasData(
                                                isVideo = cachedUrl.contains(".mp4"),
                                                url = cachedUrl,
                                            ),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    suspend fun getString(key: String): String? = dataStoreManager.getString(key).first()

    fun putString(
        key: String,
        value: String,
    ) {
        viewModelScope.launch { dataStoreManager.putString(key, value) }
    }

    fun setSleepTimer(minutes: Int) {
        mediaPlayerHandler.sleepStart(minutes)
    }

    fun stopSleepTimer() {
        mediaPlayerHandler.sleepStop()
    }

    private var _downloadState: MutableStateFlow<DownloadHandler.Download?> = MutableStateFlow(null)
    var downloadState: StateFlow<DownloadHandler.Download?> = _downloadState.asStateFlow()

    fun checkIsRestoring() {
        viewModelScope.launch {
            val downloadedCacheKeys = cacheRepository.getAllCacheKeys(DOWNLOAD_CACHE)
            songRepository.getDownloadedSongs().first().let { songs ->
                songs?.forEach { song ->
                    if (!downloadedCacheKeys.contains(song.videoId)) {
                        songRepository.updateDownloadState(
                            song.videoId,
                            DownloadState.STATE_NOT_DOWNLOADED,
                        )
                    }
                }
            }
            playlistRepository.getAllDownloadedPlaylist().first().let { list ->
                for (data in list) {
                    when (data) {
                        is AlbumEntity -> {
                            val tracks = data.tracks ?: emptyList()
                            if (tracks.isEmpty() ||
                                (
                                    !downloadedCacheKeys.containsAll(
                                        tracks,
                                    )
                                )
                            ) {
                                albumRepository.updateAlbumDownloadState(
                                    data.browseId,
                                    DownloadState.STATE_NOT_DOWNLOADED,
                                )
                            }
                        }

                        is PlaylistEntity -> {
                            val tracks = data.tracks ?: emptyList()
                            if (tracks.isEmpty() ||
                                (
                                    !downloadedCacheKeys.containsAll(
                                        tracks,
                                    )
                                )
                            ) {
                                playlistRepository.updatePlaylistDownloadState(
                                    data.id,
                                    DownloadState.STATE_NOT_DOWNLOADED,
                                )
                            }
                        }

                        is LocalPlaylistEntity -> {
                            val tracks = data.tracks ?: emptyList()
                            if (tracks.isEmpty() ||
                                (
                                    !downloadedCacheKeys.containsAll(
                                        tracks,
                                    )
                                )
                            ) {
                                localPlaylistRepository.updateLocalPlaylistDownloadState(
                                    DownloadState.STATE_NOT_DOWNLOADED,
                                    data.id,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    fun insertLyrics(lyrics: LyricsEntity) {
        viewModelScope.launch {
            lyricsCanvasRepository.insertLyrics(lyrics)
        }
    }

    private fun getSavedLyrics(track: Track) {
        viewModelScope.launch {
            lyricsCanvasRepository.getSavedLyrics(track.videoId).cancellable().collectLatest { lyrics ->
                if (lyrics != null) {
                    val lyricsData = lyrics.toLyrics()
                    Logger.d(tag, "Saved Lyrics $lyricsData")
                    updateLyrics(
                        track.videoId,
                        track.durationSeconds ?: 0,
                        lyricsData,
                        false,
                        LyricsProvider.OFFLINE,
                    )
                    getAITranslationLyrics(track.videoId, lyricsData)
                }
            }
        }
    }

    fun loadSharedMediaItem(videoId: String) {
        viewModelScope.launch {
            streamRepository.getFullMetadata(videoId).collectLatest { response ->
                val track = response.data
                when (response) {
                    is Resource.Success if (track != null) -> {
                        mediaPlayerHandler.setQueueData(
                            QueueData.Data(
                                listTracks = arrayListOf(track),
                                firstPlayedTrack = track,
                                playlistId = "RDAMVM$videoId",
                                playlistName = getString(Res.string.shared),
                                playlistType = PlaylistType.RADIO,
                                continuation = null,
                            ),
                        )
                        loadMediaItemFromTrack(track, SONG_CLICK)
                    }

                    else -> {
                        log("Load shared media item error: ${response.message}", LogLevel.WARN)
                        makeToast("${getString(Res.string.error)}: ${response.message}")
                    }
                }
            }
        }
    }

    fun loadMediaItemFromTrack(
        track: Track,
        type: String,
        index: Int? = null,
    ) {
        viewModelScope.launch {
            quality = dataStoreManager.quality.first()
            mediaPlayerHandler.clearMediaItems()
            songRepository.insertSong(track.toSongEntity()).lastOrNull()?.let {

                songRepository
                    .getSongById(track.videoId)
                    .collect { songEntity ->
                        if (songEntity != null) {
                            Logger.w("Check like", "loadMediaItemFromTrack ${songEntity.liked}")
                            _liked.value = songEntity.liked
                        }
                    }
            }
            track.durationSeconds?.let {
                songRepository.updateDurationSeconds(
                    it,
                    track.videoId,
                )
            }
            withContext(Dispatchers.Main) {
                mediaPlayerHandler.addMediaItem(track.toGenericMediaItem(), playWhenReady = type != RECOVER_TRACK_QUEUE)
            }

            when (type) {
                SONG_CLICK -> {
                    mediaPlayerHandler.getRelated(track.videoId)
                }

                SHARE -> {
                    mediaPlayerHandler.getRelated(track.videoId)
                }

                PLAYLIST_CLICK -> {
                    if (index == null) {
 
                        loadPlaylistOrAlbum(index = 0)
                    } else {
 
                        loadPlaylistOrAlbum(index = index)
                    }
                }

                ALBUM_CLICK -> {
                    if (index == null) {
 
                        loadPlaylistOrAlbum(index = 0)
                    } else {
 
                        loadPlaylistOrAlbum(index = index)
                    }
                }
            }
        }
    }

    private val _uiEvent = kotlinx.coroutines.flow.MutableSharedFlow<UIEvent>()
    val uiEvent = _uiEvent.asSharedFlow()

    fun onUIEvent(uiEvent: UIEvent) =
        viewModelScope.launch {
            when (uiEvent) {
                is UIEvent.DownloadUpdate,
                UIEvent.CancelDownload,
                is UIEvent.InstallUpdate -> {
                    _uiEvent.emit(uiEvent)
                }

                UIEvent.Backward ->
                    mediaPlayerHandler.onPlayerEvent(
                        PlayerEvent.Backward,
                    )

                UIEvent.Forward -> mediaPlayerHandler.onPlayerEvent(PlayerEvent.Forward)
                UIEvent.PlayPause ->
                    mediaPlayerHandler.onPlayerEvent(
                        PlayerEvent.PlayPause,
                    )

                UIEvent.Next -> mediaPlayerHandler.onPlayerEvent(PlayerEvent.Next)
                UIEvent.Previous ->
                    mediaPlayerHandler.onPlayerEvent(
                        PlayerEvent.Previous,
                    )

                UIEvent.Stop -> mediaPlayerHandler.onPlayerEvent(PlayerEvent.Stop)
                UIEvent.Shuffle -> mediaPlayerHandler.onPlayerEvent(PlayerEvent.Shuffle)
                UIEvent.Repeat -> mediaPlayerHandler.onPlayerEvent(PlayerEvent.Repeat)
                is UIEvent.UpdateProgress -> {
                    mediaPlayerHandler.onPlayerEvent(
                        PlayerEvent.UpdateProgress(
                            uiEvent.newProgress,
                        ),
                    )
                }
                is UIEvent.UpdateVolume -> {
                    val newVolume = uiEvent.newVolume
                    dataStoreManager.setPlayerVolume(newVolume)
                    mediaPlayerHandler.onPlayerEvent(
                        PlayerEvent.UpdateVolume(
                            newVolume,
                        ),
                    )
                }
                UIEvent.ToggleLike -> {
                    mediaPlayerHandler.onPlayerEvent(PlayerEvent.ToggleLike)
                }
            }
        }

    override fun onCleared() {
        Logger.w("Check onCleared", "onCleared")
    }

    fun getLocation() {
        viewModelScope.launch {
            regionCode = dataStoreManager.location.first() ?: ""
            quality = dataStoreManager.quality.first() ?: ""
            language =
                dataStoreManager.getString(SELECTED_LANGUAGE).first()
                    ?: SUPPORTED_LANGUAGE.codes.first()
        }
    }

    private fun checkAllDownloadingLocalPlaylists() {
        viewModelScope.launch {
            localPlaylistRepository.getAllDownloadingLocalPlaylists().collectLatest { playlists ->
                playlists.forEach { playlist ->
                    localPlaylistRepository.updateDownloadState(playlist.id, 0, successMessage = getString(Res.string.updated)).lastOrNull()
                }
            }
        }
    }

    private fun checkAllDownloadingPlaylists() {
        viewModelScope.launch {
            playlistRepository.getAllDownloadingPlaylist().collectLatest { list ->
                list.forEach { data ->
                    when (data) {
                        is AlbumEntity -> {
                            albumRepository.updateAlbumDownloadState(data.browseId, 0)
                        }

                        is PlaylistEntity -> {
                            playlistRepository.updatePlaylistDownloadState(data.id, 0)
                        }

                    }
                }
            }
        }
    }

    private suspend fun checkGitHubPopup() {
        val neverShow = dataStoreManager.neverShowGithubPopup.first()
        if (neverShow) return

        val currentCount = dataStoreManager.githubPopupShownCount.first()
        val newCount = currentCount + 1
        dataStoreManager.setGithubPopupShownCount(newCount)

        // Show on 1st launch (or first time after update), then on 5th, then every 20 launches
        if (newCount == 1 || newCount == 5 || (newCount > 5 && (newCount - 5) % 20 == 0)) {
            _showGitHubPopup.value = true
        }
    }

    fun dismissGitHubPopup() {
        _showGitHubPopup.value = false
    }

    fun neverShowGitHubPopupAgain() {
        _showGitHubPopup.value = false
        viewModelScope.launch {
            dataStoreManager.setNeverShowGithubPopup(true)
        }
    }

    fun devSimulateAppUpdate() {
        viewModelScope.launch {
            dataStoreManager.setLastVersionCode(1)
            fetchAndShowChangelog(forceShow = true)
        }
    }

    fun devResetGitHubPopup() {
        viewModelScope.launch {
            dataStoreManager.setNeverShowGithubPopup(false)
            dataStoreManager.setGithubPopupShownCount(0)
            _showGitHubPopup.value = true
        }
    }

    fun setShowMostPlayed(show: Boolean) {
        viewModelScope.launch {
            dataStoreManager.setShowMostPlayed(show)
        }
    }

    private fun checkAllDownloadingSongs() {
        viewModelScope.launch {
            songRepository.getDownloadingSongs().collect { songs ->
                songs?.forEach { song ->
                    songRepository.updateDownloadState(
                        song.videoId,
                        DownloadState.STATE_NOT_DOWNLOADED,
                    )
                }
            }
            songRepository.getPreparingSongs().collect { songs ->
                songs.forEach { song ->
                    songRepository.updateDownloadState(
                        song.videoId,
                        DownloadState.STATE_NOT_DOWNLOADED,
                    )
                }
            }
        }
    }

    private fun getFormat(mediaId: String?) {
        if (mediaId != _format.value?.videoId && !mediaId.isNullOrEmpty()) {
            _format.value = null
            _extractSource.value = streamRepository.getExtractSource(mediaId)
            getFormatFlowJob?.cancel()
            getFormatFlowJob =
                viewModelScope.launch {
                    streamRepository.getFormatFlow(mediaId).cancellable().collectLatest { f ->
                        Logger.w(tag, "Get format for $mediaId: $f")
                        if (f != null) {
                            _format.emit(f)
                        } else {
                            _format.emit(null)
                        }
                        _extractSource.value = streamRepository.getExtractSource(mediaId)
                    }
                }
        }
    }

    private var songInfoJob: Job? = null
    private var artworkResolutionJob: Job? = null

    private fun resolveAndApplyAudioArtwork(
        mediaItem: com.sonique.domain.data.player.GenericMediaItem,
        title: String,
        artist: String?,
        fallbackThumbnail: String?,
    ) {
        artworkResolutionJob?.cancel()
        artworkResolutionJob = viewModelScope.launch(Dispatchers.IO) {
            val cleanMediaId = mediaItem.mediaId.removePrefix("Video")
            val resolvedArt = songRepository.resolveAudioTrackArtwork(
                videoId = cleanMediaId,
                title = title.ifBlank { mediaItem.metadata.title ?: "" },
                artist = artist ?: mediaItem.metadata.artist,
            )
            if (_nowPlayingState.value?.mediaItem?.mediaId == mediaItem.mediaId) {
                if (resolvedArt != null) {
                    mediaPlayerHandler.updateArtworkUri(resolvedArt)
                    mediaPlayerHandler.updateQueueTrackArtwork(cleanMediaId, resolvedArt)
                    preloadImage(resolvedArt)
                    _nowPlayingScreenData.update { current ->
                        current.copy(
                            thumbnailURL = resolvedArt,
                            isArtworkLoading = false,
                        )
                    }
                } else {
                    val fallback = fallbackThumbnail?.toHighResThumbnailUrl()
                        ?: mediaItem.metadata.artworkUri?.toHighResThumbnailUrl()
                    _nowPlayingScreenData.update { current ->
                        current.copy(
                            thumbnailURL = fallback,
                            isArtworkLoading = false,
                        )
                    }
                }
            }
        }
    }

    private var queueArtworkPreloadJob: Job? = null

    private fun prefetchQueueArtwork(tracks: List<Track>, currentMediaId: String?) {
        queueArtworkPreloadJob?.cancel()
        queueArtworkPreloadJob = viewModelScope.launch(Dispatchers.IO) {
            if (tracks.isEmpty()) return@launch

            val elapsed = viewModelInitTimestamp.elapsedNow()
            if (elapsed < 3500.milliseconds) {
                delay(3500.milliseconds - elapsed)
            }

            val cleanCurrentId = currentMediaId?.removePrefix("Video")
            val currentIndex = if (cleanCurrentId != null) {
                tracks.indexOfFirst { it.videoId == cleanCurrentId }.takeIf { it >= 0 } ?: 0
            } else {
                0
            }

            val upcomingTracks = tracks.drop(currentIndex + 1).take(5)

            for (track in upcomingTracks) {
                val thumbUrl = track.thumbnails?.lastOrNull()?.url
                val isVideo = isVideoThumbnailUrl(thumbUrl) || track.videoType != null || track.thumbnails.isNullOrEmpty()

                if (isVideo) {
                    val existingSong = songRepository.getSongById(track.videoId).firstOrNull()
                    val existingThumb = existingSong?.thumbnails
                    if (!existingThumb.isNullOrBlank() && !isVideoThumbnailUrl(existingThumb)) {
                        val highRes = existingThumb.toHighResThumbnailUrl()
                        mediaPlayerHandler.updateQueueTrackArtwork(track.videoId, highRes)
                        preloadImage(highRes)
                    } else {
                        val resolvedArt = songRepository.resolveAudioTrackArtwork(
                            videoId = track.videoId,
                            title = track.title,
                            artist = track.artists?.firstOrNull()?.name,
                        )
                        if (resolvedArt != null) {
                            mediaPlayerHandler.updateQueueTrackArtwork(track.videoId, resolvedArt)
                            preloadImage(resolvedArt)
                        }
                    }
                } else if (!thumbUrl.isNullOrBlank()) {
                    val highRes = thumbUrl.toHighResThumbnailUrl()
                    preloadImage(highRes)
                }
            }
        }
    }

    fun getSongInfo(mediaId: String?) {
        songInfoJob?.cancel()
        songInfoJob =
            viewModelScope.launch {
                if (mediaId != null) {
                    songRepository.getSongInfo(mediaId).collect { song ->
                        _nowPlayingScreenData.update {
                            it.copy(
                                songInfoData = song,
                            )
                        }
                    }
                }
            }
    }

    fun stopPlayer() {
        artworkResolutionJob?.cancel()
        _nowPlayingScreenData.value = NowPlayingScreenData.initial()
        _nowPlayingState.value = null
        mediaPlayerHandler.resetSongAndQueue()
        onUIEvent(UIEvent.Stop)
    }

    private fun loadPlaylistOrAlbum(index: Int? = null) {
        mediaPlayerHandler.loadPlaylistOrAlbum(index)
    }

    private fun updateLyrics(
        videoId: String,
        duration: Int,  
        lyrics: Lyrics?,
        isTranslatedLyrics: Boolean,
        lyricsProvider: LyricsProvider = LyricsProvider.LRCLIB,
    ) {
        if (lyrics == null) {
            _nowPlayingScreenData.update {
                it.copy(
                    lyricsData = null,
                )
            }
            return
        }

        if (isTranslatedLyrics) {
            val originalLyrics = _nowPlayingScreenData.value.lyricsData?.lyrics
            val originalLines = originalLyrics?.lines
            val lyricsLines = lyrics.lines
            if (originalLyrics != null && originalLines != null && lyricsLines != null) {
                var outOfSyncCount = 0

                originalLines.forEach { originalLine ->
                    val originalTime = originalLine.startTimeMs.toLongOrNull() ?: 0L
                    val closestTranslatedLine =
                        lyricsLines.minByOrNull {
                            abs((it.startTimeMs.toLongOrNull() ?: 0L) - originalTime)
                        }

                    if (closestTranslatedLine != null) {
                        val translatedTime = closestTranslatedLine.startTimeMs.toLongOrNull() ?: 0L
                        val timeDiff = abs(originalTime - translatedTime)

                        if (timeDiff > 1000L) {  
                            outOfSyncCount++
                        }
                        if (closestTranslatedLine.words == originalLine.words) {
                            outOfSyncCount++
                        }
                    }
                }

                if (outOfSyncCount > 5) {
                    Logger.w(tag, "Translated lyrics out of sync: $outOfSyncCount lines with time diff > 1s")

                    _nowPlayingScreenData.update {
                        it.copy(
                            lyricsData =
                                it.lyricsData?.copy(
                                    translatedLyrics = null,
                                ),
                        )
                    }

                    viewModelScope.launch {
                        lyricsCanvasRepository.removeTranslatedLyrics(
                            videoId,
                            dataStoreManager.translationLanguage.first(),
                        )
                        log("Removed out-of-sync translated lyrics for $videoId")
                    }

                    return
                }
            }
        }

        val activeVideoId = _nowPlayingState.value?.songEntity?.videoId
            ?: _nowPlayingState.value?.track?.videoId
            ?: _nowPlayingState.value?.mediaItem?.mediaId?.removePrefix("Video")

        if (activeVideoId == videoId || activeVideoId.isNullOrEmpty()) {
            val track = _nowPlayingState.value?.track
            when (isTranslatedLyrics) {
                true -> {
                    _nowPlayingScreenData.update {
                        it.copy(
                            lyricsData =
                                it.lyricsData?.copy(
                                    translatedLyrics = lyrics to lyricsProvider,
                                ),
                        )
                    }

                }

                false -> {
                    _nowPlayingScreenData.update {
                        it.copy(
                            lyricsData =
                                NowPlayingScreenData.LyricsData(
                                    lyrics = lyrics,
                                    lyricsProvider = lyricsProvider,
                                ),
                        )
                    }
                     
                    viewModelScope.launch {
                        lyricsCanvasRepository.insertLyrics(
                            LyricsEntity(
                                videoId = videoId,
                                error = false,
                                lines = lyrics.lines,
                                syncType = lyrics.syncType,
                            ),
                        )
                    }

                }
            }
        }
    }

    private var lyricsFetchJob: Job? = null

    fun setLyricsProvider(overrideProvider: String? = null) {
        lyricsFetchJob?.cancel()
        lyricsFetchJob = viewModelScope.launch {
            val state = nowPlayingState.value
            val screenData = nowPlayingScreenData.value
            val videoId = state?.songEntity?.videoId
                ?: state?.track?.videoId
                ?: state?.mediaItem?.mediaId?.removePrefix("Video")
                ?: return@launch
            if (videoId.isBlank()) return@launch

            val isVideo = state?.mediaItem?.isVideo() ?: false
            val title = state?.songEntity?.title
                ?: state?.track?.title
                ?: screenData.nowPlayingTitle
            val artist = state?.songEntity?.artistName?.joinToString(", ")
                ?: state?.track?.artists?.toListName()?.joinToString(", ")
                ?: screenData.artistName
            val duration: Int = (timeline.value.total.toInt() / 1000).takeIf { it > 0 }
                ?: (state?.track?.durationSeconds ?: state?.songEntity?.durationSeconds ?: 0)

            fetchLyricsWithFallback(videoId, title, artist, isVideo, duration, overrideProvider)
        }
    }

    private fun getLyricsFromFormat(
        isVideo: Boolean,
        song: SongEntity,
        duration: Int,
    ) {
        val artist = song.artistName?.joinToString(", ") ?: ""
        lyricsFetchJob?.cancel()
        lyricsFetchJob = viewModelScope.launch {
            fetchLyricsWithFallback(song.videoId, song.title, artist, isVideo, duration)
        }
    }

    private suspend fun fetchLyricsWithFallback(
        videoId: String,
        title: String,
        artist: String,
        isVideo: Boolean,
        duration: Int,
        overrideProvider: String? = null,
    ) {
        log("Get Lyrics With Fallback for $videoId, title='$title', artist='$artist'", LogLevel.WARN)
        val cleanArtist = artist.ifBlank {
            mediaPlayerHandler.nowPlaying.first()?.metadata?.artist ?: ""
        }.toString()
        val cleanTitle = title.ifBlank {
            mediaPlayerHandler.nowPlaying.first()?.metadata?.title ?: ""
        }.toString()

        val prefProvider = overrideProvider ?: dataStoreManager.lyricsProvider.first()
        val autoFallback = dataStoreManager.lyricsAutoFallback.first()

        val baseSequence = if (isVideo) {
            listOf(
                DataStoreManager.YOUTUBE,
                DataStoreManager.BETTER_LYRICS,
                DataStoreManager.LRCLIB,
                DataStoreManager.SPOTIFY,
            )
        } else {
            listOf(
                DataStoreManager.BETTER_LYRICS,
                DataStoreManager.LRCLIB,
                DataStoreManager.YOUTUBE,
                DataStoreManager.SPOTIFY,
            )
        }

        val providersToTry = if (!autoFallback) {
            listOf(prefProvider)
        } else {
            listOf(prefProvider) + baseSequence.filter { it != prefProvider }
        }

        Logger.d(tag, "Attempting lyrics for $videoId. Order: $providersToTry (autoFallback=$autoFallback)")

        var foundLyrics: Lyrics? = null
        var foundTranslated: Lyrics? = null
        var successfulProvider: LyricsProvider = LyricsProvider.LRCLIB

        for (providerKey in providersToTry) {
            try {
                when (providerKey) {
                    DataStoreManager.BETTER_LYRICS -> {
                        val res = lyricsCanvasRepository.getBetterLyrics(cleanArtist, cleanTitle, duration).firstOrNull()
                        val data = res?.data
                        if (res is Resource.Success && data != null && !data.lines.isNullOrEmpty()) {
                            foundLyrics = data
                            successfulProvider = LyricsProvider.BETTER_LYRICS
                        }
                    }
                    DataStoreManager.LRCLIB -> {
                        val res = lyricsCanvasRepository.getLrclibLyricsData(cleanArtist, cleanTitle, duration).firstOrNull()
                        val data = res?.data
                        if (res is Resource.Success && data != null && !data.lines.isNullOrEmpty()) {
                            foundLyrics = data
                            successfulProvider = LyricsProvider.LRCLIB
                        }
                    }
                    DataStoreManager.YOUTUBE -> {
                        val lang = dataStoreManager.youtubeSubtitleLanguage.first()
                        val res = lyricsCanvasRepository.getYouTubeCaption(lang, videoId).firstOrNull()
                        val data = res?.data
                        if (res is Resource.Success && data != null && !data.first.lines.isNullOrEmpty()) {
                            foundLyrics = data.first
                            foundTranslated = data.second
                            successfulProvider = LyricsProvider.YOUTUBE
                        }
                    }
                    DataStoreManager.SPOTIFY -> {
                        val query = "$cleanTitle $cleanArtist"
                        val res = lyricsCanvasRepository.getSpotifyLyrics(dataStoreManager, query, duration).firstOrNull()
                        val data = res?.data
                        if (res is Resource.Success && data != null && !data.lines.isNullOrEmpty()) {
                            foundLyrics = data
                            successfulProvider = LyricsProvider.SPOTIFY
                        }
                    }
                }

                if (foundLyrics != null) {
                    Logger.d(tag, "Successfully resolved lyrics for $videoId via $successfulProvider")
                    break
                }
            } catch (e: Exception) {
                Logger.w(tag, "Provider $providerKey failed for $videoId: ${e.message}")
            }
        }

        if (foundLyrics != null) {
            updateLyrics(videoId, duration, foundLyrics, false, successfulProvider)
            insertLyrics(foundLyrics.toLyricsEntity(videoId))
            if (foundTranslated != null) {
                updateLyrics(videoId, duration, foundTranslated, true, successfulProvider)
            } else {
                getAITranslationLyrics(videoId, foundLyrics)
            }
        } else {
            // Check offline cache as final fallback
            val saved = lyricsCanvasRepository.getSavedLyrics(videoId).firstOrNull()
            if (saved != null && !saved.lines.isNullOrEmpty()) {
                val mapped = saved.toLyrics()
                updateLyrics(videoId, duration, mapped, false, LyricsProvider.OFFLINE)
                getAITranslationLyrics(videoId, mapped)
            }
        }
    }

    private var _recreateActivity: MutableStateFlow<Boolean> = MutableStateFlow(false)
    val recreateActivity: StateFlow<Boolean> = _recreateActivity

    fun activityRecreate() {
        _recreateActivity.value = true
    }

    fun activityRecreateDone() {
        _recreateActivity.value = false
    }

    fun addListToQueue(listTrack: ArrayList<Track>) {
        viewModelScope.launch {
            if (listTrack.size == 1 && dataStoreManager.endlessQueue.first() == TRUE) {
                mediaPlayerHandler.playNext(listTrack.first())
                makeToast(getString(Res.string.play_next))
            } else {
                mediaPlayerHandler.loadMoreCatalog(listTrack)
                makeToast(getString(Res.string.added_to_queue))
            }
        }
    }

    fun playNext(track: Track) {
        viewModelScope.launch {
            mediaPlayerHandler.playNext(track)
            makeToast(getString(Res.string.play_next))
        }
    }

    fun addToYouTubeLiked() {
        viewModelScope.launch {
            val rawId = mediaPlayerHandler.nowPlaying.first()?.mediaId
                ?: nowPlayingState.value?.songEntity?.videoId
                ?: return@launch
            val videoId = rawId.removePrefix("Video")
            if (videoId.isBlank()) return@launch

            val cookie = dataStoreManager.cookie.first()
            val hasCookie = cookie.isNotBlank()

            val wasLiked = controllerState.value.isLiked || likeStatus.value
            val targetLiked = !wasLiked

            _likeStatus.value = targetLiked
            _controllerState.update { it.copy(isLiked = targetLiked) }
            mediaPlayerHandler.like(targetLiked)

            val currentSong = nowPlayingState.value?.songEntity
            if (currentSong != null) {
                val existing = songRepository.getSongById(videoId).firstOrNull()
                if (existing == null) {
                    songRepository.insertSong(currentSong.copy(liked = targetLiked)).firstOrNull()
                } else {
                    songRepository.updateLikeStatus(videoId, if (targetLiked) 1 else 0)
                }
            } else {
                songRepository.updateLikeStatus(videoId, if (targetLiked) 1 else 0)
            }

            if (!hasCookie) {
                if (targetLiked) {
                    makeToast("Added to Liked songs (Sign in to sync with YouTube)")
                } else {
                    makeToast("Removed from Liked songs")
                }
                return@launch
            }

            if (targetLiked) {
                songRepository
                    .addToYouTubeLiked(
                        videoId,
                    ).collect { response ->
                        if (response in 200..299) {
                            makeToast(getString(Res.string.added_to_youtube_liked))
                            getLikeStatus(videoId)
                        } else {
                            _likeStatus.value = wasLiked
                            _controllerState.update { it.copy(isLiked = wasLiked) }
                            mediaPlayerHandler.like(wasLiked)
                            songRepository.updateLikeStatus(videoId, if (wasLiked) 1 else 0)
                            makeToast(getString(Res.string.error))
                        }
                    }
            } else {
                songRepository
                    .removeFromYouTubeLiked(
                        videoId,
                    ).collect { response ->
                        if (response in 200..299) {
                            makeToast(getString(Res.string.removed_from_youtube_liked))
                            getLikeStatus(videoId)
                        } else {
                            _likeStatus.value = wasLiked
                            _controllerState.update { it.copy(isLiked = wasLiked) }
                            mediaPlayerHandler.like(wasLiked)
                            songRepository.updateLikeStatus(videoId, if (wasLiked) 1 else 0)
                            makeToast(getString(Res.string.error))
                        }
                    }
            }
        }
    }

    fun getTranslucentBottomBar() = dataStoreManager.translucentBottomBar

    fun getEnableLiquidGlass() = dataStoreManager.enableLiquidGlass

    private val _reloadDestination: MutableStateFlow<KClass<*>?> = MutableStateFlow(null)
    val reloadDestination: StateFlow<KClass<*>?> = _reloadDestination.asStateFlow()

    fun reloadDestination(destination: KClass<*>) {
        _reloadDestination.value = destination
    }

    fun reloadDestinationDone() {
        _reloadDestination.value = null
    }

    fun shouldCheckForUpdate(): Boolean = getKoin().get<com.sonique.domain.manager.PlaybackSettingsStore>().current?.autoCheckForUpdates == true

    fun runWorker() {
        Logger.w("Check Worker", "Worker")
        startWorker()
    }

    fun downloadAppUpdate(url: String, title: String) {
        viewModelScope.launch {
            _shareSavedLyrics.emit(false)
            onUIEvent(UIEvent.DownloadUpdate(url, title))
        }
    }
    
    fun insertNotification(title: String, message: String, type: String = "SYSTEM_UPDATE") {
        viewModelScope.launch {
            commonRepository.insertNotification(
                NotificationEntity(
                    channelId = type,
                    name = title,
                    thumbnail = null,
                    single = listOf(
                        mapOf(
                            "browseId" to "",
                            "title" to message,
                            "thumbnails" to ""
                        )
                    )
                )
            )
        }
    }

    private var _downloadFileProgress = MutableStateFlow<DownloadProgress>(DownloadProgress.INIT)
    val downloadFileProgress: StateFlow<DownloadProgress> get() = _downloadFileProgress

    fun downloadFile(bitmap: ImageBitmap) {
        val fileName =
            "${nowPlayingScreenData.value.nowPlayingTitle} - ${nowPlayingScreenData.value.artistName}"
                .replace(Regex("""[|\\?*<":>]"""), "")
                .replace(" ", "_")
        val path =
            "${getDownloadFolderPath()}/$fileName"
        viewModelScope.launch {
            nowPlayingState.value?.track?.let { track ->
                val bytesArray = bitmap.toByteArray()
                try {
                    val fileOutputStream = FileOutputStream("$path.jpg")
                    fileOutputStream.write(bytesArray)
                    fileOutputStream.close()
                    Logger.d(tag, "Thumbnail saved to $path.jpg")
                } catch (e: java.lang.Exception) {
                    throw RuntimeException(e)
                }
                songRepository
                    .downloadToFile(
                        track = track,
                        videoId = track.videoId,
                        path = path,
                        isVideo = false,
                    ).collectLatest {
                        _downloadFileProgress.value = it
                    }
            }
        }
    }

    fun downloadFileDone() {
        _downloadFileProgress.value = DownloadProgress.INIT
    }

    fun setBitmap(bitmap: ImageBitmap?) {
        _nowPlayingScreenData.update {
            it.copy(bitmap = bitmap)
        }
    }

    fun shouldStopMusicService(): Boolean = getKoin().get<com.sonique.domain.manager.PlaybackSettingsStore>().current?.killServiceOnExit == true

    val isLoggedIn: StateFlow<Boolean> = dataStoreManager.cookie
        .map { it.isNotBlank() }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = false
        )

    fun isCombineFavoriteAndYTLiked(): Boolean = getKoin().get<com.sonique.domain.manager.PlaybackSettingsStore>().current?.combineLiked == true

    fun getLyricsOffsetMs(): Flow<Int> = dataStoreManager.lyricsOffsetMs

    fun setLyricsOffsetMs(offsetMs: Int) {
        viewModelScope.launch {
            dataStoreManager.setLyricsOffsetMs(offsetMs)
        }
    }

    fun getRomanizationLanguages() = dataStoreManager.romanizationLanguages

    fun setRomanizationLanguages(languages: Set<com.sonique.domain.data.model.lyrics.RomanizationLanguage>) {
        viewModelScope.launch {
            dataStoreManager.setRomanizationLanguages(languages.map { it.name }.sorted().joinToString(","))
        }
    }

    private fun getAITranslationLyrics(
        videoId: String,
        lyrics: Lyrics,
    ) {
        viewModelScope.launch {
            if (dataStoreManager.useAITranslation.first() == TRUE &&
                dataStoreManager.aiApiKey.first().isNotBlank()
            ) {
                val targetLang = dataStoreManager.translationLanguage.first()
                val savedTranslated =
                    lyricsCanvasRepository
                        .getSavedTranslatedLyrics(videoId, targetLang)
                        .firstOrNull()

                if (savedTranslated != null) {
                    updateLyrics(
                        videoId,
                        0,
                        savedTranslated.toLyrics(),
                        true,
                        LyricsProvider.AI,
                    )
                } else {
                    val lyricsForAi =
                        if (lyrics.syncType == "RICH_SYNCED") {
                            lyrics.toSyncedLyrics()
                        } else {
                            lyrics
                        }

                    lyricsCanvasRepository
                        .getAITranslationLyrics(lyricsForAi, targetLang)
                        .cancellable()
                        .collectLatest { res ->
                            val data = res.data
                            if (res is Resource.Success && data != null) {
                                lyricsCanvasRepository.insertTranslatedLyrics(
                                    TranslatedLyricsEntity(
                                        videoId = videoId,
                                        language = targetLang,
                                        error = false,
                                        lines = data.lines,
                                        syncType = data.syncType,
                                    ),
                                )
                                updateLyrics(
                                    videoId,
                                    0,
                                    data,
                                    true,
                                    LyricsProvider.AI,
                                )
                            }
                        }
                }
            }
        }
    }

    val useAITranslation: Flow<Boolean> =
        dataStoreManager.useAITranslation.map { it == TRUE }

    fun setUseAITranslation(use: Boolean) {
        viewModelScope.launch {
            dataStoreManager.setUseAITranslation(use)
        }
    }

    suspend fun testAIConnection(): Result<String> {
        return lyricsCanvasRepository.testAIConnection()
    }

    fun setAIProvider(provider: String) {
        viewModelScope.launch {
            dataStoreManager.setAIProvider(provider)
        }
    }

    fun setAIApiKey(apiKey: String) {
        viewModelScope.launch {
            dataStoreManager.setAIApiKey(apiKey)
        }
    }

    fun setCustomModelId(modelId: String) {
        viewModelScope.launch {
            dataStoreManager.setCustomModelId(modelId)
        }
    }

    fun setCustomOpenAIBaseUrl(baseUrl: String) {
        viewModelScope.launch {
            dataStoreManager.setCustomOpenAIBaseUrl(baseUrl)
        }
    }

    fun setCustomOpenAIHeaders(headers: String) {
        viewModelScope.launch {
            dataStoreManager.setCustomOpenAIHeaders(headers)
        }
    }
}

sealed class UIEvent {
    data object PlayPause : UIEvent()

    data object Backward : UIEvent()

    data object Forward : UIEvent()

    data object Next : UIEvent()

    data object Previous : UIEvent()

    data object Stop : UIEvent()

    data object Shuffle : UIEvent()

    data object Repeat : UIEvent()

    data class UpdateProgress(
        val newProgress: Float,
    ) : UIEvent()

    data class UpdateVolume(
        val newVolume: Float,
    ) : UIEvent()

    data class DownloadUpdate(
        val url: String,
        val title: String,
    ) : UIEvent()
    data object CancelDownload : UIEvent()
    data class InstallUpdate(val path: String) : UIEvent()

    data object ToggleLike : UIEvent()
}

enum class LyricsProvider {
    YOUTUBE,
    SPOTIFY,
    LRCLIB,
    BETTER_LYRICS,
    AI,
    OFFLINE,
}

data class NowPlayingScreenData(
    val playlistName: String,
    val nowPlayingTitle: String,
    val artistName: String,
    val isVideo: Boolean,
    val isExplicit: Boolean = false,
    val thumbnailURL: String?,
    val isArtworkLoading: Boolean = false,
    val canvasData: CanvasData? = null,
    val lyricsData: LyricsData? = null,
    val songInfoData: SongInfoEntity? = null,
    val bitmap: ImageBitmap? = null,
) {
    data class CanvasData(
        val isVideo: Boolean,
        val url: String,
    )

    data class LyricsData(
        val lyrics: Lyrics,
        val translatedLyrics: Pair<Lyrics, LyricsProvider>? = null,
        val lyricsProvider: LyricsProvider,
    )

    companion object {
        fun initial(): NowPlayingScreenData =
            NowPlayingScreenData(
                nowPlayingTitle = "",
                artistName = "",
                isVideo = false,
                thumbnailURL = null,
                isArtworkLoading = false,
                canvasData = null,
                lyricsData = null,
                songInfoData = null,
                playlistName = "",
            )
    }
}
