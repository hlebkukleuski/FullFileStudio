/*
 * Copyright (C) 2026 Hleb Kukleuski <hlebkukleuskiprojectssupport@gmail.com>
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://gnu.org>.
 */

package me.hlebkukleuski.fullfilestudio.net

import android.annotation.SuppressLint
import android.net.http.X509TrustManagerExtensions
import androidx.annotation.Keep
import java.net.InetAddress
import java.net.Socket
import java.net.URL
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.Certificate
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.Locale
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Enforces TLS 1.3-only HTTPS connections restricted to AEAD cipher suites (`AES-GCM` and
 * `ChaCha20-Poly1305`), RFC 2818 hostname verification, and host-scoped RFC 7469
 * SubjectPublicKeyInfo (`SPKI`) SHA-256 CA hierarchy pinning for GitHub Pages
 * (`hlebkukleuski.github.io`) and GitHub Releases (`github.com`, `*.githubusercontent.com`).
 *
 * Security model:
 * - Conscrypt's handshake invokes [PinnedX509TrustManager.checkServerTrusted] (`(chain, authType, host)`
 *   3-argument signature preserved via [@Keep]) exactly once per TLS handshake, validating domain-aware
 *   certificate chains via [X509TrustManagerExtensions] and narrowing the ~150-CA system trust store
 *   to the specific CA hierarchy serving each GitHub host (while surviving GitHub's 60–90 day automated
 *   leaf-key rotation).
 * - End-to-end payload authenticity against CDN or CA compromise is enforced by
 *   `StandaloneUpdateManager` via SHA-256 manifest verification and Android
 *   `PackageManager.GET_SIGNING_CERTIFICATES` developer signing-key matching before installation.
 */
object Tls13Https {

    const val PROTOCOL = "TLSv1.3"

    private val ALLOWED_TLS13_CIPHERS = setOf(
        "TLS_AES_128_GCM_SHA256",
        "TLS_AES_256_GCM_SHA384",
        "TLS_CHACHA20_POLY1305_SHA256"
    )

    /**
     * SPKI SHA-256 pins for `github.com` (Sectigo / USERTrust hierarchy + DigiCert Global Root G2 backup).
     */
    val PINNED_GITHUB_COM_SPKI_SHA256: Set<String> = setOf(
        "ZSagvDzjltLkewXEBuDxIzpW/dpVw1Juvvmd0hhkzdY=", // Sectigo Public Server Authentication CA DV E36
        "sLVjNUaFYfW7n6EtgBeEpjOlcnBdNPMrZDRF36iwBdE=", // Sectigo Public Server Authentication Root E46
        "ICGRfpgmOUXIWcQ/HXPLQTkFPEFPoDyjvH7ohhQpjzs=", // USERTrust ECC Certification Authority
        "x4QzPSC810K5/cMjb05Qm4k3Bw5zBn4lTdO/nEW/Td4=", // USERTrust RSA Certification Authority
        "i7WTqTvh0OioIruIfFR4kMPnBqrS2rdiVPl/s2uC/CY="  // DigiCert Global Root G2 (GitHub backup)
    )

    /**
     * SPKI SHA-256 pins for `*.github.io` and `*.githubusercontent.com`
     * (ISRG / Let's Encrypt hierarchy + DigiCert Fastly CDN backup).
     */
    val PINNED_GITHUB_CDN_SPKI_SHA256: Set<String> = setOf(
        "LoMHBotttiDko50Gi13uXW71eIy7LAttI+rYT8wXF4w=", // Let's Encrypt YR1
        "fk6IOKit1ild5647BH06ujSIq5XbCgqlbYl6ANhhi88=", // ISRG Root YR
        "C5+lpZ7tcVwmwQIMcRtPbsQtWLABXhQzejna0wHFr8M=", // ISRG Root X1
        "diGVwiVYbubAI3RW4hB9xU8e/CH2GnkuvVFZE8zmgzI=", // ISRG Root X2
        "i7WTqTvh0OioIruIfFR4kMPnBqrS2rdiVPl/s2uC/CY=", // DigiCert Global Root G2 (Fastly CDN backup)
        "r/mIkG3eEpVdm+u/ko/cwxzOMo1bk4TyHIlByibiA5E="  // DigiCert Global Root CA (Fastly CDN backup)
    )

    val PINNED_GITHUB_CA_SPKI_SHA256: Set<String> =
        PINNED_GITHUB_COM_SPKI_SHA256 + PINNED_GITHUB_CDN_SPKI_SHA256

    val PINNED_FIREBASE_SPKI_SHA256: Set<String> = setOf(
        "hxqRlPTu1bMS/0DITB1SSu0vd4u/8l8TjPgfaAp63Gc=",
        "Vfd95BwDeSQo+NUYxVEEIlvkOlWY2SalKK1lPhzOx78=",
        "QXnt2YHvdHR3tJYmQIr0Paosp6t/nggsEGD4QJZ3Q0g=",
        "mEflZT5enoR1FuXLgYYGqnVEoZvmf9c2bVBpiOjYQ0c=",
        "K87oWBWM9UZfyddvDfoxL+8lpNyoUB2ptGtn0fv6G2Q=",
        "CLOmM1/OXvSPjw5UOYbAf9GKOxImEp9hhku9W90fHMk="
    )

    internal fun isFirebaseDatabaseHost(host: String): Boolean =
        host.endsWith(".firebasedatabase.app") || host.endsWith(".firebaseio.com")

    internal fun isFirebaseAuthHost(host: String): Boolean =
        host == "identitytoolkit.googleapis.com" || host == "securetoken.googleapis.com"

    internal fun pinsForHost(host: String?): Set<String> {
        val h = host?.trim()?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return PINNED_GITHUB_CA_SPKI_SHA256
        return when {
            h == "github.com" || h == "api.github.com" -> PINNED_GITHUB_COM_SPKI_SHA256
            h.endsWith(".github.io") || h.endsWith(".githubusercontent.com") -> PINNED_GITHUB_CDN_SPKI_SHA256
            isFirebaseDatabaseHost(h) || isFirebaseAuthHost(h) -> PINNED_FIREBASE_SPKI_SHA256
            else -> PINNED_GITHUB_CA_SPKI_SHA256
        }
    }

    fun spkiSha256Base64(certificate: Certificate): String {
        val spkiDer = certificate.publicKey?.encoded
            ?: throw CertificateException("Certificate has no encoded SubjectPublicKeyInfo")
        val digest = MessageDigest.getInstance("SHA-256").digest(spkiDer)
        return Base64.getEncoder().encodeToString(digest)
    }

    fun verifyPinnedSpkiSha256(
        certificates: List<Certificate>,
        allowedPins: Set<String> = PINNED_GITHUB_CA_SPKI_SHA256
    ) {
        if (certificates.isEmpty()) {
            throw CertificateException("Empty TLS certificate chain")
        }
        val observedPins = certificates.map { spkiSha256Base64(it) }
        if (observedPins.none { it in allowedPins }) {
            throw CertificateException(
                "TLS SPKI pinning check failed: none of chain SPKIs $observedPins matched allowed pins"
            )
        }
    }

    @SuppressLint("CustomX509TrustManager")
    internal class PinnedX509TrustManager(
        private val systemTrustManager: X509TrustManager,
        private val explicitPinOverride: Set<String>? = null
    ) : X509TrustManager {

        private val extensions: X509TrustManagerExtensions? = try {
            X509TrustManagerExtensions(systemTrustManager)
        } catch (_: Throwable) {
            null
        }

        private val issuersBySubject: Map<javax.security.auth.x500.X500Principal, List<X509Certificate>> by lazy {
            systemTrustManager.acceptedIssuers.groupBy { it.subjectX500Principal }
        }

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            systemTrustManager.checkClientTrusted(chain, authType)
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            checkServerTrusted(chain, authType, null)
        }

        /**
         * Conscrypt domain-aware trust entry point (`checkServerTrusted(X509Certificate[], String, String)`).
         * Annotated with [@Keep] so R8 minification preserves the exact 3-parameter signature reflected by Conscrypt.
         */
        @Keep
        fun checkServerTrusted(
            chain: Array<out X509Certificate>?,
            authType: String?,
            host: String?
        ): List<X509Certificate> {
            if (chain.isNullOrEmpty()) {
                throw CertificateException("Server presented an empty X.509 certificate chain")
            }
            val rawArray = Array(chain.size) { chain[it] }
            val validatedChain: MutableList<X509Certificate> = if (!host.isNullOrBlank() && extensions != null) {
                extensions.checkServerTrusted(rawArray, authType ?: "GENERIC", host).toMutableList()
            } else {
                systemTrustManager.checkServerTrusted(rawArray, authType ?: "GENERIC")
                rawArray.toMutableList()
            }
            appendVerifiedRootAnchorIfMissing(validatedChain)
            val effectivePins = explicitPinOverride ?: pinsForHost(host)
            verifyPinnedSpkiSha256(validatedChain, effectivePins)
            return validatedChain
        }

        private fun appendVerifiedRootAnchorIfMissing(chain: MutableList<X509Certificate>) {
            val tail = chain.lastOrNull() ?: return
            if (tail.subjectX500Principal == tail.issuerX500Principal) return
            val candidates = issuersBySubject[tail.issuerX500Principal].orEmpty()
            for (anchor in candidates) {
                try {
                    tail.verify(anchor.publicKey)
                    chain.add(anchor)
                    return
                } catch (_: Throwable) {
                }
            }
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = systemTrustManager.acceptedIssuers
    }

    internal fun resolveSystemTrustManager(): X509TrustManager {
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(null as KeyStore?)
        return tmf.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
            ?: throw IllegalStateException("Platform X509TrustManager unavailable")
    }

    internal val pinnedTrustManager: PinnedX509TrustManager by lazy {
        PinnedX509TrustManager(resolveSystemTrustManager())
    }

    val socketFactory: SSLSocketFactory by lazy {
        val context = SSLContext.getInstance(PROTOCOL)
        context.init(null, arrayOf<TrustManager>(pinnedTrustManager), null)
        Tls13OnlySocketFactory(context.socketFactory)
    }

    fun open(url: String): HttpsURLConnection {
        val parsed = URL(url)
        require(parsed.protocol.equals("https", ignoreCase = true)) { "Only HTTPS URLs are allowed: $url" }
        val connection = parsed.openConnection() as? HttpsURLConnection
            ?: throw IllegalStateException("No HTTPS connection for $url")
        connection.sslSocketFactory = socketFactory
        connection.hostnameVerifier = HttpsURLConnection.getDefaultHostnameVerifier()
        return connection
    }

    private class Tls13OnlySocketFactory(private val delegate: SSLSocketFactory) : SSLSocketFactory() {

        private fun restrict(socket: Socket): Socket {
            if (socket is SSLSocket) {
                if (PROTOCOL !in socket.supportedProtocols) {
                    socket.close()
                    throw SSLHandshakeException("$PROTOCOL is not supported on this device")
                }
                socket.enabledProtocols = arrayOf(PROTOCOL)
                val matchingCiphers = socket.supportedCipherSuites.filter { it in ALLOWED_TLS13_CIPHERS }
                if (matchingCiphers.isNotEmpty()) {
                    socket.enabledCipherSuites = matchingCiphers.toTypedArray()
                }
            }
            return socket
        }

        override fun getDefaultCipherSuites(): Array<String> =
            delegate.defaultCipherSuites.filter { it in ALLOWED_TLS13_CIPHERS }.toTypedArray()

        override fun getSupportedCipherSuites(): Array<String> =
            delegate.supportedCipherSuites.filter { it in ALLOWED_TLS13_CIPHERS }.toTypedArray()

        override fun createSocket(s: Socket?, host: String?, port: Int, autoClose: Boolean): Socket =
            restrict(delegate.createSocket(s, host, port, autoClose))

        override fun createSocket(host: String?, port: Int): Socket =
            restrict(delegate.createSocket(host, port))

        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
            restrict(delegate.createSocket(host, port, localHost, localPort))

        override fun createSocket(host: InetAddress?, port: Int): Socket =
            restrict(delegate.createSocket(host, port))

        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
            restrict(delegate.createSocket(address, port, localAddress, localPort))

        override fun createSocket(): Socket = restrict(delegate.createSocket())
    }
}
