package com.izivia.ocpp.adapter16.test

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import ch.qos.logback.core.read.ListAppender
import com.izivia.ocpp.adapter16.Ocpp16Adapter
import com.izivia.ocpp.adapter16.impl.RealTransactionRepository
import com.izivia.ocpp.api.model.common.MeterValueType
import com.izivia.ocpp.api.model.common.SampledValueType
import com.izivia.ocpp.api.model.metervalues.MeterValuesReq
import com.izivia.ocpp.core16.ChargePointOperations
import com.izivia.ocpp.core16.impl.RealChargePointOperations
import com.izivia.ocpp.operation.information.RequestMetadata
import com.izivia.ocpp.operation.information.RequestStatus
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import strikt.api.expectThat
import strikt.assertions.contains
import strikt.assertions.isEqualTo
import strikt.assertions.isNotNull
import strikt.assertions.single
import kotlin.time.Instant

class MeterValuesLogTest {

    private val chargePointOperations: RealChargePointOperations = mockk()

    @BeforeEach
    fun init() {
        mockkObject(ChargePointOperations)
        every { ChargePointOperations.newChargePointOperations(any(), any(), any()) } returns chargePointOperations
    }

    @AfterEach
    fun destroy() {
        unmockkAll()
    }

    @Test
    fun `meter values not sent are logged with the escaped station id and a redacted cause`() {
        val failure = IllegalStateException("meter values refused for idTag $SENTINEL")
        every { chargePointOperations.meterValues(any(), any()) } throws failure
        val adapter = Ocpp16Adapter("CP001", mockk(), mockk(), RealTransactionRepository())
        val request = MeterValuesReq(
            connectorId = 1,
            evseId = 1,
            meterValue = listOf(
                MeterValueType(listOf(SampledValueType(10.0)), Instant.parse("2022-02-15T00:00:00.000Z"))
            ),
            transactionId = null
        )

        lateinit var status: RequestStatus
        val warnings = warningsOf {
            status = adapter.meterValues(RequestMetadata("CP001\r\nFORGED"), request).executionMeta.status
        }

        expectThat(status).isEqualTo(RequestStatus.NOT_SEND)
        // the message of an application's exception may quote a payload: it is logged by its class and stack trace
        expectThat(warnings).single().and {
            get { formattedMessage }.contains(
                "[CP001\\u000d\\u000aFORGED] MeterValues not sent: ${IllegalStateException::class.java.name}"
            )
            get { formattedMessage }.not().contains(SENTINEL)
            get { throwableProxy }.isNotNull().and {
                get { message }.isEqualTo(IllegalStateException::class.java.name)
                get { stackTraceElementProxyArray.map { it.stackTraceElement } }.isEqualTo(failure.stackTrace.toList())
                get { ThrowableProxyUtil.asString(this) }.not().contains(SENTINEL)
            }
        }
    }

    /** Runs [block] and returns the warnings the adapter logged meanwhile. */
    private fun warningsOf(block: () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(Ocpp16Adapter::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
        return appender.list.filter { it.level.isGreaterOrEqual(Level.WARN) }
    }

    private companion object {
        const val SENTINEL = "SENTINEL-idTag-4242"
    }
}
