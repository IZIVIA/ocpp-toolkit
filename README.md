# OCPP Toolkit

[![OCPP CI](https://github.com/IZIVIA/ocpp-toolkit/actions/workflows/ci.yml/badge.svg)](https://github.com/IZIVIA/ocpp-toolkit/actions/workflows/ci.yml)

This project aim is to provide a Kotlin library to perform OCPP operations.
For more information about OCPP (Open Charge Point Protocol), see https://www.openchargealliance.org/)

## Goal 

The aim is to support:
- both the CSMS and the Charging Station sides
- versions 1.2, 1.5, 1.6 and 2.0.1 of OCPP
- WS/JSON (OCPP-J ; all versions) and SOAP (OCPP-S ; 1.x versions only) flavor for the transport

It can be used:
- to simulate a charging station, eg to test a CSMS
- to simulate a CSMS, eg to test a Charging Station
- to implement a CSMS
- to implement a ChargingStation controller (if the use of Kotlin fit your requirements)

The aim is to be a strict implementation of OCPP protocol, with no business logic: you use it as a library, and you own the business logic.

We also attempt to provide a generic API, trying to make switching between ocpp versions transparent. The design between versions of OCPP being sometimes very different, the generic API may not cover all aspects with high fidelity.

## Requirements

Published APIs use `kotlin.time.Instant` and `kotlin.time.Clock`. Consumers need Kotlin 2.3 or newer to compile code that references these types, and `kotlin-stdlib` 2.3 or newer at runtime.

Consumers using `kotlinx-datetime` 0.7 or newer already get `kotlinx.datetime.Instant` as a typealias to `kotlin.time.Instant`. Consumers on older `kotlinx-datetime` versions must migrate their call sites to `kotlin.time`.

## Timestamp Handling

Outbound timestamps are serialized in a canonical UTC ISO-8601 form and truncated to milliseconds.

Inbound timestamp parsing is intentionally more tolerant for OCPP interoperability. The toolkit accepts canonical `Z` timestamps, full timezone offsets such as `+02:00`, incomplete offsets such as `+02`, and timestamps without timezone information. When a timestamp omits the timezone, it is interpreted as UTC and a warning is logged. This avoids depending on the CSMS JVM default timezone, but a charge point sending local time without a timezone may still produce shifted transaction timestamps.

On the CSMS side over WebSocket, `timestampZoneFallback` chooses that zone per charging station, in its calls and in the results of the calls sent to it. Pass it to `WebsocketServer`, or to `ServerSetting` with the `toolkit` module. Returning `null` refuses these timestamps: the station gets a CallError for its call, and a call sent by the CSMS fails with an exception. Timestamps with `Z` or an offset are never affected, and the resolver is only called when a message holds a timestamp without timezone, at most once per message. The warning then names the charging station and the zone, and is logged once per message, for its first such timestamp. A local time in a daylight saving gap or overlap follows `LocalDateTime.atZone`. The SOAP transport and `OcppJsonParser.parseAnyFromString` still read these timestamps as UTC.

```kotlin
val server = WebsocketServer(
    ocppVersions = setOf(OcppVersion.OCPP_1_6),
    path = "ws",
    timestampZoneFallback = { ocppId -> stationZones[ocppId] ?: ZoneOffset.UTC },
)
```

## Status

Currently the ChargingStation side of versions 1.6 and 2.0.1 are fully supported in OCPP-J flavor - except the security requirements besides support for http basic auth. This includes all the data structures described by the specification, with json serialisation verified against the json schemas provided in the specification.

The CSMS side is available through the `CSMS` entry point, and the SOAP (OCPP-S) flavor is implemented for the 1.x versions. OCPP 1.2 and 1.5 are supported over SOAP, and both also over OCPP-J: the JSON/WebSocket transport is defined independently of message content, and `ocpp1.2` is a registered subprotocol. All four versions are reachable through the generic API.

Support for security requirements like SSL and mutual certificates is under discussion, as it can be achieved using a proxy like Envoy.

### SOAP charge point settings

Over SOAP, the charge point embeds an HTTP server on which the CSMS sends its own requests. Its settings are given through `SoapClientSettings`, on `Settings.soapClient` or on the `ocppXXConnectionToCSMS` factories:

```kotlin
val connection = ApiFactory.ocpp16ConnectionToCSMS(
        chargePointId = chargePointId,
        csmsUrl = "http://csms.example.com/ocpp",
        transportType = TransportEnum.SOAP,
        soapClient = SoapClientSettings(host = "192.168.0.3", port = 8081, path = "/cp"),
        ocppCSCallbacks = OcppCSCallbacks16()
)
```

The embedded server listens on `path` (`/cp` here), and the resulting URL `http://192.168.0.3:8081/cp` is advertised in the WS-Addressing `From` header of every request, as required by OCPP-S: this is how the CSMS addresses the charge point. `host` is mandatory, as a default would let a charge point advertise an address the CSMS cannot reach. `port = 0` binds an ephemeral port, then advertised once connected; the resolved URL is available through `OcppSoapClientTransport.callbackUrl()` when the transport is built directly, as `ApiFactory` does not expose it. Behind a TLS terminator, set `scheme = "https"` and `advertisedPort` to the port the terminator listens on; behind a reverse proxy rewriting the URL, set `advertisedUrl` (e.g. `https://cp.example.com/ocpp/cp`) to advertise the public URL instead of the bound one. Invalid settings (host with a scheme, a port or a delimiter, relative `advertisedUrl`…) are rejected when `SoapClientSettings` is built.

### WebSocket charge point settings

Over WebSocket, the call timeout and the auto-reconnect of the charge point are given through `OcppWampClientSettings`, on `Settings.wampSettings`, on the `ocppXXConnectionToCSMS` factories, or on `WebsocketClient` when the transport is built directly:

```kotlin
val connection = ApiFactory.ocpp16ConnectionToCSMS(
        chargePointId = chargePointId,
        csmsUrl = "ws://csms.example.com/ocpp",
        transportType = TransportEnum.WEBSOCKET,
        ocppCSCallbacks = OcppCSCallbacks16(),
        wampSettings = OcppWampClientSettings(timeoutInMs = 10_000, autoReconnect = true, baseAutoReconnectDelayInMs = 500)
)
```

The defaults are a 30 s timeout and auto-reconnect starting at 250 ms, doubled after each failed attempt. With auto-reconnect, the timeout also bounds the time a call waits for the connection to come back. A non-positive timeout or a negative delay is rejected when `OcppWampClientSettings` is built. These settings are ignored over SOAP.

## Usage of the API

With the API, you can establish a connection to a CSMS with OCPP 1.6 or OCPP 2.0.
Then, you can send requests and get responses from the CSMS. Doing so, you can simulate
a whole transaction process.

### OCPP 1.6 Example

With the API, you can perform instructions one after the other. In those examples, we're doing full transactions.

OCPP 1.6 Charge : 

```kotlin 
//establish a connection to the CSMS
val connection = Ocpp16ConnectionToCSMS(
        chargePointId = chargPointId,
        csmsUrl = csmsUrl,
        transportType = transport,
        ocppCSCallbacks = OcppCSCallbacks16()
)
connection.connect()

//the idTag variable is used to make unique transaction, so, we can use it to stare at who started a transaction for example
val idTag = "321"

//send an authorize request to the CSMS. We are retreiving the response from the CSMS throught the response variable.
val response: AuthorizeResp16 = connection.authorize(RequestMetadata(chargPointId),AuthorizeReq16(idTag = idTag )).response

//We're checking if the Authorization request has been accepted by the CSMS.
if (response.idTagInfo.status == AuthorizationStatus16.Accepted) {

    println("Authorization Accepted")

    //As the Authorization has been accepted, we can start a transaction, but before,
    //we need to change the Status to Preparing
    connection.statusNotification(
        meta = RequestMetadata(chargPointId),
        request = StatusNotificationReq16(
            connectorId = 1,
            errorCode = ChargePointErrorCode16.NoError,
            status = ChargePointStatus16.Preparing
        )
    )

    //We can now start a transaction by sending a StartTransaction request to the CSMS.
    //We can identify this transaction thanks to the idTag parameter
    //This function returns a response generated by the CSMS
    val response: StartTransactionResp16 =
        connection.startTransaction(
            meta = RequestMetadata(chargPointId),
            request = StartTransactionReq16(
                connectorId = 4,
                idTag = idTag,
                meterStart = 0,
                now()
            )
        ).response

    //we are retrieving the transactionId from the reponse of our previous transaction request.
    val transactionId = response.transactionId

    println("TransactionId : $transactionId")

    // As the authorization has been accepted and that we have sent and receive a response for our startTransaction,
    // we can now set the charge status to Charging.
    // In order to do this, we send a statusNotification to the CSMS notifying that the status has changed to Charging
    connection.statusNotification(
        meta = RequestMetadata(chargPointId),
        request = StatusNotificationReq16(
            connectorId = 1,
            errorCode = ChargePointErrorCode16.NoError,
            status = ChargePointStatus16.Charging
        )
    )
}

connection.close()
```

OCPP 1.6 Remote Charge :
```kotlin 
var remoteStartTransactionReq: RemoteStartTransactionReq16? = null

//As previously said, the idTag variable is used to make unique transaction, so, we can use it to stare at who started a transaction for example
val idTag = "Tag2"

//define the callback for the remoteTransactionRequest
//It returns a RemoteTransactionResponse
val ocppCSCallbacks = object : OcppCSCallbacks16() {
    override fun remoteStartTransaction(req: RemoteStartTransactionReq16): RemoteStartTransactionResp16 {
        remoteStartTransactionReq = req
        return RemoteStartTransactionResp16(status = RemoteStartStopStatus16.Accepted)
    }
}

//establish a connection to the CSMS
val connection = Ocpp16ConnectionToCSMS(
        chargePointId = chargPointId,
        csmsUrl = csmsUrl,
        transportType = transport,
        ocppCSCallbacks = ocppCSCallbacks
)
connection.connect()

//defining the timeout delay for receiving a remoteTransactionRequest
val waitUntil = now() + 1.toDuration(DurationUnit.MINUTES)

//We are waiting for the remote start request from the CSMS
while (remoteStartTransactionReq == null && now() < waitUntil) {
    sleep(1000)
}

//We are checking if there was a remoteTransactionRequest sent
if (remoteStartTransactionReq != null) {
    println("${remoteStartTransactionReq?.idTag}")

    //As the Authorization has been accepted, we can start a transaction, but before,
    //we need to change the Status to Preparing
    connection.statusNotification(
        meta = RequestMetadata(chargPointId),
        request = StatusNotificationReq16(
            connectorId = 1,
            errorCode = ChargePointErrorCode16.NoError,
            status = ChargePointStatus16.Preparing
        )
    )

    //We can now start a transaction by sending a StartTransaction request to the CSMS.
    //We can identify this transaction thanks to the idTag parameter
    //This function returns a response generated by the CSMS
    val response: StartTransactionResp16 =
        connection.startTransaction(
            meta = RequestMetadata(chargPointId),
            StartTransactionReq16(
                connectorId = 1,
                idTag = idTag,
                meterStart = 0,
                timestamp = now()
            )
        ).response

    //we are retrieving the transactionId from the reponse of our previous transaction request.
    val transactionId = response.transactionId

    // As the authorization has been accepted and that we have sent and receive a response for our startTransaction,
    // we can now set the charge status to Charging.
    // In order to do this, we send a statusNotification to the CSMS notifying that the status has changed to Charging
    connection.statusNotification(
        meta = RequestMetadata(chargPointId),
        StatusNotificationReq16(
            connectorId = 1,
            errorCode = ChargePointErrorCode16.NoError,
            status = ChargePointStatus16.Charging
        )
    )
}
connection.close()
```

### OCPP 2.0 Example

OCPP 2.0 Charge :
```kotlin 
val connection = Ocpp20ConnectionToCSMS(
        chargePointId = chargPointId,
        csmsUrl = csmsUrl,
        transportType = transport,
        ocppCSCallbacks = OcppCSCallbacks()
)
connection.connect()

val response: AuthorizeResp = connection.authorize(RequestMetadata(chargPointId), AuthorizeReq(IdTokenType(
        idToken = "2233223",
        type = IdTokenEnumType.Central,
))).response

if (response.idTokenInfo.status == AuthorizationStatusEnumType.Accepted) {
    connection.statusNotification(
            meta = RequestMetadata(chargPointId),
            request = StatusNotificationReq(
                    connectorId = 1,
                    connectorStatus = ConnectorStatusEnumType.Occupied,
                    evseId = 1,
                    timestamp = now()
            )
    )

    val response: TransactionEventResp =
            connection.transactionEvent(
                    meta = RequestMetadata(chargPointId),
                    request = TransactionEventReq(
                            eventType = TransactionEventEnumType.Started,
                            timestamp = now(),
                            triggerReason = TriggerReasonEnumType.Authorized,
                            seqNo = 1,
                            transactionInfo = TransactionType(
                                    "1",
                                    ChargingStateEnumType.Charging
                            )
                    )
            ).response

    connection.statusNotification(
        meta = RequestMetadata(chargPointId),
        request = StatusNotificationReq(
                connectorId = 1,
                connectorStatus = ConnectorStatusEnumType.Occupied,
                evseId = 1,
                timestamp = now()
        )
    )
}
connection.close()
```

OCPP 2.0 Remote Charge :
```kotlin 
var remoteStartTransactionReq: RequestStartTransactionReq? = null
val ocppCSCallbacks = object : OcppCSCallbacks() {
    override fun requestStartTransaction(req: RequestStartTransactionReq): RequestStartTransactionResp {
        remoteStartTransactionReq = req
        return RequestStartTransactionResp(RequestStartStopStatusEnumType.Accepted)
    }
}

val connection = Ocpp20ConnectionToCSMS(
        chargePointId = chargPointId,
        csmsUrl = csmsUrl,
        transportType = transport,
        ocppCSCallbacks = ocppCSCallbacks
)
connection.connect()

val waitUntil = now() + 1.toDuration(DurationUnit.MINUTES)

while (remoteStartTransactionReq == null && now() < waitUntil) {
    sleep(100)
}

if (remoteStartTransactionReq != null) {
    println("${remoteStartTransactionReq?.idToken?.idToken}")
    connection.statusNotification(
            meta = RequestMetadata(chargPointId),
            request = StatusNotificationReq(
                    connectorId = 1,
                    connectorStatus = ConnectorStatusEnumType.Occupied,
                    evseId = 1,
                    timestamp = now()
            )
    )

    val response: TransactionEventResp =
            connection.transactionEvent(
                    meta = RequestMetadata(chargPointId),
                    request = TransactionEventReq(
                            eventType = TransactionEventEnumType.Started,
                            timestamp = now(),
                            triggerReason = TriggerReasonEnumType.Authorized,
                            seqNo = 1,
                            transactionInfo = TransactionType(
                                    "1",
                                    ChargingStateEnumType.Charging
                            )
                    )
            ).response

    connection.statusNotification(
            meta = RequestMetadata(chargPointId),
            request = StatusNotificationReq(
                    connectorId = 1,
                    connectorStatus = ConnectorStatusEnumType.Occupied,
                    evseId = 1,
                    timestamp = now()
            )
    )
}
connection.close()
```

### WebSocket endpoint path

A CSMS WebSocket server set with `ServerSetting(path = "ws", …)` accepts a station only at exactly
`/ws/<chargingStationOcppId>`, with the id percent-decoded. A trailing slash (`/ws/CS1/`) and a doubled slash
(`/ws//CS1`) are tolerated. Any other URL is refused with a 4xx response before the upgrade, including an extra
segment (`/ws/CS1/extra`) and a prefix (`/ocpp/ws/CS1`). A reverse proxy that publishes the server under a prefix
must strip it before forwarding.

### Inbound CALL execution

On the CSMS side, the CALLs the stations send run on the executor of `OcppWampServerSettings`, given through
`ServerSetting.wampSettings`. By default it is bounded: up to `maxConcurrentCalls` calls run at once, on daemon threads
named `ocpp-wamp-call-<n>`, and up to `maxQueuedCalls` more wait for a thread. The defaults are
`32 × availableProcessors()` threads, the worker thread count the toolkit gives Undertow, and 1024 queued calls.
Whatever the executor, one station may have at most `maxCallsPerStation` calls running or queued, 4 by default.

```kotlin
ServerSetting(
    port = 8080,
    path = "ws",
    ocppVersion = setOf(OcppVersion.OCPP_1_6),
    transportType = TransportEnum.WEBSOCKET,
    wampSettings = OcppWampServerSettings(
        timeoutInMs = 30_000,
        maxConcurrentCalls = 64,
        maxQueuedCalls = 256,
        maxCallsPerStation = 2
    )
)
```

A CALL arriving when every thread is busy and the queue is full, or when its station already has `maxCallsPerStation`
calls running or queued, is rejected: the station gets one `[4,"<id>","InternalError","Internal error",{}]`, and the
`OcppErrorListener` one `TRANSPORT_ERROR` event with the `INTERNAL_ERROR` code (see
[Observing OCPP errors](#observing-ocpp-errors)). A conforming station has one call in flight at a time: OCPP-J 1.6
§4.1.1 says a station "SHOULD NOT send a CALL message to the other party unless all the CALL messages it sent before
have been responded to or have timed out". The bound per station keeps one station that does not wait for its answers
from taking every thread, while the other stations are still served. It counts the calls by station id,
case-insensitively, over the successive connections of the station: a reconnection does not reset it while the calls
of the previous connection still run. A slot is freed once the answer of its call is sent, so a station that sends its
next CALL as soon as it receives an answer may still find the slot taken for a moment: keep the bound above one. Many
stations sending slow calls can still take every thread of the server-wide bound.

On shutdown, the server waits up to `timeoutInMs` for the accepted calls to be answered, closes the connections, then
stops the threads of its default executor, within two more seconds. When that wait times out, the calls still queued in
the default executor are dropped before the connections are closed: their handlers never run, and the stations get no
answer for them. The calls still running a second after the connections are closed are interrupted. A caller's
executor is left as it is: nothing is dropped from it.

Override `buildCallsExecutor()` to run the calls on an executor of your own. `maxConcurrentCalls` and `maxQueuedCalls`
are then ignored, `maxCallsPerStation` still applies, and the executor is yours to shut down: the server never shuts it down. An override returning
`super.buildCallsExecutor()` as is keeps the default executor, which the server still shuts down.

### WebSocket events

On the CSMS side, `EventsListeners` notifies the WebSocket lifecycle of the charging stations: connection,
reconnection, close, and the Ping and Pong control frames they send.

A station may keep answering control frames while its OCPP application is stuck, so a recent Pong only proves
that the transport is responsive. Keep it apart from the last OCPP message when assessing a station.
The toolkit only reports the frames: recording, persisting and interpreting them is up to the application.

The server sends no Ping by default, so Pongs only arrive when a station sends them unsolicited. Set
`pingIntervalInMs` in `OcppWampServerSettings` to send a Ping on each connection at that interval, and
`pongTimeoutInMs` to bound the silence after a Ping (it defaults to the interval). Any frame the station sends counts
as a sign of life: a Pong, a Ping, or an OCPP message. A connection that receives nothing within the timeout after a
Ping is closed with the status 1001 (Going Away), without waiting for the station's close frame, and the closure is
reported to `onWsCloseHandler` as any other. Each connection has its own timer, stopped when the connection closes,
when a new connection of the station replaces it, and on shutdown, so the timer of a replaced connection never closes
the connection that replaced it. This check is transport liveness, distinct from the OCPP `Heartbeat`: a station
answering Pings may still have a stuck OCPP application, and a station sending Heartbeats keeps its connection open
whether or not it answers Pings.

```kotlin
val server = OcppWampServer.newServer(
    settings = OcppWampServerSettings(pingIntervalInMs = 30_000, pongTimeoutInMs = 10_000)
)
```

```kotlin
import com.izivia.ocpp.CSOcppId
import com.izivia.ocpp.wamp.server.OcppWampServer
import com.izivia.ocpp.wamp.server.impl.EventsListeners
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Instant

val lastPongs = ConcurrentHashMap<CSOcppId, Instant>()

val listeners = EventsListeners(
    onWsPongHandler = { event -> lastPongs[event.ocppId] = event.receivedAt },
    onWsCloseHandler = { ocppId, _ -> lastPongs.remove(ocppId) }
)
val server = OcppWampServer.newServer(listeners = listeners)
```

Control frames are reported only if they arrive on the current connection of the station: frames from a
replaced or closed connection are dropped, and a reported frame is always notified before the reconnection or
close event that ends its connection. `WsControlFrameEvent.wsConnectionId` tells the connections of a station
apart. The handlers run on the WebSocket IO thread and hold up the replacement of the connection, so they must
not block.

The connection, reconnection and close events of a station arrive one at a time, in the order its connections are
registered and removed: the close of a connection is never notified after the connection that follows it, so the
`onWsCloseHandler` above cannot erase the Pongs of a station that has just reconnected. These listeners also run on
the WebSocket IO thread, or on the thread shutting the server down for the closes it notifies, and hold up the
connection and close of their station and the shutdown, so they must not block either.
An exception thrown by the connection or reconnection listener is logged and does not refuse the station: its
connection stays registered and served, and its next connection is notified as a reconnection.
An exception thrown by the close listener is logged and does not stop the close: the station is still removed, and
its next connection is notified as a connection.

With the `toolkit` module, pass the listeners through `Settings.listeners`.

### Refusing a charging station

The CSMS decides which charging stations may connect: through `ChargingStationConfig.acceptConnection`, returned by
`fn`, with the `toolkit` module, and through `OcppWampServerHandler.accept` with `ocpp-wamp`. The same flag also
decides whether the CSMS may send requests to the station.

On WebSocket, a station that no handler accepts fails its handshake with an HTTP 404, as OCPP-J recommends: it never
has a connection, and no connection listener is notified. By default, the check runs on the WebSocket IO thread for
every upgrade request, so `fn` and `accept` must be fast (see [Slow admission callbacks](#slow-admission-callbacks)
otherwise) and must not throw: an exception fails the handshake with an HTTP 500.

With the `toolkit` module, the acceptance is evaluated once per distinct `fn` function instance per handshake: the
actions registered with the same instance share one evaluation, while two different instances, even with the same
code, mean two evaluations. Hoist a single instance to evaluate it once.

Earlier versions completed the handshake of a refused station, then answered each of its calls, BootNotification
included, with a CALLERROR `InternalError` "No action handler found". Such a station now gets a 404 instead. To keep a
station connected while refusing it, accept the connection and answer its BootNotification with `Rejected` or
`Pending`.

### Charging station authentication

Security profiles 1 and 2 authenticate a charging station with HTTP Basic authentication on its WebSocket upgrade
request. A `SecurityProfileAuthorizer` checks it before the handshake, against the secret you expect for each station:

```kotlin
import com.izivia.ocpp.CSOcppId
import com.izivia.ocpp.wamp.server.OcppWampServer
import com.izivia.ocpp.wamp.server.security.Enforcement
import com.izivia.ocpp.wamp.server.security.SecurityProfileAuthorizer
import com.izivia.ocpp.wamp.server.security.StationSecurity
import java.util.concurrent.ConcurrentHashMap

val stations: Map<CSOcppId, StationSecurity> = mapOf(
    // OCPP 2.0.1: the BasicAuthPassword
    "CS201" to StationSecurity.BasicAuthPassword("passwordString-of-CS201"),
    // OCPP 1.6: the AuthorizationKey, in hexadecimal
    "CS16" to StationSecurity.AuthorizationKey("0123456789abcdef0123456789abcdef"),
    // being migrated: a failed check is reported, but the station is still admitted
    "CS16-MIGRATING" to StationSecurity.AuthorizationKey("fedcba9876543210fedcba9876543210", Enforcement.REPORT),
    // legacy station without credentials: nothing is checked
    "CS-LEGACY" to StationSecurity.Unsecured,
)

// the stations still failing their check while being migrated
val stillFailing: MutableSet<CSOcppId> = ConcurrentHashMap.newKeySet()

val authorizer = SecurityProfileAuthorizer(
    securityOf = stations::get,
    onFailure = { failure ->
        when (failure.enforcement) {
            // admitted anyway: the station still has to be configured before it is switched to BLOCK
            Enforcement.REPORT -> stillFailing += failure.ocppId
            // refused with a 401
            Enforcement.BLOCK -> logger.warn("[{}] connection refused: {}", failure.ocppId, failure.reason)
        }
    },
)
val server = OcppWampServer.newServer(authorizer = authorizer)
```

A failed check of a `REPORT` station only reaches `onFailure`: the station is admitted, connects, and is notified to
`EventsListeners` like any other, with nothing telling that its check failed. `failure.enforcement` is what tells a
reported failure (`REPORT`, the station is admitted) from a refusal (`BLOCK`). `onFailure` is called during the
admission, before the WebSocket handshake, so it always comes before the connection event of that attempt: a migrating
station that connects without having been reported passes its check, and its secret can be switched to
`Enforcement.BLOCK`.

- The username must be the station id (A00.FR.204). A station that `securityOf` does not know (`null`) is refused.
  The id is the one decoded from the URL, which `securityOf` receives too: a station connecting to
  `/ocppj/RDAM%20123` sends the username `RDAM 123`. An id holding a `:` cannot authenticate, since the username ends
  at the first `:` (RFC 7617), which is why OCPP-J 2.0.1 keeps it out of the identity.
  `securityOf` and the handlers' `accept` receive the id as sent, but the server registers connections by the
  lowercased id: ids differing only by case are one station, and the newly admitted connection replaces the other.
  Apply the same case rule in both, or a station holding other credentials can connect as `cs01` and take the slot of
  `CS01`, replacing its connection: give the same answer for every case of an id, or refuse ids that differ from a
  known one only by case. For ASCII ids, `String.CASE_INSENSITIVE_ORDER` agrees with that lowercasing: keep the
  secrets in a `TreeMap(String.CASE_INSENSITIVE_ORDER)` for `securityOf`, and the accepted ids in a
  `TreeSet(String.CASE_INSENSITIVE_ORDER)` for `accept`.
- `Enforcement.BLOCK`, the default, refuses a station whose check fails; `REPORT` admits it anyway, which helps while
  a fleet is being configured. An `Unsecured` station is admitted without any check, and nothing is notified.
- `onFailure` receives each failed check, with the station id, the reason (`UNKNOWN_STATION`, `MISSING_CREDENTIALS`,
  `MALFORMED_CREDENTIALS`, `USERNAME_MISMATCH`, `WRONG_PASSWORD`) and the enforcement applied. It never carries the
  credentials. If it throws, the decision is kept, be it an exception or an error such as a `NoClassDefFoundError`:
  only a `VirtualMachineError` propagates.
- The secrets are validated when created: 16 to 40 characters of the OCPP 2.0.1 charset for a `BasicAuthPassword`,
  16 to 20 bytes in hexadecimal for an `AuthorizationKey`. They are never shown by `toString`. Build them when the
  secrets are loaded, as the map above does, so that an invalid secret fails at startup: built inside `securityOf`,
  it would throw on each connection of the station, which is then refused whatever its enforcement, even `REPORT`.
- A secret outside these formats, such as a short password or a non-hexadecimal 1.6 key of an existing fleet,
  cannot be enforced. To migrate such a fleet, give each station the compliant secret it will be configured with,
  with `Enforcement.REPORT`: it is admitted with its old password until it sends the new one. To keep enforcing the
  old secret meanwhile, write your own `ConnectionAuthorizer`.

The password is not encoded the same way in both versions, which the OCPP 2.0.1 specification points out. OCPP 2.0.1
uses a UTF-8 string. The OCPP 1.6 Security Whitepaper advises a random binary `AuthorizationKey`, represented in
hexadecimal, but does not say whether a station sends its bytes or that hexadecimal form: `AuthorizationKey` accepts
both. The rule follows the type of the secret, not the OCPP version the station negotiates.

- A refused station gets an HTTP 401 with a `WWW-Authenticate: Basic` challenge: it is never registered, and no
  connection, reconnection or close event is notified for it.
- The authorizer runs before `OcppWampServerHandler.accept`, so an unknown station without valid credentials gets a
  401 too, not the 404 of a station no handler accepts.
- An authorizer that throws refuses the station, be it an exception or an error such as a `NoClassDefFoundError`;
  only a `VirtualMachineError` propagates. A `securityOf` that throws, for instance on an invalid secret, refuses the
  station the same way. Only the station id and the exception class are logged, never the headers nor the exception
  message.
- By default, `securityOf` and `onFailure` run on the WebSocket IO thread and must not block: keep the secrets in
  memory rather than querying a database on each connection, or see
  [Slow admission callbacks](#slow-admission-callbacks).
- Nothing limits the failed attempts of a station: rate-limit them in front of the server, in a reverse proxy for
  instance.

`SecurityProfileAuthorizer` is a `ConnectionAuthorizer`. For other checks, implement `ConnectionAuthorizer` yourself:
it receives a `ConnectionRequest` holding the station id and the headers of the upgrade request.

With the `toolkit` module, pass the authorizer through `ServerSetting.authorizer`, and with `ocpp-transport-websocket`
through the `WebsocketServer` constructor.

Applications calling `Undertow` or `WsServerConfig` directly: `acceptWebSocketPredicate` is now `admitWebSocket`, which
returns a `WebSocketUpgradeDecision` instead of a `Boolean`, and `null` when the request is not for that endpoint.
A `WsFilter` put in front of `WsServerConfig.handler` must call that handler on the calling thread, synchronously: a
handler called later or on another thread finds no admission, and its connection is closed with status 1011 and
registers nothing, where earlier versions accepted it. The filter may call the consumer of the response later, but
that consumer must subscribe before the station can send: the frames and the close received before are lost.

`CSMSSettings` now refuses two WebSocket `ServerSetting` sharing a path on the same port: only the first one would admit
the stations, and the authorizer of the second would be ignored. The new `authorizer` parameter of `ServerSetting`,
`WebsocketServer` and `UndertowOcppWampServer` keeps source compatibility, but code compiled against an earlier version
must be recompiled: their constructors, and the `copy` and `componentN` functions of `ServerSetting`, change.

### Slow admission callbacks

The admission of a WebSocket station, that is its authorizer (`securityOf` and `onFailure` included) and the
`fn`/`accept` check, runs by default on the Undertow IO thread that received the upgrade request
(`AdmissionExecution.Inline`). While it runs, every other connection served by that thread waits, HTTP requests and
WebSocket frames included.

The recommended way to stay fast is to keep the admission data (the secrets, the accepted station ids) cached in
memory on the application side, refreshed in the background, and to stay `Inline`. When a callback has to block, on a
database for instance, run the admission off the IO thread with `AdmissionExecution.Dispatched`:

```kotlin
import com.izivia.ocpp.integration.model.CSMSSettings
import com.izivia.ocpp.wamp.server.impl.AdmissionExecution
import java.time.Duration

val settings = CSMSSettings(
    servers = servers,
    admission = AdmissionExecution.Dispatched(maxConcurrent = 16, timeout = Duration.ofSeconds(5)),
)
```

With `ocpp-wamp`, pass it to `OcppWampServer.asServer(port, admission)`. With `toolkit`, pass it to `CSMS` as its
`admission` parameter, or set it in `CSMSSettings` as above.

- The admission runs on Undertow's worker pool, or on the `executor` given to `Dispatched`.
- The mode applies to the server of every port, but each port has its own server, hence its own `maxConcurrent`
  bound. SOAP ignores it.
- A handshake arriving when `maxConcurrent` admissions are running, one whose submission the executor rejects, and one
  whose admission has not decided within `timeout` get an HTTP 503 with `Retry-After: 5`. An admission that had
  already started when its timeout fired runs to its end and its decision is dropped: the station is neither upgraded
  nor notified. One that had not started yet is skipped. The 401, 404 and 500 of a refused station are unchanged.
- `timeout` must be at least 1 ms, the precision of Undertow's timers, or `Dispatched` throws an
  `IllegalArgumentException`; a timeout longer than about 73 years is treated as 73 years.
- An admission keeps its slot until its callbacks return, not until its timeout. A callback that hangs keeps its slot,
  so once all slots are taken every handshake gets the 503; with Undertow's worker pool it also keeps the server's
  `stop()` waiting. Give the authorizer's own I/O, such as a database query, a timeout of its own.
- The toolkit never shuts down an executor you pass: you own it. It must run or reject (with a
  `RejectedExecutionException`) every task: a policy that silently discards a task never gives its slot back. Any
  other `Exception` thrown by its `execute` is treated as a rejection (503 with `Retry-After: 5`); an `Error` is not
  caught. Without an executor, nothing is created.
- Once the HTTP server is stopping, no handshake is upgraded any more: one whose admission accepts the station gets an
  HTTP 503 without `Retry-After`. `CSMS.stop()` first drains its transports, then stops the HTTP servers, so this
  starts with the second step. An admission deciding during the drain still completes its handshake (101), and the
  transport, already shutting down, closes the WebSocket at once (close code 1000), with no connect nor close event.
  `Inline` behaves the same during the drain.

`CSMSSettings` and `CSMS` keep their earlier constructors for compiled code, but code calling the `copy` function of
`CSMSSettings` must be recompiled: its signature changes with the new parameter.

## Observing OCPP errors

The toolkit handles some failures on its own: it logs them and, over WebSocket, answers with a `CALLERROR`. To report
them to your monitoring system, give an `OcppErrorListener` to `ServerSetting` on a CSMS, or to `Settings` on a
charging station. It is optional, works the same over WebSocket and SOAP, and depends on no monitoring provider.

```kotlin
val errorListener = OcppErrorListener { event ->
    when (event.category) {
        OcppErrorCategory.UNHANDLED_ACTION ->
            metrics.incrementUnhandledAction(event.ocppVersion)

        // later versions may add categories
        else ->
            Sentry.captureException(event.cause ?: IllegalStateException("OCPP failure: $event"))
    }
}

val csms = ApiFactory.csmsOcppServer(
    csmsSettings = CSMSSettings(
        listOf(
            ServerSetting(
                port = 8080,
                path = "ws",
                ocppVersion = setOf(OcppVersion.OCPP_1_6),
                transportType = TransportEnum.WEBSOCKET,
                errorListener = errorListener
            )
        )
    ),
    csmsApiCallbacks = listOf(csmsCallbacks),
    fn = { ChargingStationConfig(acceptConnection = true, soapUrl = null) }
)
```

On a charging station, the listener observes the calls of the CSMS:

```kotlin
val csmsApi = ApiFactory.getCSMSApi(
    settings = Settings(
        ocppVersion = OcppVersion.OCPP_1_6,
        transportType = TransportEnum.WEBSOCKET,
        errorListener = errorListener
    ),
    ocppId = "chargingStation1",
    csApi = csApi
)
```

The `ocppNNConnectionToCSMS` builders take an `errorListener` parameter as well. On a charging station, `ocppId` is the
station's own id.

| Category           | Reported when                                                                                       |
|--------------------|-----------------------------------------------------------------------------------------------------|
| `UNHANDLED_ACTION` | an incoming message has no registered handler                                                       |
| `PROTOCOL_ERROR`   | an incoming message or payload cannot be parsed, or a response cannot be serialized                 |
| `HANDLER_ERROR`    | a registered handler throws, an `Error` included                                                    |
| `TRANSPORT_ERROR`  | the transport fails while processing a message, for instance when the calls executor does not run a call |

Over WebSocket, a call whose handler throws, whose response cannot be serialized, or that the calls executor does not
run is answered with `[4,"<messageId>","InternalError","Internal error",{}]`, so that the charging station does not wait
for its timeout before its next call. The answer never carries the exception: the listener receives it as `cause`. A
response that fails while being sent is not answered again.

Each failure produces one event. Only `category` is always set: a message that cannot be parsed has no `messageId` nor
`action`, for instance. A network failure is not an event: a charging station that disconnects, even while a response
is being sent to it, is already reported to `onWsCloseHandler`.

- The listener only observes: the answer to the peer is the same with and without it, and anything it throws is logged
  and ignored.
- It is called concurrently, possibly on the server's I/O thread, and must not block: a blocked call delays every
  charging station served by that thread. On a charging station, it runs before the answer to the CSMS is sent: a
  blocked call delays that answer, and the client's call timeout does not interrupt it. Hand the event off to your own
  executor.
- On a CSMS, `ocppId` and `action` come from the charging station and are not validated. Bound them before using them
  as a metric dimension, and do not trust them as an identity. On a charging station, `action` is not validated either:
  over SOAP, anyone who reaches its callback port can send it, and every POST that no handler answers produces an event.
- An event never carries a message payload, but the message of `cause` may quote a fragment of it. Sanitize it before
  sending it to a third party.

Failures that already reach your code as an exception, such as a failing `sendMessage`, are not reported. Neither are
the failures an adapter of the generic API turns into a result, nor the slow handlers of a charging station: its
WebSocket client does not time them out.

## Logging

The toolkit logs through SLF4J. Its regular loggers emit metadata only, at every level: the charging station id, the
message id, the action, the frame type and length. A charging station controls its id, its message ids, its actions and
its close reasons, so they are escaped and bounded. An exception is logged by its class and stack trace, without its
message nor the messages of its causes, which may quote a payload, an id tag or a credential. The exceptions the
toolkit builds do not quote payloads either: a call is named by its message id and action, and the server URI of a
client loses its credentials and query string. Only `OcppCallErrorException` differs: its message is the error details
of the peer's `CALLERROR`, so do not log it as is.

Raw OCPP frames, payloads included, go to one logger only, `com.izivia.ocpp.wamp.frames`, at `TRACE`, as `[IN]` and
`[OUT]` lines. It is off by default: logback without any configuration logs at `DEBUG`, and so does a root logger set
to `DEBUG`, which both leave `TRACE` out, so there is nothing to pin in production. Turn it on for a diagnosis only,
by setting that logger to `TRACE` in your `logback.xml`, knowing that the frames then logged hold id tags and any
credential a payload carries:

```xml
<logger name="com.izivia.ocpp.wamp.frames" level="TRACE"/>
```

It inherits its level, so any ancestor logger set to `TRACE` turns it on too: `com.izivia.ocpp.wamp`,
`com.izivia.ocpp` or the root.

The `cause` given to an `OcppErrorListener` is the original exception, message included: sanitize it before reporting
it to an external system such as Sentry or a metrics backend (see [Observing OCPP errors](#observing-ocpp-errors)).
`com.izivia.ocpp.utils.redactedForLog()`, which the toolkit's own logs use, gives a copy of it that keeps the classes
and stack traces of its chain without any message.

## Code Organisation

The main entry point is in the module `toolkit`, which provides access to all the apis and all ocpp versions.

For each version of ocpp supported, you will find:
- a `-core` module which provided all the data structures and operations declaration.
- a `-api-adapter` module which is used as an adapter between that version of ocpp and the generic api

Plus, you will find:
- `generic-api`, which is an ocpp independent api which can be used to switch between ocpp versions without changing your code
- `ocpp-transport`, which defines an interface for different transport of operations, with the modules `-websocket` and `-soap` for implementations
- `operation-information`, used to described operations in whatever version of apis
- `utils`, used to ease some common needs between apis
- `ocpp-wamp`, a client & server implementation of the WAMP-like RPC-over-websocket system defined in the OCPP-J protcols

## Changelog

Notable changes of each release are listed in [CHANGELOG.md](CHANGELOG.md), following
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/). A pull request that changes the
behaviour or the API of a published module adds its entry under `[Unreleased]`, and marks a
change that breaks consumers with **BREAKING**. The GitHub release of an `R-x.y.z` tag takes its
notes from the matching `## [x.y.z]` section of `CHANGELOG.md`, and publication stops if that
section is missing.

When a release run fails:

- The workflow and the `CHANGELOG.md` of the tagged commit are the ones used.
- If the check fails, nothing was published: add the section, then delete and push the tag again.
- If only the `release` job fails, "Re-run failed jobs" retries it without publishing again.
- Release notes can be corrected afterwards with `gh release edit <tag> --notes-file <file>`.

Releases published before this workflow existed are backfilled from `CHANGELOG.md` with
`GH_REPO=IZIVIA/ocpp-toolkit sh scripts/backfill-releases.sh`, which prints what it would do,
then the same command with `--apply`. Missing releases are created without taking "Latest",
empty or generated notes are replaced, and hand-written ones are kept.
