package com.nuvio.app.core.fvaccount

import io.ktor.http.HttpMethod
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Forbidden Video: friends between accounts and recommending titles to them (website
 * `/api/friends*`, `/api/recommend`). Recommendations show up as the "Recommended by Friends"
 * row on Home (the website's `fv-friends-movie` catalog). Grown-up profiles only.
 */
object ForbiddenFriends {
    data class Lists(
        val friends: List<String> = emptyList(),
        val incoming: List<String> = emptyList(),
        val outgoing: List<String> = emptyList(),
        /** username -> the name you gave that friend (only you see it). */
        val nicknames: Map<String, String> = emptyMap(),
        /** This profile's friends name (the account username on the main profile). */
        val me: String = "",
        /** A non-main profile that hasn't chosen its friends name yet. */
        val needsName: Boolean = false,
    ) {
        fun displayName(username: String): String = nicknames[username] ?: username
    }

    /** A title a friend sent. */
    data class Rec(
        val rid: Long,
        val from: String,
        val id: String,
        val type: String,
        val name: String,
        val poster: String?,
        val note: String?,
        val at: Long,
        /** Thumbs on it: 1 = liked, -1 = disliked, 0 = none yet. Friends see the thumbs you give. */
        val reaction: Int = 0,
        /** For titles you sent: who you sent it to (username). */
        val to: String = "",
    )

    /** What you sent to friends, with the thumbs they gave. */
    suspend fun sent(): Result<List<Rec>> = call(HttpMethod.Get, "/api/recommendations/sent", null).map { parseRecs(it) }

    /** Give a recommendation you got a thumbs up (1), thumbs down (-1) or clear it (0). */
    suspend fun react(rid: Long, reaction: Int): Result<Unit> =
        call(
            HttpMethod.Post, "/api/recommendations/react",
            JsonObject(mapOf("rid" to JsonPrimitive(rid), "reaction" to JsonPrimitive(reaction))),
        ).map { }

    suspend fun recommendations(): Result<List<Rec>> = call(HttpMethod.Get, "/api/recommendations", null).map { parseRecs(it) }

    private fun parseRecs(body: JsonObject): List<Rec> =
        (body["items"] as? JsonArray).orEmpty().mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            fun str(k: String) = (o[k] as? JsonPrimitive)?.contentOrNull
            val id = str("id")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            Rec(
                rid = str("rid")?.toLongOrNull() ?: 0L,
                from = str("from").orEmpty(),
                id = id,
                type = str("type") ?: "movie",
                name = str("name").orEmpty(),
                poster = str("poster")?.takeIf { it.startsWith("http") },
                note = str("note")?.takeIf(String::isNotBlank),
                at = str("at")?.toLongOrNull() ?: 0L,
                reaction = (str("reaction")?.toIntOrNull() ?: 0).coerceIn(-1, 1),
                to = str("to").orEmpty(),
            )
        }

    /** Take one recommendation off your Friends page. */
    suspend fun dismiss(rid: Long): Result<Unit> =
        call(HttpMethod.Post, "/api/recommendations/dismiss", JsonObject(mapOf("rid" to JsonPrimitive(rid)))).map { }

    val QUICK_NOTES = listOf(
        "You'll love this",
        "Must watch!",
        "So funny",
        "Edge of your seat",
        "Great for movie night",
        "Binge-worthy",
    )

    fun isAvailable(): Boolean = !ForbiddenAccount.token.isNullOrBlank() && ForbiddenKids.activeAge() == null

    private suspend fun call(method: HttpMethod, path: String, body: JsonObject?): Result<JsonObject> = runCatching {
        // Each adult profile has its own friends: every call says which profile is asking.
        val res = ForbiddenAccount.call(
            method, path, body?.toString(),
            headers = mapOf("X-FV-Profile" to activeProfileId().toString()),
        )
        if (res.status !in 200..299) {
            val msg = (res.body["error"] as? JsonPrimitive)?.contentOrNull
            error(msg ?: if (res.status == 401) "Please sign in again." else "Couldn't reach Forbidden Video. Try again.")
        }
        res.body
    }.recoverCatching { e ->
        if (e is IllegalStateException) throw e
        error("Couldn't reach Forbidden Video. Check your connection.")
    }

    private fun JsonObject.toLists(): Lists {
        fun names(key: String): List<String> =
            (this[key] as? JsonArray).orEmpty().mapNotNull {
                (it as? JsonObject)?.get("username")?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
            }
        val nick = (this["friends"] as? JsonArray).orEmpty().mapNotNull {
            val o = it as? JsonObject ?: return@mapNotNull null
            val u = o["username"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val n = (o["nickname"] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            u to n
        }.toMap()
        return Lists(
            names("friends"), names("incoming"), names("outgoing"), nick,
            me = (this["me"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
            needsName = (this["needsName"] as? JsonPrimitive)?.contentOrNull == "true",
        )
    }

    fun activeProfileId(): Int = runCatching { com.nuvio.app.features.profiles.ProfileRepository.activeProfileId }.getOrDefault(1)

    fun isMainProfile(): Boolean = activeProfileId() <= 1

    /** A non-main profile picks the name its friends add it by. */
    suspend fun setHandle(name: String): Result<String> =
        call(HttpMethod.Post, "/api/friends/handle", obj("name" to name.trim()))
            .map { (it["me"] as? JsonPrimitive)?.contentOrNull.orEmpty() }

    private fun obj(vararg pairs: Pair<String, Any?>): JsonObject = JsonObject(
        pairs.mapNotNull { (k, v) ->
            when (v) {
                null -> null
                is String -> k to JsonPrimitive(v)
                is Boolean -> k to JsonPrimitive(v)
                is List<*> -> k to JsonArray(v.map { JsonPrimitive(it.toString()) })
                else -> k to JsonPrimitive(v.toString())
            }
        }.toMap()
    )

    suspend fun list(): Result<Lists> = call(HttpMethod.Get, "/api/friends", null).map { it.toLists() }

    suspend fun request(username: String): Result<Pair<String, Lists>> =
        call(HttpMethod.Post, "/api/friends/request", obj("username" to username.trim()))
            .map { ((it["status"] as? JsonPrimitive)?.contentOrNull.orEmpty()) to it.toLists() }

    suspend fun respond(username: String, accept: Boolean): Result<Lists> =
        call(HttpMethod.Post, "/api/friends/respond", obj("username" to username, "accept" to accept)).map { it.toLists() }

    /** Set the name you see for a friend; blank goes back to their username. */
    suspend fun setNickname(username: String, nickname: String): Result<Lists> =
        call(HttpMethod.Post, "/api/friends/nickname", obj("username" to username, "nickname" to nickname.trim())).map { it.toLists() }

    suspend fun remove(username: String): Result<Lists> =
        call(HttpMethod.Post, "/api/friends/remove", obj("username" to username)).map { it.toLists() }

    suspend fun recommend(
        to: List<String>,
        id: String,
        type: String,
        name: String,
        poster: String?,
        note: String?,
    ): Result<List<String>> = call(
        HttpMethod.Post,
        "/api/recommend",
        obj(
            "to" to to,
            "id" to id,
            "type" to if (type == "series" || type == "tv") "series" else "movie",
            "name" to name,
            "poster" to poster?.takeIf { it.startsWith("https://") },
            "note" to note?.takeIf { it.isNotBlank() },
        ),
    ).map { body ->
        (body["sent"] as? JsonArray).orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull }
    }
}
