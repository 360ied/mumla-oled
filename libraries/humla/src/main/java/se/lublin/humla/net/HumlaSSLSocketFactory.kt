/*
 * Copyright (C) 2014 Andrew Comminos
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

import java.io.FileInputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedTrustManager

/**
 * TLS for one connection attempt. The server is trusted when its chain is
 * CA-valid for the host, or when its key matches the pin stored for the host
 * (trust on first use, as in upstream Mumble). Everything is decided inside
 * the handshake, so the client certificate never reaches a rejected server.
 */
class HumlaSSLSocketFactory(
    keystore: KeyStore?,
    keystorePassword: String?,
    trustStorePath: String?,
    trustStorePassword: String?,
    trustStoreFormat: String?,
) {
    private val pins: KeyStore? = trustStorePath?.let { path ->
        KeyStore.getInstance(trustStoreFormat ?: KeyStore.getDefaultType()).apply {
            FileInputStream(path).use { load(it, trustStorePassword?.toCharArray()) }
        }
    }
    private val trust = Trust()
    private val context: SSLContext = SSLContext.getInstance("TLS").apply {
        // Default algorithm, not "X509": plain-JVM test runtimes lack the Android name.
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(keystore, keystorePassword?.toCharArray() ?: CharArray(0))
        init(kmf.keyManagers, arrayOf(trust), null)
    }

    @Volatile private var host: String? = null

    /** The chain the server presented in the last handshake, if it got that far. */
    @Volatile var serverChain: Array<X509Certificate>? = null
        private set

    /** Why the last handshake was rejected; [HandshakeFailure.NONE] if it was not. */
    @Volatile var lastFailure: HandshakeFailure = HandshakeFailure.NONE
        private set

    /** Connects and layers TLS 1.2+; the caller runs the handshake. */
    fun createSocket(host: String, port: Int, timeoutMs: Int): SSLSocket {
        this.host = host
        val plain = Socket()
        try {
            plain.connect(InetSocketAddress(host, port), timeoutMs.coerceAtLeast(0))
            // Layer over the connected socket so SNI and the identity check see
            // the hostname rather than the resolved address.
            val socket = context.socketFactory.createSocket(plain, host, port, true) as SSLSocket
            socket.enabledProtocols = TLS_PROTOCOLS
            if (!HostNames.isOnionHost(host)) {
                // No public CA can vouch for an onion address: pin or nothing.
                socket.sslParameters = socket.sslParameters.apply {
                    endpointIdentificationAlgorithm = "HTTPS"
                }
            }
            return socket
        } catch (e: Exception) {
            plain.close()
            throw e
        }
    }

    private fun pinFor(host: String?): X509Certificate? {
        val alias = HostNames.canonicalizeHost(host) ?: return null
        return try {
            pins?.takeIf { it.containsAlias(alias) }?.getCertificate(alias) as? X509Certificate
        } catch (e: KeyStoreException) {
            null
        }
    }

    private inner class Trust : X509ExtendedTrustManager() {
        private val platform: X509ExtendedTrustManager =
            TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
                .apply { init(null as KeyStore?) }
                .trustManagers.filterIsInstance<X509ExtendedTrustManager>().first()

        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket) {
            serverChain = chain
            val failure = verdict(
                chain = chain,
                caValid = succeeds { platform.checkServerTrusted(chain, authType) },
                // With endpoint identification on, the socket variant also checks the hostname.
                hostValid = { succeeds { platform.checkServerTrusted(chain, authType, socket) } },
                onion = HostNames.isOnionHost(host),
                pin = pinFor(host),
            )
            lastFailure = failure
            if (failure != HandshakeFailure.NONE) throw CertificateException("Server rejected: $failure")
        }

        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine) =
            throw CertificateException("Only socket handshakes are supported")

        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) =
            throw CertificateException("Only socket handshakes are supported")

        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket) =
            throw CertificateException("Client role only")

        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine) =
            throw CertificateException("Client role only")

        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) =
            throw CertificateException("Client role only")

        override fun getAcceptedIssuers(): Array<X509Certificate> = platform.acceptedIssuers
    }

    companion object {
        private val TLS_PROTOCOLS = arrayOf("TLSv1.2", "TLSv1.3")

        private inline fun succeeds(check: () -> Unit): Boolean = try {
            check()
            true
        } catch (e: CertificateException) {
            false
        }

        /**
         * The trust decision. A CA-valid chain for the host wins; otherwise a
         * stored pin decides by key (so re-issuing with the same key keeps
         * working); otherwise the failure says which dialog the user sees.
         */
        @JvmStatic
        fun verdict(
            chain: Array<X509Certificate>,
            caValid: Boolean,
            hostValid: () -> Boolean,
            onion: Boolean,
            pin: X509Certificate?,
        ): HandshakeFailure {
            val leaf = chain.firstOrNull() ?: return HandshakeFailure.UNTRUSTED_ISSUER
            if (caValid && (onion || hostValid())) return HandshakeFailure.NONE
            if (pin != null) {
                return if (HandshakeFailure.sameSpki(pin, leaf)) HandshakeFailure.NONE else HandshakeFailure.PIN_CHANGED
            }
            return if (caValid) HandshakeFailure.HOSTNAME_MISMATCH else HandshakeFailure.UNTRUSTED_ISSUER
        }
    }
}
