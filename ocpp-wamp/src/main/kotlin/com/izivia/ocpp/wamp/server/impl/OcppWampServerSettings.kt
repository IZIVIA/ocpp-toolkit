package com.izivia.ocpp.wamp.server.impl

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The settings of a WebSocket CSMS server, and the executor running the CALLs the charging stations send.
 *
 * The default executor is bounded by [maxConcurrentCalls] and [maxQueuedCalls], over all the stations of the server.
 * Whatever the executor, a station has at most [maxCallsPerStation] calls running or queued, so that one station that
 * does not wait for its answers cannot take every thread from the others; many stations sending slow calls still can.
 * A rejected CALL, by the executor or by the bound of its station, is answered with one `InternalError` CALLERROR and
 * reported once to the server's `OcppErrorListener`, as a `TRANSPORT_ERROR` event with the `INTERNAL_ERROR` code.
 *
 * @property timeoutInMs how long a call to a station waits for its answer, and how long the server shutdown waits for
 * the inbound calls in flight to be answered.
 */
open class OcppWampServerSettings(
    val timeoutInMs: Long = 30_000,
    /**
     * How many inbound calls the default executor runs at once, each on its own thread. The default,
     * `32 × availableProcessors()`, is the worker thread count the toolkit gives Undertow. Ignored when
     * [buildCallsExecutor] is overridden.
     */
    val maxConcurrentCalls: Int = defaultMaxConcurrentCalls(),
    /**
     * How many inbound calls wait in the default executor for a thread once [maxConcurrentCalls] run; a call beyond
     * is rejected. Zero rejects a call as soon as every thread is busy. Ignored when [buildCallsExecutor] is
     * overridden.
     */
    val maxQueuedCalls: Int = DEFAULT_MAX_QUEUED_CALLS,
    /**
     * How many inbound calls of one charging station may be running or queued at once, counted by station id over
     * its successive connections; a call beyond is rejected, while the calls of the other stations are still served.
     * A conforming station has one call in flight at a time, but a slot is freed only once the answer of its call is
     * sent, so that a station sending its next call as soon as it receives an answer may find it still taken: keep
     * the bound above one. Applies whether or not [buildCallsExecutor] is overridden.
     */
    val maxCallsPerStation: Int = DEFAULT_MAX_CALLS_PER_STATION,
    /**
     * How often the server sends a WebSocket Ping frame on each connection, in milliseconds; zero, the default, sends
     * none. Any frame the station sends counts as a sign of life, a Pong, a Ping or an OCPP message alike: a connection
     * that receives nothing within [pongTimeoutInMs] after a Ping is closed with the status 1001 (Going Away), without
     * waiting for the station's close frame, and the closure is reported as any other. This is transport liveness,
     * distinct from the OCPP `Heartbeat`, which the station sends on its own and the server only answers.
     */
    val pingIntervalInMs: Long = 0,
    /**
     * How long, in milliseconds, a connection may stay silent after a Ping sent every [pingIntervalInMs] before the
     * server closes it. Zero, the default, waits [pingIntervalInMs]: the property still reads zero then. Ignored while
     * [pingIntervalInMs] is zero.
     */
    val pongTimeoutInMs: Long = 0
) {
    /**
     * Settings with the given [timeoutInMs] and the default call bounds: the constructor of the releases before
     * [maxConcurrentCalls] and [maxQueuedCalls], kept for the Kotlin, Java and compiled callers.
     */
    // a Kotlin call that passes only the timeout resolves here, as it leaves no default unused; the default value
    // keeps the synthetic constructor the callers compiled against the previous releases use for
    // `OcppWampServerSettings()`
    constructor(timeoutInMs: Long = 30_000) : this(
        timeoutInMs,
        defaultMaxConcurrentCalls(),
        DEFAULT_MAX_QUEUED_CALLS,
        DEFAULT_MAX_CALLS_PER_STATION
    )

    init {
        require(maxConcurrentCalls > 0) { "maxConcurrentCalls must be positive, was $maxConcurrentCalls" }
        require(maxQueuedCalls >= 0) { "maxQueuedCalls must not be negative, was $maxQueuedCalls" }
        require(maxCallsPerStation > 0) { "maxCallsPerStation must be positive, was $maxCallsPerStation" }
        require(pingIntervalInMs >= 0) { "pingIntervalInMs must not be negative, was $pingIntervalInMs" }
        require(pongTimeoutInMs >= 0) { "pongTimeoutInMs must not be negative, was $pongTimeoutInMs" }
    }

    /** The silence after a Ping that closes a connection: [pongTimeoutInMs], or [pingIntervalInMs] when it is zero. */
    internal val effectivePongTimeoutInMs: Long
        get() = if (pongTimeoutInMs > 0) pongTimeoutInMs else pingIntervalInMs

    /**
     * Builds the executor of the inbound calls, once per server.
     *
     * By default, a pool of at most [maxConcurrentCalls] daemon threads named `ocpp-wamp-call-<n>`, idle ones ending
     * after a minute, with a queue of [maxQueuedCalls] calls; beyond, a call is rejected. The server owns this
     * executor and shuts it down at the end of its shutdown, waiting up to two seconds for its threads to end
     * (the last second after interrupting them). When the shutdown's wait for the calls in flight times out, the calls
     * still queued are dropped, before the connections are closed: they never run and are never answered.
     *
     * An override runs the calls on an executor of its own: [maxConcurrentCalls] and [maxQueuedCalls] no longer
     * apply, [maxCallsPerStation] still does, and the executor is the caller's to shut down, as the server never does.
     * Returning
     * `super.buildCallsExecutor()` unchanged keeps the default executor, which the server still shuts down; wrapping
     * it makes the caller its owner. An executor that throws at submission makes the server answer and report the
     * call as rejected.
     */
    open fun buildCallsExecutor(): Executor = ToolkitOwnedExecutor(maxConcurrentCalls, maxQueuedCalls)
}

private const val DEFAULT_MAX_QUEUED_CALLS = 1024

private const val DEFAULT_MAX_CALLS_PER_STATION = 4

private fun defaultMaxConcurrentCalls() = 32 * Runtime.getRuntime().availableProcessors()

/**
 * The executor [OcppWampServerSettings.buildCallsExecutor] builds by default: the server that runs its calls shuts it
 * down, since nobody else holds it. Up to [maxConcurrentCalls] threads, then up to [maxQueuedCalls] waiting calls,
 * then a [java.util.concurrent.RejectedExecutionException].
 */
internal class ToolkitOwnedExecutor(maxConcurrentCalls: Int, maxQueuedCalls: Int) : ThreadPoolExecutor(
    maxConcurrentCalls,
    maxConcurrentCalls,
    KEEP_ALIVE_SECONDS,
    TimeUnit.SECONDS,
    if (maxQueuedCalls == 0) SynchronousQueue() else ArrayBlockingQueue(maxQueuedCalls),
    callThreadFactory(),
    AbortPolicy()
) {
    init {
        allowCoreThreadTimeOut(true)
    }

    private companion object {
        const val KEEP_ALIVE_SECONDS = 60L

        // daemon: a call thread must not keep the JVM alive when the server is never shut down; a graceful end of
        // the calls comes from the in-flight drain of the server shutdown
        fun callThreadFactory(): ThreadFactory {
            val count = AtomicInteger()
            return ThreadFactory { task ->
                Thread(task, "ocpp-wamp-call-${count.incrementAndGet()}").apply { isDaemon = true }
            }
        }
    }
}
