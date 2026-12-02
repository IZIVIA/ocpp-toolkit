package com.izivia.ocpp.http.test

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import ch.qos.logback.core.read.ListAppender
import com.izivia.ocpp.core16.model.authorize.AuthorizeReq
import com.izivia.ocpp.core16.model.authorize.AuthorizeResp
import com.izivia.ocpp.core16.model.heartbeat.HeartbeatReq
import com.izivia.ocpp.core16.model.heartbeat.HeartbeatResp
import com.izivia.ocpp.core16.model.remotestart.RemoteStartTransactionReq
import com.izivia.ocpp.core16.model.remotestart.RemoteStartTransactionResp
import com.izivia.ocpp.http.HttpMessage
import com.izivia.ocpp.http.OcppSoapClientTransport
import com.izivia.ocpp.http.OcppSoapServerTransport
import com.izivia.ocpp.http.SoapClientSettings
import com.izivia.ocpp.http.asServer
import com.izivia.ocpp.operation.information.ChargingStationConfig
import com.izivia.ocpp.operation.information.RequestMetadata
import com.izivia.ocpp.soap16.Ocpp16SoapParser
import com.izivia.ocpp.transport.OcppCallErrorException
import com.izivia.ocpp.transport.OcppVersion
import com.izivia.ocpp.transport.receiveMessage
import com.izivia.ocpp.transport.sendMessage
import org.http4k.client.JavaHttpClient
import org.http4k.core.Method
import org.http4k.core.Request
import org.http4k.core.Response
import org.http4k.core.Status
import org.http4k.routing.bind
import org.http4k.server.Undertow
import org.http4k.server.asServer
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import strikt.api.expectThat
import strikt.api.expectThrows
import strikt.assertions.all
import strikt.assertions.any
import strikt.assertions.contains
import strikt.assertions.containsExactly
import strikt.assertions.isEqualTo
import strikt.assertions.isNotEmpty
import strikt.assertions.isNotNull
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Instant

/**
 * Runs real SOAP exchanges and checks that no log event, of any logger, the HTTP server's included, holds a sentinel
 * carried by a payload (an `idTag` value) or a header value (an `Authorization` header), nor a raw CR or LF in its
 * message.
 *
 * Each test first expects the metadata line of the path it exercises, so that it cannot pass on a missing line.
 */
class OcppSoapLogLeakTest {

    private val sentinel = "sentinel-183-${UUID.randomUUID()}"

    @Test
    fun `a message is rendered with its metadata only`() {
        val message = HttpMessage(
            ocppId = FORGED_ID,
            action = "Heartbeat",
            payload = "<idTag>$sentinel</idTag>",
            headers = listOf("Authorization" to "Basic $sentinel")
        )

        expectThat(message.toString()) {
            not().contains(sentinel)
            contains(ESCAPED_FORGED_ID)
            contains("Heartbeat")
            contains("payload=${message.payload.length} chars")
            contains("Authorization")
        }
    }

    @Test
    fun `a call without a handler on the server is logged without its payload and header values`() {
        val logs = serverExchange(action = "Unknown", body = authorizeEnvelope("Unknown"))

        expectThat(logs).any {
            get { formattedMessage }.contains("[$OCPP_ID] no action handler found for Unknown")
        }
        expectNoLeak(logs)
    }

    @Test
    fun `a url id holding a CR or LF is refused on the server with an escaped log line`() {
        val logs = serverExchange(
            urlOcppId = "CS1%0D%0AFORGED",
            body = authorizeEnvelope("Authorize"),
            expectedStatus = Status.NOT_FOUND
        )

        expectThat(logs).any {
            get { formattedMessage }.contains("[$ESCAPED_FORGED_ID] refused a charging station id")
        }
        expectNoLeak(logs)
    }

    @Test
    fun `a call whose handler fails with an error on the server is logged without its payload and header values`() {
        // an Error is not caught by http4k: rethrown, the HTTP server logs it at ERROR with its message
        val logs = serverExchange(
            body = authorizeEnvelope("Authorize"),
            expectedStatus = Status.INTERNAL_SERVER_ERROR
        ) { req -> throw NotImplementedError("unknown idTag ${req.idTag}") }

        expectThat(logs).any {
            get { formattedMessage }.contains("[$OCPP_ID] kotlin.NotImplementedError while handling Authorize")
        }
        expectNoLeak(logs)
    }

    @Test
    fun `a call whose handler throws on the server is logged without its payload and header values`() {
        val logs = serverExchange(
            body = authorizeEnvelope("Authorize"),
            expectedStatus = Status.INTERNAL_SERVER_ERROR
        ) { req -> error("unknown idTag ${req.idTag}") }

        expectThat(logs).any {
            get { formattedMessage }.contains("[$OCPP_ID] java.lang.IllegalStateException while handling Authorize")
        }
        expectNoLeak(logs)
    }

    @Test
    fun `a call whose envelope does not parse on the server is logged without its payload and header values`() {
        val logs = serverExchange(
            body = authorizeEnvelope("Authorize").substringBefore("</idTag>"),
            expectedStatus = Status.INTERNAL_SERVER_ERROR
        )

        expectThat(logs).any {
            get { formattedMessage }.contains("[$OCPP_ID] java.lang.IllegalArgumentException while handling Authorize")
        }
        expectNoLeak(logs)
    }

    @Test
    fun `a call without a handler on the client is logged without its payload and header values`() {
        val logs = clientExchange(body = remoteStartEnvelope("Unknown"), expectedStatus = Status.NOT_FOUND)

        expectThat(logs).any {
            get { formattedMessage }.contains("[$ESCAPED_FORGED_ID] no action handler found for Unknown")
        }
        expectNoLeak(logs)
    }

    @Test
    fun `a call whose handler throws on the client is logged without its payload and header values`() {
        val logs = clientExchange(
            body = remoteStartEnvelope("RemoteStartTransaction"),
            expectedStatus = Status.INTERNAL_SERVER_ERROR
        ) { req -> error("unknown idTag ${req.idTag}") }

        expectThat(logs).any {
            get { formattedMessage }.contains(
                "[$ESCAPED_FORGED_ID] java.lang.IllegalStateException while handling RemoteStartTransaction"
            )
        }
        expectNoLeak(logs)
    }

    @Test
    fun `a call whose handler fails with an error on the client is logged without its payload and header values`() {
        val logs = clientExchange(
            body = remoteStartEnvelope("RemoteStartTransaction"),
            expectedStatus = Status.INTERNAL_SERVER_ERROR
        ) { req -> throw NotImplementedError("unknown idTag ${req.idTag}") }

        expectThat(logs).any {
            get { formattedMessage }.contains(
                "[$ESCAPED_FORGED_ID] kotlin.NotImplementedError while handling RemoteStartTransaction"
            )
        }
        expectNoLeak(logs)
    }

    @Test
    fun `a call whose envelope does not parse on the client is logged without its payload and header values`() {
        // a readable envelope whose body is not the request of its action
        val logs = clientExchange(
            body = authorizeEnvelope("RemoteStartTransaction"),
            expectedStatus = Status.INTERNAL_SERVER_ERROR
        )

        expectThat(logs).any {
            get { formattedMessage }.contains(
                "[$ESCAPED_FORGED_ID] java.lang.IllegalArgumentException while handling RemoteStartTransaction"
            )
        }
        expectNoLeak(logs)
    }

    @Test
    fun `a failed outbound call is logged without its request and the body and header values of the response`() {
        val targetPort = freePort()
        val authorizations = CopyOnWriteArrayList<String?>()
        val target = (
            "api" bind Method.POST to { request ->
                authorizations.add(request.header("Authorization"))
                // a peer quoting the request in its error answer
                Response(Status.INTERNAL_SERVER_ERROR)
                    .header("X-Secret", sentinel)
                    .body("<fault>${request.bodyString()}</fault>")
            }
            ).asServer(Undertow(targetPort)).start()
        val client = OcppSoapClientTransport.createClient(
            SoapClientSettings(port = freePort(), host = "localhost", path = "/ocpp/soap"),
            ocppId = FORGED_ID,
            target = "http://localhost:$targetPort/api",
            ocppSoapParser = Ocpp16SoapParser(),
            headers = listOf(
                "Content-Type" to "application/soap+xml;charset=utf-8;",
                "Authorization" to "Basic $sentinel"
            )
        )
        client.connect()

        val logs = try {
            withLogs {
                // the exception message is the peer's response body, documented as not to be logged as is
                expectThrows<OcppCallErrorException> {
                    client.sendMessage<AuthorizeReq, AuthorizeResp>("Authorize", AuthorizeReq(idTag = sentinel))
                }.get { message }.isNotNull().contains(sentinel)
            }
        } finally {
            client.close()
            target.stop()
        }

        expectThat(authorizations).containsExactly("Basic $sentinel")
        expectThat(logs).any {
            get { formattedMessage }.contains("[$ESCAPED_FORGED_ID] Authorize call failed with HTTP 500")
        }
        expectNoLeak(logs)
    }

    private fun expectNoLeak(logs: List<ILoggingEvent>) {
        expectThat(logs).isNotEmpty().all {
            get { formattedMessage }.not().contains(sentinel)
            get { formattedMessage }.not().contains("\r")
            get { formattedMessage }.not().contains("\n")
            get { throwableProxy?.let { ThrowableProxyUtil.asString(it) }.orEmpty() }.not().contains(sentinel)
        }
    }

    /**
     * Sends [body] with a sentinel `Authorization` header to a server transport whose Authorize handler is [onAuthorize],
     * and returns the log events emitted meanwhile.
     */
    private fun serverExchange(
        action: String = "Authorize",
        urlOcppId: String = OCPP_ID,
        body: String,
        expectedStatus: Status = Status.NOT_FOUND,
        onAuthorize: (AuthorizeReq) -> AuthorizeResp = { error("not called") }
    ): List<ILoggingEvent> {
        val transport = OcppSoapServerTransport.create(
            path = "/ocpp/soap/",
            ocppSoapParser = Ocpp16SoapParser(),
            ocppVersion = OcppVersion.OCPP_1_6
        )
        // a single handler: the transport only asks the first handler accepting the charging station
        transport.receiveMessage(
            "Authorize",
            OcppVersion.OCPP_1_6,
            { _: RequestMetadata, req: AuthorizeReq -> onAuthorize(req) },
            { ChargingStationConfig(true, null) }
        )
        val port = freePort()
        val server = transport.asServer(port)
        server.start()

        return try {
            withLogs {
                val response = JavaHttpClient()(
                    Request(Method.POST, "http://127.0.0.1:$port/ocpp/soap/$action/$urlOcppId")
                        .header("Authorization", "Basic $sentinel")
                        .body(body)
                )
                expectThat(response.status).isEqualTo(expectedStatus)
                // http4k answers an exception with its stack trace: the peer must not get the payload back either
                expectThat(response.bodyString()).not().contains(sentinel)
            }
        } finally {
            server.stop()
        }
    }

    /**
     * Sends [body] with a sentinel `Authorization` header to a client transport of id [FORGED_ID] whose
     * RemoteStartTransaction handler is [onRemoteStart], and returns the log events emitted meanwhile.
     */
    private fun clientExchange(
        body: String,
        expectedStatus: Status,
        onRemoteStart: (RemoteStartTransactionReq) -> RemoteStartTransactionResp = { error("not called") }
    ): List<ILoggingEvent> {
        val clientPort = freePort()
        val client = OcppSoapClientTransport.createClient(
            SoapClientSettings(port = clientPort, host = "localhost", path = "/ocpp/soap"),
            ocppId = FORGED_ID,
            target = "http://localhost:${freePort()}/api",
            ocppSoapParser = Ocpp16SoapParser()
        )
        client.receiveMessage("RemoteStartTransaction", onRemoteStart)
        client.connect()

        return try {
            withLogs {
                val response = JavaHttpClient()(
                    Request(Method.POST, "http://127.0.0.1:$clientPort/ocpp/soap")
                        .header("Authorization", "Basic $sentinel")
                        .body(body)
                )
                expectThat(response.status).isEqualTo(expectedStatus)
                // http4k answers an exception with its stack trace: the peer must not get the payload back either
                expectThat(response.bodyString()).not().contains(sentinel)
            }
        } finally {
            client.close()
        }
    }

    /** The log events of every logger emitted while [block] ran, read from an appender on the root logger. */
    private fun withLogs(block: () -> Unit): List<ILoggingEvent> {
        val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        root.addAppender(appender)
        try {
            block()
            return synchronized(appender) { appender.list.toList() }
        } finally {
            root.detachAppender(appender)
            appender.stop()
        }
    }

    private fun freePort() = ServerSocket(0).use { it.localPort }

    /** A request whose body is an Authorize request holding the sentinel as its `idTag`. */
    private fun authorizeEnvelope(action: String) =
        envelope(action, """<authorizeRequest xmlns="urn://Ocpp/Cs/2015/10/"><idTag>$sentinel</idTag></authorizeRequest>""")

    /** A request whose body is a RemoteStartTransaction request holding the sentinel as its `idTag`. */
    private fun remoteStartEnvelope(action: String) =
        envelope(
            action,
            """<remoteStartTransactionRequest xmlns="urn://Ocpp/Cp/2015/10/"><idTag>$sentinel</idTag>""" +
                "</remoteStartTransactionRequest>"
        )

    private fun envelope(action: String, body: String) =
        """
        <S:Envelope xmlns:S="http://www.w3.org/2003/05/soap-envelope">
            <S:Header>
                <chargeBoxIdentity xmlns="urn://Ocpp/Cs/2015/10/">$OCPP_ID</chargeBoxIdentity>
                <wsa:From xmlns:wsa="http://www.w3.org/2005/08/addressing">
                    <wsa:Address>http://192.168.0.3:12800/ws</wsa:Address>
                </wsa:From>
                <To xmlns="http://www.w3.org/2005/08/addressing">http://example.fr/ocpp/v16s/</To>
                <Action xmlns="http://www.w3.org/2005/08/addressing">/$action</Action>
                <MessageID xmlns="http://www.w3.org/2005/08/addressing">uuid:b70e2eae-bd09-4546-b049-8b2be7ccf578</MessageID>
            </S:Header>
            <S:Body>
                $body
            </S:Body>
        </S:Envelope>
        """.trimIndent()

    private companion object {
        const val OCPP_ID = "CS1"
        const val FORGED_ID = "CS1\r\nFORGED"
        const val ESCAPED_FORGED_ID = "CS1\\u000d\\u000aFORGED"
    }
}
