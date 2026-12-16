package com.nuvio.app.core.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.nuvio.app.features.home.MetaPreview
import com.nuvio.app.features.watchprogress.WatchProgressRepository

/**
 * Forbidden Video: a watch-progress bar along the bottom of a poster, shown only for titles the
 * active profile has started and not finished (a movie, or the episode of a show watched last).
 * Titles with no progress get no bar.
 */
@Composable
fun BoxScope.PosterProgressBar(item: MetaPreview) {
    val state by WatchProgressRepository.uiState.collectAsState()
    val fraction = remember(state.entries, item.id) {
        state.entries
            .filter { it.parentMetaId == item.id }
            .maxByOrNull { it.lastUpdatedEpochMs }
            ?.takeIf { !it.isEffectivelyCompleted }
            ?.let { e ->
                e.normalizedProgressPercent?.let { it / 100f }
                    ?: if (e.durationMs > 0) e.lastPositionMs.toFloat() / e.durationMs else null
            }
            ?.takeIf { it > 0f }
            ?.coerceIn(0.02f, 1f)
    } ?: return
    Box(
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .fillMaxWidth()
            .padding(start = 8.dp, end = 8.dp, bottom = 5.dp)
            .height(3.dp)
            .background(Color.White.copy(alpha = 0.28f), RoundedCornerShape(2.dp))
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(fraction)
                .fillMaxHeight()
                .background(Color(0xFF8BFF4A), RoundedCornerShape(2.dp))
        )
    }
}
