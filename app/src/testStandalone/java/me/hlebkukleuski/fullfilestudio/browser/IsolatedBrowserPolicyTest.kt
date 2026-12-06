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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class IsolatedBrowserPolicyTest {

    @Test
    fun desktopUserAgentDropsMobileAndAndroidPlatformTokens() {
        val mobile = "Mozilla/5.0 (Linux; Android 16; Pixel 9 Build/AP4A; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/141.0.0.0 Mobile Safari/537.36"
        val desktop = IsolatedWebSession.desktopUserAgent(mobile)
        assertFalse(desktop.contains("Android"))
        assertFalse(desktop.contains("Mobile"))
        assertTrue(desktop.contains("(X11; Linux x86_64)"))
        assertEquals("", IsolatedWebSession.desktopUserAgent(""))
    }

    @Test
    fun standaloneOpenerOnlyAcceptsWebUrls() {
        val opener = FlavorLinkOpener()
        assertTrue(opener.opensInIsolatedBrowser)
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        assertFalse(opener.open(context, "javascript:alert(1)"))
        assertFalse(opener.open(context, "file:///data/data/x"))
        assertTrue(opener.open(context, "https://example.com"))
        val started = org.robolectric.Shadows.shadowOf(context as android.app.Application).nextStartedActivity
        assertEquals(IsolatedBrowserActivity::class.java.name, started.component?.className)
        assertEquals("https://example.com", started.getStringExtra(IsolatedBrowserActivity.EXTRA_URL))
    }
}
