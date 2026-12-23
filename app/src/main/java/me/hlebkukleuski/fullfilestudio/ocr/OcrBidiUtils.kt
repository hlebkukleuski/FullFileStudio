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

package me.hlebkukleuski.fullfilestudio.ocr

import java.text.Bidi

/**
 * Unicode UAX #9 Bidirectional (Bidi) & Right-to-Left (RTL) layout utilities built on standard
 * [java.text.Bidi]. Handles:
 * 1. Fast O(N) short-circuiting so pure LTR lines (Latin, Cyrillic, CJK) pay zero Bidi overhead.
 * 2. Logical-to-visual grapheme ordering for native RTL/Bidi lines (Arabic, Hebrew, mixed RTL+digits/Latin)
 *    so each logical character binds to its true visual [OcrQuad] while selection & clipboard export
 *    remain in valid logical Unicode reading order.
 * 3. Visual-to-logical CTC token conversion for left-to-right raster recognizers reading RTL text.
 */
internal object OcrBidiUtils {

    internal data class BidiGraphemeLayout(
        val lineIsRtl: Boolean,
        /** `visualToLogical[v]` gives the logical grapheme index placed at visual slot `v` (left -> right). */
        val visualToLogical: IntArray,
        /** `logicalIsRtl[i]` is true when logical grapheme `i` belongs to an odd (RTL) Bidi embedding level. */
        val logicalIsRtl: BooleanArray
    )

    internal fun isStrongRtlCodePoint(cp: Int): Boolean {
        val dir = Character.getDirectionality(cp)
        return dir == Character.DIRECTIONALITY_RIGHT_TO_LEFT ||
            dir == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC
    }

    internal fun isStrongLtrCodePoint(cp: Int): Boolean =
        Character.getDirectionality(cp) == Character.DIRECTIONALITY_LEFT_TO_RIGHT

    internal fun containsRtlText(text: String): Boolean {
        if (text.isEmpty()) return false
        val chars = text.toCharArray()
        return Bidi.requiresBidi(chars, 0, chars.size)
    }

    internal fun isLinePrimarilyRtl(text: String): Boolean {
        if (!containsRtlText(text)) return false
        var strongRtl = 0
        var strongLtr = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            when {
                isStrongRtlCodePoint(cp) -> strongRtl++
                isStrongLtrCodePoint(cp) -> strongLtr++
            }
            i += Character.charCount(cp)
        }
        if (strongRtl == 0) return false
        val bidi = Bidi(text, Bidi.DIRECTION_DEFAULT_LEFT_TO_RIGHT)
        return !bidi.baseIsLeftToRight() || strongRtl > strongLtr
    }

    /**
     * Determines paragraph direction for a **visual** left-to-right string (e.g. raw CTC output or
     * visually sorted word lists). Unlike [isLinePrimarilyRtl], this NEVER applies logical UAX #9
     * P2/P3 first-strong-character lookup to the leftmost visual glyph — otherwise an LTR sentence
     * starting with one RTL word (e.g. visual `"םולש means hello in Hebrew"`) would be misclassified
     * as RTL and have its entire English tail reversed.
     */
    internal fun isVisualLinePrimarilyRtl(visualText: String): Boolean {
        if (!containsRtlText(visualText)) return false
        var strongRtlChars = 0
        var strongLtrChars = 0
        var rtlWords = 0
        var ltrWords = 0
        var firstStrongWordIsRtl: Boolean? = null
        var lastStrongWordIsRtl = false

        var i = 0
        val len = visualText.length
        while (i < len) {
            while (i < len && visualText[i].isWhitespace()) i++
            if (i >= len) break
            var wordRtl = false
            var wordLtr = false
            while (i < len && !visualText[i].isWhitespace()) {
                val cp = visualText.codePointAt(i)
                when {
                    isStrongRtlCodePoint(cp) -> {
                        strongRtlChars++
                        wordRtl = true
                    }
                    isStrongLtrCodePoint(cp) -> {
                        strongLtrChars++
                        wordLtr = true
                    }
                }
                i += Character.charCount(cp)
            }
            if (wordRtl) {
                rtlWords++
                if (firstStrongWordIsRtl == null) firstStrongWordIsRtl = true
                lastStrongWordIsRtl = true
            } else if (wordLtr) {
                ltrWords++
                if (firstStrongWordIsRtl == null) firstStrongWordIsRtl = false
                lastStrongWordIsRtl = false
            }
        }
        if (strongRtlChars == 0) return false
        if (strongLtrChars == 0) return true
        // A line flanked on BOTH outer visual edges by RTL words (e.g. `שלום https://... עולם`
        // or `שלום New York, USA עולם`) is an RTL paragraph embedding an LTR span.
        if (firstStrongWordIsRtl == true && lastStrongWordIsRtl && rtlWords >= 2 && ltrWords <= rtlWords + 1) {
            return true
        }
        if (rtlWords != ltrWords) return rtlWords > ltrWords
        return strongRtlChars > strongLtrChars
    }

    internal enum class VisualWordDir { RTL, LTR, NEUTRAL_NUM }

    internal fun classifyVisualWord(word: String): VisualWordDir {
        if (word.isEmpty()) return VisualWordDir.NEUTRAL_NUM
        var sawLtr = false
        var i = 0
        while (i < word.length) {
            val cp = word.codePointAt(i)
            when {
                isStrongRtlCodePoint(cp) -> return VisualWordDir.RTL
                isStrongLtrCodePoint(cp) -> sawLtr = true
            }
            i += Character.charCount(cp)
        }
        return if (sawLtr) VisualWordDir.LTR else VisualWordDir.NEUTRAL_NUM
    }

    internal data class OrderedVisualWord<T>(
        val item: T,
        val visualIndex: Int,
        val dir: VisualWordDir,
        val runId: Int,
        val runMinVisualIndex: Int,
        val runMaxVisualIndex: Int
    )

    /**
     * Converts a visually left-to-right list of already-logical words into logical reading order
     * using UAX #9 paragraph/island rules:
     * - RTL-majority lines reverse run order while preserving multi-word LTR phrases (`New York`,
     *   `Page 12`) and keeping separate pure-numeric tokens (`100`, `200`) in RTL order.
     * - LTR-majority lines keep outer LTR order while reversing each contiguous RTL island
     *   (including pure numeric/neutral bridges such as `Hello שלום 2026 עולם`).
     */
    internal fun <T> orderVisualWordsToLogical(
        visualWords: List<T>,
        textOf: (T) -> String
    ): Pair<Boolean, List<OrderedVisualWord<T>>> {
        if (visualWords.isEmpty()) return false to emptyList()
        val combinedVisual = visualWords.joinToString(" ") { textOf(it) }
        if (!containsRtlText(combinedVisual)) {
            return false to visualWords.mapIndexed { idx, w ->
                OrderedVisualWord(w, idx, classifyVisualWord(textOf(w)), idx, idx, idx)
            }
        }
        val lineIsRtl = isVisualLinePrimarilyRtl(combinedVisual)
        val dirs = Array(visualWords.size) { classifyVisualWord(textOf(visualWords[it])) }

        data class WordRun(
            val kind: VisualWordDir,
            val minVisIdx: Int,
            var maxVisIdx: Int,
            val indices: MutableList<Int>
        )

        val runs = ArrayList<WordRun>()
        for (visIdx in visualWords.indices) {
            val d = dirs[visIdx]
            val last = runs.lastOrNull()
            val canMerge = when {
                last == null -> false
                d == VisualWordDir.RTL && last.kind == VisualWordDir.RTL -> true
                d == VisualWordDir.LTR && last.kind == VisualWordDir.LTR -> true
                // Merge a pure number/neutral token with an adjacent strong LTR word (`Page 12`, `12 px`),
                // but NEVER merge two standalone pure numbers (`100 200`) in an RTL line.
                lineIsRtl && d == VisualWordDir.NEUTRAL_NUM && last.kind == VisualWordDir.LTR -> true
                lineIsRtl && d == VisualWordDir.LTR && last.kind == VisualWordDir.NEUTRAL_NUM && last.indices.size == 1 -> true
                else -> false
            }
            if (canMerge && last != null) {
                if (last.kind == VisualWordDir.NEUTRAL_NUM && d == VisualWordDir.LTR) {
                    runs[runs.lastIndex] = WordRun(VisualWordDir.LTR, last.minVisIdx, visIdx, (last.indices + visIdx).toMutableList())
                } else {
                    last.indices.add(visIdx)
                    last.maxVisIdx = visIdx
                }
            } else {
                runs.add(WordRun(d, visIdx, visIdx, mutableListOf(visIdx)))
            }
        }

        val out = ArrayList<OrderedVisualWord<T>>(visualWords.size)
        var nextRunId = 0
        fun emitRun(run: WordRun, reverseWords: Boolean) {
            val rid = nextRunId++
            val orderedIndices = if (reverseWords) run.indices.asReversed() else run.indices
            for (vIdx in orderedIndices) {
                out.add(
                    OrderedVisualWord(
                        item = visualWords[vIdx],
                        visualIndex = vIdx,
                        dir = dirs[vIdx],
                        runId = rid,
                        runMinVisualIndex = run.minVisIdx,
                        runMaxVisualIndex = run.maxVisIdx
                    )
                )
            }
        }

        if (lineIsRtl) {
            for (rIdx in runs.lastIndex downTo 0) {
                val run = runs[rIdx]
                emitRun(run, reverseWords = run.kind == VisualWordDir.RTL)
            }
        } else {
            var rIdx = 0
            while (rIdx < runs.size) {
                if (runs[rIdx].kind != VisualWordDir.RTL) {
                    emitRun(runs[rIdx], reverseWords = false)
                    rIdx++
                    continue
                }
                val islandStart = rIdx
                var islandEnd = rIdx
                var scan = rIdx + 1
                while (scan < runs.size) {
                    val k = runs[scan].kind
                    if (k == VisualWordDir.RTL) {
                        islandEnd = scan
                        scan++
                    } else if (k == VisualWordDir.NEUTRAL_NUM) {
                        scan++
                    } else {
                        break
                    }
                }
                val islandMin = runs[islandStart].minVisIdx
                val islandMax = runs[islandEnd].maxVisIdx
                val islandRunId = nextRunId++
                for (j in islandEnd downTo islandStart) {
                    val run = runs[j]
                    val orderedIndices = if (run.kind == VisualWordDir.RTL) run.indices.asReversed() else run.indices
                    for (vIdx in orderedIndices) {
                        out.add(
                            OrderedVisualWord(
                                item = visualWords[vIdx],
                                visualIndex = vIdx,
                                dir = dirs[vIdx],
                                runId = islandRunId,
                                runMinVisualIndex = islandMin,
                                runMaxVisualIndex = islandMax
                            )
                        )
                    }
                }
                rIdx = islandEnd + 1
            }
        }
        return lineIsRtl to out
    }

    /**
     * Computes exact visual left-to-right placement for [graphemes] extracted from logical [text].
     */
    internal fun computeBidiGraphemeLayout(
        text: String,
        graphemes: List<String>
    ): BidiGraphemeLayout {
        val n = graphemes.size
        if (n == 0) {
            return BidiGraphemeLayout(false, IntArray(0), BooleanArray(0))
        }
        if (!containsRtlText(text)) {
            return BidiGraphemeLayout(
                lineIsRtl = false,
                visualToLogical = IntArray(n) { it },
                logicalIsRtl = BooleanArray(n)
            )
        }

        val lineIsRtl = isLinePrimarilyRtl(text)
        val baseDir = if (lineIsRtl) Bidi.DIRECTION_RIGHT_TO_LEFT else Bidi.DIRECTION_LEFT_TO_RIGHT
        val bidi = Bidi(text, baseDir)

        val levels = ByteArray(n)
        val logicalIsRtl = BooleanArray(n)
        var offset = 0
        for (i in 0 until n) {
            val lvl = bidi.getLevelAt(offset.coerceIn(0, (text.length - 1).coerceAtLeast(0)))
            levels[i] = lvl.toByte()
            logicalIsRtl[i] = (lvl and 1) == 1
            offset += graphemes[i].length
        }

        val boxedIndices = Array(n) { it }
        Bidi.reorderVisually(levels, 0, boxedIndices, 0, n)
        val visualToLogical = IntArray(n) { boxedIndices[it] }
        return BidiGraphemeLayout(
            lineIsRtl = lineIsRtl,
            visualToLogical = visualToLogical,
            logicalIsRtl = logicalIsRtl
        )
    }

    /**
     * Resolves UAX #9 per-token RTL embedding flags (`odd level == true`) for a logical sequence
     * of CTC tokens so trailing punctuation, combining marks, and spaces inherit the true Bidi
     * run direction instead of falsely flipping selection handles.
     */
    internal fun computeLogicalTokenRtlFlags(
        tokens: List<DecodedCtcToken>,
        lineIsRtl: Boolean
    ): BooleanArray {
        val n = tokens.size
        if (n == 0) return BooleanArray(0)
        val text = tokens.joinToString("") { it.text }
        if (!containsRtlText(text)) return BooleanArray(n)
        val baseDir = if (lineIsRtl) Bidi.DIRECTION_RIGHT_TO_LEFT else Bidi.DIRECTION_LEFT_TO_RIGHT
        val bidi = Bidi(text, baseDir)
        val flags = BooleanArray(n)
        var offset = 0
        for (i in 0 until n) {
            val tokLen = tokens[i].text.length
            if (tokLen > 0) {
                val lvl = bidi.getLevelAt(offset.coerceIn(0, (text.length - 1).coerceAtLeast(0)))
                flags[i] = (lvl and 1) == 1
                offset += tokLen
            } else {
                flags[i] = lineIsRtl
            }
        }
        return flags
    }

    private enum class VisualTokenDir { RTL, LTR, NUM, SPACE, NEUTRAL }

    private fun classifyVisualToken(tok: DecodedCtcToken): VisualTokenDir {
        if (tok.text.isBlank()) return VisualTokenDir.SPACE
        var sawLtr = false
        var sawNum = false
        var i = 0
        while (i < tok.text.length) {
            val cp = tok.text.codePointAt(i)
            val dir = Character.getDirectionality(cp)
            when (dir) {
                Character.DIRECTIONALITY_RIGHT_TO_LEFT,
                Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC -> return VisualTokenDir.RTL
                Character.DIRECTIONALITY_LEFT_TO_RIGHT -> sawLtr = true
                Character.DIRECTIONALITY_EUROPEAN_NUMBER,
                Character.DIRECTIONALITY_ARABIC_NUMBER -> sawNum = true
            }
            i += Character.charCount(cp)
        }
        return when {
            sawLtr -> VisualTokenDir.LTR
            sawNum -> VisualTokenDir.NUM
            else -> VisualTokenDir.NEUTRAL
        }
    }

    private fun isNonSpacingMarkToken(tok: DecodedCtcToken): Boolean {
        if (tok.text.isEmpty()) return false
        var i = 0
        while (i < tok.text.length) {
            val cp = tok.text.codePointAt(i)
            if (Character.getDirectionality(cp) != Character.DIRECTIONALITY_NONSPACING_MARK) return false
            i += Character.charCount(cp)
        }
        return true
    }

    private fun mirrorBidiBracketToken(tok: DecodedCtcToken): DecodedCtcToken {
        if (tok.text.length != 1) return tok
        val mirrored = when (tok.text[0]) {
            '(' -> ")"
            ')' -> "("
            '[' -> "]"
            ']' -> "["
            '{' -> "}"
            '}' -> "{"
            '<' -> ">"
            '>' -> "<"
            '«' -> "»"
            '»' -> "«"
            else -> return tok
        }
        return tok.copy(text = mirrored)
    }

    /**
     * Reverses a visual RTL/neutral token run into logical order while:
     * 1. Keeping each base character together with its trailing Unicode `Mn` combining marks
     *    (Arabic harakat / Hebrew niqqud) so marks remain logically AFTER their base letter.
     * 2. Applying UAX #9 bracket mirroring (`(` ↔ `)`, `[` ↔ `]`, etc.) to standalone brackets
     *    reversed in RTL order.
     */
    private fun appendRunReversedPreservingMarks(
        tokens: List<DecodedCtcToken>,
        out: MutableList<DecodedCtcToken>,
        mirrorBrackets: Boolean
    ) {
        if (tokens.isEmpty()) return
        val clusters = ArrayList<List<DecodedCtcToken>>(tokens.size)
        var i = 0
        // If CTC emitted a combining mark slightly left of its base glyph (index 0 in visual order),
        // bind it AFTER the immediately following base glyph so logical Unicode ordering stays intact.
        val leadingMarks = ArrayList<DecodedCtcToken>(2)
        while (i < tokens.size && isNonSpacingMarkToken(tokens[i])) {
            leadingMarks.add(tokens[i])
            i++
        }
        if (i >= tokens.size) {
            out.addAll(leadingMarks)
            return
        }
        while (i < tokens.size) {
            val cluster = ArrayList<DecodedCtcToken>(2)
            val base = if (mirrorBrackets) mirrorBidiBracketToken(tokens[i]) else tokens[i]
            cluster.add(base)
            if (leadingMarks.isNotEmpty()) {
                cluster.addAll(leadingMarks)
                leadingMarks.clear()
            }
            i++
            while (i < tokens.size && isNonSpacingMarkToken(tokens[i])) {
                cluster.add(tokens[i])
                i++
            }
            clusters.add(cluster)
        }
        for (cIdx in clusters.lastIndex downTo 0) {
            out.addAll(clusters[cIdx])
        }
    }

    /**
     * Converts visually left-to-right CTC tokens into logical Unicode reading order whenever the
     * decoded strip contains strong RTL characters, preserving each token's visual `startStep..endStep`
     * so downstream glyph projection places every logical character at its true horizontal position.
     *
     * Handles both RTL-majority lines (preserving formatted numbers such as `3.14`, `1,000`,
     * `2026-12-16`, `12:30`, `+$10`, `-$10`, `50%`, URLs, parenthesized spans, and multi-word
     * LTR phrases like `New York, USA`) and LTR-majority lines containing embedded RTL runs
     * (reversing each embedded RTL island while keeping surrounding LTR words in left-to-right order).
     */
    internal fun reorderVisualCtcTokensToLogical(
        visualTokens: List<DecodedCtcToken>
    ): Pair<String, List<DecodedCtcToken>> {
        if (visualTokens.isEmpty()) return "" to emptyList()
        val rawVisual = visualTokens.joinToString("") { it.text }
        if (!containsRtlText(rawVisual)) {
            return rawVisual to visualTokens
        }

        val n = visualTokens.size
        val dirs = Array(n) { classifyVisualToken(visualTokens[it]) }

        // Pass 1: Bind combining marks (harakat, niqqud, etc.) to their base glyph
        if (n > 1 && dirs[0] == VisualTokenDir.NEUTRAL && isNonSpacingMarkToken(visualTokens[0])) {
            val next = dirs[1]
            if (next == VisualTokenDir.RTL || next == VisualTokenDir.LTR || next == VisualTokenDir.NUM) {
                dirs[0] = next
            }
        }
        for (i in 1 until n) {
            if (dirs[i] == VisualTokenDir.NEUTRAL && isNonSpacingMarkToken(visualTokens[i])) {
                val prev = dirs[i - 1]
                if (prev == VisualTokenDir.RTL || prev == VisualTokenDir.LTR || prev == VisualTokenDir.NUM) {
                    dirs[i] = prev
                }
            }
        }

        // Pass 2: Numeric separators, multi-char URL/identifier punctuation, and signed currency prefixes/suffixes
        fun isLtrOrNum(d: VisualTokenDir): Boolean = d == VisualTokenDir.LTR || d == VisualTokenDir.NUM
        val ltrConnectorPunct = ".-_/@:?=&+#~"

        // 2a. Contiguous URL / path / query punctuation runs between LTR/NUM tokens (e.g. `://`, `/?`, `=&`)
        run {
            var i = 0
            while (i < n) {
                if (dirs[i] == VisualTokenDir.NEUTRAL && visualTokens[i].text.length == 1 && visualTokens[i].text[0] in ltrConnectorPunct) {
                    val spanStart = i
                    while (i < n && dirs[i] == VisualTokenDir.NEUTRAL && visualTokens[i].text.length == 1 && visualTokens[i].text[0] in ltrConnectorPunct) {
                        i++
                    }
                    val prevDir = if (spanStart > 0) dirs[spanStart - 1] else VisualTokenDir.SPACE
                    val nextDir = if (i < n) dirs[i] else VisualTokenDir.SPACE
                    if (isLtrOrNum(prevDir) && isLtrOrNum(nextDir) && (prevDir == VisualTokenDir.LTR || nextDir == VisualTokenDir.LTR)) {
                        for (k in spanStart until i) dirs[k] = VisualTokenDir.LTR
                    }
                } else {
                    i++
                }
            }
        }

        // 2b. Single-char numeric separators & RTL intra-word punctuation
        for (i in 0 until n) {
            if (dirs[i] != VisualTokenDir.NEUTRAL) continue
            val t = visualTokens[i].text
            if (t.length != 1) continue
            val ch = t[0]
            val prevDir = if (i > 0) dirs[i - 1] else VisualTokenDir.SPACE
            val nextDir = if (i + 1 < n) dirs[i + 1] else VisualTokenDir.SPACE
            when {
                ch in ".,:/-–" && prevDir == VisualTokenDir.NUM && nextDir == VisualTokenDir.NUM -> {
                    dirs[i] = VisualTokenDir.NUM
                }
                ch in "-'׳״" && prevDir == VisualTokenDir.RTL && nextDir == VisualTokenDir.RTL -> {
                    dirs[i] = VisualTokenDir.RTL
                }
            }
        }

        // 2c. Prefix numeric terminators right-to-left so chained prefixes like `+$10` / `-$10` bind completely
        for (i in n - 1 downTo 0) {
            if (dirs[i] != VisualTokenDir.NEUTRAL) continue
            val t = visualTokens[i].text
            if (t.length != 1) continue
            val ch = t[0]
            val prevDir = if (i > 0) dirs[i - 1] else VisualTokenDir.SPACE
            val nextDir = if (i + 1 < n) dirs[i + 1] else VisualTokenDir.SPACE
            if (ch in "+-\$€£¥₪₽#" && nextDir == VisualTokenDir.NUM && prevDir != VisualTokenDir.RTL) {
                dirs[i] = VisualTokenDir.NUM
            }
        }

        // 2d. Suffix numeric terminators left-to-right (e.g. `50%`, `100$`)
        for (i in 0 until n) {
            if (dirs[i] != VisualTokenDir.NEUTRAL) continue
            val t = visualTokens[i].text
            if (t.length != 1) continue
            val ch = t[0]
            val prevDir = if (i > 0) dirs[i - 1] else VisualTokenDir.SPACE
            val nextDir = if (i + 1 < n) dirs[i + 1] else VisualTokenDir.SPACE
            if (ch in "%\$€£¥₪₽" && prevDir == VisualTokenDir.NUM && nextDir != VisualTokenDir.RTL) {
                dirs[i] = VisualTokenDir.NUM
            }
        }

        // Pass 3: Merge spaces & comma/semicolon/ampersand separators bridging LTR phrases
        // (e.g. `"New York, USA"`, `"Page 12"`, `"12 px"`), and promote paired brackets enclosing
        // strong LTR content (`(New York)`, `foo(x)`) per UAX #9 N0 so they stay unmirrored in LTR flow.
        run {
            var i = 0
            while (i < n) {
                val isBridgeToken = dirs[i] == VisualTokenDir.SPACE ||
                    (dirs[i] == VisualTokenDir.NEUTRAL && visualTokens[i].text.length == 1 && visualTokens[i].text[0] in ",;&/")
                if (isBridgeToken) {
                    val bridgeStart = i
                    var hasSpace = false
                    while (i < n) {
                        val sp = dirs[i] == VisualTokenDir.SPACE
                        val sep = dirs[i] == VisualTokenDir.NEUTRAL && visualTokens[i].text.length == 1 && visualTokens[i].text[0] in ",;&/"
                        if (!sp && !sep) break
                        if (sp) hasSpace = true
                        i++
                    }
                    val prevDir = if (bridgeStart > 0) dirs[bridgeStart - 1] else null
                    val nextDir = if (i < n) dirs[i] else null
                    val bridgesLtrPhrase = hasSpace && prevDir != null && nextDir != null &&
                        isLtrOrNum(prevDir) && isLtrOrNum(nextDir) &&
                        (prevDir == VisualTokenDir.LTR || nextDir == VisualTokenDir.LTR)
                    if (bridgesLtrPhrase) {
                        for (k in bridgeStart until i) dirs[k] = VisualTokenDir.LTR
                    }
                } else {
                    i++
                }
            }
        }

        // UAX #9 N0 paired brackets enclosing strong LTR (and no strong RTL) resolve to LTR
        run {
            val openStack = ArrayDeque<Pair<Int, Char>>()
            for (i in 0 until n) {
                if (dirs[i] != VisualTokenDir.NEUTRAL || visualTokens[i].text.length != 1) continue
                val ch = visualTokens[i].text[0]
                when (ch) {
                    '(', '[', '{', '<' -> openStack.addLast(i to ch)
                    ')', ']', '}', '>' -> {
                        val expectedOpen = when (ch) {
                            ')' -> '('
                            ']' -> '['
                            '}' -> '{'
                            else -> '<'
                        }
                        var matchIdx = -1
                        while (openStack.isNotEmpty()) {
                            val top = openStack.removeLast()
                            if (top.second == expectedOpen) {
                                matchIdx = top.first
                                break
                            }
                        }
                        if (matchIdx >= 0) {
                            var hasStrongLtr = false
                            var hasStrongRtl = false
                            for (k in matchIdx + 1 until i) {
                                if (dirs[k] == VisualTokenDir.LTR) hasStrongLtr = true
                                if (dirs[k] == VisualTokenDir.RTL) hasStrongRtl = true
                            }
                            if (hasStrongLtr && !hasStrongRtl) {
                                dirs[matchIdx] = VisualTokenDir.LTR
                                dirs[i] = VisualTokenDir.LTR
                            }
                        }
                    }
                }
            }
        }

        // Build visual runs (each run is either LTR-like [LTR/NUM], RTL, SPACE, or NEUTRAL)
        data class VisualRun(val kind: VisualTokenDir, val tokens: MutableList<DecodedCtcToken>)
        val runs = ArrayList<VisualRun>()
        for (i in 0 until n) {
            val d = when (dirs[i]) {
                VisualTokenDir.NUM -> VisualTokenDir.LTR
                else -> dirs[i]
            }
            val tok = visualTokens[i]
            val last = runs.lastOrNull()
            if (d == VisualTokenDir.SPACE || d == VisualTokenDir.NEUTRAL) {
                runs.add(VisualRun(d, mutableListOf(tok)))
            } else if (last != null && last.kind == d) {
                last.tokens.add(tok)
            } else {
                runs.add(VisualRun(d, mutableListOf(tok)))
            }
        }

        val lineIsRtl = isVisualLinePrimarilyRtl(rawVisual)
        val logicalTokens = ArrayList<DecodedCtcToken>(n)
        if (lineIsRtl) {
            for (rIdx in runs.lastIndex downTo 0) {
                val run = runs[rIdx]
                if (run.kind == VisualTokenDir.LTR) {
                    logicalTokens.addAll(run.tokens)
                } else {
                    appendRunReversedPreservingMarks(
                        tokens = run.tokens,
                        out = logicalTokens,
                        mirrorBrackets = (run.kind == VisualTokenDir.NEUTRAL)
                    )
                }
            }
        } else {
            // LTR-majority line with embedded RTL words/phrases: keep outer LTR flow left-to-right,
            // while reversing each contiguous RTL island (RTL runs joined by spaces/embedded numbers)
            // so e.g. visual "Hello World םלוע םולש!" becomes logical "Hello World שלום עולם!".
            var rIdx = 0
            while (rIdx < runs.size) {
                if (runs[rIdx].kind != VisualTokenDir.RTL) {
                    logicalTokens.addAll(runs[rIdx].tokens)
                    rIdx++
                    continue
                }
                val islandStart = rIdx
                var islandEnd = rIdx
                var scan = rIdx + 1
                while (scan < runs.size) {
                    val k = runs[scan].kind
                    if (k == VisualTokenDir.RTL) {
                        islandEnd = scan
                        scan++
                    } else if (k == VisualTokenDir.SPACE || k == VisualTokenDir.NEUTRAL ||
                        (k == VisualTokenDir.LTR && runs[scan].tokens.all { classifyVisualToken(it) != VisualTokenDir.LTR })
                    ) {
                        // Continue scanning only to see if another RTL run follows on the right
                        scan++
                    } else {
                        break
                    }
                }
                for (j in islandEnd downTo islandStart) {
                    val run = runs[j]
                    if (run.kind == VisualTokenDir.LTR) {
                        logicalTokens.addAll(run.tokens)
                    } else {
                        appendRunReversedPreservingMarks(
                            tokens = run.tokens,
                            out = logicalTokens,
                            mirrorBrackets = (run.kind == VisualTokenDir.NEUTRAL)
                        )
                    }
                }
                rIdx = islandEnd + 1
            }
        }
        val logicalText = logicalTokens.joinToString("") { it.text }
        return logicalText to logicalTokens
    }

    /**
     * Assigns true visual left-to-right `startStep..endStep` slots across `[spanStartStep, spanEndStep)`
     * to a list of CTC tokens that were ALREADY emitted in logical Unicode reading order (such as
     * `hebrew_ppocrv5_rec.onnx`, which outputs logical Hebrew/Bidi strings directly).
     * Keeps token text and logical order unchanged so clipboard export stays logical while each
     * logical character binds to its actual right-to-left (or embedded LTR) horizontal glyph box.
     */
    internal fun assignVisualStepsToLogicalCtcTokens(
        logicalTokens: List<DecodedCtcToken>,
        spanStartStep: Int,
        spanEndStep: Int
    ): List<DecodedCtcToken> {
        val n = logicalTokens.size
        if (n == 0) return emptyList()
        val text = logicalTokens.joinToString("") { it.text }
        if (!containsRtlText(text)) return logicalTokens
        val layout = computeBidiGraphemeLayout(text, logicalTokens.map { it.text })
        val logicalToVisual = IntArray(n)
        for (v in 0 until n) {
            logicalToVisual[layout.visualToLogical[v]] = v
        }
        val spanLen = (spanEndStep - spanStartStep).coerceAtLeast(1).toFloat()
        return List(n) { logIdx ->
            val v = logicalToVisual[logIdx]
            val s = (spanStartStep + (v.toFloat() / n) * spanLen).toInt().coerceIn(spanStartStep, (spanEndStep - 1).coerceAtLeast(spanStartStep))
            val e = (spanStartStep + ((v + 1f) / n) * spanLen).toInt().coerceIn(s, (spanEndStep - 1).coerceAtLeast(s))
            logicalTokens[logIdx].copy(startStep = s, endStep = e)
        }
    }
}
