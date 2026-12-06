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

package me.hlebkukleuski.fullfilestudio.core.security

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.PushbackInputStream
import java.io.Reader
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CharsetDecoder
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.parsers.SAXParserFactory
import org.w3c.dom.Document
import org.w3c.dom.Node
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory

/**
 * Centralized XML prolog security gate and single-pass secure parser factory.
 *
 * Core invariants:
 * - Decodes prolog bytes through a real [CharsetDecoder] (`UTF-8`, `UTF-16LE/BE`, `UTF-32LE/BE`
 *   with or without BOM per W3C XML 1.0 Appendix F.1), preserving non-ASCII Unicode root element
 *   names (`<книга>`, CJK, etc.) and `<![CDATA[...]]>` sections without byte-folding collisions.
 * - Halts prolog inspection in `O(1)` memory immediately when the root `<Name` start-tag opens.
 * - Normalizes XML 1.0 §4.5 numeric character references (`&#...;` / `&#x...;`) inside `<!DOCTYPE`
 *   and `<!ENTITY` declarations and forbids all `SYSTEM` DTDs and external entity schemes.
 * - Wraps platform [XmlPullParser] in [EnforcingXmlPullParser] + [PrologCheckingReader] so
 *   prolog validation, `DOCDECL` rejection, `xml-stylesheet` blocking, and predefined-only entity
 *   enforcement execute in a single streaming pass.
 */
object XmlSecurity {

    private const val MAX_DOM_NODES = 1_000_000
    private const val MAX_DOM_DEPTH = 512
    private const val MAX_SAFE_INTERNAL_ENTITIES = 16
    private const val MAX_SAFE_ENTITY_LITERAL_CHARS = 4096

    private val FORBIDDEN_URI_TOKENS = arrayOf(
        "file:",
        "http://",
        "https://",
        "ftp://",
        "jar:",
        "netdoc:",
        "gopher:",
        "expect:",
        "php:",
        "data:"
    )

    private enum class ByteEncoding(
        val startOffset: Int,
        val charsetName: String,
        val rejected: Boolean = false
    ) {
        SINGLE_BYTE(0, "UTF-8"),
        UTF8_BOM(3, "UTF-8"),
        UTF16_LE(2, "UTF-16LE"),
        UTF16_BE(2, "UTF-16BE"),
        UTF16_LE_NOBOM(0, "UTF-16LE"),
        UTF16_BE_NOBOM(0, "UTF-16BE"),
        UTF32_LE(4, "UTF-32LE"),
        UTF32_BE(4, "UTF-32BE"),
        UTF32_LE_NOBOM(0, "UTF-32LE"),
        UTF32_BE_NOBOM(0, "UTF-32BE"),
        UNSUPPORTED_EXOTIC(0, "UTF-8", rejected = true)
    }

    private fun detectByteEncoding(prefix: ByteArray, limit: Int): ByteEncoding {
        if (limit >= 4) {
            val b0 = prefix[0].toInt() and 0xFF
            val b1 = prefix[1].toInt() and 0xFF
            val b2 = prefix[2].toInt() and 0xFF
            val b3 = prefix[3].toInt() and 0xFF

            if (b0 == 0xFF && b1 == 0xFE && b2 == 0x00 && b3 == 0x00) return ByteEncoding.UTF32_LE
            if (b0 == 0x00 && b1 == 0x00 && b2 == 0xFE && b3 == 0xFF) return ByteEncoding.UTF32_BE
            if ((b0 == 0x00 && b1 == 0x00 && b2 == 0xFF && b3 == 0xFE) ||
                (b0 == 0xFE && b1 == 0xFF && b2 == 0x00 && b3 == 0x00) ||
                (b0 == 0x4C && b1 == 0x6F && b2 == 0xA7 && b3 == 0x94)
            ) {
                return ByteEncoding.UNSUPPORTED_EXOTIC
            }
            if (b0 == 0x3C && b1 == 0x00 && b2 == 0x00 && b3 == 0x00) return ByteEncoding.UTF32_LE_NOBOM
            if (b0 == 0x00 && b1 == 0x00 && b2 == 0x00 && b3 == 0x3C) return ByteEncoding.UTF32_BE_NOBOM
            if ((b0 == 0x00 && b1 == 0x00 && b2 == 0x3C && b3 == 0x00) ||
                (b0 == 0x00 && b1 == 0x3C && b2 == 0x00 && b3 == 0x00)
            ) {
                return ByteEncoding.UNSUPPORTED_EXOTIC
            }
        }
        if (limit >= 3) {
            val b0 = prefix[0].toInt() and 0xFF
            val b1 = prefix[1].toInt() and 0xFF
            val b2 = prefix[2].toInt() and 0xFF
            if (b0 == 0xEF && b1 == 0xBB && b2 == 0xBF) return ByteEncoding.UTF8_BOM
        }
        if (limit >= 2) {
            val b0 = prefix[0].toInt() and 0xFF
            val b1 = prefix[1].toInt() and 0xFF
            if (b0 == 0xFF && b1 == 0xFE) return ByteEncoding.UTF16_LE
            if (b0 == 0xFE && b1 == 0xFF) return ByteEncoding.UTF16_BE
            if (limit >= 4) {
                val b2 = prefix[2].toInt() and 0xFF
                val b3 = prefix[3].toInt() and 0xFF
                if (b0 == 0x3C && b1 == 0x00 && b2 != 0x00 && b3 == 0x00) return ByteEncoding.UTF16_LE_NOBOM
                if (b0 == 0x00 && b1 == 0x3C && b2 == 0x00 && b3 != 0x00) return ByteEncoding.UTF16_BE_NOBOM
            }
        }
        return ByteEncoding.SINGLE_BYTE
    }

    /**
     * Stateful `O(1)`-memory Unicode XML prolog scanner.
     */
    class StreamingDeclarationScanner(
        private val allowCatalogPublicDoctype: Boolean = true
    ) {
        companion object {
            private const val MODE_PROLOG = 0
            private const val MODE_AFTER_LT = 1
            private const val MODE_COMMENT = 2
            private const val MODE_PI = 3
            private const val MODE_ENTITY_OR_NOTATION = 4
            private const val MODE_CDATA = 5

            private const val LIT_NONE = 0
            private const val LIT_DOCTYPE_PUBLIC_ID = 1
            private const val LIT_DOCTYPE_PUBLIC_SYS = 2
        }

        private var encoding: ByteEncoding? = null
        private var decoder: CharsetDecoder? = null
        private val headerBytes = ByteArray(4)
        private var headerLen = 0
        private var skipRemaining = 0
        private val byteCarry = ByteArray(8)
        private var carryLen = 0
        private val decodeOut = CharBuffer.allocate(512)
        private var sawFirstChar = false

        private var mode = MODE_PROLOG
        private val openerBuf = CharArray(12)
        private var openerLen = 0

        private var commentDashCount = 0
        private var cdataBracketCount = 0
        private var piPrevQuestion = false
        private val piBuf = CharArray(24)
        private var piLen = 0
        private var inStylesheetPi = false

        private var inDoctype = false
        private var doctypeBracketDepth = 0
        private var doctypeLiteralRole = LIT_NONE
        private var doctypeHasSafePublicId = false

        private var quoteChar = '\u0000'
        private val wordBuf = CharArray(16)
        private var wordLen = 0
        private val literalSample = CharArray(256)
        private var literalLen = 0
        private var literalTruncated = false
        private val ringBuf = CharArray(16)
        private var ringLen = 0

        private var charRefState = 0 // 0 = none, 1 = saw '&', 2 = saw '&#'
        private val charRefBuf = CharArray(10)
        private var charRefLen = 0

        private var entityDeclCount = 0
        private var totalEntityLiteralChars = 0

        var dangerousDetected: Boolean = false
            private set

        var rootElementReached: Boolean = false
            private set

        fun feedBytes(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): Boolean {
            if (dangerousDetected || rootElementReached || length <= 0) return dangerousDetected
            var idx = offset
            val end = offset + length

            while (idx < end && encoding == null && headerLen < 4) {
                headerBytes[headerLen++] = bytes[idx++]
            }
            if (encoding == null) {
                if (headerLen < 4) return false
                initDecoderFromHeader()
                if (dangerousDetected || rootElementReached) return dangerousDetected
            }

            decodeSlice(bytes, idx, end - idx, endOfInput = false)
            return dangerousDetected
        }

        fun finishBytes(): Boolean {
            if (dangerousDetected) return true
            if (rootElementReached) return false
            if (encoding == null && headerLen > 0) {
                initDecoderFromHeader()
            }
            if (!dangerousDetected && !rootElementReached && decoder != null) {
                decodeSlice(headerBytes, 0, 0, endOfInput = true)
            }
            return finishCharStream()
        }

        fun feedChars(text: CharSequence): Boolean {
            if (dangerousDetected || rootElementReached) return dangerousDetected
            for (i in 0 until text.length) {
                if (feedSingleChar(text[i]) || rootElementReached) {
                    return dangerousDetected
                }
            }
            return finishCharStream()
        }

        internal fun feedSingleChar(rawChar: Char): Boolean {
            if (dangerousDetected || rootElementReached) return dangerousDetected
            if (!sawFirstChar) {
                sawFirstChar = true
                if (rawChar == '\uFEFF') return false
            }
            feedNormalizedChar(lowercaseAsciiOnly(rawChar))
            return dangerousDetected
        }

        internal fun finishCharStream(): Boolean {
            if (dangerousDetected) return true
            if (rootElementReached) return false
            if (charRefState != 0) {
                dangerousDetected = true
                return true
            }
            flushPendingWord()
            return dangerousDetected
        }

        private fun lowercaseAsciiOnly(ch: Char): Char =
            if (ch in 'A'..'Z') (ch.code + 32).toChar() else ch

        private fun initDecoderFromHeader() {
            val detected = detectByteEncoding(headerBytes, headerLen)
            if (detected.rejected) {
                dangerousDetected = true
                return
            }
            encoding = detected
            skipRemaining = detected.startOffset
            decoder = Charset.forName(detected.charsetName)
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE)
                .replaceWith("\uFFFD")
            val skip = minOf(skipRemaining, headerLen)
            skipRemaining -= skip
            if (headerLen > skip) {
                decodeSlice(headerBytes, skip, headerLen - skip, endOfInput = false)
            }
        }

        private fun decodeSlice(bytes: ByteArray, offset: Int, length: Int, endOfInput: Boolean) {
            val dec = decoder ?: return
            var pos = offset
            var rem = length
            if (skipRemaining > 0 && rem > 0) {
                val s = minOf(skipRemaining, rem)
                skipRemaining -= s
                pos += s
                rem -= s
            }

            while ((rem > 0 || carryLen > 0 || endOfInput) && !dangerousDetected && !rootElementReached) {
                val inputBuf: ByteBuffer
                val consumedFromMain: Int
                if (carryLen > 0) {
                    val fill = minOf(byteCarry.size - carryLen, rem)
                    if (fill > 0) {
                        System.arraycopy(bytes, pos, byteCarry, carryLen, fill)
                        carryLen += fill
                        pos += fill
                        rem -= fill
                    }
                    inputBuf = ByteBuffer.wrap(byteCarry, 0, carryLen)
                    consumedFromMain = -1
                } else {
                    val chunk = minOf(rem, 512)
                    inputBuf = ByteBuffer.wrap(bytes, pos, chunk)
                    consumedFromMain = chunk
                }

                decodeOut.clear()
                val isFinalChunk = endOfInput && rem == 0
                dec.decode(inputBuf, decodeOut, isFinalChunk)
                if (isFinalChunk) {
                    dec.flush(decodeOut)
                }

                if (consumedFromMain >= 0) {
                    val used = inputBuf.position() - pos
                    pos += used
                    rem -= used
                    val leftover = inputBuf.remaining()
                    if (leftover > 0 && rem == 0) {
                        System.arraycopy(bytes, pos, byteCarry, 0, leftover)
                        carryLen = leftover
                        rem = 0
                    } else if (used == 0 && rem > 0) {
                        val copyCount = minOf(rem, byteCarry.size)
                        System.arraycopy(bytes, pos, byteCarry, 0, copyCount)
                        carryLen = copyCount
                        pos += copyCount
                        rem -= copyCount
                    }
                } else {
                    val leftover = inputBuf.remaining()
                    if (leftover > 0) {
                        System.arraycopy(byteCarry, inputBuf.position(), byteCarry, 0, leftover)
                    }
                    carryLen = leftover
                }

                decodeOut.flip()
                while (decodeOut.hasRemaining() && !dangerousDetected && !rootElementReached) {
                    feedSingleChar(decodeOut.get())
                }

                if (isFinalChunk || (rem == 0 && decodeOut.limit() == 0)) {
                    break
                }
            }
        }

        private fun isXmlSpace(ch: Char): Boolean =
            ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n'

        private fun isAsciiAlpha(ch: Char): Boolean = ch in 'a'..'z'

        /**
         * Recognizes valid XML 1.0 `NameStartChar` (`:` | `A-Z` | `_` | `a-z` | non-ASCII Unicode
         * code points `>= 0x80` excluding `\uFFFD` replacement errors), never matching `'?'` or `'!'`.
         */
        private fun isRootNameStart(ch: Char): Boolean =
            ch in 'a'..'z' || ch == '_' || ch == ':' || (ch.code >= 0x80 && ch != '\uFFFD')

        private fun appendRingAndCheckForbiddenUri(ch: Char): Boolean {
            if (ringLen < ringBuf.size) {
                ringBuf[ringLen++] = ch
            } else {
                System.arraycopy(ringBuf, 1, ringBuf, 0, ringBuf.size - 1)
                ringBuf[ringBuf.size - 1] = ch
            }
            for (tok in FORBIDDEN_URI_TOKENS) {
                val tLen = tok.length
                if (ringLen >= tLen) {
                    var match = true
                    val base = ringLen - tLen
                    for (k in 0 until tLen) {
                        if (ringBuf[base + k] != tok[k]) {
                            match = false
                            break
                        }
                    }
                    if (match) return true
                }
            }
            return false
        }

        private fun wordEquals(target: String): Boolean {
            if (wordLen != target.length) return false
            for (i in 0 until wordLen) {
                if (wordBuf[i] != target[i]) return false
            }
            return true
        }

        private fun flushPendingWord() {
            if (wordLen == 0) return
            if (mode == MODE_ENTITY_OR_NOTATION) {
                if (wordEquals("system") || wordEquals("public") || wordEquals("ndata")) {
                    dangerousDetected = true
                }
            } else if (inDoctype && doctypeBracketDepth == 0) {
                if (wordEquals("system")) {
                    dangerousDetected = true
                } else if (wordEquals("public")) {
                    doctypeLiteralRole = LIT_DOCTYPE_PUBLIC_ID
                    doctypeHasSafePublicId = false
                }
            }
            wordLen = 0
        }

        private fun evaluateDoctypeQuotedLiteral() {
            val s = String(literalSample, 0, literalLen)
            when (doctypeLiteralRole) {
                LIT_DOCTYPE_PUBLIC_ID -> {
                    doctypeHasSafePublicId = !literalTruncated && (
                        s.contains("-//w3c//dtd") ||
                            s.contains("-//oasis//dtd")
                        )
                    if (!doctypeHasSafePublicId) {
                        dangerousDetected = true
                    }
                    doctypeLiteralRole = LIT_DOCTYPE_PUBLIC_SYS
                }
                LIT_DOCTYPE_PUBLIC_SYS -> {
                    val isSafeCatalogUri = doctypeHasSafePublicId && !literalTruncated && (
                        s.startsWith("http://www.w3.org/") ||
                            s.startsWith("https://www.w3.org/") ||
                            s.startsWith("http://www.oasis-open.org/") ||
                            s.startsWith("https://www.oasis-open.org/")
                        ) && !s.contains('@') && !s.contains("..")
                    if (!isSafeCatalogUri) {
                        dangerousDetected = true
                    }
                    doctypeLiteralRole = LIT_NONE
                }
                else -> {
                    dangerousDetected = true
                }
            }
        }

        private fun decodeNumericCharRefCodePoint(): Int? {
            if (charRefLen == 0) return null
            return try {
                val cp = if (charRefBuf[0] == 'x') {
                    if (charRefLen < 2) return null
                    String(charRefBuf, 1, charRefLen - 1).toInt(16)
                } else {
                    String(charRefBuf, 0, charRefLen).toInt(10)
                }
                val isValidXmlControl = cp == 0x09 || cp == 0x0A || cp == 0x0D
                when {
                    cp !in 1..0x10FFFF -> null
                    cp < 0x20 && !isValidXmlControl -> null
                    cp in 0xD800..0xDFFF -> null
                    cp == 0xFFFE || cp == 0xFFFF -> null
                    cp in 'A'.code..'Z'.code -> cp + 32
                    else -> cp
                }
            } catch (_: NumberFormatException) {
                null
            }
        }

        private fun feedNormalizedChar(ch: Char) {
            if (dangerousDetected || rootElementReached) return

            when (mode) {
                MODE_COMMENT -> {
                    if (ch == '-') {
                        commentDashCount++
                    } else if (ch == '>' && commentDashCount >= 2) {
                        commentDashCount = 0
                        mode = MODE_PROLOG
                    } else {
                        commentDashCount = 0
                    }
                }

                MODE_CDATA -> {
                    if (ch == ']') {
                        cdataBracketCount++
                    } else if (ch == '>' && cdataBracketCount >= 2) {
                        cdataBracketCount = 0
                        mode = MODE_PROLOG
                    } else {
                        cdataBracketCount = 0
                    }
                }

                MODE_PI -> {
                    if (piLen < piBuf.size && !inStylesheetPi) {
                        if (piLen == 0 && isXmlSpace(ch)) {
                            /* skip leading space */
                        } else if (!isXmlSpace(ch) && ch != '?') {
                            piBuf[piLen++] = ch
                            if (piLen == 14 && String(piBuf, 0, 14) == "xml-stylesheet") {
                                inStylesheetPi = true
                                dangerousDetected = true
                                return
                            }
                        } else {
                            piLen = piBuf.size
                        }
                    }
                    if (piPrevQuestion && ch == '>') {
                        piPrevQuestion = false
                        mode = MODE_PROLOG
                    } else {
                        piPrevQuestion = (ch == '?')
                    }
                }

                MODE_AFTER_LT -> {
                    if (openerLen == 0) {
                        if (ch == '?') {
                            mode = MODE_PI
                            piPrevQuestion = false
                            piLen = 0
                            inStylesheetPi = false
                            return
                        }
                        if (ch != '!') {
                            if (!inDoctype && isRootNameStart(ch)) {
                                rootElementReached = true
                            }
                            mode = MODE_PROLOG
                            return
                        }
                    }
                    if (openerLen < openerBuf.size) {
                        openerBuf[openerLen++] = ch
                    }
                    if (openerLen == 3 && openerBuf[0] == '!' && openerBuf[1] == '-' && openerBuf[2] == '-') {
                        mode = MODE_COMMENT
                        commentDashCount = 0
                        return
                    }
                    val cur = String(openerBuf, 0, openerLen)
                    if (openerLen == 8 && cur == "![cdata[") {
                        mode = MODE_CDATA
                        cdataBracketCount = 0
                        return
                    }
                    if (openerLen == 8 && cur.startsWith("!entity")) {
                        val sep = openerBuf[7]
                        if (isXmlSpace(sep) || sep == '%') {
                            if (!allowCatalogPublicDoctype || sep == '%') {
                                dangerousDetected = true
                                return
                            }
                            mode = MODE_ENTITY_OR_NOTATION
                            quoteChar = '\u0000'
                            charRefState = 0
                            wordLen = 0
                            ringLen = 0
                            return
                        }
                    }
                    if (openerLen == 10 && cur.startsWith("!notation")) {
                        dangerousDetected = true
                        return
                    }
                    if (openerLen == 9 && cur.startsWith("!doctype")) {
                        val sep = openerBuf[8]
                        if (isXmlSpace(sep) || sep == '[' || sep == '>') {
                            if (!allowCatalogPublicDoctype) {
                                dangerousDetected = true
                                return
                            }
                            if (sep != '>') {
                                inDoctype = true
                                doctypeBracketDepth = if (sep == '[') 1 else 0
                                doctypeLiteralRole = LIT_NONE
                                doctypeHasSafePublicId = false
                                quoteChar = '\u0000'
                                charRefState = 0
                                wordLen = 0
                                ringLen = 0
                            }
                            mode = MODE_PROLOG
                            return
                        }
                    }
                    val stillPossible = "!--".startsWith(cur) ||
                        "![cdata[".startsWith(cur) ||
                        "!entity".startsWith(cur) ||
                        "!notation".startsWith(cur) ||
                        "!doctype".startsWith(cur)
                    if (!stillPossible) {
                        dangerousDetected = true
                    }
                }

                MODE_ENTITY_OR_NOTATION -> handleEntityDeclarationChar(ch)

                MODE_PROLOG -> {
                    if (inDoctype) {
                        handleDoctypeChar(ch)
                    } else if (ch == '<') {
                        mode = MODE_AFTER_LT
                        openerLen = 0
                    } else if (!isXmlSpace(ch)) {
                        rootElementReached = true
                    }
                }
            }
        }

        private fun handleEntityDeclarationChar(ch: Char) {
            if (quoteChar != '\u0000') {
                if (charRefState == 1) {
                    if (ch == '#') {
                        charRefState = 2
                        charRefLen = 0
                    } else {
                        dangerousDetected = true
                    }
                    return
                }
                if (charRefState == 2) {
                    if (ch == ';') {
                        charRefState = 0
                        val decodedCp = decodeNumericCharRefCodePoint()
                        if (decodedCp == null) {
                            dangerousDetected = true
                        } else {
                            emitDecodedEntityLiteralCodePoint(decodedCp)
                        }
                        return
                    }
                    if (charRefLen >= charRefBuf.size) {
                        dangerousDetected = true
                        return
                    }
                    charRefBuf[charRefLen++] = ch
                    return
                }
                when (ch) {
                    quoteChar -> {
                        quoteChar = '\u0000'
                        ringLen = 0
                    }
                    '&' -> charRefState = 1
                    else -> inspectDecodedEntityLiteralChar(ch)
                }
            } else {
                if (charRefState == 1) {
                    dangerousDetected = true
                    return
                }
                when {
                    ch == '%' || ch == '&' -> dangerousDetected = true
                    isAsciiAlpha(ch) -> {
                        if (wordLen < wordBuf.size) wordBuf[wordLen++] = ch
                    }
                    else -> {
                        flushPendingWord()
                        if (dangerousDetected) return
                        when (ch) {
                            '"', '\'' -> {
                                quoteChar = ch
                                charRefState = 0
                                ringLen = 0
                            }
                            '>' -> {
                                if (++entityDeclCount > MAX_SAFE_INTERNAL_ENTITIES) {
                                    dangerousDetected = true
                                    return
                                }
                                mode = MODE_PROLOG
                            }
                        }
                    }
                }
            }
        }

        private fun emitDecodedEntityLiteralCodePoint(cp: Int) {
            if (cp <= 0xFFFF) {
                inspectDecodedEntityLiteralChar(cp.toChar())
            } else {
                inspectDecodedEntityLiteralChar(Character.highSurrogate(cp))
                if (!dangerousDetected) {
                    inspectDecodedEntityLiteralChar(Character.lowSurrogate(cp))
                }
            }
        }

        private fun inspectDecodedEntityLiteralChar(decoded: Char) {
            if (++totalEntityLiteralChars > MAX_SAFE_ENTITY_LITERAL_CHARS) {
                dangerousDetected = true
                return
            }
            if (decoded == '&' || decoded == '%') {
                dangerousDetected = true
                return
            }
            if (appendRingAndCheckForbiddenUri(decoded)) {
                dangerousDetected = true
            }
        }

        private fun handleDoctypeChar(ch: Char) {
            if (quoteChar != '\u0000') {
                if (charRefState == 1) {
                    if (ch == '#') {
                        charRefState = 2
                        charRefLen = 0
                    } else {
                        dangerousDetected = true
                    }
                    return
                }
                if (charRefState == 2) {
                    if (ch == ';') {
                        charRefState = 0
                        val decodedCp = decodeNumericCharRefCodePoint()
                        if (decodedCp == null) {
                            dangerousDetected = true
                        } else {
                            appendDoctypeLiteralCodePoint(decodedCp)
                        }
                        return
                    }
                    if (charRefLen >= charRefBuf.size) {
                        dangerousDetected = true
                        return
                    }
                    charRefBuf[charRefLen++] = ch
                    return
                }
                when (ch) {
                    quoteChar -> {
                        quoteChar = '\u0000'
                        evaluateDoctypeQuotedLiteral()
                        ringLen = 0
                    }
                    '&' -> charRefState = 1
                    else -> appendDoctypeLiteralChar(ch)
                }
                return
            }

            when {
                ch == '<' -> {
                    flushPendingWord()
                    mode = MODE_AFTER_LT
                    openerLen = 0
                }
                ch == '%' || ch == '&' -> dangerousDetected = true
                ch == '[' -> {
                    flushPendingWord()
                    doctypeBracketDepth++
                }
                ch == ']' -> {
                    flushPendingWord()
                    if (doctypeBracketDepth > 0) doctypeBracketDepth--
                }
                ch == '"' || ch == '\'' -> {
                    flushPendingWord()
                    if (dangerousDetected) return
                    quoteChar = ch
                    charRefState = 0
                    literalLen = 0
                    literalTruncated = false
                    ringLen = 0
                }
                ch == '>' -> {
                    flushPendingWord()
                    if (doctypeBracketDepth == 0) {
                        inDoctype = false
                        doctypeLiteralRole = LIT_NONE
                    }
                }
                isAsciiAlpha(ch) -> {
                    if (doctypeBracketDepth == 0 && wordLen < wordBuf.size) {
                        wordBuf[wordLen++] = ch
                    }
                }
                else -> flushPendingWord()
            }
        }

        private fun appendDoctypeLiteralCodePoint(cp: Int) {
            if (cp <= 0xFFFF) {
                appendDoctypeLiteralChar(cp.toChar())
            } else {
                appendDoctypeLiteralChar(Character.highSurrogate(cp))
                if (!dangerousDetected) {
                    appendDoctypeLiteralChar(Character.lowSurrogate(cp))
                }
            }
        }

        private fun appendDoctypeLiteralChar(decoded: Char) {
            if (literalLen < literalSample.size) {
                literalSample[literalLen++] = decoded
            } else {
                literalTruncated = true
            }
            val deferCatalogCheck = doctypeLiteralRole == LIT_DOCTYPE_PUBLIC_SYS && doctypeHasSafePublicId
            if (!deferCatalogCheck && appendRingAndCheckForbiddenUri(decoded)) {
                dangerousDetected = true
            }
        }
    }

    /**
     * Single-pass [Reader] filter that inspects only the XML prolog up to the opening `<root`
     * start-tag and then becomes a zero-overhead pass-through for the entire document body.
     */
    private class PrologCheckingReader(
        private val upstream: Reader,
        allowCatalogPublicDoctype: Boolean = false
    ) : Reader() {
        private val scanner = StreamingDeclarationScanner(allowCatalogPublicDoctype = allowCatalogPublicDoctype)

        override fun read(cbuf: CharArray, off: Int, len: Int): Int {
            val n = upstream.read(cbuf, off, len)
            if (scanner.rootElementReached) return n
            if (n < 0) {
                if (scanner.finishCharStream()) {
                    throw SecurityException("Blocked XML DTD/XXE declaration in untrusted document.")
                }
                return -1
            }
            val end = off + n
            var i = off
            while (i < end && !scanner.rootElementReached) {
                if (scanner.feedSingleChar(cbuf[i])) {
                    throw SecurityException("Blocked XML DTD/XXE declaration in untrusted document.")
                }
                i++
            }
            return n
        }

        override fun close() {
            upstream.close()
        }
    }

    /**
     * [XmlPullParser] decorator that wraps all input streams/readers in [PrologCheckingReader]
     * and enforces `DOCDECL`, `xml-stylesheet`, and non-predefined `ENTITY_REF` rejection inline.
     */
    private class EnforcingXmlPullParser(
        private val delegate: XmlPullParser
    ) : XmlPullParser by delegate {

        override fun setInput(reader: Reader?) {
            val wrapped = when (reader) {
                null -> null
                is PrologCheckingReader -> reader
                else -> PrologCheckingReader(reader, allowCatalogPublicDoctype = false)
            }
            delegate.setInput(wrapped)
        }

        override fun setInput(inputStream: InputStream?, inputEncoding: String?) {
            if (inputStream == null) {
                delegate.setInput(null)
                return
            }
            val decoded = openDecodedXmlStreamReader(inputStream, inputEncoding)
            delegate.setInput(PrologCheckingReader(decoded, allowCatalogPublicDoctype = false))
        }

        override fun next(): Int = inspectEvent(delegate.next())

        override fun nextToken(): Int = inspectEvent(delegate.nextToken())

        override fun nextTag(): Int = inspectEvent(delegate.nextTag())

        private fun inspectEvent(ev: Int): Int {
            when (ev) {
                XmlPullParser.DOCDECL -> {
                    throw SecurityException("Blocked XML DOCTYPE/DTD declaration in untrusted document.")
                }
                XmlPullParser.PROCESSING_INSTRUCTION -> {
                    val txt = delegate.text
                    if (txt != null && txt.trimStart().startsWith("xml-stylesheet", ignoreCase = true)) {
                        throw SecurityException("Blocked external xml-stylesheet processing instruction.")
                    }
                }
                XmlPullParser.ENTITY_REF -> {
                    resolveSafePredefinedEntityRef(delegate.name, delegate.text)
                }
            }
            return ev
        }
    }

    fun containsDangerousXmlDeclarations(
        bytes: ByteArray,
        maxScanBytes: Int = bytes.size,
        allowCatalogPublicDoctype: Boolean = true
    ): Boolean {
        val limit = minOf(bytes.size, maxScanBytes)
        if (limit < 4) return false
        val scanner = StreamingDeclarationScanner(allowCatalogPublicDoctype = allowCatalogPublicDoctype)
        if (scanner.feedBytes(bytes, 0, limit)) return true
        return scanner.finishBytes()
    }

    fun containsDangerousXmlDeclarations(
        stream: InputStream,
        maxScanBytes: Long = Long.MAX_VALUE,
        allowCatalogPublicDoctype: Boolean = true
    ): Boolean {
        val scanner = StreamingDeclarationScanner(allowCatalogPublicDoctype = allowCatalogPublicDoctype)
        val buf = ByteArray(8192)
        var remaining = maxScanBytes
        while (remaining > 0L && !scanner.rootElementReached) {
            val toRead = minOf(buf.size.toLong(), remaining).toInt()
            val got = stream.read(buf, 0, toRead)
            if (got <= 0) break
            remaining -= got
            if (scanner.feedBytes(buf, 0, got)) return true
        }
        return scanner.finishBytes()
    }

    fun containsDangerousXmlString(
        xml: CharSequence,
        allowCatalogPublicDoctype: Boolean = true
    ): Boolean {
        if (xml.length < 4) return false
        val scanner = StreamingDeclarationScanner(allowCatalogPublicDoctype = allowCatalogPublicDoctype)
        return scanner.feedChars(xml)
    }

    fun checkSafeXmlBytes(bytes: ByteArray, allowCatalogPublicDoctype: Boolean = false) {
        if (containsDangerousXmlDeclarations(bytes, bytes.size, allowCatalogPublicDoctype = allowCatalogPublicDoctype)) {
            throw SecurityException("Blocked XML DTD/XXE declaration in untrusted document.")
        }
    }

    fun checkSafeXmlString(xml: CharSequence, allowCatalogPublicDoctype: Boolean = false) {
        if (containsDangerousXmlString(xml, allowCatalogPublicDoctype = allowCatalogPublicDoctype)) {
            throw SecurityException("Blocked XML DTD/XXE declaration in untrusted document.")
        }
    }

    private fun openDecodedXmlReader(bytes: ByteArray, explicitCharsetName: String?): Reader {
        val detected = detectByteEncoding(bytes, bytes.size)
        if (detected.rejected) {
            throw SecurityException("Blocked unsupported XML byte encoding.")
        }
        val offset = minOf(detected.startOffset, bytes.size)
        val stream = ByteArrayInputStream(bytes, offset, bytes.size - offset)
        val charset = when {
            detected != ByteEncoding.SINGLE_BYTE -> Charset.forName(detected.charsetName)
            !explicitCharsetName.isNullOrBlank() -> try {
                Charset.forName(explicitCharsetName)
            } catch (_: Throwable) {
                StandardCharsets.UTF_8
            }
            else -> detectDeclaredSingleByteCharset(bytes, bytes.size) ?: StandardCharsets.UTF_8
        }
        return InputStreamReader(stream, charset)
    }

    private fun openDecodedXmlStreamReader(input: InputStream, explicitCharsetName: String?): Reader {
        val pb = PushbackInputStream(input, 256)
        val probe = ByteArray(256)
        var n = 0
        while (n < probe.size) {
            val r = pb.read(probe, n, probe.size - n)
            if (r <= 0) break
            n += r
        }
        val detected = detectByteEncoding(probe, n)
        if (detected.rejected) {
            throw SecurityException("Blocked unsupported XML byte encoding.")
        }
        val skip = minOf(detected.startOffset, n)
        if (n > skip) {
            pb.unread(probe, skip, n - skip)
        }
        val charset = when {
            detected != ByteEncoding.SINGLE_BYTE -> Charset.forName(detected.charsetName)
            !explicitCharsetName.isNullOrBlank() -> try {
                Charset.forName(explicitCharsetName)
            } catch (_: Throwable) {
                StandardCharsets.UTF_8
            }
            else -> detectDeclaredSingleByteCharset(probe, n) ?: StandardCharsets.UTF_8
        }
        return InputStreamReader(pb, charset)
    }

    private fun detectDeclaredSingleByteCharset(bytes: ByteArray, length: Int): Charset? {
        val probeLen = minOf(length, 256)
        val header = String(bytes, 0, probeLen, StandardCharsets.ISO_8859_1)
        if (!header.startsWith("<?xml")) return null
        val endPi = header.indexOf("?>")
        if (endPi < 0) return null
        val m = Regex("""encoding\s*=\s*['"]([A-Za-z0-9._\-]+)['"]""", RegexOption.IGNORE_CASE)
            .find(header.substring(0, endPi)) ?: return null
        return try {
            Charset.forName(m.groupValues[1])
        } catch (_: Throwable) {
            null
        }
    }

    private fun tryCreatePlatformPullParser(namespaceAware: Boolean): XmlPullParser? {
        val factory = try {
            XmlPullParserFactory.newInstance()
        } catch (_: Throwable) {
            null
        } ?: return null
        factory.isNamespaceAware = namespaceAware
        factory.isValidating = false
        try { factory.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false) } catch (_: Throwable) {}
        try { factory.setFeature("http://xmlpull.org/v1/doc/features.html#process-docdecl", false) } catch (_: Throwable) {}
        try { factory.setFeature("http://xml.org/sax/features/external-general-entities", false) } catch (_: Throwable) {}
        try { factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false) } catch (_: Throwable) {}
        return try {
            factory.newPullParser()?.let { EnforcingXmlPullParser(it) }
        } catch (_: Throwable) {
            null
        }
    }

    fun newSecurePullParser(namespaceAware: Boolean = true): XmlPullParser {
        return tryCreatePlatformPullParser(namespaceAware)
            ?: throw IllegalStateException("XmlPullParserFactory is unavailable in this runtime.")
    }

    fun openSecurePullParser(
        bytes: ByteArray,
        charsetName: String? = null,
        namespaceAware: Boolean = true
    ): XmlPullParser {
        val parser = newSecurePullParser(namespaceAware = namespaceAware)
        parser.setInput(PrologCheckingReader(openDecodedXmlReader(bytes, charsetName), allowCatalogPublicDoctype = false))
        return parser
    }

    fun openSecurePullParser(
        xml: String,
        namespaceAware: Boolean = true
    ): XmlPullParser {
        val parser = newSecurePullParser(namespaceAware = namespaceAware)
        parser.setInput(PrologCheckingReader(StringReader(xml), allowCatalogPublicDoctype = false))
        return parser
    }

    private fun resolveSafePredefinedEntityRef(name: String?, tokenText: String?): String {
        return when (name) {
            "lt" -> "<"
            "gt" -> ">"
            "amp" -> "&"
            "apos" -> "'"
            "quot" -> "\""
            else -> {
                if (name != null && name.startsWith("#") && !tokenText.isNullOrEmpty()) {
                    tokenText
                } else {
                    throw SecurityException("Blocked custom XML entity reference in untrusted document: &${name.orEmpty()};")
                }
            }
        }
    }

    fun parseSecureDom(bytes: ByteArray, namespaceAware: Boolean = false): Document {
        val checkedReader = PrologCheckingReader(openDecodedXmlReader(bytes, null), allowCatalogPublicDoctype = false)
        val domFactory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = namespaceAware
            isExpandEntityReferences = false
            isValidating = false
        }
        val doc = domFactory.newDocumentBuilder().newDocument()
        val pull = tryCreatePlatformPullParser(namespaceAware)
        if (pull != null) {
            pull.setInput(checkedReader)
            var current: Node = doc
            var nodeCount = 0
            var depth = 0
            var ev = pull.eventType
            while (ev != XmlPullParser.END_DOCUMENT) {
                when (ev) {
                    XmlPullParser.ENTITY_REF -> {
                        val resolved = resolveSafePredefinedEntityRef(pull.name, pull.text)
                        if (current !== doc && resolved.isNotEmpty()) {
                            val last = current.lastChild
                            if (last != null && last.nodeType == Node.TEXT_NODE) {
                                last.nodeValue = (last.nodeValue ?: "") + resolved
                            } else {
                                if (++nodeCount > MAX_DOM_NODES) {
                                    throw SecurityException("XML DOM complexity limit exceeded.")
                                }
                                current.appendChild(doc.createTextNode(resolved))
                            }
                        }
                    }
                    XmlPullParser.START_TAG -> {
                        if (++nodeCount > MAX_DOM_NODES || ++depth > MAX_DOM_DEPTH) {
                            throw SecurityException("XML DOM complexity limit exceeded.")
                        }
                        val rawName = pull.name ?: "node"
                        val prefix = pull.prefix
                        val qName = if (!prefix.isNullOrEmpty() && !rawName.contains(':')) "$prefix:$rawName" else rawName
                        val nsUri = pull.namespace?.takeIf { it.isNotEmpty() }
                        val elem = if (namespaceAware && nsUri != null) {
                            doc.createElementNS(nsUri, qName)
                        } else {
                            doc.createElement(qName)
                        }
                        val attrCount = pull.attributeCount
                        for (i in 0 until attrCount) {
                            val aName = pull.getAttributeName(i) ?: continue
                            val aPrefix = pull.getAttributePrefix(i)
                            val aQName = if (!aPrefix.isNullOrEmpty() && !aName.contains(':')) "$aPrefix:$aName" else aName
                            val aNs = pull.getAttributeNamespace(i)?.takeIf { it.isNotEmpty() }
                            val aVal = pull.getAttributeValue(i) ?: ""
                            if (namespaceAware && aNs != null) {
                                elem.setAttributeNS(aNs, aQName, aVal)
                            } else {
                                elem.setAttribute(aQName, aVal)
                            }
                        }
                        current.appendChild(elem)
                        current = elem
                    }
                    XmlPullParser.TEXT, XmlPullParser.CDSECT -> {
                        val txt = pull.text
                        if (!txt.isNullOrEmpty() && current !== doc) {
                            val last = current.lastChild
                            if (last != null && last.nodeType == Node.TEXT_NODE) {
                                last.nodeValue = (last.nodeValue ?: "") + txt
                            } else {
                                if (++nodeCount > MAX_DOM_NODES) {
                                    throw SecurityException("XML DOM complexity limit exceeded.")
                                }
                                current.appendChild(doc.createTextNode(txt))
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        if (depth > 0) depth--
                        current = current.parentNode ?: doc
                    }
                }
                ev = pull.nextToken()
            }
        } else {
            val saxFactory = SAXParserFactory.newInstance().apply {
                isNamespaceAware = namespaceAware
                isValidating = false
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                setFeature("http://xml.org/sax/features/external-general-entities", false)
                setFeature("http://xml.org/sax/features/external-parameter-entities", false)
                try { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) } catch (_: Throwable) {}
            }
            val saxParser = saxFactory.newSAXParser()
            try { saxParser.setProperty("http://javax.xml.XMLConstants/property/accessExternalDTD", "") } catch (_: Throwable) {}
            try { saxParser.setProperty("http://javax.xml.XMLConstants/property/accessExternalSchema", "") } catch (_: Throwable) {}
            var current: Node = doc
            var nodeCount = 0
            var depth = 0
            val reader = saxParser.xmlReader
            val handler = object : DefaultHandler() {
                override fun resolveEntity(publicId: String?, systemId: String?): InputSource {
                    throw SecurityException("Blocked external entity resolution in untrusted XML document.")
                }

                override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes) {
                    if (++nodeCount > MAX_DOM_NODES || ++depth > MAX_DOM_DEPTH) {
                        throw SecurityException("XML DOM complexity limit exceeded.")
                    }
                    val resolvedQName = qName?.takeIf { it.isNotEmpty() } ?: localName?.takeIf { it.isNotEmpty() } ?: "node"
                    val nsUri = uri?.takeIf { it.isNotEmpty() }
                    val elem = if (namespaceAware && nsUri != null) {
                        doc.createElementNS(nsUri, resolvedQName)
                    } else {
                        doc.createElement(resolvedQName)
                    }
                    for (i in 0 until attributes.length) {
                        val aQName = attributes.getQName(i)?.takeIf { it.isNotEmpty() }
                            ?: attributes.getLocalName(i)?.takeIf { it.isNotEmpty() }
                            ?: continue
                        val aNs = attributes.getURI(i)?.takeIf { it.isNotEmpty() }
                        val aVal = attributes.getValue(i) ?: ""
                        if (namespaceAware && aNs != null) {
                            elem.setAttributeNS(aNs, aQName, aVal)
                        } else {
                            elem.setAttribute(aQName, aVal)
                        }
                    }
                    current.appendChild(elem)
                    current = elem
                }

                override fun characters(ch: CharArray, start: Int, length: Int) {
                    if (length > 0 && current !== doc) {
                        val chunk = String(ch, start, length)
                        val last = current.lastChild
                        if (last != null && last.nodeType == Node.TEXT_NODE) {
                            last.nodeValue = (last.nodeValue ?: "") + chunk
                        } else {
                            if (++nodeCount > MAX_DOM_NODES) {
                                throw SecurityException("XML DOM complexity limit exceeded.")
                            }
                            current.appendChild(doc.createTextNode(chunk))
                        }
                    }
                }

                override fun endElement(uri: String?, localName: String?, qName: String?) {
                    if (depth > 0) depth--
                    current = current.parentNode ?: doc
                }
            }
            reader.entityResolver = handler
            reader.contentHandler = handler
            reader.dtdHandler = handler
            reader.errorHandler = handler
            reader.parse(InputSource(checkedReader))
        }
        if (doc.documentElement == null) {
            throw IllegalArgumentException("XML document contains no root element.")
        }
        return doc
    }
}
