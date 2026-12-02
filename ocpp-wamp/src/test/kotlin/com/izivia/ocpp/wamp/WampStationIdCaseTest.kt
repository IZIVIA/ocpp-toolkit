package com.izivia.ocpp.wamp

import com.izivia.ocpp.CSOcppId
import com.izivia.ocpp.OcppVersion.OCPP_1_6
import com.izivia.ocpp.wamp.client.OcppWampClient
import com.izivia.ocpp.wamp.messages.WampMessage
import com.izivia.ocpp.wamp.messages.WampMessageMeta
import com.izivia.ocpp.wamp.server.OcppWampServer
import com.izivia.ocpp.wamp.server.OcppWampServerHandler
import com.izivia.ocpp.wamp.server.asServer
import com.izivia.ocpp.wamp.server.impl.EventsListeners
import com.izivia.ocpp.wamp.server.security.AuthenticationFailure
import com.izivia.ocpp.wamp.server.security.SecurityProfileAuthorizer
import com.izivia.ocpp.wamp.server.security.StationSecurity
import com.izivia.ocpp.wamp.server.security.StationSecurity.BasicAuthPassword
import org.http4k.core.Uri
import org.http4k.server.Http4kServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import strikt.api.expect
import strikt.api.expectThat
import strikt.assertions.isEqualTo
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * The charging station identity is case-insensitive (OCPP 2.0.1 Part 4 §3.1.1: an identifierString, which Part 2
 * §2.1.4 defines as "a case-insensitive dataType"): the admission callbacks receive one canonical form of it, the
 * lowercased id the server registers the connections by, while the events and the messages carry the id as sent.
 */
class WampStationIdCaseTest {
    private val port = getFreePort()

    // keyed by the canonical id, as the README advises: a lookup of the id as sent would miss "CS01"
    private val secrets = mapOf<CSOcppId, StationSecurity>("cs01" to BasicAuthPassword(PASSWORD))
    private val looked = CopyOnWriteArrayList<CSOcppId>()
    private val accepted = CopyOnWriteArrayList<CSOcppId>()
    private val failures = CopyOnWriteArrayList<String>()
    private val events = CopyOnWriteArrayList<String>()
    private val metas = CopyOnWriteArrayList<CSOcppId>()
    private val clients = CopyOnWriteArrayList<OcppWampClient>()

    private val wamp = OcppWampServer.newServer(
        setOf(OCPP_1_6),
        listeners = EventsListeners(
            onWsConnectHandler = { id, _ -> events += "connect $id" },
            onWsReconnectHandler = { id, _ -> events += "reconnect $id" },
        ),
        authorizer = SecurityProfileAuthorizer(
            securityOf = { id -> looked += id; secrets[id] },
            onFailure = { failures += it.describe() },
        ),
    ).also {
        it.register(object : OcppWampServerHandler {
            override fun accept(ocppId: CSOcppId): Boolean {
                accepted += ocppId
                return ocppId == "cs01"
            }

            override fun onAction(meta: WampMessageMeta, msg: WampMessage): WampMessage? {
                metas += meta.ocppId
                return WampMessage.CallResult(msg.msgId, "{}")
            }
        })
    }
    private val server: Http4kServer = wamp.asServer(port).start()

    @AfterEach
    fun stop() {
        clients.forEach { it.close() }
        server.stop()
    }

    @Test
    fun `admission callbacks receive the lowercased id whatever the case sent`() {
        val upper = handshake(port, "CS01", basicAuthorization("CS01", PASSWORD))
        val lower = handshake(port, "cs01", basicAuthorization("cs01", PASSWORD))

        expect {
            that(upper.status).isEqualTo(101)
            that(lower.status).isEqualTo(101)
            that(looked.toList()).isEqualTo(listOf("cs01", "cs01"))
            that(accepted.toList()).isEqualTo(listOf("cs01", "cs01"))
        }
    }

    @Test
    fun `authentication failure carries the lowercased id`() {
        val refused = handshake(port, "CS01", basicAuthorization("CS01", WRONG_PASSWORD))

        expect {
            that(refused.status).isEqualTo(401)
            that(failures.toList()).isEqualTo(listOf("cs01 WRONG_PASSWORD BLOCK"))
        }
    }

    @Test
    fun `station reconnecting with another case and its password is the same station`() {
        answeringClient("CS01", "original", PASSWORD).connectAndAwait("connect CS01")
        answeringClient("cs01", "reconnected", PASSWORD).connectAndAwait("reconnect cs01")

        val answer = wamp.sendBlocking("CS01", WampMessage.Call("1", "Reset", "{}"), timeoutInMs = 5_000)

        expect {
            that(events.toList()).isEqualTo(listOf("connect CS01", "reconnect cs01"))
            that(answer.payload).isEqualTo("""{"answeredBy":"reconnected"}""")
        }
    }

    @Test
    fun `station with another case and a wrong password does not evict the connected one`() {
        answeringClient("CS01", "original", PASSWORD).connectAndAwait("connect CS01")

        val refused = handshake(port, "cs01", basicAuthorization("cs01", WRONG_PASSWORD))
        val answer = wamp.sendBlocking("CS01", WampMessage.Call("1", "Reset", "{}"), timeoutInMs = 5_000)

        expect {
            that(refused.status).isEqualTo(401)
            that(events.toList()).isEqualTo(listOf("connect CS01"))
            that(answer.payload).isEqualTo("""{"answeredBy":"original"}""")
        }
    }

    @Test
    fun `username differing from the URL id only by case is admitted`() {
        expect {
            that(handshake(port, "CS01", basicAuthorization("cs01", PASSWORD)).status).isEqualTo(101)
            that(handshake(port, "cs01", basicAuthorization("CS01", PASSWORD)).status).isEqualTo(101)
            that(failures.toList()).isEqualTo(emptyList())
        }
    }

    @Test
    fun `username of another station is still refused`() {
        val refused = handshake(port, "CS01", basicAuthorization("CS02", PASSWORD))

        expect {
            that(refused.status).isEqualTo(401)
            that(failures.toList()).isEqualTo(listOf("cs01 USERNAME_MISMATCH BLOCK"))
        }
    }

    @Test
    fun `messages carry the id as sent`() {
        val client = answeringClient("CS01", "original", PASSWORD).also { it.connect() }

        client.sendBlocking(WampMessage.Call("1", "Heartbeat", "{}"))

        expectThat(metas.toList()).isEqualTo(listOf("CS01"))
    }

    private fun answeringClient(ocppId: CSOcppId, name: String, password: String) =
        OcppWampClient.newClient(
            Uri.of("ws://localhost:$port/ws"),
            ocppId,
            OCPP_1_6,
            timeoutInMs = 5_000,
            autoReconnect = false,
            headers = listOf(basicAuthorization(ocppId, password))
        ).also { client ->
            client.onAction { _, msg -> WampMessage.CallResult(msg.msgId, """{"answeredBy":"$name"}""") }
            clients += client
        }

    /**
     * Connects the client, then waits for the server to register its connection: the client is open as soon as it
     * reads the 101, which can be before the server registers the connection, so a call sent by the server before
     * the [event] can still go to the connection this one replaces.
     */
    private fun OcppWampClient.connectAndAwait(event: String) {
        connect()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (event !in events) {
            check(System.nanoTime() < deadline) { "no '$event' within 5 s, events: $events" }
            Thread.sleep(5)
        }
    }

    private fun AuthenticationFailure.describe() = "$ocppId $reason $enforcement"

    companion object {
        private const val PASSWORD = "passwordString-1234"
        private const val WRONG_PASSWORD = "wrong-password-1234"
    }
}
