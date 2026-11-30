package com.izivia.ocpp.adapter16

import com.izivia.ocpp.adapter16.mapper.*
import com.izivia.ocpp.api.CSApi
import com.izivia.ocpp.api.CSMSApi
import com.izivia.ocpp.api.model.bootnotification.BootNotificationReq
import com.izivia.ocpp.api.model.bootnotification.BootNotificationResp
import com.izivia.ocpp.api.model.clearedcharginglimit.ClearedChargingLimitReq
import com.izivia.ocpp.api.model.clearedcharginglimit.ClearedChargingLimitResp
import com.izivia.ocpp.api.model.datatransfer.DataTransferReq
import com.izivia.ocpp.api.model.datatransfer.DataTransferResp
import com.izivia.ocpp.api.model.firmwarestatusnotification.FirmwareStatusNotificationReq
import com.izivia.ocpp.api.model.firmwarestatusnotification.FirmwareStatusNotificationResp
import com.izivia.ocpp.api.model.getcertificatestatus.GetCertificateStatusReq
import com.izivia.ocpp.api.model.getcertificatestatus.GetCertificateStatusResp
import com.izivia.ocpp.api.model.diagnosticsstatusnotification.DiagnosticsStatusNotificationReq
import com.izivia.ocpp.api.model.diagnosticsstatusnotification.DiagnosticsStatusNotificationResp
import com.izivia.ocpp.api.model.logstatusnotification.LogStatusNotificationReq
import com.izivia.ocpp.api.model.logstatusnotification.LogStatusNotificationResp
import com.izivia.ocpp.api.model.metervalues.MeterValuesReq
import com.izivia.ocpp.api.model.metervalues.MeterValuesResp
import com.izivia.ocpp.api.model.notifycharginglimit.NotifyChargingLimitReq
import com.izivia.ocpp.api.model.notifycharginglimit.NotifyChargingLimitResp
import com.izivia.ocpp.api.model.notifycustomerinformation.NotifyCustomerInformationReq
import com.izivia.ocpp.api.model.notifycustomerinformation.NotifyCustomerInformationResp
import com.izivia.ocpp.api.model.notifydisplaymessages.NotifyDisplayMessagesReq
import com.izivia.ocpp.api.model.notifydisplaymessages.NotifyDisplayMessagesResp
import com.izivia.ocpp.api.model.notifyevchargingneeds.NotifyEVChargingNeedsReq
import com.izivia.ocpp.api.model.notifyevchargingneeds.NotifyEVChargingNeedsResp
import com.izivia.ocpp.api.model.notifyevchargingschedule.NotifyEVChargingScheduleReq
import com.izivia.ocpp.api.model.notifyevchargingschedule.NotifyEVChargingScheduleResp
import com.izivia.ocpp.api.model.notifyevent.NotifyEventReq
import com.izivia.ocpp.api.model.notifyevent.NotifyEventResp
import com.izivia.ocpp.api.model.notifymonitoringreport.NotifyMonitoringReportReq
import com.izivia.ocpp.api.model.notifymonitoringreport.NotifyMonitoringReportResp
import com.izivia.ocpp.api.model.notifyreport.NotifyReportReq
import com.izivia.ocpp.api.model.notifyreport.NotifyReportResp
import com.izivia.ocpp.api.model.publishfirmwarestatusnotification.PublishFirmwareStatusNotificationReq
import com.izivia.ocpp.api.model.publishfirmwarestatusnotification.PublishFirmwareStatusNotificationResp
import com.izivia.ocpp.api.model.reportchargingprofiles.ReportChargingProfilesReq
import com.izivia.ocpp.api.model.reportchargingprofiles.ReportChargingProfilesResp
import com.izivia.ocpp.api.model.reservationstatusupdate.ReservationStatusUpdateReq
import com.izivia.ocpp.api.model.reservationstatusupdate.ReservationStatusUpdateResp
import com.izivia.ocpp.api.model.securityeventnotification.SecurityEventNotificationReq
import com.izivia.ocpp.api.model.securityeventnotification.SecurityEventNotificationResp
import com.izivia.ocpp.api.model.signcertificate.SignCertificateReq
import com.izivia.ocpp.api.model.signcertificate.SignCertificateResp
import com.izivia.ocpp.api.model.statusnotification.StatusNotificationReq
import com.izivia.ocpp.api.model.statusnotification.StatusNotificationResp
import com.izivia.ocpp.api.model.transactionevent.TransactionEventReq
import com.izivia.ocpp.api.model.transactionevent.TransactionEventResp
import com.izivia.ocpp.api.model.transactionevent.enumeration.TransactionEventEnumType
import com.izivia.ocpp.core16.ChargePointOperations
import com.izivia.ocpp.operation.information.ExecutionMetadata
import com.izivia.ocpp.operation.information.OperationExecution
import com.izivia.ocpp.operation.information.RequestMetadata
import com.izivia.ocpp.operation.information.RequestStatus
import com.izivia.ocpp.security16.SecurityChargePointOperations
import com.izivia.ocpp.transport.ClientTransport
import com.izivia.ocpp.utils.escapedForLog
import com.izivia.ocpp.utils.redactedForLog
import org.mapstruct.factory.Mappers
import org.slf4j.LoggerFactory
import java.net.ConnectException
import kotlin.time.Duration.Companion.milliseconds
import com.izivia.ocpp.api.model.authorize.AuthorizeReq as AuthorizeReqGen
import com.izivia.ocpp.api.model.authorize.AuthorizeResp as AuthorizeRespGen
import com.izivia.ocpp.api.model.heartbeat.HeartbeatReq as HeartbeatReqGen
import com.izivia.ocpp.api.model.heartbeat.HeartbeatResp as HeartbeatRespGen

/**
 * Adapts the generic (OCPP 2.x shaped) [CSMSApi] onto OCPP 1.6.
 *
 * @param securityExtensions whether the charge point speaks the OCPP 1.6-J Security Whitepaper.
 * Off by default, so a plain 1.6 charge point keeps emitting core actions only. When off, the
 * operations that exist solely in the whitepaper are rejected instead of being put on the wire,
 * where a plain 1.6 CSMS would answer `NotImplemented`, and the inbound whitepaper actions are
 * left unregistered so the CSMS gets the same `NotImplemented` in the other direction.
 */
class Ocpp16Adapter(
    chargingStationId: String,
    private val transport: ClientTransport,
    csApi: CSApi,
    private val transactionIds: TransactionRepository,
    private val securityExtensions: Boolean = false
) : CSMSApi {

    companion object {
        private val logger = LoggerFactory.getLogger(Ocpp16Adapter::class.java)
    }

    private val operations: ChargePointOperations = ChargePointOperations
        .newChargePointOperations(chargingStationId, transport, Ocpp16CSApiAdapter(csApi, transactionIds))

    // Only built when the whitepaper is enabled: constructing it registers the inbound whitepaper
    // handlers on the transport, so a charge point that did not opt in must not have them at all.
    // Otherwise a CSMS could drive CertificateSigned, InstallCertificate or SignedUpdateFirmware
    // into an application that only ever agreed to speak core 1.6.
    private val securityOperations: SecurityChargePointOperations? =
        if (securityExtensions) {
            SecurityChargePointOperations
                .newSecurityChargePointOperations(chargingStationId, transport, Ocpp16SecurityCSApiAdapter(csApi))
        } else {
            null
        }

    private fun securityOperations(action: String): SecurityChargePointOperations =
        checkNotNull(securityOperations) {
            "$action requires the OCPP 1.6 security whitepaper, which is disabled on this charge point"
        }

    override fun connect() {
        transport.connect()
    }

    override fun close() {
        transport.close()
    }

    @Throws(IllegalStateException::class, ConnectException::class)
    override fun heartbeat(
        meta: RequestMetadata,
        request: HeartbeatReqGen
    ): OperationExecution<HeartbeatReqGen, HeartbeatRespGen> {
        val mapper: HeartbeatMapper = Mappers.getMapper(HeartbeatMapper::class.java)
        val response = operations.heartbeat(meta, mapper.genToCoreReq(request))
        return OperationExecution(response.executionMeta, request, mapper.coreToGenResp(response.response))
    }

    override fun authorize(
        meta: RequestMetadata,
        request: AuthorizeReqGen
    ): OperationExecution<AuthorizeReqGen, AuthorizeRespGen> {
        val mapper: AuthorizeMapper = Mappers.getMapper(AuthorizeMapper::class.java)
        val response = operations.authorize(meta, mapper.genToCoreReq(request))
        return OperationExecution(response.executionMeta, request, mapper.coreToGenResp(response.response))
    }

    override fun meterValues(
        meta: RequestMetadata,
        request: MeterValuesReq
    ): OperationExecution<MeterValuesReq, MeterValuesResp> = try {
        val mapper: MeterValuesMapper = Mappers.getMapper(MeterValuesMapper::class.java)
        val transactionId = request.transactionId
            ?.let { transactionIds.getTransactionIdsByLocalId(it) }
            ?.csmsId
        val response = request
            .copy(transactionId = transactionId?.toString())
            .let { operations.meterValues(meta, mapper.genToCoreReq(it)) }
        OperationExecution(response.executionMeta, request, mapper.coreToGenResp(response.response))
    } catch (e: IllegalStateException) {
        // an exception message may quote a payload: the failure is logged by its class and stack trace
        logger.warn(
            "[${meta.chargingStationId.escapedForLog()}] MeterValues not sent: ${e.javaClass.name}",
            e.redactedForLog()
        )
        OperationExecution(ExecutionMetadata(meta, RequestStatus.NOT_SEND), request, MeterValuesResp())
    }

    override fun dataTransfer(
        meta: RequestMetadata,
        request: DataTransferReq
    ): OperationExecution<DataTransferReq, DataTransferResp> {
        val mapper: DataTransferMapper = Mappers.getMapper(DataTransferMapper::class.java)
        val response = operations.dataTransfer(meta, mapper.genToCoreReq(request))
        return OperationExecution(response.executionMeta, request, mapper.coreToGenResp(response.response))
    }

    override fun bootNotification(
        meta: RequestMetadata,
        request: BootNotificationReq
    ): OperationExecution<BootNotificationReq, BootNotificationResp> {
        val mapper: BootNotificationMapper = Mappers.getMapper(BootNotificationMapper::class.java)
        val response = operations.bootNotification(meta, mapper.genToCoreReq(request))
        return OperationExecution(response.executionMeta, request, mapper.coreToGenResp(response.response))
    }

    private fun updateTransactionEvent(
        meta: RequestMetadata,
        request: TransactionEventReq
    ): OperationExecution<TransactionEventReq, TransactionEventResp> {
        val mapper: StatusNotificationMapper = Mappers.getMapper(StatusNotificationMapper::class.java)
        val response = operations.statusNotification(meta, mapper.genToCoreReq(request))
        return OperationExecution(response.executionMeta, request, mapper.coreToGenRespTransac(response.response))
    }

    private fun updateStatusEvent(
        meta: RequestMetadata,
        request: TransactionEventReq,
        responseMeta: ExecutionMetadata
    ): ExecutionMetadata {
        var executionMetadata = responseMeta
        if (request.transactionInfo.chargingState != null) {
            // Add 1ms to the timestamp so that the statusNotification request timestamp
            // is the latest one compare to the previous request timestamp
            request.timestamp += 1.milliseconds
            val updateResponse = updateTransactionEvent(meta, request)
            executionMetadata = executionMetadata.combine(updateResponse.executionMeta)
        }
        return executionMetadata
    }

    private fun stopTransactionEvent(
        meta: RequestMetadata,
        request: TransactionEventReq
    ): OperationExecution<TransactionEventReq, TransactionEventResp> {
        val mapper: StopTransactionMapper = Mappers.getMapper(StopTransactionMapper::class.java)
        val transactionId =
            transactionIds.getTransactionIdsByLocalId(request.transactionInfo.transactionId).csmsId
        val response = operations.stopTransaction(meta, mapper.genToCoreReq(request, transactionId))
        val executionMetadata = updateStatusEvent(meta, request, response.executionMeta)
        return OperationExecution(executionMetadata, request, mapper.coreToGenResp(response.response))
    }


    private fun startTransactionEvent(
        meta: RequestMetadata,
        request: TransactionEventReq
    ): OperationExecution<TransactionEventReq, TransactionEventResp> {
        val mapper: StartTransactionMapper = Mappers.getMapper(StartTransactionMapper::class.java)
        val response = operations.startTransaction(meta, mapper.genToCoreReq(request))
        transactionIds.saveTransactionIds(
            Ocpp16TransactionIds(
                request.transactionInfo.transactionId,
                response.response.transactionId
            )
        )
        val executionMetadata = updateStatusEvent(meta, request, response.executionMeta)
        return OperationExecution(executionMetadata, request, mapper.coreToGenResp(response.response))
    }

    override fun transactionEvent(
        meta: RequestMetadata,
        request: TransactionEventReq
    ): OperationExecution<TransactionEventReq, TransactionEventResp> =
        when (request.eventType) {
            TransactionEventEnumType.Started -> {
                startTransactionEvent(meta, request)
            }
            TransactionEventEnumType.Ended -> {
                stopTransactionEvent(meta, request)
            }
            TransactionEventEnumType.Updated -> {
                updateTransactionEvent(meta, request)
            }
        }

    override fun statusNotification(
        meta: RequestMetadata,
        request: StatusNotificationReq
    ): OperationExecution<StatusNotificationReq, StatusNotificationResp> {
        val mapper: StatusNotificationMapper = Mappers.getMapper(StatusNotificationMapper::class.java)
        val response = operations.statusNotification(meta, mapper.genToCoreReq(request))
        return OperationExecution(response.executionMeta, request, mapper.coreToGenResp(response.response))
    }

    override fun notifyReport(
        meta: RequestMetadata,
        request: NotifyReportReq
    ): OperationExecution<NotifyReportReq, NotifyReportResp> {
        throw IllegalStateException("NotifyReport can't be call in OCPP 1.6")
    }

    override fun firmwareStatusNotification(
        meta: RequestMetadata,
        request: FirmwareStatusNotificationReq
    ): OperationExecution<FirmwareStatusNotificationReq, FirmwareStatusNotificationResp> {
        val mapper: FirmwareStatusNotificationMapper = Mappers.getMapper(FirmwareStatusNotificationMapper::class.java)
        val response = operations.firmwareStatusNotification(meta, mapper.genToCoreReq(request))
        return OperationExecution(response.executionMeta, request, mapper.coreToGenResp(response.response))
    }

    override fun clearedChargingLimit(
        meta: RequestMetadata,
        request: ClearedChargingLimitReq
    ): OperationExecution<ClearedChargingLimitReq, ClearedChargingLimitResp> {
        throw IllegalStateException("clearedChargingLimit can't be call in OCPP 1.6")
    }

    override fun getCertificateStatus(
        meta: RequestMetadata,
        request: GetCertificateStatusReq
    ): OperationExecution<GetCertificateStatusReq, GetCertificateStatusResp> {
        throw IllegalStateException("GetCertificateStatus can't be call in OCPP 1.6")
    }

    override fun notifyCustomerInformation(
        meta: RequestMetadata,
        request: NotifyCustomerInformationReq
    ): OperationExecution<NotifyCustomerInformationReq, NotifyCustomerInformationResp> {
        throw IllegalStateException("notifyCustomerInformation can't be call in OCPP 1.6")
    }

    override fun notifyEvent(
        meta: RequestMetadata,
        request: NotifyEventReq
    ): OperationExecution<NotifyEventReq, NotifyEventResp> {
        throw IllegalStateException("NotifyEvent can't be call in OCPP 1.6")
    }

    override fun notifyEVChargingSchedule(
        meta: RequestMetadata,
        request: NotifyEVChargingScheduleReq
    ): OperationExecution<NotifyEVChargingScheduleReq, NotifyEVChargingScheduleResp> {
        throw IllegalStateException("notifyCustomerInformation can't be called in OCPP 1.6")
    }

    override fun notifyChargingLimit(
        meta: RequestMetadata,
        request: NotifyChargingLimitReq
    ): OperationExecution<NotifyChargingLimitReq, NotifyChargingLimitResp> {
        throw IllegalStateException("NotifyChargingLimit can't be call in OCPP 1.6")
    }

    override fun notifyDisplayMessages(
        meta: RequestMetadata,
        request: NotifyDisplayMessagesReq
    ): OperationExecution<NotifyDisplayMessagesReq, NotifyDisplayMessagesResp> {
        throw IllegalStateException("notifyDisplayMessages can't be call in OCPP 1.6")
    }

    override fun notifyEVChargingNeeds(
        meta: RequestMetadata,
        request: NotifyEVChargingNeedsReq
    ): OperationExecution<NotifyEVChargingNeedsReq, NotifyEVChargingNeedsResp> {
        throw IllegalStateException("NotifyEVChargingNeeds can't be call in OCPP 1.6")
    }

    override fun logStatusNotification(
        meta: RequestMetadata,
        request: LogStatusNotificationReq
    ): OperationExecution<LogStatusNotificationReq, LogStatusNotificationResp> {
        // LogStatusNotification is a whitepaper message, like the other security operations, and the
        // core GetDiagnostics flow now has its own generic operation: diagnosticsStatusNotification.
        // The caller therefore picks the flow explicitly, and no per-message heuristic is needed.
        val response = securityOperations("LogStatusNotification")
            .logStatusNotification(meta, SecurityMapper.genToCoreReq(request))
        return OperationExecution(response.executionMeta, request, SecurityMapper.coreToGenResp(response.response))
    }

    override fun diagnosticsStatusNotification(
        meta: RequestMetadata,
        request: DiagnosticsStatusNotificationReq
    ): OperationExecution<DiagnosticsStatusNotificationReq, DiagnosticsStatusNotificationResp> {
        val mapper: DiagnosticsStatusNotificationMapper = Mappers.getMapper(DiagnosticsStatusNotificationMapper::class.java)
        val response = operations.diagnosticsStatusNotification(meta, mapper.genToCoreReq(request))
        return OperationExecution(response.executionMeta, request, mapper.coreToGenResp(response.response))
    }

    override fun publishFirmwareStatusNotification(
        meta: RequestMetadata,
        request: PublishFirmwareStatusNotificationReq
    ): OperationExecution<PublishFirmwareStatusNotificationReq, PublishFirmwareStatusNotificationResp> {
        throw IllegalStateException("PublishFirmwareStatusNotification can't be call in OCPP 1.6")
    }

    override fun notifyMonitoringReport(
        meta: RequestMetadata,
        request: NotifyMonitoringReportReq
    ): OperationExecution<NotifyMonitoringReportReq, NotifyMonitoringReportResp> {
        throw IllegalStateException("NotifyMonitoringReport can't be call in OCPP 1.6")
    }

    override fun reservationStatusUpdate(
        meta: RequestMetadata,
        request: ReservationStatusUpdateReq
    ): OperationExecution<ReservationStatusUpdateReq, ReservationStatusUpdateResp> {
        throw IllegalStateException("ReservationStatusUpdate can't be call in OCPP 1.6")
    }

    override fun securityEventNotification(
        meta: RequestMetadata,
        request: SecurityEventNotificationReq
    ): OperationExecution<SecurityEventNotificationReq, SecurityEventNotificationResp> {
        val response = securityOperations("SecurityEventNotification")
            .securityEventNotification(meta, SecurityMapper.genToCoreReq(request))
        return OperationExecution(response.executionMeta, request, SecurityMapper.coreToGenResp(response.response))
    }

    override fun signCertificate(
        meta: RequestMetadata,
        request: SignCertificateReq
    ): OperationExecution<SignCertificateReq, SignCertificateResp> {
        val response = securityOperations("SignCertificate")
            .signCertificate(meta, SecurityMapper.genToCoreReq(request))
        return OperationExecution(response.executionMeta, request, SecurityMapper.coreToGenResp(response.response))
    }

    override fun reportChargingProfiles(
        meta: RequestMetadata,
        request: ReportChargingProfilesReq
    ): OperationExecution<ReportChargingProfilesReq, ReportChargingProfilesResp> {
        throw IllegalStateException("ReportChargingProfiles can't be call in OCPP 1.6")
    }
}
