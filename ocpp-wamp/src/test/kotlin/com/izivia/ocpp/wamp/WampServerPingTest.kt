package com.izivia.ocpp.wamp

import com.izivia.ocpp.CSOcppId
import com.izivia.ocpp.OcppVersion.OCPP_1_6
import com.izivia.ocpp.wamp.RawWebSocketStation.Frame
import com.izivia.ocpp.wamp.messages.WampMessage
import com.izivia.ocpp.wamp.messages.WampMessageMeta
import com.izivia.ocpp.wamp.server.OcppWampServer
import com.izivia.ocpp.wamp.server.OcppWampServerHandler
import com.izivia.ocpp.wamp.server.asServer
import com.izivia.ocpp.wamp.server.impl.EventsListeners
import com.izivia.ocpp.wamp.server.impl.OcppWampServerSettings
import org.http4k.server.Http4kServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import strikt.api.expectThat
import strikt.assertions.all
import strikt.assertions.containsExactly
import strikt.assertions.isEmpty
import strikt.assertions.isEqualTo
import strikt.assertions.isFalse
import strikt.assertions.isGreaterThanOrEqualTo
import strikt.assertions.isLessThan
import strikt.assertions.isNotEmpty
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.nio.ByteBuffer
import java.util.concurrent.CompletionStage
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.TimeSource

/** The server-initiated Ping, against a real Undertow socket. */
class WampServerPingTest {
    private val port = getFreePort()
    private val closeEvents = CopyOnWriteArrayList<CSOcppId>()
    private val httpClient = HttpClient.newHttpClient()
    private val clients = CopyOnWriteArrayList<WebSocket>()
    private val rawStations = CopyOnWriteArrayList<RawWebSocketStation>()
    private lateinit var server: Http4kServer

    @BeforeEach
    fun startServer() {
        val wampServer = OcppWampServer.newServer(
            setOf(OCPP_1_6),
            settings = OcppWampServerSettings(pingIntervalInMs = PING_INTERVAL_MS, pongTimeoutInMs = PONG_TIMEOUT_MS),
            listeners = EventsListeners(onWsCloseHandler = { id, _ -> closeEvents.add(id) })
        )
        wampServer.register(object : OcppWampServerHandler {
            override fun accept(ocppId: CSOcppId): Boolean = true

            override fun onAction(meta: WampMessageMeta, msg: WampMessage): WampMessage? =
                WampMessage.CallResult(msg.msgId, "{}")
        })
        server = wampServer.asServer(port).start()
    }

    @AfterEach
    fun stopServer() {
        // HttpClient.close() waits for every open WebSocket
        clients.forEach { it.abort() }
        rawStations.forEach { it.close() }
        httpClient.close()
        server.stop()
    }

    @Test
    fun `should keep a peer that answers pings connected across several intervals`() {
        val receivedPings = AtomicInteger()
        val ws = httpClient.newWebSocketBuilder()
            .subprotocols(OCPP_1_6.subprotocol)
            .buildAsync(
                URI("ws://localhost:$port/ws/CS1"),
                object : WebSocket.Listener {
                    // the JDK client answers every Ping with a Pong on its own
                    override fun onPing(webSocket: WebSocket, message: ByteBuffer): CompletionStage<*>? {
                        receivedPings.incrementAndGet()
                        return super.onPing(webSocket, message)
                    }
                }
            )
            .get(5, TimeUnit.SECONDS)
            .also(clients::add)

        runWithTimeout { expectThat(receivedPings.get()).isGreaterThanOrEqualTo(4) }

        expectThat(ws.isInputClosed).isFalse()
        expectThat(closeEvents).isEmpty()
    }

    @Test
    fun `should close a silent peer with going away within the interval and the pong timeout`() {
        val connectedAt = TimeSource.Monotonic.markNow()
        val station = RawWebSocketStation(port, "CS1").also(rawStations::add)
        expectThat(station.status).isEqualTo("HTTP/1.1 101 Switching Protocols")

        // the next Ping may be sent as the unanswered one times out, the timeout being the interval
        val frames = generateSequence { station.readFrame() }.takeWhileInclusive { it.opcode != Frame.CLOSE }.toList()
        val elapsed = connectedAt.elapsedNow().inWholeMilliseconds
        val close = frames.last()

        expectThat(frames.dropLast(1).map { it.opcode }).isNotEmpty().all { isEqualTo(Frame.PING) }
        expectThat(close.opcode).isEqualTo(Frame.CLOSE)
        expectThat(close.closeCode).isEqualTo(1001)
        expectThat(elapsed).isGreaterThanOrEqualTo(PING_INTERVAL_MS + PONG_TIMEOUT_MS)
            .isLessThan(PING_INTERVAL_MS + PONG_TIMEOUT_MS + SLACK_MS)
        runWithTimeout { expectThat(closeEvents).containsExactly("CS1") }
    }

    private fun <T> Sequence<T>.takeWhileInclusive(predicate: (T) -> Boolean): Sequence<T> = sequence {
        for (item in this@takeWhileInclusive) {
            yield(item)
            if (!predicate(item)) break
        }
    }

    private companion object {
        const val PING_INTERVAL_MS = 200L
        const val PONG_TIMEOUT_MS = 200L
        const val SLACK_MS = 2_000L
    }
}
