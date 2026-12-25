/*
 * Copyright (C) 2026 Brian Zhu
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package se.lublin.humla.net

import com.google.protobuf.MessageLite
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import se.lublin.humla.client.ClientError
import se.lublin.humla.protobuf.Mumble
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** The framed socket over plain loopback TCP: queueing, framing, and failure. */
class ConnectionTest {
    private val listener = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
    private val client = Socket(listener.inetAddress, listener.localPort)
    private val server = listener.accept()
    private val connection = Connection(client, "voice.example.org", listener.localPort)

    /** Every sink callback, in arrival order. */
    private val received = LinkedBlockingQueue<Any>()
    private val sink = object : Wire.Sink {
        override fun onMessage(type: HumlaTCPMessageType, message: MessageLite) {
            received.add(type to message)
        }

        override fun onTunnel(packet: ByteArray) {
            received.add(packet)
        }

        override fun onFailed(error: ClientError) {
            received.add(error)
        }
    }

    @After fun tearDown() {
        connection.close()
        server.close()
        listener.close()
    }

    private fun next(): Any = received.poll(5, TimeUnit.SECONDS) ?: error("no callback")

    @Test fun addressIsTheNumericPeer() {
        assertEquals(listener.inetAddress.hostAddress, connection.address)
    }

    @Test fun sendsFramesInOrder() {
        connection.start(sink)
        val ping = Mumble.Ping.newBuilder().setTimestamp(42).build()
        connection.send(HumlaTCPMessageType.Ping, ping)
        connection.sendTunnel(byteArrayOf(7, 8, 9))

        val input = DataInputStream(server.inputStream)
        assertEquals(HumlaTCPMessageType.Ping.ordinal, input.readShort().toInt())
        val body = ByteArray(input.readInt()).also { input.readFully(it) }
        assertEquals(42L, Mumble.Ping.parseFrom(body).timestamp)
        assertEquals(HumlaTCPMessageType.UDPTunnel.ordinal, input.readShort().toInt())
        val packet = ByteArray(input.readInt()).also { input.readFully(it) }
        assertArrayEquals(byteArrayOf(7, 8, 9), packet)
    }

    @Test fun aFullQueueThrowsInsteadOfBlocking() {
        // Not started: nothing drains, as when the server stops reading.
        repeat(Connection.OUTBOUND_CAPACITY) { connection.sendTunnel(byteArrayOf(1)) }
        try {
            connection.sendTunnel(byteArrayOf(1))
            fail("expected a full queue to throw")
        } catch (expected: IOException) {
        }
    }

    @Test fun readsMessagesAndTunnelledVoice() {
        connection.start(sink)
        val output = DataOutputStream(server.outputStream)
        val ping = Mumble.Ping.newBuilder().setTimestamp(5).build().toByteArray()
        output.writeShort(HumlaTCPMessageType.Ping.ordinal)
        output.writeInt(ping.size)
        output.write(ping)
        output.writeShort(HumlaTCPMessageType.UDPTunnel.ordinal)
        output.writeInt(2)
        output.write(byteArrayOf(3, 4))
        output.flush()

        @Suppress("UNCHECKED_CAST")
        val (type, message) = next() as Pair<HumlaTCPMessageType, MessageLite>
        assertEquals(HumlaTCPMessageType.Ping, type)
        assertEquals(5L, (message as Mumble.Ping).timestamp)
        assertArrayEquals(byteArrayOf(3, 4), next() as ByteArray)
    }

    @Test fun serverHangupFailsTheWireOnce() {
        connection.start(sink)
        server.close()
        assertTrue(next() is ClientError.Connection)
        assertTrue(client.isClosed)
        // The writer sees the closed socket and stays quiet.
        assertEquals(null, received.poll(200, TimeUnit.MILLISECONDS))
    }

    @Test fun closeReportsNothing() {
        connection.start(sink)
        connection.close()
        assertFalse(received.poll(200, TimeUnit.MILLISECONDS) is ClientError)
    }
}
