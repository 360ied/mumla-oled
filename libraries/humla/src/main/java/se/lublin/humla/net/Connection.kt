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

import com.google.protobuf.ByteString
import com.google.protobuf.InvalidProtocolBufferException
import com.google.protobuf.MessageLite
import se.lublin.humla.client.ClientError
import se.lublin.humla.protobuf.Mumble
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.Socket
import java.security.KeyStore
import java.util.concurrent.ArrayBlockingQueue
import javax.net.ssl.SSLHandshakeException

/**
 * The control channel as the call sees it: send a message, get messages.
 * [start] begins reading; [Sink] callbacks run on the reader thread.
 * Sends only queue the frame and never block; a full queue throws.
 */
interface Wire {
    /** SRV-resolved server name. */
    val host: String
    val port: Int

    /** The connected peer's numeric IP, where voice goes without another DNS lookup. */
    val address: String

    fun start(sink: Sink)
    fun send(type: HumlaTCPMessageType, message: MessageLite)
    fun sendTunnel(packet: ByteArray)
    fun close()

    interface Sink {
        fun onMessage(type: HumlaTCPMessageType, message: MessageLite)
        fun onTunnel(packet: ByteArray)
        fun onFailed(error: ClientError)
    }
}

/** Opens a [Wire]; blocking, called off the call thread. */
fun interface Connector {
    suspend fun connect(params: ConnectParams): Wire
}

class ConnectParams(
    val host: String,
    val port: Int,
    val certificate: ByteArray?,
    val certificatePassword: String?,
    val trustStorePath: String?,
    val trustStorePassword: String?,
    val trustStoreFormat: String?,
)

/** A connect-time failure with the error the call reports. */
class ConnectException(val error: ClientError) : Exception(error.toString())

/**
 * The TLS socket. A reader thread, and a writer thread draining a bounded
 * queue so a slow uplink never blocks the call thread.
 */
class Connection internal constructor(
    private val socket: Socket,
    override val host: String,
    override val port: Int,
) : Wire {
    override val address: String = socket.inetAddress.hostAddress!!
    private val outbound = ArrayBlockingQueue<ByteArray>(OUTBOUND_CAPACITY)
    private var writer: Thread? = null

    override fun start(sink: Wire.Sink) {
        // Writer first: the reader's close() must see it to interrupt it.
        writer = spawn("connection-writer") { write(sink) }
        spawn("connection-reader") { read(sink) }
    }

    private fun spawn(name: String, body: () -> Unit): Thread =
        Thread(body, name).apply {
            isDaemon = true
            start()
        }

    private fun write(sink: Wire.Sink) {
        val output = socket.outputStream.buffered()
        try {
            while (true) {
                output.write(outbound.take())
                if (outbound.isEmpty()) output.flush()
            }
        } catch (e: InterruptedException) {
            return
        } catch (e: Exception) {
            if (socket.isClosed) return
            close()
            sink.onFailed(ClientError.Connection("TCP write failed: ${e.message}", e))
        }
    }

    private fun read(sink: Wire.Sink) {
        val types = HumlaTCPMessageType.entries
        val input = DataInputStream(socket.inputStream.buffered())
        try {
            while (true) {
                val type = input.readShort()
                val length = input.readInt()
                val frameError = FrameValidator.validateFrame(type, length)
                if (frameError != FrameValidator.FrameError.NONE) {
                    throw IOException("Invalid protocol frame ($frameError)")
                }
                val data = ByteArray(length)
                input.readFully(data)
                val tcpType = types[type.toInt()]
                if (tcpType == HumlaTCPMessageType.UDPTunnel) {
                    sink.onTunnel(data)
                    continue
                }
                val message = try {
                    ProtobufMessages.parse(data, tcpType)
                } catch (e: InvalidProtocolBufferException) {
                    continue
                }
                sink.onMessage(tcpType, message)
            }
        } catch (e: Exception) {
            if (socket.isClosed) return
            // Close here so a write blocked on a dead server unblocks.
            close()
            sink.onFailed(ClientError.Connection("TCP read failed: ${e.message}", e))
        }
    }

    override fun send(type: HumlaTCPMessageType, message: MessageLite) =
        enqueue(type, message.serializedSize) { message.writeTo(it) }

    override fun sendTunnel(packet: ByteArray) =
        enqueue(HumlaTCPMessageType.UDPTunnel, packet.size) { it.write(packet) }

    private fun enqueue(type: HumlaTCPMessageType, length: Int, body: (DataOutputStream) -> Unit) {
        val bytes = ByteArrayOutputStream(6 + length)
        val frame = DataOutputStream(bytes)
        frame.writeShort(type.ordinal)
        frame.writeInt(length)
        body(frame)
        if (!outbound.offer(bytes.toByteArray())) {
            throw IOException("Outbound queue full; server stopped reading")
        }
    }

    override fun close() {
        try {
            socket.close()
        } catch (ignored: Exception) {
        }
        writer?.interrupt()
    }

    companion object {
        const val OUTBOUND_CAPACITY = 256
        const val CONNECT_TIMEOUT_MS = 10000
        const val READ_TIMEOUT_MS = 30000

        /**
         * DNS (SRV), TCP, and TLS. Trust failures throw [ConnectException];
         * network failures throw [IOException].
         */
        val connector = Connector { params ->
            val resolved = SrvResolver().resolve(params.host, params.port)
            open(params, resolved.host, resolved.port)
        }

        private fun open(params: ConnectParams, host: String, port: Int): Connection {
            val factory = try {
                var keyStore: KeyStore? = null
                if (params.certificate != null) {
                    keyStore = KeyStore.getInstance("PKCS12")
                    ByteArrayInputStream(params.certificate).use {
                        keyStore.load(it, params.certificatePassword?.toCharArray() ?: CharArray(0))
                    }
                }
                HumlaSSLSocketFactory(
                    keyStore, params.certificatePassword, params.trustStorePath,
                    params.trustStorePassword, params.trustStoreFormat,
                )
            } catch (e: IOException) {
                throw ConnectException(ClientError.Connection("Could not load certificate: ${e.message}", e))
            }
            val socket = factory.createSocket(host, port, CONNECT_TIMEOUT_MS)
            try {
                socket.keepAlive = true
                socket.tcpNoDelay = true
                socket.soTimeout = CONNECT_TIMEOUT_MS
                socket.startHandshake()
                socket.soTimeout = READ_TIMEOUT_MS
            } catch (e: Exception) {
                try {
                    socket.close()
                } catch (ignored: Exception) {
                }
                val chain = factory.serverChain
                val failure = factory.lastFailure
                if (e is SSLHandshakeException && chain != null && failure != HandshakeFailure.NONE) {
                    throw ConnectException(
                        ClientError.Trust(
                            chain = kotlinx.collections.immutable.persistentListOf(*chain),
                            failure = failure,
                            verifiedHost = host,
                        ),
                    )
                }
                throw ConnectException(ClientError.Connection("TLS handshake failed: ${e.message}", e))
            }
            return Connection(socket, host, port)
        }

        /** The 3-zero-byte UDPTunnel message that asks the server to tunnel voice. */
        fun tunnelRequest(): Mumble.UDPTunnel =
            Mumble.UDPTunnel.newBuilder().setPacket(ByteString.copyFrom(ByteArray(3))).build()
    }
}
