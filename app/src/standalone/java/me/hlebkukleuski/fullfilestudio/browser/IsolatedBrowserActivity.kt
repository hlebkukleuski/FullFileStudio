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

import me.hlebkukleuski.fullfilestudio.data.support.SupportStateRepository
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.core.net.toUri
import androidx.core.view.WindowCompat
import me.hlebkukleuski.fullfilestudio.data.settings.AppSettingsManager
import me.hlebkukleuski.fullfilestudio.data.settings.AppThemeMode
import me.hlebkukleuski.fullfilestudio.ui.browser.IsolatedBrowserScreen
import me.hlebkukleuski.fullfilestudio.ui.theme.FullFileStudioTheme
import me.hlebkukleuski.fullfilestudio.ui.theme.LocalAppPalette
import me.hlebkukleuski.fullfilestudio.ui.theme.LocalAppStrings

class IsolatedBrowserActivity : ComponentActivity() {

    private lateinit var session: IsolatedWebSession

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val startUrl = WebLinks.normalizeWebUrl(intent?.getStringExtra(EXTRA_URL))
        if (startUrl == null) {
            finish()
            return
        }
        enableEdgeToEdge()
        val settingsManager = AppSettingsManager(this)
        intent?.getStringExtra(EXTRA_THEME_MODE)?.let { modeId ->
            settingsManager.setThemeMode(AppThemeMode.fromId(modeId))
        }
        intent?.getStringExtra(EXTRA_LANGUAGE_CODE)?.let { langCode ->
            settingsManager.setLanguage(me.hlebkukleuski.fullfilestudio.data.settings.AppLanguage.fromCode(langCode))
        }
        val systemDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val dark = when (settingsManager.themeMode.value) {
            AppThemeMode.DARK -> true
            AppThemeMode.LIGHT -> false
            AppThemeMode.AS_IN_PHONE -> systemDark
        }
        session = IsolatedWebSession(this, dark)
        setContent {
            FullFileStudioTheme(settingsManager = settingsManager, supportState = SupportStateRepository(this)) {
                val palette = LocalAppPalette.current
                val strings = LocalAppStrings.current
                SideEffect {
                    val controller = WindowCompat.getInsetsController(window, window.decorView)
                    controller.isAppearanceLightStatusBars = !palette.isDark
                    controller.isAppearanceLightNavigationBars = !palette.isDark
                }
                LaunchedEffect(strings) { session.downloadBlockedMessage = strings.browserDownloadsBlocked }
                IsolatedBrowserScreen(
                    session = session,
                    initialUrl = startUrl,
                    onClose = ::finish,
                    onOpenInSystemBrowser = ::openInSystemBrowser
                )
            }
        }
    }

    private fun openInSystemBrowser(url: String) {
        val safe = WebLinks.normalizeWebUrl(url) ?: return
        val intent = Intent(Intent.ACTION_VIEW, safe.toUri()).addCategory(Intent.CATEGORY_BROWSABLE)
        try {
            startActivity(Intent.createChooser(intent, null))
        } catch (_: ActivityNotFoundException) {
        }
    }

    override fun onDestroy() {
        if (::session.isInitialized) {
            session.destroy()
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_URL = "me.hlebkukleuski.fullfilestudio.browser.EXTRA_URL"
        const val EXTRA_THEME_MODE = "me.hlebkukleuski.fullfilestudio.browser.EXTRA_THEME_MODE"
        const val EXTRA_LANGUAGE_CODE = "me.hlebkukleuski.fullfilestudio.browser.EXTRA_LANGUAGE_CODE"

        fun createIntent(context: Context, url: String): Intent {
            val prefs = AppSettingsManager(context)
            return Intent(context, IsolatedBrowserActivity::class.java)
                .putExtra(EXTRA_URL, url)
                .putExtra(EXTRA_THEME_MODE, prefs.themeMode.value.id)
                .putExtra(EXTRA_LANGUAGE_CODE, prefs.language.value.code)
        }
    }
}
