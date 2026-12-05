package com.izivia.ocpp.wamp.server.impl

import org.http4k.websocket.WsStatus

/**
 * Exposes the WebSocket control frames that http4k's `Websocket` does not surface, and the transport hooks a
 * connection liveness check needs: sending a Ping, timers on the connection's I/O thread, and a close that does not
 * wait for the peer.
 */
internal interface ControlFrameAwareWebsocket {
    fun onPing(fn: () -> Unit)
    fun onPong(fn: () -> Unit)

    /**
     * Calls [fn] for every inbound text, binary, Ping and Pong frame, on the connection's I/O thread, before any
     * other handler of that frame, so that a failing handler does not hide it.
     */
    fun onInboundFrame(fn: () -> Unit)

    /** Sends a Ping frame with an empty payload. */
    fun sendPing()

    /**
     * Runs [task] on the connection's I/O thread once [delayMillis] has elapsed. The delay is capped at
     * [MAX_ADMISSION_DELAY_MILLIS], beyond which XNIO would overflow the deadline and run the task early. When the I/O
     * thread is stopping, the task is never run and the returned handle does nothing.
     */
    fun schedule(delayMillis: Long, task: () -> Unit): ScheduledTask

    /**
     * Sends a close frame with [status], then closes the channel once it is sent (or failed to be), without waiting
     * for the peer's close frame. The close is reported to the `onClose` handlers as any other.
     */
    fun closeWithoutWaiting(status: WsStatus)
}

/** A task scheduled by [ControlFrameAwareWebsocket.schedule]. */
internal fun interface ScheduledTask {
    /** Prevents the task from running, when it has not run yet; may be called from any thread. */
    fun cancel()
}
