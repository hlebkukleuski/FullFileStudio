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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SponsorNamesTest {

    @Test
    fun ordinaryNicknamesInSupportedAlphabetsAreAccepted() {
        assertEquals("Jane Doe", SponsorNames.normalize("  Jane   Doe "))
        assertEquals("Jane Doe", SponsorNames.normalize("Jane\u00A0Doe"))
        assertEquals("Tab Name", SponsorNames.normalize("Tab\tName"))
        assertEquals("Line Break", SponsorNames.normalize("Line\u2028Break"))
        assertEquals("\u041A\u0430\u0440\u043B", SponsorNames.normalize("\u041A\u0430\u0440\u043B"))
        assertEquals("\u0490\u0430\u043D\u043D\u0430 \u0407\u0436\u0430\u043A", SponsorNames.normalize("\u0490\u0430\u043D\u043D\u0430 \u0407\u0436\u0430\u043A"))
        assertEquals("J\u00FCrgen M\u00FCller", SponsorNames.normalize("J\u00FCrgen M\u00FCller"))
        assertEquals("Za\u017C\u00F3\u0142\u0107 G\u0119\u015Bl\u0105", SponsorNames.normalize("Za\u017C\u00F3\u0142\u0107 G\u0119\u015Bl\u0105"))
        assertEquals("Fran\u00E7ois \u0152uvre", SponsorNames.normalize("Fran\u00E7ois \u0152uvre"))
        assertEquals("\u674E\u5C0F\u9F99", SponsorNames.normalize("\u674E\u5C0F\u9F99"))
        assertEquals("O'Brien", SponsorNames.normalize("O'Brien"))
        assertEquals("neo_42", SponsorNames.normalize("neo_42"))
        assertEquals("Anna-Maria", SponsorNames.normalize("Anna-Maria"))
        assertEquals("Jos\u00E9", SponsorNames.normalize("Jose\u0301"))
        assertEquals("Ab", SponsorNames.normalize("Ab"))
        assertEquals("a".repeat(32), SponsorNames.normalize("a".repeat(32)))
    }

    @Test
    fun anythingThatCouldFormALinkIsRejected() {
        listOf(
            "example.com", "https://example", "http example", "HTTP Jane", "www example", "WWW",
            "t.me/jane", "jane@mail", "@jane", "a/b", "a:b", "a\\b", "a#b", "a?b", "a=b", "a&b", "a%2Fb",
            "example\uFF0Ecom", "example\u3002com", "example\uFE52com", "example\u2024com", "example\u00B7com",
            "jane\uFF20mail", "jane\uFF0Fx", "a\u2215b", "a\u2044b"
        ).forEach { assertNull("must reject: ${codes(it)}", SponsorNames.normalize(it)) }
    }

    @Test
    fun spoofingAndInvisibleCharactersAreRejected() {
        listOf(
            "P\u0430ypal", "Jane\u0414", "\u674ELi", "Ja\u200Bne", "Ja\u200Dne", "\u202Eenaj", "Jane\u2066x",
            "Ja\u0301\u0301\u0301ne", "\u0411\u0483\u0411", "Jane\u00AD", "\uFEFFJane", "\u001CJane", "Jane\u001F", "\uFF2A\uFF41\uFF4E\uFF45"
        ).forEach { assertNull("must reject: ${codes(it)}", SponsorNames.normalize(it)) }
    }

    @Test
    fun malformedOrOutOfRangeInputIsRejected() {
        listOf(
            "", " ", "J", "a".repeat(33), "1234", "-- __", "<script>", "Quote\"Name", "Bell\u0007Name",
            "\uD83C\uDFA9\uD83C\uDFA9", "Jane\uD83C\uDFA9", "Jane\u00D7Doe", "Jane\u00F7Doe"
        ).forEach { assertNull("must reject: ${codes(it)}", SponsorNames.normalize(it)) }
    }

    private fun codes(value: String): String = value.map { "%04X".format(it.code) }.joinToString(" ")
}
