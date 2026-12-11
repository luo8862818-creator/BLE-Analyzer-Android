package com.example.vs_sc

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/** Loopback MQTT peer that gives tests explicit control over CONNACK and connection loss. */
internal class MqttTestBroker : AutoCloseable {
    private val listener = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
    val address = "127.0.0.1:${listener.localPort}"

    suspend fun accept(timeout: Int = 5_000): Peer = withContext(Dispatchers.IO) {
        listener.soTimeout = timeout
        Peer(listener.accept().apply { soTimeout = 5_000 })
    }

    override fun close() = listener.close()

    class Peer(private val socket: Socket) : AutoCloseable {
        private val input = DataInputStream(socket.getInputStream())

        suspend fun readPacket(timeout: Int = 5_000): Pair<Int, ByteArray> = withContext(Dispatchers.IO) {
            val previousTimeout = socket.soTimeout
            socket.soTimeout = timeout
            try {
                val header = input.readUnsignedByte()
                var remaining = 0
                for (shift in 0..21 step 7) {
                    val byte = input.readUnsignedByte()
                    remaining += (byte and 127) shl shift
                    if (byte < 128) return@withContext header to ByteArray(remaining).also(input::readFully)
                }
                error("Invalid MQTT remaining length")
            } finally {
                socket.soTimeout = previousTimeout
            }
        }

        suspend fun connect(accept: Boolean = true, code: Int = 0) {
            val (header, body) = readPacket()
            assertEquals(0x10, header)
            val data = DataInputStream(body.inputStream())
            assertEquals("MQTT", data.readUTF())
            assertEquals(4, data.readUnsignedByte())
            assertEquals(2, data.readUnsignedByte() and 2) // Clean session.
            assertEquals(30, data.readUnsignedShort())
            check(data.readUTF().startsWith("ble-android-"))
            if (accept) connack(code)
        }

        suspend fun connack(code: Int = 0) = withContext(Dispatchers.IO) {
            socket.getOutputStream().apply {
                write(byteArrayOf(0x20, 0x02, 0x00, code.toByte()))
                flush()
            }
        }

        suspend fun readApplicationPacket(): Pair<Int, ByteArray> {
            while (true) {
                val packet = readPacket()
                if (packet.first != 0xC0) return packet
                assertEquals(0, packet.second.size)
                withContext(Dispatchers.IO) {
                    socket.getOutputStream().apply {
                        write(byteArrayOf(0xD0.toByte(), 0))
                        flush()
                    }
                }
            }
        }

        override fun close() = socket.close()
    }
}
