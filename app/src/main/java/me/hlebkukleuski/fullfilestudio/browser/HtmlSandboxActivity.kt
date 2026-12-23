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

package me.hlebkukleuski.fullfilestudio.browser

import android.content.Context
import android.content.Intent
import android.graphics.Color as AndroidColor
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.core.view.WindowCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import java.util.Locale
import kotlin.math.roundToInt
import me.hlebkukleuski.fullfilestudio.data.settings.AppLanguage
import me.hlebkukleuski.fullfilestudio.data.settings.AppThemeMode
import me.hlebkukleuski.fullfilestudio.ui.browser.HtmlSandboxScreen
import me.hlebkukleuski.fullfilestudio.ui.browser.LocalLinkOpener
import me.hlebkukleuski.fullfilestudio.ui.theme.AppPalette
import me.hlebkukleuski.fullfilestudio.ui.theme.FullFileStudioSandboxTheme
import me.hlebkukleuski.fullfilestudio.ui.theme.LocalAppPalette
import me.hlebkukleuski.fullfilestudio.ui.theme.LocalAppStrings

/**
 * Retains the decoded HTML payload and user toggles across Activity configuration-change
 * recreations (`fontScale`, `density`, split-screen) without retaining any Activity/WebView
 * reference and without re-reading the one-shot IPC Binder.
 */
internal class HtmlSandboxViewModel : ViewModel() {
    var htmlSource: String? = null
    var documentTitle: String = ""
    var javascriptEnabled: Boolean = true
    var forceAppTheme: Boolean = false
    var textZoom: Int = 100
    var themeMode: AppThemeMode = AppThemeMode.AS_IN_PHONE
    var language: AppLanguage = AppLanguage.EN

    override fun onCleared() {
        htmlSource = null
    }
}

/**
 * Dedicated zero-network, kernel-seccomp Activity hosted in `android:process=":html_sandbox"` for
 * interactive HTML/MHTML rendering with JavaScript enabled.
 *
 * Security boundaries:
 * - Runs in `:html_sandbox` where `FullFileStudioApp.onCreate()` installs a kernel Seccomp-BPF
 *   TSYNC filter blocking all non-`AF_UNIX` sockets (`AF_INET`, `AF_INET6`, `AF_NETLINK`,
 *   `AF_PACKET`, etc.), `execve`, `ptrace`, and `io_uring`.
 * - Receives document bytes solely via a UID-verified one-shot `IBinder` backed by kernel read-only
 *   `SharedMemory` (`PROT_READ`), holding zero `content://` URI grants, zero file paths, zero
 *   `AppContainer` state, and zero `SharedPreferences` reads.
 * - Wipes all WebView storage/cookies/cache on start and on destroy.
 */
class HtmlSandboxActivity : ComponentActivity() {

    private var session: HtmlSandboxSession? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val viewModel = ViewModelProvider(this)[HtmlSandboxViewModel::class.java]
        val htmlSource = viewModel.htmlSource ?: extractPayloadHtml(intent)?.also { loaded ->
            viewModel.htmlSource = loaded
            viewModel.documentTitle = intent?.getStringExtra(EXTRA_TITLE).orEmpty()
            viewModel.javascriptEnabled = intent?.getBooleanExtra(EXTRA_INITIAL_JS, true) ?: true
            viewModel.themeMode = intent?.getStringExtra(EXTRA_THEME_MODE)?.let(AppThemeMode::fromId)
                ?: AppThemeMode.AS_IN_PHONE
            viewModel.language = AppLanguage.fromCode(intent?.getStringExtra(EXTRA_LANGUAGE))
        }
        if (htmlSource == null) {
            finish()
            return
        }

        enableEdgeToEdge()

        setContent {
            FullFileStudioSandboxTheme(
                themeMode = viewModel.themeMode,
                language = viewModel.language
            ) {
                val palette = LocalAppPalette.current
                val strings = LocalAppStrings.current
                val linkOpener = remember { FlavorLinkOpener() }
                SideEffect {
                    val controller = WindowCompat.getInsetsController(window, window.decorView)
                    controller.isAppearanceLightStatusBars = !palette.isDark
                    controller.isAppearanceLightNavigationBars = !palette.isDark
                }
                val activeSession = remember {
                    val colors = extractPaletteColors(palette)
                    HtmlSandboxSession(
                        context = this@HtmlSandboxActivity,
                        isDarkTheme = palette.isDark,
                        bgHex = colors.bgHex,
                        fgHex = colors.fgHex,
                        accentHex = colors.accentHex,
                        canvasBackgroundArgb = colors.canvasArgb,
                        initialJavascriptEnabled = viewModel.javascriptEnabled,
                        initialForceAppTheme = viewModel.forceAppTheme,
                        initialTextZoom = viewModel.textZoom
                    ).also { session = it }
                }
                LaunchedEffect(strings) {
                    activeSession.downloadBlockedMessage = strings.browserDownloadsBlocked
                }
                LaunchedEffect(palette) {
                    val colors = extractPaletteColors(palette)
                    activeSession.updateThemeColors(
                        isDarkTheme = palette.isDark,
                        bgHex = colors.bgHex,
                        fgHex = colors.fgHex,
                        accentHex = colors.accentHex,
                        canvasBackgroundArgb = colors.canvasArgb
                    )
                }
                LaunchedEffect(
                    activeSession.javascriptEnabled,
                    activeSession.forceAppTheme,
                    activeSession.textZoom
                ) {
                    viewModel.javascriptEnabled = activeSession.javascriptEnabled
                    viewModel.forceAppTheme = activeSession.forceAppTheme
                    viewModel.textZoom = activeSession.textZoom
                }
                CompositionLocalProvider(LocalLinkOpener provides linkOpener) {
                    HtmlSandboxScreen(
                        session = activeSession,
                        htmlSource = htmlSource,
                        documentTitle = viewModel.documentTitle,
                        onClose = ::finish,
                        onViewSource = {
                            setResult(RESULT_VIEW_SOURCE)
                            finish()
                        }
                    )
                }
            }
        }
    }

    override fun onDestroy() {
        // Always tear down WebView bound to this Activity instance (including on config changes);
        // HtmlSandboxViewModel preserves htmlSource and user toggles for the recreated Activity.
        session?.destroy()
        session = null
        super.onDestroy()
    }

    private fun extractPayloadHtml(intent: Intent?): String? {
        if (intent == null) return null
        val payloadBundle = intent.getBundleExtra(EXTRA_PAYLOAD_BUNDLE)
        val binder = payloadBundle?.getBinder(KEY_PAYLOAD_BINDER)
        if (binder != null) {
            intent.removeExtra(EXTRA_PAYLOAD_BUNDLE)
            return OfflineHtmlSandboxDocument.takePayloadFromBinder(binder)
        }
        return intent.getStringExtra(EXTRA_HTML_INLINE)?.takeIf { it.isNotEmpty() }
    }

    private data class ResolvedSandboxColors(
        val bgHex: String,
        val fgHex: String,
        val accentHex: String,
        val canvasArgb: Int
    )

    private fun extractPaletteColors(palette: AppPalette): ResolvedSandboxColors {
        val bgR = (palette.canvasBackground.red * 255).roundToInt().coerceIn(0, 255)
        val bgG = (palette.canvasBackground.green * 255).roundToInt().coerceIn(0, 255)
        val bgB = (palette.canvasBackground.blue * 255).roundToInt().coerceIn(0, 255)
        val bgHex = String.format(Locale.US, "#%02X%02X%02X", bgR, bgG, bgB)
        val fgHex = String.format(
            Locale.US,
            "#%02X%02X%02X",
            (palette.primaryText.red * 255).roundToInt().coerceIn(0, 255),
            (palette.primaryText.green * 255).roundToInt().coerceIn(0, 255),
            (palette.primaryText.blue * 255).roundToInt().coerceIn(0, 255)
        )
        val accentHex = String.format(
            Locale.US,
            "#%02X%02X%02X",
            (palette.accent.red * 255).roundToInt().coerceIn(0, 255),
            (palette.accent.green * 255).roundToInt().coerceIn(0, 255),
            (palette.accent.blue * 255).roundToInt().coerceIn(0, 255)
        )
        return ResolvedSandboxColors(bgHex, fgHex, accentHex, AndroidColor.rgb(bgR, bgG, bgB))
    }

    companion object {
        const val EXTRA_PAYLOAD_BUNDLE = "me.hlebkukleuski.fullfilestudio.browser.EXTRA_HTML_PAYLOAD_BUNDLE"
        const val KEY_PAYLOAD_BINDER = "payload_binder"
        const val EXTRA_HTML_INLINE = "me.hlebkukleuski.fullfilestudio.browser.EXTRA_HTML_INLINE"
        const val EXTRA_TITLE = "me.hlebkukleuski.fullfilestudio.browser.EXTRA_HTML_TITLE"
        const val EXTRA_INITIAL_JS = "me.hlebkukleuski.fullfilestudio.browser.EXTRA_HTML_INITIAL_JS"
        const val EXTRA_THEME_MODE = "me.hlebkukleuski.fullfilestudio.browser.EXTRA_HTML_THEME_MODE"
        const val EXTRA_LANGUAGE = "me.hlebkukleuski.fullfilestudio.browser.EXTRA_HTML_LANGUAGE"
        const val RESULT_VIEW_SOURCE = 2001

        /**
         * Builds a cross-process Intent carrying a UID-verified, one-shot `IBinder` backed by a
         * kernel read-only `SharedMemory` (`PROT_READ`) segment (zero temp files, zero `content://`
         * URI grants, no 1 MB Binder limit, and fully compliant with `IActivityTaskManager` no-FD
         * Intent rules).
         */
        fun createLaunchIntent(
            context: Context,
            htmlSource: String,
            title: String,
            initialJavascriptEnabled: Boolean = true,
            themeMode: AppThemeMode = AppThemeMode.AS_IN_PHONE,
            language: AppLanguage = AppLanguage.EN
        ): Intent? {
            if (htmlSource.isEmpty()) return null
            val binder = OfflineHtmlSandboxDocument.createOneShotPayloadBinder(htmlSource) ?: return null
            val payloadBundle = Bundle(1).apply {
                putBinder(KEY_PAYLOAD_BINDER, binder)
            }
            return Intent(context, HtmlSandboxActivity::class.java)
                .putExtra(EXTRA_PAYLOAD_BUNDLE, payloadBundle)
                .putExtra(EXTRA_TITLE, title)
                .putExtra(EXTRA_INITIAL_JS, initialJavascriptEnabled)
                .putExtra(EXTRA_THEME_MODE, themeMode.id)
                .putExtra(EXTRA_LANGUAGE, language.code)
        }
    }
}
