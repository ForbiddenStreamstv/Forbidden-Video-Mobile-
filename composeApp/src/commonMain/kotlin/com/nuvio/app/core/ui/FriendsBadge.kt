package com.nuvio.app.core.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nuvio.app.core.fvaccount.ForbiddenFriends
import com.nuvio.app.core.fvaccount.FvStorage

/**
 * Forbidden Video: number of friends' recommendations that arrived since the Friends tab was last
 * opened on this phone; shown as a bubble on the Friends tab in the bottom bar.
 */
object FriendsBadge {
    private const val KEY_LAST_SEEN_BASE = "friends_recs_seen_at"
    // Each adult profile has its own friends, so its own "seen" time (main profile keeps the old key).
    private val KEY_LAST_SEEN: String
        get() = com.nuvio.app.core.fvaccount.ForbiddenFriends.activeProfileId()
            .let { if (it <= 1) KEY_LAST_SEEN_BASE else "${KEY_LAST_SEEN_BASE}_p$it" }

    var count by mutableIntStateOf(0)
        private set

    private var latestAt = 0L

    suspend fun refresh() {
        if (!ForbiddenFriends.isAvailable()) { count = 0; return }
        val recs = ForbiddenFriends.recommendations().getOrNull() ?: return
        val seenAt = FvStorage.getString(KEY_LAST_SEEN)?.toLongOrNull() ?: 0L
        latestAt = recs.maxOfOrNull { it.at } ?: 0L
        count = recs.count { it.at > seenAt }
    }

    /** The Friends tab was opened: everything there now counts as seen. */
    fun markSeen() {
        if (latestAt > 0L) FvStorage.putString(KEY_LAST_SEEN, latestAt.toString())
        count = 0
    }
}

/** The little round bubble with the count. */
@Composable
fun FriendsBadgeBubble(modifier: Modifier = Modifier) {
    val n = FriendsBadge.count
    if (n <= 0) return
    Box(
        modifier = modifier
            .defaultMinSize(minWidth = 16.dp, minHeight = 16.dp)
            .background(Color(0xFFFF3B30), CircleShape)
            .padding(horizontal = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = if (n > 99) "99+" else n.toString(),
            color = Color.White,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
        )
    }
}
