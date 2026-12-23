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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class WebLinksTest {

    @Test
    fun onlyHttpAndHttpsWithHostAreOpenable() {
        assertEquals("https://example.com/a?b=1", WebLinks.normalizeWebUrl("  https://example.com/a?b=1 "))
        assertEquals("http://example.com", WebLinks.normalizeWebUrl("http://example.com"))
        assertNull(WebLinks.normalizeWebUrl("javascript:alert(1)"))
        assertNull(WebLinks.normalizeWebUrl("file:///sdcard/secret.txt"))
        assertNull(WebLinks.normalizeWebUrl("content://com.example/x"))
        assertNull(WebLinks.normalizeWebUrl("intent://scan/#Intent;scheme=zxing;end"))
        assertNull(WebLinks.normalizeWebUrl("data:text/html,<b>x</b>"))
        assertNull(WebLinks.normalizeWebUrl("mailto:someone@example.com"))
        assertNull(WebLinks.normalizeWebUrl("https:///nohost"))
        assertNull(WebLinks.normalizeWebUrl(""))
        assertNull(WebLinks.normalizeWebUrl(null))
        assertNull(WebLinks.normalizeWebUrl("https://example.com/" + "a".repeat(9000)))
        assertTrue(WebLinks.isWebUrl("HTTPS://EXAMPLE.COM"))
        assertFalse(WebLinks.isWebUrl("ftp://example.com"))
    }

    @Test
    fun displayHostStripsWww() {
        assertEquals("example.com", WebLinks.displayHost("https://www.example.com/path"))
        assertEquals("iana.org", WebLinks.displayHost("https://iana.org/help"))
    }

    @Test
    fun backslashAuthoritySpoofingIsRejectedAndDisplayHostMatchesWhatwg() {
        val spoofed = "https://attacker.example\\@trusted.example/path"
        assertNull("Backslash authority differential must be rejected by normalizeWebUrl", WebLinks.normalizeWebUrl(spoofed))
        assertFalse("Spoofed backslash URL must not be marked openable", WebLinks.isWebUrl(spoofed))
        assertEquals("displayHost must resolve WHATWG host (attacker.example), never trusted.example", "attacker.example", WebLinks.displayHost(spoofed))
    }

    @Test
    fun browserProcessIsDetectedBySuffix() {
        assertTrue(BrowserProcess.isBrowserProcess("me.hlebkukleuski.fullfilestudio:browser"))
        assertFalse(BrowserProcess.isBrowserProcess("me.hlebkukleuski.fullfilestudio"))
        assertFalse(BrowserProcess.isBrowserProcess("me.hlebkukleuski.fullfilestudio:render"))
        assertFalse(BrowserProcess.isBrowserProcess(null))
    }
}
