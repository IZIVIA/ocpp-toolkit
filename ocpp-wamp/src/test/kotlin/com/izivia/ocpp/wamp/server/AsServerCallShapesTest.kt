package com.izivia.ocpp.wamp.server

import com.izivia.ocpp.wamp.server.impl.AdmissionExecution
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import strikt.api.expectThat
import strikt.assertions.hasSize
import java.time.Duration

/**
 * The Kotlin calls of [asServer]: this source fails to compile when one of them becomes ambiguous between the
 * signature of the releases before admission and the one taking both the admission and the shutdown timeout.
 */
class AsServerCallShapesTest {

    private val server = OcppWampServer.newServer()
    private val dispatched = AdmissionExecution.Dispatched(4, Duration.ofSeconds(1))
    private val shutdownTimeout = Duration.ofMillis(500)

    @Test
    fun `every call shape resolves`() {
        listOf(
            server.asServer(),
            server.asServer(8000),
            server.asServer(port = 8000),
            server.asServer(admission = dispatched),
            server.asServer(8000, dispatched),
            server.asServer(port = 8000, admission = dispatched),
            server.asServer(shutdownTimeout = shutdownTimeout),
            server.asServer(8000, shutdownTimeout = shutdownTimeout),
            server.asServer(8000, dispatched, shutdownTimeout),
            server.asServer(port = 8000, admission = dispatched, shutdownTimeout = shutdownTimeout),
        ).let { expectThat(it).hasSize(10) }
    }

    @Test
    fun `the shutdown timeout is at least 1 ms`() {
        assertThrows<IllegalArgumentException> { server.asServer(shutdownTimeout = Duration.ZERO) }
    }
}
