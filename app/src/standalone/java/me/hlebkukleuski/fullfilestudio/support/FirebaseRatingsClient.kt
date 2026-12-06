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
import java.net.URI
import java.net.URLEncoder
import java.util.Locale
import javax.net.ssl.HttpsURLConnection
import me.hlebkukleuski.fullfilestudio.net.Tls13Https
import org.json.JSONObject

class FirebaseRatingsClient(
    databaseUrl: String,
    private val auth: FirebaseAnonymousAuth,
    private val openConnection: (String) -> HttpsURLConnection = Tls13Https::open
) {
    private val baseUrl: String? = normalizeDatabaseUrl(databaseUrl)

    val isConfigured: Boolean get() = baseUrl != null && auth.isConfigured

    fun submit(stars: Int, appVersion: String): RatingSubmitResult {
        require(stars in 1..5) { "Rating must be between 1 and 5" }
        return when (val failure = write("PUT", RATINGS_NODE, buildPayload(stars, appVersion))) {
            null -> RatingSubmitResult.Submitted
            else -> RatingSubmitResult.Failed(failure)
        }
    }

    fun publishSponsor(name: String): SponsorSubmitResult {
        require(SponsorNames.normalize(name) == name) { "Sponsor name must be normalized" }
        return sponsorResult(write("PUT", SPONSORS_NODE, buildSponsorPayload(name)))
    }

    fun removeSponsor(): SponsorSubmitResult = sponsorResult(write("DELETE", SPONSORS_NODE, null))

    private fun sponsorResult(failure: SupportFailure?): SponsorSubmitResult = when (failure) {
        null -> SponsorSubmitResult.Submitted
        else -> SponsorSubmitResult.Failed(failure)
    }

    private fun write(method: String, node: String, payload: String?): SupportFailure? {
        val base = baseUrl ?: return SupportFailure.NOT_CONFIGURED
        repeat(2) { attempt ->
            val session = when (val result = auth.session()) {
                is FirebaseAnonymousAuth.Result.Success -> result.session
                is FirebaseAnonymousAuth.Result.Failure -> return result.reason
            }
            val url = "$base/$node/${session.uid}.json?auth=${URLEncoder.encode(session.idToken, Charsets.UTF_8.name())}"
            when (val outcome = send(url, method, payload)) {
                Outcome.Ok -> return null
                Outcome.TokenRejected -> if (attempt == 0) auth.invalidateIdToken() else return SupportFailure.REJECTED
                is Outcome.Failed -> return outcome.reason
            }
        }
        return SupportFailure.REJECTED
    }

    private sealed interface Outcome {
        data object Ok : Outcome
        data object TokenRejected : Outcome
        data class Failed(val reason: SupportFailure) : Outcome
    }

    private fun send(url: String, method: String, payload: String?): Outcome {
        val body = payload?.toByteArray(Charsets.UTF_8)
        val connection = try {
            openConnection(url)
        } catch (_: IOException) {
            return Outcome.Failed(SupportFailure.NETWORK)
        }
        return try {
            connection.requestMethod = method
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.setRequestProperty("Accept", "application/json")
            if (body != null) {
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(body.size)
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.outputStream.use { it.write(body) }
            }
            when (val code = connection.responseCode) {
                HttpURLConnection.HTTP_OK, HttpURLConnection.HTTP_NO_CONTENT -> Outcome.Ok
                HttpURLConnection.HTTP_UNAUTHORIZED, HttpURLConnection.HTTP_FORBIDDEN ->
                    if (isTokenError(connection.errorStream)) Outcome.TokenRejected else Outcome.Failed(SupportFailure.REJECTED)
                HttpURLConnection.HTTP_BAD_REQUEST -> Outcome.Failed(SupportFailure.REJECTED)
                HttpURLConnection.HTTP_NOT_FOUND -> Outcome.Failed(SupportFailure.NOT_CONFIGURED)
                else -> Outcome.Failed(if (code >= 500) SupportFailure.UNAVAILABLE else SupportFailure.REJECTED)
            }
        } catch (_: IOException) {
            Outcome.Failed(SupportFailure.NETWORK)
        } catch (_: SecurityException) {
            Outcome.Failed(SupportFailure.NETWORK)
        } finally {
            connection.disconnect()
        }
    }

    private fun isTokenError(stream: InputStream?): Boolean {
        stream ?: return false
        val text = stream.use { input ->
            val buffer = ByteArrayOutputStream()
            val chunk = ByteArray(1024)
            while (buffer.size() < MAX_ERROR_BYTES) {
                val read = input.read(chunk)
                if (read < 0) break
                buffer.write(chunk, 0, read)
            }
            buffer.toString(Charsets.UTF_8.name())
        }
        val lower = text.lowercase(Locale.ROOT)
        return "token" in lower || "expired" in lower
    }

    companion object {
        const val RATINGS_NODE = "ratings"
        const val SPONSORS_NODE = "sponsors"
        private const val TIMEOUT_MS = 12_000
        private const val MAX_VERSION_LENGTH = 32
        private const val MAX_ERROR_BYTES = 4 * 1024

        fun normalizeDatabaseUrl(raw: String): String? {
            val parsed = try { URI(raw.trim()) } catch (_: Throwable) { return null }
            if (!parsed.scheme.equals("https", ignoreCase = true)) return null
            if (parsed.userInfo != null || parsed.query != null || parsed.fragment != null) return null
            if (parsed.port != -1 && parsed.port != 443) return null
            val path = parsed.rawPath.orEmpty()
            if (path.isNotEmpty() && path != "/") return null
            val host = parsed.host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return null
            if (!Tls13Https.isFirebaseDatabaseHost(host)) return null
            return "https://$host"
        }

        fun buildSponsorPayload(name: String): String = JSONObject()
            .put("name", name)
            .put("since", JSONObject().put(".sv", "timestamp"))
            .toString()

        fun buildPayload(stars: Int, appVersion: String): String = JSONObject()
            .put("stars", stars)
            .put("version", appVersion.take(MAX_VERSION_LENGTH))
            .put("updatedAt", JSONObject().put(".sv", "timestamp"))
            .toString()
    }
}
