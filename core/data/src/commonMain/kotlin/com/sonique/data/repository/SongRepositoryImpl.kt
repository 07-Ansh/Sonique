package com.sonique.data.repository

import com.sonique.common.MERGING_DATA_TYPE
import com.sonique.common.QUALITY
import com.sonique.data.db.LocalDataSource
import com.sonique.data.extension.getFullDataFromDB
import com.sonique.data.mapping.toListTrack
import com.sonique.data.mapping.toSongItemForDownload
import com.sonique.data.mapping.toWatchEndpoint
import com.sonique.domain.data.entities.DownloadState
import com.sonique.domain.data.entities.QueueEntity
import com.sonique.domain.data.entities.SongEntity
import com.sonique.domain.data.entities.SongInfoEntity
import com.sonique.domain.data.model.browse.album.Track
import com.sonique.domain.data.model.download.DownloadProgress
import com.sonique.domain.data.model.streams.YouTubeWatchEndpoint
import com.sonique.domain.manager.DataStoreManager
import com.sonique.domain.mediaservice.handler.DownloadHandler
import com.sonique.domain.repository.SongRepository
import com.sonique.domain.utils.Resource
import com.sonique.domain.utils.toHighResThumbnailUrl
import com.sonique.kotlinytmusicscraper.YouTube
import com.sonique.kotlinytmusicscraper.models.SongItem
import com.sonique.kotlinytmusicscraper.models.WatchEndpoint
import com.sonique.kotlinytmusicscraper.models.response.LikeStatus
import com.sonique.kotlinytmusicscraper.pages.NextPage
import com.sonique.kotlinytmusicscraper.parser.getPlaylistContinuation
import com.sonique.logger.Logger
import org.koin.mp.KoinPlatform.getKoin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.lastOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDateTime

private const val TAG = "SongRepositoryImpl"

internal class SongRepositoryImpl(
    private val dataStoreManager: DataStoreManager,
    private val localDataSource: LocalDataSource,
    private val youTube: YouTube,
) : SongRepository {
    override fun getAllSongs(limit: Int): Flow<List<SongEntity>> =
        flow {
            emit(localDataSource.getAllSongs(limit))
        }.flowOn(Dispatchers.IO)

    override suspend fun setInLibrary(
        videoId: String,
        inLibrary: LocalDateTime,
    ) = withContext(Dispatchers.IO) { localDataSource.setInLibrary(videoId, inLibrary) }

    override fun getSongsByListVideoId(listVideoId: List<String>): Flow<List<SongEntity>> =
        flow {
            val songs = localDataSource.getSongByListVideoIdFull(listVideoId)
            val byId = songs.associateBy { it.videoId }
            emit(listVideoId.mapNotNull { byId[it] })
        }.flowOn(Dispatchers.IO)

    override fun getDownloadedSongs(): Flow<List<SongEntity>?> =
        flow {
            emit(
                getFullDataFromDB { limit, offset ->
                    localDataSource.getDownloadedSongs(limit, offset)
                },
            )
        }.flowOn(Dispatchers.IO)

    override fun getDownloadingSongs(): Flow<List<SongEntity>?> =
        flow {
            emit(
                getFullDataFromDB { limit, offset ->
                    localDataSource.getDownloadingSongs(limit, offset)
                },
            )
        }.flowOn(Dispatchers.IO)

    override fun getPreparingSongs(): Flow<List<SongEntity>> =
        flow {
            emit(
                getFullDataFromDB { limit, offset ->
                    localDataSource.getPreparingSongs(limit, offset)
                },
            )
        }.flowOn(Dispatchers.IO)

    override fun getDownloadedVideoIdListFromListVideoIdAsFlow(listVideoId: List<String>) =
        localDataSource.getDownloadedVideoIdListFromListVideoIdAsFlow(listVideoId)

    override fun getLikedSongs(): Flow<List<SongEntity>> =
        flow {
            emit(
                getFullDataFromDB { limit, offset ->
                    localDataSource.getLikedSongs(limit, offset)
                },
            )
        }.flowOn(Dispatchers.IO)

    override fun getCanvasSong(max: Int): Flow<List<SongEntity>> =
        flow {
            emit(localDataSource.getCanvasSong(max))
        }.flowOn(Dispatchers.IO)

    override fun getSongById(id: String): Flow<SongEntity?> =
        flow {
            emit(localDataSource.getSong(id))
        }.flowOn(Dispatchers.IO)

    override fun getSongAsFlow(id: String) = localDataSource.getSongAsFlow(id)

    override fun insertSong(songEntity: SongEntity): Flow<Long> = flow<Long> { emit(localDataSource.insertSong(songEntity)) }.flowOn(Dispatchers.IO)

    override fun updateThumbnailsSongEntity(
        thumbnail: String,
        videoId: String,
    ): Flow<Int> = flow { emit(localDataSource.updateThumbnailsSongEntity(thumbnail, videoId)) }.flowOn(Dispatchers.IO)

    override suspend fun updateListenCount(videoId: String) =
        withContext(Dispatchers.IO) {
            localDataSource.updateListenCount(videoId)
        }

    override suspend fun resetTotalPlayTime(videoId: String) =
        withContext(Dispatchers.IO) {
            localDataSource.resetTotalPlayTime(videoId)
        }

    override suspend fun updateLikeStatus(
        videoId: String,
        likeStatus: Int,
    ) = withContext(Dispatchers.Main) {
        localDataSource.updateLiked(likeStatus, videoId)
 
 
 
 
 
 
 
 
 
 
 
    }

    override fun updateSongInLibrary(
        inLibrary: LocalDateTime,
        videoId: String,
    ): Flow<Int> = flow { emit(localDataSource.updateSongInLibrary(inLibrary, videoId)) }

    override suspend fun updateDurationSeconds(
        durationSeconds: Int,
        videoId: String,
    ) = withContext(Dispatchers.Main) {
        localDataSource.updateDurationSeconds(
            durationSeconds,
            videoId,
        )
    }

    override fun getMostPlayedSongs(): Flow<List<SongEntity>> = localDataSource.getMostPlayedSongs()

    private val downloadHandler: DownloadHandler
        get() = getKoin().get()

    override suspend fun runSmartDownloads(count: Int): Int =
        withContext(Dispatchers.IO) {
            val mark = SongEntity.SMART_DOWNLOAD
            // Marks on songs that are no longer downloaded, or that the user now keeps, come off
            // first, so neither counts toward the limit nor gets removed below.
            localDataSource.clearCategoryFromNotDownloaded(mark)
            localDataSource.clearCategoryFromClaimed(mark)

            val topCandidates = localDataSource.getTopPlayedSongsForSmartDownloads(count * 2)
            val top = mutableListOf<SongEntity>()
            for (song in topCandidates) {
                if (top.size >= count) break
                // Downloaded or downloading without the mark: user downloaded it themselves
                if (song.downloadState != DownloadState.STATE_NOT_DOWNLOADED && song.category != mark) continue
                top += song
            }

            var queued = 0
            top.filter { it.downloadState == DownloadState.STATE_NOT_DOWNLOADED }.forEach { song ->
                if (localDataSource.updateSongCategory(mark, song.videoId) > 0) {
                    downloadHandler.downloadTrack(song.videoId, song.title, song.thumbnails.orEmpty())
                    queued++
                }
            }

            // FIFO: the oldest marked download goes first, but never one still in today's top list
            val keep = top.mapTo(HashSet()) { it.videoId }
            val marked = localDataSource.getSongsByCategory(mark)
            var removed = 0
            for (song in marked) {
                if (marked.size - removed <= count) break
                if (song.videoId in keep) continue
                localDataSource.updateSongCategory(null, song.videoId)
                downloadHandler.removeDownload(song.videoId)
                removed++
            }
            Logger.d(TAG, "Smart downloads: ${top.size} kept, $queued queued, $removed removed")
            queued
        }

    override suspend fun clearSmartDownloads() {
        withContext(Dispatchers.IO) {
            val mark = SongEntity.SMART_DOWNLOAD
            localDataSource.clearCategoryFromClaimed(mark)
            val marked = localDataSource.getSongsByCategory(mark)
            for (song in marked) {
                localDataSource.updateSongCategory(null, song.videoId)
                downloadHandler.removeDownload(song.videoId)
            }
            Logger.d(TAG, "Smart downloads cleared: ${marked.size} songs removed")
        }
    }

    override suspend fun updateDownloadState(
        videoId: String,
        downloadState: Int,
    ) = withContext(Dispatchers.Main) {
        localDataSource.updateDownloadState(
            downloadState,
            videoId,
        )
    }

    override suspend fun getRecentSong(
        limit: Int,
        offset: Int,
    ) = localDataSource.getRecentSongs(limit, offset)

    override suspend fun insertSongInfo(songInfo: SongInfoEntity) =
        withContext(Dispatchers.IO) {
            localDataSource.insertSongInfo(songInfo)
        }

    override suspend fun getSongInfoEntity(videoId: String): Flow<SongInfoEntity?> =
        flow { emit(localDataSource.getSongInfo(videoId)) }.flowOn(Dispatchers.Main)

    override suspend fun recoverQueue(temp: List<Track>) {
        val queueEntity = QueueEntity(listTrack = temp)
        withContext(Dispatchers.IO) { localDataSource.recoverQueue(queueEntity) }
    }

    override suspend fun removeQueue() {
        withContext(Dispatchers.IO) { localDataSource.deleteQueue() }
    }

    override suspend fun getSavedQueue(): Flow<List<QueueEntity>?> =
        flow {
            emit(localDataSource.getQueue())
        }.flowOn(Dispatchers.IO)

    override fun getContinueTrack(
        playlistId: String,
        continuation: String,
        fromPlaylist: Boolean,
    ): Flow<Pair<ArrayList<Track>?, String?>> =
        flow {
            runCatching {
                var newContinuation: String? = null
                Logger.d(TAG, "getContinueTrack -> playlistId: $playlistId")
                Logger.d(TAG, "getContinueTrack -> continuation: $continuation")
                if (!fromPlaylist) {
                    youTube
                        .next(
                            if (playlistId.startsWith("RRDAMVM")) {
                                WatchEndpoint(videoId = playlistId.removePrefix("RRDAMVM"))
                            } else {
                                WatchEndpoint(playlistId = playlistId)
                            },
                            continuation = continuation,
                        ).onSuccess { next ->
                            val data: ArrayList<SongItem> = arrayListOf()
                            data.addAll(next.items)
                            newContinuation = next.continuation
                            emit(Pair(data.toListTrack(), newContinuation))
                        }.onFailure { exception ->
                            com.sonique.logger.Logger.e("SongRepositoryImpl", "Operation failed", exception)
                            emit(Pair(null, null))
                        }
                } else {
                    youTube
                        .customQuery(
                            browseId = null,
                            continuation = continuation,
                            setLogin = true,
                        ).onSuccess { values ->
                            Logger.d(TAG, "getPlaylistData -> continue: $continuation")
                            Logger.d(TAG, "getPlaylistData -> values: ${values.onResponseReceivedActions}")
                            val dataMore: List<SongItem> =
                                values.onResponseReceivedActions
                                    ?.firstOrNull()
                                    ?.appendContinuationItemsAction
                                    ?.continuationItems
                                    ?.apply {
                                        Logger.w(TAG, "getContinueTrack -> dataMore: ${this.size}")
                                    }?.mapNotNull {
                                        NextPage.fromMusicResponsiveListItemRenderer(
                                            it.musicResponsiveListItemRenderer ?: return@mapNotNull null,
                                        )
                                    } ?: emptyList()
                            newContinuation =
                                values.getPlaylistContinuation()
                            emit(
                                Pair<ArrayList<Track>?, String?>(
                                    dataMore.toListTrack(),
                                    newContinuation,
                                ),
                            )
                        }.onFailure {
                            Logger.e(TAG, "getContinueTrack -> Error: ${it::class.simpleName}")
                            emit(Pair(null, null))
                        }
                }
            }
        }.flowOn(Dispatchers.IO)

    override fun getSongInfo(videoId: String): Flow<SongInfoEntity?> =
        flow {
            runCatching {
                val id =
                    if (videoId.contains(MERGING_DATA_TYPE.VIDEO)) {
                        videoId.removePrefix(MERGING_DATA_TYPE.VIDEO)
                    } else {
                        videoId
                    }
                youTube
                    .getSongInfo(id)
                    .onSuccess { songInfo ->
                        val song =
                            SongInfoEntity(
                                videoId = songInfo.videoId,
                                author = songInfo.author,
                                authorId = songInfo.authorId,
                                authorThumbnail = songInfo.authorThumbnail,
                                description = songInfo.description,
                                uploadDate = songInfo.uploadDate,
                                subscribers = songInfo.subscribers,
                                viewCount = songInfo.viewCount,
                                like = songInfo.like,
                                dislike = songInfo.dislike,
                            )
                        emit(song)
                        insertSongInfo(
                            song,
                        )
                    }.onFailure {
                        com.sonique.logger.Logger.e("SongRepositoryImpl", "Operation failed", it)
                        emit(getSongInfoEntity(videoId).lastOrNull())
                    }
            }
        }.flowOn(Dispatchers.IO)

    override suspend fun getLikeStatus(videoId: String): Flow<Boolean> =
        flow {
            val cleanId = videoId.removePrefix("Video")
            runCatching {
                youTube
                    .getLikedInfo(cleanId)
                    .onSuccess {
                        if (it == LikeStatus.LIKE) emit(true) else emit(false)
                    }.onFailure {
                        com.sonique.logger.Logger.e("SongRepositoryImpl", "Operation failed", it)
                        emit(false)
                    }
            }
        }

    override suspend fun addToYouTubeLiked(mediaId: String?): Flow<Int> =
        flow {
            if (mediaId != null) {
                val cleanId = mediaId.removePrefix("Video")
                runCatching {
                    youTube
                        .addToLiked(cleanId)
                        .onSuccess {
                            Logger.d(TAG, "Liked -> Success: $it")
                            emit(it)
                        }.onFailure {
                            com.sonique.logger.Logger.e("SongRepositoryImpl", "Operation failed", it)
                            emit(0)
                        }
                }
            }
        }.flowOn(Dispatchers.IO)

    override suspend fun removeFromYouTubeLiked(mediaId: String?): Flow<Int> =
        flow {
            if (mediaId != null) {
                val cleanId = mediaId.removePrefix("Video")
                runCatching {
                    youTube
                        .removeFromLiked(cleanId)
                        .onSuccess {
                            Logger.d(TAG, "Liked -> Success: $it")
                            emit(it)
                        }.onFailure {
                            com.sonique.logger.Logger.e("SongRepositoryImpl", "Operation failed", it)
                            emit(0)
                        }
                }
            }
        }.flowOn(Dispatchers.IO)

    override fun downloadToFile(
        track: Track,
        path: String,
        videoId: String,
        isVideo: Boolean,
    ): Flow<DownloadProgress> {
        val shouldYtdlp = runBlocking { dataStoreManager.quality.first() } == QUALITY.items.last().toString()
        return youTube
            .download(track.toSongItemForDownload(), path, videoId, isVideo, shouldYtdlp)
            .map {
                DownloadProgress(
                    audioDownloadProgress = it.audioDownloadProgress,
                    videoDownloadProgress = it.videoDownloadProgress,
                    downloadSpeed = it.downloadSpeed,
                    errorMessage = it.errorMessage,
                    isMerging = it.isMerging,
                    isError = it.isError,
                    isDone = it.isDone,
                )
            }
    }

    override fun getRelatedData(videoId: String): Flow<Resource<Pair<List<Track>, String?>>> =
        flow {
            runCatching {
                youTube
                    .next(WatchEndpoint(videoId = videoId))
                    .onSuccess { next ->
                        val data: ArrayList<SongItem> = arrayListOf()
                        data.addAll(next.items.filter { it.id != videoId }.toSet())
                        val nextContinuation = next.continuation
                        emit(Resource.Success<Pair<List<Track>, String?>>(Pair(data.toListTrack().toList(), nextContinuation)))
                    }.onFailure { exception ->
                        com.sonique.logger.Logger.e("SongRepositoryImpl", "Operation failed", exception)
                        emit(Resource.Error<Pair<List<Track>, String?>>(exception.message.toString()))
                    }
            }
        }.flowOn(Dispatchers.IO)

    override fun getRadioFromEndpoint(endpoint: YouTubeWatchEndpoint): Flow<Resource<Pair<List<Track>, String?>>> =
        flow {
            runCatching {
                youTube
                    .next(endpoint.toWatchEndpoint())
                    .onSuccess { next ->
                        emit(Resource.Success(Pair(next.items.toListTrack(), next.continuation)))
                    }.onFailure {
                        com.sonique.logger.Logger.e("SongRepositoryImpl", "Operation failed", it)
                        emit(Resource.Error(it.message ?: "Error"))
                    }
            }
        }

    override suspend fun resolveAudioTrackArtwork(
        videoId: String,
        title: String,
        artist: String?,
    ): String? = withContext(Dispatchers.IO) {
        try {
            val cleanVideoId = videoId.removePrefix("Video")

            // 1. Check local DB first
            val existingSong = localDataSource.getSong(cleanVideoId)
            val currentThumb = existingSong?.thumbnails
            if (!currentThumb.isNullOrBlank() && !com.sonique.domain.utils.isVideoThumbnailUrl(currentThumb)) {
                return@withContext currentThumb.toHighResThumbnailUrl(1200)
            }

            // 2. Parse video title and metadata
            val parsed = com.sonique.domain.utils.parseVideoSongMetadata(title, artist)

            // 3. Try prioritized search queries for YouTube Music (FILTER_SONG) to get official 1:1 album art
            for (query in parsed.searchQueries) {
                val searchResult = youTube.search(
                    query = query,
                    filter = YouTube.SearchFilter.FILTER_SONG,
                ).getOrNull()

                val candidateSongs = searchResult?.items?.filterIsInstance<SongItem>()?.filter { item ->
                    !item.thumbnail.isNullOrBlank() &&
                        !com.sonique.domain.utils.isVideoThumbnailUrl(item.thumbnail) &&
                        com.sonique.domain.utils.isSongMatch(
                            videoTitle = title,
                            videoArtist = artist,
                            candidateTitle = item.title,
                            candidateArtists = item.artists?.map { it.name },
                        )
                }

                if (!candidateSongs.isNullOrEmpty()) {
                    val bestMatch = candidateSongs.maxByOrNull { item ->
                        com.sonique.domain.utils.scoreSongCandidate(
                            candidateTitle = item.title,
                            candidateArtists = item.artists?.map { it.name },
                            parsed = parsed,
                            fullVideoTitle = title,
                            videoArtist = artist,
                        )
                    }

                    if (bestMatch != null) {
                        val highResArt = bestMatch.thumbnail.toHighResThumbnailUrl(1200)
                        Logger.d(TAG, "Resolved verified audio artwork for video $cleanVideoId ('$title' -> '${bestMatch.title}') using query '$query' -> $highResArt")
                        localDataSource.updateThumbnailsSongEntity(highResArt, cleanVideoId)
                        return@withContext highResArt
                    }
                }
            }

            Logger.d(TAG, "No verified audio match found for video $cleanVideoId ('$title'). Preserving original video thumbnail.")
        } catch (e: Exception) {
            Logger.e(TAG, "Failed to resolve audio artwork for $videoId: ${e::class.simpleName}")
        }
        null
    }
}

