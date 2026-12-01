package com.izivia.ocpp.http

import com.izivia.ocpp.transport.RequestHeaders
import com.izivia.ocpp.utils.escapedForLog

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
