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

package me.hlebkukleuski.fullfilestudio.support

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import me.hlebkukleuski.fullfilestudio.net.Tls13Https
import me.hlebkukleuski.fullfilestudio.support.FakeFirebaseBackend.Companion.API_KEY
import me.hlebkukleuski.fullfilestudio.support.FakeFirebaseBackend.Companion.refreshOk
import me.hlebkukleuski.fullfilestudio.support.FakeFirebaseBackend.Companion.signUpOk
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class FirebaseRatingsClientTest {

    private lateinit var store: FirebaseSessionStore
    private val backend = FakeFirebaseBackend()
    private val database = "https://demo.firebaseio.com"

    @Before
    fun setUp() {
        val context: Context = ApplicationProvider.getApplicationContext()
        store = FirebaseSessionStore(context)
        store.clear()
        backend.signUpResponses += signUpOk("uidAlpha123", "h.p.s1", "refresh-1")
    }

    private fun client(databaseUrl: String = database, apiKey: String = API_KEY) =
        FirebaseRatingsClient(databaseUrl, FirebaseAnonymousAuth(apiKey, store, backend::open), backend::open)

    private fun databaseRequests() = backend.requestsTo(database)

    @Test
    fun databaseUrlMustBeBareHttpsFirebaseHost() {
        assertEquals(
            "https://demo-default-rtdb.europe-west1.firebasedatabase.app",
            FirebaseRatingsClient.normalizeDatabaseUrl("https://demo-default-rtdb.europe-west1.firebasedatabase.app/")
        )
        assertEquals("https://demo.firebaseio.com", FirebaseRatingsClient.normalizeDatabaseUrl("https://DEMO.firebaseio.com"))
        assertNull(FirebaseRatingsClient.normalizeDatabaseUrl("http://demo.firebaseio.com"))
        assertNull(FirebaseRatingsClient.normalizeDatabaseUrl("https://evil.example"))
        assertNull(FirebaseRatingsClient.normalizeDatabaseUrl("https://demo.firebaseio.com.evil.example"))
        assertNull(FirebaseRatingsClient.normalizeDatabaseUrl("https://user@demo.firebaseio.com"))
        assertNull(FirebaseRatingsClient.normalizeDatabaseUrl("https://demo.firebaseio.com/ratings"))
        assertNull(FirebaseRatingsClient.normalizeDatabaseUrl("https://demo.firebaseio.com:8443"))
        assertNull(FirebaseRatingsClient.normalizeDatabaseUrl(""))
    }

    @Test
    fun ratingIsWrittenUnderTheAuthenticatedUid() {
        backend.databaseResponses += 200 to "{}"
        assertEquals(RatingSubmitResult.Submitted, client().submit(5, "0.9.9"))
        val conn = databaseRequests().single()
        assertEquals("$database/ratings/uidAlpha123.json?auth=h.p.s1", conn.url.toString())
        assertEquals("PUT", conn.requestMethod)
        assertTrue(conn.disconnected)
        val json = JSONObject(conn.sentText)
        assertEquals(5, json.getInt("stars"))
        assertEquals("0.9.9", json.getString("version"))
        assertEquals("timestamp", json.getJSONObject("updatedAt").getString(".sv"))
        assertEquals(setOf("stars", "version", "updatedAt"), json.keys().asSequence().toSet())
    }

    @Test
    fun sponsorNameIsPublishedWithoutAnyLinkField() {
        backend.databaseResponses += 200 to "{}"
        assertEquals(SponsorSubmitResult.Submitted, client().publishSponsor("Jane Doe"))
        val conn = databaseRequests().single()
        assertEquals("$database/sponsors/uidAlpha123.json?auth=h.p.s1", conn.url.toString())
        assertEquals("PUT", conn.requestMethod)
        val json = JSONObject(conn.sentText)
        assertEquals("Jane Doe", json.getString("name"))
        assertEquals("timestamp", json.getJSONObject("since").getString(".sv"))
        assertEquals(setOf("name", "since"), json.keys().asSequence().toSet())
    }

    @Test(expected = IllegalArgumentException::class)
    fun unnormalizedSponsorNameCannotBeSent() {
        client().publishSponsor("example.com")
    }

    @Test
    fun sponsorNameCanBeRemovedByItsOwner() {
        backend.databaseResponses += 200 to "null"
        assertEquals(SponsorSubmitResult.Submitted, client().removeSponsor())
        val conn = databaseRequests().single()
        assertEquals("$database/sponsors/uidAlpha123.json?auth=h.p.s1", conn.url.toString())
        assertEquals("DELETE", conn.requestMethod)
        assertEquals("", conn.sentText)
    }

    @Test
    fun expiredTokenIsRefreshedAndTheWriteRetriedOnce() {
        backend.databaseResponses += 401 to """{"error":"Auth token is expired"}"""
        backend.databaseResponses += 200 to "{}"
        backend.refreshResponses += refreshOk("uidAlpha123", "h.p.s2", "refresh-2")
        assertEquals(RatingSubmitResult.Submitted, client().submit(4, "1"))
        val writes = databaseRequests()
        assertEquals(2, writes.size)
        assertTrue(writes[1].url.toString().endsWith("auth=h.p.s2"))
    }

    @Test
    fun permissionDeniedIsNotRetried() {
        backend.databaseResponses += 401 to """{"error":"Permission denied"}"""
        assertEquals(RatingSubmitResult.Failed(SupportFailure.REJECTED), client().submit(4, "1"))
        assertEquals(1, databaseRequests().size)
        assertTrue(backend.requestsTo(FirebaseAnonymousAuth.SECURE_TOKEN_URL).isEmpty())
    }

    @Test
    fun failuresMapToTypedReasons() {
        fun resultFor(code: Int, failOnWrite: Boolean = false): RatingSubmitResult {
            store.clear()
            backend.signUpResponses.clear()
            backend.signUpResponses += signUpOk("uidAlpha123", "h.p.s1", "refresh-1")
            backend.databaseResponses += code to "{}"
            backend.failDatabaseWrite = failOnWrite
            return client().submit(3, "1")
        }
        assertEquals(RatingSubmitResult.Failed(SupportFailure.REJECTED), resultFor(400))
        assertEquals(RatingSubmitResult.Failed(SupportFailure.REJECTED), resultFor(403))
        assertEquals(RatingSubmitResult.Failed(SupportFailure.NOT_CONFIGURED), resultFor(404))
        assertEquals(RatingSubmitResult.Failed(SupportFailure.UNAVAILABLE), resultFor(503))
        assertEquals(RatingSubmitResult.Failed(SupportFailure.NETWORK), resultFor(200, failOnWrite = true))
    }

    @Test
    fun misconfiguredClientNeverConnects() {
        backend.signUpResponses.clear()
        val noDatabase = client(databaseUrl = "https://evil.example")
        assertFalse(noDatabase.isConfigured)
        assertEquals(RatingSubmitResult.Failed(SupportFailure.NOT_CONFIGURED), noDatabase.submit(3, "1"))
        val noKey = client(apiKey = "")
        assertFalse(noKey.isConfigured)
        assertEquals(SponsorSubmitResult.Failed(SupportFailure.NOT_CONFIGURED), noKey.publishSponsor("Jane"))
        assertTrue(backend.requests.isEmpty())
    }

    @Test
    fun firebaseHostsArePinnedToGoogleTrustServices() {
        for (host in listOf(
            "demo-default-rtdb.europe-west1.firebasedatabase.app",
            "demo.firebaseio.com",
            "identitytoolkit.googleapis.com",
            "securetoken.googleapis.com"
        )) {
            assertEquals(host, Tls13Https.PINNED_FIREBASE_SPKI_SHA256, Tls13Https.pinsForHost(host))
        }
        assertTrue("hxqRlPTu1bMS/0DITB1SSu0vd4u/8l8TjPgfaAp63Gc=" in Tls13Https.PINNED_FIREBASE_SPKI_SHA256)
        assertTrue("mEflZT5enoR1FuXLgYYGqnVEoZvmf9c2bVBpiOjYQ0c=" in Tls13Https.PINNED_FIREBASE_SPKI_SHA256)
        assertEquals(Tls13Https.PINNED_GITHUB_CA_SPKI_SHA256, Tls13Https.pinsForHost("firebasedatabase.app.evil.example"))
        assertEquals(Tls13Https.PINNED_GITHUB_CA_SPKI_SHA256, Tls13Https.pinsForHost("identitytoolkit.googleapis.com.evil.example"))
        assertEquals(Tls13Https.PINNED_GITHUB_CA_SPKI_SHA256, Tls13Https.pinsForHost("evil-securetoken.googleapis.com"))
    }
}
