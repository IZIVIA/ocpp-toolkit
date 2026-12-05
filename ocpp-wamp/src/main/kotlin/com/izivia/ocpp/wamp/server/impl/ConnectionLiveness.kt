package com.izivia.ocpp.wamp.server.impl

import org.http4k.websocket.WsStatus
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * The transport liveness check of one connection: a Ping every [pingIntervalInMs], and a close with 1001 (Going Away)
 * when no frame of any kind arrived within [pongTimeoutInMs] after a Ping. Bound to its own socket, so that the timer
 * of a replaced connection can never close the connection that replaced it. Its tasks run on the socket's I/O thread;
 * [stop] may be called from any thread, any number of times, before or after [start].
 */
internal class ConnectionLiveness(
    private val ws: ControlFrameAwareWebsocket,
    private val pingIntervalInMs: Long,
    private val pongTimeoutInMs: Long,
    private val onTimeout: () -> Unit
) {
    // a count rather than a flag: each Ping compares with the count it was sent at, so that the checks of successive
    // Pings, which overlap when the timeout exceeds the interval, do not reset each other
    private val inboundFrames = AtomicLong()
    private val stopped = AtomicBoolean()
    private val pending: MutableSet<ScheduledTask> = ConcurrentHashMap.newKeySet()

    fun start() {
        ws.onInboundFrame { inboundFrames.incrementAndGet() }
        scheduleTask(pingIntervalInMs, ::ping)
    }

    fun stop() {
        if (stopped.compareAndSet(false, true)) {
            pending.forEach { it.cancel() }
            pending.clear()
        }
    }

    private fun ping() {
        val framesAtPing = inboundFrames.get()
        scheduleTask(pingIntervalInMs, ::ping)
        scheduleTask(pongTimeoutInMs) {
            if (inboundFrames.get() == framesAtPing) {
                onTimeout()
                stop()
                ws.closeWithoutWaiting(PING_TIMEOUT)
            }
        }
        ws.sendPing()
    }

    // a task scheduled while stop runs is cancelled by the check that follows its registration
    private fun scheduleTask(delayMillis: Long, task: () -> Unit) {
        if (stopped.get()) return
        val handle = TaskHandle()
        handle.task = ws.schedule(delayMillis) {
            pending.remove(handle)
            if (!stopped.get()) task()
        }
        pending.add(handle)
        if (stopped.get()) handle.cancel()
    }

    private class TaskHandle : ScheduledTask {
        @Volatile
        var task: ScheduledTask? = null

        override fun cancel() {
            task?.cancel()
        }
    }

    companion object {
        val PING_TIMEOUT = WsStatus(1001, "ping timeout")
    }
}
