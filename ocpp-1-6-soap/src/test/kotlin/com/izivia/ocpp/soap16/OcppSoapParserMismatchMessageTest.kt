package com.izivia.ocpp.soap16

import com.izivia.ocpp.core16.model.authorize.AuthorizeReq
import com.izivia.ocpp.core16.model.authorize.AuthorizeResp
import com.izivia.ocpp.core16.model.common.IdTagInfo
import com.izivia.ocpp.core16.model.common.enumeration.AuthorizationStatus
import com.izivia.ocpp.core16.model.heartbeat.HeartbeatReq
import com.izivia.ocpp.core16.model.heartbeat.HeartbeatResp
import com.izivia.ocpp.soap.RequestSoapMessage
import com.izivia.ocpp.soap.ResponseSoapMessage
import com.izivia.ocpp.soap.parseRequestFromSoap
import com.izivia.ocpp.soap.parseResponseFromSoap
import org.junit.jupiter.api.Test
import strikt.api.expectThrows
import strikt.assertions.contains
import strikt.assertions.isNotNull
import java.util.UUID

/**
 * The exception thrown when a message is not of the expected class names that class and the length of the message,
 * never the message itself: it may hold an id tag, and the exception may reach a log.
 */
class OcppSoapParserMismatchMessageTest {

    private val parser = Ocpp16SoapParser()
    private val sentinel = "sentinel-183-${UUID.randomUUID()}"

    private val request = parser.mapRequestToSoap(
        RequestSoapMessage(
            messageId = "uuid:b70e2eae-bd09-4546-b049-8b2be7ccf578",
            chargingStationId = "CS1",
            action = "Authorize",
            from = "http://192.168.0.3:12800/ws",
            to = "http://example.fr/ocpp/v16s/",
            payload = AuthorizeReq(idTag = sentinel)
        )
    )

    private val response = parser.mapResponseToSoap(
        ResponseSoapMessage(
            action = "Authorize",
            messageId = "urn:uuid:b0a3ab4e-7c4c-4d1e-9a4f-0c8f1a6f2d10",
            relatesTo = "uuid:b70e2eae-bd09-4546-b049-8b2be7ccf578",
            to = "http://192.168.0.3:12800/ws",
            from = "http://example.fr/ocpp/v16s/",
            payload = AuthorizeResp(IdTagInfo(AuthorizationStatus.Accepted, parentIdTag = sentinel))
        )
    )

    @Test
    fun `a request of another class is refused without its message, by reified type`() {
        expectThrows<IllegalArgumentException> { parser.parseRequestFromSoap<HeartbeatReq>(request) }
            .get { message }.isNotNull().and {
                not().contains(sentinel)
                contains("HeartbeatReq")
                contains("length=${request.length}")
            }
    }

    @Test
    fun `a request of another class is refused without its message, by class`() {
        expectThrows<IllegalArgumentException> { parser.parseRequestFromSoap(request, HeartbeatReq::class) }
            .get { message }.isNotNull().and {
                not().contains(sentinel)
                contains("HeartbeatReq")
                contains("length=${request.length}")
            }
    }

    @Test
    fun `a response of another class is refused without its message, by reified type`() {
        expectThrows<IllegalArgumentException> { parser.parseResponseFromSoap<HeartbeatResp>(response) }
            .get { message }.isNotNull().and {
                not().contains(sentinel)
                contains("HeartbeatResp")
                contains("length=${response.length}")
            }
    }

    @Test
    fun `a response of another class is refused without its message, by class`() {
        expectThrows<IllegalArgumentException> { parser.parseResponseFromSoap(response, HeartbeatResp::class) }
            .get { message }.isNotNull().and {
                not().contains(sentinel)
                contains("HeartbeatResp")
                contains("length=${response.length}")
            }
    }
}
