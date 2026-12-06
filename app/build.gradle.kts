import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Properties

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

plugins {
    id("fullfilestudio.android.application")
    alias(libs.plugins.compose.compiler)
}

composeCompiler {
    reportsDestination = layout.buildDirectory.dir("compose_compiler")
    metricsDestination = layout.buildDirectory.dir("compose_compiler")
}

android {
    namespace = "me.hlebkukleuski.fullfilestudio"
    compileSdk = 37

    defaultConfig {
        applicationId = "me.hlebkukleuski.fullfilestudio"
        minSdk = 30
        targetSdk = 37
        versionCode = 5
        versionName = "1.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_25
        targetCompatibility = JavaVersion.VERSION_25
    }

    buildFeatures {
        aidl = true
        compose = true
        buildConfig = true
    }

    androidResources {
        noCompress += listOf("onnx", "ort")
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1,DEPENDENCIES,LICENSE*,NOTICE*}"
        }
    }

    fun quoted(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    val ratingsDatabaseUrl = "https://fullfile-studio-default-rtdb.asia-southeast1.firebasedatabase.app"
    val firebaseWebApiKey = "AIzaSyC_wwUtYBGKIie9ZMAkA_T8EOpoHl4jfUs"
    val githubSponsorsUrl = "https://github.com/sponsors/hlebkukleuski"
    val buyMeACoffeeUrl = "https://buymeacoffee.com/hlebkukleuski"
    val cryptoDonationWallets = linkedMapOf(
        "BTC" to "",
        "ETH" to "",
        "XMR" to "",
        "SOL" to "",
        "TON" to ""
    )

    flavorDimensions += "distribution"
    productFlavors {
        create("googlePlay") {
            dimension = "distribution"
            buildConfigField("boolean", "ALLOW_CUSTOM_SERVER_DOWNLOADS", "false")
            buildConfigField("String", "SERVER_BASE_URL", "\"https://hlebkukleuski.github.io/FullFileStudio\"")
            ndk {
                abiFilters += listOf("arm64-v8a", "x86_64")
            }
        }
        create("standalone") {
            dimension = "distribution"
            ndk {
                abiFilters += listOf("arm64-v8a", "x86_64")
            }
            buildConfigField("boolean", "ALLOW_CUSTOM_SERVER_DOWNLOADS", "true")
            buildConfigField("String", "SERVER_BASE_URL", "\"https://hlebkukleuski.github.io/FullFileStudio\"")
            buildConfigField("String", "RATINGS_DATABASE_URL", quoted(ratingsDatabaseUrl))
            buildConfigField("String", "FIREBASE_WEB_API_KEY", quoted(firebaseWebApiKey))
            buildConfigField("String", "DONATION_GITHUB_SPONSORS_URL", quoted(githubSponsorsUrl))
            buildConfigField("String", "DONATION_BUY_ME_A_COFFEE_URL", quoted(buyMeACoffeeUrl))
            buildConfigField(
                "String[]",
                "DONATION_CRYPTO_WALLETS",
                cryptoDonationWallets.entries.joinToString(prefix = "{", postfix = "}") { (ticker, address) ->
                    quoted("$ticker:$address")
                }
            )
        }
    }

    val keystoreCandidates = listOfNotNull(
        System.getenv("FFS_KEYSTORE_PROPERTIES")?.takeIf { it.isNotBlank() }?.let(::File),
        File(System.getProperty("user.home"), ".config/fullfilestudio/keystore.properties"),
        rootProject.file("keystore.properties")
    )
    val keystorePropertiesFile = keystoreCandidates.firstOrNull { it.isFile }
    val releaseSigningConfig = if (keystorePropertiesFile != null) {
        val props = Properties()
        keystorePropertiesFile.inputStream().use { stream -> props.load(stream) }
        val configuredStore = props.getProperty("storeFile") ?: "release-key.jks"
        val resolvedStoreFile = File(configuredStore).let { candidate ->
            if (candidate.isAbsolute) candidate else keystorePropertiesFile.parentFile.resolve(configuredStore)
        }
        if (resolvedStoreFile.isFile) {
            signingConfigs.create("release") {
                storeFile = resolvedStoreFile
                storePassword = props.getProperty("storePassword")
                keyAlias = props.getProperty("keyAlias")
                keyPassword = props.getProperty("keyPassword")
                enableV1Signing = false
                enableV2Signing = true
                enableV3Signing = true
            }
        } else {
            null
        }
    } else {
        null
    }

    signingConfigs.getByName("debug") {
        enableV1Signing = false
        enableV2Signing = true
        enableV3Signing = true
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
            ndk {
                abiFilters += listOf("arm64-v8a", "x86_64")
            }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            if (releaseSigningConfig != null) {
                signingConfig = releaseSigningConfig
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_25)
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.savedstate)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.foundation)
    implementation(libs.foundation.layout)
    implementation(libs.material3)
    implementation(libs.ui)
    implementation(libs.ui.graphics)
    implementation(libs.ui.tooling.preview)

    implementation(libs.androidx.appcompat)

    implementation(libs.androidx.collection)
    implementation(libs.androidx.profileinstaller)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)

    api(project(":core:engine-api"))
    implementation(project(":core:security"))
    implementation(project(":core:engine-media"))
    implementation(project(":core:engine-database"))
    implementation(project(":core:engine-document"))
    implementation(project(":features:office"))
    implementation(project(":features:cadvector"))
    implementation(project(":features:archives"))
    implementation(project(":features:gpl-engines"))

    implementation(libs.onnxruntime.android)

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.onnxruntime.jvm)

    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
}

afterEvaluate {
    val packageUniversalTask = tasks.findByName("packageStandaloneReleaseUniversalApk")
    val assembleReleaseTask = tasks.findByName("assembleStandaloneRelease")
    val redirectTask = tasks.findByName("createStandaloneReleaseApkListingFileRedirect")

    val appExt = extensions.getByType(com.android.build.api.dsl.ApplicationExtension::class.java)
    val vCode = appExt.defaultConfig.versionCode ?: 1
    val vName = appExt.defaultConfig.versionName ?: "0.9.0"

    val isPublishReleaseNotes = providers.gradleProperty("publishReleaseNotes")
        .map { it.equals("true", ignoreCase = true) }
        .orElse(false)
        .get()
    val isForceRepublish = providers.gradleProperty("forceRepublish")
        .map { it.equals("true", ignoreCase = true) }
        .orElse(false)
        .get()
    val docsVersionFile = rootProject.file("docs/version.json")
    val docsIndexFile = rootProject.file("docs/index.html")
    val docsChangelogFile = rootProject.file("docs/changelog.html")
    val changelogFile = rootProject.file("CHANGELOG.txt")
    val releaseNotesFile = rootProject.file("RELEASE_NOTES.txt")
    val standaloneReleaseApkFile = layout.buildDirectory.file("outputs/apk/standalone/release/app-standalone-release.apk")

    fun escapeJson(raw: String): String = buildString(raw.length + 16) {
        for (ch in raw) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) append("\\u%04x".format(ch.code)) else append(ch)
            }
        }
    }

    fun escapeHtml(raw: String): String = raw
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&#39;")

    fun sha256HexOf(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(65536)
            while (true) {
                val r = input.read(buf)
                if (r <= 0) break
                md.update(buf, 0, r)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    val generateVersionJsonTask = tasks.register("generateVersionJson") {
        inputs.property("versionCode", vCode)
        inputs.property("versionName", vName)
        inputs.property("isPublishReleaseNotes", isPublishReleaseNotes)
        inputs.property("isForceRepublish", isForceRepublish)

        doLast {
            if (!isPublishReleaseNotes) {
                logger.lifecycle("publishReleaseNotes=false: skipping CHANGELOG and docs/version.json update.")
                return@doLast
            }
            val builtApk = standaloneReleaseApkFile.get().asFile
            require(builtApk.isFile) {
                "Standalone release APK not found at ${builtApk.absolutePath}; run :app:assembleStandaloneRelease first."
            }
            val apkSha256 = sha256HexOf(builtApk)
            if (docsVersionFile.exists()) {
                val published = docsVersionFile.readText()
                val publishedCode = Regex(""""versionCode"\s*:\s*(\d+)""").find(published)?.groupValues?.get(1)?.toIntOrNull()
                val publishedName = Regex(""""versionName"\s*:\s*"([^"]*)"""").find(published)?.groupValues?.get(1)
                val publishedSha = Regex(""""sha256"\s*:\s*"([0-9a-fA-F]*)"""").find(published)?.groupValues?.get(1)?.lowercase(Locale.ROOT)
                if (publishedCode != null && vCode < publishedCode) {
                    throw GradleException(
                        "docs/version.json already publishes versionCode $publishedCode ($publishedName); refusing to publish older versionCode $vCode."
                    )
                }
                val sameVersion = publishedCode == vCode || publishedName == vName
                if (sameVersion && publishedSha != null && publishedSha != apkSha256 && !isForceRepublish) {
                    throw GradleException(
                        "Version $vName (code $vCode) is already published in docs/version.json with SHA-256 $publishedSha, " +
                            "but this build produced $apkSha256. Republishing would break in-app updates for users who " +
                            "already downloaded the released APK. Bump versionCode/versionName for a new release, or pass " +
                            "-PforceRepublish=true only if the released APK on GitHub will be replaced with this exact file."
                    )
                }
            }
            val releaseLines = if (releaseNotesFile.exists()) releaseNotesFile.readText().lines().map { it.trim() } else emptyList()
            val customRelNotes = releaseLines.firstOrNull { it.isNotBlank() && !it.startsWith("- ") } ?: ""
            val releaseBullets = releaseLines.filter { it.startsWith("- ") }.map { it.removePrefix("- ").trim() }.filter { it.isNotEmpty() }
            val relNotesText = if (customRelNotes.isNotEmpty()) customRelNotes else "FullFileStudio v$vName Release"

            if (docsVersionFile.exists()) {
                docsVersionFile.writeText(
                    """{
  "applicationId": "me.hlebkukleuski.fullfilestudio",
  "license": "GPL-3.0-or-later",
  "versionCode": $vCode,
  "versionName": "${escapeJson(vName)}",
  "apkUrl": "https://github.com/hlebkukleuski/FullFileStudio/releases/download/v${escapeJson(vName)}/fullfilestudio-v${escapeJson(vName)}-imp-release.apk",
  "sha256": "$apkSha256",
  "releaseNotes": "${escapeJson(relNotesText)}"
}
"""
                )
            }
            if (docsIndexFile.exists()) {
                val oldHtml = docsIndexFile.readText()
                val updatedHtml = oldHtml.replace(
                    Regex("""https://github\.com/hlebkukleuski/FullFileStudio/releases/(?:latest/download|download/v[0-9.]+)/fullfilestudio-v[0-9.]+-(?:hashtagfreeinternet|imp)-release\.apk"""),
                    "https://github.com/hlebkukleuski/FullFileStudio/releases/download/v${vName}/fullfilestudio-v${vName}-imp-release.apk"
                ).replace(
                    Regex("""https://github\.com/hlebkukleuski/FullFileStudio/releases/latest/download/fullfilestudio-[a-z0-9.\-]+\.apk"""),
                    "https://github.com/hlebkukleuski/FullFileStudio/releases/download/v${vName}/fullfilestudio-v${vName}-imp-release.apk"
                )
                    .replace(Regex("""(<span class="mono" data-release-version>)v[0-9.]+(</span>)"""), "\$1v$vName\$2")
                    .replace(Regex("""(<span id="release-version-badge" class="verify-badge">)[^<]*(</span>)"""), "\$1v$vName (code $vCode)\$2")
                    .replace(Regex("""(<code id="release-sha256" class="checksum-value">)[0-9a-f]*(</code>)"""), "\$1$apkSha256\$2")
                    .replace(Regex("""(sha256sum fullfilestudio-v)[0-9.]+(-imp-release\.apk)"""), "\$1$vName\$2")
                docsIndexFile.writeText(updatedHtml)
            }
            if (changelogFile.exists()) {
                val dateStr = SimpleDateFormat("dd.MM.yyyy", Locale.US).format(Date())
                val newBlock = listOf("$vName - $dateStr - $relNotesText") + releaseBullets.map { "  - $it" }
                val lines = changelogFile.readText().lines()
                val start = lines.indexOfFirst { it.startsWith("$vName - ") }
                val updated = if (start >= 0) {
                    var end = start + 1
                    while (end < lines.size && lines[end].startsWith("  - ")) end++
                    lines.subList(0, start) + newBlock + lines.subList(end, lines.size)
                } else {
                    newBlock + lines
                }
                changelogFile.writeText(updated.joinToString("\n").trimEnd() + "\n")
            }

            if (docsChangelogFile.exists() && changelogFile.exists()) {
                data class ChangelogEntry(val version: String, val date: String, val summary: String, val bullets: MutableList<String>)
                val entries = mutableListOf<ChangelogEntry>()
                for (line in changelogFile.readText().lines()) {
                    if (line.startsWith("  - ")) {
                        entries.lastOrNull()?.bullets?.add(line.removePrefix("  - ").trim())
                    } else if (line.isNotBlank()) {
                        val parts = line.split(" - ", limit = 3)
                        entries += ChangelogEntry(
                            parts[0].trim(),
                            parts.getOrElse(1) { "" }.trim(),
                            parts.getOrElse(2) { "" }.trim(),
                            mutableListOf()
                        )
                    }
                }
                val cardsHtml = entries.joinToString("\n\n") { entry ->
                    val version = escapeHtml(entry.version)
                    buildString {
                        append("        <article class=\"changelog-card\">\n")
                        append("          <div class=\"changelog-top\">\n")
                        append("            <span class=\"version-tag\">v$version</span>\n")
                        append("            <span class=\"release-date\">${escapeHtml(entry.date)}</span>\n")
                        append("          </div>\n")
                        append("          <h2>FullFileStudio v$version Release</h2>\n")
                        append("          <p>${escapeHtml(entry.summary)}</p>\n")
                        if (entry.bullets.isNotEmpty()) {
                            append("          <ul>\n")
                            entry.bullets.forEach { append("            <li>${escapeHtml(it)}</li>\n") }
                            append("          </ul>\n")
                        }
                        append("        </article>")
                    }
                }
                val page = docsChangelogFile.readText()
                val startMarker = "<!-- changelog:start -->"
                val endMarker = "<!-- changelog:end -->"
                val startIndex = page.indexOf(startMarker)
                val endIndex = page.indexOf(endMarker)
                require(startIndex >= 0 && endIndex > startIndex) {
                    "docs/changelog.html must contain $startMarker and $endMarker around the release list"
                }
                docsChangelogFile.writeText(
                    page.substring(0, startIndex + startMarker.length) + "\n" + cardsHtml + "\n        " + page.substring(endIndex)
                )
            }
        }
    }

    if (isPublishReleaseNotes) {
        assembleReleaseTask?.finalizedBy(generateVersionJsonTask)
    }

    if (assembleReleaseTask != null) {
        val targetReleaseDir = layout.buildDirectory.dir("outputs/apk/standalone/release").get().asFile
        val copyUniversalApk = tasks.register<Copy>("copyStandaloneUniversalReleaseApk") {
            from(targetReleaseDir) {
                include("app-standalone-release.apk")
            }
            into(targetReleaseDir)
            rename { "fullfilestudio-v${vName}-imp-release.apk" }
        }
        assembleReleaseTask.finalizedBy(copyUniversalApk)
        redirectTask?.mustRunAfter(copyUniversalApk)
    }

    val bundleGooglePlayReleaseTask = tasks.findByName("bundleGooglePlayRelease")
    if (bundleGooglePlayReleaseTask != null) {
        val targetAabDir = layout.buildDirectory.dir("outputs/bundle/googlePlayRelease").get().asFile
        val copyGooglePlayAab = tasks.register<Copy>("copyGooglePlayReleaseAab") {
            from(targetAabDir) {
                include("app-googlePlay-release.aab")
            }
            into(targetAabDir)
            rename { "fullfilestudio-v${vName}-googlePlay-release.aab" }
        }
        bundleGooglePlayReleaseTask.finalizedBy(copyGooglePlayAab)
        tasks.findByName("produceGooglePlayReleaseBundleIdeListingFile")?.mustRunAfter(copyGooglePlayAab)
    }

    tasks.register<Exec>("verifyReleaseBinaryCompliance") {
        group = "verification"
        description = "Verifies Google Play DEX/manifest isolation, ART Baseline Profile packaging, release signing, and 16 KB ELF alignment."
        workingDir = rootProject.projectDir
        commandLine("python3", "scripts/verify_play_isolation_and_alignment.py")
        tasks.findByName("assembleGooglePlayRelease")?.let { dependsOn(it) }
        tasks.findByName("assembleStandaloneRelease")?.let { dependsOn(it) }
        tasks.findByName("bundleGooglePlayRelease")?.let { dependsOn(it) }
    }
}