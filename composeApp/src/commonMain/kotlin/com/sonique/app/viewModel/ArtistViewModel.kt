package com.sonique.app.viewModel

import androidx.lifecycle.viewModelScope
import com.sonique.common.Config
import com.sonique.domain.data.entities.ArtistEntity
import com.sonique.domain.data.entities.SongEntity
import com.sonique.domain.data.model.browse.album.Track
import com.sonique.domain.data.model.browse.artist.Albums
import com.sonique.domain.data.model.browse.artist.ArtistBrowse
import com.sonique.domain.data.model.browse.artist.Related
import com.sonique.domain.data.model.browse.artist.ResultPlaylist
import com.sonique.domain.data.model.browse.artist.Singles
import com.sonique.domain.data.model.streams.YouTubeWatchEndpoint
import com.sonique.domain.extension.now
import com.sonique.domain.mediaservice.handler.PlaylistType
import com.sonique.domain.mediaservice.handler.QueueData
import com.sonique.domain.repository.ArtistRepository
import com.sonique.domain.repository.SongRepository
import com.sonique.domain.utils.Resource
import com.sonique.domain.utils.toTrack
import com.sonique.app.extension.toArtistScreenData
import com.sonique.app.viewModel.ArtistScreenState.Error
import com.sonique.app.viewModel.ArtistScreenState.Loading
import com.sonique.app.viewModel.ArtistScreenState.Success
import com.sonique.app.viewModel.base.BaseViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import sonique.composeapp.generated.resources.Res
import sonique.composeapp.generated.resources.liked_songs
import sonique.composeapp.generated.resources.radio
import sonique.composeapp.generated.resources.shuffle

class ArtistViewModel(
    private val artistRepository: ArtistRepository,
    private val songRepository: SongRepository,
) : BaseViewModel() {
     
    private var _canvasUrl: MutableStateFlow<Pair<String, SongEntity>?> = MutableStateFlow(null)
    var canvasUrl: StateFlow<Pair<String, SongEntity>?> = _canvasUrl

    private var _followed: MutableStateFlow<Boolean> = MutableStateFlow(false)
    var followed: StateFlow<Boolean> = _followed

    private val _artistScreenState: MutableStateFlow<ArtistScreenState> = MutableStateFlow(Loading)
    val artistScreenState: StateFlow<ArtistScreenState> = _artistScreenState

    private var currentChannelId: String? = null
    private var currentArtistTitle: String? = null
    private var allLikedSongs: List<SongEntity> = emptyList()

    private val _likedSongs: MutableStateFlow<List<SongEntity>> = MutableStateFlow(emptyList())
    val likedSongs: StateFlow<List<SongEntity>> = _likedSongs

    init {
        viewModelScope.launch {
            songRepository.getLikedSongs().collect { songs ->
                allLikedSongs = songs
                filterLikedSongs()
            }
        }
    }

    private fun filterLikedSongs() {
        val chId = currentChannelId
        val title = currentArtistTitle
        if (chId == null && title == null) {
            _likedSongs.value = emptyList()
            return
        }
        _likedSongs.value = allLikedSongs.filter { song ->
            val matchId = chId != null && song.artistId?.contains(chId) == true
            val matchName = title != null && song.artistName?.any {
                it.equals(title, ignoreCase = true)
            } == true
            matchId || matchName
        }
    }

    fun browseArtist(channelId: String) {
        _artistScreenState.value = Loading
        _canvasUrl.value = null
        _followed.value = false
        currentChannelId = channelId
        currentArtistTitle = null
        filterLikedSongs()
        viewModelScope.launch {
            artistRepository.getArtistData(channelId).collect { browse ->
                val data = browse.data
                when (browse) {
                    is Resource.Success if (data != null) -> {
                        currentArtistTitle = data.name
                        filterLikedSongs()
                        data.channelId?.let { channelId ->
                            insertArtist(
                                ArtistEntity(
                                    channelId,
                                    data.name,
                                    data.thumbnails
                                        ?.lastOrNull()
                                        ?.url,
                                ),
                            )
                        }
                        _artistScreenState.value =
                            Success(data.toArtistScreenData())
                        data.songs?.results?.forEach { song ->
                            songRepository.getSongById(song.videoId).firstOrNull()?.let { entity ->
                                val canvasUrl = entity.canvasUrl
                                if (canvasUrl != null) {
                                    _canvasUrl.value = Pair(canvasUrl, entity)
                                    log("CanvasUrl: $canvasUrl")
                                    return@forEach
                                }
                            }
                        }
                    }

                    is Resource.Error ->
                        _artistScreenState.value = Error(browse.message ?: "Error")

                    else -> {
                        _artistScreenState.value = Error("Error")
                    }
                }
            }
        }
    }

    fun insertArtist(artist: ArtistEntity) {
        viewModelScope.launch {
            artistRepository.insertArtist(artist)
            artistRepository.updateArtistInLibrary(now(), artist.channelId)
            delay(100)
            artistRepository.getArtistById(artist.channelId).collect { artistEntity ->
                artistEntity?.let {
                    artist.thumbnails?.let { thumb ->
                        artistRepository.updateArtistImage(it.channelId, thumb)
                    }
                    _followed.value = it.followed
                    log("insertArtist: ${it.followed}")
                }
            }
        }
    }

    fun updateFollowed(
        followed: Int,
        channelId: String,
    ) {
        viewModelScope.launch {
            _followed.value = (followed == 1)
            artistRepository.updateFollowedStatus(channelId, followed)
            log("updateFollowed: ${_followed.value}")
        }
    }

    fun onRadioClick(endpoint: YouTubeWatchEndpoint) {
        viewModelScope.launch {
            songRepository.getRadioFromEndpoint(endpoint).collectLatest { res ->
                val data = res.data
                when (res) {
                    is Resource.Success if data != null && data.first.isNotEmpty() -> {
                        setQueueData(
                            QueueData.Data(
                                listTracks = data.first,
                                firstPlayedTrack = data.first.first(),
                                playlistId = endpoint.playlistId,
                                playlistName = "\"${artistScreenState.value.data.title}\" ${getString(Res.string.radio)}",
                                playlistType = PlaylistType.RADIO,
                                continuation = data.second,
                            ),
                        )
                        loadMediaItem(
                            data.first.first(),
                            Config.PLAYLIST_CLICK,
                            0,
                        )
                    }

                    else -> {
                        makeToast(res.message)
                    }
                }
            }
        }
    }

    fun onShuffleClick(endpoint: YouTubeWatchEndpoint) {
        viewModelScope.launch {
            songRepository.getRadioFromEndpoint(endpoint).collectLatest { res ->
                val data = res.data
                when (res) {
                    is Resource.Success if data != null && data.first.isNotEmpty() -> {
                        setQueueData(
                            QueueData.Data(
                                listTracks = data.first,
                                firstPlayedTrack = data.first.first(),
                                playlistId = endpoint.playlistId,
                                playlistName = "\"${artistScreenState.value.data.title}\" ${getString(Res.string.shuffle)}",
                                playlistType = PlaylistType.RADIO,
                                continuation = data.second,
                            ),
                        )
                        loadMediaItem(
                            data.first.first(),
                            Config.PLAYLIST_CLICK,
                            0,
                        )
                    }

                    else -> {
                        makeToast(res.message)
                    }
                }
            }
        }
    }

    fun playLikedSongs(startIndex: Int = 0) {
        val songs = _likedSongs.value
        if (songs.isEmpty() || startIndex !in songs.indices) return
        viewModelScope.launch {
            val artistName = currentArtistTitle ?: (artistScreenState.value as? Success)?.data?.title.orEmpty()
            val tracks = songs.map { it.toTrack() }
            val targetTrack = tracks[startIndex]
            val likedSongsTitle = getString(Res.string.liked_songs)
            val playlistTitle = if (artistName.isNotBlank()) "$artistName - $likedSongsTitle" else likedSongsTitle
            setQueueData(
                QueueData.Data(
                    listTracks = ArrayList(tracks),
                    firstPlayedTrack = targetTrack,
                    playlistId = "LIKED_ARTIST_${currentChannelId ?: artistName}",
                    playlistName = playlistTitle,
                    playlistType = PlaylistType.PLAYLIST,
                    continuation = null,
                ),
            )
            loadMediaItem(targetTrack, Config.PLAYLIST_CLICK, startIndex)
        }
    }

    fun shuffleLikedSongs() {
        val songs = _likedSongs.value
        if (songs.isEmpty()) return
        viewModelScope.launch {
            val artistName = currentArtistTitle ?: (artistScreenState.value as? Success)?.data?.title.orEmpty()
            val shuffledTracks = songs.shuffled().map { it.toTrack() }
            val targetTrack = shuffledTracks.first()
            val likedSongsTitle = getString(Res.string.liked_songs)
            val playlistTitle = if (artistName.isNotBlank()) "$artistName - $likedSongsTitle" else likedSongsTitle
            setQueueData(
                QueueData.Data(
                    listTracks = ArrayList(shuffledTracks),
                    firstPlayedTrack = targetTrack,
                    playlistId = "LIKED_ARTIST_SHUFFLE_${currentChannelId ?: artistName}",
                    playlistName = playlistTitle,
                    playlistType = PlaylistType.PLAYLIST,
                    continuation = null,
                ),
            )
            loadMediaItem(targetTrack, Config.PLAYLIST_CLICK, 0)
        }
    }
}

data class ArtistScreenData(
    val title: String? = null,
    val imageUrl: String? = null,
    val subscribers: String? = null,
    val playCount: String? = null,
    val isChannel: Boolean = false,
    val channelId: String? = null,
    val radioParam: YouTubeWatchEndpoint? = null,
    val shuffleParam: YouTubeWatchEndpoint? = null,
    val description: String? = null,
    val listSongParam: String? = null,
    val popularSongs: List<Track> = emptyList(),
    val singles: Singles? = null,
    val albums: Albums? = null,
    val video: ArtistBrowse.Videos? = null,
    val related: Related? = null,
    val featuredOn: List<ResultPlaylist> = emptyList(),
)

sealed class ArtistScreenState(
    val data: ArtistScreenData = ArtistScreenData(),
    val message: String? = null,
) {
    data object Loading : ArtistScreenState()

    class Success(
        data: ArtistScreenData,
    ) : ArtistScreenState(data)

    class Error(
        message: String,
    ) : ArtistScreenState(message = message)
}

