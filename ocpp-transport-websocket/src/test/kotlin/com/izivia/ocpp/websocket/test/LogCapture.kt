package com.izivia.ocpp.websocket.test

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.slf4j.LoggerFactory
import strikt.api.expectThat
import strikt.assertions.all
import strikt.assertions.contains

/** The logger of raw frames, which logs them as received on purpose, for a diagnosis. */
private const val FRAMES = "com.izivia.ocpp.wamp.frames"

/**
 * The log events every logger emitted while [block] ran, the third-party ones included, read from an appender on the
 * root logger: the root and `com.izivia` are set to TRACE, the raw frames logger off, and the levels are restored
 * afterwards.
 */
internal fun withLogs(block: () -> Unit): List<ILoggingEvent> {
    val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
    val izivia = LoggerFactory.getLogger("com.izivia") as Logger
    val frames = LoggerFactory.getLogger(FRAMES) as Logger
    val previous = listOf(root, izivia, frames).associateWith { it.level }
    val appender = ListAppender<ILoggingEvent>().apply { start() }
    root.level = Level.TRACE
    izivia.level = Level.TRACE
    frames.level = Level.OFF
    root.addAppender(appender)
    try {
        block()
        return synchronized(appender) { appender.list.toList() }
    } finally {
        root.detachAppender(appender)
        previous.forEach { (logger, level) -> logger.level = level }
        appender.stop()
    }
}

/** Expects that no event holds a raw line break, which would let a peer forge a log line. */
internal fun expectNoRawLineBreak(events: List<ILoggingEvent>) {
    expectThat(events).all {
        get { formattedMessage }.not().contains("\r")
        get { formattedMessage }.not().contains("\n")
    }
}
