package gallerybridge.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The two keys of a pairing. The phone keeps [phoneKey]; Claude gets [claudeKey], which is derived
 * from it one way, so Claude's key cannot be used to pose as the phone.
 */
class Pairing(val phoneKey: String) {
    val claudeKey: String = encode(
        MessageDigest.getInstance("SHA-256").digest("gallery-bridge/claude/v1:$phoneKey".toByteArray()),
    )

    companion object {
        fun create(): Pairing = Pairing(encode(ByteArray(32).also(SecureRandom()::nextBytes)))
        private fun encode(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }
}

object RelayUrl {
    /** Parses what the owner typed. Null unless it is an https address (http is allowed for localhost). */
    fun parse(input: String): HttpUrl? {
        val text = input.trim().trimEnd('/').removeSuffix("/mcp")
        val url = (if ("://" in text) text else "https://$text").toHttpUrlOrNull() ?: return null
        val local = url.host == "localhost" || url.host == "127.0.0.1"
        return url.takeIf { it.isHttps || local }
    }

    fun connectorUrl(relay: HttpUrl): String = relay.newBuilder().addPathSegment("mcp").build().toString()
}

/** Keeps an outgoing WebSocket to the relay open and answers the requests that arrive on it. */
class BridgeClient(
    private val relay: HttpUrl,
    private val pairing: Pairing,
    private val server: McpServer,
    private val onState: (State) -> Unit,
) {
    sealed interface State {
        data object Connecting : State
        data object Connected : State

        /** Disconnected; will try again by itself. */
        data class Waiting(val problem: String) : State

        /** Disconnected for good. */
        data class Stopped(val problem: String?) : State
    }

    @Serializable
    private data class Envelope(val id: String, val body: String? = null)

    private val http = OkHttpClient.Builder()
        .pingInterval(30, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)
        .build()
    private val workers = Executors.newFixedThreadPool(3)
    private val timer = Executors.newSingleThreadScheduledExecutor()
    private var socket: WebSocket? = null
    private var failures = 0
    private var stopped = false

    @Synchronized
    fun start() {
        if (stopped) return
        onState(State.Connecting)
        val request = Request.Builder()
            .url(relay.newBuilder().addPathSegment("phone").build())
            .header("Authorization", "Bearer ${pairing.phoneKey}")
            .build()
        socket = http.newWebSocket(request, Listener())
    }

    fun stop() = stop(null)

    @Synchronized
    private fun stop(problem: String?) {
        if (stopped) return
        stopped = true
        socket?.close(1000, null)
        workers.shutdownNow()
        timer.shutdownNow()
        http.dispatcher.executorService.shutdown()
        onState(State.Stopped(problem))
    }

    @Synchronized
    private fun lost(webSocket: WebSocket, problem: String) {
        if (stopped || webSocket !== socket) return
        socket = null
        onState(State.Waiting(problem))
        val delay = minOf(60L, 2L shl minOf(failures, 5))
        failures++
        timer.schedule(::start, delay, TimeUnit.SECONDS)
    }

    @Synchronized
    private fun opened() {
        if (stopped) return
        failures = 0
        onState(State.Connected)
    }

    private inner class Listener : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) = opened()

        override fun onMessage(webSocket: WebSocket, text: String) {
            synchronized(this@BridgeClient) {
                if (stopped) return
                workers.execute {
                    val request = Json.decodeFromString<Envelope>(text)
                    val reply = Envelope(request.id, request.body?.let(server::handle))
                    webSocket.send(Json.encodeToString(reply))
                }
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
            if (code == REPLACED) stop("replaced") else lost(webSocket, "closed ($code)")
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val problem = if (response != null) "HTTP ${response.code}" else t.message ?: t.javaClass.simpleName
            lost(webSocket, problem)
        }
    }

    companion object {
        /** Close code the relay uses when the same phone key connects from somewhere else. */
        const val REPLACED = 4000
    }
}
