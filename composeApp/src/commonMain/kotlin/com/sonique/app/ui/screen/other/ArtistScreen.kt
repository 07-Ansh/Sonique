package com.sonique.app.ui.screen.other

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Sensors
import androidx.compose.material.icons.outlined.Shuffle
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import com.sonique.common.Config
import com.sonique.domain.data.model.browse.album.Track
import com.sonique.domain.data.model.home.Content
import com.sonique.domain.data.model.searchResult.songs.Artist
import com.sonique.domain.mediaservice.handler.PlaylistType
import com.sonique.domain.mediaservice.handler.QueueData
import com.sonique.domain.utils.toSongEntity
import com.sonique.domain.utils.toTrack
import com.sonique.app.expect.ui.MediaPlayerView
import com.sonique.app.extension.rgbFactor
import com.sonique.app.ui.component.ArtistLikedSongsBottomSheet
import com.sonique.app.ui.component.ArtistLikedSongsCard
import com.sonique.app.ui.component.CenterLoadingBox
import com.sonique.app.ui.component.RippleIconButton
import com.sonique.app.ui.component.DescriptionView
import com.sonique.app.ui.component.EndOfPage
import com.sonique.app.ui.component.HomeItemArtist
import com.sonique.app.ui.component.HomeItemContentPlaylist
import com.sonique.app.ui.component.HomeItemVideo
import com.sonique.app.ui.component.LimitedBorderAnimationView
import com.sonique.app.ui.component.NowPlayingBottomSheet
import com.sonique.app.ui.component.SongFullWidthItems
import com.sonique.app.ui.navigation.destination.list.AlbumDestination
import com.sonique.app.ui.navigation.destination.list.ArtistDestination
import com.sonique.app.ui.navigation.destination.list.MoreAlbumsDestination
import com.sonique.app.ui.navigation.destination.list.PlaylistDestination
import com.sonique.app.ui.theme.md_theme_dark_background
import com.sonique.app.ui.theme.seed
import com.sonique.app.ui.theme.typo
import androidx.compose.foundation.lazy.rememberLazyListState
import com.sonique.app.viewModel.ArtistScreenState
import com.sonique.app.viewModel.ArtistViewModel
import com.sonique.app.viewModel.SharedViewModel
import kotlinx.coroutines.flow.map
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import sonique.composeapp.generated.resources.Res
import sonique.composeapp.generated.resources.albums
import sonique.composeapp.generated.resources.description
import sonique.composeapp.generated.resources.error
import sonique.composeapp.generated.resources.featured_inArtist
import sonique.composeapp.generated.resources.follow
import sonique.composeapp.generated.resources.followed
import sonique.composeapp.generated.resources.more
import sonique.composeapp.generated.resources.no_description
import sonique.composeapp.generated.resources.baseline_play_circle_24
import sonique.composeapp.generated.resources.popular
import sonique.composeapp.generated.resources.related_artists
import sonique.composeapp.generated.resources.singles
import sonique.composeapp.generated.resources.start_radio
import sonique.composeapp.generated.resources.unknown
import sonique.composeapp.generated.resources.videos

@Composable
@ExperimentalMaterial3Api
fun ArtistScreen(
    channelId: String,
    viewModel: ArtistViewModel = koinViewModel(),
    sharedViewModel: SharedViewModel = koinInject(),
    navController: NavController,
    onScrolling: (Boolean) -> Unit = {},
    onBack: (() -> Unit)? = null,
) {
    val artistScreenState by viewModel.artistScreenState.collectAsStateWithLifecycle()
    val isFollowed by viewModel.followed.collectAsStateWithLifecycle()
    val canvasUrl by viewModel.canvasUrl.collectAsStateWithLifecycle()

    val playingTrack by sharedViewModel.nowPlayingState.map { it?.track?.videoId }.collectAsState(null)
    val lazyState = rememberLazyListState()
    var gradientColors by remember { mutableStateOf(listOf(md_theme_dark_background, md_theme_dark_background)) }
    val popularString = stringResource(Res.string.popular)
    val errorString = stringResource(Res.string.error)
    val videosString = stringResource(Res.string.videos)
    var choosingTrack by remember {
        mutableStateOf<Track?>(null)
    }
    var showBottomSheet by remember {
        mutableStateOf(false)
    }
    val likedSongs by viewModel.likedSongs.collectAsStateWithLifecycle()
    var showLikedSongsSheet by remember {
        mutableStateOf(false)
    }

    LaunchedEffect(channelId) {
        if (channelId != artistScreenState.data.channelId) {
            viewModel.browseArtist(channelId)
        }
    }

    Crossfade(artistScreenState) { state ->
        when (state) {
            is ArtistScreenState.Loading -> {
                Box(Modifier.fillMaxSize()) {
                    CenterLoadingBox(
                        Modifier
                            .align(Alignment.Center),
                    )
                }
            }

            is ArtistScreenState.Success -> {
                SharedDetailTemplate(
                    title = state.data.title ?: "",
                    subtitle = state.data.subscribers ?: "",
                    description = state.data.description ?: "",
                    thumbnailUrl = state.data.imageUrl,
                    isCircleImage = true,
                    listColors = gradientColors,
                    onScrolling = onScrolling,
                    onBack = { onBack?.invoke() ?: navController.navigateUp() },
                    playButtonContent = {
                        val firstQueue = state.data.popularSongs.firstOrNull()
                        val popularString = stringResource(Res.string.popular)
                        RippleIconButton(
                            resId = Res.drawable.baseline_play_circle_24,
                            fillMaxSize = true,
                            tint = seed,
                            modifier = Modifier.size(48.dp),
                        ) {
                            if (firstQueue != null) {
                                viewModel.setQueueData(
                                    QueueData.Data(
                                        listTracks = ArrayList(state.data.popularSongs),
                                        firstPlayedTrack = firstQueue,
                                        playlistId = "RDAMVM${firstQueue.videoId}",
                                        playlistName = "${state.data.title.orEmpty()} - $popularString",
                                        playlistType = PlaylistType.RADIO,
                                        continuation = null,
                                    ),
                                )
                                viewModel.loadMediaItem(firstQueue, type = Config.SONG_CLICK)
                            }
                        }
                    },
                    onPaletteGenerated = { colors ->
                        gradientColors = colors
                    },
                    lazyState = lazyState
                ) {
                    if (likedSongs.isNotEmpty()) {
                        item(key = "artist_liked_songs_hub") {
                            ArtistLikedSongsCard(
                                artistThumbnailUrl = state.data.imageUrl,
                                count = likedSongs.size,
                                onPlayClick = {
                                    viewModel.playLikedSongs()
                                },
                                onCardClick = {
                                    showLikedSongsSheet = true
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 20.dp, vertical = 6.dp)
                            )
                        }
                    }

                    item {
                        if (state.data.popularSongs.isNotEmpty()) {
                            Text(
                                text = stringResource(Res.string.popular),
                                style = typo().labelMedium,
                                color = Color.White,
                                modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp)
                            )
                        }
                    }

                            items(count = state.data.popularSongs.size, key = { index ->
                        state.data.popularSongs[index].videoId + "popular_$index"
                    }) { index ->
                        val track = state.data.popularSongs[index]
                        SongFullWidthItems(
                            isPlaying = track.videoId == playingTrack,
                            index = index,
                            track = track,
                            onMoreClickListener = {
                                choosingTrack = track
                                showBottomSheet = true
                            },
                            onClickListener = {
                                viewModel.setQueueData(
                                    QueueData.Data(
                                        listTracks = ArrayList(state.data.popularSongs),
                                        firstPlayedTrack = track,
                                        playlistId = "RDAMVM${track.videoId}",
                                        playlistName = "\"${(state.data.title ?: "")}\" $popularString",
                                        playlistType = PlaylistType.RADIO,
                                        continuation = null,
                                    ),
                                )
                                viewModel.loadMediaItem(track, type = Config.SONG_CLICK)
                            },
                            onAddToQueue = {
                                sharedViewModel.playNext(track)
                            },
                            modifier = Modifier.animateItem()
                        )
                    }

                            item {
                        AnimatedVisibility(
                            state.data.albums != null && state.data.albums.results.isNotEmpty()
                        ) {
                            Column {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(horizontal = 20.dp),
                                ) {
                                    Text(
                                        text = stringResource(Res.string.albums),
                                        style = typo().labelMedium,
                                        color = Color.White,
                                        modifier = Modifier.weight(1f),
                                    )
                                    TextButton(
                                        onClick = {
                                            if (state.data.channelId != null) {
                                                val id = "MPAD${state.data.channelId}"
                                                navController.navigate(
                                                    MoreAlbumsDestination(
                                                        id = id,
                                                        type = MoreAlbumsDestination.ALBUM_TYPE,
                                                    ),
                                                )
                                            } else {
                                                viewModel.makeToast(errorString)
                                            }
                                        },
                                        colors = ButtonDefaults.textButtonColors(contentColor = Color.White)
                                    ) {
                                        Text(stringResource(Res.string.more), style = typo().bodySmall)
                                    }
                                }
                                LazyRow(
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    item { Spacer(Modifier.size(10.dp)) }
                                    items(state.data.albums?.results ?: emptyList()) { album ->
                                        HomeItemContentPlaylist(
                                            onClick = {
                                                navController.navigate(
                                                    AlbumDestination(browseId = album.browseId)
                                                )
                                            },
                                            data = album,
                                            thumbSize = 180.dp,
                                        )
                                    }
                                    item { Spacer(Modifier.size(10.dp)) }
                                }
                            }
                        }
                    }

                            item {
                        AnimatedVisibility(
                            state.data.singles != null && state.data.singles.results.isNotEmpty()
                        ) {
                            Column {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(horizontal = 20.dp),
                                ) {
                                    Text(
                                        text = stringResource(Res.string.singles),
                                        style = typo().labelMedium,
                                        color = Color.White,
                                        modifier = Modifier.weight(1f),
                                    )
                                    TextButton(
                                        onClick = {
                                            if (state.data.channelId != null) {
                                                val id = "MPAD${state.data.channelId}"
                                                navController.navigate(
                                                    MoreAlbumsDestination(
                                                        id = id,
                                                        type = MoreAlbumsDestination.SINGLE_TYPE,
                                                    ),
                                                )
                                            } else {
                                                viewModel.makeToast(errorString)
                                            }
                                        },
                                        colors = ButtonDefaults.textButtonColors(contentColor = Color.White)
                                    ) {
                                        Text(stringResource(Res.string.more), style = typo().bodySmall)
                                    }
                                }
                                LazyRow(
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    item { Spacer(Modifier.size(10.dp)) }
                                    items(state.data.singles?.results ?: emptyList()) { album ->
                                        HomeItemContentPlaylist(
                                            onClick = {
                                                navController.navigate(
                                                    AlbumDestination(browseId = album.browseId)
                                                )
                                            },
                                            data = album,
                                            thumbSize = 180.dp,
                                        )
                                    }
                                    item { Spacer(Modifier.size(10.dp)) }
                                }
                            }
                        }
                    }

                            item {
                        AnimatedVisibility(
                            state.data.video != null && state.data.video.video.isNotEmpty()
                        ) {
                            Column {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(horizontal = 20.dp),
                                ) {
                                    Text(
                                        text = stringResource(Res.string.videos),
                                        style = typo().labelMedium,
                                        color = Color.White,
                                        modifier = Modifier.weight(1f),
                                    )
                                    TextButton(
                                        onClick = {
                                            val videoListParam = state.data.video?.videoListParam
                                            if (videoListParam != null) {
                                                navController.navigate(PlaylistDestination(videoListParam))
                                            } else {
                                                viewModel.makeToast(errorString)
                                            }
                                        },
                                        colors = ButtonDefaults.textButtonColors(contentColor = Color.White)
                                    ) {
                                        Text(stringResource(Res.string.more), style = typo().bodySmall)
                                    }
                                }
                                LazyRow(
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    item { Spacer(Modifier.size(10.dp)) }
                                    items(state.data.video?.video ?: emptyList()) { video ->
                                        HomeItemVideo(
                                            onClick = {
                                                val firstQueue: Track = video
                                                viewModel.setQueueData(
                                                    QueueData.Data(
                                                        listTracks = arrayListOf(firstQueue),
                                                        firstPlayedTrack = firstQueue,
                                                        playlistId = "RDAMVM${video.videoId}",
                                                        playlistName = (state.data.title ?: "") + videosString,
                                                        playlistType = PlaylistType.RADIO,
                                                        continuation = null,
                                                    ),
                                                )
                                                viewModel.loadMediaItem(firstQueue, type = Config.VIDEO_CLICK)
                                            },
                                            onLongClick = {
                                                choosingTrack = video
                                                showBottomSheet = true
                                            },
                                            data = Content(
                                                album = null,
                                                artists = video.artists,
                                                description = null,
                                                isExplicit = video.isExplicit,
                                                playlistId = null,
                                                browseId = null,
                                                thumbnails = video.thumbnails ?: emptyList(),
                                                title = video.title,
                                                videoId = video.videoId,
                                                views = video.videoType,
                                            )
                                        )
                                    }
                                    item { Spacer(Modifier.size(10.dp)) }
                                }
                            }
                        }
                    }

                            item {
                        AnimatedVisibility(state.data.featuredOn.isNotEmpty()) {
                            Column {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(horizontal = 20.dp),
                                ) {
                                    Text(
                                        text = stringResource(Res.string.featured_inArtist),
                                        style = typo().labelMedium,
                                        color = Color.White,
                                        modifier = Modifier.weight(1f).padding(vertical = 10.dp),
                                    )
                                }
                                LazyRow(
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    item { Spacer(Modifier.size(10.dp)) }
                                    items(state.data.featuredOn) { feature ->
                                        HomeItemContentPlaylist(
                                            onClick = {
                                                navController.navigate(PlaylistDestination(feature.id))
                                            },
                                            data = feature,
                                            thumbSize = 180.dp,
                                        )
                                    }
                                    item { Spacer(Modifier.size(10.dp)) }
                                }
                            }
                        }
                    }

                            item {
                        AnimatedVisibility(
                            state.data.related != null && state.data.related.results.isNotEmpty(),
                        ) {
                            Column {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(horizontal = 20.dp),
                                ) {
                                    Text(
                                        text = stringResource(Res.string.related_artists),
                                        style = typo().labelMedium,
                                        color = Color.White,
                                        modifier = Modifier.weight(1f).padding(vertical = 10.dp),
                                    )
                                }
                                LazyRow(
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    item { Spacer(Modifier.size(10.dp)) }
                                    items(state.data.related?.results ?: emptyList()) { related ->
                                        HomeItemArtist(
                                            onClick = {
                                                navController.navigate(
                                                    ArtistDestination(channelId = related.browseId)
                                                )
                                            },
                                            data = Content(
                                                album = null,
                                                artists = null,
                                                description = null,
                                                isExplicit = false,
                                                playlistId = null,
                                                browseId = related.browseId,
                                                thumbnails = related.thumbnails ?: emptyList(),
                                                title = related.title,
                                                videoId = null,
                                                views = null,
                                            )
                                        )
                                    }
                                    item { Spacer(Modifier.size(10.dp)) }
                                }
                            }
                        }
                    }

                            item {
                        val urlHandler = LocalUriHandler.current
                        ElevatedCard(
                            modifier = Modifier.padding(horizontal = 20.dp),
                            shape = RoundedCornerShape(8.dp),
                            colors = CardDefaults.elevatedCardColors().copy(
                                containerColor = gradientColors.firstOrNull()?.rgbFactor(0.5f) ?: md_theme_dark_background
                            ),
                        ) {
                            DescriptionView(
                                modifier = Modifier.padding(16.dp),
                                text = state.data.description ?: stringResource(Res.string.no_description),
                                limitLine = 5,
                                onTimeClicked = {},
                                onURLClicked = { url ->
                                    urlHandler.openUri(url)
                                },
                            )
                        }
                        EndOfPage()
                    }
                }

                if (showBottomSheet && choosingTrack != null) {
                    NowPlayingBottomSheet(
                        onDismiss = {
                            showBottomSheet = false
                            choosingTrack = null
                        },
                        navController = navController,
                        song = choosingTrack?.toSongEntity(),
                    )
                }

                ArtistLikedSongsBottomSheet(
                    isBottomSheetVisible = showLikedSongsSheet,
                    artistName = state.data.title.orEmpty(),
                    likedSongs = likedSongs,
                    playingTrack = playingTrack,
                    onPlayTrack = { index ->
                        viewModel.playLikedSongs(index)
                    },
                    onShuffle = {
                        viewModel.shuffleLikedSongs()
                    },
                    onMoreClick = { track ->
                        choosingTrack = track
                        showBottomSheet = true
                    },
                    onAddToQueue = { track ->
                        sharedViewModel.playNext(track)
                    },
                    onDismiss = {
                        showLikedSongsSheet = false
                    },
                )
            }

            is ArtistScreenState.Error -> {
                viewModel.makeToast(state.message ?: stringResource(Res.string.error))
                onBack?.invoke() ?: navController.navigateUp()
            }
        }
    }
}

