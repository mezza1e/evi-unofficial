package wtf.evi.mobile.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import wtf.evi.mobile.PlaylistImportUiState
import wtf.evi.mobile.data.model.Album
import wtf.evi.mobile.data.model.Artist
import wtf.evi.mobile.data.model.FriendItem
import wtf.evi.mobile.data.model.HistoryEntry
import wtf.evi.mobile.data.model.Mix
import wtf.evi.mobile.data.model.Playlist
import wtf.evi.mobile.data.model.Song
import wtf.evi.mobile.data.model.User
import wtf.evi.mobile.data.model.WeeklyPlaylist
import wtf.evi.mobile.data.network.EviApiClient
import wtf.evi.mobile.data.network.ImportProgress
import wtf.evi.mobile.data.store.LocalTracksStore
import wtf.evi.mobile.player.PlaybackUiState
import wtf.evi.mobile.ui.HomeUiState
import wtf.evi.mobile.ui.PlaylistImportOutcome
import wtf.evi.mobile.ui.SearchUiState
import wtf.evi.mobile.ui.components.AlbumCard
import wtf.evi.mobile.ui.components.ArtistCircleCard
import wtf.evi.mobile.ui.components.ArtworkImage
import wtf.evi.mobile.ui.components.CollectionOptionsSheet
import wtf.evi.mobile.ui.components.EviSwirlLogo
import wtf.evi.mobile.ui.components.SongRow
import wtf.evi.mobile.ui.theme.LocalEviColors

private sealed interface JumpBackItem {
    val label: String
    val coverUrl: String?

    data class LikedSongs(val count: Int, override val coverUrl: String?) : JumpBackItem {
        override val label: String = "Liked Songs"
    }

    data class PlaylistEntry(val playlist: Playlist) : JumpBackItem {
        override val label: String = playlist.name
        override val coverUrl: String? = playlist.resolvedCoverUrl()
    }

    data class MixEntry(val mix: Mix) : JumpBackItem {
        override val label: String = mix.resolvedTitle()
        override val coverUrl: String? = mix.resolvedCoverUrl()
    }

    data class SongEntry(val song: Song) : JumpBackItem {
        override val label: String = song.title
        override val coverUrl: String? = song.resolvedCoverUrl(128)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    homeState: HomeUiState,
    user: User?,
    history: List<HistoryEntry>,
    likes: List<Song> = emptyList(),
    playlists: List<Playlist> = emptyList(),
    follows: List<Artist> = emptyList(),
    likedIds: Set<String>,
    playbackState: PlaybackUiState,
    bottomPadding: androidx.compose.ui.unit.Dp,
    onRefresh: () -> Unit,
    onOpenSignIn: () -> Unit,
    onOpenSettings: () -> Unit,
    onPlaySongs: (List<Song>, Int, Boolean) -> Unit,
    onToggleLike: (Song) -> Unit,
    onMoreSong: (Song) -> Unit,
    onOpenAlbum: (Album) -> Unit,
    onOpenArtist: (Artist) -> Unit = {},
    onOpenMix: (Mix) -> Unit,
    onOpenWeekly: (WeeklyPlaylist) -> Unit,
    onOpenPlaylist: (Playlist) -> Unit = {},
    onOpenLikes: () -> Unit = {},
    downloadedIds: Set<String> = emptySet()
) {
    val colors = LocalEviColors.current
    var selectedChip by remember { mutableIntStateOf(0) } // 0=All, 1=Music, 2=Mixes, 3=Radio
    val greeting = when (EviApiClient.currentDaypart()) {
        "morning" -> "Good morning"
        "afternoon" -> "Good afternoon"
        "evening" -> "Good evening"
        else -> "Good night"
    }

    val recentSongs = remember(history) {
        history.map { it.song }
            .filter { it.id.isNotBlank() }
            .distinctBy { it.id }
    }

    val jumpBackItems = remember(likes, playlists, recentSongs, homeState.mixes) {
        buildList {
            if (likes.isNotEmpty()) {
                add(JumpBackItem.LikedSongs(likes.size, likes.firstOrNull()?.resolvedCoverUrl(128)))
            }
            playlists.take(2).forEach { pl ->
                add(JumpBackItem.PlaylistEntry(pl))
            }
            recentSongs.take(6).forEach { song ->
                if (size < 8) add(JumpBackItem.SongEntry(song))
            }
            if (size < 6) {
                homeState.mixes.take(4).forEach { mix ->
                    if (size < 8) add(JumpBackItem.MixEntry(mix))
                }
            }
        }.take(8)
    }

    val showMusic = selectedChip == 0 || selectedChip == 1
    val showMixes = selectedChip == 0 || selectedChip == 2
    val trendingFeed = remember(homeState.communityTrending, homeState.trendingSongs) {
        homeState.communityTrending.ifEmpty { homeState.trendingSongs }
    }
    val radioFeed = remember(homeState.radioTracks, homeState.recommendations, trendingFeed) {
        homeState.radioTracks.ifEmpty {
            homeState.recommendations.ifEmpty { trendingFeed }
        }
    }

    PullToRefreshBox(
        isRefreshing = homeState.refreshing,
        onRefresh = onRefresh,
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
    ) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = bottomPadding + 16.dp)
    ) {
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                EviSwirlLogo(modifier = Modifier.size(28.dp), tint = colors.accent)
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = greeting,
                    style = MaterialTheme.typography.headlineMedium,
                    color = colors.textPrimary,
                    modifier = Modifier.weight(1f)
                )
                if (user == null) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(20.dp))
                            .background(colors.accent)
                            .clickable(onClick = onOpenSignIn)
                            .padding(horizontal = 14.dp, vertical = 7.dp)
                    ) {
                        Text(
                            text = "Sign in",
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                            color = colors.onAccent
                        )
                    }
                    Spacer(modifier = Modifier.width(4.dp))
                }
                IconButton(onClick = onOpenSettings) {
                    Icon(
                        imageVector = Icons.Rounded.Settings,
                        contentDescription = "Settings",
                        tint = colors.textPrimary
                    )
                }
            }
        }

        item {
            LazyRow(
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf("All", "Music", "Mixes", "Radio").forEachIndexed { idx, label ->
                    item {
                        FilterChip(
                            selected = selectedChip == idx,
                            onClick = { selectedChip = idx },
                            label = { Text(label) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = colors.accent.copy(alpha = 0.22f),
                                selectedLabelColor = colors.accent
                            )
                        )
                    }
                }
            }
        }

        if (user == null) {
            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(
                            Brush.horizontalGradient(
                                listOf(colors.accent.copy(alpha = 0.24f), colors.surfaceElevated)
                            )
                        )
                        .clickable(onClick = onOpenSignIn)
                        .padding(16.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Connect your Evi account",
                                style = MaterialTheme.typography.titleMedium,
                                color = colors.textPrimary
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = "Sign in with Discord to stream songs, sync your playlists, and get Daily Mixes.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.textSecondary
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Icon(Icons.Rounded.PlayArrow, contentDescription = null, tint = colors.accent, modifier = Modifier.size(28.dp))
                    }
                }
            }
        }

        if (homeState.loading) {
            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 48.dp),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator(color = colors.accent)
                }
            }
        } else if (homeState.error != null && homeState.trendingSongs.isEmpty()) {
            item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(homeState.error, color = colors.textSecondary)
                    Spacer(modifier = Modifier.height(10.dp))
                    TextButton(onClick = onRefresh) {
                        Icon(Icons.Rounded.Refresh, contentDescription = null)
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Retry")
                    }
                }
            }
        }

        // Jump Back In (2-col quick grid)
        if (showMusic && jumpBackItems.isNotEmpty()) {
            item {
                SectionHeader("Jump back in")
                Column(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    jumpBackItems.chunked(2).forEach { pair ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            pair.forEach { jump ->
                                Row(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(56.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(colors.surfaceElevated)
                                        .clickable {
                                            when (jump) {
                                                is JumpBackItem.LikedSongs -> onOpenLikes()
                                                is JumpBackItem.PlaylistEntry -> onOpenPlaylist(jump.playlist)
                                                is JumpBackItem.MixEntry -> onOpenMix(jump.mix)
                                                is JumpBackItem.SongEntry -> {
                                                    val idx = recentSongs.indexOfFirst { it.id == jump.song.id }.coerceAtLeast(0)
                                                    onPlaySongs(recentSongs, idx, false)
                                                }
                                            }
                                        },
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    if (jump is JumpBackItem.LikedSongs && jump.coverUrl.isNullOrBlank()) {
                                        Box(
                                            modifier = Modifier
                                                .size(56.dp)
                                                .background(
                                                    Brush.linearGradient(
                                                        listOf(colors.accent, colors.accent.copy(alpha = 0.45f))
                                                    )
                                                ),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.Favorite,
                                                contentDescription = null,
                                                tint = colors.onAccent,
                                                modifier = Modifier.size(22.dp)
                                            )
                                        }
                                    } else {
                                        ArtworkImage(
                                            url = jump.coverUrl,
                                            contentDescription = jump.label,
                                            modifier = Modifier.size(56.dp),
                                            shape = RoundedCornerShape(topStart = 8.dp, bottomStart = 8.dp)
                                        )
                                    }
                                    Text(
                                        text = jump.label,
                                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                        color = colors.textPrimary,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(horizontal = 8.dp)
                                    )
                                }
                            }
                            if (pair.size == 1) Spacer(modifier = Modifier.weight(1f))
                        }
                    }
                }
            }
        }

        // Recently Played (horizontal rail)
        if (showMusic && recentSongs.isNotEmpty()) {
            item {
                SectionHeader("Recently played")
                val shelf = recentSongs.take(20)
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    itemsIndexed(shelf, key = { _, s -> "rp_${s.id}" }) { idx, song ->
                        SongShelfCard(
                            song = song,
                            isCurrent = playbackState.currentSong?.id == song.id,
                            onClick = { onPlaySongs(shelf, idx, false) }
                        )
                    }
                }
            }
        }

        // Made For You (Discover Weekly + Release Radar + Daily Mixes if weekly is absent)
        if (showMixes && (homeState.discoverWeekly != null || homeState.releaseRadar != null || homeState.mixes.isNotEmpty() || likes.isNotEmpty())) {
            item {
                SectionHeader("Made for you")
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    homeState.discoverWeekly?.let { wk ->
                        item {
                            MixCard(
                                title = wk.resolvedTitle(),
                                subtitle = wk.resolvedSubtitle(),
                                imageUrl = wk.songs.firstOrNull()?.resolvedCoverUrl(256),
                                onClick = { onOpenWeekly(wk) }
                            )
                        }
                    }
                    homeState.releaseRadar?.let { wk ->
                        item {
                            MixCard(
                                title = wk.resolvedTitle(),
                                subtitle = wk.resolvedSubtitle(),
                                imageUrl = wk.songs.firstOrNull()?.resolvedCoverUrl(256),
                                onClick = { onOpenWeekly(wk) }
                            )
                        }
                    }
                    if (likes.isNotEmpty()) {
                        item {
                            MixCard(
                                title = "Liked Songs Mix",
                                subtitle = "Shuffle your ${likes.size} liked tracks",
                                imageUrl = likes.firstOrNull()?.resolvedCoverUrl(256),
                                onClick = { onPlaySongs(likes, 0, true) }
                            )
                        }
                    }
                    if (homeState.discoverWeekly == null && homeState.releaseRadar == null) {
                        items(homeState.mixes.take(4), key = { "mfy_mix_${it.index}" }) { mix ->
                            MixCard(
                                title = mix.resolvedTitle(),
                                subtitle = mix.resolvedSubtitle(),
                                imageUrl = mix.resolvedCoverUrl(),
                                onClick = { onOpenMix(mix) }
                            )
                        }
                    }
                }
            }
        }

        // Daily Mixes
        if (showMixes && homeState.mixes.isNotEmpty()) {
            item {
                SectionHeader("Daily mixes")
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    items(homeState.mixes, key = { "dmix_${it.index}" }) { mix ->
                        MixCard(
                            title = mix.resolvedTitle(),
                            subtitle = mix.resolvedSubtitle(),
                            imageUrl = mix.resolvedCoverUrl(),
                            onClick = { onOpenMix(mix) }
                        )
                    }
                }
            }
        }

        // Because You Listened shelves
        if (showMusic && homeState.becauseYouListened.isNotEmpty()) {
            homeState.becauseYouListened.forEach { shelf ->
                if (shelf.songs.isNotEmpty()) {
                    item(key = "byl_${shelf.seed.id}") {
                        SectionHeader("Because you listened to ${shelf.seed.title}")
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            itemsIndexed(shelf.songs, key = { _, s -> "byl_${shelf.seed.id}_${s.id}" }) { idx, song ->
                                SongShelfCard(
                                    song = song,
                                    isCurrent = playbackState.currentSong?.id == song.id,
                                    onClick = { onPlaySongs(shelf.songs, idx, false) }
                                )
                            }
                        }
                    }
                }
            }
        }

        // Recommended For You
        if (showMusic && homeState.recommendations.isNotEmpty()) {
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, top = 22.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Recommended for you",
                        style = MaterialTheme.typography.titleLarge,
                        color = colors.textPrimary
                    )
                    TextButton(onClick = { onPlaySongs(homeState.recommendations, 0, false) }) {
                        Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Play all", color = colors.accent)
                    }
                }
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    itemsIndexed(homeState.recommendations.take(18), key = { _, s -> "rec_${s.id}" }) { idx, song ->
                        SongShelfCard(
                            song = song,
                            isCurrent = playbackState.currentSong?.id == song.id,
                            onClick = { onPlaySongs(homeState.recommendations, idx, false) }
                        )
                    }
                }
            }
        }

        // Your Artists
        if (showMusic && follows.isNotEmpty()) {
            item {
                SectionHeader("Your artists")
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(follows.take(16), key = { "art_${it.id}" }) { artist ->
                        ArtistCircleCard(artist = artist, onClick = { onOpenArtist(artist) })
                    }
                }
            }
        }

        // Trending Songs (Frequent community listens)
        if ((selectedChip == 0 || selectedChip == 1) && trendingFeed.isNotEmpty()) {
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Trending now", style = MaterialTheme.typography.titleLarge, color = colors.textPrimary)
                        if (homeState.communityTrending.isNotEmpty()) {
                            Text(
                                text = "Frequently listened by people on Evi",
                                style = MaterialTheme.typography.labelMedium,
                                color = colors.textSecondary
                            )
                        }
                    }
                    TextButton(onClick = { onPlaySongs(trendingFeed, 0, true) }) {
                        Icon(Icons.Rounded.Shuffle, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Shuffle", color = colors.accent)
                    }
                }
            }
            itemsIndexed(trendingFeed.take(8), key = { _, s -> "tr_${s.id}" }) { idx, song ->
                SongRow(
                    song = song,
                    isCurrent = playbackState.currentSong?.id == song.id,
                    isPlaying = playbackState.isPlaying,
                    isLiked = likedIds.contains(song.id),
                    isDownloaded = downloadedIds.contains(song.id),
                    onClick = { onPlaySongs(trendingFeed, idx, false) },
                    onToggleLike = { onToggleLike(song) },
                    onMoreClick = { onMoreSong(song) }
                )
            }
        }

        // Radio tab feed (Dynamic /api/next + /api/flow stations from frequent listens)
        if (selectedChip == 3) {
            if (radioFeed.isNotEmpty()) {
                item {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Endless radio", style = MaterialTheme.typography.titleLarge, color = colors.textPrimary)
                            Text(
                                text = "Tuned from active listeners & your history",
                                style = MaterialTheme.typography.labelMedium,
                                color = colors.textSecondary
                            )
                        }
                        TextButton(onClick = { onPlaySongs(radioFeed, 0, true) }) {
                            Icon(Icons.Rounded.Shuffle, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Start radio", color = colors.accent)
                        }
                    }
                }
                itemsIndexed(radioFeed.take(15), key = { _, s -> "rad_${s.id}" }) { idx, song ->
                    SongRow(
                        song = song,
                        isCurrent = playbackState.currentSong?.id == song.id,
                        isPlaying = playbackState.isPlaying,
                        isLiked = likedIds.contains(song.id),
                        isDownloaded = downloadedIds.contains(song.id),
                        onClick = { onPlaySongs(radioFeed, idx, false) },
                        onToggleLike = { onToggleLike(song) },
                        onMoreClick = { onMoreSong(song) }
                    )
                }
            }
        }

        // Trending Albums
        if (showMusic && homeState.trendingAlbums.isNotEmpty()) {
            item {
                SectionHeader("Albums everyone's playing")
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(homeState.trendingAlbums, key = { "ta_${it.id}" }) { album ->
                        AlbumCard(album = album, onClick = { onOpenAlbum(album) })
                    }
                }
            }
        }

        // New Releases
        if (showMusic && homeState.newReleases.isNotEmpty()) {
            item {
                SectionHeader("New releases")
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(homeState.newReleases, key = { "nr_${it.id}" }) { album ->
                        AlbumCard(album = album, onClick = { onOpenAlbum(album) })
                    }
                }
            }
        }
    }
    }
}

@Composable
private fun SongShelfCard(
    song: Song,
    isCurrent: Boolean,
    onClick: () -> Unit
) {
    val colors = LocalEviColors.current
    Column(
        modifier = Modifier
            .width(142.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(4.dp)
    ) {
        ArtworkImage(
            url = song.resolvedCoverUrl(256),
            contentDescription = song.title,
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f),
            shape = RoundedCornerShape(10.dp)
        )
        Spacer(modifier = Modifier.height(7.dp))
        Text(
            text = song.title,
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
            color = if (isCurrent) colors.accent else colors.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = song.artist,
            style = MaterialTheme.typography.labelMedium,
            color = colors.textSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun SectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleLarge,
        color = LocalEviColors.current.textPrimary,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 22.dp, bottom = 10.dp)
    )
}

@Composable
private fun MixCard(
    title: String,
    subtitle: String,
    imageUrl: String?,
    onClick: () -> Unit
) {
    val colors = LocalEviColors.current
    Column(
        modifier = Modifier
            .width(152.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(4.dp)
    ) {
        ArtworkImage(
            url = imageUrl,
            contentDescription = title,
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f),
            shape = RoundedCornerShape(10.dp)
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
            color = colors.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = subtitle,
            style = MaterialTheme.typography.labelMedium,
            color = colors.textSecondary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
fun SearchScreen(
    searchState: SearchUiState,
    recentSearches: List<String>,
    trendingSongs: List<Song>,
    likedIds: Set<String>,
    playbackState: PlaybackUiState,
    bottomPadding: androidx.compose.ui.unit.Dp,
    onQueryChange: (String) -> Unit,
    onSubmitSearch: (String) -> Unit,
    onClearRecents: () -> Unit,
    onPlaySongs: (List<Song>, Int, Boolean) -> Unit,
    onToggleLike: (Song) -> Unit,
    onMoreSong: (Song) -> Unit,
    onOpenArtist: (Artist) -> Unit,
    downloadedIds: Set<String> = emptySet()
) {
    val colors = LocalEviColors.current
    val trendingTerms = remember(trendingSongs) {
        trendingSongs
            .flatMap { listOf(it.artist.split(',', '&').first().trim(), it.title) }
            .filter { it.length in 2..36 }
            .distinctBy { it.lowercase() }
            .take(10)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
    ) {
        Text(
            text = "Search",
            style = MaterialTheme.typography.headlineLarge,
            color = colors.textPrimary,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 10.dp)
        )

        OutlinedTextField(
            value = searchState.query,
            onValueChange = onQueryChange,
            placeholder = { Text("Songs, artists, or a line of lyrics", color = colors.textMuted) },
            leadingIcon = {
                IconButton(
                    onClick = { if (searchState.query.isNotBlank()) onSubmitSearch(searchState.query) },
                    enabled = searchState.query.isNotBlank()
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Search,
                        contentDescription = "Search",
                        tint = if (searchState.query.isNotBlank()) colors.accent else colors.textSecondary
                    )
                }
            },
            trailingIcon = {
                if (searchState.query.isNotBlank()) {
                    IconButton(onClick = { onQueryChange("") }) {
                        Icon(Icons.Rounded.Close, contentDescription = "Clear", tint = colors.textSecondary)
                    }
                }
            },
            singleLine = true,
            shape = RoundedCornerShape(12.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = colors.surfaceElevated,
                unfocusedContainerColor = colors.surfaceElevated,
                focusedBorderColor = colors.accent,
                unfocusedBorderColor = Color.Transparent,
                focusedTextColor = colors.textPrimary,
                unfocusedTextColor = colors.textPrimary
            ),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { onSubmitSearch(searchState.query) }),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
        )

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = 12.dp, bottom = bottomPadding + 16.dp)
        ) {
            if (searchState.submittedQuery.isBlank()) {
                if (recentSearches.isNotEmpty()) {
                    item {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Recent searches", style = MaterialTheme.typography.titleMedium, color = colors.textPrimary)
                            TextButton(onClick = onClearRecents) { Text("Clear", color = colors.textMuted) }
                        }
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = 16.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            items(recentSearches) { q ->
                                FilterChip(
                                    selected = false,
                                    onClick = { onSubmitSearch(q) },
                                    label = { Text(q, color = colors.textPrimary) },
                                    colors = FilterChipDefaults.filterChipColors(containerColor = colors.surfaceElevated)
                                )
                            }
                        }
                    }
                }

                if (trendingSongs.isNotEmpty()) {
                    if (trendingTerms.isNotEmpty()) {
                        item {
                            SectionHeader("Trending searches")
                            LazyRow(
                                contentPadding = PaddingValues(horizontal = 16.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                items(trendingTerms, key = { "tsq_$it" }) { term ->
                                    FilterChip(
                                        selected = false,
                                        onClick = { onSubmitSearch(term) },
                                        label = { Text(term, color = colors.textPrimary) },
                                        colors = FilterChipDefaults.filterChipColors(containerColor = colors.surfaceElevated)
                                    )
                                }
                            }
                        }
                    }
                    item { SectionHeader("Popular with listeners") }
                    itemsIndexed(trendingSongs.take(12), key = { _, s -> "st_${s.id}" }) { idx, song ->
                        SongRow(
                            song = song,
                            isCurrent = playbackState.currentSong?.id == song.id,
                            isPlaying = playbackState.isPlaying,
                            isLiked = likedIds.contains(song.id),
                            isDownloaded = downloadedIds.contains(song.id),
                            onClick = { onPlaySongs(trendingSongs, idx, false) },
                            onToggleLike = { onToggleLike(song) },
                            onMoreClick = { onMoreSong(song) }
                        )
                    }
                }
            } else if (searchState.loading) {
                item {
                    Box(modifier = Modifier.fillMaxWidth().padding(40.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(color = colors.accent)
                    }
                }
            } else if (searchState.songs.isEmpty() && searchState.artists.isEmpty()) {
                item {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(40.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text("Nothing found for \"${searchState.submittedQuery}\"", style = MaterialTheme.typography.titleMedium, color = colors.textPrimary)
                        Spacer(modifier = Modifier.height(4.dp))
                        Text("Check the spelling, or try fewer words.", color = colors.textSecondary)
                    }
                }
            } else {
                // Top Result
                val topSong = searchState.songs.firstOrNull()
                if (topSong != null) {
                    item {
                        Text(
                            text = "Top result",
                            style = MaterialTheme.typography.titleMedium,
                            color = colors.textPrimary,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .background(colors.surfaceElevated)
                                .clickable {
                                    onSubmitSearch(searchState.query)
                                    onPlaySongs(searchState.songs, 0, false)
                                }
                                .padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            ArtworkImage(
                                url = topSong.resolvedCoverUrl(256),
                                contentDescription = topSong.title,
                                modifier = Modifier.size(72.dp),
                                shape = RoundedCornerShape(10.dp)
                            )
                            Spacer(modifier = Modifier.width(14.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = topSong.title,
                                    style = MaterialTheme.typography.titleLarge,
                                    color = colors.textPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "Song • ${topSong.artist}",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = colors.textSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .size(44.dp)
                                    .clip(CircleShape)
                                    .background(colors.accent),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(Icons.Rounded.PlayArrow, contentDescription = "Play", tint = colors.onAccent, modifier = Modifier.size(28.dp))
                            }
                        }
                    }
                }

                if (searchState.artists.isNotEmpty()) {
                    item {
                        SectionHeader("Artists")
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            items(searchState.artists, key = { "sa_${it.id}" }) { artist ->
                                ArtistCircleCard(artist = artist, onClick = { onOpenArtist(artist) })
                            }
                        }
                    }
                }

                if (searchState.songs.isNotEmpty()) {
                    item { SectionHeader("Songs") }
                    itemsIndexed(searchState.songs, key = { i, s -> "ss_${i}_${s.id}" }) { idx, song ->
                        SongRow(
                            song = song,
                            isCurrent = playbackState.currentSong?.id == song.id,
                            isPlaying = playbackState.isPlaying,
                            isLiked = likedIds.contains(song.id),
                            isDownloaded = downloadedIds.contains(song.id),
                            onClick = {
                                onSubmitSearch(searchState.query)
                                onPlaySongs(searchState.songs, idx, false)
                            },
                            onToggleLike = { onToggleLike(song) },
                            onMoreClick = { onMoreSong(song) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun ExploreScreen(
    trendingSongs: List<Song>,
    newReleases: List<Album>,
    likedIds: Set<String>,
    playbackState: PlaybackUiState,
    bottomPadding: androidx.compose.ui.unit.Dp,
    onPlaySongs: (List<Song>, Int, Boolean) -> Unit,
    onToggleLike: (Song) -> Unit,
    onMoreSong: (Song) -> Unit,
    onOpenAlbum: (Album) -> Unit,
    downloadedIds: Set<String> = emptySet()
) {
    val colors = LocalEviColors.current
    var tab by remember { mutableIntStateOf(0) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = if (tab == 0) "Top Charts" else "New Releases",
                style = MaterialTheme.typography.headlineLarge,
                color = colors.textPrimary
            )
            if (tab == 0 && trendingSongs.isNotEmpty()) {
                Button(
                    onClick = { onPlaySongs(trendingSongs, 0, false) },
                    colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.onAccent),
                    shape = RoundedCornerShape(24.dp),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp)
                ) {
                    Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Play all", fontWeight = FontWeight.SemiBold)
                }
            }
        }

        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            listOf("Charts", "New Releases").forEachIndexed { i, label ->
                FilterChip(
                    selected = tab == i,
                    onClick = { tab = i },
                    label = { Text(label) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = colors.accent.copy(alpha = 0.2f),
                        selectedLabelColor = colors.accent
                    )
                )
            }
        }

        if (tab == 0) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(top = 6.dp, bottom = bottomPadding + 16.dp)
            ) {
                itemsIndexed(trendingSongs, key = { _, s -> "chart_${s.id}" }) { idx, song ->
                    SongRow(
                        song = song,
                        trackNumber = idx + 1,
                        isCurrent = playbackState.currentSong?.id == song.id,
                        isPlaying = playbackState.isPlaying,
                        isLiked = likedIds.contains(song.id),
                        isDownloaded = downloadedIds.contains(song.id),
                        onClick = { onPlaySongs(trendingSongs, idx, false) },
                        onToggleLike = { onToggleLike(song) },
                        onMoreClick = { onMoreSong(song) }
                    )
                }
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Fixed(2),
                contentPadding = PaddingValues(
                    start = 12.dp,
                    end = 12.dp,
                    top = 8.dp,
                    bottom = bottomPadding + 16.dp
                ),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                items(newReleases, key = { "rel_${it.id}" }) { album ->
                    AlbumCard(
                        album = album,
                        onClick = { onOpenAlbum(album) },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
    }
}

private sealed interface LibraryCollectionMenuTarget {
    data object Liked : LibraryCollectionMenuTarget
    data object Downloads : LibraryCollectionMenuTarget
    data class UserPlaylist(val playlist: Playlist) : LibraryCollectionMenuTarget
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun LibraryScreen(
    user: User?,
    likes: List<Song>,
    playlists: List<Playlist>,
    follows: List<Artist>,
    history: List<HistoryEntry>,
    friends: List<FriendItem>,
    likedIds: Set<String>,
    playbackState: PlaybackUiState,
    bottomPadding: androidx.compose.ui.unit.Dp,
    onOpenSignIn: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenLikedSongs: () -> Unit,
    onOpenPlaylist: (Playlist) -> Unit,
    onOpenArtist: (Artist) -> Unit,
    onCreatePlaylist: (String) -> Unit,
    importState: PlaylistImportUiState = PlaylistImportUiState(),
    onStartUrlImport: (String) -> Unit = {},
    onStartMp3Import: (List<Uri>, String) -> Unit = { _, _ -> },
    onUpdateImportInputs: (String?, String?) -> Unit = { _, _ -> },
    onClearImportFeedback: () -> Unit = {},
    onImportPlaylistUrl: (String, (ImportProgress) -> Unit, (PlaylistImportOutcome) -> Unit) -> Unit = { _, _, _ -> },
    onImportMp3Files: (List<Uri>, String, (PlaylistImportOutcome) -> Unit) -> Unit = { _, _, _ -> },
    onCancelPlaylistImport: () -> Unit = {},
    onPlaySongs: (List<Song>, Int, Boolean) -> Unit,
    onToggleLike: (Song) -> Unit,
    onMoreSong: (Song) -> Unit,
    downloadedSongs: List<Song> = emptyList(),
    downloadedIds: Set<String> = emptySet(),
    onOpenDownloads: () -> Unit = {},
    onOpenFriendProfile: (FriendItem) -> Unit = {},
    onAddCollectionToQueue: (List<Song>) -> Unit = {},
    onDownloadCollection: (List<Song>) -> Unit = {},
    onRemoveCollectionDownloads: (List<Song>) -> Unit = {},
    onRemoveAllDownloads: () -> Unit = {},
    onRenamePlaylist: (Playlist, String) -> Unit = { _, _ -> },
    onDeletePlaylist: (Playlist) -> Unit = {},
    onListenAlongFriend: ((FriendItem) -> Unit)? = null
) {
    val colors = LocalEviColors.current
    val haptics = LocalHapticFeedback.current
    var filterTab by remember { mutableIntStateOf(0) }
    var showCreateDialog by remember { mutableStateOf(false) }
    var showImportDialog by remember { mutableStateOf(false) }
    var collectionMenuTarget by remember { mutableStateOf<LibraryCollectionMenuTarget?>(null) }
    var renameTargetPlaylist by remember { mutableStateOf<Playlist?>(null) }
    var deleteTargetPlaylist by remember { mutableStateOf<Playlist?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 8.dp, top = 16.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Your Library",
                style = MaterialTheme.typography.headlineLarge,
                color = colors.textPrimary,
                modifier = Modifier.weight(1f)
            )
            IconButton(onClick = { showImportDialog = true }) {
                Icon(Icons.Rounded.Download, contentDescription = "Import playlist", tint = colors.textPrimary)
            }
            IconButton(onClick = { showCreateDialog = true }) {
                Icon(Icons.Rounded.Add, contentDescription = "Create playlist", tint = colors.textPrimary)
            }
            IconButton(onClick = onOpenSettings) {
                Icon(Icons.Rounded.Settings, contentDescription = "Settings", tint = colors.textPrimary)
            }
        }

        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            listOf("Playlists", "Downloads", "Artists", "History", "Friends").forEachIndexed { idx, label ->
                item {
                    FilterChip(
                        selected = filterTab == idx,
                        onClick = { filterTab = idx },
                        label = { Text(label) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = colors.accent.copy(alpha = 0.22f),
                            selectedLabelColor = colors.accent
                        )
                    )
                }
            }
        }

        if (importState.isImporting || !importState.statusMessage.isNullOrBlank()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.surfaceElevated)
                    .clickable { showImportDialog = true }
                    .padding(horizontal = 12.dp, vertical = 10.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = importState.statusMessage ?: "Importing playlist...",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.accent,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    if (importState.isImporting) {
                        TextButton(
                            onClick = onCancelPlaylistImport,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                        ) { Text("Cancel") }
                    } else {
                        val ready = importState.completedPlaylist
                        if (ready != null) {
                            TextButton(
                                onClick = {
                                    onClearImportFeedback()
                                    onOpenPlaylist(ready)
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                            ) { Text("Open", color = colors.accent) }
                        }
                        IconButton(
                            onClick = onClearImportFeedback,
                            modifier = Modifier.size(28.dp)
                        ) {
                            Icon(Icons.Rounded.Close, contentDescription = "Dismiss import status", tint = colors.textMuted, modifier = Modifier.size(16.dp))
                        }
                    }
                }
                if (importState.isImporting) {
                    Spacer(modifier = Modifier.height(6.dp))
                    val frac = importState.progressFraction
                    if (frac != null) {
                        LinearProgressIndicator(
                            progress = { frac },
                            modifier = Modifier.fillMaxWidth(),
                            color = colors.accent,
                            trackColor = colors.surface
                        )
                    } else {
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth(),
                            color = colors.accent,
                            trackColor = colors.surface
                        )
                    }
                }
            }
        }

        if (user == null && playlists.isEmpty() && downloadedSongs.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                EviSwirlLogo(modifier = Modifier.size(48.dp), tint = colors.accent)
                Spacer(modifier = Modifier.height(14.dp))
                Text("Sign in to view your library", style = MaterialTheme.typography.titleLarge, color = colors.textPrimary)
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    "Liked songs, playlists, followed artists, history, and friend activity sync across Evi desktop and mobile. You can also import MP3 files using the download icon above.",
                    color = colors.textSecondary,
                    style = MaterialTheme.typography.bodyMedium
                )
                Spacer(modifier = Modifier.height(18.dp))
                Button(
                    onClick = onOpenSignIn,
                    colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.onAccent),
                    shape = RoundedCornerShape(24.dp)
                ) {
                    Text("Sign in with Discord", fontWeight = FontWeight.SemiBold)
                }
            }
        } else {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = 8.dp, bottom = bottomPadding + 16.dp)
        ) {
            when (filterTab) {
                0 -> {
                    item {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .combinedClickable(
                                    onClick = onOpenLikedSongs,
                                    onLongClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        collectionMenuTarget = LibraryCollectionMenuTarget.Liked
                                    }
                                )
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(56.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(
                                        Brush.linearGradient(
                                            listOf(colors.accent, colors.accent.copy(alpha = 0.4f))
                                        )
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(Icons.Rounded.Favorite, contentDescription = null, tint = colors.onAccent, modifier = Modifier.size(26.dp))
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Liked Songs", style = MaterialTheme.typography.titleMedium, color = colors.textPrimary)
                                Text("${likes.size} songs", style = MaterialTheme.typography.bodyMedium, color = colors.textSecondary)
                            }
                        }
                    }

                    item {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .combinedClickable(
                                    onClick = onOpenDownloads,
                                    onLongClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        collectionMenuTarget = LibraryCollectionMenuTarget.Downloads
                                    }
                                )
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(56.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(
                                        Brush.linearGradient(
                                            listOf(colors.accent.copy(alpha = 0.85f), colors.surfaceElevated)
                                        )
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(Icons.Rounded.DownloadDone, contentDescription = null, tint = colors.onAccent, modifier = Modifier.size(26.dp))
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Downloaded Songs", style = MaterialTheme.typography.titleMedium, color = colors.textPrimary)
                                Text("${downloadedSongs.size} songs • Offline playback", style = MaterialTheme.typography.bodyMedium, color = colors.textSecondary)
                            }
                        }
                    }

                    items(playlists, key = { "pl_${it.id}" }) { playlist ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .combinedClickable(
                                    onClick = { onOpenPlaylist(playlist) },
                                    onLongClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        collectionMenuTarget = LibraryCollectionMenuTarget.UserPlaylist(playlist)
                                    }
                                )
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            ArtworkImage(
                                url = playlist.resolvedCoverUrl(),
                                contentDescription = playlist.name,
                                modifier = Modifier.size(56.dp),
                                shape = RoundedCornerShape(8.dp)
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(playlist.name, style = MaterialTheme.typography.titleMedium, color = colors.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    text = if (playlist.smart) "Smart playlist" else "${playlist.songs.size} songs",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = colors.textSecondary
                                )
                            }
                        }
                    }
                }

                1 -> {
                    if (downloadedSongs.isEmpty()) {
                        item {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(36.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Icon(Icons.Rounded.Download, contentDescription = null, tint = colors.textMuted, modifier = Modifier.size(44.dp))
                                Spacer(modifier = Modifier.height(12.dp))
                                Text("No downloaded songs yet", style = MaterialTheme.typography.titleMedium, color = colors.textPrimary)
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    "Tap the 3-dot menu on any song or the Download button on playlists to listen offline without internet.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = colors.textSecondary,
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                                )
                            }
                        }
                    } else {
                        item {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("${downloadedSongs.size} songs offline", style = MaterialTheme.typography.bodyMedium, color = colors.textSecondary)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(
                                        onClick = { onPlaySongs(downloadedSongs, 0, false) },
                                        colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.onAccent),
                                        shape = RoundedCornerShape(20.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                                    ) {
                                        Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text("Play", fontWeight = FontWeight.SemiBold)
                                    }
                                    OutlinedButton(
                                        onClick = { onPlaySongs(downloadedSongs, 0, true) },
                                        shape = RoundedCornerShape(20.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                                    ) {
                                        Icon(Icons.Rounded.Shuffle, contentDescription = null, tint = colors.textPrimary, modifier = Modifier.size(16.dp))
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text("Shuffle", color = colors.textPrimary)
                                    }
                                }
                            }
                        }
                        itemsIndexed(downloadedSongs, key = { _, s -> "dls_${s.id}" }) { idx, song ->
                            SongRow(
                                song = song,
                                isCurrent = playbackState.currentSong?.id == song.id,
                                isPlaying = playbackState.isPlaying,
                                isLiked = likedIds.contains(song.id),
                                isDownloaded = true,
                                onClick = { onPlaySongs(downloadedSongs, idx, false) },
                                onToggleLike = { onToggleLike(song) },
                                onMoreClick = { onMoreSong(song) }
                            )
                        }
                    }
                }

                2 -> {
                    if (follows.isEmpty()) {
                        item {
                            Text(
                                "Follow artists to see them here.",
                                color = colors.textSecondary,
                                modifier = Modifier.padding(24.dp)
                            )
                        }
                    } else {
                        items(follows, key = { "fol_${it.id}" }) { artist ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onOpenArtist(artist) }
                                    .padding(horizontal = 16.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                ArtworkImage(
                                    url = artist.resolvedImageUrl(),
                                    contentDescription = artist.name,
                                    modifier = Modifier.size(54.dp),
                                    shape = CircleShape,
                                    fallbackIcon = Icons.Rounded.Person
                                )
                                Spacer(modifier = Modifier.width(12.dp))
                                Text(artist.name, style = MaterialTheme.typography.titleMedium, color = colors.textPrimary)
                            }
                        }
                    }
                }

                3 -> {
                    if (history.isEmpty()) {
                        item {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(32.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Icon(Icons.Rounded.History, contentDescription = null, tint = colors.textMuted, modifier = Modifier.size(36.dp))
                                Spacer(modifier = Modifier.height(8.dp))
                                Text("No recently played tracks yet", color = colors.textSecondary)
                            }
                        }
                    } else {
                        val songs = history.map { it.song }
                        itemsIndexed(history, key = { i, e -> "hist_${i}_${e.song.id}" }) { idx, entry ->
                            SongRow(
                                song = entry.song,
                                isCurrent = playbackState.currentSong?.id == entry.song.id,
                                isPlaying = playbackState.isPlaying,
                                isLiked = likedIds.contains(entry.song.id),
                                isDownloaded = downloadedIds.contains(entry.song.id),
                                onClick = { onPlaySongs(songs, idx, false) },
                                onToggleLike = { onToggleLike(entry.song) },
                                onMoreClick = { onMoreSong(entry.song) }
                            )
                        }
                    }
                }

                4 -> {
                    if (friends.isEmpty()) {
                        item {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(32.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Icon(Icons.Rounded.Headphones, contentDescription = null, tint = colors.textMuted, modifier = Modifier.size(36.dp))
                                Spacer(modifier = Modifier.height(8.dp))
                                Text("No friends listening right now", color = colors.textSecondary)
                            }
                        }
                    } else {
                        val onlineGreen = Color(0xFF22C55E)
                        val idleAmber = Color(0xFFF59E0B)
                        items(friends, key = { "fr_${it.resolvedId}" }) { friend ->
                            val friendSong = friend.resolvedSong
                            val statusColor = when {
                                friend.isOffline -> colors.textMuted
                                friend.resolvedStatus == "idle" || friend.resolvedStatus == "away" -> idleAmber
                                else -> onlineGreen
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onOpenFriendProfile(friend) }
                                    .padding(horizontal = 16.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(modifier = Modifier.size(48.dp)) {
                                    ArtworkImage(
                                        url = friend.resolvedAvatarUrl(),
                                        contentDescription = friend.resolvedDisplayName,
                                        modifier = Modifier.fillMaxSize(),
                                        shape = CircleShape,
                                        fallbackIcon = Icons.Rounded.Person
                                    )
                                    Box(
                                        modifier = Modifier
                                            .size(12.dp)
                                            .align(Alignment.BottomEnd)
                                            .clip(CircleShape)
                                            .background(statusColor)
                                            .border(2.dp, colors.background, CircleShape)
                                    )
                                }
                                Spacer(modifier = Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            text = friend.resolvedDisplayName,
                                            style = MaterialTheme.typography.titleMedium,
                                            color = colors.textPrimary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false)
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(
                                            text = when {
                                                friend.isOffline -> "Offline"
                                                friend.resolvedStatus == "idle" || friend.resolvedStatus == "away" -> "Idle"
                                                else -> "Online"
                                            },
                                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                            color = statusColor
                                        )
                                    }
                                    if (!friend.isOffline) {
                                        Text(
                                            text = if (friendSong != null) "${friendSong.title} • ${friendSong.artist}" else "Online",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = statusColor,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                                if (!friend.isOffline && friendSong != null) {
                                    if (onListenAlongFriend != null) {
                                        IconButton(onClick = { onListenAlongFriend(friend) }) {
                                            Icon(
                                                imageVector = Icons.Rounded.Headphones,
                                                contentDescription = "Listen along with ${friend.resolvedDisplayName}",
                                                tint = colors.accent
                                            )
                                        }
                                    }
                                    IconButton(onClick = { onPlaySongs(listOf(friendSong), 0, false) }) {
                                        Icon(
                                            imageVector = Icons.Rounded.PlayArrow,
                                            contentDescription = "Listen to ${friendSong.title}",
                                            tint = onlineGreen
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        }
    }

    collectionMenuTarget?.let { target ->
        when (target) {
            LibraryCollectionMenuTarget.Liked -> {
                val allOffline = likes.isNotEmpty() && likes.all { downloadedIds.contains(it.id) || LocalTracksStore.isLocalSong(it) }
                val hasRemovable = likes.any { downloadedIds.contains(it.id) }
                CollectionOptionsSheet(
                    title = "Liked Songs",
                    subtitle = "${likes.size} songs",
                    coverUrl = likes.firstOrNull()?.resolvedCoverUrl(128),
                    hasSongs = likes.isNotEmpty(),
                    allDownloaded = allOffline,
                    hasRemovableDownloads = hasRemovable,
                    onDismiss = { collectionMenuTarget = null },
                    onPlay = { onPlaySongs(likes, 0, false) },
                    onShuffle = { onPlaySongs(likes, 0, true) },
                    onAddToQueue = { onAddCollectionToQueue(likes) },
                    onDownloadAll = { onDownloadCollection(likes) },
                    onRemoveDownloads = { onRemoveCollectionDownloads(likes) }
                )
            }
            LibraryCollectionMenuTarget.Downloads -> {
                CollectionOptionsSheet(
                    title = "Downloaded Songs",
                    subtitle = "${downloadedSongs.size} songs • Offline playback",
                    coverUrl = downloadedSongs.firstOrNull()?.resolvedCoverUrl(128),
                    hasSongs = downloadedSongs.isNotEmpty(),
                    allDownloaded = true,
                    hasRemovableDownloads = downloadedSongs.isNotEmpty(),
                    isDownloadsCollection = true,
                    onDismiss = { collectionMenuTarget = null },
                    onPlay = { onPlaySongs(downloadedSongs, 0, false) },
                    onShuffle = { onPlaySongs(downloadedSongs, 0, true) },
                    onAddToQueue = { onAddCollectionToQueue(downloadedSongs) },
                    onRemoveDownloads = onRemoveAllDownloads
                )
            }
            is LibraryCollectionMenuTarget.UserPlaylist -> {
                val pl = playlists.firstOrNull { it.id == target.playlist.id } ?: target.playlist
                val plSongs = pl.songs
                val isEditable = !pl.smart && !pl.isShared
                val allOffline = plSongs.isNotEmpty() && plSongs.all { downloadedIds.contains(it.id) || LocalTracksStore.isLocalSong(it) }
                val hasRemovable = plSongs.any { downloadedIds.contains(it.id) }
                CollectionOptionsSheet(
                    title = pl.name,
                    subtitle = if (pl.smart) "Smart playlist • ${plSongs.size} songs" else "${plSongs.size} songs",
                    coverUrl = pl.resolvedCoverUrl(),
                    hasSongs = plSongs.isNotEmpty(),
                    allDownloaded = allOffline,
                    hasRemovableDownloads = hasRemovable,
                    onDismiss = { collectionMenuTarget = null },
                    onPlay = { onPlaySongs(plSongs, 0, false) },
                    onShuffle = { onPlaySongs(plSongs, 0, true) },
                    onAddToQueue = { onAddCollectionToQueue(plSongs) },
                    onDownloadAll = { onDownloadCollection(plSongs) },
                    onRemoveDownloads = { onRemoveCollectionDownloads(plSongs) },
                    onRename = if (isEditable) { { renameTargetPlaylist = pl } } else null,
                    onDelete = if (isEditable) { { deleteTargetPlaylist = pl } } else null
                )
            }
        }
    }

    renameTargetPlaylist?.let { pl ->
        var newName by remember(pl.id) { mutableStateOf(pl.name) }
        AlertDialog(
            onDismissRequest = { renameTargetPlaylist = null },
            containerColor = colors.surfaceElevated,
            title = { Text("Rename playlist", color = colors.textPrimary) },
            text = {
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    singleLine = true
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val clean = newName.trim()
                    if (clean.isNotBlank()) {
                        onRenamePlaylist(pl, clean)
                        renameTargetPlaylist = null
                    }
                }) { Text("Save", color = colors.accent) }
            },
            dismissButton = {
                TextButton(onClick = { renameTargetPlaylist = null }) { Text("Cancel") }
            }
        )
    }

    deleteTargetPlaylist?.let { pl ->
        AlertDialog(
            onDismissRequest = { deleteTargetPlaylist = null },
            containerColor = colors.surfaceElevated,
            title = { Text("Delete this playlist?", color = colors.textPrimary) },
            text = { Text("This will remove \"${pl.name}\" from your Evi library.", color = colors.textSecondary) },
            confirmButton = {
                TextButton(onClick = {
                    val toDelete = pl
                    deleteTargetPlaylist = null
                    onDeletePlaylist(toDelete)
                }) { Text("Delete", color = Color(0xFFFF5A5A)) }
            },
            dismissButton = {
                TextButton(onClick = { deleteTargetPlaylist = null }) { Text("Cancel") }
            }
        )
    }

    if (showCreateDialog) {
        var name by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showCreateDialog = false },
            containerColor = colors.surfaceElevated,
            title = { Text("Create playlist", color = colors.textPrimary) },
            text = {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    placeholder = { Text("Playlist name") },
                    singleLine = true
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    if (name.isNotBlank()) {
                        onCreatePlaylist(name.trim())
                        showCreateDialog = false
                    }
                }) { Text("Create", color = colors.accent) }
            },
            dismissButton = {
                TextButton(onClick = { showCreateDialog = false }) { Text("Cancel") }
            }
        )
    }

    if (showImportDialog) {
        val mp3PickerLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.OpenMultipleDocuments()
        ) { selectedUris ->
            if (selectedUris.isNotEmpty()) {
                onStartMp3Import(selectedUris, importState.mp3PlaylistName)
            }
        }

        AlertDialog(
            onDismissRequest = {
                if (!importState.isImporting) {
                    onClearImportFeedback()
                }
                showImportDialog = false
            },
            containerColor = colors.surfaceElevated,
            title = { Text("Import playlist or MP3", color = colors.textPrimary) },
            text = {
                Column {
                    Text(
                        "Paste a Spotify, YouTube, YouTube Music, SoundCloud, Apple Music, or Deezer link:",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.textSecondary
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextField(
                        value = importState.urlInput,
                        onValueChange = { onUpdateImportInputs(it, null) },
                        enabled = !importState.isImporting,
                        placeholder = { Text("https://youtube.com/playlist?list=... or Spotify / SoundCloud") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    HorizontalDivider(color = colors.border, modifier = Modifier.padding(vertical = 14.dp))

                    Text(
                        "Or import MP3 files directly (plays count toward your stats):",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.textSecondary
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextField(
                        value = importState.mp3PlaylistName,
                        onValueChange = { onUpdateImportInputs(null, it) },
                        enabled = !importState.isImporting,
                        label = { Text("Playlist name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedButton(
                        enabled = !importState.isImporting,
                        onClick = {
                            mp3PickerLauncher.launch(arrayOf("audio/mpeg", "audio/mp3", "audio/*"))
                        },
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.AudioFile,
                            contentDescription = null,
                            tint = colors.accent,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Select MP3 files from device", color = colors.accent)
                    }

                    if (importState.isImporting) {
                        Spacer(modifier = Modifier.height(10.dp))
                        val progress = importState.progressFraction
                        if (progress != null) {
                            LinearProgressIndicator(
                                progress = { progress },
                                modifier = Modifier.fillMaxWidth(),
                                color = colors.accent,
                                trackColor = colors.surface
                            )
                        } else {
                            LinearProgressIndicator(
                                modifier = Modifier.fillMaxWidth(),
                                color = colors.accent,
                                trackColor = colors.surface
                            )
                        }
                    }
                    if (!importState.statusMessage.isNullOrBlank()) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(importState.statusMessage, color = colors.accent, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            },
            confirmButton = {
                val readyPlaylist = importState.completedPlaylist
                if (!importState.isImporting && readyPlaylist != null) {
                    TextButton(
                        onClick = {
                            onClearImportFeedback()
                            showImportDialog = false
                            onOpenPlaylist(readyPlaylist)
                        }
                    ) { Text("Open playlist", color = colors.accent) }
                } else {
                    TextButton(
                        enabled = !importState.isImporting && importState.urlInput.isNotBlank(),
                        onClick = { onStartUrlImport(importState.urlInput) }
                    ) { Text(if (importState.isImporting) "Importing..." else "Import", color = colors.accent) }
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        if (importState.isImporting) {
                            onCancelPlaylistImport()
                        } else {
                            onClearImportFeedback()
                            showImportDialog = false
                        }
                    }
                ) { Text(if (importState.isImporting) "Cancel" else "Close") }
            }
        )
    }
}
