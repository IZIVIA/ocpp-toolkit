package com.izivia.ocpp.http

import com.izivia.ocpp.transport.RequestHeaders
import com.izivia.ocpp.utils.escapedForLog
import com.izivia.ocpp.utils.redactedForLog
import org.slf4j.Logger

data class HttpMessage(
    val ocppId: String,
    val action: String?,
    val payload: String,
    val headers: RequestHeaders = emptyList()
) {
    /**
     * Metadata only: the payload and the header values may hold an id tag or a credential, such as an `Authorization`
     * header, so the payload is rendered by its length and the headers by their names. The peer controls the id, the
     * action and the header names, so they are escaped and bounded.
     */
    override fun toString(): String =
        "HttpMessage(ocppId=${ocppId.escapedForLog()}, action=${action?.escapedForLog()}, " +
            "payload=${payload.length} chars, headers=${headers.map { it.first.escapedForLog() }})"
}

/**
 * Logs that handling [msg] failed with [failure], which the transport answers with HTTP 500 instead of rethrowing it:
 * http4k answers a rethrown exception with its stack trace, and Undertow logs a rethrown `Error` at ERROR with its
 * message, while a message may quote the payload. So the line holds metadata only, and the throwable is a redacted
 * copy, which keeps its class and stack trace.
 */
internal fun logHandlingFailure(logger: Logger, msg: HttpMessage, messageId: String?, failure: Throwable) {
    logger.error(
        "[${msg.ocppId.escapedForLog()}] ${failure.javaClass.name} while handling ${msg.action?.escapedForLog()}" +
            (messageId?.let { " [msgId=${it.escapedForLog()}]" } ?: "") +
            " - payload length=${msg.payload.length}",
        failure.redactedForLog()
    )
}
