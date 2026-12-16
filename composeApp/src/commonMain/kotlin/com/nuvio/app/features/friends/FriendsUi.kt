package com.nuvio.app.features.friends

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
    var error by remember { mutableStateOf<String?>(null) }
    var sending by remember { mutableStateOf(false) }
    var sentTo by remember { mutableStateOf<List<String>?>(null) }
    val picked = remember { mutableStateListOf<String>() }
    var note by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        ForbiddenFriends.list()
            .onSuccess { friends = it.friends }
            .onFailure { error = it.message; friends = emptyList() }
    }

    DialogSurface(onDismissRequest = onDismiss, title = "Recommend to friends", message = target.name) {
        val list = friends
        when {
            sentTo != null -> {
                Text("Sent to ${sentTo!!.joinToString(", ")}. It shows up on their Home page.")
                DialogButtons { DialogButton("Done", onDismiss, style = DialogButtonStyle.Primary) }
            }
            list == null -> Text("Loading your friends…")
            list.isEmpty() -> {
                Text(error ?: "You don't have any friends added yet. Add them in Settings → Friends.")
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
                            text = name,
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
}

/** Forbidden Video: the Friends screen (add by username, answer requests, remove friends). */
@Composable
fun FriendsDialog(onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var lists by remember { mutableStateOf<ForbiddenFriends.Lists?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var action by remember { mutableStateOf<FriendAction?>(null) }
    var busy by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        ForbiddenFriends.list().onSuccess { lists = it }.onFailure { message = it.message; lists = ForbiddenFriends.Lists() }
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
    DialogSurface(
        onDismissRequest = onDismiss,
        title = "Friends",
        message = "Add friends by their Forbidden Video username. Friends can send each other movies and shows; they show up in \"Recommended by Friends\" on Home.",
    ) {
        Column(
            modifier = Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DialogButton("Add a friend", { action = FriendAction.Add }, style = DialogButtonStyle.Primary, modifier = Modifier.fillMaxWidth())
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
                    DialogOption(text = name, selected = false, onClick = { action = FriendAction.Friend(name) })
                }
            }
            if (current.outgoing.isNotEmpty()) {
                Text("Waiting for an answer", style = MaterialTheme.typography.labelLarge)
                current.outgoing.forEach { name ->
                    DialogOption(text = name, description = "Request sent", selected = false, onClick = { action = FriendAction.Outgoing(name) })
                }
            }
        }
        DialogButtons { DialogButton("Close", onDismiss) }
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
        is FriendAction.Friend -> DialogSurface(onDismissRequest = { action = null }, title = a.name, message = "Remove ${a.name} from your friends? Recommendations between you are deleted too.") {
            DialogButtons {
                DialogButton("Back", { action = null })
                DialogButton("Remove", { run({ ForbiddenFriends.remove(a.name) }, "Removed ${a.name}") }, style = DialogButtonStyle.Destructive, loading = busy)
            }
        }
    }
}
