package com.izivia.ocpp.wamp

import com.izivia.ocpp.CSOcppId
import com.izivia.ocpp.OcppVersion.OCPP_1_6
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.net.Socket

/** An OCPP 1.6 upgrade request written by hand, so that the connection stays open whatever the answer. */
fun upgradeRequest(port: Int, ocppId: CSOcppId) = listOf(
    "GET /ws/$ocppId HTTP/1.1",
    "Host: localhost:$port",
    "Upgrade: websocket",
    "Connection: Upgrade",
    "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==",
    "Sec-WebSocket-Version: 13",
    "Sec-WebSocket-Protocol: ${OCPP_1_6.subprotocol}",
).joinToString("\r\n", postfix = "\r\n\r\n")

/**
 * A station on a raw socket that upgrades by hand, then only reads the frames the server sends: it never answers a
 * Ping, where the JDK client answers every one on its own.
 */
class RawWebSocketStation(port: Int, ocppId: CSOcppId) : AutoCloseable {
    private val socket = Socket("localhost", port).apply { soTimeout = 5_000 }
    private val input = DataInputStream(socket.getInputStream())

    /** The status line of the upgrade response. */
    val status: String

    init {
        socket.getOutputStream().write(upgradeRequest(port, ocppId).toByteArray())
        status = readResponseHead().lineSequence().first()
    }

    /** Reads the next frame the server sends, server frames being unmasked. */
    fun readFrame(): Frame {
        val opcode = input.readUnsignedByte() and 0x0F
        val length = when (val shortLength = input.readUnsignedByte() and 0x7F) {
            126 -> input.readUnsignedShort().toLong()
            127 -> input.readLong()
            else -> shortLength.toLong()
        }
        return Frame(opcode, ByteArray(length.toInt()).also { input.readFully(it) })
    }

    override fun close() = socket.close()

    // byte by byte, so that no frame following the head is read ahead into a buffer
    private fun readResponseHead(): String {
        val head = ByteArrayOutputStream()
        while (!head.toString(Charsets.ISO_8859_1).endsWith("\r\n\r\n")) {
            head.write(input.readUnsignedByte())
        }
        return head.toString(Charsets.ISO_8859_1)
    }

    class Frame(val opcode: Int, val payload: ByteArray) {
        /** The status code of a close frame. */
        val closeCode: Int get() = ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)

        companion object {
            const val CLOSE = 0x8
            const val PING = 0x9
        }
    }
}
