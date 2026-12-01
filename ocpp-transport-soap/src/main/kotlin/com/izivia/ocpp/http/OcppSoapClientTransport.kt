package com.izivia.ocpp.http

import com.izivia.ocpp.soap.*
import com.izivia.ocpp.transport.ClientTransport
import com.izivia.ocpp.transport.OcppCallErrorException
import com.izivia.ocpp.transport.OcppVersion
import com.izivia.ocpp.transport.RequestHeaders
import com.izivia.ocpp.utils.OcppErrorCategory
import com.izivia.ocpp.utils.OcppErrorEvent
import com.izivia.ocpp.utils.OcppErrorListener
import com.izivia.ocpp.utils.escapedForLog
import com.izivia.ocpp.utils.fault.FAULT
import com.izivia.ocpp.utils.notifySafely
import org.http4k.client.JavaHttpClient
import org.http4k.contract.bindContract
import org.http4k.contract.contract
import org.http4k.core.*
import org.http4k.server.Http4kServer
import org.http4k.server.ServerConfig
import org.http4k.server.Undertow
import org.http4k.server.asServer
import org.slf4j.LoggerFactory
import java.util.*
import kotlin.reflect.KClass

class OcppSoapClientTransport private constructor(
    private val ocppId: String,
    target: String,
    private val ocppSoapParser: OcppSoapParser,
    private val headers: RequestHeaders,
    private val newMessageId: () -> String,
    private val settings: SoapClientSettings,
    config: ServerConfig,
    private val ocppVersion: OcppVersion?,
    private val errorListener: OcppErrorListener?,
) : ClientTransport {

    companion object {
        private val logger = LoggerFactory.getLogger(OcppSoapClientTransport::class.java)

        fun createClient(
            clientSettings: SoapClientSettings,
            ocppId: String,
            target: String,
            ocppSoapParser: OcppSoapParser,
            headers: RequestHeaders = listOf(
                "Content-Type" to "application/soap+xml;charset=utf-8;"
            ),
            newMessageId: () -> String = { UUID.randomUUID().toString() },
            /** Only reported in the events of [errorListener]: the transport speaks the version of [ocppSoapParser]. */
            ocppVersion: OcppVersion? = null,
            errorListener: OcppErrorListener? = null
        ) = OcppSoapClientTransport(
            ocppId,
            target,
            ocppSoapParser,
            headers,
            newMessageId,
            clientSettings,
            Undertow(port = clientSettings.port),
            ocppVersion,
            errorListener
        )
    }

    private val server: Http4kServer
    private val client = JavaHttpClient()

    /** Each answers a message of its action with the whole HTTP response, and any other with null. */
    private val handlers = mutableListOf<(HttpMessage) -> Response?>()

    init {
        val route = settings.route bindContract Method.POST to ::routeHandler
        val app = contract {
            routes += route
        }
        server = app.asServer(config)
    }

    private val targetRoute = target.removeSuffix("/") + "/"
    private fun routeHandler(): HttpHandler = { request: Request ->
        val payload = request.bodyString()
        val action = extractAction(payload)
        val message = HttpMessage(
            ocppId = ocppId,
            action = action,
            payload = payload
        )
        handlers.firstNotNullOfOrNull { it(message) }
            ?: Response(Status.NOT_FOUND).also {
                // the payload may hold an id tag or a credential: metadata only
                logger.warn(
                    "[${ocppId.escapedForLog()}] no action handler found for ${action.escapedForLog()}" +
                        " - payload length=${payload.length}"
                )
                errorListener?.notifySafely(
                    // the parser turns an envelope it cannot read into a Fault, without the cause
                    if (action == FAULT) {
                        errorEvent(OcppErrorCategory.PROTOCOL_ERROR)
                    } else {
                        errorEvent(OcppErrorCategory.UNHANDLED_ACTION, action)
                    }
                )
            }
    }

    private fun errorEvent(
        category: OcppErrorCategory,
        action: String? = null,
        messageId: String? = null,
        cause: Throwable? = null
    ) = OcppErrorEvent(category, ocppId, ocppVersion?.subprotocol, action, messageId, cause = cause)

    private fun extractAction(payload: String): String =
        ocppSoapParser.readToEnvelop(payload).header.action?.value?.removePrefix("/") ?: ""

    // Written by connect()/close() and read by sendMessageClass, possibly from other threads.
    @Volatile
    private var callbackUrl: String? = null

    override fun connect() {
        server.start()
        // Resolved once the server is bound: with port 0 the actual port is only known from here on.
        callbackUrl = settings.callbackUrl(server.port())
        // Both ports are logged: they differ behind a terminator, and with port 0 the bound one is
        // what a proxy in front of the charge point has to be pointed at.
        logger.info("listening on port ${server.port()}, advertising $callbackUrl")
    }

    /** URL advertised in the `From` header, where the central system reaches this charge point. */
    fun callbackUrl(): String = callbackUrl
        ?: throw IllegalStateException(
            "transport not connected or closed: the callback URL is resolved by connect(), " +
                "once the embedded server is bound, and dropped by close()"
        )

    override fun close() {
        server.close()
        callbackUrl = null
    }

    override fun <T, P : Any> sendMessageClass(clazz: KClass<P>, action: String, message: T): P {
        val request = Request(Method.POST, targetRoute)
            .headers(headers)
            .body(
                ocppSoapParser.mapRequestToSoap(
                    RequestSoapMessage(
                        messageId = newMessageId(),
                        chargingStationId = ocppId,
                        action = action,
                        from = callbackUrl(),
                        to = targetRoute,
                        payload = message
                    )
                )
            )
        val response = client(request)
        return if (response.status == Status.OK) {
            ocppSoapParser.parseResponseFromSoap(response.bodyString(), clazz).payload
        } else {
            val body = response.bodyString()
            // the body and the header values of the response may quote the request or a credential: metadata only
            logger.warn(
                "[${ocppId.escapedForLog()}] ${action.escapedForLog()} call failed with HTTP ${response.status.code}" +
                    " - body length=${body.length}"
            )
            throw OcppCallErrorException(body)
        }
    }

    override fun <T : Any, P> receiveMessageClass(clazz: KClass<T>, action: String, fn: (T) -> P) {
        handlers.add { msg ->
            if (msg.action?.lowercase() == action.lowercase()) {
                var messageId: String? = null
                var failureCategory = OcppErrorCategory.PROTOCOL_ERROR
                try {
                    val message = ocppSoapParser.parseRequestFromSoap(msg.payload, clazz)
                    messageId = message.messageId
                    failureCategory = OcppErrorCategory.HANDLER_ERROR
                    val response = fn(message.payload)
                    failureCategory = OcppErrorCategory.PROTOCOL_ERROR
                    val payload = ocppSoapParser.mapResponseToSoap(
                        ResponseSoapMessage(
                            messageId = "urn:uuid:${newMessageId()}",
                            relatesTo = message.messageId,
                            action = message.action,
                            payload = response,
                            from = message.from,
                            to = message.to
                        )
                    )
                    Response(Status.OK).body(payload)
                } catch (e: VirtualMachineError) {
                    // out of memory or stack: nothing to answer with, and its message quotes no payload
                    throw e
                } catch (t: Throwable) {
                    // Throwable, as on the server: rethrown, an Error reaches Undertow, which logs its message
                    logHandlingFailure(logger, msg, messageId, t)
                    errorListener?.notifySafely(errorEvent(failureCategory, msg.action, messageId, t))
                    Response(Status.INTERNAL_SERVER_ERROR)
                }
            } else {
                null
            }
        }
    }
}
