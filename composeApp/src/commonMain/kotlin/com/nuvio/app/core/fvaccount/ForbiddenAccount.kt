package com.nuvio.app.core.fvaccount

import com.nuvio.app.core.network.createApiHttpClient
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Forbidden Video: the account on forbiddentv.com, shared with the TV app.
 * Username + password sign-in, the addon list, and the profile backup all live there.
 */
object ForbiddenAccount {
    const val SITE = "https://forbiddentv.com"

    private const val KEY_TOKEN = "token"
    private const val KEY_USER = "username"

    internal val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val http: HttpClient by lazy { createApiHttpClient() }

    val token: String? get() = FvStorage.getString(KEY_TOKEN)
    val username: String? get() = FvStorage.getString(KEY_USER)
    val isSignedIn: Boolean get() = !token.isNullOrBlank() && !username.isNullOrBlank()

    class AccountException(message: String) : Exception(message)

    data class Response(val status: Int, val body: JsonObject)

    /** Signs in (or creates the account). Returns the username the website knows. */
    suspend fun signIn(username: String, password: String, register: Boolean): Result<String> = runCatching {
        val body = buildJsonObject {
            put("username", username.trim())
            put("password", password)
        }
        val res = call(HttpMethod.Post, if (register) "/api/register" else "/api/login", body.toString(), auth = false)
        if (res.status !in 200..299) throw AccountException(res.error() ?: "Couldn't sign in. Check your username and password.")
        val token = res.body["token"]?.jsonPrimitive?.contentOrNull
            ?: throw AccountException("The website didn't send a sign-in token.")
        val name = res.body["username"]?.jsonPrimitive?.contentOrNull ?: username.trim()
        FvStorage.putString(KEY_TOKEN, token)
        FvStorage.putString(KEY_USER, name)
        name
    }

    suspend fun signOut() {
        runCatching { call(HttpMethod.Post, "/api/logout", "{}") }
        FvStorage.putString(KEY_TOKEN, null)
        FvStorage.putString(KEY_USER, null)
    }

    /** The addon links saved on the website (in order). Null if it couldn't be reached. */
    suspend fun addonUrls(): List<String>? = runCatching {
        val res = call(HttpMethod.Get, "/api/addons", null)
        if (res.status !in 200..299) return@runCatching null
        val list = res.body["addons"]?.jsonArray ?: JsonArray(emptyList())
        list.mapNotNull { it.jsonObject["url"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
    }.getOrNull()

    /** The built-in "Streaming Services" catalogs, always added first. */
    val builtInCatalogsUrl: String get() = "$SITE/catalogs/manifest.json"

    /** Also on every account automatically (owner's choice): Forbidden Posters and OpenSubtitles v3. */
    /** Addons taken off every account (owner's choice): BetterPosters, replaced by Forbidden Posters. */
    fun isRetiredAddon(url: String): Boolean = url.contains("btttr.cc", ignoreCase = true)

    val extraBuiltInAddons: List<String> = listOf(
        "https://forbiddentv.com/posters/manifest.json",
        "https://opensubtitles-v3.strem.io/manifest.json",
    )

    internal suspend fun call(
        method: HttpMethod,
        path: String,
        body: String?,
        auth: Boolean = true,
        headers: Map<String, String> = emptyMap(),
    ): Response {
        val response = http.request(SITE + path) {
            this.method = method
            header("Accept", "application/json")
            headers.forEach { (k, v) -> header(k, v) }
            if (auth) token?.let { header("Authorization", "Bearer $it") }
            if (body != null) {
                contentType(ContentType.Application.Json)
                setBody(body)
            }
        }
        val text = runCatching { response.bodyAsText() }.getOrDefault("")
        val obj = runCatching { json.parseToJsonElement(text).jsonObject }.getOrElse { JsonObject(emptyMap()) }
        if (response.status.value == 401 && auth) {
            // The website signed this phone out (password changed, signed out elsewhere…).
            FvStorage.putString(KEY_TOKEN, null)
        }
        return Response(response.status.value, obj)
    }

    private fun Response.error(): String? =
        (body["error"] as? JsonElement)?.jsonPrimitive?.contentOrNull
}
