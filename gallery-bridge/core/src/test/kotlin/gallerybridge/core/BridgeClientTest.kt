package gallerybridge.core

import gallerybridge.core.BridgeClient.State
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class BridgeClientTest {
    private val relay = MockWebServer()
    private val states = LinkedBlockingQueue<State>()
    private val received = LinkedBlockingQueue<String>()
    private val client = BridgeClient(relay.url("/"), Pairing("key"), McpServer(emptyList(), "1"), states::add)

    @AfterTest
    fun cleanUp() {
        client.stop()
        relay.shutdown()
    }

    private fun next(): State? = states.poll(10, TimeUnit.SECONDS)

    private fun acceptThen(action: (WebSocket) -> Unit) = relay.enqueue(
        MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) = action(webSocket)
            override fun onMessage(webSocket: WebSocket, text: String) {
                received += text
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }
        }),
    )

    @Test
    fun `reconnects after a refusal and after a dropped connection, then answers`() {
        relay.enqueue(MockResponse().setResponseCode(503))
        acceptThen { it.close(1011, "restart") }
        acceptThen { it.send("""{"id":"r1","body":"{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"ping\"}"}""") }
        client.start()
        assertEquals(State.Connecting, next())
        assertEquals(State.Waiting("HTTP 503"), next())
        assertEquals(State.Connecting, next())
        assertEquals(State.Connected, next())
        assertIs<State.Waiting>(next())
        assertEquals(State.Connecting, next())
        assertEquals(State.Connected, next())
        assertEquals("""{"id":"r1","body":"{\"jsonrpc\":\"2.0\",\"id\":7,\"result\":{}}"}""", received.poll(5, TimeUnit.SECONDS))
        assertEquals("Bearer key", relay.takeRequest().getHeader("Authorization"))
    }

    @Test
    fun `gives way when the same key connects elsewhere`() {
        acceptThen { it.close(BridgeClient.REPLACED, "replaced") }
        client.start()
        assertEquals(listOf(State.Connecting, State.Connected, State.Stopped("replaced")), List(3) { next() })
        assertNull(states.poll(3, TimeUnit.SECONDS))
    }
}
