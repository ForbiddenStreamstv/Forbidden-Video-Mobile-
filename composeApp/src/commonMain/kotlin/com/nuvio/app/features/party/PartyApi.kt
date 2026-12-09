package com.nuvio.app.features.party

import com.nuvio.app.core.fvaccount.ForbiddenAccount
import io.ktor.http.HttpMethod
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

internal data class PartyIdentity(
    val deviceId: String,
    val displayName: String,
    val avatarUrl: String?,
    val avatarColor: String?,
    val profileIndex: Int?,
)

/**
 * Forbidden Video: watch party calls go to the account website (forbiddentv.com, /api/party/…),
 * the same rooms the TV app uses, so a phone and a TV can be in one party. Any signed-in
 * Forbidden Video account can create or join by code.
 */
internal object PartyApi {
    val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = true
    }

    /** wss://forbiddentv.com/api/party/ws — the live channel; see [PartyChannel]. */
    fun socketUrl(partyId: String, memberId: String): String =
        ForbiddenAccount.SITE.replaceFirst("https://", "wss://").replaceFirst("http://", "ws://") +
            "/api/party/ws?party=" + partyId.encodeUrl() +
            "&member=" + memberId.encodeUrl() +
            "&token=" + (ForbiddenAccount.token ?: "").encodeUrl()

    suspend fun create(identity: PartyIdentity, media: PartyMedia, playback: PartyPlayback?): PartySnapshot =
        call("create", buildJsonObject {
            putIdentity(identity)
            put("media", json.encodeToJsonElement(media))
            put("playback", playback?.let { json.encodeToJsonElement(it) } ?: JsonNull)
        })

    suspend fun join(code: String, identity: PartyIdentity): PartySnapshot =
        call("join", buildJsonObject {
            put("code", code)
            putIdentity(identity)
        })

    /** The website has no phone-as-companion seats; the companion simply stays off. */
    @Suppress("UNUSED_PARAMETER")
    suspend fun linkProfile(deviceId: String, profileIndex: Int, memberId: String?): PartySnapshot =
        PartySnapshot(error = "party_not_found")

    suspend fun preview(code: String): PartyPreview =
        json.decodeFromString(PartyPreview.serializer(), post("preview", buildJsonObject { put("code", code) }))

    suspend fun heartbeat(partyId: String, deviceId: String): PartySnapshot =
        call("heartbeat", buildJsonObject {
            put("party_id", partyId)
            put("device_id", deviceId)
        })

    suspend fun update(partyId: String, deviceId: String, media: PartyMedia?, playback: PartyPlayback?): PartySnapshot =
        call("update", buildJsonObject {
            put("party_id", partyId)
            put("device_id", deviceId)
            media?.let { put("media", json.encodeToJsonElement(it)) }
            playback?.let { put("playback", json.encodeToJsonElement(it)) }
        })

    suspend fun leave(partyId: String, deviceId: String): PartySnapshot =
        call("leave", buildJsonObject {
            put("party_id", partyId)
            put("device_id", deviceId)
        })

    suspend fun end(partyId: String, deviceId: String): PartySnapshot =
        call("end", buildJsonObject {
            put("party_id", partyId)
            put("device_id", deviceId)
        })

    suspend fun setHostOnly(partyId: String, deviceId: String, hostOnly: Boolean): PartySnapshot =
        call("set_host_only", buildJsonObject {
            put("party_id", partyId)
            put("device_id", deviceId)
            put("host_only", hostOnly)
        })

    suspend fun removeMember(partyId: String, deviceId: String, memberId: String): PartySnapshot =
        call("remove_member", buildJsonObject {
            put("party_id", partyId)
            put("device_id", deviceId)
            put("member_id", memberId)
        })

    suspend fun sendMessage(partyId: String, deviceId: String, body: String, clientId: String): PartyChatSendResult =
        json.decodeFromString(
            PartyChatSendResult.serializer(),
            post("send_message", buildJsonObject {
                put("party_id", partyId)
                put("device_id", deviceId)
                put("body", body)
                put("client_id", clientId)
            }),
        )

    suspend fun listMessages(partyId: String, deviceId: String, after: Long?): PartyChatHistory =
        json.decodeFromString(
            PartyChatHistory.serializer(),
            post("list_messages", buildJsonObject {
                put("party_id", partyId)
                put("device_id", deviceId)
                after?.let { put("after", it) }
            }),
        )

    suspend fun clock(): Long {
        val res = ForbiddenAccount.call(HttpMethod.Get, "/api/party/clock", null, auth = false)
        if (res.status !in 200..299) error("clock ${res.status}")
        return res.body["now"]!!.jsonPrimitive.long
    }

    suspend fun enabled(): Boolean = true

    private suspend fun call(action: String, params: JsonObject): PartySnapshot =
        json.decodeFromString(PartySnapshot.serializer(), post(action, params))

    private suspend fun post(action: String, params: JsonObject): String {
        if (!ForbiddenAccount.isSignedIn) return """{"error":"sign_in_required"}"""
        val res = ForbiddenAccount.call(HttpMethod.Post, "/api/party/$action", params.toString())
        return when {
            res.status == 401 -> """{"error":"sign_in_required"}"""
            res.status !in 200..299 && res.body.isEmpty() -> error("party $action ${res.status}")
            else -> res.body.toString()
        }
    }

    private fun JsonObjectBuilder.putIdentity(identity: PartyIdentity) {
        put("device_id", identity.deviceId)
        put("display_name", identity.displayName)
        put("avatar_url", identity.avatarUrl)
        put("avatar_color", identity.avatarColor)
    }

    private fun String.encodeUrl(): String = buildString {
        for (b in this@encodeUrl.encodeToByteArray()) {
            val c = b.toInt().toChar()
            if (c.isLetterOrDigit() && c.code < 128 || c in "-_.~") append(c)
            else append('%').append(((b.toInt() and 0xFF) + 0x100).toString(16).substring(1).uppercase())
        }
    }
}
