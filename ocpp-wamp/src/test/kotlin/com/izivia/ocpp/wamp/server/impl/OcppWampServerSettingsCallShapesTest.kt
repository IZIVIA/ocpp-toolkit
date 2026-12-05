package com.izivia.ocpp.wamp.server.impl

import org.junit.jupiter.api.Test
import strikt.api.expectThat
import strikt.api.expectThrows
import strikt.assertions.isEqualTo
import java.util.concurrent.Executor

/**
 * The Kotlin calls of the [OcppWampServerSettings] constructors: this source fails to compile when one of them
 * becomes ambiguous between the timeout-only constructor of the earlier releases and the primary one taking every
 * bound.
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

    @Test
    fun `calls without the ping settings keep the ping disabled`() {
        listOf(
            OcppWampServerSettings(),
            OcppWampServerSettings(200),
            OcppWampServerSettings(timeoutInMs = 200),
            OcppWampServerSettings(200, 2, 0),
            OcppWampServerSettings(200, 2, 0, 1),
            OcppWampServerSettings(maxCallsPerStation = 1),
            object : OcppWampServerSettings() {},
        ).forEach {
            expectThat(it) {
                get { pingIntervalInMs }.isEqualTo(0)
                get { pongTimeoutInMs }.isEqualTo(0)
            }
        }
    }

    @Test
    fun `calls with the ping settings keep them`() {
        listOf(
            OcppWampServerSettings(pingIntervalInMs = 1_000, pongTimeoutInMs = 500),
            OcppWampServerSettings(200, pingIntervalInMs = 1_000, pongTimeoutInMs = 500),
            OcppWampServerSettings(200, 2, 0, 1, 1_000, 500),
            object : OcppWampServerSettings(pingIntervalInMs = 1_000, pongTimeoutInMs = 500) {},
        ).forEach {
            expectThat(it) {
                get { pingIntervalInMs }.isEqualTo(1_000)
                get { pongTimeoutInMs }.isEqualTo(500)
            }
        }
    }

    @Test
    fun `calls that set only the ping interval keep the other defaults`() {
        expectThat(OcppWampServerSettings(pingIntervalInMs = 1_000)) {
            get { timeoutInMs }.isEqualTo(30_000)
            get { maxConcurrentCalls }.isEqualTo(defaultMaxConcurrentCalls)
            get { maxQueuedCalls }.isEqualTo(1024)
            get { maxCallsPerStation }.isEqualTo(4)
            get { pongTimeoutInMs }.isEqualTo(0)
        }
    }

    @Test
    fun `pong timeout defaults to the ping interval`() {
        expectThat(OcppWampServerSettings(pingIntervalInMs = 1_000).effectivePongTimeoutInMs).isEqualTo(1_000)
        expectThat(
            OcppWampServerSettings(pingIntervalInMs = 1_000, pongTimeoutInMs = 300).effectivePongTimeoutInMs
        ).isEqualTo(300)
    }

    @Test
    fun `negative ping settings are rejected`() {
        expectThrows<IllegalArgumentException> { OcppWampServerSettings(pingIntervalInMs = -1) }
            .get { message }.isEqualTo("pingIntervalInMs must not be negative, was -1")
        expectThrows<IllegalArgumentException> { OcppWampServerSettings(pongTimeoutInMs = -1) }
            .get { message }.isEqualTo("pongTimeoutInMs must not be negative, was -1")
    }
}
