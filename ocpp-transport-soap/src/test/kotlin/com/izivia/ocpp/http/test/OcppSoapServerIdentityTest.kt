package com.izivia.ocpp.http.test

import com.izivia.ocpp.core16.model.heartbeat.HeartbeatReq
import com.izivia.ocpp.core16.model.heartbeat.HeartbeatResp
import com.izivia.ocpp.http.OcppSoapServerTransport
import com.izivia.ocpp.http.asServer
import com.izivia.ocpp.operation.information.ChargingStationConfig
import com.izivia.ocpp.operation.information.RequestMetadata
import com.izivia.ocpp.soap.SoapFault
import com.izivia.ocpp.soap16.Ocpp16SoapParser
import com.izivia.ocpp.transport.OcppVersion
import com.izivia.ocpp.transport.receiveMessage
import com.izivia.ocpp.utils.OcppErrorCategory
import com.izivia.ocpp.utils.OcppErrorEvent
import com.izivia.ocpp.utils.OcppErrorListener
import org.http4k.client.JavaHttpClient
import org.http4k.core.Method
import org.http4k.core.Request
import org.http4k.core.Response
import org.http4k.core.Status.Companion.BAD_REQUEST
import org.http4k.core.Status.Companion.NOT_FOUND
import org.http4k.core.Status.Companion.OK
import org.junit.jupiter.api.Test
import strikt.api.expectThat
import strikt.assertions.containsExactly
import strikt.assertions.isA
import strikt.assertions.isEmpty
import strikt.assertions.isEqualTo
import strikt.assertions.isNull
import strikt.assertions.single
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Instant

/**
 * The identity a SOAP request carries in its `chargeBoxIdentity` header must be the one of the URL that `accept`
 * checked, ignoring case.
 */
class OcppSoapServerIdentityTest {

    @Test
    fun `should hand a request whose envelope identity is the url one to the handler`() {
        val run = exchange(urlOcppId = "CS1", envelopeOcppId = "CS1")

        expectThat(run.response.status).isEqualTo(OK)
        expectThat(run.received).containsExactly("CS1")
        expectThat(run.events).isEmpty()
    }

    @Test
    fun `should refuse a request whose envelope identity differs from the url one with an identity mismatch fault`() {
        val run = exchange(urlOcppId = "CS1", envelopeOcppId = "CS2")

        expectThat(run.response.status).isEqualTo(BAD_REQUEST)
        expectThat(Ocpp16SoapParser().parseAnyResponseFromSoap(run.response.bodyString())) {
            get { relatesTo }.isEqualTo(MESSAGE_ID)
            get { payload }.isA<SoapFault>().and {
                get { code.value.value }.isEqualTo("Sender")
                get { code.subCode.value.value }.isEqualTo("IdentityMismatch")
            }
        }
        expectThat(run.received).isEmpty()
    }

    @Test
    fun `should report a request whose envelope identity differs from the url one under the url identity`() {
        val run = exchange(urlOcppId = "CS1", envelopeOcppId = "CS2")

        expectThat(run.events).single().and {
            get { category }.isEqualTo(OcppErrorCategory.PROTOCOL_ERROR)
            get { ocppId }.isEqualTo("CS1")
            get { ocppVersion }.isEqualTo("ocpp1.6")
            get { action }.isEqualTo("Heartbeat")
            get { messageId }.isEqualTo(MESSAGE_ID)
            get { cause }.isNull()
        }
    }

    @Test
    fun `should hand a request whose envelope identity differs from the url one by case only with the envelope identity`() {
        val run = exchange(urlOcppId = "cs1", envelopeOcppId = "CS1")

        expectThat(run.response.status).isEqualTo(OK)
        expectThat(run.received).containsExactly("CS1")
    }

    @Test
    fun `should refuse a request without a charge box identity`() {
        val run = exchange(urlOcppId = "CS1", envelopeOcppId = null)

        expectThat(run.response.status).isEqualTo(BAD_REQUEST)
        expectThat(run.received).isEmpty()
    }

    @Test
    fun `should give accept the url identity lowercased`() {
        val run = exchange(urlOcppId = "Cs1", envelopeOcppId = "Cs1")

        expectThat(run.accepted).containsExactly("cs1")
        expectThat(run.received).containsExactly("Cs1")
    }

    @Test
    fun `should not find a url identity holding a control character`() {
        val run = exchange(urlOcppId = "CS1%0D%0AFORGED", envelopeOcppId = "CS1")

        expectThat(run.response.status).isEqualTo(NOT_FOUND)
        expectThat(run.accepted).isEmpty()
        expectThat(run.received).isEmpty()
        expectThat(run.events).isEmpty()
    }

    private class Run(
        val response: Response,
        val accepted: List<String>,
        val received: List<String>,
        val events: List<OcppErrorEvent>
    )

    /**
     * Sends one Heartbeat through a real server, to the url identity [urlOcppId] (percent-encoded as given), with
     * [envelopeOcppId] in the `chargeBoxIdentity` header, or no such header when null.
     */
    private fun exchange(urlOcppId: String, envelopeOcppId: String?): Run {
        val accepted = CopyOnWriteArrayList<String>()
        val received = CopyOnWriteArrayList<String>()
        val events = CopyOnWriteArrayList<OcppErrorEvent>()
        val transport = OcppSoapServerTransport.create(
            path = "/ocpp/soap/",
            ocppSoapParser = Ocpp16SoapParser(),
            ocppVersion = OcppVersion.OCPP_1_6,
            errorListener = OcppErrorListener { events.add(it) }
        )
        transport.receiveMessage(
            "Heartbeat",
            OcppVersion.OCPP_1_6,
            { meta: RequestMetadata, _: HeartbeatReq ->
                received.add(meta.chargingStationId)
                HeartbeatResp(currentTime = Instant.parse("2022-05-17T15:42:00.503Z"))
            },
            { ocppId: String ->
                accepted.add(ocppId)
                ChargingStationConfig(true, null)
            }
        )
        val port = ServerSocket(0).use { it.localPort }
        val server = transport.asServer(port)
        server.start()
        try {
            val response = JavaHttpClient()(
                Request(Method.POST, "http://127.0.0.1:$port/ocpp/soap/Heartbeat/$urlOcppId")
                    .body(heartbeatEnvelope(envelopeOcppId))
            )
            return Run(response, accepted.toList(), received.toList(), events.toList())
        } finally {
            server.stop()
        }
    }

    private fun heartbeatEnvelope(ocppId: String?): String {
        val identityHeader =
            ocppId?.let { """<chargeBoxIdentity xmlns="urn://Ocpp/Cs/2015/10/">$it</chargeBoxIdentity>""" } ?: ""
        return """
            <S:Envelope xmlns:S="http://www.w3.org/2003/05/soap-envelope">
                <S:Header>
                    $identityHeader
                    <wsa:From xmlns:wsa="http://www.w3.org/2005/08/addressing">
                        <wsa:Address>http://192.168.0.3:12800/ws</wsa:Address>
                    </wsa:From>
                    <To xmlns="http://www.w3.org/2005/08/addressing">http://example.fr/ocpp/v16s/</To>
                    <Action xmlns="http://www.w3.org/2005/08/addressing">/Heartbeat</Action>
                    <MessageID xmlns="http://www.w3.org/2005/08/addressing">$MESSAGE_ID</MessageID>
                </S:Header>
                <S:Body>
                    <heartbeatRequest xmlns="urn://Ocpp/Cs/2015/10/"/>
                </S:Body>
            </S:Envelope>
        """.trimIndent()
    }

    private companion object {
        const val MESSAGE_ID = "uuid:b70e2eae-bd09-4546-b049-8b2be7ccf578"
    }
}
