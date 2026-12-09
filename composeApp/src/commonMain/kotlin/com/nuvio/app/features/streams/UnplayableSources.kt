package com.nuvio.app.features.streams

import com.nuvio.app.core.fvaccount.FvStorage
import com.nuvio.app.core.network.createApiHttpClient
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.http.HttpHeaders
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import io.ktor.http.takeFrom
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Forbidden Video: debrid sources that turn out not to be playable.
 *
 * Debrid addons (Torrentio and friends) hand out a "resolve" link. Only when it is opened does the
 * debrid service find out whether the torrent can be streamed; if not, the addon redirects to a
 * short error video of its own (e.g. torrentio's `videos/failed_rar_v3.mp4`: "only rar is
 * available"). Before playing such a link we follow its redirects ourselves: an error video is
 * skipped (the next source is tried) and, when it can never work, remembered so that source is
 * hidden from the list from then on.
 */
object UnplayableSources {
    enum class Outcome {
        /** Plays (or we couldn't tell): go ahead. */
        Playable,
        /** This source can never play (RAR only, failed download, removed …): skip and hide it. */
        Broken,
        /** Not ready right now (still downloading on the debrid side): skip it, but don't hide it. */
        NotReady,
        /** A problem with the debrid account (limits, blocked, no access): other sources fail too. */
        AccountProblem,
    }

    data class Result(val outcome: Outcome, val message: String? = null)

    private const val STORE_KEY = "bad_sources"
    private const val MAX_REMEMBERED = 500

    private val brokenNames = listOf(
        "failed_rar", "download_failed", "failed_download", "failed_too_big", "failed_opening",
        "failed_unexpected", "failed_infringement", "failed_unavailable", "infringement",
    )
    private val notReadyNames = listOf("downloading", "not_cached", "uncached")
    private val accountNames = listOf("limits_exceeded", "blocked_access", "failed_access", "no_premium", "expired")

    private val remembered: MutableSet<String> by lazy {
        FvStorage.getString(STORE_KEY).orEmpty().split('\n').filter { it.isNotBlank() }.toMutableSet()
    }

    private val http: HttpClient by lazy {
        createApiHttpClient().config { followRedirects = false }
    }

    /** Links worth checking: the addon's own resolve/playback links (they redirect to the file). */
    fun shouldCheck(url: String): Boolean {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return false
        val path = runCatching { Url(url).encodedPath.lowercase() }.getOrNull() ?: return false
        return "/resolve/" in path || "/playback/" in path || "/streaming_provider/" in path
    }

    /** Follows the link's redirects (without downloading the video) and says whether it will play. */
    suspend fun check(url: String, headers: Map<String, String> = emptyMap()): Result {
        val outcome = withTimeoutOrNull(20_000L) {
            var current = url
            repeat(6) {
                classify(current)?.let { return@withTimeoutOrNull it }
                val next = runCatching {
                    http.prepareGet(current) {
                        headers.forEach { (k, v) -> header(k, v) }
                        header(HttpHeaders.Range, "bytes=0-0")
                    }.execute { response ->
                        if (response.status.value in 300..399) response.headers[HttpHeaders.Location] else null
                    }
                }.getOrNull() ?: return@withTimeoutOrNull Result(Outcome.Playable)
                current = runCatching { URLBuilder(current).takeFrom(next).buildString() }.getOrDefault(next)
            }
            classify(current) ?: Result(Outcome.Playable)
        }
        return outcome ?: Result(Outcome.Playable)
    }

    private fun classify(url: String): Result? {
        val path = runCatching { Url(url).encodedPath.lowercase() }.getOrNull() ?: return null
        val file = path.substringAfterLast('/')
        if (!file.endsWith(".mp4")) return null
        if (!("/videos/" in path || "/static/" in path || "/assets/" in path || "/exceptions/" in path)) return null
        return when {
            brokenNames.any { it in file } -> Result(
                Outcome.Broken,
                if ("rar" in file) "That source only has a RAR archive and can't be played. Trying the next one."
                else "That source can't be played. Trying the next one.",
            )
            notReadyNames.any { it in file } -> Result(Outcome.NotReady, "That source isn't ready on your debrid service yet. Trying the next one.")
            accountNames.any { it in file } -> Result(Outcome.AccountProblem, "Your debrid service refused this (account limit or access problem). Check your debrid account.")
            "failed" in file || "error" in file -> Result(Outcome.Broken, "That source can't be played. Trying the next one.")
            else -> null
        }
    }

    /** A stable key for a source: torrent hash + file when known, otherwise the addon's link. */
    fun keyOf(stream: StreamItem): String? {
        val text = listOfNotNull(stream.url, stream.externalUrl).joinToString(" ")
        val hash = (stream.infoHash ?: Regex("(?i)\\b[a-f0-9]{40}\\b").find(text)?.value)?.lowercase()
        if (hash != null) {
            val file = stream.fileIdx?.toString()
                ?: stream.behaviorHints.filename
                ?: ""
            return "h:$hash:$file"
        }
        val url = stream.url ?: return null
        return "u:" + url.substringBefore('?')
    }

    fun isRemembered(stream: StreamItem): Boolean = keyOf(stream)?.let { it in remembered } == true

    fun remember(stream: StreamItem) {
        val key = keyOf(stream) ?: return
        if (!remembered.add(key)) return
        val trimmed = remembered.toList().takeLast(MAX_REMEMBERED)
        remembered.retainAll(trimmed.toSet())
        FvStorage.putString(STORE_KEY, trimmed.joinToString("\n"))
    }
}
