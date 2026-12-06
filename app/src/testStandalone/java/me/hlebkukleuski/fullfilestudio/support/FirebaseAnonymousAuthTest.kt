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
import java.io.IOException
import me.hlebkukleuski.fullfilestudio.support.FakeFirebaseBackend.Companion.API_KEY
import me.hlebkukleuski.fullfilestudio.support.FakeFirebaseBackend.Companion.authError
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
class FirebaseAnonymousAuthTest {

    private lateinit var store: FirebaseSessionStore
    private val backend = FakeFirebaseBackend()
    private var now = 1_000_000L

    @Before
    fun setUp() {
        val context: Context = ApplicationProvider.getApplicationContext()
        store = FirebaseSessionStore(context)
        store.clear()
    }

    private fun auth(apiKey: String = API_KEY) = FirebaseAnonymousAuth(apiKey, store, backend::open) { now }

    private fun FirebaseAnonymousAuth.Result.session(): FirebaseAnonymousAuth.Session =
        (this as FirebaseAnonymousAuth.Result.Success).session

    @Test
    fun firstUseSignsUpAnonymouslyAndCachesTheToken() {
        backend.signUpResponses += signUpOk("uidAlpha123", "h.p.s1", "refresh-1")
        val auth = auth()
        assertEquals(FirebaseAnonymousAuth.Session("uidAlpha123", "h.p.s1"), auth.session().session())
        val request = backend.requests.single()
        assertEquals("https://identitytoolkit.googleapis.com/v1/accounts:signUp?key=$API_KEY", request.url.toString())
        assertEquals("POST", request.requestMethod)
        assertTrue(JSONObject(request.sentText).getBoolean("returnSecureToken"))
        assertTrue(request.disconnected)
        assertEquals("uidAlpha123", store.uid)
        assertEquals("refresh-1", store.refreshToken)

        now += 30 * 60 * 1000L
        assertEquals("h.p.s1", auth.session().session().idToken)
        assertEquals(1, backend.requests.size)
    }

    @Test
    fun expiringTokenIsRefreshedWithTheStoredRefreshToken() {
        backend.signUpResponses += signUpOk("uidAlpha123", "h.p.s1", "refresh/1+x")
        backend.refreshResponses += refreshOk("uidAlpha123", "h.p.s2", "refresh-2")
        val auth = auth()
        auth.session()
        now += 56 * 60 * 1000L
        assertEquals(FirebaseAnonymousAuth.Session("uidAlpha123", "h.p.s2"), auth.session().session())
        val refresh = backend.requestsTo(FirebaseAnonymousAuth.SECURE_TOKEN_URL).single()
        assertEquals("https://securetoken.googleapis.com/v1/token?key=$API_KEY", refresh.url.toString())
        assertEquals("grant_type=refresh_token&refresh_token=refresh%2F1%2Bx", refresh.sentText)
        assertEquals("application/x-www-form-urlencoded", refresh.headers["Content-Type"])
        assertEquals("refresh-2", store.refreshToken)
    }

    @Test
    fun sessionSurvivesProcessRestartThroughTheStore() {
        backend.signUpResponses += signUpOk("uidAlpha123", "h.p.s1", "refresh-1")
        auth().session()
        backend.refreshResponses += refreshOk("uidAlpha123", "h.p.s9", "refresh-9")
        assertEquals(FirebaseAnonymousAuth.Session("uidAlpha123", "h.p.s9"), auth().session().session())
        assertTrue(backend.requestsTo(FirebaseAnonymousAuth.IDENTITY_TOOLKIT_URL).size == 1)
    }

    @Test
    fun revokedRefreshTokenStartsANewAnonymousAccount() {
        backend.signUpResponses += signUpOk("uidAlpha123", "h.p.s1", "refresh-1")
        auth().session()
        backend.refreshResponses += authError(400, "INVALID_REFRESH_TOKEN")
        backend.signUpResponses += signUpOk("uidBravo456", "h.p.s2", "refresh-2")
        assertEquals(FirebaseAnonymousAuth.Session("uidBravo456", "h.p.s2"), auth().session().session())
        assertEquals("uidBravo456", store.uid)
    }

    @Test
    fun refreshForAnotherUserIsRejectedAndForgotten() {
        backend.signUpResponses += signUpOk("uidAlpha123", "h.p.s1", "refresh-1")
        auth().session()
        backend.refreshResponses += refreshOk("uidMallory9", "h.p.s2", "refresh-2")
        assertEquals(FirebaseAnonymousAuth.Result.Failure(SupportFailure.REJECTED), auth().session())
        assertNull(store.uid)
        assertNull(store.refreshToken)
    }

    @Test
    fun missingOrMalformedApiKeyNeverTouchesTheNetwork() {
        for (key in listOf("", "   ", "AIza-short", "BIzaSyD-test_key_0123456789abcdefghijkl", "$API_KEY/../x")) {
            val auth = auth(key)
            assertFalse(auth.isConfigured)
            assertEquals(FirebaseAnonymousAuth.Result.Failure(SupportFailure.NOT_CONFIGURED), auth.session())
        }
        assertTrue(backend.requests.isEmpty())
    }

    @Test
    fun serverSideConfigurationErrorsAreReportedAsNotConfigured() {
        val cases = listOf(
            authError(400, "ADMIN_ONLY_OPERATION") to SupportFailure.NOT_CONFIGURED,
            authError(400, "OPERATION_NOT_ALLOWED") to SupportFailure.NOT_CONFIGURED,
            authError(400, "API key not valid. Please pass a valid API key.") to SupportFailure.NOT_CONFIGURED,
            authError(400, "TOO_MANY_ATTEMPTS_TRY_LATER") to SupportFailure.UNAVAILABLE,
            authError(429, "RESOURCE_EXHAUSTED") to SupportFailure.UNAVAILABLE,
            authError(503, "BACKEND_ERROR") to SupportFailure.UNAVAILABLE,
            authError(400, "SOMETHING_ELSE") to SupportFailure.REJECTED
        )
        for ((response, expected) in cases) {
            backend.signUpResponses += response
            assertEquals(FirebaseAnonymousAuth.Result.Failure(expected), auth().session())
            assertNull(store.uid)
        }
    }

    @Test
    fun malformedOrHostileResponsesAreRejected() {
        val hostile = listOf(
            signUpOk("../../rules", "h.p.s", "r"),
            signUpOk("uid.with.dots", "h.p.s", "r"),
            signUpOk("uidAlpha123", "not a jwt", "r"),
            signUpOk("uidAlpha123", "h.p.s", ""),
            200 to "not json",
            200 to "{\"localId\":\"uidAlpha123\",\"idToken\":\"h.p.s\",\"refreshToken\":\"r\",\"pad\":\"" + "x".repeat(70 * 1024) + "\"}"
        )
        for (response in hostile) {
            backend.signUpResponses += response
            assertEquals(FirebaseAnonymousAuth.Result.Failure(SupportFailure.UNAVAILABLE), auth().session())
            assertNull(store.uid)
        }
    }

    @Test
    fun networkFailuresAreReportedAsNetwork() {
        val auth = FirebaseAnonymousAuth(API_KEY, store, { throw IOException("offline") }) { now }
        assertEquals(FirebaseAnonymousAuth.Result.Failure(SupportFailure.NETWORK), auth.session())
    }
}
