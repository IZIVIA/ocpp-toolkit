package com.izivia.ocpp.wamp.server.impl

import com.izivia.ocpp.OcppVersion.OCPP_1_6
import com.izivia.ocpp.wamp.messages.WampMessage
import com.izivia.ocpp.wamp.messages.WampMessageMeta
import com.izivia.ocpp.wamp.messages.WampMessageType
import com.izivia.ocpp.wamp.server.OcppWampServerHandler
import org.http4k.core.Method.GET
import org.http4k.core.Request
import org.http4k.websocket.PushPullAdaptingWebSocket
import org.http4k.websocket.WsHandler
import org.http4k.websocket.WsMessage
import org.http4k.websocket.WsStatus
import org.junit.jupiter.api.Test
import strikt.api.expectCatching
import strikt.api.expectThat
import strikt.api.expectThrows
import strikt.assertions.*
import java.lang.management.ManagementFactory
import java.net.SocketException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource

/**
 * Drives [OcppWampServerApp] with in-memory sockets: a control frame arriving on a replaced or closed connection
 * cannot be produced deterministically over a real network connection.
 */
class OcppWampServerAppConnectionsTest {
    private val now = Instant.parse("2026-10-27T06:00:00Z")
    private val pongEvents = CopyOnWriteArrayList<WsControlFrameEvent>()
    private val pingEvents = CopyOnWriteArrayList<WsControlFrameEvent>()
    private val connectEvents = CopyOnWriteArrayList<String>()
    private val reconnectEvents = CopyOnWriteArrayList<String>()
    private val closeEvents = CopyOnWriteArrayList<String>()

    /** The lifecycle events of every station, in the order the listeners received them: `connect:CS1`, ... */
    private val events = CopyOnWriteArrayList<String>()

    @Volatile
    private var pongHandler: (WsControlFrameEvent) -> Unit = { pongEvents.add(it) }

    /** Called with a lifecycle event as its listener is entered, before the event is recorded. */
    @Volatile
    private var lifecycleHook: (String) -> Unit = {}

    @Volatile
    private var handlers: (String) -> List<OcppWampServerHandler> = { emptyList() }

    private val builtExecutor = AtomicReference<Executor>()

    private val app = newApp(
        // the very executor the settings build, so that its ownership is unchanged
        object : OcppWampServerSettings() {
            override fun buildCallsExecutor() = super.buildCallsExecutor().also { builtExecutor.set(it) }
        }
    )
    private val routing = app.newRoutingHandler()

    /** A server that pings every second and closes a connection silent for 300 ms after a Ping. */
    private val pingApp by lazy { newApp(OcppWampServerSettings(pingIntervalInMs = 1_000, pongTimeoutInMs = 300)) }
    private val pingRouting by lazy { pingApp.newRoutingHandler() }

    private fun newApp(settings: OcppWampServerSettings) = OcppWampServerApp(
        ocppVersions = setOf(OCPP_1_6),
        handlers = { handlers(it) },
        listeners = EventsListeners(
            onWsConnectHandler = { id, _ -> lifecycleEvent("connect:$id") { connectEvents.add(id) } },
            onWsReconnectHandler = { id, _ -> lifecycleEvent("reconnect:$id") { reconnectEvents.add(id) } },
            onWsCloseHandler = { id, _ -> lifecycleEvent("close:$id") { closeEvents.add(id) } },
            onWsPongHandler = { pongHandler(it) },
            onWsPingHandler = { pingEvents.add(it) }
        ),
        ocppWsEndpoint = OcppWsEndpoint("ws"),
        settings = settings,
        clock = object : Clock {
            override fun now() = now
        }
    )

    @Test
    fun `should report control frames of the current connection`() {
        val socket = connect("CS1")

        socket.receivePong()
        socket.receivePing()

        expectThat(pongEvents).hasSize(1).first().and {
            get { ocppId }.isEqualTo("CS1")
            get { wsConnectionId }.isNotBlank()
            get { headers }.contains("Sec-WebSocket-Protocol" to "ocpp1.6")
            get { receivedAt }.isEqualTo(now)
        }
        expectThat(pingEvents).hasSize(1).first().get { wsConnectionId }
            .isEqualTo(pongEvents.first().wsConnectionId)
    }

    @Test
    fun `should drop control frames of a replaced connection`() {
        val previous = connect("CS1")
        val current = connect("CS1")

        previous.receivePong()
        previous.receivePing()
        expectThat(pongEvents).isEmpty()
        expectThat(pingEvents).isEmpty()

        current.receivePong()
        current.receivePing()
        expectThat(pongEvents).hasSize(1)
        expectThat(pingEvents).hasSize(1)
    }

    @Test
    fun `should drop control frames of a closed connection`() {
        val socket = connect("CS1")

        socket.disconnect()
        socket.receivePong()
        socket.receivePing()

        expectThat(pongEvents).isEmpty()
        expectThat(pingEvents).isEmpty()
    }

    @Test
    fun `should keep the other stations reporting when one connection is replaced`() {
        val other = connect("CS2")
        connect("CS1")
        connect("CS1")

        other.receivePong()

        expectThat(pongEvents.map { it.ocppId }).containsExactly("CS2")
    }

    @Test
    fun `should not notify the close of a replaced connection closing after the current one`() {
        val previous = connect("CS1")
        val current = connect("CS1")

        current.disconnect()
        previous.disconnect()

        expectThat(closeEvents).containsExactly("CS1")
    }

    @Test
    fun `should notify the close of a station once on shutdown`() {
        val socket = connect("CS1")

        app.shutdown()
        expectThat(closeEvents).containsExactly("CS1")

        socket.disconnect()
        expectThat(closeEvents).containsExactly("CS1")
    }

    @Test
    fun `should close every station on shutdown when a close listener fails`() {
        val sockets = listOf(connect("CS1"), connect("CS2"))
        val failed = AtomicBoolean(false)
        // the first close notified fails, whichever station it belongs to
        lifecycleHook = { if (it.startsWith("close:") && failed.compareAndSet(false, true)) error("listener failed") }

        val shutdown = runCatching { app.shutdown() }

        expectThat(sockets.filterNot { it.closed }).describedAs("connections left open").isEmpty()
        expectThat(closeEvents).hasSize(1)
        expectThat(shutdown.exceptionOrNull()).isNull()
    }

    @Test
    fun `should keep the thread interrupted and close every station when a close listener is interrupted on shutdown`() {
        val sockets = listOf(connect("CS1"), connect("CS2"))
        val interrupted = AtomicBoolean(false)
        // the first close notified is interrupted, whichever station it belongs to
        lifecycleHook = {
            if (it.startsWith("close:") && interrupted.compareAndSet(false, true)) {
                throw InterruptedException("listener interrupted")
            }
        }

        val shutdown = runCatching { app.shutdown() }
        // read, and cleared, before anything else can block on it
        val stillInterrupted = Thread.interrupted()

        expectThat(stillInterrupted).describedAs("thread interrupted").isTrue()
        expectThat(shutdown.exceptionOrNull()).isNull()
        expectThat(sockets.filterNot { it.closed }).describedAs("connections left open").isEmpty()
        expectThat(closeEvents).hasSize(1)
    }

    @Test
    fun `should shut down the calls executor it owns when a close listener throws an Error on shutdown`() {
        connect("CS1")
        // an Error, as an Exception is caught with the listener
        lifecycleHook = { if (it == "close:CS1") throw AssertionError("listener failure") }

        expectThrows<AssertionError> { app.shutdown() }
        lifecycleHook = {}

        expectThat(builtExecutor.get()).isA<ExecutorService>().get { isShutdown }.isTrue()
    }

    @Test
    fun `should deliver an accepted frame before notifying the reconnection`() {
        val previous = connect("CS1")
        val release = blockNextPong { previous.receivePong() }

        val reconnection = thread { connect("CS1") }
        reconnection.join(300)
        expectThat(reconnectEvents).isEmpty()

        release()
        reconnection.join(5_000)
        expectThat(pongEvents).hasSize(1)
        expectThat(reconnectEvents).containsExactly("CS1")
    }

    @Test
    fun `should deliver an accepted frame before notifying the close`() {
        val socket = connect("CS1")
        val release = blockNextPong { socket.receivePong() }

        val closing = thread { socket.disconnect() }
        closing.join(300)
        expectThat(closeEvents).isEmpty()

        release()
        closing.join(5_000)
        expectThat(pongEvents).hasSize(1)
        expectThat(closeEvents).containsExactly("CS1")
    }

    @Test
    fun `should close every connection replaced by concurrent connections`() {
        val previous = connect("CS1")
        // holding the lock of the previous connection, both new connections are registering when it is released
        val release = blockNextPong { previous.receivePong() }

        val sockets = CopyOnWriteArrayList<FakeWebsocket>()
        val connecting = List(2) { thread { sockets.add(connect("CS1")) } }
        awaitBlockedRegistering(connecting)

        release()
        connecting.forEach { it.join(5_000) }

        expectThat(previous.closed).isTrue()
        expectThat(sockets).hasSize(2)
        expectThat(sockets.filterNot { it.closed }).hasSize(1)
        expectThat(connectEvents).containsExactly("CS1")
        expectThat(reconnectEvents).containsExactly("CS1", "CS1")

        // the released pong handler still lets frames through: only the remaining connection is current
        expectThat(pongEvents).hasSize(1)
        sockets.single { it.closed }.receivePong()
        expectThat(pongEvents).hasSize(1)
        sockets.single { !it.closed }.receivePong()
        expectThat(pongEvents).hasSize(2)
    }

    @Test
    fun `should notify a single connect when first connections race`() {
        repeat(200) { round ->
            val ocppId = "CS$round"
            val start = CountDownLatch(1)
            val sockets = CopyOnWriteArrayList<FakeWebsocket>()
            val connecting = List(4) { thread { start.await(); sockets.add(connect(ocppId)) } }
            start.countDown()
            connecting.forEach { it.join(5_000) }

            expectThat(sockets).describedAs("sockets of $ocppId").hasSize(4)
            expectThat(sockets.filterNot { it.closed }).describedAs("open sockets of $ocppId").hasSize(1)
            expectThat(connectEvents.filter { it == ocppId }).describedAs("connections of $ocppId").hasSize(1)
            expectThat(reconnectEvents.filter { it == ocppId }).describedAs("reconnections of $ocppId").hasSize(3)
        }
    }

    @Test
    fun `should notify the close of a station before the connection that follows it`() {
        val previous = connect("CS1")
        val release = blockNextLifecycleEvent("close:CS1") { previous.disconnect() }

        val connecting = thread { connect("CS1") }
        connecting.join(300)
        expectThat(events).containsExactly("connect:CS1")

        release()
        connecting.join(5_000)
        expectThat(events).containsExactly("connect:CS1", "close:CS1", "connect:CS1")
    }

    @Test
    fun `should notify a reconnection after the connection it follows`() {
        val release = blockNextLifecycleEvent("connect:CS1") { connect("CS1") }

        val reconnecting = thread { connect("CS1") }
        reconnecting.join(300)
        expectThat(events).isEmpty()

        release()
        reconnecting.join(5_000)
        expectThat(events).containsExactly("connect:CS1", "reconnect:CS1")
    }

    @Test
    fun `should order the events of a station whatever the case of its id`() {
        val release = blockNextLifecycleEvent("connect:CS1") { connect("CS1") }

        val reconnecting = thread { connect("cs1") }
        reconnecting.join(300)
        expectThat(events).isEmpty()

        release()
        reconnecting.join(5_000)
        expectThat(events).containsExactly("connect:CS1", "reconnect:cs1")
    }

    @Test
    fun `should notify the close on shutdown after the connection being notified`() {
        val release = blockNextLifecycleEvent("connect:CS1") { connect("CS1") }

        val stopping = thread { app.shutdown() }
        stopping.join(300)
        expectThat(events).isEmpty()

        release()
        stopping.join(5_000)
        expectThat(events).containsExactly("connect:CS1", "close:CS1")
    }

    @Test
    fun `should close a replaced connection even when the reconnection listener fails`() {
        val previous = connect("CS1")
        // an Error, as an Exception is caught with the listener
        lifecycleHook = { if (it == "reconnect:CS1") throw AssertionError("listener failure") }

        runCatching { connect("CS1") }

        expectThat(previous.closed).isTrue()
    }

    @Test
    fun `should keep the connection when the connection listener fails`() {
        lifecycleHook = { if (it == "connect:CS1") error("listener failure") }
        val socket = connect("CS1")
        lifecycleHook = {}

        expectThat(callAnsweredBy(socket).msgType).isEqualTo(WampMessageType.CALL_RESULT)

        socket.disconnect()
        expectThat(events).containsExactly("close:CS1")
        expectThrows<NoConnectionException> { call("CS1") }
    }

    @Test
    fun `should notify a reconnection after a connection whose listener failed`() {
        lifecycleHook = { if (it == "connect:CS1") error("listener failure") }
        connect("CS1")
        lifecycleHook = {}

        connect("CS1")

        expectThat(events).containsExactly("reconnect:CS1")
    }

    @Test
    fun `should keep the connection when the reconnection listener fails`() {
        connect("CS1")
        lifecycleHook = { if (it == "reconnect:CS1") error("listener failure") }
        val socket = connect("CS1")
        lifecycleHook = {}

        expectThat(callAnsweredBy(socket).msgType).isEqualTo(WampMessageType.CALL_RESULT)

        socket.disconnect()
        expectThat(events).containsExactly("connect:CS1", "close:CS1")
        expectThrows<NoConnectionException> { call("CS1") }
    }

    @Test
    fun `should close the station when the close listener fails`() {
        val socket = connect("CS1")
        val closeNotified = AtomicBoolean(false)
        lifecycleHook = {
            if (it == "close:CS1") {
                closeNotified.set(true)
                error("listener failure")
            }
        }

        expectCatching { socket.disconnect() }.isSuccess()
        lifecycleHook = {}

        expectThat(closeNotified.get()).describedAs("close notified").isTrue()
        expectThrows<NoConnectionException> { call("CS1") }
        expectThat(callAnsweredBy(connect("CS1")).msgType).isEqualTo(WampMessageType.CALL_RESULT)
        expectThat(events).containsExactly("connect:CS1", "connect:CS1")
    }

    @Test
    fun `should close the station on a connection reset when the close listener fails`() {
        val socket = connect("CS1")
        val closeNotified = AtomicBoolean(false)
        lifecycleHook = {
            if (it == "close:CS1") {
                closeNotified.set(true)
                error("listener failure")
            }
        }

        expectCatching { socket.triggerError(SocketException("Connection reset")) }.isSuccess()
        lifecycleHook = {}

        // only a connection reset is handled as a close
        expectThat(closeNotified.get()).describedAs("close notified").isTrue()
        expectThrows<NoConnectionException> { call("CS1") }
        expectThat(callAnsweredBy(connect("CS1")).msgType).isEqualTo(WampMessageType.CALL_RESULT)
        expectThat(events).containsExactly("connect:CS1", "connect:CS1")
    }

    @Test
    fun `should release the station when the close listener throws an Error`() {
        val socket = connect("CS1")
        // an Error, as an Exception is caught with the listener
        lifecycleHook = { if (it == "close:CS1") throw AssertionError("listener failure") }

        expectThrows<AssertionError> { socket.disconnect() }
        lifecycleHook = {}

        // from another thread, as the lock of the station is reentrant
        val next = CompletableFuture.supplyAsync { connect("CS1") }.get(5, TimeUnit.SECONDS)
        expectThat(callAnsweredBy(next).msgType).isEqualTo(WampMessageType.CALL_RESULT)
        expectThat(events).containsExactly("connect:CS1", "connect:CS1")
    }

    @Test
    fun `should notify a reconnection after a reconnection whose listener failed`() {
        connect("CS1")
        lifecycleHook = { if (it == "reconnect:CS1") error("listener failure") }
        connect("CS1")
        lifecycleHook = {}

        connect("CS1")

        expectThat(events).containsExactly("connect:CS1", "reconnect:CS1")
    }

    @Test
    fun `should keep the thread interrupted when the connection listener is interrupted`() {
        lifecycleHook = { if (it == "connect:CS1") throw InterruptedException("listener interrupted") }
        val socket = connect("CS1")
        // read, and cleared, before anything else can block on it
        val interrupted = Thread.interrupted()
        lifecycleHook = {}

        expectThat(interrupted).isTrue()
        expectThat(callAnsweredBy(socket).msgType).isEqualTo(WampMessageType.CALL_RESULT)
    }

    @Test
    fun `should register nothing when the handlers of a station fail`() {
        handlers = { error("handlers failure") }
        expectThrows<IllegalStateException> { connect("CS1") }
        handlers = { emptyList() }

        expectThat(events).isEmpty()
        expectThrows<NoConnectionException> { call("CS1") }

        connect("CS1")
        expectThat(events).containsExactly("connect:CS1")
    }

    @Test
    fun `should leave the station connected when a close races the next connection`() {
        repeat(200) { round ->
            val ocppId = "CS$round"
            val previous = connect(ocppId)
            val start = CountDownLatch(1)
            val racing = listOf(
                thread { start.await(); previous.disconnect() },
                thread { start.await(); connect(ocppId) }
            )
            start.countDown()
            racing.forEach { it.join(5_000) }

            // the close is notified before the next connection registers, or not at all once it has replaced it
            expectThat(events.filter { it.substringAfter(':') == ocppId }.map { it.substringBefore(':') })
                .describedAs("events of $ocppId")
                .isContainedIn(listOf(listOf("connect", "close", "connect"), listOf("connect", "reconnect")))
        }
    }

    /**
     * Waits until every thread is blocked registering its connection, entering the monitor of the station or of the
     * connection it is about to replace.
     */
    private fun awaitBlockedRegistering(threads: List<Thread>) {
        // a monitor of a nested class of the server or of its station locks, named after classes a rename updates
        val registeringMonitors = listOf(OcppWampServerApp::class, StationLocks::class).map { "${it.java.name}$" }
        val threadsBean = ManagementFactory.getThreadMXBean()
        val deadline = TimeSource.Monotonic.markNow() + 5.seconds
        while (
            threads.any { t ->
                val info = threadsBean.getThreadInfo(t.threadId())
                info?.threadState != Thread.State.BLOCKED ||
                    registeringMonitors.none { info.lockName?.startsWith(it) == true }
            }
        ) {
            check(deadline.hasNotPassedNow()) { "connections not blocked registering" }
            Thread.sleep(5)
        }
    }

    @Test
    fun `should not ping by default`() {
        val socket = connect("CS1")

        socket.advanceBy(60_000)

        expectThat(socket.scheduledTasks).isEqualTo(0)
        expectThat(socket.sentPings).isEqualTo(0)
    }

    @Test
    fun `should keep a responsive connection across several intervals`() {
        val socket = connectPinged("CS1")

        repeat(5) {
            socket.advanceBy(1_000)
            socket.receivePong()
        }
        socket.advanceBy(1_000)

        expectThat(socket.sentPings).isEqualTo(6)
        expectThat(socket.closedWith).isNull()
        expectThat(closeEvents).isEmpty()
    }

    @Test
    fun `should close a silent connection with going away once the pong timeout elapses`() {
        val socket = connectPinged("CS1")

        socket.advanceBy(1_000)
        expectThat(socket.sentPings).isEqualTo(1)
        socket.advanceBy(299)
        expectThat(socket.closedWith).isNull()
        socket.advanceBy(1)

        expectThat(socket.closedWith).isNotNull().get { code }.isEqualTo(1001)
        expectThat(closeEvents).containsExactly("CS1")
    }

    @Test
    fun `should keep a connection that sends messages but never pongs`() {
        val socket = connectPinged("CS1")

        repeat(5) {
            socket.advanceBy(1_000)
            socket.receiveText(WampMessage.Call("$it", "Heartbeat", "{}").toJson())
        }
        socket.advanceBy(1_000)

        expectThat(socket.sentPings).isEqualTo(6)
        expectThat(socket.closedWith).isNull()
        expectThat(closeEvents).isEmpty()
    }

    @Test
    fun `should check each ping on its own when the pong timeout exceeds the interval`() {
        val pingApp = newApp(OcppWampServerSettings(pingIntervalInMs = 1_000, pongTimeoutInMs = 2_500))
        val socket = connect("CS1", pingApp.newRoutingHandler())

        socket.advanceBy(1_500)
        socket.receivePong()
        // the ping of 1 000 ms was answered, the one of 2 000 ms was not: its check is due at 4 500 ms
        socket.advanceBy(2_000)
        expectThat(socket.closedWith).isNull()
        socket.advanceBy(1_000)

        expectThat(socket.closedWith).isNotNull().get { code }.isEqualTo(1001)
    }

    @Test
    fun `should stop pinging a replaced connection`() {
        val previous = connectPinged("CS1")
        previous.advanceBy(1_000)
        val current = connectPinged("CS1")

        previous.advanceBy(10_000)
        current.advanceBy(1_000)

        expectThat(previous.sentPings).isEqualTo(1)
        expectThat(previous.closedWith).isNull()
        expectThat(current.sentPings).isEqualTo(1)
    }

    @Test
    fun `should not close the replacement when the replaced connection was silent`() {
        val previous = connectPinged("CS1")
        previous.advanceBy(1_000)
        val current = connectPinged("CS1")

        previous.advanceBy(300)
        current.advanceBy(900)

        expectThat(current.closedWith).isNull()
        expectThat(current.closed).isFalse()
        expectThat(closeEvents).isEmpty()
    }

    @Test
    fun `should stop pinging a closed connection`() {
        val socket = connectPinged("CS1")
        socket.advanceBy(1_000)

        socket.disconnect()
        socket.advanceBy(10_000)

        expectThat(socket.sentPings).isEqualTo(1)
        expectThat(socket.pendingTasks).isEqualTo(0)
    }

    @Test
    fun `should stop pinging on shutdown`() {
        val entered = CountDownLatch(1)
        val released = CountDownLatch(1)
        handlers = { listOf(blockingHandler(entered, released)) }
        val socket = connectPinged("CS1")
        socket.advanceBy(1_000)
        socket.receiveText(WampMessage.Call("1", "Heartbeat", "{}").toJson())
        expectThat(entered.await(5, TimeUnit.SECONDS)).isTrue()

        // the call in flight holds the shutdown in its drain, before the connection is closed
        val stopping = thread { pingApp.shutdown() }
        try {
            awaitSleeping(stopping)
            socket.advanceBy(10_000)

            expectThat(socket.sentPings).isEqualTo(1)
            expectThat(socket.closedWith).isNull()
            expectThat(socket.pendingTasks).isEqualTo(0)
        } finally {
            released.countDown()
            stopping.join(5_000)
        }
    }

    @Test
    fun `should not ping a connection opened while shutting down`() {
        val entered = CountDownLatch(1)
        val released = CountDownLatch(1)
        // the handlers are resolved after the shutdown check and before the connection is registered
        handlers = {
            entered.countDown()
            released.await(5, TimeUnit.SECONDS)
            emptyList()
        }
        val socket = AtomicReference<FakeWebsocket>()
        val connecting = thread { socket.set(connectPinged("CS1")) }
        expectThat(entered.await(5, TimeUnit.SECONDS)).isTrue()

        pingApp.shutdown()
        released.countDown()
        connecting.join(5_000)
        socket.get().advanceBy(10_000)

        expectThat(socket.get().sentPings).isEqualTo(0)
        expectThat(socket.get().closedWith).isNull()
        expectThat(socket.get().pendingTasks).isEqualTo(0)
    }

    @Test
    fun `should keep a connection whose socket cannot ping when the server pings`() {
        // like the http4k socket of a connection without subprotocol: no Ping, no timer
        val socket = object : PushPullAdaptingWebSocket() {
            @Volatile
            var closed = false

            override fun send(message: WsMessage) {}

            override fun close(status: WsStatus) {
                closed = true
            }
        }

        expectCatching {
            pingRouting(Request(GET, "/ws/CS1").header("Sec-WebSocket-Protocol", "ocpp1.6")).consumer(socket)
        }.isSuccess()

        expectThat(connectEvents).containsExactly("CS1")
        expectThat(socket.closed).isFalse()
        expectThat(closeEvents).isEmpty()
    }

    @Test
    fun `should close a silent connection after an interval when the pong timeout is zero`() {
        val pingApp = newApp(OcppWampServerSettings(pingIntervalInMs = 1_000, pongTimeoutInMs = 0))
        val socket = connect("CS1", pingApp.newRoutingHandler())

        socket.advanceBy(1_000)
        expectThat(socket.sentPings).isEqualTo(1)
        socket.advanceBy(999)
        expectThat(socket.closedWith).isNull()
        socket.advanceBy(1)

        expectThat(socket.closedWith).isNotNull().get { code }.isEqualTo(1001)
        expectThat(closeEvents).containsExactly("CS1")
    }

    /** A handler whose every call signals [entered], then blocks until [released] before answering. */
    private fun blockingHandler(entered: CountDownLatch, released: CountDownLatch) = object : OcppWampServerHandler {
        override fun accept(ocppId: String) = true

        override fun onAction(meta: WampMessageMeta, msg: WampMessage): WampMessage? {
            entered.countDown()
            released.await(5, TimeUnit.SECONDS)
            return WampMessage.CallResult(msg.msgId, "{}")
        }
    }

    /** Waits until [thread] sleeps: the shutdown only sleeps in its drain, once it has stopped the Ping timers. */
    private fun awaitSleeping(thread: Thread) {
        val deadline = TimeSource.Monotonic.markNow() + 5.seconds
        while (thread.state != Thread.State.TIMED_WAITING) {
            check(deadline.hasNotPassedNow()) { "shutdown not draining" }
            Thread.sleep(5)
        }
    }

    /**
     * Receives a pong in another thread whose handler blocks until the returned function is called, which then
     * waits for that thread to end.
     */
    private fun blockNextPong(receivePong: () -> Unit): () -> Unit {
        val started = CountDownLatch(1)
        val released = CountDownLatch(1)
        pongHandler = {
            started.countDown()
            released.await(5, TimeUnit.SECONDS)
            pongEvents.add(it)
        }
        val receiving = thread { receivePong() }
        expectThat(started.await(5, TimeUnit.SECONDS)).isTrue()
        return {
            released.countDown()
            receiving.join(5_000)
        }
    }

    private fun lifecycleEvent(event: String, record: () -> Unit) {
        lifecycleHook(event)
        events.add(event)
        record()
    }

    /**
     * Runs [trigger] in another thread whose listener of [event] blocks until the returned function is called, which
     * then waits for that thread to end.
     */
    private fun blockNextLifecycleEvent(event: String, trigger: () -> Unit): () -> Unit {
        val started = CountDownLatch(1)
        val released = CountDownLatch(1)
        lifecycleHook = {
            if (it == event) {
                lifecycleHook = {}
                started.countDown()
                released.await(5, TimeUnit.SECONDS)
            }
        }
        val triggering = thread { trigger() }
        expectThat(started.await(5, TimeUnit.SECONDS)).isTrue()
        return {
            released.countDown()
            triggering.join(5_000)
        }
    }

    private fun call(ocppId: String): WampMessage =
        app.sendBlocking(ocppId, WampMessage.Call("1", "Heartbeat", "{}"), timeoutInMs = 5_000)

    /** Sends a call to the station `CS1` and answers it through [socket], returning what the call received. */
    private fun callAnsweredBy(socket: FakeWebsocket): WampMessage {
        val response = CompletableFuture.supplyAsync { call("CS1") }
        val deadline = TimeSource.Monotonic.markNow() + 5.seconds
        while (socket.sent.isEmpty()) {
            // a call failing before it is sent reports its own failure
            if (response.isDone) response.get()
            check(deadline.hasNotPassedNow()) { "call not sent" }
            Thread.sleep(5)
        }
        val msgId = WampMessage.parse(socket.sent.first())!!.msgId
        socket.triggerMessage(WsMessage(WampMessage.CallResult(msgId, "{}").toJson()))
        return response.get(5, TimeUnit.SECONDS)
    }

    private fun connect(ocppId: String, routing: WsHandler = this.routing): FakeWebsocket =
        FakeWebsocket().also {
            routing(Request(GET, "/ws/$ocppId").header("Sec-WebSocket-Protocol", "ocpp1.6")).consumer(it)
        }

    private fun connectPinged(ocppId: String) = connect(ocppId, pingRouting)

    /**
     * An in-memory socket whose scheduled tasks run on a virtual clock of its own, only as [advanceBy] moves it, in
     * the order of their deadlines.
     */
    private class FakeWebsocket : PushPullAdaptingWebSocket(), ControlFrameAwareWebsocket {
        private val pingHandlers = CopyOnWriteArrayList<() -> Unit>()
        private val pongHandlers = CopyOnWriteArrayList<() -> Unit>()
        private val inboundFrameHandlers = CopyOnWriteArrayList<() -> Unit>()
        private val tasks = CopyOnWriteArrayList<FakeTask>()
        private var virtualNow = 0L

        override fun onPing(fn: () -> Unit) {
            pingHandlers.add(fn)
        }

        override fun onPong(fn: () -> Unit) {
            pongHandlers.add(fn)
        }

        override fun onInboundFrame(fn: () -> Unit) {
            inboundFrameHandlers.add(fn)
        }

        @Volatile
        var sentPings = 0
            private set

        override fun sendPing() {
            sentPings++
        }

        @Volatile
        var scheduledTasks = 0
            private set

        override fun schedule(delayMillis: Long, task: () -> Unit): ScheduledTask {
            scheduledTasks++
            val scheduled = FakeTask(virtualNow + delayMillis, task)
            tasks.add(scheduled)
            return ScheduledTask { tasks.remove(scheduled) }
        }

        /** The tasks scheduled and neither run nor cancelled yet. */
        val pendingTasks get() = tasks.size

        /** Moves the virtual clock [millis] forward, running the tasks due meanwhile, those they schedule included. */
        fun advanceBy(millis: Long) {
            val target = virtualNow + millis
            while (true) {
                val next = tasks.filter { it.deadline <= target }.minByOrNull { it.deadline } ?: break
                tasks.remove(next)
                virtualNow = next.deadline
                next.task()
            }
            virtualNow = target
        }

        @Volatile
        var closedWith: WsStatus? = null
            private set

        // like the real one, reported to the onClose handlers without waiting for the peer
        override fun closeWithoutWaiting(status: WsStatus) {
            closedWith = status
            triggerClose(status)
        }

        fun receivePing() {
            inboundFrameHandlers.forEach { it() }
            pingHandlers.forEach { it() }
        }

        fun receivePong() {
            inboundFrameHandlers.forEach { it() }
            pongHandlers.forEach { it() }
        }

        fun receiveText(text: String) {
            inboundFrameHandlers.forEach { it() }
            triggerMessage(WsMessage(text))
        }

        @Volatile
        var closed = false
            private set

        val sent = CopyOnWriteArrayList<String>()

        override fun send(message: WsMessage) {
            sent.add(message.bodyString())
        }

        // like a real connection, closing only completes once the peer answers, see disconnect
        override fun close(status: WsStatus) {
            closed = true
        }

        fun disconnect() = triggerClose(WsStatus.NORMAL)

        private class FakeTask(val deadline: Long, val task: () -> Unit)
    }
}
