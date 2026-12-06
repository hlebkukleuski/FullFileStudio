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

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URLEncoder
import javax.net.ssl.HttpsURLConnection
import me.hlebkukleuski.fullfilestudio.net.Tls13Https
import org.json.JSONException
import org.json.JSONObject

class FirebaseAnonymousAuth(
    apiKey: String,
    private val store: FirebaseSessionStore,
    private val openConnection: (String) -> HttpsURLConnection = Tls13Https::open,
    private val clock: () -> Long = System::currentTimeMillis
) {
    data class Session(val uid: String, val idToken: String)

    sealed interface Result {
        data class Success(val session: Session) : Result
        data class Failure(val reason: SupportFailure) : Result
    }

    private sealed interface Exchange {
        data class Granted(val uid: String, val idToken: String, val refreshToken: String, val expiresInSeconds: Long) : Exchange
        data class Rejected(val reason: SupportFailure, val credentialsInvalid: Boolean) : Exchange
    }

    private val key: String? = apiKey.trim().takeIf { API_KEY_PATTERN.matches(it) }
    private var cachedIdToken: String? = null
    private var cachedExpiresAt: Long = 0L

    val isConfigured: Boolean get() = key != null

    @Synchronized
    fun session(): Result {
        val apiKey = key ?: return Result.Failure(SupportFailure.NOT_CONFIGURED)
        val uid = store.uid?.takeIf { UID_PATTERN.matches(it) }
        val idToken = cachedIdToken
        if (uid != null && idToken != null && clock() < cachedExpiresAt - REFRESH_MARGIN_MS) {
            return Result.Success(Session(uid, idToken))
        }
        val refreshToken = store.refreshToken
        if (uid != null && !refreshToken.isNullOrBlank()) {
            when (val refreshed = refresh(apiKey, refreshToken)) {
                is Exchange.Granted -> return accept(refreshed, expectedUid = uid)
                is Exchange.Rejected -> {
                    if (!refreshed.credentialsInvalid) return Result.Failure(refreshed.reason)
                    store.clear()
                }
            }
        }
        return when (val created = signUp(apiKey)) {
            is Exchange.Granted -> accept(created, expectedUid = null)
            is Exchange.Rejected -> Result.Failure(created.reason)
        }
    }

    @Synchronized
    fun invalidateIdToken() {
        cachedIdToken = null
        cachedExpiresAt = 0L
    }

    private fun accept(granted: Exchange.Granted, expectedUid: String?): Result {
        if (expectedUid != null && granted.uid != expectedUid) {
            store.clear()
            invalidateIdToken()
            return Result.Failure(SupportFailure.REJECTED)
        }
        store.save(granted.uid, granted.refreshToken)
        cachedIdToken = granted.idToken
        cachedExpiresAt = clock() + granted.expiresInSeconds * 1000L
        return Result.Success(Session(granted.uid, granted.idToken))
    }

    private fun signUp(apiKey: String): Exchange = post(
        url = "$IDENTITY_TOOLKIT_URL/v1/accounts:signUp?key=${encode(apiKey)}",
        contentType = "application/json; charset=utf-8",
        body = JSONObject().put("returnSecureToken", true).toString(),
        signUpRequest = true
    )

    private fun refresh(apiKey: String, refreshToken: String): Exchange = post(
        url = "$SECURE_TOKEN_URL/v1/token?key=${encode(apiKey)}",
        contentType = "application/x-www-form-urlencoded",
        body = "grant_type=refresh_token&refresh_token=${encode(refreshToken)}",
        signUpRequest = false
    )

    private fun post(url: String, contentType: String, body: String, signUpRequest: Boolean): Exchange {
        val payload = body.toByteArray(Charsets.UTF_8)
        val connection = try {
            openConnection(url)
        } catch (_: IOException) {
            return Exchange.Rejected(SupportFailure.NETWORK, credentialsInvalid = false)
        }
        return try {
            connection.requestMethod = "POST"
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(payload.size)
            connection.setRequestProperty("Content-Type", contentType)
            connection.setRequestProperty("Accept", "application/json")
            connection.outputStream.use { it.write(payload) }
            val code = connection.responseCode
            if (code == HttpURLConnection.HTTP_OK) {
                parseGranted(readJson(connection.inputStream), signUpRequest)
                    ?: Exchange.Rejected(SupportFailure.UNAVAILABLE, credentialsInvalid = false)
            } else {
                classifyError(code, readJson(connection.errorStream), signUpRequest)
            }
        } catch (_: IOException) {
            Exchange.Rejected(SupportFailure.NETWORK, credentialsInvalid = false)
        } catch (_: SecurityException) {
            Exchange.Rejected(SupportFailure.NETWORK, credentialsInvalid = false)
        } finally {
            connection.disconnect()
        }
    }

    private fun parseGranted(json: JSONObject?, signUpRequest: Boolean): Exchange.Granted? {
        json ?: return null
        val uid = json.optString(if (signUpRequest) "localId" else "user_id")
        val idToken = json.optString(if (signUpRequest) "idToken" else "id_token")
        val refreshToken = json.optString(if (signUpRequest) "refreshToken" else "refresh_token")
        val expiresIn = json.optString(if (signUpRequest) "expiresIn" else "expires_in").toLongOrNull() ?: DEFAULT_EXPIRY_SECONDS
        if (!UID_PATTERN.matches(uid) || !TOKEN_PATTERN.matches(idToken) || refreshToken.isBlank()) return null
        return Exchange.Granted(uid, idToken, refreshToken, expiresIn.coerceIn(60L, DEFAULT_EXPIRY_SECONDS))
    }

    private fun classifyError(code: Int, json: JSONObject?, signUpRequest: Boolean): Exchange.Rejected {
        val message = json?.optJSONObject("error")?.optString("message").orEmpty()
        return when {
            code >= 500 -> Exchange.Rejected(SupportFailure.UNAVAILABLE, credentialsInvalid = false)
            code == 429 || message.startsWith("TOO_MANY_ATTEMPTS") || message.startsWith("QUOTA_EXCEEDED") ->
                Exchange.Rejected(SupportFailure.UNAVAILABLE, credentialsInvalid = false)
            message.contains("API key", ignoreCase = true) || message.startsWith("API_KEY") ||
                message.startsWith("ADMIN_ONLY_OPERATION") || message.startsWith("OPERATION_NOT_ALLOWED") ||
                message.startsWith("CONFIGURATION_NOT_FOUND") || message.startsWith("PROJECT_NOT_FOUND") ->
                Exchange.Rejected(SupportFailure.NOT_CONFIGURED, credentialsInvalid = false)
            !signUpRequest && code == HttpURLConnection.HTTP_BAD_REQUEST ->
                Exchange.Rejected(SupportFailure.REJECTED, credentialsInvalid = true)
            else -> Exchange.Rejected(SupportFailure.REJECTED, credentialsInvalid = false)
        }
    }

    private fun readJson(stream: InputStream?): JSONObject? {
        stream ?: return null
        val text = stream.use { input -> readBounded(input) } ?: return null
        return try { JSONObject(text) } catch (_: JSONException) { null }
    }

    private fun readBounded(input: InputStream): String? {
        val buffer = ByteArrayOutputStream()
        val chunk = ByteArray(8 * 1024)
        while (true) {
            val read = input.read(chunk)
            if (read < 0) break
            if (buffer.size() + read > MAX_RESPONSE_BYTES) return null
            buffer.write(chunk, 0, read)
        }
        return buffer.toString(Charsets.UTF_8.name())
    }

    private fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())

    companion object {
        const val IDENTITY_TOOLKIT_URL = "https://identitytoolkit.googleapis.com"
        const val SECURE_TOKEN_URL = "https://securetoken.googleapis.com"
        val API_KEY_PATTERN = Regex("^AIza[0-9A-Za-z_-]{35}$")
        val UID_PATTERN = Regex("^[A-Za-z0-9]{6,128}$")
        val TOKEN_PATTERN = Regex("^[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]*\\.[A-Za-z0-9_-]*$")
        private const val TIMEOUT_MS = 12_000
        private const val MAX_RESPONSE_BYTES = 64 * 1024
        private const val DEFAULT_EXPIRY_SECONDS = 3600L
        private const val REFRESH_MARGIN_MS = 5 * 60 * 1000L
    }
}
