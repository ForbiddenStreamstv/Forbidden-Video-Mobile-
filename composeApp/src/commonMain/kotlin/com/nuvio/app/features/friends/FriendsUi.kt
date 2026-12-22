package com.nuvio.app.features.friends

import androidx.compose.foundation.background
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.border
import androidx.compose.material.icons.rounded.ThumbUp
import androidx.compose.material.icons.rounded.ThumbDown
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import com.nuvio.app.core.fvaccount.ForbiddenFriends
import com.nuvio.app.core.ui.DialogButton
import com.nuvio.app.core.ui.DialogButtonStyle
import com.nuvio.app.core.ui.DialogButtons
import com.nuvio.app.core.ui.DialogOption
import com.nuvio.app.core.ui.DialogSurface
import kotlinx.coroutines.launch

/** A title to recommend. */
data class RecommendTarget(val id: String, val type: String, val name: String, val poster: String?)

/** Forbidden Video: pick friends and an optional note, then send this title to them. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RecommendToFriendsDialog(target: RecommendTarget, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var friends by remember { mutableStateOf<List<String>?>(null) }
    var nicknames by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var error by remember { mutableStateOf<String?>(null) }
    var sending by remember { mutableStateOf(false) }
    var sentTo by remember { mutableStateOf<List<String>?>(null) }
    val picked = remember { mutableStateListOf<String>() }
    var note by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        ForbiddenFriends.list()
            .onSuccess { friends = it.friends; nicknames = it.nicknames }
            .onFailure { error = it.message; friends = emptyList() }
    }

    DialogSurface(onDismissRequest = onDismiss, title = "Recommend to friends", message = target.name) {
        val list = friends
        when {
            sentTo != null -> {
                Text("Sent to ${sentTo!!.joinToString(", ") { nicknames[it] ?: it }}. It shows up on their Friends page.")
                DialogButtons { DialogButton("Done", onDismiss, style = DialogButtonStyle.Primary) }
            }
            list == null -> Text("Loading your friends…")
            list.isEmpty() -> {
                Text(error ?: "You don't have any friends added yet. Add them from the Friends tab.")
                DialogButtons { DialogButton("Close", onDismiss) }
            }
            else -> {
                Column(
                    modifier = Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("Send to", style = MaterialTheme.typography.labelLarge)
                    list.forEach { name ->
                        DialogOption(
                            text = nicknames[name] ?: name,
                            selected = name in picked,
                            onClick = { if (name in picked) picked.remove(name) else picked.add(name) },
                            role = androidx.compose.ui.semantics.Role.Checkbox,
                        )
                    }
                    Text("Add a note (optional)", style = MaterialTheme.typography.labelLarge)
                    OutlinedTextField(
                        value = note,
                        onValueChange = { note = it.take(140) },
                        placeholder = { Text("e.g. You'll love this") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        ForbiddenFriends.QUICK_NOTES.forEach { option ->
                            FilterChip(
                                selected = note == option,
                                onClick = { note = if (note == option) "" else option },
                                label = { Text(option) },
                            )
                        }
                    }
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
                DialogButtons {
                    DialogButton("Cancel", onDismiss)
                    DialogButton(
                        text = "Send",
                        style = DialogButtonStyle.Primary,
                        enabled = picked.isNotEmpty(),
                        loading = sending,
                        onClick = {
                            sending = true
                            error = null
                            scope.launch {
                                ForbiddenFriends.recommend(picked.toList(), target.id, target.type, target.name, target.poster, note)
                                    .onSuccess { sentTo = it }
                                    .onFailure { error = it.message }
                                sending = false
                            }
                        },
                    )
                }
            }
        }
    }
}

private sealed interface FriendAction {
    data object Add : FriendAction
    data class Incoming(val name: String) : FriendAction
    data class Outgoing(val name: String) : FriendAction
    data class Friend(val name: String) : FriendAction
    data class Rename(val name: String) : FriendAction
    data object ChooseName : FriendAction
}

/** Forbidden Video: Friends as a dialog (from Settings). */
@Composable
fun FriendsDialog(onDismiss: () -> Unit) {
    DialogSurface(
        onDismissRequest = onDismiss,
        title = "Friends",
        message = FRIENDS_BLURB,
    ) {
        Column(modifier = Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState())) {
            FriendsBody()
        }
        DialogButtons { DialogButton("Close", onDismiss) }
    }
}

/** Forbidden Video: the Friends tab in the bottom bar. */
@Composable
fun FriendsScreen(
    modifier: Modifier = Modifier,
    isSelected: Boolean = true,
    onOpenTitle: (RecommendTarget) -> Unit = {},
) {
    // The tab may stay mounted in the background: reload and clear the bubble each time it's opened.
    var openCount by remember { mutableStateOf(0) }
    LaunchedEffect(isSelected) {
        if (!isSelected) return@LaunchedEffect
        openCount++
        com.nuvio.app.core.ui.FriendsBadge.refresh()
        com.nuvio.app.core.ui.FriendsBadge.markSeen()
    }
    androidx.compose.runtime.CompositionLocalProvider(androidx.compose.material3.LocalContentColor provides Color.White) {
    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .windowInsetsPadding(WindowInsets.statusBars)
            .padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 120.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("Friends", style = MaterialTheme.typography.headlineMedium)
        Text(FRIENDS_BLURB, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (!ForbiddenFriends.isAvailable()) {
            Text("Friends aren't available on this profile.", style = MaterialTheme.typography.bodyLarge)
        } else {
            if (openCount > 0) {
                androidx.compose.runtime.key(openCount) { FriendsBody(onOpenTitle = onOpenTitle) }
            }
        }
    }
    }
}

private const val FRIENDS_BLURB =
    "Add friends by their Forbidden Video username. Movies and shows your friends send you show up under their name here."

@Composable
private fun FriendsBody(onOpenTitle: ((RecommendTarget) -> Unit)? = null) {
    val scope = rememberCoroutineScope()
    var lists by remember { mutableStateOf<ForbiddenFriends.Lists?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var action by remember { mutableStateOf<FriendAction?>(null) }
    var busy by remember { mutableStateOf(false) }

    var recs by remember { mutableStateOf<List<ForbiddenFriends.Rec>>(emptyList()) }
    var sentRecs by remember { mutableStateOf<List<ForbiddenFriends.Rec>>(emptyList()) }
    LaunchedEffect(Unit) {
        ForbiddenFriends.list().onSuccess { lists = it }.onFailure { message = it.message; lists = ForbiddenFriends.Lists() }
        if (onOpenTitle != null) {
            ForbiddenFriends.recommendations().onSuccess { recs = it }
            ForbiddenFriends.sent().onSuccess { sentRecs = it }
        }
    }

    fun run(block: suspend () -> Result<ForbiddenFriends.Lists>, done: String? = null) {
        busy = true
        scope.launch {
            block().onSuccess { lists = it; message = done }.onFailure { message = it.message }
            busy = false
            action = null
        }
    }

    val current = lists ?: ForbiddenFriends.Lists()
    androidx.compose.foundation.layout.Box {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // Forbidden Video: each adult profile has its own friends; a non-main profile first
            // chooses the name its friends add it by.
            if (current.needsName) {
                Text(
                    "This profile has its own friends. Pick the name friends add you by.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                DialogButton("Choose your friends name", { action = FriendAction.ChooseName }, style = DialogButtonStyle.Primary, modifier = Modifier.fillMaxWidth())
            } else {
                DialogButton("Add a friend", { action = FriendAction.Add }, style = DialogButtonStyle.Primary, modifier = Modifier.fillMaxWidth())
                if (current.me.isNotBlank()) {
                    val main = ForbiddenFriends.isMainProfile()
                    DialogOption(
                        text = "Your friends name: ${current.me}",
                        description = if (main) "Friends add this profile by your account username" else "Friends add this profile by this name. Tap to change it.",
                        selected = false,
                        onClick = { if (!main) action = FriendAction.ChooseName },
                    )
                }
            }
            message?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            if (lists == null) Text("Loading…")
            if (current.incoming.isNotEmpty()) {
                Text("Friend requests", style = MaterialTheme.typography.labelLarge)
                current.incoming.forEach { name ->
                    DialogOption(text = name, description = "Wants to be your friend", selected = false, onClick = { action = FriendAction.Incoming(name) })
                }
            }
            if (lists != null) {
                Text("Your friends (${current.friends.size})", style = MaterialTheme.typography.labelLarge)
                if (current.friends.isEmpty()) Text("No friends yet.", style = MaterialTheme.typography.bodyMedium)
                current.friends.forEach { name ->
                    val fromFriend = recs.filter { it.from.equals(name, ignoreCase = true) }
                    val shown = current.displayName(name)
                    DialogOption(
                        text = shown,
                        description = listOfNotNull(
                            name.takeIf { shown != name }?.let { "@$it" },
                            if (onOpenTitle != null && fromFriend.isNotEmpty()) "${fromFriend.size} recommended" else null,
                        ).joinToString(" · ").ifBlank { null },
                        selected = false,
                        onClick = { action = FriendAction.Friend(name) },
                    )
                    if (onOpenTitle != null) {
                        FriendRecommendationRows(
                            recs = fromFriend,
                            onOpenTitle = onOpenTitle,
                            onRemove = { rec ->
                                scope.launch {
                                    ForbiddenFriends.dismiss(rec.rid).onSuccess { recs = recs.filter { it.rid != rec.rid } }
                                        .onFailure { message = it.message }
                                }
                            },
                            onReact = { rec, reaction ->
                                recs = recs.map { if (it.rid == rec.rid) it.copy(reaction = reaction) else it }
                                scope.launch { ForbiddenFriends.react(rec.rid, reaction).onFailure { message = it.message } }
                            },
                        )
                        SentToFriendRow(sentRecs.filter { it.to.equals(name, ignoreCase = true) }, onOpenTitle)
                    }
                }
            }
            if (current.outgoing.isNotEmpty()) {
                Text("Waiting for an answer", style = MaterialTheme.typography.labelLarge)
                current.outgoing.forEach { name ->
                    DialogOption(text = name, description = "Request sent", selected = false, onClick = { action = FriendAction.Outgoing(name) })
                }
            }
        }
    }

    when (val a = action) {
        null -> Unit
        FriendAction.Add -> {
            var username by remember { mutableStateOf("") }
            val send = {
                if (username.isNotBlank() && !busy) {
                    busy = true
                    scope.launch {
                        ForbiddenFriends.request(username)
                            .onSuccess { (status, l) ->
                                lists = l
                                val who = username.trim().removePrefix("@").lowercase()
                                message = if (status == "friends") "You and $who are now friends" else "Request sent to $who"
                            }
                            .onFailure { message = it.message }
                        busy = false
                        action = null
                    }
                }
            }
            DialogSurface(onDismissRequest = { action = null }, title = "Add a friend", message = "Type their Forbidden Video username.") {
                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it.take(32) },
                    placeholder = { Text("Username") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { send() }),
                )
                DialogButtons {
                    DialogButton("Cancel", { action = null })
                    DialogButton("Send request", { send() }, style = DialogButtonStyle.Primary, enabled = username.isNotBlank(), loading = busy)
                }
            }
        }
        is FriendAction.Incoming -> DialogSurface(onDismissRequest = { action = null }, title = a.name, message = "${a.name} wants to be your friend.") {
            DialogButtons {
                DialogButton("Decline", { run({ ForbiddenFriends.respond(a.name, false) }) }, enabled = !busy)
                DialogButton("Accept", { run({ ForbiddenFriends.respond(a.name, true) }, "You and ${a.name} are now friends") }, style = DialogButtonStyle.Primary, loading = busy)
            }
        }
        is FriendAction.Outgoing -> DialogSurface(onDismissRequest = { action = null }, title = a.name, message = "Your friend request hasn't been answered yet.") {
            DialogButtons {
                DialogButton("Back", { action = null })
                DialogButton("Cancel request", { run({ ForbiddenFriends.remove(a.name) }) }, style = DialogButtonStyle.Destructive, loading = busy)
            }
        }
        is FriendAction.Friend -> DialogSurface(
            onDismissRequest = { action = null },
            title = current.displayName(a.name),
            message = if (current.displayName(a.name) != a.name) "Username: ${a.name}" else null,
        ) {
            DialogButton("Change name", { action = FriendAction.Rename(a.name) }, style = DialogButtonStyle.Primary, modifier = Modifier.fillMaxWidth())
            DialogButtons {
                DialogButton("Back", { action = null })
                DialogButton("Remove friend", { run({ ForbiddenFriends.remove(a.name) }, "Removed ${current.displayName(a.name)}") }, style = DialogButtonStyle.Destructive, loading = busy)
            }
        }
        FriendAction.ChooseName -> {
            var name by remember { mutableStateOf(current.me.takeIf { !current.needsName }.orEmpty()) }
            fun save() {
                if (name.isBlank() || busy) return
                busy = true
                scope.launch {
                    ForbiddenFriends.setHandle(name)
                        .onSuccess {
                            message = "Your friends name is $it"
                            ForbiddenFriends.list().onSuccess { l -> lists = l }
                        }
                        .onFailure { message = it.message }
                    busy = false
                    action = null
                }
            }
            DialogSurface(
                onDismissRequest = { action = null },
                title = "Your friends name",
                message = "Friends add this profile by this name. 3–32 letters, numbers, dots, dashes or underscores.",
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.take(32) },
                    placeholder = { Text("Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { save() }),
                )
                DialogButtons {
                    DialogButton("Cancel", { action = null })
                    DialogButton("Save", { save() }, style = DialogButtonStyle.Primary, loading = busy)
                }
            }
        }
        is FriendAction.Rename -> {
            var nickname by remember(a.name) { mutableStateOf(current.nicknames[a.name].orEmpty()) }
            DialogSurface(
                onDismissRequest = { action = null },
                title = "Change name",
                message = "The name you see for ${a.name} in the app. Only you see it. Leave it empty to use their username.",
            ) {
                OutlinedTextField(
                    value = nickname,
                    onValueChange = { nickname = it.take(40) },
                    placeholder = { Text(a.name) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { run({ ForbiddenFriends.setNickname(a.name, nickname) }) }),
                )
                DialogButtons {
                    DialogButton("Cancel", { action = null })
                    DialogButton("Save", { run({ ForbiddenFriends.setNickname(a.name, nickname) }) }, style = DialogButtonStyle.Primary, loading = busy)
                }
            }
        }
    }
}

private const val SEEN_KEY = "friends_seen_requests"
// Each adult profile has its own friends, so its own "shown" list (main profile keeps the old key).
private fun seenRequestsKey(): String = ForbiddenFriends.activeProfileId().let { if (it <= 1) SEEN_KEY else "${SEEN_KEY}_p$it" }

/**
 * Forbidden Video: when the app opens (or the profile changes), a pop-up for each friend request
 * this phone hasn't shown yet: Accept, Decline or Later. Later keeps it in Friends.
 */
@Composable
fun FriendRequestPopup(profileKey: Any?, onOpenFriends: () -> Unit) {
    val scope = rememberCoroutineScope()
    var queue by remember { mutableStateOf<List<String>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }

    LaunchedEffect(profileKey) {
        queue = emptyList()
        kotlinx.coroutines.delay(2500)
        if (!ForbiddenFriends.isAvailable()) return@LaunchedEffect
        val incoming = ForbiddenFriends.list().getOrNull()?.incoming.orEmpty()
        val seen = com.nuvio.app.core.fvaccount.FvStorage.getString(seenRequestsKey()).orEmpty().split('\n').toSet()
        queue = incoming.filter { it !in seen }
    }

    val name = queue.firstOrNull() ?: return
    fun next() {
        val seen = com.nuvio.app.core.fvaccount.FvStorage.getString(seenRequestsKey()).orEmpty().split('\n').filter(String::isNotBlank)
        com.nuvio.app.core.fvaccount.FvStorage.putString(seenRequestsKey(), (seen + name).distinct().takeLast(300).joinToString("\n"))
        queue = queue.drop(1)
    }
    DialogSurface(
        onDismissRequest = { next() },
        title = "New friend request",
        message = "$name wants to be your friend on Forbidden Video.",
    ) {
        DialogButtons {
            DialogButton("Decline", {
                busy = true
                scope.launch { ForbiddenFriends.respond(name, false); busy = false; next() }
            }, enabled = !busy)
            DialogButton("Accept", {
                busy = true
                scope.launch { ForbiddenFriends.respond(name, true); busy = false; next() }
            }, style = DialogButtonStyle.Primary, loading = busy)
        }
        DialogButtons {
            DialogButton("Later", { next() })
            DialogButton("Open Friends", { next(); onOpenFriends() })
        }
    }
}

/** Forbidden Video: one friend's recommendations, split into Movies and TV Shows rows. */
@Composable
private fun FriendRecommendationRows(
    recs: List<ForbiddenFriends.Rec>,
    onOpenTitle: (RecommendTarget) -> Unit,
    onRemove: (ForbiddenFriends.Rec) -> Unit,
    onReact: (ForbiddenFriends.Rec, Int) -> Unit,
) {
    if (recs.isEmpty()) {
        Text(
            "No recommendations yet",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 4.dp, bottom = 6.dp),
        )
        return
    }
    val movies = recs.filter { it.type != "series" }
    val shows = recs.filter { it.type == "series" }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(bottom = 8.dp)) {
        if (movies.isNotEmpty()) RecRow("Movies", movies, onOpenTitle, onRemove, onReact)
        if (shows.isNotEmpty()) RecRow("TV Shows", shows, onOpenTitle, onRemove, onReact)
    }
}

/** Forbidden Video: what you sent this friend, each with the thumbs they gave it. */
@Composable
private fun SentToFriendRow(sent: List<ForbiddenFriends.Rec>, onOpenTitle: (RecommendTarget) -> Unit) {
    if (sent.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(bottom = 8.dp)) {
        Text("You sent (${sent.size})", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        androidx.compose.foundation.lazy.LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            items(sent.size) { index ->
                val rec = sent[index]
                RecCard(rec, showReactionCaption = true) {
                    onOpenTitle(RecommendTarget(rec.id, rec.type, rec.name, rec.poster))
                }
            }
        }
    }
}

@Composable
private fun ReactionIcon(reaction: Int, size: androidx.compose.ui.unit.Dp = 18.dp) {
    androidx.compose.material3.Icon(
        imageVector = if (reaction > 0) androidx.compose.material.icons.Icons.Rounded.ThumbUp
        else androidx.compose.material.icons.Icons.Rounded.ThumbDown,
        contentDescription = if (reaction > 0) "Liked" else "Disliked",
        tint = if (reaction > 0) Color(0xFF8BFF4A) else Color(0xFFFF6B6B),
        modifier = Modifier.size(size),
    )
}

@Composable
private fun RecCard(rec: ForbiddenFriends.Rec, showReactionCaption: Boolean = false, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .width(104.dp)
            .clip(androidx.compose.foundation.shape.RoundedCornerShape(10.dp))
            .clickable(onClick = onClick),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f)
                .clip(androidx.compose.foundation.shape.RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            if (rec.poster != null) {
                coil3.compose.AsyncImage(
                    model = rec.poster,
                    contentDescription = rec.name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Text(rec.name, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(6.dp))
            }
            if (rec.reaction != 0) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(5.dp)
                        .size(28.dp)
                        .clip(androidx.compose.foundation.shape.CircleShape)
                        .background(Color.Black.copy(alpha = 0.75f)),
                    contentAlignment = Alignment.Center,
                ) { ReactionIcon(rec.reaction, 16.dp) }
            }
        }
        Text(
            rec.name,
            style = MaterialTheme.typography.labelMedium,
            color = Color.White,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
        if (showReactionCaption) {
            Text(
                when {
                    rec.reaction > 0 -> "Liked"
                    rec.reaction < 0 -> "Disliked"
                    else -> "No answer yet"
                },
                style = MaterialTheme.typography.labelSmall,
                color = when {
                    rec.reaction > 0 -> Color(0xFF8BFF4A)
                    rec.reaction < 0 -> Color(0xFFFF6B6B)
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
                maxLines = 1,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            rec.note?.let {
                Text(
                    "“$it”",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFF8BFF4A),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RecRow(
    title: String,
    list: List<ForbiddenFriends.Rec>,
    onOpenTitle: (RecommendTarget) -> Unit,
    onRemove: (ForbiddenFriends.Rec) -> Unit,
    onReact: (ForbiddenFriends.Rec, Int) -> Unit,
) {
    var removeTarget by remember { mutableStateOf<ForbiddenFriends.Rec?>(null) }
    removeTarget?.let { rec ->
        DialogSurface(
            onDismissRequest = { removeTarget = null },
            title = rec.name,
            message = rec.note?.let { "${rec.from}: “$it”" } ?: "Recommended by ${rec.from}",
        ) {
            // Thumbs up / thumbs down: your friend sees which one you picked. Tap it again to clear.
            androidx.compose.foundation.layout.Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                listOf(1 to "Like", -1 to "Dislike").forEach { (value, label) ->
                    val picked = rec.reaction == value
                    val accent = if (value > 0) Color(0xFF8BFF4A) else Color(0xFFFF6B6B)
                    androidx.compose.foundation.layout.Row(
                        modifier = Modifier
                            .weight(1f)
                            .clip(androidx.compose.foundation.shape.RoundedCornerShape(50))
                            .background(if (picked) accent.copy(alpha = 0.22f) else MaterialTheme.colorScheme.surfaceVariant)
                            .border(
                                width = if (picked) 2.dp else 0.dp,
                                color = if (picked) accent else Color.Transparent,
                                shape = androidx.compose.foundation.shape.RoundedCornerShape(50),
                            )
                            .clickable {
                                val next = if (picked) 0 else value
                                onReact(rec, next)
                                removeTarget = rec.copy(reaction = next)
                            }
                            .padding(vertical = 12.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ReactionIcon(value)
                        Spacer(Modifier.width(8.dp))
                        Text(label, style = MaterialTheme.typography.labelLarge, color = Color.White)
                    }
                }
            }
            DialogButtons {
                DialogButton("Remove from list", { onRemove(rec); removeTarget = null }, style = DialogButtonStyle.Destructive)
                DialogButton("Play", {
                    removeTarget = null
                    onOpenTitle(RecommendTarget(rec.id, rec.type, rec.name, rec.poster))
                }, style = DialogButtonStyle.Primary)
            }
        }
    }
    Text("$title (${list.size})", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
    androidx.compose.foundation.lazy.LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        items(list.size) { index ->
            val rec = list[index]
            // Forbidden Video: tap -> pop-up with Like / Dislike / Play / Remove.
            RecCard(rec) { removeTarget = rec }
        }
    }
}
