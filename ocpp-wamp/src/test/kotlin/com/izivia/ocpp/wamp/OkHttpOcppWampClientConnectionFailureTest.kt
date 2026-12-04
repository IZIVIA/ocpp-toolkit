package com.izivia.ocpp.wamp

import com.izivia.ocpp.OcppVersion.OCPP_1_6
import com.izivia.ocpp.wamp.client.ConnectionListener
import com.izivia.ocpp.wamp.client.ConnectionState
import com.izivia.ocpp.wamp.client.OcppWampClient
import org.http4k.core.Uri
import org.junit.jupiter.api.Test
import strikt.api.expectThat
import strikt.api.expectThrows
import strikt.assertions.isA
import strikt.assertions.isEqualTo
import strikt.assertions.isFalse
import strikt.assertions.isTrue
import java.io.IOException
import java.net.ConnectException
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Unless a test starts its own server, nothing listens on the target port, so every attempt fails while the client
 * is still connecting.
 */
class OkHttpOcppWampClientConnectionFailureTest {
    private val target = Uri.of("ws://localhost:${getFreePort()}/ws")

    @Test
    fun `should notify a connection failure, not a connection lost, when connecting fails`() {
        val listener = RecordingListener()
        val client = newClient(autoReconnect = false)

        expectThrows<IOException> { client.connect(listener) }

        expectThat(listener.failures.get()).isEqualTo(1)
        expectThat(listener.lastFailure.get()).isA<ConnectException>()
        expectThat(listener.losses.get()).isEqualTo(0)
    }

    @Test
    fun `should not report a connection lost while auto-reconnect attempts fail`() {
        // a second failure proves the reconnection cycle does not report a connection lost either
        val listener = RecordingListener(expectedFailureCount = 2)
        val client = newClient(autoReconnect = true)

        client.connect(listener)
        try {
            expectThat(listener.expectedFailures.await(5, TimeUnit.SECONDS)).isTrue()
        } finally {
            client.close()
        }

        expectThat(listener.losses.get()).isEqualTo(0)
    }

    @Test
    fun `should notify a connection failure when connecting times out`() {
        ServerSocket(0).use { server ->
            val stall = thread { stallHandshake(server) }
            val listener = RecordingListener()
            val client = newClient(
                autoReconnect = false,
                target = Uri.of("ws://localhost:${server.localPort}/ws"),
                timeoutInMs = 1_000
            )

            expectThrows<IOException> { client.connect(listener) }

            expectThat(listener.failures.get()).isEqualTo(1)
            expectThat(listener.lastFailure.get()).isA<TimeoutException>()
            server.close()
            stall.join(5_000)
        }
    }

    @Test
    fun `should not adopt a handshake that completes after connect timed out`() {
        ServerSocket(0).use { server ->
            val strayUpgraded = CompletableFuture<Boolean>()
            val serving = thread {
                runCatching {
                    server.accept().use { stray ->
                        strayUpgraded.complete(stallThenUpgrade(stray, stallInMs = 2_500))
                    }
                    server.accept().use { next ->
                        upgrade(next)
                        holdUntilClosed(server)
                    }
                }.onFailure { strayUpgraded.completeExceptionally(it) }
            }
            val client = newClient(
                autoReconnect = false,
                target = Uri.of("ws://localhost:${server.localPort}/ws"),
                timeoutInMs = 1_000
            )

            expectThrows<IOException> { client.connect(RecordingListener()) }
                .get { cause }.isA<TimeoutException>()

            // the stray socket is gone before the server could finish its handshake
            expectThat(strayUpgraded.get(5, TimeUnit.SECONDS)).isFalse()
            expectThat(client.state).isEqualTo(ConnectionState.DISCONNECTED)

            val listener = RecordingListener()
            client.connect(listener)
            try {
                expectThat(client.state).isEqualTo(ConnectionState.CONNECTED)
            } finally {
                client.close()
                server.close()
                serving.join(5_000)
            }
            expectThat(listener.losses.get()).isEqualTo(0)
        }
    }

    @Test
    fun `should not let a stale socket failure disturb the next connection`() {
        ServerSocket(0).use { server ->
            val previous = CompletableFuture<Socket>()
            val serving = thread {
                runCatching {
                    previous.complete(server.accept().also { upgrade(it) })
                    server.accept().use { next ->
                        upgrade(next)
                        holdUntilClosed(server)
                    }
                }.onFailure { previous.completeExceptionally(it) }
            }
            val client = newClient(
                autoReconnect = false,
                target = Uri.of("ws://localhost:${server.localPort}/ws"),
                timeoutInMs = 1_000
            )
            client.connect(RecordingListener())
            client.close()
            val listener = RecordingListener()
            client.connect(listener)

            try {
                // the previous socket fails only now, while the next connection is open
                previous.get(5, TimeUnit.SECONDS).close()
                Thread.sleep(500)

                expectThat(client.state).isEqualTo(ConnectionState.CONNECTED)
                expectThat(listener.losses.get()).isEqualTo(0)
            } finally {
                client.close()
                server.close()
                serving.join(5_000)
            }
        }
    }

    @Test
    fun `should reconnect without adopting a handshake that completes after the attempt timed out`() {
        ServerSocket(0).use { server ->
            val strayUpgraded = CompletableFuture<Boolean>()
            val serving = thread {
                runCatching {
                    server.accept().use { stray ->
                        strayUpgraded.complete(stallThenUpgrade(stray, stallInMs = 2_500))
                    }
                    server.accept().use { next ->
                        upgrade(next)
                        holdUntilClosed(server)
                    }
                }.onFailure { strayUpgraded.completeExceptionally(it) }
            }
            val listener = RecordingListener()
            val client = newClient(
                autoReconnect = true,
                target = Uri.of("ws://localhost:${server.localPort}/ws"),
                timeoutInMs = 1_000
            )

            client.connect(listener)
            try {
                expectThat(listener.connected.await(10, TimeUnit.SECONDS)).isTrue()
                expectThat(strayUpgraded.get(5, TimeUnit.SECONDS)).isFalse()
                expectThat(client.state).isEqualTo(ConnectionState.CONNECTED)
            } finally {
                client.close()
                server.close()
                serving.join(5_000)
            }
            expectThat(listener.losses.get()).isEqualTo(0)
        }
    }

    /**
     * Reads the upgrade request, starts the 101 answer, trickles headers for [stallInMs] so that OkHttp's read
     * timeout never fires, then ends the answer as a valid upgrade.
     *
     * @return true if the upgrade was answered in full, false if the client dropped the connection while it stalled
     */
    private fun stallThenUpgrade(socket: Socket, stallInMs: Long): Boolean {
        val key = readUpgradeKey(socket)
        val out = socket.getOutputStream()
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(stallInMs)
        return try {
            out.write("HTTP/1.1 101 Switching Protocols\r\n".toByteArray())
            while (System.nanoTime() < deadline) {
                out.write("X-Stall: 1\r\n".toByteArray())
                out.flush()
                Thread.sleep(100)
            }
            out.write(upgradeHeaders(key).toByteArray())
            out.flush()
            true
        } catch (e: IOException) {
            false
        }
    }

    private fun upgrade(socket: Socket) {
        val key = readUpgradeKey(socket)
        socket.getOutputStream().apply {
            write("HTTP/1.1 101 Switching Protocols\r\n${upgradeHeaders(key)}".toByteArray())
            flush()
        }
    }

    private fun readUpgradeKey(socket: Socket): String {
        val input = socket.getInputStream()
        val lines = generateSequence {
            val line = StringBuilder()
            while (!line.endsWith("\r\n")) {
                val b = input.read()
                if (b < 0) return@generateSequence null
                line.append(b.toChar())
            }
            line.removeSuffix("\r\n").toString()
        }.takeWhile { it.isNotEmpty() }.toList()
        return lines.first { it.startsWith("Sec-WebSocket-Key:", ignoreCase = true) }
            .substringAfter(':').trim()
    }

    private fun upgradeHeaders(key: String): String {
        val accept = Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-1").digest((key + WEBSOCKET_GUID).toByteArray())
        )
        return "Upgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n" +
            "Sec-WebSocket-Protocol: ${OCPP_1_6.subprotocol}\r\n\r\n"
    }

    private fun holdUntilClosed(server: ServerSocket) {
        while (!server.isClosed) {
            Thread.sleep(50)
        }
    }

    /**
     * Accepts the connection and trickles response headers without ever ending them, so OkHttp's read timeout
     * never fires and only the client's own connection timeout can end the attempt.
     */
    private fun stallHandshake(server: ServerSocket) {
        runCatching {
            server.accept().use { socket ->
                val out = socket.getOutputStream()
                out.write("HTTP/1.1 101 Switching Protocols\r\n".toByteArray())
                while (!server.isClosed) {
                    out.write("X-Stall: 1\r\n".toByteArray())
                    out.flush()
                    Thread.sleep(100)
                }
            }
        }
    }

    private fun newClient(autoReconnect: Boolean, target: Uri = this.target, timeoutInMs: Long = 5_000) =
        OcppWampClient.newClient(target, "chargepoint1", OCPP_1_6, timeoutInMs, autoReconnect = autoReconnect)

    private class RecordingListener(expectedFailureCount: Int = 1) : ConnectionListener {
        val failures = AtomicInteger()
        val losses = AtomicInteger()
        val lastFailure = AtomicReference<Throwable>()
        val expectedFailures = CountDownLatch(expectedFailureCount)
        val connected = CountDownLatch(1)

        override fun onConnected() {
            connected.countDown()
        }

        override fun onConnectionFailure(t: Throwable) {
            failures.incrementAndGet()
            lastFailure.set(t)
            expectedFailures.countDown()
        }

        override fun onConnectionLost(t: Throwable?) {
            losses.incrementAndGet()
        }
    }

    private companion object {
        const val WEBSOCKET_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
    }
}
