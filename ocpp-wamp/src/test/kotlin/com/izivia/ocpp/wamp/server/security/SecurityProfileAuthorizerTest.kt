package com.izivia.ocpp.wamp.server.security

import com.izivia.ocpp.CSOcppId
import com.izivia.ocpp.OcppVersion.OCPP_1_6
import com.izivia.ocpp.wamp.Handshake
import com.izivia.ocpp.wamp.basicAuthorization
import com.izivia.ocpp.wamp.getFreePort
import com.izivia.ocpp.wamp.handshake
import com.izivia.ocpp.wamp.messages.WampMessage
import com.izivia.ocpp.wamp.messages.WampMessageMeta
import com.izivia.ocpp.wamp.server.ConnectionRequest
import com.izivia.ocpp.wamp.server.OcppWampServer
import com.izivia.ocpp.wamp.server.OcppWampServerHandler
import com.izivia.ocpp.wamp.server.asServer
import com.izivia.ocpp.wamp.server.impl.EventsListeners
import com.izivia.ocpp.wamp.server.security.AuthenticationFailure.Reason
import com.izivia.ocpp.wamp.server.security.AuthenticationFailure.Reason.MALFORMED_CREDENTIALS
import com.izivia.ocpp.wamp.server.security.AuthenticationFailure.Reason.MISSING_CREDENTIALS
import com.izivia.ocpp.wamp.server.security.AuthenticationFailure.Reason.UNKNOWN_STATION
import com.izivia.ocpp.wamp.server.security.AuthenticationFailure.Reason.USERNAME_MISMATCH
import com.izivia.ocpp.wamp.server.security.AuthenticationFailure.Reason.WRONG_PASSWORD
import com.izivia.ocpp.wamp.server.security.Enforcement.BLOCK
import com.izivia.ocpp.wamp.server.security.Enforcement.REPORT
import com.izivia.ocpp.wamp.server.security.StationSecurity.AuthorizationKey
import com.izivia.ocpp.wamp.server.security.StationSecurity.BasicAuthPassword
import com.izivia.ocpp.wamp.server.security.StationSecurity.Unsecured
import org.junit.jupiter.api.Test
import strikt.api.expect
import strikt.api.expectThat
import strikt.api.expectThrows
import strikt.assertions.contains
import strikt.assertions.isA
import strikt.assertions.isEmpty
import strikt.assertions.isEqualTo
import strikt.assertions.isFailure
import strikt.assertions.isFalse
import strikt.assertions.isTrue
import strikt.assertions.succeeded
import java.util.Base64
import java.util.TreeMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

class SecurityProfileAuthorizerTest {
    private val failures = CopyOnWriteArrayList<AuthenticationFailure>()

    // case-insensitive, as the README advises: the server passes the lowercased id, these unit tests the id as written
    private val stations = TreeMap<CSOcppId, StationSecurity>(String.CASE_INSENSITIVE_ORDER).apply {
        put("CS201", BasicAuthPassword(PASSWORD))
        put("CS16", AuthorizationKey(AUTHORIZATION_KEY))
    }

    private val authorizer = SecurityProfileAuthorizer(stations::get) { failures += it }

    @Test
    fun `OCPP 2_0_1 station with the right password is admitted`() {
        expect {
            that(authorizer.authorize(request("CS201", basicAuthorization("CS201", PASSWORD)))).isTrue()
            that(failures).isEmpty()
        }
    }

    @Test
    fun `OCPP 2_0_1 station with a wrong password is refused`() {
        expectRefused(request("CS201", basicAuthorization("CS201", "wrong-password-1234")), "CS201", WRONG_PASSWORD)
    }

    @Test
    fun `OCPP 2_0_1 password holding a colon is split at the first one`() {
        val password = "user:pass:word-1234"
        stations["CS201"] = BasicAuthPassword(password)

        expectThat(authorizer.authorize(request("CS201", basicAuthorization("CS201", password)))).isTrue()
    }

    @Test
    fun `OCPP 1_6 station sending the bytes of its authorization key is admitted`() {
        expect {
            that(authorizer.authorize(request("CS16", basicAuthorization("CS16", AUTHORIZATION_KEY.hexToByteArray())))).isTrue()
            that(failures).isEmpty()
        }
    }

    @Test
    fun `OCPP 1_6 station sending the hexadecimal form of its authorization key is admitted`() {
        expect {
            that(authorizer.authorize(request("CS16", basicAuthorization("CS16", AUTHORIZATION_KEY)))).isTrue()
            that(failures).isEmpty()
        }
    }

    @Test
    fun `OCPP 1_6 station sending a wrong authorization key is refused`() {
        val wrong = "00" + AUTHORIZATION_KEY.drop(2)

        expectRefused(request("CS16", basicAuthorization("CS16", wrong.hexToByteArray())), "CS16", WRONG_PASSWORD)
    }

    @Test
    fun `the rule comes from the secret, so an authorization key is not accepted as a 2_0_1 password`() {
        stations["CS201"] = BasicAuthPassword(AUTHORIZATION_KEY)

        expectRefused(
            request("CS201", basicAuthorization("CS201", AUTHORIZATION_KEY.hexToByteArray())),
            "CS201",
            WRONG_PASSWORD
        )
    }

    @Test
    fun `username differing from the station id only by case is accepted`() {
        expect {
            that(authorizer.authorize(request("cs201", basicAuthorization("CS201", PASSWORD)))).isTrue()
            that(authorizer.authorize(request("CS201", basicAuthorization("cs201", PASSWORD)))).isTrue()
            that(failures).isEmpty()
        }
    }

    @Test
    fun `username matching the station id only by uppercase folding is refused, as the canonical id is the lowercase one`() {
        // 'ſ' (U+017F) uppercases to 'S', but its lowercase is itself: "cſ201" is not the station "cs201"
        expectRefused(request("CS201", basicAuthorization("Cſ201", PASSWORD)), "CS201", USERNAME_MISMATCH)
    }

    @Test
    fun `station authenticating with another station id is refused`() {
        expectRefused(request("CS201", basicAuthorization("CS16", PASSWORD)), "CS201", USERNAME_MISMATCH)
    }

    @Test
    fun `station without an authorization header is refused`() {
        expectRefused(request("CS201"), "CS201", MISSING_CREDENTIALS)
    }

    @Test
    fun `station using another scheme than basic is refused`() {
        expectRefused(request("CS201", "Authorization" to "Bearer $PASSWORD"), "CS201", MISSING_CREDENTIALS)
    }

    @Test
    fun `station sending the basic scheme without credentials is refused`() {
        expectRefused(request("CS201", "Authorization" to "Basic"), "CS201", MISSING_CREDENTIALS)
    }

    @Test
    fun `only the first authorization header is checked`() {
        val right = basicAuthorization("CS201", PASSWORD)
        val wrong = basicAuthorization("CS201", "wrong-password-1234")

        expect {
            that(authorizer.authorize(request("CS201", right, wrong))).isTrue()
            that(failures).isEmpty()
        }
        expectRefused(request("CS201", wrong, right), "CS201", WRONG_PASSWORD)
    }

    @Test
    fun `station sending credentials that are not base64 is refused`() {
        expectRefused(request("CS201", "Authorization" to "Basic not*base64"), "CS201", MALFORMED_CREDENTIALS)
    }

    @Test
    fun `station sending credentials without a colon is refused`() {
        val credentials = Base64.getEncoder().encodeToString("CS201$PASSWORD".toByteArray())

        expectRefused(request("CS201", "Authorization" to "Basic $credentials"), "CS201", MALFORMED_CREDENTIALS)
    }

    @Test
    fun `unknown station is refused`() {
        expectRefused(request("UNKNOWN", basicAuthorization("UNKNOWN", PASSWORD)), "UNKNOWN", UNKNOWN_STATION)
    }

    @Test
    fun `unsecured station is admitted without credentials nor notification`() {
        stations["LEGACY"] = Unsecured

        expect {
            that(authorizer.authorize(request("LEGACY"))).isTrue()
            that(authorizer.authorize(request("LEGACY", basicAuthorization("LEGACY", "wrong-password-1234")))).isTrue()
            that(failures).isEmpty()
        }
    }

    @Test
    fun `station with enforcement report is admitted despite a wrong password, and the failure notified`() {
        stations["MIGRATING"] = AuthorizationKey(AUTHORIZATION_KEY, REPORT)

        expect {
            that(authorizer.authorize(request("MIGRATING", basicAuthorization("MIGRATING", "wrong")))).isTrue()
            that(failures.map { it.describe() }).isEqualTo(listOf("MIGRATING WRONG_PASSWORD REPORT"))
        }
    }

    @Test
    fun `station with enforcement report and the right password is admitted without notification`() {
        stations["MIGRATING"] = BasicAuthPassword(PASSWORD, REPORT)

        expect {
            that(authorizer.authorize(request("MIGRATING", basicAuthorization("MIGRATING", PASSWORD)))).isTrue()
            that(failures).isEmpty()
        }
    }

    @Test
    fun `station with enforcement block is refused on a wrong password, and the failure notified`() {
        stations["STRICT"] = BasicAuthPassword(PASSWORD, BLOCK)

        expectRefused(request("STRICT", basicAuthorization("STRICT", "wrong-password-1234")), "STRICT", WRONG_PASSWORD)
    }

    @Test
    fun `failure listener that throws keeps the decision`() {
        stations["MIGRATING"] = BasicAuthPassword(PASSWORD, REPORT)
        val throwing = SecurityProfileAuthorizer(stations::get) { error("listener down") }

        expect {
            that(throwing.authorize(request("CS201", basicAuthorization("CS201", "wrong-password-1234")))).isFalse()
            that(throwing.authorize(request("MIGRATING", basicAuthorization("MIGRATING", "wrong")))).isTrue()
            that(throwing.authorize(request("UNKNOWN"))).isFalse()
        }
    }

    @Test
    fun `failure listener failing with an error keeps the decision, but a fatal error propagates`() {
        stations["MIGRATING"] = BasicAuthPassword(PASSWORD, REPORT)
        val erroring = SecurityProfileAuthorizer(stations::get) { throw NoClassDefFoundError("com/example/Metrics") }
        val fatal = SecurityProfileAuthorizer(stations::get) { throw OutOfMemoryError("simulated") }

        expect {
            that(erroring.authorize(request("CS201", basicAuthorization("CS201", "wrong-password-1234")))).isFalse()
            that(erroring.authorize(request("MIGRATING", basicAuthorization("MIGRATING", "wrong")))).isTrue()
            catching { fatal.authorize(request("UNKNOWN")) }.isFailure().isA<OutOfMemoryError>()
        }
    }

    @Test
    fun `credentials are parsed before the station is looked up, so that an unknown one is not answered sooner`() {
        val steps = CopyOnWriteArrayList<String>()
        val recording = SecurityProfileAuthorizer({ id -> steps += "lookup"; stations[id] })
        val headers = object : AbstractList<Pair<String, String>>() {
            val header = basicAuthorization("UNKNOWN", PASSWORD)
            override val size get() = 1
            override fun get(index: Int) = header.also { steps += "headers" }
        }

        expect {
            that(recording.authorize(ConnectionRequest("UNKNOWN", headers))).isFalse()
            that(steps.toList()).isEqualTo(listOf("headers", "lookup"))
        }
    }

    @Test
    fun `unknown station is refused as unknown, whatever its credentials`() {
        expect {
            that(authorizer.authorize(request("UNKNOWN"))).isFalse()
            that(authorizer.authorize(request("UNKNOWN", "Authorization" to "Basic not*base64"))).isFalse()
            that(authorizer.authorize(request("UNKNOWN", basicAuthorization("CS201", PASSWORD)))).isFalse()
            that(failures.map { it.describe() }).isEqualTo(List(3) { "UNKNOWN UNKNOWN_STATION BLOCK" })
        }
    }

    @Test
    fun `station security lookup that throws propagates`() {
        val throwing = SecurityProfileAuthorizer({ BasicAuthPassword("short") })

        expectThrows<IllegalArgumentException> { throwing.authorize(request("CS201", basicAuthorization("CS201", PASSWORD))) }
    }

    @Test
    fun `basic auth password must be 16 to 40 characters of the OCPP 2_0_1 charset`() {
        expect {
            catching { BasicAuthPassword("a".repeat(15)) }.isFailure().isA<IllegalArgumentException>()
            catching { BasicAuthPassword("a".repeat(41)) }.isFailure().isA<IllegalArgumentException>()
            catching { BasicAuthPassword("password with space") }.isFailure().isA<IllegalArgumentException>()
            catching { BasicAuthPassword("pässwordString-1234") }.isFailure().isA<IllegalArgumentException>()
            catching { BasicAuthPassword("a".repeat(16)) }.succeeded()
            catching { BasicAuthPassword("a".repeat(40)) }.succeeded()
            catching { BasicAuthPassword("aZ09*-_=:+|@.aaaa") }.succeeded()
        }
    }

    @Test
    fun `authorization key must be 16 to 20 bytes in hexadecimal`() {
        expect {
            catching { AuthorizationKey("ab".repeat(15)) }.isFailure().isA<IllegalArgumentException>()
            catching { AuthorizationKey("ab".repeat(21)) }.isFailure().isA<IllegalArgumentException>()
            catching { AuthorizationKey("zz".repeat(16)) }.isFailure().isA<IllegalArgumentException>()
            catching { AuthorizationKey("a".repeat(33)) }.isFailure().isA<IllegalArgumentException>()
            catching { AuthorizationKey("ab".repeat(16)) }.succeeded()
            catching { AuthorizationKey("AB".repeat(20)) }.succeeded()
        }
    }

    @Test
    fun `station securities do not show their secret when printed`() {
        expect {
            that(BasicAuthPassword(PASSWORD).toString())
                .isEqualTo("BasicAuthPassword(enforcement=BLOCK)")
            that(AuthorizationKey(AUTHORIZATION_KEY, REPORT).toString())
                .isEqualTo("AuthorizationKey(enforcement=REPORT)")
        }
    }

    @Test
    fun `server answers 401 to a wrong password and connects the right one`() {
        withServer { port ->
            expect {
                that(handshake(port, "CS16", basicAuthorization("CS16", "wrong")))
                    .isEqualTo(Handshake(401, """Basic realm="OCPP""""))
                that(handshake(port, "CS16", basicAuthorization("CS16", AUTHORIZATION_KEY.hexToByteArray())).status)
                    .isEqualTo(101)
                that(failures.map { it.describe() }).contains("cs16 WRONG_PASSWORD BLOCK")
            }
        }
    }

    @Test
    fun `server connects a station with enforcement report despite a wrong password, after notifying the failure`() {
        stations["MIGRATING"] = BasicAuthPassword(PASSWORD, REPORT)
        val events = CopyOnWriteArrayList<String>()
        val connected = CompletableFuture<Unit>()
        val listeners = EventsListeners(onWsConnectHandler = { id, _ ->
            events += "connect $id"
            connected.complete(Unit)
        })

        withServer(listeners) { port ->
            val handshake = handshake(port, "MIGRATING", basicAuthorization("MIGRATING", "wrong-password-1234"))
            connected.get(5, TimeUnit.SECONDS)

            expect {
                that(handshake.status).isEqualTo(101)
                that(failures.map { it.describe() }).isEqualTo(listOf("migrating WRONG_PASSWORD REPORT"))
                that(events.toList()).isEqualTo(listOf("connect MIGRATING"))
            }
        }
    }

    @Test
    fun `station whose id is percent-encoded in its URL authenticates with the decoded id`() {
        // the example of OCPP-J 2.0.1 section 3.1.1: the identity "RDAM 123" connects to /ocppj/RDAM%20123
        stations["RDAM 123"] = BasicAuthPassword(PASSWORD)

        withServer { port ->
            expect {
                that(handshake(port, "RDAM%20123", basicAuthorization("RDAM 123", PASSWORD)).status).isEqualTo(101)
                that(failures).isEmpty()
            }
        }
    }

    @Test
    fun `station id holding a colon cannot authenticate, the username ending at the first colon`() {
        stations["CS:1"] = BasicAuthPassword(PASSWORD)

        expectRefused(request("CS:1", basicAuthorization("CS:1", PASSWORD)), "CS:1", USERNAME_MISMATCH)
    }

    private fun withServer(listeners: EventsListeners = EventsListeners(), block: (port: Int) -> Unit) {
        val port = getFreePort()
        val server = OcppWampServer.newServer(setOf(OCPP_1_6), listeners = listeners, authorizer = authorizer)
            .let { wamp ->
                wamp.register(object : OcppWampServerHandler {
                    override fun accept(ocppId: CSOcppId) = true
                    override fun onAction(meta: WampMessageMeta, msg: WampMessage): WampMessage? = null
                })
                wamp.asServer(port).start()
            }
        try {
            block(port)
        } finally {
            server.stop()
        }
    }

    private fun expectRefused(request: ConnectionRequest, ocppId: CSOcppId, reason: Reason) {
        expect {
            that(authorizer.authorize(request)).isFalse()
            that(failures.map { it.describe() }).isEqualTo(listOf("$ocppId $reason BLOCK"))
        }
    }

    private fun AuthenticationFailure.describe() = "$ocppId $reason $enforcement"

    private fun request(ocppId: CSOcppId, vararg headers: Pair<String, String>) =
        ConnectionRequest(ocppId, headers.toList())

    companion object {
        private const val PASSWORD = "passwordString-1234"

        // 16 bytes holding a ':' (3a) and a sequence that is not valid UTF-8 (c3 28)
        private const val AUTHORIZATION_KEY = "ff3ac3280102030405060708090a0b0c"
    }
}
