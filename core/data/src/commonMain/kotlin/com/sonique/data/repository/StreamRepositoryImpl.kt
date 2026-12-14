package com.sonique.data.repository

import com.sonique.common.ITAG
import com.sonique.common.MERGING_DATA_TYPE
import com.sonique.common.QUALITY
import com.sonique.common.VIDEO_QUALITY
import com.sonique.data.db.LocalDataSource
import com.sonique.data.mapping.toSponsorSkipSegments
import com.sonique.data.mapping.toTrack
import com.sonique.domain.data.entities.NewFormatEntity
import com.sonique.domain.data.model.browse.album.Track
import com.sonique.domain.data.model.mediaService.SponsorSkipSegments
import com.sonique.domain.data.player.LiveStreamRegistry
import com.sonique.domain.extension.isBefore
import com.sonique.domain.extension.now
import com.sonique.domain.extension.plusSeconds
import com.sonique.domain.manager.DataStoreManager
import com.sonique.domain.repository.StreamRepository
import com.sonique.domain.repository.buildPlaybackUrl
import com.sonique.domain.utils.Resource
import com.sonique.kotlinytmusicscraper.YouTube
import com.sonique.kotlinytmusicscraper.models.MediaType
import com.sonique.kotlinytmusicscraper.models.response.PlayerResponse
import com.sonique.logger.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class StreamRepositoryImpl(
    private val localDataSource: LocalDataSource,
    private val youTube: YouTube,
) : StreamRepository {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    override suspend fun insertNewFormat(newFormat: NewFormatEntity) =
        withContext(Dispatchers.IO) {
            localDataSource.insertNewFormat(newFormat)
        }

    override fun getNewFormat(videoId: String): Flow<NewFormatEntity?> = flow { emit(localDataSource.getNewFormat(videoId)) }.flowOn(Dispatchers.IO)

    override suspend fun getFormatFlow(videoId: String) = localDataSource.getNewFormatAsFlow(videoId)

    override fun getExtractSource(videoId: String): String? = youTube.getExtractSource(videoId)

    override suspend fun updateFormat(videoId: String) {
        localDataSource.getNewFormat(videoId)?.let { oldFormat ->
            Logger.w("Stream", "oldFormatExpired: ${oldFormat.expiredTime}")
            Logger.w("Stream", "now: ${now()}")
            Logger.w("Stream", "isExpired: ${oldFormat.expiredTime.isBefore(now())}")
            if (oldFormat.expiredTime.isBefore(now())) {
                youTube
                    .player(videoId)
                    .onSuccess { triple ->
                        val response = triple.second
                        localDataSource.updateNewFormat(
                            oldFormat.copy(
                                expiredTime = now().plusSeconds(response.streamingData?.expiresInSeconds?.toLong() ?: 0L),
                                playbackTrackingVideostatsPlaybackUrl =
                                    response.playbackTracking?.videostatsPlaybackUrl?.baseUrl?.replace(
                                        "https://s.youtube.com",
                                        "https://music.youtube.com",
                                    ),
                                playbackTrackingAtrUrl =
                                    response.playbackTracking?.atrUrl?.baseUrl?.replace(
                                        "https://s.youtube.com",
                                        "https://music.youtube.com",
                                    ),
                                playbackTrackingVideostatsWatchtimeUrl =
                                    response.playbackTracking?.videostatsWatchtimeUrl?.baseUrl?.replace(
                                        "https://s.youtube.com",
                                        "https://music.youtube.com",
                                    ),
                                cpn = triple.first,
                            ),
                        )
                        Logger.w("UpdateFormat", "Updated format for $videoId")
                    }.onFailure { throwable ->
                        Logger.e("UpdateFormat", "Error: ${throwable.message}")
                    }
            }
        }
    }

    override fun getStream(
        dataStoreManager: DataStoreManager,
        videoId: String,
        isDownloading: Boolean,
        isVideo: Boolean,
        muxed: Boolean,
    ): Flow<String?> =
        flow {
            val itag =
                if (isDownloading) {
                    QUALITY.itagOf(dataStoreManager.downloadQuality.first())
                } else {
                    QUALITY.itagOf(dataStoreManager.quality.first())
                }
            val videoItag =
                if (!muxed) {
                    VIDEO_QUALITY.itags.getOrNull(
                        VIDEO_QUALITY.items.indexOf(
                            if (isDownloading) {
                                dataStoreManager.videoDownloadQuality.first()
                            } else {
                                dataStoreManager.videoQuality.first()
                            },
                        ),
                    ) ?: ITAG.VIDEO_360P
                } else {
                    ITAG.MUXED_360P
                }
            // 134, 136, 137
            youTube
                .player(
                    videoId,
                    noLogIn = muxed,
                    preferredAudioLanguage = dataStoreManager.preferredAudioLanguage.first(),
                )
                .onSuccess { data ->
                    val response = data.second
                    val isLive = response.videoDetails?.isLive == true
                    LiveStreamRegistry.recordLiveStatus(videoId, isLive)
                    if (isLive && isDownloading) {
                        Logger.i("Stream", "$videoId: live stream, refusing download")
                        return@onSuccess
                    }
                    if (isLive) {
                        val liveHlsUrl = response.streamingData?.hlsManifestUrl
                        Logger.i("Stream", "$videoId: live stream, HLS URL ${if (liveHlsUrl == null) "missing" else "found"}")
                        emit(liveHlsUrl)
                        return@onSuccess
                    }
                    Logger.d(
                        "Stream",
                        "itag $itag" +
                            response.streamingData
                                ?.adaptiveFormats
                                ?.map { it.itag }
                                .toString(),
                    )
                    val formatList = mutableListOf<PlayerResponse.StreamingData.Format>()
                    formatList.addAll(
                        response.streamingData?.formats?.filter { it.url.isNullOrEmpty().not() } ?: emptyList(),
                    )
                    formatList.addAll(
                        response.streamingData?.adaptiveFormats?.filter { it.url.isNullOrEmpty().not() }
                            ?: emptyList(),
                    )
                    val videoFormat = selectVideoFormat(formatList, videoItag)
                    val audioFormat = selectAudioFormat(formatList, itag)
                    var format =
                        if (isVideo) {
                            videoFormat
                        } else {
                            audioFormat
                        } ?: selectFallbackFormat(formatList, isVideo)
                    if (muxed) {
                        format = formatList
                            .filter {
                                val url = it.url
                                url != null && youTube.isManifestUrl(url)
                            }.maxByOrNull { it.width ?: 0 } ?: formatList.find { it.itag == videoItag }
                    }
                    Logger.i(
                        "Stream",
                        "$videoId: ${data.third}, itag ${format?.itag} ${format?.mimeType?.substringBefore(';')}" +
                            (if (muxed) ", HLS" else "") +
                            ", expires in ${response.streamingData?.expiresInSeconds}s",
                    )
                    val durationSecond = response.videoDetails?.lengthSeconds?.toIntOrNull()
                    val targetVideoId = if (VIDEO_QUALITY.itags.contains(format?.itag)) "${MERGING_DATA_TYPE.VIDEO}$videoId" else videoId
                    val stored = if (isVideo) null else localDataSource.getNewFormat(targetVideoId)
                    insertNewFormat(
                        NewFormatEntity(
                            videoId = targetVideoId,
                            itag = format?.itag ?: itag ?: ITAG.AUDIO_AAC_HIGH,
                            mimeType =
                                Regex("""([^;]+);\s*codecs=["']([^"']+)["']""")
                                    .find(
                                        format?.mimeType ?: "",
                                    )?.groupValues
                                    ?.getOrNull(1) ?: format?.mimeType ?: "",
                            codecs =
                                Regex("""([^;]+);\s*codecs=["']([^"']+)["']""")
                                    .find(
                                        format?.mimeType ?: "",
                                    )?.groupValues
                                    ?.getOrNull(2) ?: format?.mimeType ?: "",
                            bitrate = format?.bitrate,
                            sampleRate = format?.audioSampleRate,
                            contentLength = format?.contentLength,
                            loudnessDb =
                                response.playerConfig
                                    ?.audioConfig
                                    ?.loudnessDb
                                    ?.toFloat(),
                            lengthSeconds = response.videoDetails?.lengthSeconds?.toInt(),
                            playbackTrackingVideostatsPlaybackUrl =
                                response.playbackTracking?.videostatsPlaybackUrl?.baseUrl?.replace(
                                    "https://s.youtube.com",
                                    "https://music.youtube.com",
                                ),
                            playbackTrackingAtrUrl =
                                response.playbackTracking?.atrUrl?.baseUrl?.replace(
                                    "https://s.youtube.com",
                                    "https://music.youtube.com",
                                ),
                            playbackTrackingVideostatsWatchtimeUrl =
                                response.playbackTracking?.videostatsWatchtimeUrl?.baseUrl?.replace(
                                    "https://s.youtube.com",
                                    "https://music.youtube.com",
                                ),
                            cpn = data.first,
                            expiredTime = now().plusSeconds(response.streamingData?.expiresInSeconds?.toLong() ?: 0L),
                            audioUrl = if (muxed) response.streamingData?.hlsManifestUrl else format?.url,
                            videoUrl = if (muxed) response.streamingData?.hlsManifestUrl else videoFormat?.url,
                            bpm = stored?.bpm,
                            musicKey = stored?.musicKey,
                            keyScale = stored?.keyScale,
                        ),
                    )

                    // Emit URL immediately so ExoPlayer starts buffering without waiting for AutoMix metadata
                    emit(
                        if (muxed) {
                            response.streamingData?.hlsManifestUrl
                        } else {
                            format?.url?.let { url ->
                                buildPlaybackUrl(url, data.first, youTube.isManifestUrl(url))
                            }
                        },
                    )

                    // Fetch AutoMix metadata in the background only when Auto crossfade is active and not yet cached
                    val autoMixOn =
                        dataStoreManager.crossfadeEnabled.first() == DataStoreManager.TRUE &&
                            dataStoreManager.crossfadeDuration.first() == DataStoreManager.CROSSFADE_DURATION_AUTO
                    if (stored?.bpm == null && autoMixOn && !isVideo && durationSecond != null && data.third == MediaType.Song) {
                        val title = response.videoDetails?.title ?: ""
                        val author = response.videoDetails?.author ?: ""
                        val q =
                            "$title $author"
                                .replace(
                                    Regex("\\((feat\\.|ft.|cùng với|con|mukana|com|avec|合作音乐人: ) "),
                                    " ",
                                ).replace(
                                    Regex("( và | & | и | e | und |, |和| dan)"),
                                    " ",
                                ).replace("  ", " ")
                                .replace(Regex("([()])"), "")
                                .replace(".", " ")
                                .replace("  ", " ")
                        scope.launch {
                            runCatching {
                                Logger.d("Stream", "Search Tidal metadata in background for: $q")
                                youTube
                                    .searchTidalMetadata(q, durationSecond)
                                    .onSuccess { metadata ->
                                        Logger.d("Stream", "Tidal metadata background result: $metadata")
                                        localDataSource.getNewFormat(targetVideoId)?.let { currentFormat ->
                                            localDataSource.updateNewFormat(
                                                currentFormat.copy(
                                                    bpm = metadata.bpm,
                                                    musicKey = metadata.musicKey,
                                                    keyScale = metadata.keyScale,
                                                ),
                                            )
                                        }
                                    }.onFailure {
                                        Logger.w("Stream", "Tidal metadata error: ${it.message}")
                                    }
                            }
                        }
                    }
                }.onFailure {
                    Logger.e("Stream", "Error resolving stream for $videoId: ${it.message}", it)
                    emit(null)
                }
        }.flowOn(Dispatchers.IO)

    override fun initPlayback(
        playback: String,
        atr: String,
        watchTime: String,
        cpn: String,
        playlistId: String?,
    ): Flow<Pair<Int, Float>> =
        flow {
            youTube
                .initPlayback(playback, atr, watchTime, cpn, playlistId)
                .onSuccess { response ->
                    emit(response)
                }.onFailure {
                    Logger.e("InitPlayback", "Error: ${it::class.simpleName}")
                    emit(Pair(0, 0f))
                }
        }.flowOn(Dispatchers.IO)

    override fun updateWatchTimeFull(
        watchTime: String,
        cpn: String,
        playlistId: String?,
    ): Flow<Int> =
        flow {
            runCatching {
                youTube
                    .updateWatchTimeFull(watchTime, cpn, playlistId)
                    .onSuccess { response ->
                        emit(response)
                    }.onFailure {
                        com.sonique.logger.Logger.e("StreamRepositoryImpl", "Operation failed", it)
                        emit(0)
                    }
            }
        }.flowOn(Dispatchers.IO)

    override fun updateWatchTime(
        playbackTrackingVideostatsWatchtimeUrl: String,
        watchTimeList: ArrayList<Float>,
        cpn: String,
        playlistId: String?,
    ): Flow<Int> =
        flow {
            runCatching {
                youTube
                    .updateWatchTime(
                        playbackTrackingVideostatsWatchtimeUrl,
                        watchTimeList,
                        cpn,
                        playlistId,
                    ).onSuccess { response ->
                        emit(response)
                    }.onFailure {
                        com.sonique.logger.Logger.e("StreamRepositoryImpl", "Operation failed", it)
                        emit(0)
                    }
            }
        }.flowOn(Dispatchers.IO)

    override fun getSkipSegments(videoId: String): Flow<Resource<List<SponsorSkipSegments>>> =
        flow {
            youTube
                .getSkipSegments(videoId)
                .onSuccess { data ->
                    emit(Resource.Success(data.map { it.toSponsorSkipSegments() }))
                }.onFailure {
                    emit(Resource.Error(it.message ?: "Unknown error"))
                }
        }.flowOn(Dispatchers.IO)

    override fun getFullMetadata(videoId: String): Flow<Resource<Track>> =
        flow {
            Logger.w("getFullMetadata", "videoId: $videoId")
            youTube
                .getFullMetadata(videoId)
                .onSuccess {
                    emit(Resource.Success(it.toTrack()))
                }.onFailure {
                    Logger.e("getFullMetadata", "Error: ${it::class.simpleName}")
                    emit(Resource.Error(it.message ?: "Unknown error"))
                }
        }.flowOn(Dispatchers.IO)

    override fun is403Url(url: String) = flow { emit(youTube.is403Url(url)) }.flowOn(Dispatchers.IO)

    override suspend fun invalidateFormat(videoId: String) {
        withContext(Dispatchers.IO) {
            localDataSource.getNewFormat(videoId)?.let { format ->
                Logger.d("Stream", "Invalidating cached format for $videoId")
                localDataSource.updateNewFormat(
                    format.copy(expiredTime = now().plusSeconds(-1)),
                )
            }
        }
    }
}

internal fun selectVideoFormat(
    formatList: List<PlayerResponse.StreamingData.Format>,
    preferredVideoItag: Int?,
): PlayerResponse.StreamingData.Format? {
    val candidates = formatList.filter { !it.url.isNullOrEmpty() && !it.isAudio }
    return candidates.find { it.itag == preferredVideoItag }
        ?: candidates.find { it.itag == ITAG.VIDEO_720P }
        ?: candidates.find { it.itag == ITAG.VIDEO_360P }
        ?: candidates.maxByOrNull { it.bitrate }
}

internal fun selectAudioFormat(
    formatList: List<PlayerResponse.StreamingData.Format>,
    preferredAudioItag: Int?,
): PlayerResponse.StreamingData.Format? {
    val audioCandidates = formatList.filter { !it.url.isNullOrEmpty() && it.isAudio }
    if (audioCandidates.isEmpty()) return null

    val audioTwinItag = ITAG.highQualityTwinOf(preferredAudioItag)
    return audioCandidates.find { it.itag == preferredAudioItag }
        ?: audioTwinItag?.let { twin -> audioCandidates.find { it.itag == twin } }
        ?: audioCandidates.maxByOrNull { it.bitrate }
}

internal fun selectFallbackFormat(
    formatList: List<PlayerResponse.StreamingData.Format>,
    isVideo: Boolean,
): PlayerResponse.StreamingData.Format? {
    val validFormats = formatList.filter { !it.url.isNullOrEmpty() }
    if (!isVideo) {
        // Never pick video-only streams when playing audio; only fall back to muxed streams if all
        // audio-only formats are missing.
        val audioOnly = validFormats.filter { it.isAudio }.maxByOrNull { it.bitrate }
        if (audioOnly != null) return audioOnly
        return validFormats.firstOrNull { it.itag == ITAG.MUXED_360P || it.itag == 22 }
    }
    return validFormats.lastOrNull()
}
