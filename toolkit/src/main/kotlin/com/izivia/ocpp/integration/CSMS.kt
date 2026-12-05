package com.izivia.ocpp.integration

import com.izivia.ocpp.api.CSApi
import com.izivia.ocpp.http.OcppSoapServerTransport
import com.izivia.ocpp.operation.information.CSCallbacks
import com.izivia.ocpp.operation.information.CSMSCallbacks
import com.izivia.ocpp.operation.information.ChargingStationConfig
import com.izivia.ocpp.transport.OcppVersion
import com.izivia.ocpp.transport.OcppVersion.*
import com.izivia.ocpp.transport.ServerTransport
import com.izivia.ocpp.wamp.server.impl.AdmissionExecution
import com.izivia.ocpp.wamp.server.impl.Undertow
import com.izivia.ocpp.websocket.WebsocketServer
import org.http4k.routing.routes
import org.http4k.routing.websockets
import org.http4k.core.PolyHandler
import org.http4k.server.asServer
import org.slf4j.LoggerFactory
import java.time.Duration
import com.izivia.ocpp.core20.CSMSOperations as CSMSOperations20
import com.izivia.ocpp.core20.ChargePointOperations as ChargePointOperations20
import com.izivia.ocpp.core20.impl.RealCSMSOperations as RealCSMSOperations20
import com.izivia.ocpp.core16.CSMSOperations as CSMSOperations16
import com.izivia.ocpp.core16.ChargePointOperations as ChargePointOperations16
import com.izivia.ocpp.core16.impl.RealCSMSOperations as RealCSMSOperations16
import com.izivia.ocpp.core15.CSMSOperations as CSMSOperations15
import com.izivia.ocpp.core15.ChargePointOperations as ChargePointOperations15
import com.izivia.ocpp.core15.impl.RealCSMSOperations as RealCSMSOperations15
import com.izivia.ocpp.core12.CSMSOperations as CSMSOperations12
import com.izivia.ocpp.core12.ChargePointOperations as ChargePointOperations12
import com.izivia.ocpp.core12.impl.RealCSMSOperations as RealCSMSOperations12
import com.izivia.ocpp.security16.SecurityCSMSOperations as SecurityCSMSOperations16
import com.izivia.ocpp.security16.SecurityChargePointOperations as SecurityChargePointOperations16


/**
 * A CSMS serving [transports], each on its port.
 *
 * @param admission where the admission of a WebSocket charging station (its authorizer and the selection of the
 * handler accepting it) runs, on every port: on the I/O thread by default, see [AdmissionExecution]. Each port has
 * its own server, so a [AdmissionExecution.Dispatched] bound applies to each port separately. SOAP ignores it.
 * @param shutdownTimeout how long [stop] waits, for the server of each port, for the tasks still running on Undertow's
 * worker pool, at least 1 ms, see [Undertow.shutdownTimeout]. With a transport, a shorter one throws an
 * [IllegalArgumentException] here, when the servers are built.
 */
class CSMS(
    transports: Map<ServerTransport, Pair<Int, Set<OcppVersion>>>,
    csmsApis: Set<CSMSCallbacks>,
    fn: (String) -> ChargingStationConfig,
    admission: AdmissionExecution = AdmissionExecution.Inline,
    shutdownTimeout: Duration = Undertow.DEFAULT_SHUTDOWN_TIMEOUT,
) {
    /**
     * A CSMS whose [stop] waits up to [Undertow.DEFAULT_SHUTDOWN_TIMEOUT] for the worker pool of each server: the
     * constructor of the releases before the shutdown timeout, kept for the Java and compiled callers.
     */
    // its default value keeps the synthetic constructor the callers compiled against the previous releases use
    constructor(
        transports: Map<ServerTransport, Pair<Int, Set<OcppVersion>>>,
        csmsApis: Set<CSMSCallbacks>,
        fn: (String) -> ChargingStationConfig,
        admission: AdmissionExecution = AdmissionExecution.Inline,
    ) : this(transports, csmsApis, fn, admission, Undertow.DEFAULT_SHUTDOWN_TIMEOUT)

    /**
     * A CSMS whose WebSocket admission runs on the I/O thread: the constructor of the releases before the admission,
     * kept for the Java and compiled callers.
     */
    constructor(
        transports: Map<ServerTransport, Pair<Int, Set<OcppVersion>>>,
        csmsApis: Set<CSMSCallbacks>,
        fn: (String) -> ChargingStationConfig,
    ) : this(transports, csmsApis, fn, AdmissionExecution.Inline, Undertow.DEFAULT_SHUTDOWN_TIMEOUT)

    companion object {
        private val logger = LoggerFactory.getLogger(CSMS::class.java)
    }

    private val serverTransports: Set<ServerTransport> = transports.keys

    private val serverByVersion: Map<OcppVersion, Set<ServerTransport>> =
        transports
            .flatMap { (server, pair) -> pair.second.map { it to server } }
            .groupBy({ it.first }, { it.second })
            .mapValues { (_, servers) -> servers.toSet() }

    private val csApi: Map<CsApiType, CSCallbacks> = csmsApis.flatMap { csmsApi ->
        fun transportsFor(version: OcppVersion): Set<ServerTransport> =
            serverByVersion[version] ?: error("No transport found for csmsApi ${csmsApi::class.simpleName}")

        val entries = mutableListOf<Pair<CsApiType, CSCallbacks>>()
        when (csmsApi) {
            is ChargePointOperations20 ->
                entries += CsApiType.OcppCsApiType(OCPP_2_0) to RealCSMSOperations20(transportsFor(OCPP_2_0), fn, csmsApi)
            is ChargePointOperations16 ->
                entries += CsApiType.OcppCsApiType(OCPP_1_6) to RealCSMSOperations16(transportsFor(OCPP_1_6), fn, csmsApi)
            is ChargePointOperations15 ->
                entries += CsApiType.OcppCsApiType(OCPP_1_5) to RealCSMSOperations15(transportsFor(OCPP_1_5), fn, csmsApi)
            is ChargePointOperations12 ->
                entries += CsApiType.OcppCsApiType(OCPP_1_2) to RealCSMSOperations12(transportsFor(OCPP_1_2), fn, csmsApi)
        }
        // Security is an independent facet: a single callback object may implement both a core
        // ChargePointOperations and SecurityChargePointOperations, so register it separately
        // instead of letting the core when-branch above shadow (and silently drop) it.
        if (csmsApi is SecurityChargePointOperations16) {
            entries += CsApiType.OcppSecurityCsApiType(OCPP_1_6) to
                SecurityCSMSOperations16.newSecurityCSMSOperations(transportsFor(OCPP_1_6), fn, csmsApi)
        }
        if (entries.isEmpty()) error("Unknown csms callbacks: ${csmsApi::class.simpleName}")
        entries
    }.toMap()

    private val servers = transports
        .map { t -> t.value.first to Pair(t.key, t.value.second) }
        .groupBy { it.first }
        .mapValues { (_, servers) -> servers.map { it.second } }
        .map { t ->
            val port = t.key
            val wsServerConfigs = t.value.filter { it.first is WebsocketServer }.map { (it.first as WebsocketServer).serverConfig to it.second}
            val soapServerConfigs = t.value.filter { it.first is OcppSoapServerTransport }.map { (it.first as OcppSoapServerTransport).serverConfig to it.second }
            // http4k 6 throws "No routes added!" when routes()/websockets() get an empty
            // list, so only build a handler for a protocol that actually has routes and
            // leave the other side null (PolyHandler and the custom Undertow accept null).
            val app = PolyHandler(
                http = soapServerConfigs.map { it.first.handler }
                    .takeIf { it.isNotEmpty() }
                    ?.let { routes(it) },
                ws = wsServerConfigs.map { it.first.handler }
                    .takeIf { it.isNotEmpty() }
                    ?.let { websockets(*it.toTypedArray()) },
            )
            app.asServer(
                Undertow(
                    port,
                    enableHttp2 = wsServerConfigs.isNotEmpty(),
                    // the first endpoint claiming the request decides: CSMSSettings refuses two WebSocket servers
                    // sharing a path on a port, but transports given directly to CSMS are not checked
                    admitWebSocket = { exch ->
                        wsServerConfigs.firstNotNullOfOrNull { it.first.admitWebSocket(exch) }
                    },
                    wsSubprotocols = wsServerConfigs.flatMap { c -> c.first.wsSubprotocols }.toSet(),
                    admission = admission,
                    shutdownTimeout = shutdownTimeout,
                )
            ) to wsServerConfigs.flatMap { it.second } + soapServerConfigs.flatMap { it.second }
        }

    fun start() {
        servers.forEach {
            server -> server.first.start()
            logger.info(
                "starting on port ${server.first.port()} -- ocpp versions=${server.second}"
            )
        }
    }

    /**
     * Gracefully stops the CSMS: every transport is shut down first, so that pending calls complete,
     * then the HTTP servers are stopped.
     *
     * This blocks until the pending calls are answered or time out, and is irreversible: the CSMS
     * cannot be started again afterwards. A transport that fails to shut down does not prevent the
     * other transports from draining nor the HTTP servers from stopping: the first failure is
     * rethrown once the servers are stopped, with the later ones added as suppressed.
     *
     * Once a WebSocket transport has begun to drain, a new handshake on its path is refused with an HTTP 503 instead of
     * being upgraded, and so is one whose admission was running when the drain began. Only a handshake whose
     * admission had already decided just before the drain may still be upgraded, its connection then closed at once.
     */
    fun stop() {
        val failures = mutableListOf<Throwable>()
        for (transport in serverTransports) {
            runCatching { transport.shutdown() }.onFailure { failures += it }
        }
        runCatching {
            servers.forEach {
                server -> server.first.stop()
                logger.info("stopping on port ${server.first.port()}")
            }
        }.onFailure { failures += it }
        failures.firstOrNull()?.let { first ->
            failures.drop(1).forEach(first::addSuppressed)
            throw first
        }
    }

    fun getCSApiGeneric(): CSApi =
        csApi[CsApiType.GenericCsApiType()] as CSApi? ?: throw IllegalStateException("No generic api is available")

    fun getCSApi20(): CSMSOperations20 =
        csApi[CsApiType.OcppCsApiType(OCPP_2_0)] as CSMSOperations20? ?: throw IllegalStateException("No 2.0.1 api is available")

    fun getCSApi16(): CSMSOperations16 =
        csApi[CsApiType.OcppCsApiType(OCPP_1_6)] as CSMSOperations16? ?: throw IllegalStateException("No 1.6 api is available")

    fun getSecurityCSApi16(): SecurityCSMSOperations16 =
        csApi[CsApiType.OcppSecurityCsApiType(OCPP_1_6)] as SecurityCSMSOperations16?
            ?: throw IllegalStateException("No 1.6 security api is available")

    fun getCSApi15(): CSMSOperations15 =
        csApi[CsApiType.OcppCsApiType(OCPP_1_5)] as CSMSOperations15? ?: throw IllegalStateException("No 1.5 api is available")

    fun getCSApi12(): CSMSOperations12 =
        csApi[CsApiType.OcppCsApiType(OCPP_1_2)] as CSMSOperations12? ?: throw IllegalStateException("No 1.2 api is available")

}

sealed class CsApiType {
    class GenericCsApiType: CsApiType()
    data class OcppCsApiType(val ocppVersion:OcppVersion): CsApiType()
    data class OcppSecurityCsApiType(val ocppVersion: OcppVersion): CsApiType()
}
