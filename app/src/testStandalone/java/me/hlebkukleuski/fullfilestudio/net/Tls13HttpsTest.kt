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

import java.io.File
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PublicKey
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import me.hlebkukleuski.fullfilestudio.StandaloneUpdateManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class Tls13HttpsTest {

    @Test
    fun socketsRestrictProtocolToTls13AndAeadCiphers() {
        val socket = Tls13Https.socketFactory.createSocket() as SSLSocket
        try {
            assertEquals(listOf(Tls13Https.PROTOCOL), socket.enabledProtocols.toList())
            assertTrue(
                socket.enabledCipherSuites.all {
                    it == "TLS_AES_128_GCM_SHA256" ||
                        it == "TLS_AES_256_GCM_SHA384" ||
                        it == "TLS_CHACHA20_POLY1305_SHA256"
                }
            )
        } finally {
            socket.close()
        }
    }

    @Test
    fun spkiTrustAnchorPinningAcceptsPinnedCaAndRejectsUnpinnedValidCa() {
        val systemTrust = Tls13Https.resolveSystemTrustManager()
        val systemIssuers = systemTrust.acceptedIssuers.toList()
        assertTrue("System trust store must expose root CAs", systemIssuers.isNotEmpty())

        /* At least the primary GitHub Trust Anchors (ISRG Root X1, USERTrust, DigiCert) must exist in system store */
        val matchedSystemRoots = systemIssuers.filter {
            Tls13Https.spkiSha256Base64(it) in Tls13Https.PINNED_GITHUB_CA_SPKI_SHA256
        }
        assertTrue(
            "Expected pinned GitHub root CAs to match platform trust anchors, matched=${matchedSystemRoots.size}",
            matchedSystemRoots.isNotEmpty()
        )

        val pinnedRoot = matchedSystemRoots.first()
        val expectedPin = Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(pinnedRoot.publicKey.encoded)
        )
        assertEquals(expectedPin, Tls13Https.spkiSha256Base64(pinnedRoot))

        /* PinnedX509TrustManager must expose exact 3-arg checkServerTrusted(X509Certificate[], String, String) for Conscrypt */
        val conscryptMethod = Tls13Https.PinnedX509TrustManager::class.java.getMethod(
            "checkServerTrusted",
            Array<X509Certificate>::class.java,
            String::class.java,
            String::class.java
        )
        assertNotNull("Conscrypt 3-arg checkServerTrusted must exist", conscryptMethod)

        val noopDelegate = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf(pinnedRoot)
        }
        val pinner = Tls13Https.PinnedX509TrustManager(noopDelegate, Tls13Https.PINNED_GITHUB_CA_SPKI_SHA256)
        val acceptedChain = pinner.checkServerTrusted(arrayOf(pinnedRoot), "ECDHE_ECDSA", "hlebkukleuski.github.io")
        assertEquals(1, acceptedChain.size)

        /* Host-scoped pinning: Let's Encrypt ISRG Root X1 must NOT be accepted when connecting to github.com */
        val isrgRoot = systemIssuers.firstOrNull {
            Tls13Https.spkiSha256Base64(it) == "C5+lpZ7tcVwmwQIMcRtPbsQtWLABXhQzejna0wHFr8M="
        }
        if (isrgRoot != null) {
            val hostScopedPinner = Tls13Https.PinnedX509TrustManager(noopDelegate)
            assertThrows(CertificateException::class.java) {
                hostScopedPinner.checkServerTrusted(arrayOf(isrgRoot), "ECDHE_ECDSA", "github.com")
            }
        }

        /* PinnedX509TrustManager must REJECT a chain whose public key is NOT in the pinned SPKI set */
        val rogueKeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        val unpinnedSystemRoot = systemIssuers.firstOrNull {
            Tls13Https.spkiSha256Base64(it) !in Tls13Https.PINNED_GITHUB_CA_SPKI_SHA256
        }
        if (unpinnedSystemRoot != null) {
            assertThrows(CertificateException::class.java) {
                pinner.checkServerTrusted(arrayOf(unpinnedSystemRoot), "RSA", "github.com")
            }
        }
        val syntheticRogueCert = object : java.security.cert.Certificate("X.509") {
            override fun getEncoded(): ByteArray = ByteArray(0)
            override fun verify(key: PublicKey?) {}
            override fun verify(key: PublicKey?, sigProvider: String?) {}
            override fun toString(): String = "RogueCert"
            override fun getPublicKey(): PublicKey = rogueKeyPair.public
        }
        assertThrows(CertificateException::class.java) {
            Tls13Https.verifyPinnedSpkiSha256(listOf(syntheticRogueCert))
        }
    }

    @Test
    fun plainHttpUrlIsRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            Tls13Https.open("http://hlebkukleuski.github.io/FullFileStudio/version.json")
        }
    }

    @Test
    fun repositoryDocsVersionJsonPassesProductionManifestValidator() {
        val manifestFile = listOf(
            File("../docs/version.json"),
            File("docs/version.json")
        ).firstOrNull { it.exists() }
        assertNotNull("docs/version.json must exist in repository", manifestFile)

        val parsed = StandaloneUpdateManager.parseAndValidateManifest(manifestFile!!.readText(Charsets.UTF_8))
        assertTrue(parsed.versionCode >= 4)
        assertTrue(parsed.versionName.isNotBlank())
        assertTrue(StandaloneUpdateManager.isAllowedReleaseUrl(parsed.apkUrl))
        assertTrue(StandaloneUpdateManager.isValidSha256Hex(parsed.sha256))
    }

    @Test
    fun standaloneUpdateManagerRequiresValidSha256AndStrictReleaseUrls() {
        assertThrows(SecurityException::class.java) {
            StandaloneUpdateManager.verifyChecksumStrict(null, "a".repeat(64))
        }
        assertThrows(SecurityException::class.java) {
            StandaloneUpdateManager.verifyChecksumStrict("", "a".repeat(64))
        }
        assertThrows(SecurityException::class.java) {
            StandaloneUpdateManager.verifyChecksumStrict("b".repeat(64), "a".repeat(64))
        }
        assertThrows(SecurityException::class.java) {
            StandaloneUpdateManager.parseAndValidateManifest(
                """{"versionCode":5,"versionName":"1.0.0","apkUrl":"https://github.com/hlebkukleuski/FullFileStudio/releases/download/v1.0.0/app.apk"}"""
            )
        }
        StandaloneUpdateManager.verifyChecksumStrict("a".repeat(64), "A".repeat(64))

        assertTrue(
            StandaloneUpdateManager.isAllowedReleaseUrl(
                "https://github.com/hlebkukleuski/FullFileStudio/releases/download/v1.0.0/fullfilestudio-v1.0.0-imp-release.apk"
            )
        )
        assertFalse(
            StandaloneUpdateManager.isAllowedReleaseUrl(
                "https://evil.example.com/hlebkukleuski/FullFileStudio/releases/download/v1.0.0/app.apk"
            )
        )
        assertFalse(
            StandaloneUpdateManager.isAllowedReleaseUrl(
                "https://github.com/hlebkukleuski/FullFileStudio/releases/download/../../other/app.apk"
            )
        )
    }
}
