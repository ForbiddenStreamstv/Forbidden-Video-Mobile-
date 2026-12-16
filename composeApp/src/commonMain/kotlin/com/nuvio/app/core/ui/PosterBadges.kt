package com.nuvio.app.core.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nuvio.app.core.fvaccount.ForbiddenAccount
import com.nuvio.app.core.fvaccount.FvStorage
import com.nuvio.app.features.home.MetaPreview
import io.ktor.http.HttpMethod
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put

/**
 * Forbidden Video poster badges (same as the TV app): a tag on top ("#8 Today", "In Cinema",
 * "New Movie"/"New Show") and, along the bottom, the age rating plus "Genre · ★ 6.7".
 * Facts the addon already sends are used first; the rest come from the website (`POST /api/badges`).
 * Can be turned off in Settings → Poster customization ("Poster badges").
 */
object PosterBadgeStore {
    data class Badge(val cert: String, val rating: Double?, val genre: String, val tag: String?)

    private const val KEY_ENABLED = "poster_badges_enabled"
    private const val BATCH = 40

    private val badges = mutableStateMapOf<String, Badge>()
    private val asked = HashSet<String>()
    private val queue = Channel<Pair<String, String>>(Channel.UNLIMITED)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var started = false

    var enabled by mutableStateOf(FvStorage.getString(KEY_ENABLED) != "0")
        private set

    fun changeEnabled(on: Boolean) {
        enabled = on
        FvStorage.putString(KEY_ENABLED, if (on) "1" else "0")
    }

    fun badge(id: String): Badge? = badges[id]

    fun request(id: String, type: String) {
        if (!isLookupId(id) || badges.containsKey(id)) return
        if (!asked.add(id)) return
        if (!started) {
            started = true
            scope.launch { worker() }
        }
        queue.trySend(id to type)
    }

    private suspend fun worker() {
        while (true) {
            val batch = mutableListOf(queue.receive())
            withTimeoutOrNull(250) { while (batch.size < BATCH) batch += queue.receive() }
            fetch(batch)
        }
    }

    private suspend fun fetch(items: List<Pair<String, String>>) {
        val body = buildJsonObject {
            put("items", buildJsonArray {
                items.forEach { (id, type) -> add(buildJsonObject { put("id", id); put("type", type) }) }
            })
        }.toString()
        val res = runCatching { ForbiddenAccount.call(HttpMethod.Post, "/api/badges", body) }.getOrNull()
        val found = res?.takeIf { it.status in 200..299 }?.body?.get("badges") as? JsonObject
        items.forEach { (id, _) ->
            val o = found?.get(id) as? JsonObject
            if (o != null) {
                badges[id] = Badge(
                    cert = o.str("cert").orEmpty(),
                    rating = (o["rating"] as? JsonPrimitive)?.doubleOrNull?.takeIf { it > 0.0 },
                    genre = o.str("genre").orEmpty(),
                    tag = o.str("tag")?.ifBlank { null },
                )
            } else {
                // Not looked up yet (or no answer): try again in a minute.
                scope.launch(Dispatchers.Main) { delay(60_000); asked.remove(id) }
            }
        }
    }

    private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull

    private val TT = Regex("tt\\d{3,10}")
    private val TMDB = Regex("tmdb:\\d{1,10}")
    private fun isLookupId(id: String) = TT.matches(id) || TMDB.matches(id)
}

private val SLIME = Color(0xFF8BFF4A)
private val BADGE_DARK = Color(0xE6101410)

/** Draws the badges over a poster. Call inside the poster's Box, after the image. */
@Composable
fun BoxScope.PosterBadgeOverlay(item: MetaPreview) {
    if (!PosterBadgeStore.enabled) return
    val id = item.id
    LaunchedEffect(id) { PosterBadgeStore.request(id, item.type) }
    val b = PosterBadgeStore.badge(id)

    val cert = item.ageRating?.takeIf { it.isNotBlank() } ?: b?.cert?.takeIf { it.isNotBlank() }
    val rating = item.imdbRating?.toDoubleOrNull()?.takeIf { it > 0.0 } ?: b?.rating
    val genre = item.genres.firstOrNull()?.takeIf { it.isNotBlank() } ?: b?.genre?.takeIf { it.isNotBlank() }
    val tag = b?.tag
    val ratingText = rating?.let { r -> "★ " + (kotlin.math.round(r * 10) / 10).toString() }
    val bottomLine = listOfNotNull(genre, ratingText).joinToString(" · ")
    if (tag == null && cert == null && bottomLine.isEmpty()) return

    if (tag != null) {
        Text(
            text = tag,
            color = Color.Black,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .background(SLIME, RoundedCornerShape(bottomStart = 6.dp, bottomEnd = 6.dp))
                .padding(horizontal = 7.dp, vertical = 2.dp)
        )
    }
    if (cert != null || bottomLine.isNotEmpty()) {
        Box(
            modifier = Modifier
                .matchParentSize()
                .drawWithCache {
                    val gradient = Brush.verticalGradient(
                        colorStops = arrayOf(
                            0.0f to Color.Transparent,
                            0.6f to Color.Transparent,
                            1.0f to Color.Black.copy(alpha = 0.85f)
                        )
                    )
                    onDrawBehind { drawRect(gradient) }
                }
        )
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(horizontal = 5.dp, vertical = 5.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            if (cert != null) {
                Text(
                    text = cert,
                    color = Color.White,
                    fontSize = 9.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    modifier = Modifier
                        .background(BADGE_DARK, RoundedCornerShape(4.dp))
                        .border(1.dp, Color.White.copy(alpha = 0.85f), RoundedCornerShape(4.dp))
                        .padding(horizontal = 4.dp, vertical = 1.dp)
                )
            }
            if (bottomLine.isNotEmpty()) {
                Text(
                    text = bottomLine,
                    color = Color.White,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}
