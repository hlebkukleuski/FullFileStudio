/*
 * Copyright (C) 2026 Hleb Kukleuski <hlebkukleuskiprojectssupport@gmail.com>
 *
 * Dual-licensed under GPL-3.0-or-later and Commercial License.
 * See LICENSING.md and LICENSE in the repository root for details.
 */

package me.hlebkukleuski.fullfilestudio.core.document

import java.nio.charset.StandardCharsets
import java.util.Base64
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class MhtmlParserTest {

    @Test
    fun mhtmlParserPreservesJsCssNestedUrlsAndBoundarySafeReplacements() {
        val jsCode = "window.loadedFromMhtml = true;"
        val jsB64 = Base64.getEncoder().encodeToString(jsCode.toByteArray(StandardCharsets.UTF_8))
        val svgImg = "<svg xmlns='http://www.w3.org/2000/svg' width='10' height='10'></svg>"
        val imgB64 = Base64.getEncoder().encodeToString(svgImg.toByteArray(StandardCharsets.UTF_8))
        val mhtml = """
From: <Saved by Blink>
MIME-Version: 1.0
Content-Type: multipart/related; boundary="----=_NextPart_01"

------=_NextPart_01
Content-Type: text/html; charset=utf-8
Content-Location: https://example.com/docs/index.html

<!DOCTYPE html>
<html>
<head>
<link rel="stylesheet" href="https://example.com/docs/style.css">
<script src="https://example.com/docs/app.js"></script>
</head>
<body>
<img src="https://example.com/docs/logo.png">
<p data-name="extra-logo.png">Keep untouched</p>
</body>
</html>

------=_NextPart_01
Content-Type: text/css; charset=utf-8
Content-Location: https://example.com/docs/style.css

.hero { background-image: url("logo.png"); }

------=_NextPart_01
Content-Type: application/javascript; charset=utf-8
Content-Transfer-Encoding: base64
Content-Location: https://example.com/docs/app.js

$jsB64

------=_NextPart_01
Content-Type: image/svg+xml
Content-Transfer-Encoding: base64
Content-Location: https://example.com/docs/logo.png

$imgB64
------=_NextPart_01--
        """.trimIndent()

        val result = MhtmlParser.parse(mhtml.toByteArray(StandardCharsets.UTF_8))
        assertTrue("CSS link must be inlined as data:text/css", result.htmlContent.contains("data:text/css;charset=utf-8;base64,"))
        assertTrue("JS script must be inlined as data:application/javascript", result.htmlContent.contains("data:application/javascript;base64,$jsB64"))
        assertTrue("Image must be inlined as data:image/svg+xml", result.htmlContent.contains("data:image/svg+xml;base64,$imgB64"))
        assertTrue("Boundary-safe rewriter must not corrupt extra-logo.png", result.htmlContent.contains("""data-name="extra-logo.png""""))
        assertFalse("Longest-key-first must not leave broken https://.../data: URL", result.htmlContent.contains("https://example.com/docs/data:"))

        // Verify nested url("logo.png") inside CSS was rewritten before base64-encoding the CSS
        val cssDataMatch = Regex("""data:text/css;charset=utf-8;base64,([A-Za-z0-9+/=]+)""").find(result.htmlContent)
        assertTrue("Expected encoded CSS data URI", cssDataMatch != null)
        val decodedCss = String(Base64.getDecoder().decode(cssDataMatch!!.groupValues[1]), StandardCharsets.UTF_8)
        assertTrue("Nested CSS url(logo.png) must be rewritten to data:image/svg+xml", decodedCss.contains("data:image/svg+xml;base64,$imgB64"))
    }

    @Test
    fun mhtmlParserPreservesNonUtf8CharsetsProseTextSriStrippingAndNestedIframeResources() {
        val cp1251 = java.nio.charset.Charset.forName("windows-1251")
        val svgA = "<svg xmlns='http://www.w3.org/2000/svg'><circle r='4'/></svg>"
        val svgAB64 = Base64.getEncoder().encodeToString(svgA.toByteArray(StandardCharsets.UTF_8))
        val svgB = "<svg xmlns='http://www.w3.org/2000/svg'><rect width='8' height='8'/></svg>"
        val svgBB64 = Base64.getEncoder().encodeToString(svgB.toByteArray(StandardCharsets.UTF_8))
        val jsCode = "window.__sriOk = true;"
        val jsB64 = Base64.getEncoder().encodeToString(jsCode.toByteArray(StandardCharsets.UTF_8))

        val headAndParts = buildString {
            append("From: <Saved by Blink>\r\n")
            append("MIME-Version: 1.0\r\n")
            append("Content-Type: multipart/related; boundary=\"BOUND42\"\r\n\r\n")
            append("--BOUND42\r\n")
            append("Content-Type: text/html; charset=windows-1251\r\n")
            append("Content-Location: https://site.example/articles/guide.html\r\n\r\n")
            append("<!DOCTYPE html><html><head>")
            append("""<script src="https://site.example/js/app.js?v=1&amp;lang=ru" integrity="sha384-OLDHASH" crossorigin="anonymous"></script>""")
            append("</head><body>")
            append("<p>Кириллица без искажений: откройте файл icon.svg и app.js вручную.</p>")
            append("""<a href="https://site.example/v1/icon.svg">Скачать оригинал</a>""")
            append("""<img src="https://site.example/v1/icon.svg">""")
            append("""<img src="https://site.example/v2/icon.svg">""")
            append("""<iframe src="https://site.example/frames/embed.html"></iframe>""")
            append("</body></html>\r\n")

            append("--BOUND42\r\n")
            append("Content-Type: text/html; charset=utf-8\r\n")
            append("Content-Location: https://site.example/frames/embed.html\r\n\r\n")
            append("""<!DOCTYPE html><html><body><img src="https://site.example/v2/icon.svg"></body></html>""")
            append("\r\n")

            append("--BOUND42\r\n")
            append("Content-Type: application/javascript; charset=utf-8\r\n")
            append("Content-Transfer-Encoding: base64\r\n")
            append("Content-Location: https://site.example/js/app.js?v=1&lang=ru\r\n\r\n")
            append(jsB64).append("\r\n")

            append("--BOUND42\r\n")
            append("Content-Type: image/svg+xml\r\n")
            append("Content-Transfer-Encoding: base64\r\n")
            append("Content-Location: https://site.example/v1/icon.svg\r\n\r\n")
            append(svgAB64).append("\r\n")

            append("--BOUND42\r\n")
            append("Content-Type: image/svg+xml\r\n")
            append("Content-Transfer-Encoding: base64\r\n")
            append("Content-Location: https://site.example/v2/icon.svg\r\n\r\n")
            append(svgBB64).append("\r\n")
            append("--BOUND42--\r\n")
        }

        val result = MhtmlParser.parse(headAndParts.toByteArray(cp1251))
        assertTrue(
            "Windows-1251 Cyrillic text must decode losslessly without mojibake",
            result.htmlContent.contains("Кириллица без искажений: откройте файл icon.svg и app.js вручную.")
        )
        assertFalse("Must not contain U+FFFD replacement characters", result.htmlContent.contains('\uFFFD'))
        assertTrue(
            "Hyperlink <a href> must remain a normal URL instead of a huge data URI",
            result.htmlContent.contains("""<a href="https://site.example/v1/icon.svg">""")
        )
        assertTrue(
            "Script with &amp; query URL must be inlined as data:application/javascript",
            result.htmlContent.contains("data:application/javascript;base64,$jsB64")
        )
        assertFalse(
            "SRI integrity attribute must be stripped from rewritten script tag",
            result.htmlContent.contains("sha384-OLDHASH")
        )
        assertFalse(
            "crossorigin attribute must be stripped from rewritten script tag",
            result.htmlContent.contains("crossorigin=")
        )
        assertTrue(
            "Distinct same-basename resources v1/icon.svg and v2/icon.svg must map accurately",
            result.htmlContent.contains("data:image/svg+xml;base64,$svgAB64") &&
                result.htmlContent.contains("data:image/svg+xml;base64,$svgBB64")
        )

        // Verify nested iframe HTML was rewritten with its own image BEFORE base64 encoding
        val iframeMatch = Regex("""data:text/html;charset=utf-8;base64,([A-Za-z0-9+/=]+)""").find(result.htmlContent)
        assertTrue("Expected inlined secondary iframe data URI", iframeMatch != null)
        val decodedIframe = String(Base64.getDecoder().decode(iframeMatch!!.groupValues[1]), StandardCharsets.UTF_8)
        assertTrue(
            "Nested iframe HTML must have its own <img> rewritten to data:image/svg+xml",
            decodedIframe.contains("data:image/svg+xml;base64,$svgBB64")
        )
    }

    @Test
    fun mhtmlParserHandlesMixedEolHeadersBinaryTrailingNewlinesAndCssImportPass2() {
        // Binary payload legitimately ending with 0x0D 0x0A 0x0A (must NOT be truncated by trimEnd)
        val binaryPngLike = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x0A)
        val expectedBinB64 = Base64.getEncoder().encodeToString(binaryPngLike)

        val rawBytes = java.io.ByteArrayOutputStream()
        fun writeAscii(s: String) = rawBytes.write(s.toByteArray(StandardCharsets.ISO_8859_1))

        writeAscii("From: <Saved by Blink>\r\n")
        writeAscii("Content-Type: multipart/related; boundary=\"MIXED99\"\r\n\r\n")
        // Preamble junk that must be ignored
        writeAscii("<!DOCTYPE html><html><body>PREAMBLE_SHOULD_NOT_BE_USED</body></html>\r\n")

        // Part 1: LF-only (\n\n) headers, while HTML body contains \r\n\r\n later!
        writeAscii("--MIXED99\n")
        writeAscii("Content-Type: text/html; charset=utf-8\n")
        writeAscii("Content-Location: https://mixed.example/index.html\n\n")
        writeAscii("<!DOCTYPE html><html><head><link rel=\"stylesheet\" href=\"/css/main.css\"></head>")
        writeAscii("<body><p>BEFORE_CRLF</p>\r\n\r\n<img src=\"raw.bin.png\"></body></html>\r\n")

        // Part 2: main.css @imports base.css (declared AFTER main.css, requiring pass-2 update!)
        writeAscii("--MIXED99\r\n")
        writeAscii("Content-Type: text/css; charset=utf-8\r\n")
        writeAscii("Content-Location: https://mixed.example/css/main.css\r\n\r\n")
        writeAscii("@import \"base.css\";\nbody { color: #111; }\r\n")

        // Part 3: base.css
        writeAscii("--MIXED99\r\n")
        writeAscii("Content-Type: text/css; charset=utf-8\r\n")
        writeAscii("Content-Location: https://mixed.example/css/base.css\r\n\r\n")
        writeAscii(".bg { background: url(\"../raw.bin.png\"); }\r\n")

        // Part 4: binary transfer encoding ending with 0x0D 0x0A 0x0A followed by single RFC 2046 \r\n
        writeAscii("--MIXED99\r\n")
        writeAscii("Content-Type: image/png\r\n")
        writeAscii("Content-Transfer-Encoding: binary\r\n")
        writeAscii("Content-Location: https://mixed.example/raw.bin.png\r\n\r\n")
        rawBytes.write(binaryPngLike)
        writeAscii("\r\n--MIXED99--\r\n")
        writeAscii("Epilogue text ignored\r\n")

        val result = MhtmlParser.parse(rawBytes.toByteArray())
        assertFalse("MIME preamble must never be parsed as document", result.htmlContent.contains("PREAMBLE_SHOULD_NOT_BE_USED"))
        assertTrue("Mixed LF headers with CRLF in body must preserve body before CRLF", result.htmlContent.contains("BEFORE_CRLF"))
        assertTrue(
            "Binary part trailing 0x0D/0x0A bytes must survive intact (only boundary CRLF stripped)",
            result.htmlContent.contains("data:image/png;base64,$expectedBinB64")
        )

        // Verify main.css was updated in absPathMap (/css/main.css) with pass-2 inlined @import of base.css
        val mainCssMatch = Regex("""href="data:text/css;charset=utf-8;base64,([A-Za-z0-9+/=]+)"""").find(result.htmlContent)
        assertTrue("Expected inlined main.css via /css/main.css absPath", mainCssMatch != null)
        val decodedMainCss = String(Base64.getDecoder().decode(mainCssMatch!!.groupValues[1]), StandardCharsets.UTF_8)
        assertTrue(
            "Pass-2 updated main.css must contain inlined data:text/css for @import base.css",
            decodedMainCss.contains("@import \"data:text/css;charset=utf-8;base64,")
        )
    }

    @Test
    fun mhtmlParserBoundsAmplificationSanitizesMimeAndPreservesInlineStyleQuotes() {
        val svgData = "<svg xmlns='http://www.w3.org/2000/svg' width='4' height='4'/>"
        val svgB64 = Base64.getEncoder().encodeToString(svgData.toByteArray(StandardCharsets.UTF_8))
        val pad = "/* " + "A".repeat(4000) + " */\n"

        val sb = StringBuilder()
        sb.append("From: <Saved by Blink>\r\n")
        sb.append("MIME-Version: 1.0\r\n")
        sb.append("Content-Type: multipart/related; boundary=\"AMP_BOUND\"\r\n\r\n")
        sb.append("--AMP_BOUND\r\n")
        sb.append("Content-Type: text/html; charset=utf-8\r\n")
        sb.append("Content-Location: https://amp.example/index.html\r\n\r\n")
        sb.append("""<!DOCTYPE html><html><head><link rel="stylesheet" href="c0.css"></head>""")
        sb.append("""<body><div style="background-image: url(hero.svg)">OK</div><img src="badmime.png"><script src="badjs.js"></script></body></html>""")
        sb.append("\r\n")

        // Chain of 6 CSS files each referencing the next 4 times (would explode 4^6 without snapshot + budget!)
        for (i in 0 until 6) {
            sb.append("--AMP_BOUND\r\n")
            sb.append("Content-Type: text/css; charset=utf-8\r\n")
            sb.append("Content-Location: https://amp.example/c$i.css\r\n\r\n")
            if (i < 5) {
                repeat(4) { sb.append("@import \"c${i + 1}.css\";\n") }
            }
            sb.append(pad).append("\r\n")
        }

        sb.append("--AMP_BOUND\r\n")
        sb.append("Content-Type: image/svg+xml\r\n")
        sb.append("Content-Transfer-Encoding: base64\r\n")
        sb.append("Content-Location: https://amp.example/hero.svg\r\n\r\n")
        sb.append(svgB64).append("\r\n")

        sb.append("--AMP_BOUND\r\n")
        sb.append("Content-Type: image/png\" onload=\"alert(1)\r\n")
        sb.append("Content-Transfer-Encoding: base64\r\n")
        sb.append("Content-Location: https://amp.example/badmime.png\r\n\r\n")
        sb.append("AAAA\r\n")

        sb.append("--AMP_BOUND\r\n")
        sb.append("Content-Type: application/javascript\" onload=\"alert(2)\r\n")
        sb.append("Content-Transfer-Encoding: base64\r\n")
        sb.append("Content-Location: https://amp.example/badjs.js\r\n\r\n")
        sb.append("BBBB\r\n")
        sb.append("--AMP_BOUND--\r\n")

        val result = MhtmlParser.parse(sb.toString().toByteArray(StandardCharsets.UTF_8))
        assertTrue("Amplified output must remain cleanly bounded", result.htmlContent.length < 36 * 1024 * 1024)
        assertTrue(
            "Inline double-quoted style attribute must emit single-quoted data URI without breaking attribute",
            result.htmlContent.contains("""style="background-image: url('data:image/svg+xml;base64,$svgB64')"""")
        )
        assertFalse(
            "Invalid characters in MIME Content-Type must never leak into data: URI",
            result.htmlContent.contains("onload=")
        )
        assertTrue(
            "Malformed image MIME must sanitize cleanly to image/png fallback",
            result.htmlContent.contains("data:image/png;base64,AAAA")
        )
        assertTrue(
            "Malformed script MIME must sanitize cleanly to application/octet-stream fallback",
            result.htmlContent.contains("data:application/octet-stream;base64,BBBB")
        )
    }

    @Test
    fun mhtmlParserEnforcesRfcBoundariesCssParenUrlsMinifiedImportStyleEntitiesTextareaAndLinearStrip() {
        val svgData = "<svg xmlns='http://www.w3.org/2000/svg' width='2' height='2'/>"
        val svgB64 = Base64.getEncoder().encodeToString(svgData.toByteArray(StandardCharsets.UTF_8))
        val mhtml = buildString {
            append("MIME-Version: 1.0\r\n")
            append("Content-Type: multipart/related; boundary=\"B1'q\"\r\n\r\n")
            append("--B1'q\r\n")
            append("Content-Type: text/html; charset=utf-8\r\n")
            append("Content-Transfer-Encoding: quoted-printable\r\n")
            append("Content-Location: https://ex.test/page.html\r\n\r\n")
            append("<!DOCTYPE html><html><head><style>@import\"base.css\"; .a{background:url(\"Mount_Fuji_(2024).svg\")}</style></head><body>\r\n")
            append("--B1'q_inner\r\n")
            append("--B1'q--extra\r\n")
            append("<p>Hello=   \t\r\nWorld</p>\r\n")
            append("<div style=3D\"background: url(&quot;hero.svg&quot;)\">Styled</div>\r\n")
            append("<iframe src=3Dhttps://ex.test/sub/></iframe>\r\n")
            append("<textarea><img src=3D\"hero.svg\"></textarea>\r\n")
            append("</body></html>\r\n")
            append("--B1'q\r\n")
            append("Content-Type: text/html; charset=utf-8\r\n")
            append("Content-Location: https://ex.test/sub/\r\n\r\n")
            append("<p>SubFrameDir</p>\r\n")
            append("--B1'q\r\n")
            append("Content-Type: text/css; charset=utf-8\r\n")
            append("Content-Location: https://ex.test/base.css\r\n\r\n")
            append("body { color: #111; }\r\n")
            append("--B1'q\r\n")
            append("Content-Type: image/svg+xml\r\n")
            append("Content-Transfer-Encoding: base64\r\n")
            append("Content-Location: https://ex.test/Mount_Fuji_(2024).svg\r\n\r\n")
            append(svgB64).append("\r\n")
            append("--B1'q\r\n")
            append("Content-Type: image/svg+xml\r\n")
            append("Content-Transfer-Encoding: base64\r\n")
            append("Content-Location: https://ex.test/hero.svg\r\n\r\n")
            append(svgB64).append("\r\n")
            append("--B1'q--\r\n")
        }

        val result = MhtmlParser.parse(mhtml.toByteArray(StandardCharsets.UTF_8))
        val html = result.htmlContent
        assertTrue("Quoted boundary with apostrophe and prefix collision lines must survive intact", html.contains("--B1'q_inner") && html.contains("--B1'q--extra"))
        assertTrue("QP soft line break with trailing whitespace must decode cleanly", html.contains("<p>HelloWorld</p>"))
        assertTrue("Quoted CSS url(...) with parentheses must inline", html.contains("url(\"data:image/svg+xml;base64,$svgB64\")"))
        assertTrue("Minified @import\"base.css\" must inline", html.contains("@import\"data:text/css;charset=utf-8;base64,"))
        assertTrue("Inline style with &quot; entities must inline", html.contains("url(&quot;data:image/svg+xml;base64,$svgB64&quot;)"))
        assertTrue("Unquoted URL ending with '/' must preserve trailing slash and inline cleanly", html.contains("""<iframe src="data:text/html;charset=utf-8;base64,"""))
        assertTrue("<textarea> RCDATA must never have inner <img> rewritten", html.contains("""<textarea><img src="hero.svg"></textarea>"""))

        // Linear O(N) stripMobiHtmlToRichText must not hang on 20,000 unclosed `<head ` tags
        val t0 = System.nanoTime()
        val stripped = stripMobiHtmlToRichText("<head ".repeat(20_000) + "<p>FastLinear</p>", 0)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        assertTrue("stripMobiHtmlToRichText must run in linear time (<500ms, was ${elapsedMs}ms)", elapsedMs < 500L)
        assertTrue("Trailing text must still be extracted", stripped.contains("FastLinear"))
    }
}
