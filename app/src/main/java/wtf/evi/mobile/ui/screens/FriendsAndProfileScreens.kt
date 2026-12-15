package wtf.evi.mobile.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CalendarToday
import androidx.compose.material.icons.rounded.Campaign
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Diamond
import androidx.compose.material.icons.rounded.EmojiEvents
import androidx.compose.material.icons.rounded.Explore
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Group
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.LocalFireDepartment
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PersonAdd
import androidx.compose.material.icons.rounded.PersonRemove
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Radio
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Repeat
import androidx.compose.material.icons.rounded.RepeatOne
import androidx.compose.material.icons.rounded.RocketLaunch
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.Verified
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.WorkspacePremium
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import wtf.evi.mobile.ListenAlongState
import wtf.evi.mobile.data.model.Artist
import wtf.evi.mobile.data.model.EVI_BASE_URL
import wtf.evi.mobile.data.model.FlairDef
import wtf.evi.mobile.data.model.FriendActionResponse
import wtf.evi.mobile.data.model.FriendItem
import wtf.evi.mobile.data.model.FriendRequest
import wtf.evi.mobile.data.model.FriendSuggestion
import wtf.evi.mobile.data.model.ProfilePlaylistSummary
import wtf.evi.mobile.data.model.ProfileResponse
import wtf.evi.mobile.data.model.ProfileUser
import wtf.evi.mobile.data.model.Song
import wtf.evi.mobile.data.model.User
import wtf.evi.mobile.player.PlaybackUiState
import wtf.evi.mobile.ui.components.ArtworkImage
import wtf.evi.mobile.ui.components.EviSwirlLogo
import wtf.evi.mobile.ui.components.OfficialBadgeIcons
import wtf.evi.mobile.ui.components.SongRow
import wtf.evi.mobile.ui.theme.LocalEviColors
import kotlin.math.roundToInt

private fun resolveEviMediaUrl(raw: String?): String {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isBlank()) return ""
    return if (trimmed.startsWith("http")) trimmed else "$EVI_BASE_URL$trimmed"
}

private fun formatListeningDuration(seconds: Long): String {
    val safe = seconds.coerceAtLeast(0L)
    if (safe < 60L) return "${safe}s"
    val mins = safe / 60L
    if (safe < 3600L) return "$mins min"
    val hours = safe / 3600.0
    return if (hours >= 100.0) {
        "${hours.roundToInt()} hr"
    } else {
        val tenths = (hours * 10.0).roundToInt() / 10.0
        if (tenths % 1.0 == 0.0) "${tenths.toInt()} hr" else "$tenths hr"
    }
}

@Composable
private fun StatusIndicatorDot(
    status: String,
    modifier: Modifier = Modifier,
    size: Dp = 11.dp
) {
    val colors = LocalEviColors.current
    val dotColor = when (status.lowercase()) {
        "online" -> Color(0xFF22C55E)
        "idle", "away" -> Color(0xFFF59E0B)
        else -> colors.textMuted
    }
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(dotColor)
            .border(2.dp, colors.surfaceElevated, CircleShape)
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FriendsScreen(
    user: User?,
    friends: List<FriendItem>,
    friendRequests: List<FriendRequest>,
    bottomPadding: Dp,
    onOpenSignIn: () -> Unit,
    onRefresh: suspend () -> Unit,
    onLoadSuggestions: suspend () -> List<FriendSuggestion>,
    onFriendAction: suspend (String, String) -> FriendActionResponse,
    onPlaySongs: (List<Song>, Int, Boolean) -> Unit,
    onOpenProfile: (String, String) -> Unit,
    onCopyToast: (String) -> Unit = {},
    listenAlongState: ListenAlongState? = null,
    onToggleListenAlong: (FriendItem) -> Unit = {}
) {
    val colors = LocalEviColors.current
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current

    var friendQuery by remember { mutableStateOf("") }
    var actionBusy by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    var suggestions by remember { mutableStateOf<List<FriendSuggestion>>(emptyList()) }

    LaunchedEffect(user?.id, friends.size) {
        if (user != null) {
            suggestions = onLoadSuggestions()
        } else {
            suggestions = emptyList()
        }
    }

    val sortedFriends = remember(friends) {
        friends.sortedWith(
            compareBy<FriendItem>(
                {
                    when {
                        it.isListeningNow && it.resolvedStatus == "online" -> 0
                        it.resolvedStatus == "online" -> 1
                        it.resolvedStatus == "idle" -> 2
                        else -> 3
                    }
                },
                { it.resolvedDisplayName.lowercase() }
            )
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 8.dp, top = 14.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Friends",
                style = MaterialTheme.typography.headlineLarge,
                color = colors.textPrimary,
                modifier = Modifier.weight(1f)
            )
            user?.code?.takeIf { it.isNotBlank() }?.let { myCode ->
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(18.dp))
                        .background(colors.surfaceElevated)
                        .clickable {
                            clipboard.setText(AnnotatedString(myCode))
                            onCopyToast("Copied friend code: $myCode")
                        }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = myCode,
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.textSecondary
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Icon(
                        imageVector = Icons.Rounded.ContentCopy,
                        contentDescription = "Copy friend code",
                        tint = colors.accent,
                        modifier = Modifier.size(14.dp)
                    )
                }
                Spacer(modifier = Modifier.width(4.dp))
            }
            if (user != null) {
                IconButton(
                    onClick = {
                        scope.launch {
                            refreshing = true
                            onRefresh()
                            suggestions = onLoadSuggestions()
                            refreshing = false
                        }
                    }
                ) {
                    if (refreshing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = colors.accent
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = "Refresh friends",
                            tint = colors.textPrimary
                        )
                    }
                }
            }
        }

        if (user == null) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                EviSwirlLogo(modifier = Modifier.size(48.dp), tint = colors.accent)
                Spacer(modifier = Modifier.height(14.dp))
                Text(
                    text = "Connect with friends",
                    style = MaterialTheme.typography.titleLarge,
                    color = colors.textPrimary
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "Sign in to see what your friends are listening to live, jump into their tracks, and view listening stats.",
                    color = colors.textSecondary,
                    style = MaterialTheme.typography.bodyMedium
                )
                Spacer(modifier = Modifier.height(18.dp))
                Button(
                    onClick = onOpenSignIn,
                    colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.onAccent),
                    shape = RoundedCornerShape(24.dp)
                ) {
                    Text("Sign in with Discord")
                }
            }
            return@Column
        }

        PullToRefreshBox(
            isRefreshing = refreshing,
            onRefresh = {
                scope.launch {
                    refreshing = true
                    onRefresh()
                    suggestions = onLoadSuggestions()
                    refreshing = false
                }
            },
            modifier = Modifier.fillMaxSize()
        ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = bottomPadding + 20.dp)
        ) {
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = friendQuery,
                        onValueChange = { friendQuery = it },
                        placeholder = { Text("Add friend by code or username", color = colors.textMuted) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = {
                            val target = friendQuery.trim()
                            if (target.isNotEmpty() && !actionBusy) {
                                scope.launch {
                                    actionBusy = true
                                    val res = onFriendAction("request", target)
                                    if (res.ok) friendQuery = ""
                                    actionBusy = false
                                }
                            }
                        }),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = colors.accent,
                            unfocusedBorderColor = colors.surfaceElevated,
                            focusedTextColor = colors.textPrimary,
                            unfocusedTextColor = colors.textPrimary
                        ),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Button(
                        enabled = friendQuery.isNotBlank() && !actionBusy,
                        onClick = {
                            val target = friendQuery.trim()
                            if (target.isNotEmpty()) {
                                scope.launch {
                                    actionBusy = true
                                    val res = onFriendAction("request", target)
                                    if (res.ok) friendQuery = ""
                                    actionBusy = false
                                }
                            }
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colors.accent,
                            contentColor = colors.onAccent
                        ),
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 14.dp)
                    ) {
                        Icon(Icons.Rounded.PersonAdd, contentDescription = "Add friend", modifier = Modifier.size(18.dp))
                    }
                }
            }

            if (friendRequests.isNotEmpty()) {
                item {
                    Text(
                        text = "Requests (${friendRequests.size})",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = colors.textPrimary,
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 6.dp)
                    )
                }
                items(friendRequests, key = { "req_${it.direction}_${it.user.id}" }) { req ->
                    val target = req.user.code.ifBlank { req.user.id }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 6.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(colors.surfaceElevated)
                            .clickable { onOpenProfile(target, req.user.label) }
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        ArtworkImage(
                            url = req.user.resolvedAvatarUrl(128),
                            contentDescription = req.user.label,
                            modifier = Modifier.size(44.dp),
                            shape = CircleShape,
                            fallbackIcon = Icons.Rounded.Person
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = req.user.label,
                                style = MaterialTheme.typography.titleMedium,
                                color = colors.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = if (req.direction == "incoming") "Incoming request" else "Sent request",
                                style = MaterialTheme.typography.labelMedium,
                                color = colors.textSecondary
                            )
                        }
                        if (req.direction == "incoming") {
                            IconButton(
                                enabled = !actionBusy,
                                onClick = {
                                    scope.launch {
                                        actionBusy = true
                                        onFriendAction("accept", target)
                                        actionBusy = false
                                    }
                                }
                            ) {
                                Icon(Icons.Rounded.Check, contentDescription = "Accept", tint = colors.accent)
                            }
                            IconButton(
                                enabled = !actionBusy,
                                onClick = {
                                    scope.launch {
                                        actionBusy = true
                                        onFriendAction("decline", target)
                                        actionBusy = false
                                    }
                                }
                            ) {
                                Icon(Icons.Rounded.Close, contentDescription = "Decline", tint = colors.textSecondary)
                            }
                        } else {
                            TextButton(
                                enabled = !actionBusy,
                                onClick = {
                                    scope.launch {
                                        actionBusy = true
                                        onFriendAction("cancel", target)
                                        actionBusy = false
                                    }
                                }
                            ) {
                                Text("Cancel", color = colors.textSecondary)
                            }
                        }
                    }
                }
            }

            item {
                val activeCount = sortedFriends.count { !it.isOffline }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = if (sortedFriends.isEmpty()) "Your friends" else "Your friends (${sortedFriends.size})",
                        style = MaterialTheme.typography.titleLarge,
                        color = colors.textPrimary
                    )
                    if (activeCount > 0) {
                        Text(
                            text = "$activeCount online",
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.accent
                        )
                    }
                }
            }

            if (sortedFriends.isEmpty()) {
                item {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 24.dp, vertical = 28.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Group,
                            contentDescription = null,
                            tint = colors.textMuted,
                            modifier = Modifier.size(40.dp)
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = "No friends added yet",
                            style = MaterialTheme.typography.titleMedium,
                            color = colors.textPrimary
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Share your friend code or enter a friend's username/code above.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.textSecondary
                        )
                    }
                }
            } else {
                items(sortedFriends, key = { "friend_${it.resolvedId}" }) { friend ->
                    val isFollowingLive = listenAlongState != null && (
                        listenAlongState.targetId == friend.resolvedId ||
                            (friend.resolvedCode.isNotBlank() && listenAlongState.targetCode.equals(friend.resolvedCode, ignoreCase = true))
                        )
                    FriendActivityCard(
                        friend = friend,
                        isFollowingLive = isFollowingLive,
                        onOpenProfile = {
                            onOpenProfile(friend.resolvedCode, friend.resolvedDisplayName)
                        },
                        onPlayTrack = { song ->
                            onPlaySongs(listOf(song), 0, false)
                        },
                        onToggleListenAlong = { onToggleListenAlong(friend) }
                    )
                }
            }

            if (suggestions.isNotEmpty()) {
                item {
                    Text(
                        text = "People you may know",
                        style = MaterialTheme.typography.titleLarge,
                        color = colors.textPrimary,
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 22.dp, bottom = 8.dp)
                    )
                }
                items(suggestions, key = { "sug_${it.user.id}" }) { sug ->
                    val target = sug.user.code.ifBlank { sug.user.id }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 5.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(colors.surfaceElevated)
                            .clickable { onOpenProfile(target, sug.user.label) }
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        ArtworkImage(
                            url = sug.user.resolvedAvatarUrl(128),
                            contentDescription = sug.user.label,
                            modifier = Modifier.size(46.dp),
                            shape = CircleShape,
                            fallbackIcon = Icons.Rounded.Person
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = sug.user.label,
                                style = MaterialTheme.typography.titleMedium,
                                color = colors.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = if (sug.mutual > 0) "${sug.mutual} mutual friends" else "@${sug.user.username}",
                                style = MaterialTheme.typography.labelMedium,
                                color = colors.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        OutlinedButton(
                            enabled = !actionBusy,
                            onClick = {
                                scope.launch {
                                    actionBusy = true
                                    val res = onFriendAction("request", target)
                                    if (res.ok) {
                                        suggestions = suggestions.filterNot { it.user.id == sug.user.id }
                                    }
                                    actionBusy = false
                                }
                            },
                            shape = RoundedCornerShape(20.dp),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                        ) {
                            Text("Add", color = colors.accent)
                        }
                    }
                }
            }
        }
        }
    }
}

@Composable
private fun FriendActivityCard(
    friend: FriendItem,
    isFollowingLive: Boolean,
    onOpenProfile: () -> Unit,
    onPlayTrack: (Song) -> Unit,
    onToggleListenAlong: () -> Unit
) {
    val colors = LocalEviColors.current
    val currentSong = friend.resolvedSong
    val statusText = when {
        friend.isOffline -> "Offline"
        currentSong != null && friend.nowPlaying?.playing == false -> "Paused"
        currentSong != null -> "Online • Listening"
        friend.resolvedStatus == "idle" || friend.resolvedStatus == "away" -> "Idle"
        else -> "Online"
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 5.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(colors.surfaceElevated)
            .clickable(onClick = onOpenProfile)
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(modifier = Modifier.size(50.dp)) {
            ArtworkImage(
                url = friend.resolvedAvatarUrl(128),
                contentDescription = friend.resolvedDisplayName,
                modifier = Modifier.fillMaxSize(),
                shape = CircleShape,
                fallbackIcon = Icons.Rounded.Person
            )
            StatusIndicatorDot(
                status = friend.resolvedStatus,
                modifier = Modifier.align(Alignment.BottomEnd)
            )
        }

        Spacer(modifier = Modifier.width(12.dp))

        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = friend.resolvedDisplayName,
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = colors.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = when {
                        friend.isOffline -> colors.textMuted
                        friend.resolvedStatus == "idle" || friend.resolvedStatus == "away" -> Color(0xFFF59E0B)
                        else -> Color(0xFF22C55E)
                    }
                )
            }

            if (!friend.isOffline && currentSong != null) {
                Spacer(modifier = Modifier.height(3.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ArtworkImage(
                        url = currentSong.resolvedCoverUrl(128),
                        contentDescription = currentSong.title,
                        modifier = Modifier.size(22.dp),
                        shape = RoundedCornerShape(4.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "${currentSong.title} • ${currentSong.artist}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            } else if (!friend.isOffline) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "Not playing music right now",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.textMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        if (!friend.isOffline && currentSong != null) {
            Spacer(modifier = Modifier.width(6.dp))
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(18.dp))
                    .background(if (isFollowingLive) colors.accent else colors.accent.copy(alpha = 0.14f))
                    .clickable(onClick = onToggleListenAlong)
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                contentAlignment = Alignment.Center
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Rounded.Headphones,
                        contentDescription = if (isFollowingLive) "Stop listening along" else "Listen along",
                        tint = if (isFollowingLive) colors.onAccent else colors.accent,
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = if (isFollowingLive) "Following" else "Along",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                        color = if (isFollowingLive) colors.onAccent else colors.accent,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
            Spacer(modifier = Modifier.width(6.dp))
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(CircleShape)
                    .background(colors.accent.copy(alpha = 0.16f))
                    .clickable { onPlayTrack(currentSong) },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.PlayArrow,
                    contentDescription = "Listen to ${currentSong.title}",
                    tint = colors.accent,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

data class EviBadgeUi(
    val id: String,
    val title: String,
    val description: String,
    val category: String,
    val icon: ImageVector,
    val tint: Color
)

internal object EviBadgeRegistry {
    internal fun iconForKey(key: String): ImageVector = when (key.lowercase()) {
        "headphones" -> OfficialBadgeIcons.Headphones
        "flame", "fire" -> OfficialBadgeIcons.Flame
        "trophy", "laurel" -> OfficialBadgeIcons.Trophy
        "diamond" -> OfficialBadgeIcons.Diamond
        "star" -> OfficialBadgeIcons.Star
        "sparkle", "sparkles", "spark" -> OfficialBadgeIcons.Spark
        "compass" -> OfficialBadgeIcons.Compass
        "rocket" -> OfficialBadgeIcons.Rocket
        "globe", "saturn" -> OfficialBadgeIcons.Globe
        "target", "infinity" -> OfficialBadgeIcons.Target
        "playlist" -> OfficialBadgeIcons.Playlist
        "library" -> OfficialBadgeIcons.Library
        "medal" -> OfficialBadgeIcons.Medal
        "heart", "fan" -> OfficialBadgeIcons.Heart
        "bolt" -> OfficialBadgeIcons.Flame
        "users" -> OfficialBadgeIcons.Users
        "share" -> OfficialBadgeIcons.Share
        "jam", "radio" -> OfficialBadgeIcons.Jam
        "music", "listener", "note" -> OfficialBadgeIcons.Note
        "repeat", "repeatone" -> OfficialBadgeIcons.RepeatOne
        "flag", "megaphone" -> OfficialBadgeIcons.Flag
        "code", "dev" -> OfficialBadgeIcons.Code
        "beta", "early" -> OfficialBadgeIcons.Beta
        "shield", "staff", "mod", "admin" -> OfficialBadgeIcons.Shield
        "bug" -> OfficialBadgeIcons.Bug
        "crown", "owner" -> OfficialBadgeIcons.Crown
        "verified", "check", "tick" -> OfficialBadgeIcons.Tick
        "profile" -> OfficialBadgeIcons.Profile
        else -> OfficialBadgeIcons.Star
    }

    private fun colorForFlair(name: String): Color = when (name.lowercase()) {
        "sky", "blue" -> Color(0xFF38BDF8)
        "amber", "gold", "yellow" -> Color(0xFFFBBF24)
        "rose", "pink" -> Color(0xFFF472B6)
        "violet", "purple" -> Color(0xFFA78BFA)
        "emerald", "green" -> Color(0xFF34D399)
        "red", "orange" -> Color(0xFFFB7185)
        else -> Color(0xFF60A5FA)
    }

    private val badgesById: Map<String, EviBadgeUi> = buildMap {
        fun add(id: String, name: String, desc: String, group: String, iconKey: String, hex: Long) {
            put(id, EviBadgeUi(id, name, desc, group, iconForKey(iconKey), Color(hex)))
        }
        add("listener.10", "First Spin", "Played 10 songs", "Listener", "music", 0xFF8AA1FF)
        add("listener.100", "Regular", "Played 100 songs", "Listener", "headphones", 0xFF7C8CFF)
        add("listener.1000", "Devoted", "Played 1,000 songs", "Listener", "headphones", 0xFFFF8A5B)
        add("listener.10000", "Evi Legend", "Played 10,000 songs", "Listener", "flame", 0xFFFFD66B)
        add("listener.50000", "Immortal", "Played 50,000 songs", "Listener", "trophy", 0xFFB388FF)
        add("listener.100000", "Eternal", "Played 100,000 songs. Genuinely unreal.", "Listener", "diamond", 0xFFFFE7A0)

        add("explorer.50", "Explorer", "Heard 50 different songs", "Explorer", "star", 0xFF7FD0C4)
        add("explorer.250", "Voyager", "Heard 250 different songs", "Explorer", "compass", 0xFF46C2B3)
        add("explorer.1000", "Cartographer", "Heard 1,000 different songs", "Explorer", "rocket", 0xFF1AA899)
        add("explorer.5000", "Omnivore", "Heard 5,000 different songs. No genre is safe.", "Explorer", "globe", 0xFF0E8F82)

        add("curator.1", "Curator", "Made your first playlist", "Curator", "target", 0xFF9EEBC1)
        add("curator.5", "Selector", "Made 5 playlists", "Curator", "playlist", 0xFF56D9A4)
        add("curator.25", "Archivist", "Made 25 playlists", "Curator", "playlist", 0xFF22C08A)
        add("curator.50", "Maestro", "Made 50 playlists", "Curator", "library", 0xFF13A574)
        add("curator.100", "Grandmaster", "Made 100 playlists. A library unto yourself.", "Curator", "medal", 0xFF0A8F63)

        add("tastemaker.10", "Tastemaker", "Liked 10 songs", "Tastemaker", "heart", 0xFFFF7FAA)
        add("tastemaker.100", "Connoisseur", "Liked 100 songs", "Tastemaker", "heart", 0xFFFF5D92)
        add("tastemaker.500", "Devotee", "Liked 500 songs", "Tastemaker", "sparkle", 0xFFFF3D82)
        add("tastemaker.1000", "Obsessed", "Liked 1,000 songs. Pure devotion.", "Tastemaker", "bolt", 0xFFFF2D76)

        add("social.first-friend", "Friend Made", "Added your first friend", "Social", "users", 0xFF8EC8FF)
        add("social.friends.10", "Connected", "Made 10 friends", "Social", "users", 0xFF6BB6FF)
        add("social.friends.50", "Socialite", "Made 50 friends", "Social", "users", 0xFF4AA0FF)
        add("social.first-share", "Sharer", "Shared a song", "Social", "share", 0xFFA8A0FF)
        add("social.shares.25", "Evangelist", "Shared 25 songs", "Social", "share", 0xFF8C80FF)
        add("social.jam-host", "Session Host", "Hosted Listen Together", "Social", "jam", 0xFFFFB37C)

        listOf(
            Triple(10, "First Crowd", 0xFF8ED8CF),
            Triple(100, "Full House", 0xFF53C4A2),
            Triple(500, "Sold Out", 0xFF59BBFF),
            Triple(1000, "On the Bill", 0xFF889BFF),
            Triple(5000, "Headliner", 0xFFCE90FF),
            Triple(10000, "Main Stage", 0xFFFF917B),
            Triple(50000, "Arena Tour", 0xFFEE77A9),
            Triple(100000, "World Tour", 0xFFFFCC68),
            Triple(1000000, "Hall of Fame", 0xFFFFE19E)
        ).forEach { (n, name, hex) ->
            add("audience.$n", name, "Reached $n BioLink views", "Audience", "trophy", hex)
        }

        listOf(
            Triple(1, "Soundcheck", 0xFF9EC1FB),
            Triple(10, "Long Play", 0xFF95DBB7),
            Triple(24, "Around the Clock", 0xFF7FC8FC),
            Triple(100, "Heavy Rotation", 0xFFF7A363),
            Triple(500, "Airwave Rider", 0xFFBB90FA),
            Triple(1000, "Gold Record", 0xFFF3C15F),
            Triple(5000, "Platinum Record", 0xFFA7DCEA),
            Triple(10000, "Endless Play", 0xFFE4B7FF)
        ).forEach { (n, name, hex) ->
            add("airtime.$n", name, "Listened for $n ${if (n == 1) "hour" else "hours"} on Evi", "Airtime", "headphones", hex)
        }

        listOf(
            Triple(1, "First Fan Club", 0xFF82C6FC),
            Triple(10, "Front Row", 0xFF85DFBD),
            Triple(50, "Backstage Pass", 0xFFE59DCB),
            Triple(100, "Talent Scout", 0xFFF2A14E),
            Triple(500, "Festival Booker", 0xFFFFCF81)
        ).forEach { (n, name, hex) ->
            add("fan.$n", name, "Followed $n ${if (n == 1) "artist" else "artists"}", "Fan", "fan", hex)
        }

        listOf(
            Triple(5, "One More Time", 0xFF8FCBFB),
            Triple(25, "On Repeat", 0xFFCC9AF6),
            Triple(100, "Personal Anthem", 0xFFFF9490),
            Triple(500, "Worn Grooves", 0xFFFFC591),
            Triple(1000, "Forever Track", 0xFFFFDA79)
        ).forEach { (n, name, hex) ->
            add("encore.$n", name, "Chose the same song $n times, excluding autoplay", "Encore", "repeatone", hex)
        }

        listOf(
            Triple(30, "Regular Guest", 0xFF96D6BF),
            Triple(180, "Season Pass", 0xFFE0AEEF),
            Triple(365, "First Anniversary", 0xFFFEA868),
            Triple(730, "Resident", 0xFFFFCF68)
        ).forEach { (n, name, hex) ->
            add("member.$n", name, "Been on Evi for $n days", "Membership", "calendar", hex)
        }

        listOf(
            Triple(100, "On Air", 0xFFFC996D),
            Triple(500, "Radio Host", 0xFFFF8AA5),
            Triple(1000, "Syndicated", 0xFFFACA67)
        ).forEach { (n, name, hex) ->
            add("broadcast.$n", name, "Sent $n song shares", "Broadcast", "megaphone", hex)
        }
    }

    fun badgeForId(id: String): EviBadgeUi {
        badgesById[id]?.let { return it }
        val pretty = id.replace('.', ' ').replace('-', ' ')
            .split(' ')
            .filter { it.isNotBlank() }
            .joinToString(" ") { it.replaceFirstChar { c -> c.uppercase() } }
            .ifBlank { "Evi Badge" }
        return EviBadgeUi(
            id = id,
            title = pretty,
            description = "Earned milestone badge ($id) on Evi.",
            category = "Achievement",
            icon = Icons.Rounded.WorkspacePremium,
            tint = Color(0xFF94A3B8)
        )
    }

    fun flairToUi(flair: FlairDef): EviBadgeUi = EviBadgeUi(
        id = "flair_${flair.id}",
        title = flair.label.ifBlank { flair.id.replaceFirstChar { it.uppercase() } },
        description = flair.desc.ifBlank { "Special profile flair granted on Evi." },
        category = "Flair",
        icon = iconForKey(flair.icon.ifBlank { flair.id }),
        tint = colorForFlair(flair.color)
    )

    fun fallbackFlairToUi(flairId: String): EviBadgeUi = when (flairId.lowercase()) {
        "early" -> EviBadgeUi("flair_early", "Early Access", "Joined during the early-access period.", "Flair", OfficialBadgeIcons.Rocket, Color(0xFF38BDF8))
        "dev" -> EviBadgeUi("flair_dev", "Developer", "Core Evi developer and contributor.", "Flair", OfficialBadgeIcons.Code, Color(0xFFA78BFA))
        "beta" -> EviBadgeUi("flair_beta", "Beta Tester", "Helps test early releases of Evi.", "Flair", OfficialBadgeIcons.Beta, Color(0xFF38BDF8))
        "bug" -> EviBadgeUi("flair_bug", "Bug Hunter", "Reported verified issues to improve Evi.", "Flair", OfficialBadgeIcons.Bug, Color(0xFFF59E0B))
        "owner" -> EviBadgeUi("flair_owner", "Owner", "Creator and owner of Evi.", "Flair", OfficialBadgeIcons.Crown, Color(0xFFFBBF24))
        "admin", "staff", "mod" -> EviBadgeUi("flair_$flairId", flairId.replaceFirstChar { it.uppercase() }, "Official Evi team member.", "Flair", OfficialBadgeIcons.Shield, Color(0xFF34D399))
        else -> EviBadgeUi("flair_$flairId", flairId.replaceFirstChar { it.uppercase() }, "Special profile flair granted on Evi.", "Flair", OfficialBadgeIcons.Tick, Color(0xFF60A5FA))
    }

    val premiumBadge = EviBadgeUi(
        id = "premium",
        title = "Evi Premium",
        description = "Supports Evi and unlocks expanded profile customization (up to 20 featured badges).",
        category = "Membership",
        icon = OfficialBadgeIcons.Star,
        tint = Color(0xFFFBBF24)
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ProfileScreen(
    isOwnTab: Boolean,
    codeOrId: String,
    nameHint: String,
    currentUser: User?,
    likedIds: Set<String>,
    downloadedIds: Set<String>,
    playbackState: PlaybackUiState,
    bottomPadding: Dp,
    onBack: (() -> Unit)? = null,
    onOpenSignIn: () -> Unit = {},
    onOpenSettings: () -> Unit = {},
    onLoadOwnProfile: (suspend (User) -> Result<ProfileResponse>)? = null,
    onLoadProfile: suspend (String) -> Result<ProfileResponse>,
    onLoadFlairs: suspend (String) -> List<FlairDef> = { emptyList() },
    onFriendAction: suspend (String, String) -> FriendActionResponse,
    onPlaySongs: (List<Song>, Int, Boolean) -> Unit,
    onToggleLike: (Song) -> Unit,
    onMoreSong: (Song) -> Unit,
    onOpenArtist: (Artist) -> Unit,
    onOpenPublicPlaylist: (ProfilePlaylistSummary) -> Unit = {},
    onOpenProfile: (String, String) -> Unit,
    onCopyToast: (String) -> Unit = {},
    friendsList: List<FriendItem> = emptyList(),
    showRepeatPlaysInRecent: Boolean = false,
    listenAlongState: ListenAlongState? = null,
    onStartListenAlong: (FriendItem?, ProfileUser, Song?, Boolean, Long) -> Unit = { _, _, _, _, _ -> },
    onStopListenAlong: () -> Unit = {}
) {
    val colors = LocalEviColors.current
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current

    var loading by remember(isOwnTab, codeOrId, currentUser?.id) { mutableStateOf(true) }
    var refreshing by remember(isOwnTab, codeOrId, currentUser?.id) { mutableStateOf(false) }
    var profile by remember(isOwnTab, codeOrId, currentUser?.id) { mutableStateOf<ProfileResponse?>(null) }
    var flairs by remember(isOwnTab, codeOrId, currentUser?.id) { mutableStateOf<List<FlairDef>>(emptyList()) }
    var selectedBadge by remember { mutableStateOf<EviBadgeUi?>(null) }
    var badgesExpanded by remember(isOwnTab, codeOrId) { mutableStateOf(false) }
    var error by remember(isOwnTab, codeOrId, currentUser?.id) { mutableStateOf<String?>(null) }
    var showAllTopSongs by remember(isOwnTab, codeOrId) { mutableStateOf(false) }
    var actionBusy by remember { mutableStateOf(false) }
    var reloadNonce by remember { mutableIntStateOf(0) }

    LaunchedEffect(isOwnTab, codeOrId, currentUser?.id, reloadNonce) {
        if (isOwnTab && currentUser == null) {
            loading = false
            refreshing = false
            profile = null
            flairs = emptyList()
            error = null
            return@LaunchedEffect
        }
        if (profile == null) loading = true else refreshing = true
        error = null
        val result = if (isOwnTab && currentUser != null && onLoadOwnProfile != null) {
            onLoadOwnProfile(currentUser)
        } else {
            onLoadProfile(codeOrId)
        }
        result.onSuccess { loaded ->
            profile = loaded
            error = null
            if (loaded.user.id.isNotBlank()) {
                flairs = runCatching { onLoadFlairs(loaded.user.id) }.getOrDefault(emptyList())
            }
        }.onFailure {
            error = it.message ?: "Couldn't load profile"
        }
        loading = false
        refreshing = false
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (!isOwnTab && onBack != null) {
                IconButton(onClick = onBack) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "Back",
                        tint = colors.textPrimary
                    )
                }
            } else {
                Spacer(modifier = Modifier.width(8.dp))
            }
            Text(
                text = when {
                    isOwnTab -> "Profile"
                    profile != null -> profile!!.user.label
                    nameHint.isNotBlank() -> nameHint
                    else -> "User profile"
                },
                style = MaterialTheme.typography.titleLarge,
                color = colors.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (currentUser != null || !isOwnTab) {
                IconButton(onClick = { reloadNonce++ }) {
                    Icon(Icons.Rounded.Refresh, contentDescription = "Refresh profile", tint = colors.textPrimary)
                }
            }
            if (isOwnTab) {
                IconButton(onClick = onOpenSettings) {
                    Icon(Icons.Rounded.Settings, contentDescription = "Settings", tint = colors.textPrimary)
                }
            }
        }

        if (isOwnTab && currentUser == null) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                EviSwirlLogo(modifier = Modifier.size(48.dp), tint = colors.accent)
                Spacer(modifier = Modifier.height(14.dp))
                Text("Sign in to see your profile", style = MaterialTheme.typography.titleLarge, color = colors.textPrimary)
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "Track your hours listened, top songs, top artists, public playlists, and friend code.",
                    color = colors.textSecondary,
                    style = MaterialTheme.typography.bodyMedium
                )
                Spacer(modifier = Modifier.height(18.dp))
                Button(
                    onClick = onOpenSignIn,
                    colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.onAccent),
                    shape = RoundedCornerShape(24.dp)
                ) {
                    Text("Sign in with Discord")
                }
            }
            return@Column
        }

        if (loading && profile == null) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator(color = colors.accent)
            }
            return@Column
        }

        val data = profile
        if (data == null) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Text(error ?: "Profile unavailable", color = colors.textSecondary)
                Spacer(modifier = Modifier.height(12.dp))
                TextButton(onClick = { reloadNonce++ }) {
                    Icon(Icons.Rounded.Refresh, contentDescription = null)
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Retry", color = colors.accent)
                }
            }
            return@Column
        }

        val topSongs = data.taste?.tracks.orEmpty()
        val visibleTopSongs = if (showAllTopSongs) topSongs else topSongs.take(5)
        val topArtists = data.taste?.artists.orEmpty()
        val matchedFriend = remember(friendsList, data.user.id, data.user.code, codeOrId) {
            friendsList.firstOrNull { fr ->
                !fr.isOffline && (
                    fr.resolvedId == data.user.id ||
                        (codeOrId.isNotBlank() && fr.resolvedCode.equals(codeOrId, ignoreCase = true)) ||
                        (data.user.code.isNotBlank() && fr.resolvedCode.equals(data.user.code, ignoreCase = true))
                    )
            }
        }
        val nowPlayingSong = data.nowPlaying?.song?.takeIf { it.id.isNotBlank() }?.toSong()
            ?: matchedFriend?.resolvedSong
        val nowPlayingIsActive = data.nowPlaying?.playing
            ?: (matchedFriend?.nowPlaying?.playing ?: (matchedFriend?.playing ?: false))
        val nowPlayingPositionMs = data.nowPlaying?.positionMs ?: matchedFriend?.nowPlaying?.positionMs ?: 0L
        val avatarPresenceStatus = when {
            data.nowPlaying != null -> if (data.nowPlaying.playing) "online" else "idle"
            matchedFriend != null && !matchedFriend.isOffline -> matchedFriend.resolvedStatus
            else -> ""
        }
        val isListeningAlongToProfile = listenAlongState != null && (
            listenAlongState.targetId == data.user.id ||
                (data.user.code.isNotBlank() && listenAlongState.targetCode.equals(data.user.code, ignoreCase = true))
            )

        val earnedBadges = remember(data.badges.earned, data.prefs.featuredBadges, data.user.premium) {
            val earnedSet = data.badges.earned.toSet()
            val limit = if (data.user.premium) 20 else 5
            val featured = data.prefs.featuredBadges
                .filter { it in earnedSet }
                .map { EviBadgeRegistry.badgeForId(it) }
            val ordered = if (featured.isNotEmpty()) {
                featured
            } else {
                data.badges.earned.map { EviBadgeRegistry.badgeForId(it) }
            }
            ordered.take(limit)
        }

        val flairBadges = remember(flairs, data.user.flairs, data.user.premium) {
            buildList {
                if (flairs.isNotEmpty()) {
                    flairs.sortedBy { it.sortOrder }.forEach { add(EviBadgeRegistry.flairToUi(it)) }
                } else {
                    data.user.flairs.forEach { add(EviBadgeRegistry.fallbackFlairToUi(it)) }
                }
                if (data.user.premium) {
                    add(EviBadgeRegistry.premiumBadge)
                }
            }.distinctBy { it.id }
        }

        PullToRefreshBox(
            isRefreshing = refreshing,
            onRefresh = {
                refreshing = true
                reloadNonce++
            },
            modifier = Modifier.fillMaxSize()
        ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = bottomPadding + 24.dp)
        ) {
            // Banner & Avatar Hero
            item {
                Column(modifier = Modifier.fillMaxWidth()) {
                    val bannerUrl = resolveEviMediaUrl(data.prefs.banner)
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(110.dp)
                            .background(
                                Brush.horizontalGradient(
                                    listOf(colors.accent.copy(alpha = 0.35f), colors.surfaceElevated)
                                )
                            )
                    ) {
                        if (bannerUrl.isNotBlank()) {
                            ArtworkImage(
                                url = bannerUrl,
                                contentDescription = "Banner",
                                modifier = Modifier.fillMaxSize(),
                                shape = RoundedCornerShape(0.dp)
                            )
                        }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(modifier = Modifier.size(72.dp)) {
                            ArtworkImage(
                                url = data.user.resolvedAvatarUrl(256),
                                contentDescription = data.user.label,
                                modifier = Modifier.fillMaxSize(),
                                shape = CircleShape,
                                fallbackIcon = Icons.Rounded.Person
                            )
                            if (avatarPresenceStatus.isNotBlank()) {
                                StatusIndicatorDot(
                                    status = avatarPresenceStatus,
                                    modifier = Modifier.align(Alignment.BottomEnd),
                                    size = 14.dp
                                )
                            }
                        }
                        Spacer(modifier = Modifier.width(14.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = data.user.label,
                                style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                                color = colors.textPrimary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (data.user.username.isNotBlank()) {
                                Text(
                                    text = "@${data.user.username}",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = colors.textSecondary
                                )
                            }
                            Spacer(modifier = Modifier.height(6.dp))
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = "${formatListeningDuration(data.listening.seconds)} listened",
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = colors.accent
                                )
                                data.user.code.takeIf { it.isNotBlank() }?.let { code ->
                                    Row(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(14.dp))
                                            .background(colors.surfaceElevated)
                                            .clickable {
                                                clipboard.setText(AnnotatedString(code))
                                                onCopyToast("Copied code: $code")
                                            }
                                            .padding(horizontal = 8.dp, vertical = 3.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = code,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = colors.textSecondary
                                        )
                                        Spacer(modifier = Modifier.width(3.dp))
                                        Icon(
                                            imageVector = Icons.Rounded.ContentCopy,
                                            contentDescription = "Copy friend code",
                                            tint = colors.textSecondary,
                                            modifier = Modifier.size(11.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    if (data.prefs.bio.isNotBlank()) {
                        Text(
                            text = data.prefs.bio,
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.textSecondary,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp)
                        )
                    }

                    val allProfileBadges = remember(flairBadges, earnedBadges) {
                        (flairBadges + earnedBadges).distinctBy { it.id }
                    }
                    if (allProfileBadges.isNotEmpty()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 6.dp, bottom = 4.dp)
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "Badges (${allProfileBadges.size})",
                                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                                    color = colors.textSecondary
                                )
                                if (allProfileBadges.size > 3) {
                                    Text(
                                        text = if (badgesExpanded) "Collapse" else "Show all",
                                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                        color = colors.accent,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(10.dp))
                                            .clickable { badgesExpanded = !badgesExpanded }
                                            .padding(horizontal = 8.dp, vertical = 3.dp)
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.height(6.dp))
                            if (badgesExpanded) {
                                FlowRow(
                                    modifier = Modifier.padding(horizontal = 16.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    allProfileBadges.forEach { badge ->
                                        ProfileBadgeChip(badge = badge, textColor = colors.textPrimary) {
                                            selectedBadge = badge
                                        }
                                    }
                                }
                            } else {
                                LazyRow(
                                    contentPadding = PaddingValues(horizontal = 16.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    items(allProfileBadges, key = { "b_${it.id}" }) { badge ->
                                        ProfileBadgeChip(badge = badge, textColor = colors.textPrimary) {
                                            selectedBadge = badge
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Action row: Play top songs + Friendship actions
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (topSongs.isNotEmpty()) {
                            Button(
                                onClick = {
                                    onPlaySongs(topSongs.map { it.song.toSong() }, 0, false)
                                },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = colors.accent,
                                    contentColor = colors.onAccent
                                ),
                                shape = RoundedCornerShape(22.dp)
                            ) {
                                Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Play top songs")
                            }
                        }

                        if (!data.viewer.self) {
                            val target = data.user.code.ifBlank { data.user.id }
                            when {
                                data.viewer.friends -> {
                                    OutlinedButton(
                                        enabled = !actionBusy,
                                        onClick = {
                                            scope.launch {
                                                actionBusy = true
                                                onFriendAction("remove", target)
                                                reloadNonce++
                                                actionBusy = false
                                            }
                                        },
                                        shape = RoundedCornerShape(22.dp)
                                    ) {
                                        Icon(Icons.Rounded.PersonRemove, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text("Remove friend")
                                    }
                                }
                                data.viewer.request == "incoming" -> {
                                    Button(
                                        enabled = !actionBusy,
                                        onClick = {
                                            scope.launch {
                                                actionBusy = true
                                                onFriendAction("accept", target)
                                                reloadNonce++
                                                actionBusy = false
                                            }
                                        },
                                        shape = RoundedCornerShape(22.dp)
                                    ) {
                                        Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text("Accept")
                                    }
                                    OutlinedButton(
                                        enabled = !actionBusy,
                                        onClick = {
                                            scope.launch {
                                                actionBusy = true
                                                onFriendAction("decline", target)
                                                reloadNonce++
                                                actionBusy = false
                                            }
                                        },
                                        shape = RoundedCornerShape(22.dp)
                                    ) {
                                        Text("Decline")
                                    }
                                }
                                data.viewer.request == "outgoing" -> {
                                    OutlinedButton(
                                        enabled = !actionBusy,
                                        onClick = {
                                            scope.launch {
                                                actionBusy = true
                                                onFriendAction("cancel", target)
                                                reloadNonce++
                                                actionBusy = false
                                            }
                                        },
                                        shape = RoundedCornerShape(22.dp)
                                    ) {
                                        Text("Requested • Cancel")
                                    }
                                }
                                else -> {
                                    OutlinedButton(
                                        enabled = !actionBusy,
                                        onClick = {
                                            scope.launch {
                                                actionBusy = true
                                                onFriendAction("request", target)
                                                reloadNonce++
                                                actionBusy = false
                                            }
                                        },
                                        shape = RoundedCornerShape(22.dp)
                                    ) {
                                        Icon(Icons.Rounded.PersonAdd, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text("Add friend")
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Now Playing card (for friend or own active stream, including idle/yellow friends)
            if (nowPlayingSong != null) {
                item {
                    val isIdleFriend = !nowPlayingIsActive
                    val indicatorColor = if (isIdleFriend) Color(0xFFF59E0B) else colors.accent
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 6.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(indicatorColor.copy(alpha = 0.14f))
                            .clickable { onPlaySongs(listOf(nowPlayingSong), 0, false) }
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        ArtworkImage(
                            url = nowPlayingSong.resolvedCoverUrl(128),
                            contentDescription = nowPlayingSong.title,
                            modifier = Modifier.size(48.dp),
                            shape = RoundedCornerShape(8.dp)
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = if (nowPlayingIsActive) Icons.Rounded.GraphicEq else Icons.Rounded.Headphones,
                                    contentDescription = null,
                                    tint = indicatorColor,
                                    modifier = Modifier.size(14.dp)
                                )
                                Spacer(modifier = Modifier.width(5.dp))
                                Text(
                                    text = if (nowPlayingIsActive) "Listening now" else "Idle • Paused",
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                    color = indicatorColor
                                )
                            }
                            Text(
                                text = nowPlayingSong.title,
                                style = MaterialTheme.typography.titleMedium,
                                color = colors.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = nowPlayingSong.artist,
                                style = MaterialTheme.typography.labelMedium,
                                color = colors.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (!data.viewer.self) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(18.dp))
                                    .background(if (isListeningAlongToProfile) colors.accent else colors.accent.copy(alpha = 0.18f))
                                    .clickable {
                                        if (isListeningAlongToProfile) {
                                            onStopListenAlong()
                                        } else {
                                            onStartListenAlong(
                                                matchedFriend,
                                                data.user,
                                                nowPlayingSong,
                                                nowPlayingIsActive,
                                                nowPlayingPositionMs
                                            )
                                        }
                                    }
                                    .padding(horizontal = 10.dp, vertical = 7.dp)
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        imageVector = Icons.Rounded.Headphones,
                                        contentDescription = if (isListeningAlongToProfile) "Stop listening along" else "Listen along",
                                        tint = if (isListeningAlongToProfile) colors.onAccent else colors.accent,
                                        modifier = Modifier.size(14.dp)
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(
                                        text = if (isListeningAlongToProfile) "Following" else "Listen along",
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                        color = if (isListeningAlongToProfile) colors.onAccent else colors.accent,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.width(4.dp))
                        }
                        IconButton(onClick = { onPlaySongs(listOf(nowPlayingSong), 0, false) }) {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = "Listen", tint = indicatorColor)
                        }
                    }
                }
            }

            // Listening Stats KPI Grid
            item {
                Text(
                    text = "Listening stats",
                    style = MaterialTheme.typography.titleLarge,
                    color = colors.textPrimary,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 10.dp)
                )
                Column(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        val totalPlays = data.resolvedTotalPlays
                        val monthPlays = data.listening.month?.plays ?: 0
                        val monthArtists = data.listening.month?.artists ?: 0
                        val playsSublabel = when {
                            monthPlays > 0 && monthPlays != totalPlays -> "${formatCount(monthPlays)} in last 30d"
                            monthArtists > 0 -> "${formatCount(monthArtists)} ${if (monthArtists == 1) "artist" else "artists"}"
                            else -> "All-time plays"
                        }
                        ProfileStatCard(
                            label = "Time listened",
                            value = formatListeningDuration(data.listening.seconds),
                            sublabel = "All-time listening",
                            modifier = Modifier.weight(1f)
                        )
                        ProfileStatCard(
                            label = "Total plays",
                            value = formatCount(totalPlays),
                            sublabel = playsSublabel,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        ProfileStatCard(
                            label = "Songs heard",
                            value = formatCount(data.stats.uniqueTracks),
                            sublabel = "Unique tracks",
                            modifier = Modifier.weight(1f)
                        )
                        ProfileStatCard(
                            label = "Connections",
                            value = "${data.stats.friends} friends",
                            sublabel = "${data.stats.following} artists followed",
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                val dailyBars = data.listening.month?.daily.orEmpty()
                if (dailyBars.isNotEmpty() && dailyBars.any { it > 0 }) {
                    val maxVal = dailyBars.maxOrNull()?.coerceAtLeast(1) ?: 1
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(colors.surfaceElevated)
                            .padding(12.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Last ${dailyBars.size} days activity",
                                style = MaterialTheme.typography.labelMedium,
                                color = colors.textSecondary
                            )
                            val monthSummaryPlays = data.listening.month?.plays ?: 0
                            val monthSummaryArtists = data.listening.month?.artists ?: 0
                            if (monthSummaryPlays > 0) {
                                val summaryText = if (monthSummaryArtists > 0) {
                                    "${formatCount(monthSummaryPlays)} plays • ${formatCount(monthSummaryArtists)} ${if (monthSummaryArtists == 1) "artist" else "artists"}"
                                } else {
                                    "${formatCount(monthSummaryPlays)} plays"
                                }
                                Text(
                                    text = summaryText,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.textMuted
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(46.dp),
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                            verticalAlignment = Alignment.Bottom
                        ) {
                            dailyBars.forEach { count ->
                                val fraction = (count.toFloat() / maxVal.toFloat()).coerceIn(0.08f, 1f)
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxWidth()
                                        .height((44f * fraction).dp)
                                        .clip(RoundedCornerShape(topStart = 2.dp, topEnd = 2.dp))
                                        .background(
                                            if (count > 0) colors.accent else colors.surface
                                        )
                                )
                            }
                        }
                    }
                }
            }

            // Pinned Favorites
            val favSong = data.prefs.favSong?.takeIf { it.id.isNotBlank() }?.toSong()
            val favArtist = data.prefs.favArtist?.takeIf { it.id.isNotBlank() || it.name.isNotBlank() }
            if (favSong != null || favArtist != null) {
                item {
                    Text(
                        text = "Pinned",
                        style = MaterialTheme.typography.titleLarge,
                        color = colors.textPrimary,
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 18.dp, bottom = 8.dp)
                    )
                    Column(
                        modifier = Modifier.padding(horizontal = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        favSong?.let { song ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(colors.surfaceElevated)
                                    .clickable { onPlaySongs(listOf(song), 0, false) }
                                    .padding(10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                ArtworkImage(
                                    url = song.resolvedCoverUrl(128),
                                    contentDescription = song.title,
                                    modifier = Modifier.size(48.dp),
                                    shape = RoundedCornerShape(8.dp)
                                )
                                Spacer(modifier = Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("Favorite song", style = MaterialTheme.typography.labelSmall, color = colors.accent)
                                    Text(song.title, style = MaterialTheme.typography.titleMedium, color = colors.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(song.artist, style = MaterialTheme.typography.labelMedium, color = colors.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                Icon(Icons.Rounded.PlayArrow, contentDescription = "Play", tint = colors.accent)
                            }
                        }
                        favArtist?.let { artist ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(colors.surfaceElevated)
                                    .clickable {
                                        if (artist.id.isNotBlank()) {
                                            onOpenArtist(Artist(id = artist.id, name = artist.name, imageUrl = artist.cover))
                                        }
                                    }
                                    .padding(10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                ArtworkImage(
                                    url = resolveEviMediaUrl(artist.cover),
                                    contentDescription = artist.name,
                                    modifier = Modifier.size(48.dp),
                                    shape = CircleShape,
                                    fallbackIcon = Icons.Rounded.Person
                                )
                                Spacer(modifier = Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("Favorite artist", style = MaterialTheme.typography.labelSmall, color = colors.accent)
                                    Text(artist.name, style = MaterialTheme.typography.titleMedium, color = colors.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
            }

            // Top Songs
            if (topSongs.isNotEmpty()) {
                item {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "Top songs",
                            style = MaterialTheme.typography.titleLarge,
                            color = colors.textPrimary
                        )
                        if (topSongs.size > 5) {
                            TextButton(onClick = { showAllTopSongs = !showAllTopSongs }) {
                                Text(if (showAllTopSongs) "Show less" else "See all (${topSongs.size})", color = colors.accent)
                            }
                        }
                    }
                }
                val topQueue = topSongs.map { it.song.toSong() }
                itemsIndexed(visibleTopSongs, key = { idx, item -> "pts_${idx}_${item.song.id}" }) { idx, entry ->
                    val song = entry.song.toSong()
                    SongRow(
                        song = song,
                        isCurrent = playbackState.currentSong?.id == song.id,
                        isPlaying = playbackState.isPlaying,
                        isLiked = likedIds.contains(song.id),
                        isDownloaded = downloadedIds.contains(song.id),
                        trackNumber = idx + 1,
                        trailingLabel = "${entry.plays} ${if (entry.plays == 1) "play" else "plays"}",
                        onClick = { onPlaySongs(topQueue, idx, false) },
                        onToggleLike = { onToggleLike(song) },
                        onMoreClick = { onMoreSong(song) }
                    )
                }
            }

            // Top Artists
            if (topArtists.isNotEmpty()) {
                item {
                    Text(
                        text = "Top artists",
                        style = MaterialTheme.typography.titleLarge,
                        color = colors.textPrimary,
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 8.dp)
                    )
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        items(topArtists, key = { "pta_${it.id}_${it.name}" }) { artist ->
                            Column(
                                modifier = Modifier
                                    .width(108.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable {
                                        if (artist.id.isNotBlank()) {
                                            onOpenArtist(Artist(id = artist.id, name = artist.name, imageUrl = artist.cover))
                                        }
                                    }
                                    .padding(4.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                ArtworkImage(
                                    url = resolveEviMediaUrl(artist.cover),
                                    contentDescription = artist.name,
                                    modifier = Modifier.size(92.dp),
                                    shape = CircleShape,
                                    fallbackIcon = Icons.Rounded.Person
                                )
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = artist.name,
                                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                    color = colors.textPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "${artist.plays} plays",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.textSecondary
                                )
                            }
                        }
                    }
                }
            }

            // Public Playlists
            if (data.playlists.isNotEmpty()) {
                item {
                    Text(
                        text = "Public playlists",
                        style = MaterialTheme.typography.titleLarge,
                        color = colors.textPrimary,
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 8.dp)
                    )
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        items(data.playlists, key = { "ppl_${it.id}" }) { pl ->
                            Column(
                                modifier = Modifier
                                    .width(142.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable { onOpenPublicPlaylist(pl) }
                                    .padding(4.dp)
                            ) {
                                ArtworkImage(
                                    url = pl.resolvedCoverUrl(),
                                    contentDescription = pl.name,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .aspectRatio(1f),
                                    shape = RoundedCornerShape(10.dp)
                                )
                                Spacer(modifier = Modifier.height(7.dp))
                                Text(
                                    text = pl.name,
                                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = colors.textPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "${pl.count} ${if (pl.count == 1) "song" else "songs"}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = colors.textSecondary
                                )
                            }
                        }
                    }
                }
            }

            // Recently Played
            if (data.recent.isNotEmpty()) {
                val rawRecent = data.recent.map { it.song.toSong() }.filter { it.id.isNotBlank() }
                val recentQueue = if (showRepeatPlaysInRecent) rawRecent else rawRecent.distinctBy { it.id }
                if (recentQueue.isNotEmpty()) {
                    item {
                        Text(
                            text = "Recently played",
                            style = MaterialTheme.typography.titleLarge,
                            color = colors.textPrimary,
                            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 6.dp)
                        )
                    }
                    itemsIndexed(recentQueue.take(10), key = { idx, s -> "prc_${idx}_${s.id}" }) { idx, song ->
                        SongRow(
                            song = song,
                            isCurrent = playbackState.currentSong?.id == song.id,
                            isPlaying = playbackState.isPlaying,
                            isLiked = likedIds.contains(song.id),
                            isDownloaded = downloadedIds.contains(song.id),
                            onClick = { onPlaySongs(recentQueue, idx, false) },
                            onToggleLike = { onToggleLike(song) },
                            onMoreClick = { onMoreSong(song) }
                        )
                    }
                }
            }

            // Mutual Friends
            if (data.mutuals.isNotEmpty()) {
                item {
                    val heading = if (data.mutualCount != null && data.mutualCount > 0) {
                        "Mutual friends (${data.mutualCount})"
                    } else {
                        "Friends"
                    }
                    Text(
                        text = heading,
                        style = MaterialTheme.typography.titleLarge,
                        color = colors.textPrimary,
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 8.dp)
                    )
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        items(data.mutuals, key = { "mut_${it.id}" }) { friend ->
                            val target = friend.code.ifBlank { friend.id }
                            Column(
                                modifier = Modifier
                                    .width(96.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable { onOpenProfile(target, friend.label) }
                                    .padding(4.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                ArtworkImage(
                                    url = friend.resolvedAvatarUrl(128),
                                    contentDescription = friend.label,
                                    modifier = Modifier.size(76.dp),
                                    shape = CircleShape,
                                    fallbackIcon = Icons.Rounded.Person
                                )
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = friend.label,
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
                                    color = colors.textPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }
        }
        }
    }

    selectedBadge?.let { badge ->
        AlertDialog(
            onDismissRequest = { selectedBadge = null },
            containerColor = colors.surfaceElevated,
            title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(badge.tint.copy(alpha = 0.18f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = badge.icon,
                            contentDescription = null,
                            tint = badge.tint,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                        Text(badge.title, color = colors.textPrimary, style = MaterialTheme.typography.titleMedium)
                        Text(badge.category, color = badge.tint, style = MaterialTheme.typography.labelMedium)
                    }
                }
            },
            text = {
                Text(
                    text = badge.description,
                    color = colors.textSecondary,
                    style = MaterialTheme.typography.bodyLarge
                )
            },
            confirmButton = {
                TextButton(onClick = { selectedBadge = null }) {
                    Text("Close", color = colors.accent)
                }
            }
        )
    }
}

@Composable
private fun ProfileStatCard(
    label: String,
    value: String,
    sublabel: String,
    modifier: Modifier = Modifier
) {
    val colors = LocalEviColors.current
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(colors.surfaceElevated)
            .padding(12.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = colors.textSecondary
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
            color = colors.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = sublabel,
            style = MaterialTheme.typography.labelSmall,
            color = colors.textMuted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

private fun formatCount(value: Int): String =
    java.text.NumberFormat.getIntegerInstance(java.util.Locale.US).format(value.coerceAtLeast(0))

@Composable
private fun ProfileBadgeChip(
    badge: EviBadgeUi,
    textColor: Color,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(18.dp))
            .background(badge.tint.copy(alpha = 0.14f))
            .border(1.dp, badge.tint.copy(alpha = 0.45f), RoundedCornerShape(18.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = badge.icon,
            contentDescription = badge.title,
            tint = badge.tint,
            modifier = Modifier.size(14.dp)
        )
        Spacer(modifier = Modifier.width(5.dp))
        Text(
            text = badge.title,
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
            color = textColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
