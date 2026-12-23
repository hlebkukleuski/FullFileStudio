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

package me.hlebkukleuski.fullfilestudio

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.provider.Settings
import androidx.compose.runtime.Stable
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.hlebkukleuski.fullfilestudio.core.engine.ServerEndpoints
import me.hlebkukleuski.fullfilestudio.net.Tls13Https
import org.json.JSONObject

@Stable
class StandaloneUpdateManager(
    private val appContext: Context,
    private val scope: CoroutineScope
) {
    companion object {
        private const val MAX_APK_SIZE_BYTES = 512L * 1024L * 1024L
        private const val RELEASE_HOST = "github.com"
        private const val RELEASE_PATH_PREFIX = "/hlebkukleuski/FullFileStudio/releases/download/"
        private val ALLOWED_DOWNLOAD_HOSTS = setOf(
            "github.com",
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com",
            "github-releases.githubusercontent.com"
        )

        internal fun isAllowedReleaseUrl(url: String): Boolean {
            val parsed = try { URI(url.trim()) } catch (_: Throwable) { return false }
            if (!parsed.scheme.equals("https", ignoreCase = true)) return false
            if (!parsed.host.equals(RELEASE_HOST, ignoreCase = true)) return false
            if (parsed.userInfo != null) return false
            val rawPath = parsed.rawPath ?: return false
            if (rawPath.contains("..") || rawPath.contains("//")) return false
            val path = parsed.normalize().path ?: return false
            if (!path.startsWith(RELEASE_PATH_PREFIX)) return false
            return path.endsWith(".apk", ignoreCase = true)
        }

        internal fun isAllowedRedirectUrl(url: String): Boolean {
            val parsed = try { URI(url.trim()) } catch (_: Throwable) { return false }
            if (!parsed.scheme.equals("https", ignoreCase = true)) return false
            if (parsed.userInfo != null) return false
            val host = parsed.host?.lowercase(Locale.ROOT) ?: return false
            return host in ALLOWED_DOWNLOAD_HOSTS
        }

        internal fun isValidSha256Hex(candidate: String?): Boolean =
            candidate != null && candidate.length == 64 && candidate.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

        internal fun verifyChecksumStrict(expectedSha256: String?, actualSha256: String) {
            if (!isValidSha256Hex(expectedSha256)) {
                throw SecurityException("Release manifest is missing a valid 64-character SHA-256 digest.")
            }
            if (!expectedSha256!!.equals(actualSha256, ignoreCase = true)) {
                throw SecurityException("APK SHA-256 checksum mismatch.")
            }
        }

        internal fun sha256Hex(digest: ByteArray): String =
            digest.joinToString("") { "%02x".format(Locale.US, it) }

        internal fun parseAndValidateManifest(jsonBody: String): StandaloneReleaseInfo {
            val json = JSONObject(jsonBody)
            val remoteCode = json.optInt("versionCode", -1)
            val remoteName = json.optString("versionName", "").trim()
            val apkUrl = json.optString("apkUrl", "").trim()
            val notes = json.optString("releaseNotes", "").trim()
            val sha256 = json.optString("sha256", "").trim().lowercase(Locale.ROOT)

            if (remoteCode <= 0 || remoteName.isEmpty()) {
                throw SecurityException("Release manifest is missing versionCode or versionName.")
            }
            if (!isAllowedReleaseUrl(apkUrl)) {
                throw SecurityException("Release manifest apkUrl is not on the official GitHub Releases allowlist.")
            }
            if (!isValidSha256Hex(sha256)) {
                throw SecurityException("Release manifest is missing a valid 64-character SHA-256 digest.")
            }
            return StandaloneReleaseInfo(
                versionCode = remoteCode,
                versionName = remoteName,
                apkUrl = apkUrl,
                releaseNotes = notes,
                sha256 = sha256
            )
        }

        private const val MAX_MANIFEST_BYTES = 128 * 1024

        internal fun readBoundedUtf8(stream: java.io.InputStream, maxBytes: Int = MAX_MANIFEST_BYTES): String {
            val out = java.io.ByteArrayOutputStream(minOf(4096, maxBytes))
            val buf = ByteArray(4096)
            var total = 0
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) {
                    throw SecurityException("Release manifest exceeds maximum allowed size ($maxBytes bytes).")
                }
                out.write(buf, 0, n)
            }
            return out.toString(Charsets.UTF_8.name())
        }

        internal fun signaturesMatch(
            installed: Array<Signature>?,
            candidate: Array<Signature>?,
            requireAllSignersMatch: Boolean = false
        ): Boolean {
            if (installed.isNullOrEmpty() || candidate.isNullOrEmpty()) return false
            val installedBytes = installed.map { it.toByteArray() }
            val candidateBytes = candidate.map { it.toByteArray() }
            if (requireAllSignersMatch || installedBytes.size > 1 || candidateBytes.size > 1) {
                if (installedBytes.size != candidateBytes.size) return false
                return installedBytes.all { inst -> candidateBytes.any { cand -> inst.contentEquals(cand) } } &&
                    candidateBytes.all { cand -> installedBytes.any { inst -> cand.contentEquals(inst) } }
            }
            val currentInstalled = installedBytes.last()
            return candidateBytes.any { cand -> currentInstalled.contentEquals(cand) }
        }
    }

    private val _state = MutableStateFlow(StandaloneUpdateUiState())
    val state: StateFlow<StandaloneUpdateUiState> = _state.asStateFlow()

    fun checkForUpdates(manual: Boolean = false) {
        if (!BuildConfig.ALLOW_CUSTOM_SERVER_DOWNLOADS) return
        if (_state.value.isChecking || _state.value.isDownloading) return

        scope.launch(Dispatchers.IO) {
            _state.update { it.copy(isChecking = true, errorText = null, isUpToDate = false) }
            var conn: HttpURLConnection? = null
            try {
                conn = Tls13Https.open("${ServerEndpoints.baseUrl}/version.json").apply {
                    instanceFollowRedirects = false
                    connectTimeout = 5000
                    readTimeout = 5000
                    requestMethod = "GET"
                    setRequestProperty("Accept", "application/json")
                }
                val code = conn.responseCode
                if (code !in 200..299) {
                    _state.update { it.copy(isChecking = false) }
                    return@launch
                }
                val contentLength = conn.contentLengthLong
                if (contentLength > MAX_MANIFEST_BYTES) {
                    throw SecurityException("Release manifest Content-Length exceeds limit.")
                }
                val body = conn.inputStream.use { readBoundedUtf8(it, MAX_MANIFEST_BYTES) }

                val manifest = parseAndValidateManifest(body)
                if (manifest.versionCode > BuildConfig.VERSION_CODE) {
                    _state.update {
                        it.copy(
                            isChecking = false,
                            isUpToDate = false,
                            availableRelease = manifest
                        )
                    }
                } else {
                    _state.update {
                        it.copy(
                            isChecking = false,
                            isUpToDate = manual
                        )
                    }
                }
            } catch (_: Throwable) {
                _state.update { it.copy(isChecking = false) }
            } finally {
                try { conn?.disconnect() } catch (_: Throwable) {}
            }
        }
    }

    fun dismissDialog() {
        if (_state.value.isDownloading) return
        _state.update { it.copy(availableRelease = null, errorText = null) }
    }

    private fun verifyDownloadedApk(apkFile: File, expectedSha256: String?, actualSha256: String) {
        verifyChecksumStrict(expectedSha256, actualSha256)
        val pm = appContext.packageManager
        val archiveInfo = pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)
            ?: throw SecurityException("Downloaded file is not a valid Android APK.")
        if (archiveInfo.packageName != appContext.packageName) {
            throw SecurityException("APK package name mismatch: ${archiveInfo.packageName}")
        }
        val installedInfo = pm.getPackageInfo(appContext.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        if (archiveInfo.longVersionCode <= installedInfo.longVersionCode) {
            throw SecurityException("Downloaded APK version is not newer than installed version.")
        }
        val installedSigningInfo = installedInfo.signingInfo
        val archiveSigningInfo = archiveInfo.signingInfo
        val hasMultiSigner = installedSigningInfo?.hasMultipleSigners() == true ||
            archiveSigningInfo?.hasMultipleSigners() == true
        val installedSigs = installedSigningInfo?.let { info ->
            if (info.hasMultipleSigners()) info.apkContentsSigners else info.signingCertificateHistory
        }
        val archiveSigs = archiveSigningInfo?.let { info ->
            if (info.hasMultipleSigners()) info.apkContentsSigners else info.signingCertificateHistory
        }
        if (!signaturesMatch(installedSigs, archiveSigs, requireAllSignersMatch = hasMultiSigner)) {
            throw SecurityException("APK signing certificate does not match installed application.")
        }
    }

    fun downloadAndInstall() {
        val release = _state.value.availableRelease ?: return
        if (_state.value.isDownloading) return

        if (!appContext.packageManager.canRequestPackageInstalls()) {
            try {
                val permIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    "package:${appContext.packageName}".toUri()
                ).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                appContext.startActivity(permIntent)
            } catch (_: Throwable) {}
            return
        }

        scope.launch(Dispatchers.IO) {
            _state.update { it.copy(isDownloading = true, downloadProgress = 0f, errorText = null) }
            val updatesDir = File(appContext.cacheDir, "updates").apply { mkdirs() }
            val apkFile = File(updatesDir, "fullfilestudio-update.apk")
            try {
                if (!isAllowedReleaseUrl(release.apkUrl)) {
                    throw SecurityException("Untrusted release download URL.")
                }
                if (apkFile.exists()) apkFile.delete()

                var currentUrl = release.apkUrl
                var conn: HttpURLConnection? = null
                for (redirect in 0..5) {
                    if (!isAllowedRedirectUrl(currentUrl)) {
                        throw SecurityException("Redirect to untrusted host blocked.")
                    }
                    val c = Tls13Https.open(currentUrl).apply {
                        instanceFollowRedirects = false
                        connectTimeout = 10000
                        readTimeout = 20000
                        requestMethod = "GET"
                    }
                    val status = c.responseCode
                    if (status in setOf(301, 302, 303, 307, 308)) {
                        val nextLoc = c.getHeaderField("Location")
                        c.disconnect()
                        if (nextLoc.isNullOrBlank()) throw IllegalStateException("Empty redirect")
                        currentUrl = URL(URL(currentUrl), nextLoc).toString()
                    } else {
                        conn = c
                        break
                    }
                }

                val activeConn = conn ?: throw IllegalStateException("Unable to connect to release server")
                if (activeConn.responseCode !in 200..299) {
                    activeConn.disconnect()
                    throw IllegalStateException("HTTP ${activeConn.responseCode}")
                }

                val totalBytes = activeConn.contentLengthLong
                if (totalBytes > MAX_APK_SIZE_BYTES) {
                    activeConn.disconnect()
                    throw SecurityException("APK size exceeds limit.")
                }

                val sha256Digest = MessageDigest.getInstance("SHA-256")
                activeConn.inputStream.use { input ->
                    apkFile.outputStream().use { output ->
                        val buf = ByteArray(16384)
                        var downloaded = 0L
                        while (true) {
                            val r = input.read(buf)
                            if (r <= 0) break
                            downloaded += r
                            if (downloaded > MAX_APK_SIZE_BYTES) {
                                throw SecurityException("APK download exceeded maximum allowed size.")
                            }
                            sha256Digest.update(buf, 0, r)
                            output.write(buf, 0, r)
                            if (totalBytes > 0L) {
                                val pct = (downloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 0.99f)
                                _state.update { it.copy(downloadProgress = pct) }
                            }
                        }
                        output.flush()
                    }
                }
                activeConn.disconnect()

                verifyDownloadedApk(apkFile, release.sha256, sha256Hex(sha256Digest.digest()))

                val apkUri = FileProvider.getUriForFile(
                    appContext,
                    "${appContext.packageName}.fileprovider",
                    apkFile
                )
                val installIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(apkUri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }

                withContext(Dispatchers.Main) {
                    _state.update {
                        it.copy(
                            isDownloading = false,
                            downloadProgress = 1f,
                            availableRelease = null
                        )
                    }
                    appContext.startActivity(installIntent)
                }
            } catch (e: Throwable) {
                try { if (apkFile.exists()) apkFile.delete() } catch (_: Throwable) {}
                _state.update {
                    it.copy(
                        isDownloading = false,
                        errorText = e.localizedMessage ?: "Download failed"
                    )
                }
            }
        }
    }
}
