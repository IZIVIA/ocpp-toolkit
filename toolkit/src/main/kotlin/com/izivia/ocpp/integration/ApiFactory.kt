package com.izivia.ocpp.integration

import com.izivia.ocpp.CSOcppId
import com.izivia.ocpp.OcppVersion
import com.izivia.ocpp.adapter12.Ocpp12Adapter
import com.izivia.ocpp.adapter12.impl.RealTransactionRepository as RealTransactionRepository12
import com.izivia.ocpp.adapter15.Ocpp15Adapter
import com.izivia.ocpp.adapter15.impl.RealTransactionRepository as RealTransactionRepository15
import com.izivia.ocpp.adapter16.Ocpp16Adapter
import com.izivia.ocpp.adapter16.impl.RealTransactionRepository as RealTransactionRepository16
import com.izivia.ocpp.adapter20.Ocpp20Adapter
import com.izivia.ocpp.api.CSApi
import com.izivia.ocpp.api.CSMSApi
import com.izivia.ocpp.http.OcppSoapClientTransport
import com.izivia.ocpp.http.OcppSoapServerTransport
import com.izivia.ocpp.http.SoapClientSettings
import com.izivia.ocpp.integration.model.CSMSSettings
import com.izivia.ocpp.integration.model.Settings
import com.izivia.ocpp.integration.model.TransportEnum
import com.izivia.ocpp.integration.model.TransportEnum.SOAP
import com.izivia.ocpp.integration.model.TransportEnum.WEBSOCKET
import com.izivia.ocpp.operation.information.CSMSCallbacks
import com.izivia.ocpp.operation.information.ChargingStationConfig
import com.izivia.ocpp.soap12.Ocpp12SoapParser
import com.izivia.ocpp.soap15.Ocpp15SoapParser
import com.izivia.ocpp.soap16.Ocpp16SoapParser
import com.izivia.ocpp.transport.ClientTransport
import com.izivia.ocpp.transport.RequestHeaders
import com.izivia.ocpp.transport.ServerTransport
import com.izivia.ocpp.utils.OcppErrorListener
import com.izivia.ocpp.wamp.client.OcppWampClientSettings
import com.izivia.ocpp.wamp.server.ConnectionAuthorizer
import com.izivia.ocpp.wamp.server.impl.EventsListeners
import com.izivia.ocpp.wamp.server.impl.OcppWampServerSettings
import com.izivia.ocpp.websocket.WebsocketClient
import com.izivia.ocpp.websocket.WebsocketServer
import java.time.ZoneId
import java.util.*
import com.izivia.ocpp.api20.DefaultCSMSOperations as DefaultCSMSOperations20
import com.izivia.ocpp.api20.OcppCSCallbacks as OcppCSCallbacks20
import com.izivia.ocpp.api16.DefaultCSMSOperations as DefaultCSMSOperations16
import com.izivia.ocpp.api16.OcppCSCallbacks as OcppCSCallbacks16
import com.izivia.ocpp.api15.DefaultCSMSOperations as DefaultCSMSOperations15
import com.izivia.ocpp.api15.OcppCSCallbacks as OcppCSCallbacks15
import com.izivia.ocpp.api12.DefaultCSMSOperations as DefaultCSMSOperations12
import com.izivia.ocpp.api12.OcppCSCallbacks as OcppCSCallbacks12
import com.izivia.ocpp.core20.ChargePointOperations as ChargePointOperations20
import com.izivia.ocpp.core20.impl.RealChargePointOperations as RealChargePointOperations20
import com.izivia.ocpp.core16.ChargePointOperations as ChargePointOperations16
import com.izivia.ocpp.core16.impl.RealChargePointOperations as RealChargePointOperations16
import com.izivia.ocpp.core15.ChargePointOperations as ChargePointOperations15
import com.izivia.ocpp.core15.impl.RealChargePointOperations as RealChargePointOperations15
import com.izivia.ocpp.core12.ChargePointOperations as ChargePointOperations12
import com.izivia.ocpp.core12.impl.RealChargePointOperations as RealChargePointOperations12
import com.izivia.ocpp.transport.OcppVersion as OcppVersionTransport

class ApiFactory {
    companion object {

        private fun createClientTransport(
            soapClient: SoapClientSettings?,
            transportType: TransportEnum,
            ocppId: String,
            ocppVersion: OcppVersionTransport,
            target: String,
            headers: RequestHeaders = emptyList(),
            newMessageId: () -> String = { UUID.randomUUID().toString() },
            wampSettings: OcppWampClientSettings = OcppWampClientSettings(),
            errorListener: OcppErrorListener? = null
        ): ClientTransport =
            when (transportType) {
                WEBSOCKET -> createClientTransportWebsocket(
                    ocppVersion,
                    ocppId,
                    target,
                    headers,
                    newMessageId,
                    wampSettings,
                    errorListener
                )

                SOAP -> createClientTransportSoap(
                    requireNotNull(soapClient) { "SOAP transport requires soapClient settings" },
                    ocppId,
                    ocppVersion,
                    target,
                    headers,
                    newMessageId,
                    errorListener
                )
            }

        private fun createClientTransportWebsocket(
            ocppVersion: OcppVersionTransport,
            ocppId: String,
            target: String,
            headers: RequestHeaders = emptyList(),
            newMessageId: () -> String,
            wampSettings: OcppWampClientSettings,
            errorListener: OcppErrorListener?
        ): ClientTransport =
            WebsocketClient(
                ocppId,
                getWampVersion(ocppVersion),
                target,
                headers,
                newMessageId,
                wampSettings,
                errorListener
            )

        private fun createClientTransportSoap(
            soapClient: SoapClientSettings,
            ocppId: String,
            ocppVersion: OcppVersionTransport,
            target: String,
            headers: RequestHeaders = emptyList(),
            newMessageId: () -> String,
            errorListener: OcppErrorListener?
        ): ClientTransport =
            OcppSoapClientTransport.createClient(
                soapClient,
                ocppId,
                target,
                getSoapParser(ocppVersion),
                headers,
                newMessageId,
                ocppVersion,
                errorListener
            )

        private fun createServerTransportWebsocket(
            path: String,
            ocppVersion: Set<OcppVersionTransport>,
            newMessageId: () -> String,
            settings: OcppWampServerSettings,
            listeners: EventsListeners = EventsListeners(),
            errorListener: OcppErrorListener? = null,
            authorizer: ConnectionAuthorizer = ConnectionAuthorizer.ALLOW_ALL,
            timestampZoneFallback: (CSOcppId) -> ZoneId? = { ZoneId.of("UTC") }
        ): ServerTransport =
            WebsocketServer(
                ocppVersion,
                path,
                newMessageId,
                settings,
                listeners,
                errorListener,
                authorizer,
                timestampZoneFallback
            )

        private fun createServerTransportSoap(
            path: String,
            ocppVersion: OcppVersionTransport,
            newMessageId: () -> String,
            errorListener: OcppErrorListener? = null
        ): ServerTransport =
            OcppSoapServerTransport.create(ocppVersion, path, getSoapParser(ocppVersion), newMessageId, errorListener)

        fun getCSMSApi(
            settings: Settings,
            ocppId: String,
            csApi: CSApi,
            headers: RequestHeaders = emptyList()
        ): CSMSApi {
            val transport: ClientTransport = createClientTransport(
                settings.soapClient,
                settings.transportType,
                ocppId,
                settings.ocppVersion,
                settings.target,
                headers,
                settings.newMessageId,
                settings.wampSettings,
                settings.errorListener
            )
            return when (settings.ocppVersion) {
                OcppVersionTransport.OCPP_2_0 -> Ocpp20Adapter(ocppId, transport, csApi)
                OcppVersionTransport.OCPP_1_6 -> Ocpp16Adapter(
                    ocppId,
                    transport,
                    csApi,
                    RealTransactionRepository16(),
                    settings.ocpp16SecurityExtensions
                )
                OcppVersionTransport.OCPP_1_5 -> Ocpp15Adapter(ocppId, transport, csApi, RealTransactionRepository15())
                OcppVersionTransport.OCPP_1_2 -> Ocpp12Adapter(ocppId, transport, csApi, RealTransactionRepository12())
            }
        }

        fun ocpp20ConnectionToCSMS(
            chargePointId: String,
            csmsUrl: String,
            transportType: TransportEnum,
            soapClient: SoapClientSettings? = null,
            headers: RequestHeaders = emptyList(),
            ocppCSCallbacks: OcppCSCallbacks20,
            wampSettings: OcppWampClientSettings = OcppWampClientSettings(),
            errorListener: OcppErrorListener? = null
        ): ChargePointOperations20 =
            RealChargePointOperations20(
                chargeStationId = chargePointId,
                client = createClientTransport(
                    soapClient = soapClient,
                    ocppVersion = OcppVersionTransport.OCPP_2_0,
                    ocppId = chargePointId,
                    transportType = transportType,
                    target = csmsUrl,
                    headers = headers,
                    wampSettings = wampSettings,
                    errorListener = errorListener
                ),
                csmsOperations = DefaultCSMSOperations20(ocppCSCallbacks)
            )

        fun ocpp16ConnectionToCSMS(
            chargePointId: String,
            csmsUrl: String,
            transportType: TransportEnum,
            soapClient: SoapClientSettings? = null,
            headers: RequestHeaders = emptyList(),
            ocppCSCallbacks: OcppCSCallbacks16,
            wampSettings: OcppWampClientSettings = OcppWampClientSettings(),
            errorListener: OcppErrorListener? = null
        ): ChargePointOperations16 =
            RealChargePointOperations16(
                chargeStationId = chargePointId,
                client = createClientTransport(
                    soapClient = soapClient,
                    ocppVersion = OcppVersionTransport.OCPP_1_6,
                    ocppId = chargePointId,
                    transportType = transportType,
                    target = csmsUrl,
                    headers = headers,
                    wampSettings = wampSettings,
                    errorListener = errorListener
                ),
                csmsOperations = DefaultCSMSOperations16(ocppCSCallbacks)
            )

        fun ocpp15ConnectionToCSMS(
            chargePointId: String,
            csmsUrl: String,
            transportType: TransportEnum,
            soapClient: SoapClientSettings? = null,
            headers: RequestHeaders = emptyList(),
            ocppCSCallbacks: OcppCSCallbacks15,
            wampSettings: OcppWampClientSettings = OcppWampClientSettings(),
            errorListener: OcppErrorListener? = null
        ): ChargePointOperations15 =
            RealChargePointOperations15(
                chargeStationId = chargePointId,
                client = createClientTransport(
                    soapClient = soapClient,
                    ocppVersion = OcppVersionTransport.OCPP_1_5,
                    ocppId = chargePointId,
                    transportType = transportType,
                    target = csmsUrl,
                    headers = headers,
                    wampSettings = wampSettings,
                    errorListener = errorListener
                ),
                csmsOperations = DefaultCSMSOperations15(ocppCSCallbacks)
            )

        fun ocpp12ConnectionToCSMS(
            chargePointId: String,
            csmsUrl: String,
            transportType: TransportEnum,
            soapClient: SoapClientSettings? = null,
            headers: RequestHeaders = emptyList(),
            ocppCSCallbacks: OcppCSCallbacks12,
            wampSettings: OcppWampClientSettings = OcppWampClientSettings(),
            errorListener: OcppErrorListener? = null
        ): ChargePointOperations12 =
            RealChargePointOperations12(
                chargeStationId = chargePointId,
                client = createClientTransport(
                    soapClient = soapClient,
                    ocppVersion = OcppVersionTransport.OCPP_1_2,
                    ocppId = chargePointId,
                    transportType = transportType,
                    target = csmsUrl,
                    headers = headers,
                    wampSettings = wampSettings,
                    errorListener = errorListener
                ),
                csmsOperations = DefaultCSMSOperations12(ocppCSCallbacks)
            )

        fun csmsOcppServer(
            csmsSettings: CSMSSettings,
            csmsApiCallbacks: List<CSMSCallbacks>,
            fn: (String) -> ChargingStationConfig
        ): CSMS {
            val transports: Map<ServerTransport, Pair<Int, Set<OcppVersionTransport>>> =
                csmsSettings.servers.flatMap { s ->
                    when (s.transportType) {
                        WEBSOCKET -> listOf(
                            createServerTransportWebsocket(
                                s.path,
                                s.ocppVersion,
                                s.newMessageId,
                                s.wampSettings,
                                s.listeners,
                                s.errorListener,
                                s.authorizer,
                                s.timestampZoneFallback
                            ) to (s.port to s.ocppVersion)
                        )
                        SOAP -> s.ocppVersion.map { version ->
                            createServerTransportSoap(
                                s.path,
                                version,
                                s.newMessageId,
                                s.errorListener
                            ) to (s.port to setOf(version))
                        }
                    }
                }.toMap()
            return CSMS(transports, csmsApiCallbacks.toSet(), fn, csmsSettings.admission, csmsSettings.shutdownTimeout)
        }
    }
}

/**
 * Maps a transport version onto the WAMP subprotocol enum, mirroring [getSoapParser]. Exhaustive so
 * that a transport version added without a WebSocket counterpart fails to compile here, rather than
 * on the `valueOf` by name that `WebsocketServer` performs.
 */
private fun getWampVersion(version: OcppVersionTransport): OcppVersion = when (version) {
    OcppVersionTransport.OCPP_2_0 -> OcppVersion.OCPP_2_0
    OcppVersionTransport.OCPP_1_6 -> OcppVersion.OCPP_1_6
    OcppVersionTransport.OCPP_1_5 -> OcppVersion.OCPP_1_5
    OcppVersionTransport.OCPP_1_2 -> OcppVersion.OCPP_1_2
}

private fun getSoapParser(version: OcppVersionTransport) = when (version) {
    OcppVersionTransport.OCPP_2_0 -> throw IllegalArgumentException("OCPP 2.0 has no SOAP transport")
    OcppVersionTransport.OCPP_1_6 -> Ocpp16SoapParser()
    OcppVersionTransport.OCPP_1_5 -> Ocpp15SoapParser()
    OcppVersionTransport.OCPP_1_2 -> Ocpp12SoapParser()
}
