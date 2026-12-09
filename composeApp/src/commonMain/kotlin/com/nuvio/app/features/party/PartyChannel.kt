package com.nuvio.app.features.party

import com.nuvio.app.core.network.createApiHttpClient
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.concurrent.Volatile
import kotlin.time.Duration.Companion.seconds

/**
 * Forbidden Video: the live part of a watch party (play/pause/seek, chat, who is online) over a
 * WebSocket to forbiddentv.com — the same channel the TV app uses. Reconnects by itself.
 *
 *   client -> {t:"broadcast", event, payload} | {t:"track", state}
 *   server -> {t:"broadcast", event, payload} | {t:"presence", joins:{id:state}, leaves:{id:state}}
 */
internal class PartyChannel(
    private val partyId: String,
    private val memberId: String,
    @Suppress("unused") private val events: List<String> = PARTY_EVENTS,
) {
    @Volatile private var session: DefaultClientWebSocketSession? = null
    @Volatile private var connected = false
    @Volatile private var closed = false
    @Volatile private var lastTracked: JsonObject? = null
    private var loop: Job? = null

    val isConnected: Boolean
        get() = connected

    suspend fun open(
        scope: CoroutineScope,
        onMessage: (String, JsonObject) -> Unit,
        onConnected: (Boolean) -> Unit,
        onPresence: ((joins: Map<String, JsonObject>, leaves: Map<String, JsonObject>) -> Unit)? = null,
    ) {
        closed = false
        loop = scope.launch {
            var backoffMs = 1_000L
            while (isActive && !closed) {
                try {
                    http.webSocket(PartyApi.socketUrl(partyId, memberId)) {
                        session = this
                        connected = true
                        backoffMs = 1_000L
                        onConnected(true)
                        lastTracked?.let { sendRaw("track", it) }
                        for (frame in incoming) {
                            val text = (frame as? Frame.Text)?.readText() ?: continue
                            handle(text, onMessage, onPresence)
                        }
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Throwable) {
                    // Dropped or refused: try again below.
                }
                session = null
                if (connected) {
                    connected = false
                    onConnected(false)
                }
                if (closed) break
                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
            }
        }
    }

    private fun handle(
        text: String,
        onMessage: (String, JsonObject) -> Unit,
        onPresence: ((Map<String, JsonObject>, Map<String, JsonObject>) -> Unit)?,
    ) {
        val msg = runCatching { PartyApi.json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
        when (msg["t"]?.jsonPrimitive?.contentOrNull) {
            "broadcast" -> {
                val event = msg["event"]?.jsonPrimitive?.contentOrNull ?: return
                val payload = runCatching { msg["payload"]!!.jsonObject }.getOrNull() ?: return
                onMessage(event, payload)
            }
            "presence" -> {
                val joins = runCatching { msg["joins"]!!.jsonObject.mapValues { it.value.jsonObject } }.getOrDefault(emptyMap())
                val leaves = runCatching { msg["leaves"]!!.jsonObject.mapValues { it.value.jsonObject } }.getOrDefault(emptyMap())
                onPresence?.invoke(joins, leaves)
            }
        }
    }

    suspend fun send(event: String, payload: JsonObject) {
        val ws = session ?: return
        if (!connected) return
        runCatching {
            ws.send(Frame.Text(buildJsonObject {
                put("t", "broadcast")
                put("event", event)
                put("payload", payload)
            }.toString()))
        }
    }

    suspend fun track(payload: JsonObject) {
        lastTracked = payload
        if (!connected) return
        sendRaw("track", payload)
    }

    private suspend fun sendRaw(type: String, state: JsonObject) {
        val ws = session ?: return
        runCatching {
            ws.send(Frame.Text(buildJsonObject {
                put("t", type)
                put("state", state)
            }.toString()))
        }
    }

    suspend fun close() {
        closed = true
        connected = false
        runCatching { session?.close() }
        session = null
        loop?.cancel()
        loop = null
    }

    companion object {
        val PARTY_EVENTS = listOf("state", "state_request", "status", "control", "member_joined", "member_left", "ended", "media", "stream", "chat")
        val COMPANION_EVENTS = listOf("chat", "media", "member_left", "ended")

        private val http: HttpClient by lazy {
            createApiHttpClient().config {
                install(WebSockets) { pingInterval = 20.seconds }
            }
        }
    }
}
