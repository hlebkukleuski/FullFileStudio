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

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URL
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection

internal class FakeHttpsConnection(
    url: String,
    private val code: Int,
    private val responseBody: String = "",
    private val failOnWrite: Boolean = false
) : HttpsURLConnection(URL(url)) {
    val body = ByteArrayOutputStream()
    val headers = mutableMapOf<String, String>()
    var disconnected = false

    val sentText: String get() = body.toString(Charsets.UTF_8.name())

    override fun getOutputStream(): OutputStream {
        if (failOnWrite) throw IOException("offline")
        return body
    }

    override fun getResponseCode(): Int = code

    override fun getInputStream(): InputStream {
        if (code !in 200..299) throw IOException("HTTP $code")
        return ByteArrayInputStream(responseBody.toByteArray(Charsets.UTF_8))
    }

    override fun getErrorStream(): InputStream? =
        if (code >= 400) ByteArrayInputStream(responseBody.toByteArray(Charsets.UTF_8)) else null

    override fun setRequestProperty(key: String, value: String) { headers[key] = value }
    override fun disconnect() { disconnected = true }
    override fun usingProxy(): Boolean = false
    override fun connect() {}
    override fun getCipherSuite(): String = "TLS_AES_128_GCM_SHA256"
    override fun getLocalCertificates(): Array<Certificate>? = null
    override fun getServerCertificates(): Array<Certificate> = emptyArray()
}

internal class FakeFirebaseBackend {
    val requests = mutableListOf<FakeHttpsConnection>()
    val signUpResponses = ArrayDeque<Pair<Int, String>>()
    val refreshResponses = ArrayDeque<Pair<Int, String>>()
    val databaseResponses = ArrayDeque<Pair<Int, String>>()
    var failDatabaseWrite = false

    fun open(url: String): HttpsURLConnection {
        val (code, body) = when {
            url.startsWith("${FirebaseAnonymousAuth.IDENTITY_TOOLKIT_URL}/v1/accounts:signUp?") ->
                signUpResponses.removeFirstOrNull() ?: error("unexpected sign-up: $url")
            url.startsWith("${FirebaseAnonymousAuth.SECURE_TOKEN_URL}/v1/token?") ->
                refreshResponses.removeFirstOrNull() ?: error("unexpected refresh: $url")
            else -> databaseResponses.removeFirstOrNull() ?: error("unexpected database call: $url")
        }
        val isDatabase = !url.startsWith(FirebaseAnonymousAuth.IDENTITY_TOOLKIT_URL) && !url.startsWith(FirebaseAnonymousAuth.SECURE_TOKEN_URL)
        return FakeHttpsConnection(url, code, body, failOnWrite = isDatabase && failDatabaseWrite).also { requests += it }
    }

    fun requestsTo(prefix: String): List<FakeHttpsConnection> = requests.filter { it.url.toString().startsWith(prefix) }

    companion object {
        const val API_KEY = "AIzaSyD-test_key_0123456789abcdefghijkl"

        fun signUpOk(uid: String, idToken: String, refreshToken: String, expiresIn: Int = 3600): Pair<Int, String> =
            200 to """{"kind":"identitytoolkit#SignupNewUserResponse","idToken":"$idToken","refreshToken":"$refreshToken","expiresIn":"$expiresIn","localId":"$uid"}"""

        fun refreshOk(uid: String, idToken: String, refreshToken: String, expiresIn: Int = 3600): Pair<Int, String> =
            200 to """{"access_token":"$idToken","expires_in":"$expiresIn","token_type":"Bearer","refresh_token":"$refreshToken","id_token":"$idToken","user_id":"$uid","project_id":"1"}"""

        fun authError(code: Int, message: String): Pair<Int, String> =
            code to """{"error":{"code":$code,"message":"$message","status":"INVALID_ARGUMENT"}}"""
    }
}
