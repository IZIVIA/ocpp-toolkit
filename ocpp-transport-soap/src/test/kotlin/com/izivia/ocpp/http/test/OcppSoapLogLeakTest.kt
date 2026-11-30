package com.izivia.ocpp.http.test

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import ch.qos.logback.core.read.ListAppender
import com.izivia.ocpp.core16.model.heartbeat.HeartbeatReq
import com.izivia.ocpp.core16.model.heartbeat.HeartbeatResp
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
import strikt.assertions.isEqualTo
import strikt.assertions.isNotEmpty
import java.net.ServerSocket
import java.util.UUID
import kotlin.time.Instant

/**
 * Runs real SOAP exchanges and checks that no log event of the toolkit, message or rendered throwable, holds a
 * sentinel carried by a payload or a header value, such as an `Authorization` header.
 *
 * Each test first expects the metadata line of the path it exercises, so that it cannot pass on a missing line.
 */
class OcppSoapLogLeakTest {

    private val sentinel = "sentinel-176-${UUID.randomUUID()}"

    @Test
    fun `a message is rendered with its metadata only`() {
        val message = HttpMessage(
            ocppId = "CS1\r\nFORGED",
            action = "Heartbeat",
            payload = "<idTag>$sentinel</idTag>",
            headers = listOf("Authorization" to "Basic $sentinel")
        )

        expectThat(message.toString()) {
            not().contains(sentinel)
            contains("CS1\\u000d\\u000aFORGED")
            contains("Heartbeat")
            contains("payload=${message.payload.length} chars")
            contains("Authorization")
        }
    }

    @Test
    fun `a call without a handler on the server is logged without its payload and header values`() {
        val transport = OcppSoapServerTransport.create(
            path = "/ocpp/soap/",
            ocppSoapParser = Ocpp16SoapParser(),
            ocppVersion = OcppVersion.OCPP_1_6
        )
        transport.receiveMessage(
            "Heartbeat",
            OcppVersion.OCPP_1_6,
            { _: RequestMetadata, _: HeartbeatReq -> HeartbeatResp(Instant.parse("2022-05-17T15:42:00.503Z")) },
            { ChargingStationConfig(true, null) }
        )
        val port = freePort()
        val server = transport.asServer(port)
        server.start()

        val logs = try {
            withToolkitLogs {
                val response = JavaHttpClient()(
                    Request(Method.POST, "http://127.0.0.1:$port/ocpp/soap/Unknown/$OCPP_ID")
                        .header("Authorization", "Basic $sentinel")
                        .body(envelope("Unknown"))
                )
                expectThat(response.status).isEqualTo(Status.NOT_FOUND)
            }
        } finally {
            server.stop()
        }

        expectThat(logs).any {
            get { formattedMessage }.contains("[$OCPP_ID] no action handler found for Unknown")
        }
        expectNoLeak(logs)
    }

    @Test
    fun `a call without a handler on the client is logged without its payload`() {
        val clientPort = freePort()
        val client = OcppSoapClientTransport.createClient(
            SoapClientSettings(port = clientPort, host = "localhost", path = "/ocpp/soap"),
            ocppId = OCPP_ID,
            target = "http://localhost:${freePort()}/api",
            ocppSoapParser = Ocpp16SoapParser()
        )
        client.connect()

        val logs = try {
            withToolkitLogs {
                val response = JavaHttpClient()(
                    Request(Method.POST, "http://127.0.0.1:$clientPort/ocpp/soap")
                        .header("Authorization", "Basic $sentinel")
                        .body(envelope("Heartbeat"))
                )
                expectThat(response.status).isEqualTo(Status.NOT_FOUND)
            }
        } finally {
            client.close()
        }

        expectThat(logs).any {
            get { formattedMessage }.contains("[$OCPP_ID] no action handler found for Heartbeat")
        }
        expectNoLeak(logs)
    }

    @Test
    fun `a failed outbound call is logged without the body and header values of the response`() {
        val targetPort = freePort()
        val target = (
            "api" bind Method.POST to {
                Response(Status.INTERNAL_SERVER_ERROR)
                    .header("X-Secret", sentinel)
                    .body("<fault>$sentinel</fault>")
            }
            ).asServer(Undertow(targetPort)).start()
        val client = OcppSoapClientTransport.createClient(
            SoapClientSettings(port = freePort(), host = "localhost", path = "/ocpp/soap"),
            ocppId = OCPP_ID,
            target = "http://localhost:$targetPort/api",
            ocppSoapParser = Ocpp16SoapParser()
        )
        client.connect()

        val logs = try {
            withToolkitLogs {
                // the exception message is the peer's error details, documented as not to be logged as is
                expectThrows<OcppCallErrorException> {
                    client.sendMessage<HeartbeatReq, HeartbeatResp>("Heartbeat", HeartbeatReq())
                }
            }
        } finally {
            client.close()
            target.stop()
        }

        expectThat(logs).any {
            get { formattedMessage }.contains("[$OCPP_ID] Heartbeat call failed with HTTP 500")
        }
        expectNoLeak(logs)
    }

    private fun expectNoLeak(logs: List<ILoggingEvent>) {
        expectThat(logs).isNotEmpty().all {
            get { formattedMessage }.not().contains(sentinel)
            get { throwableProxy?.let { ThrowableProxyUtil.asString(it) }.orEmpty() }.not().contains(sentinel)
        }
    }

    /** The log events of the toolkit's loggers emitted while [block] ran, read from an appender on the root logger. */
    private fun withToolkitLogs(block: () -> Unit): List<ILoggingEvent> {
        val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        root.addAppender(appender)
        try {
            block()
            return synchronized(appender) { appender.list.toList() }
                .filter { it.loggerName.startsWith("com.izivia") }
        } finally {
            root.detachAppender(appender)
            appender.stop()
        }
    }

    private fun freePort() = ServerSocket(0).use { it.localPort }

    private fun envelope(action: String) =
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
                <!-- $sentinel --><heartbeatRequest xmlns="urn://Ocpp/Cs/2015/10/"/>
            </S:Body>
        </S:Envelope>
        """.trimIndent()

    private companion object {
        const val OCPP_ID = "CS1"
    }
}
