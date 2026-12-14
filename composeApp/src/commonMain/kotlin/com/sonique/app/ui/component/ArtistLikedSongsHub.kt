package com.sonique.app.ui.component

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.outlined.Shuffle
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.sonique.app.ui.theme.md_theme_dark_background
import com.sonique.app.ui.theme.seed
import com.sonique.app.ui.theme.typo
import com.sonique.domain.data.entities.SongEntity
import com.sonique.domain.data.model.browse.album.Track
import com.sonique.domain.utils.toTrack
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource
import sonique.composeapp.generated.resources.Res
import sonique.composeapp.generated.resources.baseline_play_circle_24
import sonique.composeapp.generated.resources.liked_songs
import sonique.composeapp.generated.resources.liked_songs_count
import sonique.composeapp.generated.resources.liked_songs_count_single
import sonique.composeapp.generated.resources.play_liked_songs
import sonique.composeapp.generated.resources.shuffle_liked_songs

@Composable
fun ArtistLikedSongsCard(
    artistThumbnailUrl: String?,
    count: Int,
    onPlayClick: () -> Unit,
    onCardClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(
        onClick = onCardClick,
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.7f),
        ),
        modifier = modifier,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
        ) {
            Box(
                modifier = Modifier.size(54.dp),
            ) {
                AsyncImage(
                    model = artistThumbnailUrl,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(54.dp)
                        .clip(CircleShape),
                )
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .size(20.dp)
                        .clip(CircleShape)
                        .background(seed),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Favorite,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(11.dp),
                    )
                }
            }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 14.dp),
            ) {
                Text(
                    text = stringResource(Res.string.liked_songs),
                    style = typo().titleMedium,
                    color = Color.White,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = if (count == 1) {
                        stringResource(Res.string.liked_songs_count_single)
                    } else {
                        stringResource(Res.string.liked_songs_count, count)
                    },
                    style = typo().bodySmall,
                    color = Color.White.copy(alpha = 0.7f),
                )
            }

            IconButton(
                onClick = onPlayClick,
                modifier = Modifier.size(40.dp),
            ) {
                Icon(
                    painter = painterResource(Res.drawable.baseline_play_circle_24),
                    contentDescription = stringResource(Res.string.play_liked_songs),
                    tint = seed,
                    modifier = Modifier.size(36.dp),
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ArtistLikedSongsBottomSheet(
    isBottomSheetVisible: Boolean,
    artistName: String,
    likedSongs: List<SongEntity>,
    playingTrack: String?,
    onPlayTrack: (Int) -> Unit,
    onShuffle: () -> Unit,
    onMoreClick: (Track) -> Unit,
    onAddToQueue: (Track) -> Unit,
    onDismiss: () -> Unit,
) {
    if (!isBottomSheetVisible) return

    val coroutineScope = rememberCoroutineScope()
    val modelBottomSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    val hideModalBottomSheet: () -> Unit = {
        coroutineScope.launch {
            modelBottomSheetState.hide()
            onDismiss()
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = modelBottomSheetState,
        containerColor = Color.Transparent,
        contentColor = Color.Transparent,
        dragHandle = null,
        scrimColor = md_theme_dark_background.copy(alpha = .5f),
        contentWindowInsets = { WindowInsets(0, 0, 0, 0) },
    ) {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .wrapContentHeight(),
            shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
            colors = CardDefaults.cardColors().copy(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 16.dp),
            ) {
                Spacer(modifier = Modifier.height(8.dp))
                Box(
                    modifier = Modifier
                        .width(40.dp)
                        .height(4.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.3f)),
                )
                Spacer(modifier = Modifier.height(12.dp))

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 4.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(Res.string.liked_songs),
                            style = typo().titleLarge,
                            color = Color.White,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = if (likedSongs.size == 1) {
                                stringResource(Res.string.liked_songs_count_single)
                            } else {
                                stringResource(Res.string.liked_songs_count, likedSongs.size)
                            },
                            style = typo().bodyMedium,
                            color = Color.White.copy(alpha = 0.7f),
                        )
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = onShuffle) {
                            Icon(
                                imageVector = Icons.Outlined.Shuffle,
                                contentDescription = stringResource(Res.string.shuffle_liked_songs),
                                tint = Color.White,
                                modifier = Modifier.size(24.dp),
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        RippleIconButton(
                            resId = Res.drawable.baseline_play_circle_24,
                            fillMaxSize = true,
                            tint = seed,
                            modifier = Modifier.size(44.dp),
                        ) {
                            onPlayTrack(0)
                        }
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp),
                ) {
                    items(
                        count = likedSongs.size,
                        key = { index -> "artist_liked_${likedSongs[index].videoId}_$index" }
                    ) { index ->
                        val track = likedSongs[index].toTrack()
                        SongFullWidthItems(
                            isPlaying = track.videoId == playingTrack,
                            index = index,
                            track = track,
                            onMoreClickListener = {
                                onMoreClick(track)
                            },
                            onClickListener = {
                                onPlayTrack(index)
                            },
                            onAddToQueue = {
                                onAddToQueue(track)
                            },
                            modifier = Modifier,
                        )
                    }
                }

                EndOfModalBottomSheet()
            }
        }
    }
}
