package com.izivia.ocpp.integration.test

import com.izivia.ocpp.core16.ChargePointOperations
import com.izivia.ocpp.integration.ApiFactory
import com.izivia.ocpp.integration.CSMS
import com.izivia.ocpp.integration.model.CSMSSettings
import com.izivia.ocpp.integration.model.ServerSetting
import com.izivia.ocpp.integration.model.TransportEnum
import com.izivia.ocpp.operation.information.ChargingStationConfig
import com.izivia.ocpp.transport.OcppVersion
import com.izivia.ocpp.wamp.server.ConnectionAuthorizer
import com.izivia.ocpp.wamp.server.impl.AdmissionExecution
import com.izivia.ocpp.wamp.server.impl.EventsListeners
import com.izivia.ocpp.wamp.server.impl.Undertow
import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import strikt.api.expect
import strikt.api.expectThat
import strikt.assertions.isEmpty
import strikt.assertions.isEqualTo
import strikt.assertions.isNotEqualTo
import strikt.assertions.isTrue
import java.net.ServerSocket
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit.SECONDS

/** The admission mode of [CSMSSettings] reaches the WebSocket servers of the CSMS. */
class CSMSDispatchedAdmissionTest {
    private val port = ServerSocket(0).use { it.localPort }
    private val connected = CopyOnWriteArrayList<String>()

    // one permit per connect event: Undertow sends the 101 before it calls the connect listener
    private val connects = Semaphore(0)
    private val pool = Executors.newCachedThreadPool()

    // the authorization of SLOW waits up to 10 s for release, the one of HUNG for good; returned counts down once
    // it has returned, interrupted once its wait has been interrupted
    private val entered = CountDownLatch(1)
    private val release = CountDownLatch(1)
    private val returned = CountDownLatch(1)
    private val interrupted = CountDownLatch(1)
    private val slowAuthorizer = ConnectionAuthorizer { request ->
        if (request.ocppId == "SLOW" || request.ocppId == "HUNG") {
            try {
                entered.countDown()
                if (request.ocppId == "HUNG") release.await() else release.await(10, SECONDS)
            } catch (e: InterruptedException) {
                interrupted.countDown()
                throw e
            } finally {
                returned.countDown()
            }
        }
        true
    }

    @AfterEach
    fun releaseAdmissions() {
        release.countDown()
        pool.shutdownNow()
    }

    @Test
    fun `slow authorization of one station does not delay another one`() {
        val server = csms(AdmissionExecution.Dispatched(maxConcurrent = 4, timeout = Duration.ofSeconds(10), pool))
        server.start()

        try {
            val slow = handshakeAsync("SLOW")
            awaitOrFail(entered, "authorization of SLOW started")

            val other = handshake("OTHER")
            release.countDown()

            expect {
                that(other.status).isEqualTo(101)
                that(slow.get(5, SECONDS).status).isEqualTo(101)
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun `authorization that times out gets a 503 with Retry-After`() {
        // tells when each admission task has returned, and so given its slot back
        val admissionsReturned = Semaphore(0)
        val executor = Executor { task ->
            pool.execute {
                try {
                    task.run()
                } finally {
                    admissionsReturned.release()
                }
            }
        }
        val server = csms(AdmissionExecution.Dispatched(maxConcurrent = 1, timeout = Duration.ofMillis(300), executor))
        server.start()

        try {
            val expired = handshake("SLOW")
            release.countDown()
            // the only slot is free again once the late admission of SLOW has returned
            awaitOrFail(admissionsReturned, "late admission of SLOW returned")
            val next = handshake("OTHER")
            awaitOrFail(connects, "connect event of OTHER")

            expect {
                that(expired.status).isEqualTo(503)
                that(expired.retryAfter).isEqualTo("5")
                that(next.status).isEqualTo(101)
                that(connected.toList()).isEqualTo(listOf("OTHER"))
            }
        } finally {
            release.countDown()
            server.stop()
        }
    }

    @Test
    fun `authorization pending when the CSMS stops upgrades nothing`() {
        val server = csms(AdmissionExecution.Dispatched(maxConcurrent = 1, timeout = Duration.ofSeconds(10), pool))
        server.start()

        try {
            val pending = handshakeAsync("SLOW")
            awaitOrFail(entered, "authorization of SLOW started")

            server.stop()
            release.countDown()
            awaitOrFail(returned, "authorization of SLOW returned")

            expect {
                that(pending.get(5, SECONDS).status).isNotEqualTo(101)
                that(connected).isEmpty()
            }
        } finally {
            release.countDown()
            server.stop()
        }
    }

    @Test
    fun `authorization hanging on the worker pool keeps CSMS stop waiting only until the shutdown timeout`() {
        // no executor: the authorization runs on Undertow's worker pool, which stop() waits for
        val server = csms(
            AdmissionExecution.Dispatched(maxConcurrent = 1, timeout = Duration.ofSeconds(10)),
            shutdownTimeout = Duration.ofSeconds(1),
        )
        server.start()

        try {
            val pending = handshakeAsync("HUNG")
            awaitOrFail(entered, "authorization of HUNG started")

            // the authorization of HUNG never returns by itself: an unbounded stop() would wait for good
            // within the 1 s of CSMSSettings and a margin, below the 5 s of Undertow.DEFAULT_SHUTDOWN_TIMEOUT
            assertTimeoutPreemptively(Duration.ofSeconds(4), { server.stop() }, "CSMS.stop() within 1 s and a margin")

            expect {
                that(interrupted.await(5, SECONDS)).describedAs("authorization of HUNG interrupted").isTrue()
                that(pending.get(5, SECONDS).status).isNotEqualTo(101)
                that(connected).isEmpty()
            }
        } finally {
            release.countDown()
            server.stop()
        }
    }

    private fun csms(
        admission: AdmissionExecution,
        shutdownTimeout: Duration = Undertow.DEFAULT_SHUTDOWN_TIMEOUT,
    ): CSMS =
        ApiFactory.csmsOcppServer(
            csmsSettings = CSMSSettings(
                listOf(
                    ServerSetting(
                        port = port,
                        path = "ws",
                        ocppVersion = setOf(OcppVersion.OCPP_1_6),
                        transportType = TransportEnum.WEBSOCKET,
                        listeners = EventsListeners(onWsConnectHandler = { id, _ ->
                            connected += id
                            connects.release()
                        }),
                        authorizer = slowAuthorizer
                    )
                ),
                admission = admission,
                shutdownTimeout = shutdownTimeout,
            ),
            csmsApiCallbacks = listOf(mockk<ChargePointOperations>(relaxed = true)),
            fn = { ChargingStationConfig(acceptConnection = true, soapUrl = null) }
        )

    private fun handshakeAsync(ocppId: String): CompletableFuture<Handshake> = handshakeAsync(port, ocppId)

    private fun handshake(ocppId: String): Handshake = handshake(port, ocppId)

    private fun awaitOrFail(latch: CountDownLatch, what: String) =
        expectThat(latch.await(5, SECONDS)).describedAs("$what within 5 s").isTrue()

    private fun awaitOrFail(permits: Semaphore, what: String) =
        expectThat(permits.tryAcquire(5, SECONDS)).describedAs("$what within 5 s").isTrue()
}
