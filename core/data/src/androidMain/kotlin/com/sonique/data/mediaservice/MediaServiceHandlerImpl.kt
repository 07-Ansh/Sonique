package com.sonique.data.mediaservice

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.ActivityManager.RunningAppProcessInfo
import android.content.Context
import android.content.Intent
import android.media.audiofx.AudioEffect
import android.media.audiofx.LoudnessEnhancer
import kotlin.math.pow
import com.sonique.common.ASC
import com.sonique.common.CUSTOM_ORDER
import com.sonique.common.Config.ALBUM_CLICK
import com.sonique.common.Config.PLAYLIST_CLICK
import com.sonique.common.Config.RADIO_CLICK
import com.sonique.common.Config.RECOVER_TRACK_QUEUE
import com.sonique.common.Config.SHARE
import com.sonique.common.Config.SONG_CLICK
import com.sonique.common.Config.VIDEO_CLICK
import com.sonique.common.DESC
import com.sonique.common.LOCAL_PLAYLIST_ID
import com.sonique.common.LOCAL_PLAYLIST_ID_SAVED_QUEUE
import com.sonique.common.MERGING_DATA_TYPE
import com.sonique.common.SPONSOR_BLOCK_MIN_SEGMENT_SECONDS
import com.sonique.common.SPONSOR_BLOCK_SKIP_MARGIN_MS
import com.sonique.common.TITLE
import com.sonique.data.db.Converters
import com.sonique.domain.data.entities.NewFormatEntity
import com.sonique.domain.data.entities.SongEntity
import com.sonique.domain.data.model.browse.album.Track
import com.sonique.domain.data.model.mediaService.SponsorSkipSegments
import com.sonique.domain.data.model.searchResult.songs.Artist
import com.sonique.domain.data.model.searchResult.songs.Thumbnail
import com.sonique.domain.data.model.streams.YouTubeWatchEndpoint
import com.sonique.domain.data.player.AudioEffects
import com.sonique.domain.data.player.DelayEffect
import com.sonique.domain.data.player.EightDDirection
import com.sonique.domain.data.player.EightDEffect
import com.sonique.domain.data.player.GenericCommandButton
import com.sonique.domain.data.player.GenericMediaItem
import com.sonique.domain.data.player.GenericMediaMetadata
import com.sonique.domain.data.player.GenericPlaybackParameters
import com.sonique.domain.data.player.GenericTracks
import com.sonique.domain.data.player.PlayerConstants
import com.sonique.domain.data.player.PlayerError
import com.sonique.domain.data.player.ReverbEffect
import com.sonique.domain.data.player.ReverbPreset
import com.sonique.domain.extension.isVideo
import com.sonique.domain.extension.now
import com.sonique.domain.extension.toGenericMediaItem
import com.sonique.domain.extension.toSongEntity
import com.sonique.domain.manager.PlaybackSettingsStore
import kotlinx.coroutines.SupervisorJob
import com.sonique.domain.manager.DataStoreManager
import com.sonique.domain.manager.DataStoreManager.Values.FALSE
import com.sonique.domain.manager.DataStoreManager.Values.TRUE
import com.sonique.domain.mediaservice.handler.ControlState
import com.sonique.domain.mediaservice.handler.MediaPlayerHandler
import com.sonique.domain.mediaservice.handler.NowPlayingTrackState
import com.sonique.domain.mediaservice.handler.PlayerEvent
import com.sonique.domain.mediaservice.handler.PlaylistType
import com.sonique.domain.mediaservice.handler.QueueData
import com.sonique.domain.mediaservice.handler.RadioQueueTrim
import com.sonique.domain.mediaservice.handler.RepeatState
import com.sonique.domain.mediaservice.handler.SimpleMediaState
import com.sonique.domain.mediaservice.handler.SleepTimerState
import com.sonique.domain.utils.isEndlessQueueId
import com.sonique.domain.utils.isVideoThumbnailUrl
import com.sonique.domain.utils.toHighResThumbnailUrl
import com.sonique.domain.mediaservice.handler.ToastType
import com.sonique.domain.mediaservice.player.MediaPlayerInterface
import com.sonique.domain.mediaservice.player.MediaPlayerListener
import com.sonique.domain.repository.LocalPlaylistRepository
import com.sonique.domain.repository.SongRepository
import com.sonique.domain.repository.StreamRepository
import com.sonique.domain.utils.FilterState
import com.sonique.domain.utils.Resource
import com.sonique.domain.utils.connectArtists
import com.sonique.domain.utils.toArrayListTrack
import com.sonique.domain.utils.toListName
import com.sonique.domain.utils.toSongEntity
import com.sonique.domain.utils.toTrack
import com.sonique.logger.Logger

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.cancellable
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.lastOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.flow.singleOrNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.koin.mp.KoinPlatform.getKoin
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.pow

private val TAG = "Media3ServiceHandlerImpl"
private const val MAX_NETWORK_RETRIES = 3

internal class MediaServiceHandlerImpl(
    private val dataStoreManager: DataStoreManager,
    private val songRepository: SongRepository,
    private val streamRepository: StreamRepository,
    private val localPlaylistRepository: LocalPlaylistRepository,
    private val coroutineScope: CoroutineScope,
) : MediaPlayerHandler,
    MediaPlayerListener {
    private val context: Context = getKoin().get()
    override val player: MediaPlayerInterface = getKoin().get()
    private val settings: PlaybackSettingsStore = getKoin().get()
    private var settingsApplied = false
    private val persistence = PlaybackPersistenceCoordinator(
        playerScope = coroutineScope,
        writerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        read = {
            applyInitialSettings()
            val snapshot = settings.awaitLoaded()
            if (!snapshot.saveRecentSong || snapshot.recentMediaId.isEmpty()) null
            else {
                val track = songRepository.getSongById(snapshot.recentMediaId).firstOrNull()?.toTrack()
                if (track == null) null else RestoredPlayback(snapshot, track,
                    songRepository.getSavedQueue().firstOrNull()?.firstOrNull()?.listTrack?.toList()
                        ?.takeIf { tracks -> tracks.any { it.videoId == track.videoId } } ?: listOf(track))
            }
        },
        write = { snapshot ->
            if (snapshot.saveQueue) {
                songRepository.recoverQueue(ArrayList(snapshot.tracks))
                dataStoreManager.saveRecentSong(snapshot.mediaId, snapshot.position)
                dataStoreManager.setPlaylistFromSaved(snapshot.playlistName)
            }
            if (snapshot.saveModes) dataStoreManager.recoverShuffleAndRepeatKey(snapshot.shuffle, snapshot.repeat)
        },
        onError = { event, error ->
            Logger.e(TAG, event, error)
            coroutineScope.launch {
                pushPlayerError(PlayerError(2000, "PLAYBACK_PERSISTENCE_FAILED", "Playback state could not be saved or restored. Please retry."))
            }
        },
    )

    private suspend fun applyInitialSettings() = applyInitialSettings(settings.awaitLoaded())

    private fun applyInitialSettings(snapshot: com.sonique.domain.manager.PlaybackSettings) {
        if (settingsApplied) return
        skipSilent = snapshot.skipSilence
        normalizeVolume = snapshot.normalizeVolume
        player.skipSilenceEnabled = snapshot.skipSilence
        player.setAudioEffects(snapshot.audioEffects)
        player.playbackParameters = GenericPlaybackParameters(snapshot.speed, 2f.pow(snapshot.pitch / 12f))
        if (snapshot.savePlaybackState) {
            player.shuffleModeEnabled = snapshot.shuffle
            player.repeatMode = snapshot.repeatMode
        }
        settingsApplied = true
    }

    private fun supersedeRestoration() = persistence.supersedeRestoration()



    override var onUpdateNotification: (List<GenericCommandButton>) -> Unit = {}
    override var showToast: (ToastType) -> Unit = {}
    override var pushPlayerError: (PlayerError) -> Unit = {}
    private val _simpleMediaState = MutableStateFlow<SimpleMediaState>(SimpleMediaState.Initial)
    override val simpleMediaState: StateFlow<SimpleMediaState> = _simpleMediaState.asStateFlow()

    private val _nowPlaying = MutableStateFlow<GenericMediaItem?>(player.currentMediaItem)
    override val nowPlaying: StateFlow<GenericMediaItem?> = _nowPlaying.asStateFlow()

    private val _queueData =
        MutableStateFlow<QueueData>(
            QueueData(
                queueState = QueueData.StateSource.STATE_CREATED,
                data = QueueData.Data(),
            ),
        )
    override val queueData = _queueData.asStateFlow()

    private val _controlState =
        MutableStateFlow<ControlState>(
            ControlState(
                isPlaying = player.isPlaying,
                isShuffle = player.shuffleModeEnabled,
                repeatState =
                    when (player.repeatMode) {
                        PlayerConstants.REPEAT_MODE_ONE -> RepeatState.One
                        PlayerConstants.REPEAT_MODE_ALL -> RepeatState.All
                        PlayerConstants.REPEAT_MODE_OFF -> RepeatState.None
                        else -> {
                            RepeatState.None
                        }
                    },
                isLiked = false,
                isNextAvailable = player.hasNextMediaItem(),
                isPreviousAvailable = player.hasPreviousMediaItem(),
                isCrossfading = false,
                volume = 1f,
            ),
        )

    override val controlState: StateFlow<ControlState> = _controlState.asStateFlow()

    private val _nowPlayingState = MutableStateFlow<NowPlayingTrackState>(NowPlayingTrackState.initial())
    override val nowPlayingState: StateFlow<NowPlayingTrackState> = _nowPlayingState.asStateFlow()

    private val _sleepTimerState = MutableStateFlow<SleepTimerState>(SleepTimerState(false, 0))
    override val sleepTimerState: StateFlow<SleepTimerState> = _sleepTimerState.asStateFlow()

     
    private val _skipSegments: MutableStateFlow<List<SponsorSkipSegments>?> = MutableStateFlow<List<SponsorSkipSegments>?>(null)
    override val skipSegments: StateFlow<List<SponsorSkipSegments>?> = _skipSegments.asStateFlow()

    private val _format: MutableStateFlow<NewFormatEntity?> = MutableStateFlow<NewFormatEntity?>(null)
    override val format: StateFlow<NewFormatEntity?> = _format.asStateFlow()

    private val _currentSongIndex: MutableStateFlow<Int> = MutableStateFlow(player.currentMediaItemIndex)
    override val currentSongIndex: StateFlow<Int> = _currentSongIndex.asStateFlow()

     

    private var loudnessEnhancer: LoudnessEnhancer? = null

    private var skipSilent = false

    private var normalizeVolume = false

    private var isEndlessQueueEnabled = false

    private var watchTimeList: ArrayList<Float> = arrayListOf()

    private var volumeNormalizationJob: Job? = null

    private var sleepTimerJob: Job? = null

    private var getSkipSegmentsJob: Job? = null

    private var getFormatJob: Job? = null

    private var progressJob: Job? = null

    private var bufferedJob: Job? = null

    private var updateNotificationJob: Job? = null

    private var toggleLikeJob: Job? = null

    private var loadJob: Job? = null

    private var networkRetryJob: Job? = null
    private var networkRetryCount: Int = 0
    private var networkRetryMediaId: String? = null

    private var songEntityJob: Job? = null

    private var jobWatchtime: Job? = null

    private var getDataOfNowPlayingTrackStateJob: Job? = null

    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
        }

    private fun fromListIntToString(list: List<Int>?): String? = list?.let { json.encodeToString(list) }

    private fun fromStringToListInt(value: String?): List<Int>? =
        try {
            value?.let { json.decodeFromString<List<Int>>(it) }
        } catch (e: Exception) {
            com.sonique.logger.Logger.e("MediaServiceHandlerImpl", "Operation failed", e)
            null
        }

     
    init {
        attach()
        progressJob = Job()
        bufferedJob = Job()
        sleepTimerJob = Job()
        volumeNormalizationJob = Job()
        updateNotificationJob = Job()
        toggleLikeJob = Job()
        loadJob = Job()
        songEntityJob = Job()
        getSkipSegmentsJob = Job()
        getFormatJob = Job()
        jobWatchtime = Job()
        _nowPlaying.value = player.currentMediaItem
        mayBeRestoreQueue()
        coroutineScope.launch {
            val controlStateJob =
                launch {
                    controlState.collectLatest {
                        updateNotification()
                    }
                }
            val skipSegmentsJob =
                launch {
                    simpleMediaState
                        .filter { it is SimpleMediaState.Progress }
                        .map {
                            val current = (it as SimpleMediaState.Progress).progress
                            val duration = player.duration
                            if (duration > 0L) {
                                (current.toFloat() / player.duration) * 100
                            } else {
                                -1f
                            }
                        }.filter { it >= 0f }
                        .distinctUntilChanged()
                        .collect { current ->
                            if (dataStoreManager.sponsorBlockEnabled.first() == TRUE) {
                                if (player.duration > 0L) {
                                    val skipSegments = skipSegments.value
                                    val listCategory = dataStoreManager.getSponsorBlockCategories()
                                    if (skipSegments != null) {
                                        for (skip in skipSegments) {
                                            if (listCategory.contains(skip.category)) {
                                                if (skip.segment[1] - skip.segment[0] < SPONSOR_BLOCK_MIN_SEGMENT_SECONDS) {
                                                    continue
                                                }
                                                val firstPart = ((skip.segment[0] / skip.videoDuration) * 100).toFloat()
                                                val secondPart =
                                                    ((skip.segment[1] / skip.videoDuration) * 100).toFloat()
                                                if (current in firstPart..secondPart) {
                                                    Logger.w(TAG, "Seek to $secondPart")
                                                    Logger.d(TAG, "Seek to Cr: $current, First: $firstPart, Second: $secondPart")
                                                    skipSegment(
                                                        (secondPart * player.duration).toLong() / 100 + SPONSOR_BLOCK_SKIP_MARGIN_MS,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                }
            val playbackJob =
                launch {
                    format.collectLatest { formatTemp ->
                        if (dataStoreManager.sendBackToGoogle.first() == TRUE) {
                            if (formatTemp != null) {

                                Logger.d(TAG, "Collect format ${formatTemp.videoId}")
                                Logger.w(TAG, "Format expire at ${formatTemp.expiredTime}")
                                Logger.i(TAG, "AtrUrl ${formatTemp.playbackTrackingAtrUrl}")
                                initPlayback(
                                    formatTemp.playbackTrackingVideostatsPlaybackUrl,
                                    formatTemp.playbackTrackingAtrUrl,
                                    formatTemp.playbackTrackingVideostatsWatchtimeUrl,
                                    formatTemp.cpn,
                                )
                            }
                        }
                    }
                }
            controlStateJob.join()
            skipSegmentsJob.join()
            playbackJob.join()
        }

        coroutineScope.launch {
            settings.state.collect { state ->
                when (state) {
                    is com.sonique.domain.manager.PlaybackSettingsState.Ready -> {
                        val snapshot = state.settings
                        applyInitialSettings(snapshot)
                        isEndlessQueueEnabled = snapshot.endlessQueue
                        normalizeVolume = snapshot.normalizeVolume
                        skipSilent = snapshot.skipSilence
                        player.skipSilenceEnabled = snapshot.skipSilence
                        player.playbackParameters = GenericPlaybackParameters(snapshot.speed, 2f.pow(snapshot.pitch / 12f))
                        player.setAudioEffects(snapshot.audioEffects)
                    }
                    is com.sonique.domain.manager.PlaybackSettingsState.Failed -> {
                        Logger.e(TAG, "Playback settings unavailable", state.cause)
                        pushPlayerError(PlayerError(2000, "PLAYBACK_SETTINGS_UNAVAILABLE", "Playback settings unavailable. Please retry."))
                    }
                    else -> Unit
                }
            }
        }

        coroutineScope.launch {
            combine(
                dataStoreManager.eightDEnabled,
                dataStoreManager.eightDDirection,
                dataStoreManager.eightDPeriodSeconds,
            ) { enabled, direction, seconds ->
                if (enabled == TRUE) {
                    EightDEffect(EightDDirection.fromStored(direction), seconds).normalized()
                } else {
                    null
                }
            }.distinctUntilChanged().collect { player.setEightD(it) }
        }
    }

    private fun getDataOfNowPlayingState(mediaItem: GenericMediaItem) {
        val videoId =
            if (mediaItem.isVideo()) {
                mediaItem.mediaId.removePrefix(MERGING_DATA_TYPE.VIDEO)
            } else {
                mediaItem.mediaId
            }
        val track =
            queueData.value.data.listTracks
                ?.find { it.videoId == videoId }
        _nowPlayingState.update {
            it.copy(
                mediaItem = mediaItem,
                track = track,
            )
        }
        _format.value = null
        _skipSegments.value = null
        getDataOfNowPlayingTrackStateJob?.cancel()
        getDataOfNowPlayingTrackStateJob =
            coroutineScope.launch {
                Logger.w(TAG, "getDataOfNowPlayingState: $videoId")
                val songEntity = runCatching {
                    songRepository.getSongById(videoId).cancellable().firstOrNull()
                }.getOrNull()
                if (songEntity != null) {
                    _controlState.update { it.copy(isLiked = songEntity.liked) }
                    val thumbUrl =
                        (track?.thumbnails?.lastOrNull()?.url
                            ?: "https://i.ytimg.com/vi/${songEntity.videoId}/maxresdefault.jpg")
                            .toHighResThumbnailUrl()
                    runCatching {
                        val isExistingArtResolved = !songEntity.thumbnails.isNullOrBlank() && !isVideoThumbnailUrl(songEntity.thumbnails)
                        val shouldUpdateThumb = if (isExistingArtResolved) {
                            false
                        } else {
                            songEntity.thumbnails != thumbUrl
                        }
                        if (shouldUpdateThumb) {
                            songRepository.updateThumbnailsSongEntity(thumbUrl, songEntity.videoId).firstOrNull()?.let {
                                Logger.w(TAG, "getDataOfNowPlayingState: Updated thumbs $it")
                            }
                        }
                        songRepository.updateSongInLibrary(now(), songEntity.videoId).firstOrNull().let {
                            Logger.w(TAG, "getDataOfNowPlayingState: $it")
                        }
                        songRepository.updateListenCount(songEntity.videoId)
                    }
                } else {
                    _controlState.update { it.copy(isLiked = false) }
                    runCatching {
                        songRepository
                            .insertSong(
                                track?.toSongEntity() ?: mediaItem.toSongEntity(),
                            ).firstOrNull()
                            ?.let {
                                Logger.w(TAG, "getDataOfNowPlayingState: $it")
                            }
                    }
                }
                Logger.w(TAG, "getDataOfNowPlayingState: $songEntity")
                Logger.w(TAG, "getDataOfNowPlayingState: $track")
                    _nowPlayingState.update {
                        it.copy(
                            songEntity = songEntity ?: track?.toSongEntity() ?: mediaItem.toSongEntity(),
                        )
                    }

                    Logger.w(TAG, "getDataOfNowPlayingState: ${nowPlayingState.value}")
                songEntityJob?.cancel()
                songEntityJob =
                    coroutineScope.launch {
                        songRepository.getSongAsFlow(videoId).cancellable().filterNotNull().collectLatest { songEntity ->
                            if (dataStoreManager.explicitContentEnabled.first() == FALSE && songEntity.isExplicit) {
                                showToast(ToastType.ExplicitContent)
                                if (player.hasNextMediaItem()) {
                                    player.seekToNext()
                                } else if (player.hasPreviousMediaItem()) {
                                    player.seekToPrevious()
                                } else {
                                    player.stop()
                                }
                                return@collectLatest
                            }
                            _nowPlayingState.update {
                                it.copy(
                                    songEntity = songEntity,
                                )
                            }
                            _controlState.update {
                                it.copy(
                                    isLiked = songEntity.liked,
                                )
                            }
                        }
                    }
                if (dataStoreManager.sponsorBlockEnabled.first() == TRUE) {
                    getSkipSegments(videoId)
                }
                if (dataStoreManager.sendBackToGoogle.first() == TRUE) {
                    getFormat(videoId)
                }
            }
    }

    private fun getSkipSegments(videoId: String) {
        _skipSegments.value = null
        coroutineScope.launch {
            streamRepository.getSkipSegments(videoId).collect { response ->
                when (response) {
                    is Resource.Success -> {
                        _skipSegments.value = response.data
                    }

                    is Resource.Error -> {
                        Logger.e(TAG, "getSkipSegments: ${response::class.simpleName}")
                        _skipSegments.value = null
                    }
                }
            }
        }
    }

    private fun getFormat(mediaId: String?) {
        getFormatJob?.cancel()
        getFormatJob =
            coroutineScope.launch {
                if (mediaId != null) {
                    streamRepository.getFormatFlow(mediaId).cancellable().collectLatest { f ->
                        Logger.w(TAG, "Get format for $mediaId: $f")
                        if (f != null) {
                            _format.emit(f)
                        } else {
                            _format.emit(null)
                        }
                    }
                }
            }
    }

    private fun initPlayback(
        playback: String?,
        atr: String?,
        watchTime: String?,
        cpn: String?,
    ) {
        jobWatchtime?.cancel()
        coroutineScope.launch {
            if (playback != null && atr != null && watchTime != null && cpn != null) {
                watchTimeList = arrayListOf()
                streamRepository
                    .initPlayback(playback, atr, watchTime, cpn, queueData.value.data.playlistId)
                    .collect {
                        if (it.first == 204) {
                            Logger.d("Check initPlayback", "Success")
                            watchTimeList.add(0f)
                            watchTimeList.add(5.54f)
                            watchTimeList.add(it.second)
                            updateWatchTime()
                        }
                    }
            }
        }
    }

    private fun updateWatchTime() {
        coroutineScope.launch {
            jobWatchtime =
                launch {
                    simpleMediaState.collect { state ->
                        if (state is SimpleMediaState.Progress) {
                            val value = state.progress
                            if (value > 0 && watchTimeList.isNotEmpty()) {
                                val second = (value / 1000).toFloat()
                                if (second in watchTimeList.last()..watchTimeList.last() + 1.2f) {
                                    val watchTimeUrl =
                                        _format.value?.playbackTrackingVideostatsWatchtimeUrl
                                    val cpn = _format.value?.cpn
                                    if (second + 20.23f < (player.duration / 1000).toFloat()) {
                                        watchTimeList.add(second + 20.23f)
                                        if (watchTimeUrl != null && cpn != null) {
                                            streamRepository
                                                .updateWatchTime(
                                                    watchTimeUrl,
                                                    watchTimeList,
                                                    cpn,
                                                    queueData.value.data.playlistId,
                                                ).collect { response ->
                                                    if (response == 204) {
                                                        Logger.d("Check updateWatchTime", "Success")
                                                    }
                                                }
                                        }
                                    } else {
                                        watchTimeList.clear()
                                        if (watchTimeUrl != null && cpn != null) {
                                            streamRepository
                                                .updateWatchTimeFull(
                                                    watchTimeUrl,
                                                    cpn,
                                                    queueData.value.data.playlistId,
                                                ).collect { response ->
                                                    if (response == 204) {
                                                        Logger.d("Check updateWatchTimeFull", "Success")
                                                    }
                                                }
                                        }
                                    }
                                    Logger.w("Check updateWatchTime", watchTimeList.toString())
                                }
                            }
                        }
                    }
                }
            jobWatchtime?.join()
        }
    }

    private fun updateNextPreviousTrackAvailability() {
        _controlState.value =
            _controlState.value.copy(
                isNextAvailable = player.hasNextMediaItem(),
                isPreviousAvailable =
                    (player.hasPreviousMediaItem() || currentOrderIndex() == 0) &&
                        !(
                            player.repeatMode == PlayerConstants.REPEAT_MODE_ALL &&
                                currentOrderIndex() == 0 &&
                                queueData.value.data.playlistId?.isEndlessQueueId() == true
                        ),
            )
    }

    private fun addMediaItemNotSet(
        mediaItem: GenericMediaItem,
        index: Int? = null,
    ) {
        index?.let {
            player.addMediaItem(it, mediaItem)
        } ?: player.addMediaItem(mediaItem)
        updateNextPreviousTrackAvailability()
    }

    private fun addMediaItemsBatch(mediaItems: List<GenericMediaItem>) {
        if (mediaItems.isEmpty()) return
        player.addMediaItems(mediaItems)
        updateNextPreviousTrackAvailability()
    }

    private fun moveMediaItem(
        fromIndex: Int,
        newIndex: Int,
    ) {
        player.moveMediaItem(fromIndex, newIndex)
        _currentSongIndex.value = player.currentMediaItemIndex
    }

    private fun skipSegment(position: Long) {
        if (position in 0..player.duration) {
            player.seekTo(position)
        } else if (position > player.duration) {
            player.seekToNext()
        }
    }

    private var lastEqualizerSessionId: Int = 0

    private fun sendOpenEqualizerIntent() {
        val sessionId = player.audioSessionId
        if (sessionId == 0) return
        if (lastEqualizerSessionId != 0 && lastEqualizerSessionId != sessionId) {
            sendCloseEqualizerIntent()
        }
        context.sendBroadcast(
            Intent(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION).apply {
                putExtra(AudioEffect.EXTRA_AUDIO_SESSION, sessionId)
                putExtra(AudioEffect.EXTRA_PACKAGE_NAME, context.packageName)
                putExtra(AudioEffect.EXTRA_CONTENT_TYPE, AudioEffect.CONTENT_TYPE_MUSIC)
            },
        )
        lastEqualizerSessionId = sessionId
    }

    private fun sendCloseEqualizerIntent() {
        val sessionId = if (lastEqualizerSessionId != 0) lastEqualizerSessionId else player.audioSessionId
        if (sessionId == 0) return
        context.sendBroadcast(
            Intent(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION).apply {
                putExtra(AudioEffect.EXTRA_AUDIO_SESSION, sessionId)
            },
        )
        lastEqualizerSessionId = 0
    }

    @SuppressLint("PrivateResource")
    private fun updateNotification() {
        updateNotificationJob?.cancel()
        updateNotificationJob =
            coroutineScope.launch {
                var id = (player.currentMediaItem?.mediaId ?: "")
                if (id.contains("Video")) {
                    id = id.removePrefix("Video")
                }
                val liked =
                    songRepository
                        .getSongById(id)
                        .firstOrNull()
                        ?.liked ?: false
                Logger.w("Check liked", liked.toString())
                _controlState.value = _controlState.value.copy(isLiked = liked)
                onUpdateNotification.invoke(
                    listOf(
                        GenericCommandButton.Like(liked),
                        GenericCommandButton.Shuffle(isShuffled = _controlState.value.isShuffle),
                        GenericCommandButton.Repeat(repeatState = _controlState.value.repeatState),
                        GenericCommandButton.Radio,
                    ),
                )
            }
    }

     
    override fun startProgressUpdate() {
        progressJob?.cancel()
        progressJob =
            coroutineScope.launch {
                while (true) {
                    delay(100)
                    _simpleMediaState.value = SimpleMediaState.Progress(player.currentPosition)
                }
            }
    }

    override fun startBufferedUpdate() {
        bufferedJob?.cancel()
        bufferedJob =
            coroutineScope.launch {
                while (true) {
                    delay(500)
                    _simpleMediaState.value =
                        SimpleMediaState.Loading(player.bufferedPercentage, player.duration)
                }
            }
    }

    override fun stopProgressUpdate() {
        progressJob?.cancel()
        Logger.w(TAG, "stopProgressUpdate: ${progressJob?.isActive}")
    }

    override fun stopBufferedUpdate() {
        bufferedJob?.cancel()
    }

    override suspend fun onPlayerEvent(playerEvent: PlayerEvent) {
        supersedeRestoration()
        try { applyInitialSettings() } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Logger.e(TAG, "Playback settings load failed", e)
            onPlayerError(PlayerError(2000, "PLAYBACK_SETTINGS_UNAVAILABLE", "Playback settings unavailable. Please retry."))
            return
        }
        when (playerEvent) {
            is PlayerEvent.UpdateVolume -> {}
            PlayerEvent.Backward -> player.seekBack()
            PlayerEvent.Forward -> player.seekForward()
            PlayerEvent.PlayPause -> {
                if (player.isPlaying) {
                    player.pause()
                    stopProgressUpdate()
                } else {
                    player.play()
                    startProgressUpdate()
                }
            }

            PlayerEvent.Next -> {
                resetCrossfade()
                player.seekToNext()
            }

            PlayerEvent.Previous -> {
                resetCrossfade()
                player.seekToPrevious()
            }

            PlayerEvent.SkipToPrevious -> {
                resetCrossfade()
                player.seekToPreviousMediaItem()
            }

            PlayerEvent.Stop -> {
                stopProgressUpdate()
                player.stop()
                _nowPlayingState.value = NowPlayingTrackState.initial()
            }

            is PlayerEvent.UpdateProgress -> player.seekTo((player.duration * playerEvent.newProgress / 100).toLong())
            PlayerEvent.Shuffle -> {
                if (player.shuffleModeEnabled) {
                    player.shuffleModeEnabled = false
                    _controlState.value = _controlState.value.copy(isShuffle = false)
                } else {
                    player.shuffleModeEnabled = true
                    _controlState.value = _controlState.value.copy(isShuffle = true)
                }
            }

            PlayerEvent.Repeat -> {
                when (player.repeatMode) {
                    PlayerConstants.REPEAT_MODE_OFF -> {
                        player.repeatMode = PlayerConstants.REPEAT_MODE_ALL
                        _controlState.value = _controlState.value.copy(repeatState = RepeatState.All)
                    }

                    PlayerConstants.REPEAT_MODE_ONE -> {
                        player.repeatMode = PlayerConstants.REPEAT_MODE_OFF
                        _controlState.value = _controlState.value.copy(repeatState = RepeatState.None)
                    }

                    PlayerConstants.REPEAT_MODE_ALL -> {
                        player.repeatMode = PlayerConstants.REPEAT_MODE_ONE
                        _controlState.value = _controlState.value.copy(repeatState = RepeatState.One)
                    }

                    else -> {
                        when (controlState.first().repeatState) {
                            RepeatState.None -> {
                                player.repeatMode = PlayerConstants.REPEAT_MODE_ALL
                                _controlState.value = _controlState.value.copy(repeatState = RepeatState.All)
                            }

                            RepeatState.One -> {
                                player.repeatMode = PlayerConstants.REPEAT_MODE_ALL
                                _controlState.value = _controlState.value.copy(repeatState = RepeatState.All)
                            }

                            RepeatState.All -> {
                                player.repeatMode = PlayerConstants.REPEAT_MODE_ONE
                                _controlState.value = _controlState.value.copy(repeatState = RepeatState.One)
                            }
                        }
                    }
                }
            }

            PlayerEvent.ToggleLike -> {
                toggleLike()
            }
        }
    }

    override fun toggleRadio() {
        coroutineScope.launch {
            val currentSong = nowPlayingState.value.songEntity ?: return@launch
            Logger.d(TAG, "toggleRadio: ${currentSong.title}")
            songRepository
                .getRadioFromEndpoint(
                    YouTubeWatchEndpoint(
                        videoId = currentSong.videoId,
                        playlistId = "RDAMVM${currentSong.videoId}",
                    ),
                ).collectLatest { res ->
                    val data = res.data
                    when (res) {
                        is Resource.Success if (data != null && data.first.isNotEmpty()) -> {
                            setQueueData(
                                QueueData.Data(
                                    listTracks = data.first,
                                    firstPlayedTrack = data.first.first(),
                                    playlistId = "RDAMVM${currentSong.videoId}",
                                    playlistName = "\"${currentSong.title}\" Radio",
                                    playlistType = PlaylistType.RADIO,
                                    continuation = data.second,
                                ),
                            )
                            clearMediaItems()
                            currentSong.durationSeconds.let {
                                songRepository.updateDurationSeconds(it, currentSong.videoId)
                            }
                            addMediaItem(currentSong.toGenericMediaItem(), playWhenReady = true)
                            loadPlaylistOrAlbum(0)
                        }

                        else -> {
                            Logger.e(TAG, "toggleRadio: ${res::class.simpleName}")
                        }
                    }
                }
        }
    }

    override fun toggleLike() {
        Logger.w(TAG, "toggleLike: ${nowPlayingState.value.mediaItem.mediaId}")
        toggleLikeJob?.cancel()
        toggleLikeJob =
            coroutineScope.launch {
                var id = (player.currentMediaItem?.mediaId ?: "")
                if (id.contains("Video")) {
                    id = id.removePrefix("Video")
                }
                val newLiked = !controlState.first().isLiked
                _controlState.value = _controlState.value.copy(isLiked = newLiked)
                songRepository.updateLikeStatus(
                    id,
                    if (newLiked) 1 else 0,
                )
                delay(200)
            }
    }

    override fun like(liked: Boolean) {
        _controlState.value = _controlState.value.copy(isLiked = liked)
    }

    override fun resetSongAndQueue() {
        player.clearMediaItems()
        _queueData.value = QueueData()
    }

    override fun sleepStart(minutes: Int) {
        sleepTimerJob?.cancel()
        sleepTimerJob =
            coroutineScope.launch(Dispatchers.Main) {
                _sleepTimerState.update {
                    it.copy(isDone = false, timeRemaining = minutes)
                }
                var count = minutes
                while (count > 0) {
                    delay(60 * 1000L)
                    count--
                    _sleepTimerState.update {
                        it.copy(isDone = false, timeRemaining = count)
                    }
                }
                player.pause()
                _sleepTimerState.update {
                    it.copy(isDone = true, timeRemaining = 0)
                }
            }
    }

    override fun sleepStop() {
        sleepTimerJob?.cancel()
        _sleepTimerState.value = SleepTimerState(false, 0)
    }

    override fun removeMediaItem(position: Int) {
        if (position !in queueData.value.data.listTracks.indices) return
        player.removeMediaItem(position)
        _queueData.update {
            val list = it.data.listTracks.toMutableList()
            if (position !in list.indices) return@update it
            list.removeAt(position)
            it.copy(
                data =
                    it.data.copy(
                        listTracks = list,
                    ),
            )
        }
        _currentSongIndex.value = player.currentMediaItemIndex
    }

    override fun addMediaItem(
        mediaItem: GenericMediaItem,
        playWhenReady: Boolean,
    ) {
        supersedeRestoration()
        player.playWhenReady = playWhenReady
        player.setMediaItem(mediaItem)
    }

    override fun clearMediaItems() {
        supersedeRestoration()
        player.clearMediaItems()
    }

    override fun updateArtworkUri(artworkUri: String) {
        val current = _nowPlaying.value ?: return
        val updatedMetadata = current.metadata.copy(artworkUri = artworkUri)
        val updatedItem = current.copy(metadata = updatedMetadata)
        _nowPlaying.value = updatedItem
        val currentIndex = player.currentMediaItemIndex
        if (currentIndex in 0 until player.mediaItemCount) {
            val itemAtCurrent = player.getMediaItemAt(currentIndex)
            if (itemAtCurrent?.mediaId == current.mediaId) {
                player.replaceMediaItem(currentIndex, updatedItem)
            }
        }
    }

    override fun updateQueueTrackArtwork(videoId: String, artworkUrl: String) {
        _queueData.update { current ->
            current.copy(
                data = current.data.copy(
                    listTracks = current.data.listTracks.map { track ->
                        if (track.videoId == videoId) {
                            track.copy(
                                thumbnails = listOf(
                                    Thumbnail(height = 1080, width = 1080, url = artworkUrl),
                                ),
                            )
                        } else {
                            track
                        }
                    },
                ),
            )
        }

        val count = player.mediaItemCount
        for (i in 0 until count) {
            val item = player.getMediaItemAt(i) ?: continue
            val cleanMediaId = item.mediaId.removePrefix(MERGING_DATA_TYPE.VIDEO)
            if (cleanMediaId == videoId) {
                val updatedMetadata = item.metadata.copy(artworkUri = artworkUrl)
                val updatedItem = item.copy(metadata = updatedMetadata)
                player.replaceMediaItem(i, updatedItem)
            }
        }
    }

    override fun addMediaItemList(mediaItemList: List<GenericMediaItem>) {
        addMediaItemsBatch(mediaItemList)
    }

    override fun playMediaItemInMediaSource(index: Int) {
        supersedeRestoration()
        val i = if (player.shuffleModeEnabled) player.getUnshuffledIndex(index) else index
        player.playWhenReady = true
        player.seekTo(i, 0)
    }

    override fun currentSongIndex(): Int = player.currentMediaItemIndex

    override suspend fun swap(
        from: Int,
        to: Int,
    ) {
        val currentTracks = _queueData.value.data.listTracks.toMutableList()
        if (from in currentTracks.indices && to in currentTracks.indices && from != to) {
            val item = currentTracks.removeAt(from)
            currentTracks.add(to, item)
            _queueData.update {
                it.copy(
                    data =
                        it.data.copy(
                            listTracks = currentTracks,
                        ),
                )
            }
        }
        moveMediaItem(from, to)
    }

    override fun resetCrossfade() {
        _controlState.update {
            it.copy(
                isCrossfading = false,
            )
        }
    }

    override fun shufflePlaylist(firstRowId: Int) {
        val playlistId = _queueData.value.data.playlistId ?: return
        val firstPlayedTrack = _queueData.value.data.firstPlayedTrack ?: return
        coroutineScope.launch {
            if (playlistId.startsWith(LOCAL_PLAYLIST_ID)) {
                songRepository.insertSong(firstPlayedTrack.toSongEntity()).collect {
                    Logger.w(TAG, "Inserted song: ${firstPlayedTrack.title}")
                }
                clearMediaItems()
                firstPlayedTrack.durationSeconds?.let {
                    songRepository.updateDurationSeconds(it, firstPlayedTrack.videoId)
                }
                addMediaItem(firstPlayedTrack.toGenericMediaItem(), playWhenReady = true)
                val longId = playlistId.replace(LOCAL_PLAYLIST_ID, "").toLong()
                val rowIds =
                    localPlaylistRepository.getPlaylistRows(longId).map { it.id }.toMutableList().apply {
                        remove(firstRowId)
                    }
                Logger.d(TAG, "shufflePlaylist: ${rowIds.size} rows left to shuffle")
                if (rowIds.isEmpty()) return@launch
                rowIds.shuffle()
                _queueData.update {
                    it.copy(
                        data =
                            it.data.copy(
                                continuation = "SHUFFLE0_${fromListIntToString(rowIds)}",
                            ),
                    )
                }
                loadMore()
            }
        }
    }

    override fun loadMore() {
        if (queueData.value.queueState == QueueData.StateSource.STATE_INITIALIZING) return
         
         
         
        val playlistId = _queueData.value.data.playlistId ?: return
        Logger.w("Check loadMore", playlistId.toString())
        val continuation = _queueData.value.data.continuation
        Logger.w("Check loadMore", continuation.toString())
        if (continuation != null) {
            if (playlistId.startsWith(LOCAL_PLAYLIST_ID)) {
                coroutineScope.launch {
                    _queueData.update {
                        it.copy(
                            queueState = QueueData.StateSource.STATE_INITIALIZING,
                        )
                    }
                    val longId =
                        try {
                            playlistId.replace(LOCAL_PLAYLIST_ID, "").toLong()
                        } catch (e: NumberFormatException) {
                            return@launch
                        }
                    Logger.w("Check loadMore", longId.toString())
                    if (continuation.startsWith("SHUFFLE")) {
                        val regex = Regex("(?<=SHUFFLE)\\d+(?=_)")
                        var offset = regex.find(continuation)?.value?.toInt() ?: return@launch
                        val posString = continuation.removePrefix("SHUFFLE${offset}_")
                        val rowIds = fromStringToListInt(posString) ?: return@launch
                        val theLastLoad = 50 * (offset + 1) >= rowIds.size
                        localPlaylistRepository
                            .getPlaylistPairSongByRowIds(
                                longId,
                                rowIds.subList(50 * offset, if (theLastLoad) rowIds.size else 50 * (offset + 1)),
                            ).firstOrNull()
                            ?.let { pair ->
                                Logger.w("Check loadMore response", pair.size.toString())
                                songRepository.getSongsByListVideoId(pair.map { it.songId }).lastOrNull()?.let { songs ->
                                    if (songs.isNotEmpty()) {
                                        delay(300)
                                        loadMoreCatalog(songs.toArrayListTrack())
                                        offset++
                                        _queueData.update {
                                            it.copy(
                                                data =
                                                    it.data.copy(
                                                        continuation =
                                                            if (!theLastLoad) {
                                                                "SHUFFLE${offset}_$posString"
                                                            } else {
                                                                null
                                                            },
                                                    ),
                                            )
                                        }
                                    }
                                }
                            }
                    } else if (
                        continuation.startsWith(ASC) ||
                        continuation.startsWith(DESC) ||
                        continuation.startsWith(CUSTOM_ORDER) ||
                        continuation.startsWith(TITLE)
                    ) {
                        val filter =
                            if (continuation.startsWith(ASC)) {
                                FilterState.OlderFirst
                            } else if (continuation.startsWith(DESC)) {
                                FilterState.NewerFirst
                            } else if (continuation.startsWith(CUSTOM_ORDER)) {
                                FilterState.CustomOrder
                            } else {
                                FilterState.Title
                            }
                        val converters = Converters()

                        when (filter) {
                            FilterState.NewerFirst, FilterState.OlderFirst -> {
                                val localDateTime =
                                    try {
                                        val timestampString =
                                            if (filter == FilterState.OlderFirst) {
                                                continuation.removePrefix(ASC)
                                            } else {
                                                continuation.removePrefix(DESC)
                                            }
                                        val timestamp = timestampString.toLong()
                                        converters.fromTimestamp(timestamp)
                                            ?: return@launch
                                    } catch (e: Exception) {
                                        Logger.e(TAG, "loadMore: Failed to parse timestamp", e)
                                        return@launch
                                    }
                                localPlaylistRepository
                                    .getPlaylistPairSongByTime(
                                        longId,
                                        filter,
                                        localDateTime,
                                    ).lastOrNull()
                                    ?.let { pair ->
                                        Logger.w("Check loadMore response", pair.size.toString())
                                        songRepository.getSongsByListVideoId(pair.map { it.songId }).firstOrNull()?.let { songs ->
                                            if (songs.isNotEmpty()) {
                                                delay(300)
                                                loadMoreCatalog(songs.toArrayListTrack())
                                                _queueData.update {
                                                    it.copy(
                                                        data =
                                                            it.data.copy(
                                                                continuation =
                                                                    if (filter ==
                                                                        FilterState.OlderFirst
                                                                    ) {
                                                                        ASC +
                                                                            pair.lastOrNull()?.inPlaylist?.let { inPlaylist ->
                                                                                converters.dateToTimestamp(inPlaylist)
                                                                            }
                                                                    } else {
                                                                        DESC +
                                                                            pair.lastOrNull()?.inPlaylist?.let { inPlaylist ->
                                                                                converters.dateToTimestamp(inPlaylist)
                                                                            }
                                                                    },
                                                            ),
                                                    )
                                                }
                                            } else {
                                                _queueData.update {
                                                    it.copy(
                                                        queueState = QueueData.StateSource.STATE_INITIALIZED,
                                                    )
                                                }
                                                reorderShuffledQueue(player.getCurrentMediaTimeLine())
                                            }
                                        }
                                    }
                            }

                            FilterState.Title, FilterState.CustomOrder -> {
                                val offset =
                                    if (filter == FilterState.CustomOrder) {
                                        continuation.removePrefix(CUSTOM_ORDER).toInt()
                                    } else {
                                        continuation.removePrefix(TITLE).toInt()
                                    }
                                localPlaylistRepository
                                    .getPlaylistPairSongByOffset(
                                        longId,
                                        offset,
                                        filter,
                                    ).lastOrNull()
                                    ?.let { pair ->
                                        Logger.w("Check loadMore response", pair.size.toString())
                                        songRepository.getSongsByListVideoId(pair.map { it.songId }).firstOrNull()?.let { songs ->
                                            if (songs.isNotEmpty()) {
                                                delay(300)
                                                loadMoreCatalog(songs.toArrayListTrack())
                                                _queueData.update {
                                                    it.copy(
                                                        data =
                                                            it.data.copy(
                                                                continuation =
                                                                    if (filter ==
                                                                        FilterState.CustomOrder
                                                                    ) {
                                                                        CUSTOM_ORDER + (offset + 1)
                                                                    } else {
                                                                        TITLE + (offset + 1).toString()
                                                                    },
                                                            ),
                                                    )
                                                }
                                            } else {
                                                _queueData.update {
                                                    it.copy(
                                                        queueState = QueueData.StateSource.STATE_INITIALIZED,
                                                    )
                                                }
                                                reorderShuffledQueue(player.getCurrentMediaTimeLine())
                                            }
                                        }
                                    }
                            }
                        }
                    }
                }
            } else {
                coroutineScope.launch {
                    _queueData.update {
                        it.copy(
                            queueState = QueueData.StateSource.STATE_INITIALIZING,
                        )
                    }
                    Logger.w(TAG, "Check loadMore continuation $continuation")
                    songRepository
                        .getContinueTrack(playlistId, continuation)
                        .lastOrNull()
                        .let { response ->
                            val list = response?.first
                            if (list != null) {
                                loadMoreCatalog(list)
                                _queueData.update {
                                    it.copy(
                                        data =
                                            it.data.copy(
                                                continuation = response.second,
                                            ),
                                    )
                                }
                            } else {
                                _queueData.update {
                                    it.copy(
                                        data =
                                            it.data.copy(
                                                continuation = null,
                                            ),
                                    )
                                }
                                if (settings.current?.endlessQueue == true) {
                                    Logger.w(TAG, "loadMore: Endless Queue")
                                    val lastTrack =
                                        queueData.value.data.listTracks
                                            .lastOrNull() ?: return@launch
                                    val radioId = "RDAMVM${lastTrack.videoId}"
                                    if (radioId == queueData.value.data.playlistId) {
                                        Logger.w(TAG, "loadMore: Already in radio mode")
                                        return@launch
                                    }
                                    _queueData.update {
                                        it.copy(
                                            data =
                                                it.data.copy(
                                                    playlistId = radioId,
                                                    playlistType = PlaylistType.RADIO,
                                                ),
                                            queueState = QueueData.StateSource.STATE_INITIALIZED,
                                        )
                                    }
                                    reorderShuffledQueue(player.getCurrentMediaTimeLine())
                                    Logger.d("Check loadMore", "queueData: ${queueData.value}")
                                    getRelated(lastTrack.videoId)
                                }
                            }
                        }
                }
            }
        } else if (settings.current?.endlessQueue == true) {
            Logger.w(TAG, "loadMore: Endless Queue")
            val lastTrack =
                queueData.value.data.listTracks
                    .lastOrNull() ?: return
            _queueData.update {
                it.copy(
                    queueState = QueueData.StateSource.STATE_INITIALIZED,
                    data =
                        it.data.copy(
                            playlistId = "RDAMVM${lastTrack.videoId}",
                            playlistType = PlaylistType.RADIO,
                        ),
                )
            }
            reorderShuffledQueue(player.getCurrentMediaTimeLine())
            Logger.d("Check loadMore", "queueData: ${queueData.value}")
            getRelated(lastTrack.videoId)
        }
    }

    override fun getRelated(videoId: String) {
        if (queueData.value.queueState == QueueData.StateSource.STATE_INITIALIZING) return
        coroutineScope.launch {
            songRepository.getRelatedData(videoId).collect { response ->
                when (response) {
                    is Resource.Success -> {
                        loadMoreCatalog(response.data?.first?.toCollection(arrayListOf()) ?: arrayListOf())
                        _queueData.update {
                            it.copy(
                                data =
                                    it.data.copy(
                                        continuation = response.data?.second,
                                    ),
                            )
                        }
                    }

                    is Resource.Error -> {
                        Logger.d("Check Related", "getRelated: ${response::class.simpleName}")
                        _queueData.update {
                            it.copy(
                                queueState = QueueData.StateSource.STATE_INITIALIZED,
                                data =
                                    it.data.copy(
                                        continuation = null,
                                    ),
                            )
                        }
                        reorderShuffledQueue(player.getCurrentMediaTimeLine())
                    }
                }
            }
        }
    }

    override fun setQueueData(queueData: QueueData.Data) {
        supersedeRestoration()
        loadJob?.cancel()
        _queueData.update {
            it.copy(
                data = queueData,
            )
        }
        player.albumTrackIds =
            if (queueData.playlistType == PlaylistType.ALBUM) {
                queueData.listTracks.map { it.videoId }.toSet()
            } else {
                emptySet()
            }
        Logger.w(TAG, "setQueueData: $queueData")
    }

    override fun getCurrentMediaItem(): GenericMediaItem? = player.currentMediaItem

    override suspend fun moveItemUp(position: Int) {
        if (position !in 1 until queueData.value.data.listTracks.size) return
        moveMediaItem(position, position - 1)
        _queueData.update {
            val list = it.data.listTracks.toMutableList()
            if (position !in 1 until list.size) return@update it
            val temp = list[position]
            list[position] = list[position - 1]
            list[position - 1] = temp
            it.copy(
                data = it.data.copy(listTracks = list),
            )
        }
        _currentSongIndex.value = player.currentMediaItemIndex
    }

    override suspend fun moveItemDown(position: Int) {
        if (position !in 0 until queueData.value.data.listTracks.size - 1) return
        moveMediaItem(position, position + 1)
        _queueData.update {
            val list = it.data.listTracks.toMutableList()
            if (position !in 0 until list.size - 1) return@update it
            val temp = list[position]
            list[position] = list[position + 1]
            list[position + 1] = temp
            it.copy(
                data = it.data.copy(listTracks = list),
            )
        }
        _currentSongIndex.value = player.currentMediaItemIndex
    }

    override suspend fun moveItemToPlayNext(position: Int) {
        val currentSize = queueData.value.data.listTracks.size
        if (position !in 0 until currentSize) return
        if (player.shuffleModeEnabled) {
            val timeline = player.getCurrentMediaTimeLine()
            val currentId = player.currentMediaItem?.mediaId?.removePrefix(MERGING_DATA_TYPE.VIDEO)
            val currentTimelinePos =
                timeline.indexOfFirst { it.mediaId.removePrefix(MERGING_DATA_TYPE.VIDEO) == currentId }
            val targetShuffled = (currentTimelinePos + 1).coerceIn(0, (timeline.size - 1).coerceAtLeast(0))
            if (position != targetShuffled) {
                player.moveShuffledItem(position, targetShuffled)
            }
            return
        }
        val currentIdx = player.currentMediaItemIndex
        val targetIndex = (currentIdx + 1).coerceIn(0, (currentSize - 1).coerceAtLeast(0))
        if (position == targetIndex || position == currentIdx) return
        moveMediaItem(position, targetIndex)
        _queueData.update {
            val list = it.data.listTracks.toMutableList()
            if (position !in list.indices || targetIndex !in list.indices) return@update it
            val moved = list.removeAt(position)
            list.add(targetIndex, moved)
            it.copy(data = it.data.copy(listTracks = list))
        }
        _currentSongIndex.value = player.currentMediaItemIndex
    }

    override fun addFirstMediaItemToIndex(
        mediaItem: GenericMediaItem?,
        index: Int,
    ) {
        if (mediaItem != null) {
            Logger.d("MusicSource", "addFirstMediaItem: ${mediaItem.mediaId}")
            moveMediaItem(0, index)
        }
    }

    override fun reset() {
        supersedeRestoration()
        _queueData.value = QueueData()
    }

    override suspend fun load(
        downloaded: Int,
        index: Int?,
    ) {
        updateCatalog(downloaded, index).let {
            if (index != 0 && index != null) {
                moveMediaItem(0, index)
            }
            updateNextPreviousTrackAvailability()
            _queueData.update {
                it.copy(
                    queueState = QueueData.StateSource.STATE_INITIALIZED,
                )
            }
            reorderShuffledQueue(player.getCurrentMediaTimeLine())
        }
    }

    override suspend fun loadMoreCatalog(
        listTrack: ArrayList<Track>,
        isAddToQueue: Boolean,
    ) {
        Logger.d("Queue", listTrack.map { it.title }.toString())
        _queueData.update {
            it.copy(
                queueState = QueueData.StateSource.STATE_INITIALIZING,
            )
        }
        val catalogMetadata = ArrayList<Track>(listTrack.size)
        val batchMediaItems = ArrayList<GenericMediaItem>(listTrack.size)
        val resolvedArtists =
            withContext(Dispatchers.IO) {
                listTrack.map { track ->
                    if (!track.artists.isNullOrEmpty()) {
                        track.artists.toListName().connectArtists()
                    } else {
                        runCatching {
                            songRepository.getSongById(track.videoId).firstOrNull()?.artistName?.connectArtists()?.takeIf { it.isNotBlank() }
                        }.getOrNull() ?: "Various Artists"
                    }
                }
            }
        for (i in 0 until listTrack.size) {
            val track = listTrack[i]
            val thumbUrl =
                (track.thumbnails?.lastOrNull()?.url
                    ?: "https://i.ytimg.com/vi/${track.videoId}/maxresdefault.jpg")
                    .toHighResThumbnailUrl()
            val isSong = !isVideoThumbnailUrl(thumbUrl)
            val resolvedArtist = resolvedArtists[i]
            val finalTrack = if (track.artists.isNullOrEmpty()) {
                track.copy(artists = listOf(Artist("", resolvedArtist)))
            } else {
                track
            }
            batchMediaItems.add(
                GenericMediaItem(
                    mediaId = track.videoId,
                    uri = track.videoId,
                    metadata =
                        GenericMediaMetadata(
                            title = track.title,
                            artist = resolvedArtist,
                            albumTitle = track.album?.name,
                            artworkUri = thumbUrl,
                            description = if (isSong) MERGING_DATA_TYPE.SONG else MERGING_DATA_TYPE.VIDEO,
                        ),
                    customCacheKey = track.videoId,
                ),
            )
            catalogMetadata.add(finalTrack)
        }
        addMediaItemsBatch(batchMediaItems)
        if (!player.playWhenReady && isAddToQueue) {
            player.playWhenReady = false
        }
        _queueData.update {
            it
                .copy(
                    queueState = QueueData.StateSource.STATE_INITIALIZED,
                ).addTrackList(catalogMetadata)
        }
        reorderShuffledQueue(player.getCurrentMediaTimeLine())
        trimRadioHistoryIfNeeded()
    }

    override suspend fun updateCatalog(
        downloaded: Int,
        index: Int?,
    ): Boolean {
        _queueData.update {
            it.copy(
                queueState = QueueData.StateSource.STATE_INITIALIZING,
            )
        }
        val tempQueue: ArrayList<Track> = arrayListOf()
        tempQueue.addAll(queueData.value.data.listTracks)
        val current = if (index != null) tempQueue.getOrNull(index) else null
        val catalogMetadata = ArrayList<Track>(tempQueue.size)
        val batchMediaItems = ArrayList<GenericMediaItem>(tempQueue.size)
        Logger.w("SimpleMediaServiceHandler", "Catalog size: ${tempQueue.size}")
        Logger.w("SimpleMediaServiceHandler", "Skip index: $index")
        val resolvedArtists =
            withContext(Dispatchers.IO) {
                tempQueue.map { track ->
                    if (!track.artists.isNullOrEmpty()) {
                        track.artists.toListName().connectArtists()
                    } else {
                        runCatching {
                            songRepository.getSongById(track.videoId).firstOrNull()?.artistName?.connectArtists()?.takeIf { it.isNotBlank() }
                        }.getOrNull() ?: "Various Artists"
                    }
                }
            }
        for (i in tempQueue.indices) {
            val track = tempQueue[i]
            val thumbUrl =
                (track.thumbnails?.lastOrNull()?.url
                    ?: "https://i.ytimg.com/vi/${track.videoId}/maxresdefault.jpg")
                    .toHighResThumbnailUrl()
            val isSong = !isVideoThumbnailUrl(thumbUrl)
            val resolvedArtist = resolvedArtists[i]
            val finalTrack = if (track.artists.isNullOrEmpty()) {
                track.copy(artists = listOf(Artist("", resolvedArtist)))
            } else {
                track
            }

            if (track != current) {
                batchMediaItems.add(
                    GenericMediaItem(
                        mediaId = track.videoId,
                        uri = track.videoId,
                        metadata =
                            GenericMediaMetadata(
                                title = track.title,
                                artist = resolvedArtist,
                                albumTitle = track.album?.name,
                                artworkUri = thumbUrl,
                                description = if (isSong) MERGING_DATA_TYPE.SONG else MERGING_DATA_TYPE.VIDEO,
                            ),
                        customCacheKey = track.videoId,
                    ),
                )
            }
            catalogMetadata.add(finalTrack)
        }
        addMediaItemsBatch(batchMediaItems)
        _queueData.update {
            it.copy(
                data = it.data.copy(listTracks = catalogMetadata),
                queueState = QueueData.StateSource.STATE_INITIALIZED,
            )
        }
        Logger.w("SimpleMediaServiceHandler", "current queue: ${player.mediaItemCount}")
        return true
    }

    override fun addQueueToPlayer() {
        loadJob?.cancel()
        loadJob =
            coroutineScope.launch {
                load()
            }
    }

    override fun loadPlaylistOrAlbum(index: Int?) {
        loadJob?.cancel()
        loadJob =
            coroutineScope.launch {
                load(index = index)
            }
    }

    override fun currentOrderIndex(): Int =
        if (player.shuffleModeEnabled) {
            queueData.value.data.listTracks.indexOfLast {
                it.videoId == player.currentMediaItem?.mediaId?.removePrefix(MERGING_DATA_TYPE.VIDEO)
            }
        } else {
            currentSongIndex()
        }

    override fun setCurrentSongIndex(index: Int) {
        _currentSongIndex.value = index
    }

    override suspend fun playNext(track: Track) {
        _queueData.update {
            it.copy(
                queueState = QueueData.StateSource.STATE_INITIALIZING,
            )
        }
        var inserted: Pair<Int, Track>? = null
        val thumbUrl =
            (track.thumbnails?.lastOrNull()?.url
                ?: "https://i.ytimg.com/vi/${track.videoId}/maxresdefault.jpg")
                .toHighResThumbnailUrl()
        val isSong = !isVideoThumbnailUrl(thumbUrl)
        val resolvedArtist: String = if (!track.artists.isNullOrEmpty()) {
            track.artists.toListName().connectArtists()
        } else {
            runCatching {
                songRepository.getSongById(track.videoId).firstOrNull()?.artistName?.connectArtists()?.takeIf { it.isNotBlank() }
            }.getOrNull() ?: "Various Artists"
        }
        val finalTrack = if (track.artists.isNullOrEmpty()) {
            track.copy(artists = listOf(Artist("", resolvedArtist)))
        } else {
            track
        }
        if (player.currentMediaItemIndex + 1 in 0..queueData.value.data.listTracks.size) {
            val mediaItem =
                GenericMediaItem(
                    mediaId = track.videoId,
                    uri = track.videoId,
                    metadata =
                        GenericMediaMetadata(
                            title = track.title,
                            artist = resolvedArtist,
                            albumTitle = track.album?.name,
                            artworkUri = thumbUrl,
                            description = if (isSong) MERGING_DATA_TYPE.SONG else MERGING_DATA_TYPE.VIDEO,
                        ),
                    customCacheKey = track.videoId,
                )
            val insertAt = player.currentMediaItemIndex + 1
            addMediaItemNotSet(mediaItem, insertAt)
            inserted = insertAt to finalTrack
            Logger.d(
                "MusicSource",
                "playNext: ${track.title}, at $insertAt",
            )
        }
        _queueData.update {
            val tracks = it.data.listTracks
            it.copy(
                data =
                    it.data.copy(
                        listTracks =
                            inserted?.let { (at, next) ->
                                tracks.toMutableList().apply { add(at.coerceIn(0, size), next) }
                            } ?: tracks,
                    ),
                queueState = QueueData.StateSource.STATE_INITIALIZED,
            )
        }
        reorderShuffledQueue(player.getCurrentMediaTimeLine())
    }

    override suspend fun <T> loadMediaItem(
        anyTrack: T,
        type: String,
        index: Int?,
    ) {
        supersedeRestoration()
        try { applyInitialSettings() } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            onPlayerError(PlayerError(2000, "PLAYBACK_SETTINGS_UNAVAILABLE", "Playback settings unavailable. Please retry."))
            Logger.e(TAG, "Playback settings load failed", e)
            return
        }
        val track =
            when (anyTrack) {
                is Track -> anyTrack
                is SongEntity -> anyTrack.toTrack()
                else -> return
            }
        if (track.isExplicit && dataStoreManager.explicitContentEnabled.first() == FALSE) {
            showToast(ToastType.ExplicitContent)
            return
        }
        addMediaItem(track.toGenericMediaItem(), playWhenReady = type != RECOVER_TRACK_QUEUE)
        coroutineScope.launch(Dispatchers.IO) {
            try {
                songRepository.insertSong(track.toSongEntity()).firstOrNull()?.let {
                    Logger.d(TAG, "Inserted song: ${track.title}")
                }
            } catch (e: Exception) {
                Logger.e(TAG, "Failed to insert song into DB: ${e.message}")
            }
            track.durationSeconds?.let {
                try {
                    songRepository.updateDurationSeconds(it, track.videoId)
                } catch (e: Exception) {
                    Logger.e(TAG, "Failed to update duration: ${e::class.simpleName}")
                }
            }
        }
        when (type) {
            SONG_CLICK, VIDEO_CLICK, SHARE -> {
                getRelated(track.videoId)
            }

            PLAYLIST_CLICK, ALBUM_CLICK, RADIO_CLICK -> {
                loadPlaylistOrAlbum(index)
            }
        }
    }

    override fun getPlayerDuration(): Long = player.duration

    override fun getProgress(): Long = player.currentPosition

    override fun attach() {
        player.removeListener(this)
        player.addListener(this)
    }

    override fun cancelPendingRestoration() = supersedeRestoration()

    override fun mayBeSaveRecentSong() {
        // Main.immediate captures values before teardown releases the player. IO only receives immutable data.
        coroutineScope.launch(Dispatchers.Main.immediate) {
            val snapshot = settings.current ?: return@launch
            val mediaId = player.currentMediaItem?.mediaId?.removePrefix(MERGING_DATA_TYPE.VIDEO) ?: return@launch
            val tracks = queueData.value.data.listTracks.toList()
            if (!settingsApplied ||
                tracks.isEmpty() ||
                queueData.value.queueState != QueueData.StateSource.STATE_INITIALIZED
            ) {
                return@launch
            }
            persistence.save(
                PlaybackSnapshot(
                    mediaId,
                    player.contentPosition,
                    queueData.value.data.playlistName.orEmpty(),
                    tracks,
                    player.shuffleModeEnabled,
                    player.repeatMode,
                    snapshot.saveRecentSong,
                    snapshot.savePlaybackState,
                ),
            )
        }
    }

    override fun mayBeNormalizeVolume() {
        if (!normalizeVolume) {
            loudnessEnhancer?.enabled = false
            loudnessEnhancer?.release()
            loudnessEnhancer = null
            volumeNormalizationJob?.cancel()
            player.volume = 1f
            return
        }

        if (player.audioSessionId != PlayerConstants.AUDIO_SESSION_ID_UNSET) {
            try {
                loudnessEnhancer?.release()
            } catch (_: Exception) {
            }
            try {
                loudnessEnhancer = LoudnessEnhancer(player.audioSessionId)
            } catch (e: Exception) {
                Logger.e(TAG, "mayBeNormalizeVolume: ${e::class.simpleName}")
            }
        }

        player.currentMediaItem?.mediaId?.let { songId ->
            val videoId =
                if (songId.contains("Video")) {
                    songId.removePrefix("Video")
                } else {
                    songId
                }
            volumeNormalizationJob?.cancel()
            volumeNormalizationJob =
                coroutineScope.launch(Dispatchers.Main) {
                    streamRepository
                        .getFormatFlow(videoId)
                        .cancellable()
                        .distinctUntilChanged()
                        .collectLatest { format ->
                            if (format != null) {
                                val loudnessDb = format.loudnessDb ?: 0f
                                val loudnessMb = (loudnessDb * 100).toInt().coerceIn(-2000, 2000)
                                Logger.d(TAG, "Loudness: $loudnessDb db, $loudnessMb mb")

                                if (loudnessDb > 0f) {
                                    try {
                                        loudnessEnhancer?.setTargetGain(0)
                                        loudnessEnhancer?.enabled = false
                                    } catch (_: Exception) {
                                    }
                                    val attenuationFactor = 10f.pow(-loudnessDb / 20f).coerceIn(0.3f, 1.0f)
                                    player.volume = attenuationFactor
                                    Logger.d(TAG, "Normalized attenuation: volume=$attenuationFactor for +$loudnessDb dB")
                                } else {
                                    player.volume = 1f
                                    val boostMb = (-loudnessMb).coerceIn(0, 2000)
                                    try {
                                        loudnessEnhancer?.setTargetGain(boostMb)
                                        loudnessEnhancer?.enabled = boostMb > 0
                                        Logger.d(TAG, "Normalized boost: +${boostMb}mB gain")
                                    } catch (e: Exception) {
                                        Logger.e(TAG, "mayBeNormalizeVolume: ${e::class.simpleName}")
                                    }
                                }
                            }
                        }
                }
        }
    }

    override fun mayBeSavePlaybackState() = mayBeSaveRecentSong()

    override fun mayBeRestoreQueue() {
        persistence.restoreWithPlayRequest { restored, playWhenReady ->
            applyRestoredPlayback(restored, playWhenReady = playWhenReady)
        }
    }

    override suspend fun restoreQueueAndPlay(): Boolean =
        withContext(Dispatchers.Main.immediate) {
            if (queueData.value.data.listTracks.isNotEmpty() && player.mediaItemCount > 0) {
                if (!player.playWhenReady) player.play()
                return@withContext true
            }
            persistence.requestPlayAndAwait { restored ->
                applyRestoredPlayback(restored, playWhenReady = true)
            }
        }

    private suspend fun applyRestoredPlayback(
        restored: RestoredPlayback,
        playWhenReady: Boolean,
    ) {
        setQueueData(
            QueueData.Data(
                listTracks = restored.tracks.toCollection(arrayListOf()),
                firstPlayedTrack = restored.track,
                playlistId = LOCAL_PLAYLIST_ID_SAVED_QUEUE,
                playlistName = restored.settings.playlistName,
                playlistType = PlaylistType.PLAYLIST,
                continuation = null,
            ),
        )
        addMediaItem(restored.track.toGenericMediaItem(), playWhenReady = playWhenReady)
        player.seekTo(restored.settings.recentPosition)
        loadPlaylistOrAlbum(restored.index)
        loadJob?.join()
        resetCrossfade()
        if (!playWhenReady) {
            if (player.currentMediaItemIndex != restored.index) {
                player.seekTo(restored.index, restored.settings.recentPosition)
            }
            _simpleMediaState.value = SimpleMediaState.Progress(restored.settings.recentPosition)
        }
    }

    override fun shouldReleaseOnTaskRemoved() = settings.current?.killServiceOnExit == true

    override fun release() {
        Logger.w("ServiceHandler", "Starting release process")
        try {

             
            mayBeSaveRecentSong()
            mayBeSavePlaybackState()
            persistence.finish()

             
            player.removeListener(this)

             
            try {
                loudnessEnhancer?.enabled = false
                loudnessEnhancer?.release()
                loudnessEnhancer = null
            } catch (e: Exception) {
                Logger.e("ServiceHandler", "Error releasing audio effects ${e::class.simpleName}")
            }

             
            sendCloseEqualizerIntent()

             
            progressJob?.cancel()
            progressJob = null
            bufferedJob?.cancel()
            bufferedJob = null
            sleepTimerJob?.cancel()
            sleepTimerJob = null
            volumeNormalizationJob?.cancel()
            volumeNormalizationJob = null
            toggleLikeJob?.cancel()
            toggleLikeJob = null
            updateNotificationJob?.cancel()
            updateNotificationJob = null
            loadJob?.cancel()
            loadJob = null
            songEntityJob?.cancel()
            songEntityJob = null
            getSkipSegmentsJob?.cancel()
            getSkipSegmentsJob = null
            getFormatJob?.cancel()
            getFormatJob = null
            jobWatchtime?.cancel()
            jobWatchtime = null
            getDataOfNowPlayingTrackStateJob?.cancel()
            getDataOfNowPlayingTrackStateJob = null

            Logger.w("ServiceHandler", "Handler released successfully. Scope active: ${coroutineScope.isActive}")
        } catch (e: Exception) {
            Logger.e("ServiceHandler", "Error during release ${e::class.simpleName}")
        }
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        val loaded =
            player.bufferedPosition.let {
                if (it > 0) {
                    it
                } else {
                    0
                }
            }
        val current =
            player.currentPosition.let {
                if (it > 0) {
                    it
                } else {
                    0
                }
            }
        when (playbackState) {
            PlayerConstants.STATE_IDLE -> {
                _simpleMediaState.value = SimpleMediaState.Initial
                Logger.d(TAG, "onPlaybackStateChanged: Idle")
            }

            PlayerConstants.STATE_ENDED -> {
                _simpleMediaState.value = SimpleMediaState.Ended
                Logger.d(TAG, "onPlaybackStateChanged: Ended")
            }

            PlayerConstants.STATE_READY -> {
                Logger.d(TAG, "onPlaybackStateChanged: Ready")
                networkRetryCount = 0
                networkRetryJob?.cancel()
                _simpleMediaState.value = SimpleMediaState.Ready(player.duration)
            }

            else -> {
                if (current >= loaded) {
                    _simpleMediaState.value = SimpleMediaState.Buffering(player.currentPosition)
                    Logger.d(TAG, "onPlaybackStateChanged: Buffering")
                }
            }
        }
    }

    override fun onSeek(positionMs: Long) {
        _simpleMediaState.value = SimpleMediaState.Progress(positionMs, isSeek = true)
        mayBeSaveRecentSong()
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        _controlState.value = _controlState.value.copy(isPlaying = isPlaying)
        mayBeSaveRecentSong()
        if (isPlaying) {
            startProgressUpdate()

        } else {
            stopProgressUpdate()
            mayBeSaveRecentSong()
            mayBeSavePlaybackState()

        }
        updateNextPreviousTrackAvailability()
    }

    override fun onMediaItemTransition(
        mediaItem: GenericMediaItem?,
        reason: Int,
    ) {
        Logger.w(TAG, "Smooth Switching Transition Current Position: ${player.currentPosition}")
        networkRetryCount = 0
        networkRetryMediaId = mediaItem?.mediaId
        networkRetryJob?.cancel()
        mayBeNormalizeVolume()
        Logger.w(TAG, "REASON onMediaItemTransition: $reason")
        Logger.d(TAG, "Media Item Transition Media Item: ${mediaItem?.metadata?.title}")
        if (mediaItem?.mediaId != _nowPlaying.value?.mediaId) {
            _nowPlaying.value = mediaItem
        }
        if (mediaItem?.mediaId != nowPlayingState.value.mediaItem.mediaId) {
            Logger.w(TAG, "onMediaItemTransition: ${mediaItem?.mediaId}")
            if (mediaItem != null) {
                getDataOfNowPlayingState(mediaItem)
            } else {
                _nowPlayingState.update {
                    NowPlayingTrackState
                        .initial()
                }
            }
        }
        queueData.value.data.listTracks.let { list ->
            if ((list.size > 3 || isEndlessQueueEnabled) &&
                list.size - player.currentMediaItemIndex < 3 &&
                list.size - player.currentMediaItemIndex >= 0 &&
                queueData.value.queueState == QueueData.StateSource.STATE_INITIALIZED
            ) {
                Logger.d("Check loadMore", "loadMore")
                loadMore()
            }
        }
        updateNextPreviousTrackAvailability()
        updateNotification()
        if (player.currentMediaItemIndex == 0) {
            resetCrossfade()
        }
    }



    override fun onTracksChanged(tracks: GenericTracks) {
        Logger.d(TAG, "onTracksChanged: ${tracks.groups.size}")
    }

    override fun onCrossfadeStateChanged(isCrossfading: Boolean) {
        _controlState.update {
            it.copy(isCrossfading = isCrossfading)
        }
        if (!isCrossfading) {
            mayBeNormalizeVolume()
            if (player.isPlaying) {
                sendOpenEqualizerIntent()
            }
            coroutineScope.launch { trimRadioHistoryIfNeeded() }
        }
    }

    override fun onPlayerError(error: PlayerError) {
        Logger.e("Player Error", "onPlayerError (${error.errorCode} ${error.errorCodeName}): ${error.message}")
        val isNetworkError = error.errorCode in setOf(
            PlayerConstants.ERROR_CODE_TIMEOUT,
            PlayerConstants.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlayerConstants.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
        )
        val isBadUrl = error.errorCode == PlayerConstants.ERROR_CODE_IO_BAD_HTTP_STATUS

        val currentId = _nowPlaying.value?.mediaId
        if (networkRetryMediaId != currentId) {
            networkRetryMediaId = currentId
            networkRetryCount = 0
        }

        val showErrorToast = {
            if (isAppInForeground()) {
                showToast(ToastType.PlayerError(error.errorCodeName))
            } else {
                Logger.w("Player Error", "App is not in foreground, skipping toast")
            }
        }

        when {
            isNetworkError -> {
                if (networkRetryCount < MAX_NETWORK_RETRIES) {
                    val attempt = networkRetryCount++
                    val delayMs = 1_000L shl attempt
                    if (attempt == 0) {
                        showErrorToast()
                    }
                    networkRetryJob?.cancel()
                    networkRetryJob =
                        coroutineScope.launch {
                            delay(delayMs)
                            Logger.w("Player Error", "Retrying network error (attempt ${attempt + 1}/$MAX_NETWORK_RETRIES)")
                            player.prepare()
                        }
                } else {
                    Logger.e("Player Error", "Exhausted $MAX_NETWORK_RETRIES network retries for $currentId")
                    showErrorToast()
                    player.pause()
                    pushPlayerError(error)
                }
            }
            isBadUrl -> {
                showErrorToast()
                // Bad URL/403 -> stale format -> skip to next track
                if (player.hasNextMediaItem()) {
                    player.seekToNext()
                } else {
                    player.pause()
                    pushPlayerError(error)
                }
            }
            else -> {
                showErrorToast()
                // Other player errors: if there is a next track in queue, skip to it so playback continues!
                if (player.hasNextMediaItem()) {
                    Logger.w("Player Error", "Current track unplayable (${error.errorCode}), skipping to next track")
                    player.seekToNext()
                } else {
                    pushPlayerError(error)
                    player.pause()
                }
            }
        }
    }

    override fun shouldOpenOrCloseEqualizerIntent(shouldOpen: Boolean) {
        if (shouldOpen) sendOpenEqualizerIntent() else sendCloseEqualizerIntent()
    }

    override fun onShuffleModeEnabledChanged(
        shuffleModeEnabled: Boolean,
        list: List<GenericMediaItem>,
    ) {
        when (shuffleModeEnabled) {
            true -> {
                _controlState.value = _controlState.value.copy(isShuffle = true)
            }

            false -> {
                _controlState.value = _controlState.value.copy(isShuffle = false)
            }
        }
        reorderShuffledQueue(list)
        updateNextPreviousTrackAvailability()
        mayBeSavePlaybackState()
    }

    override fun onRepeatModeChanged(repeatMode: Int) {
        mayBeSavePlaybackState()
        updateNextPreviousTrackAvailability()
        when (repeatMode) {
            PlayerConstants.REPEAT_MODE_OFF ->
                _controlState.value =
                    _controlState.value.copy(repeatState = RepeatState.None)

            PlayerConstants.REPEAT_MODE_ONE ->
                _controlState.value =
                    _controlState.value.copy(repeatState = RepeatState.One)

            PlayerConstants.REPEAT_MODE_ALL ->
                _controlState.value =
                    _controlState.value.copy(repeatState = RepeatState.All)
        }
    }

    override fun onIsLoadingChanged(isLoading: Boolean) {
        if (isLoading) {
            startBufferedUpdate()
            if (player.bufferedPosition > player.currentPosition) {
                _simpleMediaState.value = SimpleMediaState.Ready(player.duration)
            } else {
                _simpleMediaState.value = SimpleMediaState.Loading(player.bufferedPercentage, player.duration)
            }
        } else {
            stopBufferedUpdate()
            _simpleMediaState.value = SimpleMediaState.Ready(player.duration)
        }
    }

    private val radioTrimInFlight = AtomicBoolean(false)

    private fun trimRadioHistoryIfNeeded() {
        if (radioTrimInFlight.get()) return
        val data = queueData.value.data
        if (!RadioQueueTrim.appliesTo(data.playlistType, data.playlistId)) return
        if (player.shuffleModeEnabled) return
        val listTracks = data.listTracks
        val playerItems = player.getCurrentMediaTimeLine()
        if (playerItems.size != listTracks.size) return
        val drop = RadioQueueTrim.countToDropFromFront(player.currentMediaItemIndex, listTracks.size)
        if (drop <= 0) return
        if (playerItems.take(drop).map { it.mediaId } != listTracks.take(drop).map { it.videoId }) return
        if (!radioTrimInFlight.compareAndSet(false, true)) return
        Logger.d(TAG, "Radio trim requested: dropping $drop of ${listTracks.size}")
        player.removeMediaItems(0, drop) { removedIds -> onRadioHistoryRemoved(removedIds) }
    }

    private fun onRadioHistoryRemoved(removedIds: List<String>) {
        radioTrimInFlight.set(false)
        if (removedIds.isEmpty()) return
        var cut = false
        _queueData.update { state ->
            val remaining = RadioQueueTrim.afterFrontRemoved(state.data.listTracks, removedIds) { it.videoId }
            cut = remaining != null
            if (remaining == null) state else state.copy(data = state.data.copy(listTracks = remaining))
        }
        if (cut) {
            Logger.d(TAG, "Trimmed radio history: dropped ${removedIds.size}")
        } else {
            Logger.e(TAG, "Radio trim: the ${removedIds.size} tracks the player dropped no longer lead the queue")
        }
    }

    override fun onTimelineChanged(
        list: List<GenericMediaItem>,
        reason: String,
    ) {
        super.onTimelineChanged(list, reason)
        Logger.d(TAG, "onTimelineChanged: Reason: $reason, Items: ${list.size}")
        reorderShuffledQueue(list)
    }

    private fun reorderShuffledQueue(list: List<GenericMediaItem>) {
        val listTrack = queueData.value.data.listTracks
        if (list.isEmpty()) {
            run {
                Logger.d(TAG, "Reordering shuffled queue: empty list")
                return
            }
        }
        list
            .mapNotNull {
                listTrack.firstOrNull { track -> track.videoId == it.mediaId }
            }.let { sorted ->
                if (sorted.size != listTrack.size) return
                Logger.d(TAG, "Reordering shuffled queue: ${sorted.map { it.title }}")
                _queueData.update {
                    it.copy(
                        data =
                            it.data.copy(
                                listTracks = sorted,
                            ),
                    )
                }
            }
    }
}

private fun isAppInForeground(): Boolean {
    val appProcessInfo = RunningAppProcessInfo()
    ActivityManager.getMyMemoryState(appProcessInfo)
    return appProcessInfo.importance == RunningAppProcessInfo.IMPORTANCE_FOREGROUND
}

