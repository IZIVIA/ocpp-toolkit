package com.izivia.ocpp.wamp.server.impl

import com.izivia.ocpp.CSOcppId
import com.izivia.ocpp.OcppVersion.OCPP_1_6
import com.izivia.ocpp.utils.MessageErrorCode
import com.izivia.ocpp.utils.OcppErrorCategory
import com.izivia.ocpp.utils.OcppErrorEvent
import com.izivia.ocpp.utils.OcppErrorListener
import com.izivia.ocpp.wamp.getFreePort
import com.izivia.ocpp.wamp.messages.WampMessage
import com.izivia.ocpp.wamp.messages.WampMessageMeta
import com.izivia.ocpp.wamp.messages.WampMessageType
import com.izivia.ocpp.wamp.server.OcppWampServer
import com.izivia.ocpp.wamp.server.OcppWampServerHandler
import com.izivia.ocpp.wamp.server.asServer
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.http4k.server.Http4kServer
import org.junit.jupiter.api.Test
import strikt.api.expectThat
import strikt.api.expectThrows
import strikt.assertions.all
import strikt.assertions.contains
import strikt.assertions.containsExactlyInAnyOrder
import strikt.assertions.isA
import strikt.assertions.isEqualTo
import strikt.assertions.isFalse
import strikt.assertions.isLessThan
import strikt.assertions.isLessThanOrEqualTo
import strikt.assertions.isNotNull
import strikt.assertions.isNull
import strikt.assertions.isTrue
import strikt.assertions.single
import strikt.assertions.startsWith
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.time.measureTime

class OcppWampServerCallsExecutorTest {

    @Test
    fun `should bound the default executor by the number of processors and a queue of 1024 calls`() {
        val settings = OcppWampServerSettings()

        expectThat(settings) {
            get { timeoutInMs }.isEqualTo(30_000)
            get { maxConcurrentCalls }.isEqualTo(32 * Runtime.getRuntime().availableProcessors())
            get { maxQueuedCalls }.isEqualTo(1024)
            get { maxCallsPerStation }.isEqualTo(4)
        }
        val executor = settings.buildCallsExecutor()
        try {
            expectThat(executor).isA<ToolkitOwnedExecutor>().and {
                get { corePoolSize }.isEqualTo(settings.maxConcurrentCalls)
                get { maximumPoolSize }.isEqualTo(settings.maxConcurrentCalls)
                get { queue.remainingCapacity() }.isEqualTo(1024)
                get { rejectedExecutionHandler }.isA<ThreadPoolExecutor.AbortPolicy>()
            }
        } finally {
            (executor as ExecutorService).shutdownNow()
        }
    }

    @Test
    fun `should refuse call bounds that cannot run a call`() {
        expectThrows<IllegalArgumentException> { OcppWampServerSettings(maxConcurrentCalls = 0) }
            .get { message }.isNotNull().contains("maxConcurrentCalls").contains("0")
        expectThrows<IllegalArgumentException> { OcppWampServerSettings(maxConcurrentCalls = -3) }
            .get { message }.isNotNull().contains("maxConcurrentCalls").contains("-3")
        expectThrows<IllegalArgumentException> { OcppWampServerSettings(maxQueuedCalls = -1) }
            .get { message }.isNotNull().contains("maxQueuedCalls").contains("-1")
        expectThat(OcppWampServerSettings(200, maxQueuedCalls = 0).maxQueuedCalls).isEqualTo(0)
        expectThrows<IllegalArgumentException> { OcppWampServerSettings(maxCallsPerStation = 0) }
            .get { message }.isNotNull().contains("maxCallsPerStation").contains("0")
        expectThrows<IllegalArgumentException> { OcppWampServerSettings(maxCallsPerStation = -2) }
            .get { message }.isNotNull().contains("maxCallsPerStation").contains("-2")
    }

    @Test
    fun `should answer a call over the bounds once with an InternalError and report it once`() {
        withServer(OcppWampServerSettings(timeoutInMs = 10_000, maxConcurrentCalls = 2, maxQueuedCalls = 1)) {
            val station = connect("CS1")
            station.send(blocked("block-1"), blocked("block-2"))
            awaitStarted(2)
            station.send(blocked("block-3"))
            station.send(call("over-1"))

            expectThat(station.next()).isEqualTo("""[4,"over-1","InternalError","Internal error",{}]""")
            release()
            expectThat((1..3).map { station.next().resultId() })
                .containsExactlyInAnyOrder("block-1", "block-2", "block-3")
            expectThat(station.noMoreFrames()).isTrue()
            expectThat(runs).isEqualTo(mapOf("block-1" to 1, "block-2" to 1, "block-3" to 1))
            expectThat(events).single().and {
                get { category }.isEqualTo(OcppErrorCategory.TRANSPORT_ERROR)
                get { errorCode }.isEqualTo(MessageErrorCode.INTERNAL_ERROR)
                get { messageId }.isEqualTo("over-1")
            }
            // the rejected call is no longer counted in flight: shutdown does not wait for it
            expectThat(measureTime { wampServer.shutdown() }).isLessThan(5.seconds)
        }
    }

    @Test
    fun `should run calls on at most maxConcurrentCalls named daemon threads`() {
        withServer(OcppWampServerSettings(maxConcurrentCalls = 2, maxQueuedCalls = 2)) {
            val station = connect("CS1")
            station.send(blocked("block-1"), blocked("block-2"), blocked("block-3"), blocked("block-4"))
            awaitStarted(2)
            release()

            expectThat((1..4).map { station.next().resultId() })
                .containsExactlyInAnyOrder("block-1", "block-2", "block-3", "block-4")
            expectThat(threads.toSet()) {
                get { size }.isLessThanOrEqualTo(2)
                all {
                    get { name }.startsWith("ocpp-wamp-call-")
                    get { isDaemon }.isTrue()
                }
            }
        }
    }

    @Test
    fun `should reject a call when every thread is busy and nothing may be queued`() {
        withServer(OcppWampServerSettings(maxConcurrentCalls = 2, maxQueuedCalls = 0)) {
            val station = connect("CS1")
            station.send(blocked("block-1"), blocked("block-2"))
            awaitStarted(2)
            station.send(call("over-1"))

            expectThat(station.next()).isEqualTo("""[4,"over-1","InternalError","Internal error",{}]""")
            release()
            expectThat((1..2).map { station.next().resultId() }).containsExactlyInAnyOrder("block-1", "block-2")
            expectThat(events).single().get { messageId }.isEqualTo("over-1")
        }
    }

    @Test
    fun `should serve another station while capacity remains`() {
        withServer(OcppWampServerSettings(maxConcurrentCalls = 3, maxQueuedCalls = 0)) {
            val busy = connect("CS1")
            val other = connect("CS2")
            busy.send(blocked("block-1"), blocked("block-2"))
            awaitStarted(2)

            other.send(call("other-1"))

            expectThat(other.next().resultId()).isEqualTo("other-1")
            release()
            expectThat((1..2).map { busy.next().resultId() }).containsExactlyInAnyOrder("block-1", "block-2")
            expectThat(events.toList()).isEqualTo(emptyList())
        }
    }

    @Test
    fun `should reject a station's call beyond its bound while another station is still served`() {
        withServer(OcppWampServerSettings(maxConcurrentCalls = 3, maxQueuedCalls = 0, maxCallsPerStation = 2)) {
            val busy = connect("CS1")
            val other = connect("CS2")
            busy.send(blocked("block-1"), blocked("block-2"))
            awaitStarted(2)

            // without the bound per station, this call would take the last thread
            busy.send(blocked("over-1"))
            expectThat(busy.next()).isEqualTo("""[4,"over-1","InternalError","Internal error",{}]""")
            other.send(call("other-1"))

            expectThat(other.next().resultId()).isEqualTo("other-1")
            release()
            expectThat((1..2).map { busy.next().resultId() }).containsExactlyInAnyOrder("block-1", "block-2")
            expectThat(busy.noMoreFrames()).isTrue()
            expectThat(runs["over-1"]).isNull()
            expectThat(events).single().and {
                get { category }.isEqualTo(OcppErrorCategory.TRANSPORT_ERROR)
                get { errorCode }.isEqualTo(MessageErrorCode.INTERNAL_ERROR)
                get { ocppId }.isEqualTo("CS1")
                get { messageId }.isEqualTo("over-1")
                get { cause }.isA<RejectedExecutionException>()
            }
            awaitNoCallInFlight()
        }
    }

    @Test
    fun `should count the calls of a station over its successive connections`() {
        withServer(OcppWampServerSettings(maxConcurrentCalls = 3, maxQueuedCalls = 0, maxCallsPerStation = 2)) {
            val first = connect("CS1")
            first.send(blocked("block-1"), blocked("block-2"))
            awaitStarted(2)

            // the replacement connection does not reset the count while the calls of the first one still run
            val second = connect("CS1")
            second.send(call("again-1"))
            expectThat(second.next()).isEqualTo("""[4,"again-1","InternalError","Internal error",{}]""")

            release()
            // the calls of the closed connection still free their slots once they end
            awaitNoCallInFlight()
            second.send(call("again-2"))
            expectThat(second.next().resultId()).isEqualTo("again-2")
            expectThat(events.map { it.messageId }).isEqualTo(listOf("again-1"))
        }
    }

    @Test
    fun `should count the calls of a station over its connections whatever the case of its id`() {
        withServer(OcppWampServerSettings(maxConcurrentCalls = 3, maxQueuedCalls = 0, maxCallsPerStation = 2)) {
            val first = connect("CP1")
            first.send(blocked("block-1"), blocked("block-2"))
            awaitStarted(2)

            // the server registers the connections of a station case-insensitively: so does the bound
            val second = connect("cp1")
            second.send(call("again-1"))
            expectThat(second.next()).isEqualTo("""[4,"again-1","InternalError","Internal error",{}]""")

            release()
            awaitNoCallInFlight()
            expectThat(events.map { it.messageId }).isEqualTo(listOf("again-1"))
        }
    }

    @Test
    fun `should free the slot of a station once its call is answered`() {
        withServer(OcppWampServerSettings(maxCallsPerStation = 1)) {
            val station = connect("CS1")
            station.send(call("call-1"))
            expectThat(station.next().resultId()).isEqualTo("call-1")
            awaitNoCallInFlight()

            station.send(call("call-2"))
            expectThat(station.next().resultId()).isEqualTo("call-2")
            expectThat(events.toList()).isEqualTo(emptyList())
        }
    }

    @Test
    fun `should free the slot of a station once its handler failed`() {
        withServer(OcppWampServerSettings(maxCallsPerStation = 1)) {
            val station = connect("CS1")
            station.send(failing("fail-1"))
            expectThat(station.next()).isEqualTo("""[4,"fail-1","InternalError","Internal error",{}]""")
            awaitNoCallInFlight()

            station.send(call("call-1"))
            expectThat(station.next().resultId()).isEqualTo("call-1")
            expectThat(events).single().get { category }.isEqualTo(OcppErrorCategory.HANDLER_ERROR)
        }
    }

    @Test
    fun `should free the slot of a station once the executor rejected its call`() {
        withServer(OcppWampServerSettings(maxConcurrentCalls = 1, maxQueuedCalls = 0, maxCallsPerStation = 1)) {
            val station = connect("CS1")
            val other = connect("CS2")
            other.send(blocked("block-1"))
            awaitStarted(1)

            station.send(call("rejected-1"))
            expectThat(station.next()).isEqualTo("""[4,"rejected-1","InternalError","Internal error",{}]""")
            awaitCallsInFlight(mapOf("cs2" to 1))

            release()
            expectThat(other.next().resultId()).isEqualTo("block-1")
            awaitNoCallInFlight()
            station.send(call("call-1"))
            expectThat(station.next().resultId()).isEqualTo("call-1")
            expectThat(events).single().get { cause }.isA<RejectedExecutionException>()
        }
    }

    @Test
    fun `should free the slots of the calls dropped when the shutdown drain times out`() {
        withServer(OcppWampServerSettings(timeoutInMs = 300, maxConcurrentCalls = 1, maxQueuedCalls = 1)) {
            val station = connect("CS1")
            // never released before the end of the test: only an interruption ends it
            station.send(blocked("block-1"))
            awaitStarted(1)
            station.send(call("queued-1"))
            awaitQueued(1)

            wampServer.shutdown()

            expectThat(runs["queued-1"]).isNull()
            awaitNoCallInFlight()
        }
    }

    @Test
    fun `should bound the calls of a station on an executor of the caller`() {
        val own = Executors.newFixedThreadPool(4)
        try {
            val settings = object : OcppWampServerSettings(maxCallsPerStation = 1) {
                override fun buildCallsExecutor(): Executor = own
            }
            withServer(settings) {
                val busy = connect("CS1")
                val other = connect("CS2")
                busy.send(blocked("block-1"))
                awaitStarted(1)

                busy.send(call("over-1"))
                expectThat(busy.next()).isEqualTo("""[4,"over-1","InternalError","Internal error",{}]""")
                other.send(call("other-1"))
                expectThat(other.next().resultId()).isEqualTo("other-1")

                release()
                expectThat(busy.next().resultId()).isEqualTo("block-1")
                expectThat(events).single().get { messageId }.isEqualTo("over-1")
                awaitNoCallInFlight()
            }
        } finally {
            own.shutdownNow()
        }
    }

    @Test
    fun `should wait for the calls in flight then stop the threads of its own executor on shutdown`() {
        withServer(OcppWampServerSettings(timeoutInMs = 10_000, maxConcurrentCalls = 2, maxQueuedCalls = 1)) {
            val station = connect("CS1")
            station.send(blocked("block-1"), blocked("block-2"), blocked("block-3"))
            awaitStarted(2)
            // block-3 must be in flight before the shutdown starts: read after it, it would be rejected
            awaitQueued(1)

            val shutdownDone = CountDownLatch(1)
            val shutdownThread = thread(name = "test-shutdown") {
                wampServer.shutdown()
                shutdownDone.countDown()
            }
            station.awaitShuttingDown()
            expectThat(shutdownDone.count).isEqualTo(1)
            release()

            expectThat((1..3).map { station.next().resultId() })
                .containsExactlyInAnyOrder("block-1", "block-2", "block-3")
            expectThat(shutdownDone.await(10, TimeUnit.SECONDS)).isTrue()
            shutdownThread.join(5_000)
            // awaitTermination returns slightly before a worker thread dies
            threads.toSet().forEach { it.join(5_000) }
            expectThat(threads.toSet()).all { get { isAlive }.isFalse() }
            expectThat((builtExecutor.get() as ExecutorService).isTerminated).isTrue()

            // a second shutdown is harmless
            expectThat(measureTime { wampServer.shutdown() }).isLessThan(5.seconds)
        }
    }

    @Test
    fun `should drop the queued calls and interrupt the running ones when the shutdown drain times out`() {
        val timeoutInMs = 300L
        withServer(OcppWampServerSettings(timeoutInMs = timeoutInMs, maxConcurrentCalls = 2, maxQueuedCalls = 1)) {
            val station = connect("CS1")
            // never released before the end of the test: only an interruption ends it
            station.send(blocked("block-1"))
            // ends once the connection is closed, freeing a thread that a queued call left there would then take
            station.send(blockedUntilClosed("closed-1"))
            awaitStarted(2)
            station.send(call("queued-1"))
            awaitQueued(1)

            val start = TimeSource.Monotonic.markNow()
            wampServer.shutdown()
            expectThat(start.elapsedNow()).isLessThan(timeoutInMs.milliseconds + 3.seconds)

            expectThat(station.closed.count).describedAs("connection closed").isEqualTo(0)
            expectThat(threads.toSet()) {
                get { size }.isEqualTo(2)
                all { get { join(3_000); isAlive }.isFalse() }
            }
            expectThat(runs["queued-1"]).isNull()
            // the dropped call is no longer counted in flight: a second shutdown does not wait for it
            expectThat(measureTime { wampServer.shutdown() }).isLessThan(timeoutInMs.milliseconds)
        }
    }

    @Test
    fun `should shut down the default executor returned by an override`() {
        val settings = object : OcppWampServerSettings(maxConcurrentCalls = 2) {
            override fun buildCallsExecutor() = super.buildCallsExecutor()
        }
        withServer(settings) {
            val station = connect("CS1")
            station.send(call("call-1"))
            expectThat(station.next().resultId()).isEqualTo("call-1")

            wampServer.shutdown()

            expectThat((builtExecutor.get() as ExecutorService).isShutdown).isTrue()
        }
    }

    @Test
    fun `should leave the executor of the caller running on shutdown`() {
        val own = Executors.newFixedThreadPool(2)
        try {
            val settings = object : OcppWampServerSettings(maxConcurrentCalls = 1, maxQueuedCalls = 0) {
                override fun buildCallsExecutor(): Executor = own
            }
            withServer(settings) {
                val station = connect("CS1")
                station.send(call("call-1"))
                expectThat(station.next().resultId()).isEqualTo("call-1")

                wampServer.shutdown()

                expectThat(own.isShutdown).isFalse()
                expectThat(own.submit<String> { "still running" }.get(5, TimeUnit.SECONDS)).isEqualTo("still running")
            }
        } finally {
            own.shutdownNow()
        }
    }

    private fun call(id: String) = """[2,"$id","Heartbeat",{}]"""

    private fun blocked(id: String) = """[2,"$id","Heartbeat",{"block":true}]"""

    private fun failing(id: String) = """[2,"$id","Heartbeat",{"fail":true}]"""

    private fun blockedUntilClosed(id: String) = """[2,"$id","Heartbeat",{"untilClosed":true}]"""

    private fun String.resultId(): String =
        WampMessage.parse(this).let {
            expectThat(it).isNotNull().get { msgType }.isEqualTo(WampMessageType.CALL_RESULT)
            it!!.msgId
        }

    /** A real server whose handler answers every call, after waiting for [release] when the call asks to block. */
    private class Harness(
        val wampServer: OcppWampServer,
        val server: Http4kServer,
        val port: Int,
        val events: List<OcppErrorEvent>,
        val builtExecutor: AtomicReference<Executor>
    ) {
        val threads = CopyOnWriteArrayList<Thread>()
        private val counts = ConcurrentHashMap<String, AtomicInteger>()
        private val started = LinkedBlockingQueue<String>()
        private val released = CountDownLatch(1)
        private val connectionClosed = CountDownLatch(1)
        private val http = OkHttpClient()
        private val clients = CopyOnWriteArrayList<WebSocket>()

        val runs: Map<String, Int> get() = counts.mapValues { it.value.get() }

        fun onAction(msg: WampMessage): WampMessage {
            threads.add(Thread.currentThread())
            counts.computeIfAbsent(msg.msgId) { AtomicInteger() }.incrementAndGet()
            if (msg.payload.contains("fail")) {
                throw IllegalStateException("failing on purpose")
            } else if (msg.payload.contains("untilClosed")) {
                started.add(msg.msgId)
                check(connectionClosed.await(10, TimeUnit.SECONDS)) { "no connection closed for ${msg.msgId}" }
            } else if (msg.payload.contains("block")) {
                started.add(msg.msgId)
                check(released.await(10, TimeUnit.SECONDS)) { "the test never released ${msg.msgId}" }
            }
            return WampMessage.CallResult(msg.msgId, "{}")
        }

        fun awaitStarted(count: Int) = repeat(count) {
            started.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("no blocked call started within 5 s")
        }

        fun release() = released.countDown()

        // no hook tells when the executor queued a call: poll its queue, within a bound that fails loudly
        fun awaitQueued(count: Int) {
            val queue = (builtExecutor.get() as ThreadPoolExecutor).queue
            val start = TimeSource.Monotonic.markNow()
            while (queue.size < count) {
                if (start.elapsedNow() > 5.seconds) throw AssertionError("$count calls not queued within 5 s")
                Thread.sleep(5)
            }
        }

        fun awaitNoCallInFlight() = awaitCallsInFlight(emptyMap())

        // the slot of a call is freed once its answer is sent: poll the count, within a bound that fails loudly
        fun awaitCallsInFlight(expected: Map<String, Int>) {
            val app = wampServer as UndertowOcppWampServer
            val start = TimeSource.Monotonic.markNow()
            while (app.callsInFlightPerStation() != expected) {
                if (start.elapsedNow() > 5.seconds) {
                    throw AssertionError("calls in flight ${app.callsInFlightPerStation()}, expected $expected")
                }
                Thread.sleep(5)
            }
        }

        fun connect(ocppId: String): Station {
            val frames = LinkedBlockingQueue<String>()
            val connected = CountDownLatch(1)
            val client = http.newWebSocket(
                Request.Builder().url("ws://localhost:$port/ws/$ocppId").header("Sec-WebSocket-Protocol", "ocpp1.6")
                    .build(),
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) = connected.countDown()
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        frames.add(text)
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) =
                        connectionClosed.countDown()

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
                        connectionClosed.countDown()
                }
            )
            clients.add(client)
            expectThat(connected.await(5, TimeUnit.SECONDS)).describedAs("$ocppId connected").isTrue()
            return Station(client, frames, connectionClosed)
        }

        fun close() {
            release()
            clients.forEach { it.close(1000, null) }
            http.dispatcher.executorService.shutdown()
            server.stop()
            wampServer.shutdown()
        }
    }

    private class Station(
        private val client: WebSocket,
        private val frames: LinkedBlockingQueue<String>,
        val closed: CountDownLatch
    ) {
        fun send(vararg messages: String) = messages.forEach { client.send(it) }

        fun next(): String = frames.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("no frame within 5 s")

        // long enough for a duplicate answer to show up
        fun noMoreFrames(): Boolean = frames.poll(300, TimeUnit.MILLISECONDS) == null

        /**
         * Sends probes until the server rejects one because it is shutting down. A probe sent before is answered at
         * once too: by its handler, or by a rejection of the saturated executor.
         */
        fun awaitShuttingDown() {
            repeat(500) { attempt ->
                send("""[2,"probe-$attempt","Heartbeat",{}]""")
                val answer = WampMessage.parse(next())
                if (answer?.msgId == "probe-$attempt" && answer.errorDescription == "Rejected call - shutting down") {
                    return
                }
            }
            throw AssertionError("the server never started shutting down")
        }
    }

    private fun withServer(settings: OcppWampServerSettings, test: Harness.() -> Unit) {
        val events = CopyOnWriteArrayList<OcppErrorEvent>()
        val builtExecutor = AtomicReference<Executor>()
        // returns the very executor the settings build, so that its ownership is unchanged
        val recording = object : OcppWampServerSettings(
            settings.timeoutInMs, settings.maxConcurrentCalls, settings.maxQueuedCalls, settings.maxCallsPerStation
        ) {
            override fun buildCallsExecutor() = settings.buildCallsExecutor().also { builtExecutor.set(it) }
        }
        val wampServer = OcppWampServer.newServer(
            setOf(OCPP_1_6),
            settings = recording,
            errorListener = OcppErrorListener { events.add(it) }
        )
        val port = getFreePort()
        val server = wampServer.asServer(port)
        val harness = Harness(wampServer, server, port, events, builtExecutor)
        wampServer.register(object : OcppWampServerHandler {
            override fun accept(ocppId: CSOcppId) = true
            override fun onAction(meta: WampMessageMeta, msg: WampMessage) = harness.onAction(msg)
        })
        server.start()
        try {
            harness.test()
        } finally {
            harness.close()
        }
    }
}
