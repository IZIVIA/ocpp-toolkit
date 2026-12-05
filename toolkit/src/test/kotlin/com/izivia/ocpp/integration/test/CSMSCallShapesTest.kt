package com.izivia.ocpp.integration.test

import com.izivia.ocpp.integration.CSMS
import com.izivia.ocpp.integration.model.CSMSSettings
import com.izivia.ocpp.integration.model.ServerSetting
import com.izivia.ocpp.integration.model.TransportEnum.WEBSOCKET
import com.izivia.ocpp.operation.information.ChargingStationConfig
import com.izivia.ocpp.transport.OcppVersion.OCPP_1_6
import com.izivia.ocpp.transport.ServerTransport
import com.izivia.ocpp.wamp.server.impl.AdmissionExecution
import com.izivia.ocpp.wamp.server.impl.Undertow
import com.izivia.ocpp.websocket.WebsocketServer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import strikt.api.expectThat
import strikt.assertions.isEqualTo
import strikt.assertions.hasSize
import java.time.Duration

/**
 * The Kotlin calls of the [CSMS] and [CSMSSettings] constructors: this source fails to compile when one of them
 * becomes ambiguous between the constructor of the releases before admission and the one taking both the admission
 * and the shutdown timeout.
 */
class CSMSCallShapesTest {

    private val transports = emptyMap<ServerTransport, Pair<Int, Set<com.izivia.ocpp.transport.OcppVersion>>>()
    private val fn: (String) -> ChargingStationConfig = { ChargingStationConfig(acceptConnection = true, soapUrl = null) }
    private val dispatched = AdmissionExecution.Dispatched(4, Duration.ofSeconds(1))
    private val servers = listOf(ServerSetting(port = 8080, ocppVersion = setOf(OCPP_1_6), transportType = WEBSOCKET))
    private val shutdownTimeout = Duration.ofMillis(500)

    @Test
    fun `every CSMS call shape resolves`() {
        listOf(
            CSMS(transports, emptySet(), fn),
            CSMS(transports, emptySet(), fn, dispatched),
            CSMS(transports = transports, csmsApis = emptySet(), fn = fn),
            CSMS(transports = transports, csmsApis = emptySet(), fn = fn, admission = dispatched),
            CSMS(transports, emptySet(), fn, dispatched, shutdownTimeout),
            CSMS(transports, emptySet(), fn, shutdownTimeout = shutdownTimeout),
            CSMS(transports = transports, csmsApis = emptySet(), fn = fn, shutdownTimeout = shutdownTimeout),
            CSMS(
                transports = transports, csmsApis = emptySet(), fn = fn, admission = dispatched,
                shutdownTimeout = shutdownTimeout,
            ),
        ).let { expectThat(it).hasSize(8) }
    }

    @Test
    fun `CSMS refuses a shutdown timeout below 1 ms when it builds its servers`() {
        val websocket = mapOf<ServerTransport, Pair<Int, Set<com.izivia.ocpp.transport.OcppVersion>>>(
            WebsocketServer(setOf(OCPP_1_6), "ws") to (0 to setOf(OCPP_1_6))
        )

        // the bound is checked by the Undertow server of each port, built with the CSMS
        assertThrows<IllegalArgumentException> {
            CSMS(websocket, emptySet(), fn, shutdownTimeout = Duration.ZERO)
        }
    }

    @Test
    fun `CSMSSettings calls without the admission run it inline`() {
        listOf(
            CSMSSettings(servers),
            CSMSSettings(servers = servers),
        ).forEach {
            expectThat(it.admission).isEqualTo(AdmissionExecution.Inline)
            expectThat(it.shutdownTimeout).isEqualTo(Undertow.DEFAULT_SHUTDOWN_TIMEOUT)
        }
    }

    @Test
    fun `CSMSSettings calls with the admission keep it`() {
        listOf(
            CSMSSettings(servers, dispatched),
            CSMSSettings(servers = servers, admission = dispatched),
        ).forEach {
            expectThat(it.admission).isEqualTo(dispatched)
            expectThat(it.shutdownTimeout).isEqualTo(Undertow.DEFAULT_SHUTDOWN_TIMEOUT)
        }
    }

    @Test
    fun `CSMSSettings calls with the shutdown timeout keep it`() {
        listOf(
            CSMSSettings(servers, dispatched, shutdownTimeout),
            CSMSSettings(servers = servers, shutdownTimeout = shutdownTimeout),
            CSMSSettings(servers = servers, admission = dispatched, shutdownTimeout = shutdownTimeout),
            CSMSSettings(servers).copy(shutdownTimeout = shutdownTimeout),
        ).forEach { expectThat(it.shutdownTimeout).isEqualTo(shutdownTimeout) }
    }

    @Test
    fun `CSMSSettings refuses a shutdown timeout below 1 ms`() {
        listOf(Duration.ZERO, Duration.ofMillis(-1), Duration.ofNanos(999_999)).forEach { shutdownTimeout ->
            assertThrows<IllegalArgumentException> { CSMSSettings(servers, shutdownTimeout = shutdownTimeout) }
        }
    }
}
