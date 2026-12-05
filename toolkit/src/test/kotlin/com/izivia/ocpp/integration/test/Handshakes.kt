package com.izivia.ocpp.integration.test

import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.net.http.WebSocketHandshakeException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.TimeUnit.SECONDS
import com.izivia.ocpp.OcppVersion as WampOcppVersion

/** The outcome of a WebSocket upgrade: 101 when it succeeds, the HTTP status and `Retry-After` header otherwise. */
internal data class Handshake(val status: Int?, val retryAfter: String? = null)

/** One OCPP 1.6 upgrade attempt on `/ws/<ocppId>`, never retried; an upgraded connection is aborted at once. */
internal fun handshakeAsync(port: Int, ocppId: String): CompletableFuture<Handshake> =
    HttpClient.newHttpClient().newWebSocketBuilder()
        .subprotocols(WampOcppVersion.OCPP_1_6.subprotocol)
        .buildAsync(URI("ws://localhost:$port/ws/$ocppId"), object : WebSocket.Listener {})
        .orTimeout(5, SECONDS)
        .thenApply { webSocket ->
            webSocket.abort()
            Handshake(101)
        }
        .exceptionally { e ->
            val response = ((if (e is CompletionException) e.cause else e) as? WebSocketHandshakeException)?.response
            Handshake(response?.statusCode(), response?.headers()?.firstValue("Retry-After")?.orElse(null))
        }

internal fun handshake(port: Int, ocppId: String): Handshake = handshakeAsync(port, ocppId).get(10, SECONDS)
