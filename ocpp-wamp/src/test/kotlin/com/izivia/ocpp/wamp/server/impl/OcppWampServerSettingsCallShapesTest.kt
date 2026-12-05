package com.izivia.ocpp.wamp.server.impl

import org.junit.jupiter.api.Test
import strikt.api.expectThat
import strikt.assertions.isEqualTo
import java.util.concurrent.Executor

/**
 * The Kotlin calls of the [OcppWampServerSettings] constructors: this source fails to compile when one of them
 * becomes ambiguous between the constructors of the releases before [OcppWampServerSettings.maxCallsPerStation] and
 * the one taking it.
 */
class OcppWampServerSettingsCallShapesTest {

    private val defaultMaxConcurrentCalls = 32 * Runtime.getRuntime().availableProcessors()

    @Test
    fun `calls without the bound per station keep its default`() {
        listOf(
            OcppWampServerSettings(),
            OcppWampServerSettings(200),
            OcppWampServerSettings(timeoutInMs = 200),
            OcppWampServerSettings(maxConcurrentCalls = 2),
            OcppWampServerSettings(200, maxQueuedCalls = 0),
            OcppWampServerSettings(timeoutInMs = 200, maxConcurrentCalls = 2, maxQueuedCalls = 0),
            OcppWampServerSettings(200, 2, 0),
            object : OcppWampServerSettings(maxConcurrentCalls = 2) {},
            object : OcppWampServerSettings() {
                override fun buildCallsExecutor() = Executor { it.run() }
            },
        ).forEach { expectThat(it.maxCallsPerStation).isEqualTo(4) }
    }

    @Test
    fun `calls with the bound per station keep it`() {
        listOf(
            OcppWampServerSettings(maxCallsPerStation = 1),
            OcppWampServerSettings(200, maxCallsPerStation = 1),
            OcppWampServerSettings(200, 2, 0, 1),
            object : OcppWampServerSettings(maxCallsPerStation = 1) {},
        ).forEach { expectThat(it.maxCallsPerStation).isEqualTo(1) }
    }

    @Test
    fun `calls that set only the bound per station keep the other defaults`() {
        expectThat(OcppWampServerSettings(maxCallsPerStation = 1)) {
            get { timeoutInMs }.isEqualTo(30_000)
            get { maxConcurrentCalls }.isEqualTo(defaultMaxConcurrentCalls)
            get { maxQueuedCalls }.isEqualTo(1024)
        }
    }
}
