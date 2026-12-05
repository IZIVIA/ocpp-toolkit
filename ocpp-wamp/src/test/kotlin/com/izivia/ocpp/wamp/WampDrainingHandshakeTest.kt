package com.izivia.ocpp.wamp

import com.izivia.ocpp.CSOcppId
import com.izivia.ocpp.OcppVersion.OCPP_1_6
import com.izivia.ocpp.wamp.client.OcppWampClient
import com.izivia.ocpp.wamp.messages.WampMessage
import com.izivia.ocpp.wamp.messages.WampMessageMeta
import com.izivia.ocpp.wamp.messages.WampMessageType
import com.izivia.ocpp.wamp.server.ConnectionAuthorizer
import com.izivia.ocpp.wamp.server.OcppWampServer
import com.izivia.ocpp.wamp.server.OcppWampServerHandler
import com.izivia.ocpp.wamp.server.asServer
import com.izivia.ocpp.wamp.server.impl.AdmissionExecution
import com.izivia.ocpp.wamp.server.impl.EventsListeners
import org.http4k.core.Uri
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import strikt.api.expect
import strikt.api.expectThat
import strikt.assertions.contains
import strikt.assertions.isEqualTo
import strikt.assertions.isFalse
import strikt.assertions.isNull
import strikt.assertions.isTrue
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * A server whose transport drains its calls in flight refuses new handshakes with a 503, instead of upgrading them
 * then closing their connection at once. The call of SLOW holds the drain open until released.
 */
class WampDrainingHandshakeTest {
    private val port = getFreePort()
    private val connected = CopyOnWriteArrayList<CSOcppId>()
    private val pool = Executors.newCachedThreadPool()

    // the call of SLOW waits for releaseCall; the authorization of PENDING waits for releaseAdmission
    private val callStarted = CountDownLatch(1)
    private val releaseCall = CountDownLatch(1)
    private val admissionStarted = CountDownLatch(1)
    private val releaseAdmission = CountDownLatch(1)
    private val authorized = CopyOnWriteArrayList<CSOcppId>()
    private val authorizer = ConnectionAuthorizer { request ->
        authorized += request.ocppId
        if (request.ocppId == "PENDING") {
            admissionStarted.countDown()
            releaseAdmission.await(10, SECONDS)
        }
        true
    }

    @AfterEach
    fun release() {
        releaseCall.countDown()
        releaseAdmission.countDown()
        pool.shutdownNow()
    }

    @Test
    fun `inline admission refuses with 503 a handshake arriving while the server drains`() =
        refusesHandshakeArrivingWhileDraining(AdmissionExecution.Inline)

    @Test
    fun `dispatched admission refuses with 503 a handshake arriving while the server drains`() =
        refusesHandshakeArrivingWhileDraining(DISPATCHED)

    // dispatched only: an inline admission waiting would hold an I/O thread, which may be the one of the probe
    @Test
    fun `dispatched admission pending when the drain begins is refused with 503`() =
        whileDraining(DISPATCHED, beforeDrain = {
            val pending = CompletableFuture.supplyAsync({ handshake(port, "PENDING") }, pool)
            expectThat(admissionStarted.await(5, SECONDS)).describedAs("authorization of PENDING started").isTrue()
            pending
        }) { pending ->
            releaseAdmission.countDown()

            expect {
                that(pending.get(5, SECONDS).status).isEqualTo(503)
                that(connected).describedAs("connected stations").not().contains("PENDING")
            }
        }

    private fun refusesHandshakeArrivingWhileDraining(admission: AdmissionExecution) =
        whileDraining(admission, beforeDrain = {}) {
            val late = handshake(port, "LATE")

            expect {
                that(late.status).isEqualTo(503)
                that(late.retryAfter).isNull()
                that(authorized).describedAs("authorized stations").not().contains("LATE")
                that(connected).describedAs("connected stations").not().contains("LATE")
            }
        }

    /**
     * Runs [beforeDrain], then [block] once the shutdown of the transport has begun and while the call of SLOW holds
     * it open; asserts the call is answered once released.
     */
    private fun <T> whileDraining(admission: AdmissionExecution, beforeDrain: () -> T, block: (T) -> Unit) {
        val transport = OcppWampServer.newServer(
            setOf(OCPP_1_6),
            listeners = EventsListeners(onWsConnectHandler = { id, _ -> connected += id }),
            authorizer = authorizer
        )
        transport.register(object : OcppWampServerHandler {
            override fun accept(ocppId: CSOcppId): Boolean = true

            override fun onAction(meta: WampMessageMeta, msg: WampMessage): WampMessage {
                if (meta.ocppId == "SLOW") {
                    callStarted.countDown()
                    releaseCall.await(10, SECONDS)
                }
                return WampMessage.CallResult(msg.msgId, "{}")
            }
        })
        val server = transport.asServer(port, admission)
        val slowClient = client("SLOW")
        val probeClient = client("PROBE")
        server.start()

        try {
            slowClient.connect()
            probeClient.connect()
            val slowResponse = CompletableFuture.supplyAsync({
                slowClient.sendBlocking(WampMessage.Call("slow", "Heartbeat", "{}"))
            }, pool)
            expectThat(callStarted.await(5, SECONDS)).describedAs("call of SLOW started").isTrue()
            val before = beforeDrain()

            val shutdown = CompletableFuture.runAsync({ transport.shutdown() }, pool)
            awaitShuttingDown(probeClient)
            block(before)
            expectThat(slowResponse.isDone).describedAs("call of SLOW answered before its release").isFalse()

            releaseCall.countDown()
            shutdown.get(5, SECONDS)
            expectThat(slowResponse.get(5, SECONDS).msgType).isEqualTo(WampMessageType.CALL_RESULT)
        } finally {
            releaseCall.countDown()
            releaseAdmission.countDown()
            slowClient.close()
            probeClient.close()
            server.stop()
        }
    }

    // a call rejected on the probe connection tells that the shutdown has begun
    private fun awaitShuttingDown(probe: OcppWampClient) {
        val deadline = TimeSource.Monotonic.markNow() + 2.seconds
        var attempt = 0
        var response: WampMessage
        do {
            attempt++
            response = probe.sendBlocking(WampMessage.Call("probe-$attempt", "Heartbeat", "{}"))
        } while (response.msgType != WampMessageType.CALL_ERROR && deadline.hasNotPassedNow())
        expectThat(response.msgType).describedAs("probe call rejected once shutting down")
            .isEqualTo(WampMessageType.CALL_ERROR)
    }

    private fun client(ocppId: CSOcppId) = OcppWampClient.newClient(
        Uri.of("ws://localhost:$port/ws"), ocppId, OCPP_1_6, timeoutInMs = 5_000, autoReconnect = false
    )

    private companion object {
        val DISPATCHED = AdmissionExecution.Dispatched(maxConcurrent = 4, timeout = Duration.ofSeconds(10))
    }
}
