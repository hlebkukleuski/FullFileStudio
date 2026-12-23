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

package me.hlebkukleuski.fullfilestudio.ui.viewer

import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import me.hlebkukleuski.fullfilestudio.core.document.Biff8XlsSession
import me.hlebkukleuski.fullfilestudio.feature.office.OdsSpreadsheetSession
import me.hlebkukleuski.fullfilestudio.feature.office.OoxmlSpreadsheetSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SpreadsheetAutoFilterTest {

    private fun buildXlsxFile(entries: Map<String, String>): File {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            for ((name, xml) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(xml.toByteArray(StandardCharsets.UTF_8))
                zos.closeEntry()
            }
        }
        return File.createTempFile("ffs_autofilter_", ".xlsx").apply {
            writeBytes(out.toByteArray())
            deleteOnExit()
        }
    }

    private fun baseWorkbook(sheetNames: List<String>): Map<String, String> {
        val sheetsXml = sheetNames.mapIndexed { idx, name ->
            """<sheet name="$name" sheetId="${idx + 1}" r:id="rId${idx + 1}"/>"""
        }.joinToString("")
        val relsXml = sheetNames.mapIndexed { idx, _ ->
            """<Relationship Id="rId${idx + 1}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet${idx + 1}.xml"/>"""
        }.joinToString("")
        return mapOf(
            "xl/workbook.xml" to """<?xml version="1.0" encoding="UTF-8"?>
                <workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"
                          xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
                  <sheets>$sheetsXml</sheets>
                </workbook>""".trimIndent(),
            "xl/_rels/workbook.xml.rels" to """<?xml version="1.0" encoding="UTF-8"?>
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">$relsXml</Relationships>""".trimIndent()
        )
    }

    @Test
    fun worksheetAutoFilterFiltersSortsRestoresPreHiddenRowsAndCopiesVisibleOnly() {
        val sheet1Xml = """<?xml version="1.0" encoding="UTF-8"?>
            <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <sheetData>
                <row r="1">
                  <c r="A1" t="inlineStr"><is><t>Item</t></is></c>
                  <c r="B1" t="inlineStr"><is><t>Category</t></is></c>
                  <c r="C1" t="inlineStr"><is><t>Price</t></is></c>
                </row>
                <row r="2" ht="20">
                  <c r="A2" t="inlineStr"><is><t>Bolt</t></is></c>
                  <c r="B2" t="inlineStr"><is><t>Hardware</t></is></c>
                  <c r="C2"><v>100</v></c>
                </row>
                <row r="3" ht="24" hidden="1">
                  <c r="A3" t="inlineStr"><is><t>Apple</t></is></c>
                  <c r="B3" t="inlineStr"><is><t>Food</t></is></c>
                  <c r="C3"><v>2</v></c>
                </row>
                <row r="4" ht="20">
                  <c r="A4" t="inlineStr"><is><t>Nut</t></is></c>
                  <c r="B4" t="inlineStr"><is><t>Hardware</t></is></c>
                  <c r="C4"><v>10</v></c>
                </row>
                <row r="5" ht="20">
                  <c r="A5" t="inlineStr"><is><t>BlankPrice</t></is></c>
                  <c r="B5" t="inlineStr"><is><t>Hardware</t></is></c>
                </row>
              </sheetData>
              <autoFilter ref="A1:C5">
                <filterColumn colId="1">
                  <filters>
                    <filter val="Hardware"/>
                  </filters>
                </filterColumn>
              </autoFilter>
            </worksheet>""".trimIndent()

        val xlsx = buildXlsxFile(baseWorkbook(listOf("Inventory")) + ("xl/worksheets/sheet1.xml" to sheet1Xml))
        val pfd = ParcelFileDescriptor.open(xlsx, ParcelFileDescriptor.MODE_READ_ONLY)
        OoxmlSpreadsheetSession(pfd).use { session ->
            val initialState = parseSheetFilterStateJson(session.getSheetFilterStateJson())
            assertNotNull(initialState)
            initialState!!
            assertTrue(initialState.hasFilter)
            assertTrue(initialState.fromFile)
            assertEquals(0, initialState.headerRow)
            assertEquals(4, initialState.lastRow)
            assertEquals(0, initialState.firstCol)
            assertEquals(2, initialState.lastCol)
            assertEquals(listOf("Item", "Category", "Price"), initialState.headers)
            assertTrue("Column B must be marked filtered from <filterColumn>", 1 in initialState.activeCols)
            assertEquals(3, initialState.visibleRows)
            assertEquals(4, initialState.totalDataRows)

            // Column B unique values must include both Hardware (selected=true) and Food (selected=false, hidden in file)
            val colB = parseSheetFilterColumnValuesJson(session.getSheetFilterColumnValuesJson(1))
            assertNotNull(colB)
            val byVal = colB!!.items.associateBy { it.value }
            assertEquals(3, byVal["Hardware"]?.count)
            assertEquals(true, byVal["Hardware"]?.selected)
            assertEquals(1, byVal["Food"]?.count)
            assertEquals(false, byVal["Food"]?.selected)

            // Clear all filters -> row 3 ("Apple", initially hidden="1" with ht="24") MUST become visible with height > 0!
            assertTrue(session.applySheetFilterCommand(buildClearAllFiltersCommand()))
            val clearedState = parseSheetFilterStateJson(session.getSheetFilterStateJson())!!
            assertFalse(clearedState.hasActiveFilter)
            assertEquals(4, clearedState.visibleRows)
            val heightsAfterClear = session.getRowHeights()
            assertTrue("Previously hidden row 3 must restore its real ht=24 height", heightsAfterClear[2] > 20f)

            // Sort by Price ascending: 2 -> 10 -> 100 -> "" (blanks ALWAYS at bottom, numeric order NOT string order!)
            assertTrue(session.applySheetFilterCommand(buildSortColumnCommand(2, asc = true)))
            assertEquals("Apple", session.getCellText(1, 0))
            assertEquals("Nut", session.getCellText(2, 0))
            assertEquals("Bolt", session.getCellText(3, 0))
            assertEquals("BlankPrice", session.getCellText(4, 0))

            // Filter Category = {"Food"} -> only row "Apple" remains visible; getSelectedRangeText copies ONLY visible rows!
            assertTrue(session.applySheetFilterCommand(buildSetColumnFilterCommand(1, listOf("Food"), allSelected = false)))
            val filteredState = parseSheetFilterStateJson(session.getSheetFilterStateJson())!!
            assertEquals(1, filteredState.visibleRows)
            val copied = session.getSelectedRangeText(0, 0, 4, 2)
            assertEquals("Item\tCategory\tPrice\nApple\tFood\t2", copied)

            // Rendering with active filter + sort completes cleanly without throwing
            val bmp = Bitmap.createBitmap(640, 400, Bitmap.Config.ARGB_8888)
            session.renderTile(0, 0, 0, 1000, bmp)
            bmp.recycle()
        }
    }

    @Test
    fun excelTableAutoFilterAndManualToggleOnPlainSheetWork() {
        val sheet1Xml = """<?xml version="1.0" encoding="UTF-8"?>
            <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"
                       xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
              <sheetData>
                <row r="2">
                  <c r="B2" t="inlineStr"><is><t>City</t></is></c>
                  <c r="C2" t="inlineStr"><is><t>Pop</t></is></c>
                </row>
                <row r="3">
                  <c r="B3" t="inlineStr"><is><t>Warsaw</t></is></c>
                  <c r="C3"><v>1860000</v></c>
                </row>
                <row r="4">
                  <c r="B4" t="inlineStr"><is><t>Gdansk</t></is></c>
                  <c r="C4"><v>486000</v></c>
                </row>
              </sheetData>
              <tableParts count="1"><tablePart r:id="rId1"/></tableParts>
            </worksheet>""".trimIndent()

        val sheet1Rels = """<?xml version="1.0" encoding="UTF-8"?>
            <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
              <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/table" Target="../tables/table1.xml"/>
            </Relationships>""".trimIndent()

        val table1Xml = """<?xml version="1.0" encoding="UTF-8"?>
            <table xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" id="1" name="Cities" ref="B2:C4" headerRowCount="1">
              <autoFilter ref="B2:C4"/>
            </table>""".trimIndent()

        val sheet2Xml = """<?xml version="1.0" encoding="UTF-8"?>
            <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <sheetData>
                <row r="1">
                  <c r="A1" t="inlineStr"><is><t>Name</t></is></c>
                  <c r="B1" t="inlineStr"><is><t>Score</t></is></c>
                </row>
                <row r="2">
                  <c r="A2" t="inlineStr"><is><t>Alice</t></is></c>
                  <c r="B2"><v>50</v></c>
                </row>
                <row r="3">
                  <c r="A3" t="inlineStr"><is><t>Bob</t></is></c>
                  <c r="B3"><v>95</v></c>
                </row>
              </sheetData>
            </worksheet>""".trimIndent()

        val xlsx = buildXlsxFile(
            baseWorkbook(listOf("TableSheet", "PlainSheet")) + mapOf(
                "xl/worksheets/sheet1.xml" to sheet1Xml,
                "xl/worksheets/_rels/sheet1.xml.rels" to sheet1Rels,
                "xl/tables/table1.xml" to table1Xml,
                "xl/worksheets/sheet2.xml" to sheet2Xml
            )
        )
        val pfd = ParcelFileDescriptor.open(xlsx, ParcelFileDescriptor.MODE_READ_ONLY)
        OoxmlSpreadsheetSession(pfd).use { session ->
            // Sheet 1 inherits autoFilter from xl/tables/table1.xml (B2:C4 -> headerRow=1, cols 1..2)
            val s1 = parseSheetFilterStateJson(session.getSheetFilterStateJson())!!
            assertTrue(s1.hasFilter)
            assertTrue(s1.fromFile)
            assertEquals(1, s1.headerRow)
            assertEquals(1, s1.firstCol)
            assertEquals(2, s1.lastCol)
            assertEquals(listOf("City", "Pop"), s1.headers)

            // Sheet 2 has no autoFilter initially -> user toggles it ON, sorts descending, then toggles OFF
            session.setActiveSheetIndex(1)
            val s2Before = parseSheetFilterStateJson(session.getSheetFilterStateJson())!!
            assertFalse(s2Before.hasFilter)

            assertTrue(session.applySheetFilterCommand(buildToggleAutoFilterCommand()))
            val s2On = parseSheetFilterStateJson(session.getSheetFilterStateJson())!!
            assertTrue(s2On.hasFilter)
            assertFalse(s2On.fromFile)
            assertEquals(listOf("Name", "Score"), s2On.headers)

            assertTrue(session.applySheetFilterCommand(buildSortColumnCommand(1, asc = false)))
            assertEquals("Bob", session.getCellText(1, 0))
            assertEquals("Alice", session.getCellText(2, 0))

            assertTrue(session.applySheetFilterCommand(buildToggleAutoFilterCommand()))
            val s2Off = parseSheetFilterStateJson(session.getSheetFilterStateJson())!!
            assertFalse(s2Off.hasFilter)
            assertEquals("Alice", session.getCellText(1, 0))
        }
    }

    @Test
    fun filteredAndSortedSearchPageTextAndExcludeModeWorkAccurately() {
        val sheet1Xml = """<?xml version="1.0" encoding="UTF-8"?>
            <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <sheetData>
                <row r="1">
                  <c r="A1" t="inlineStr"><is><t>Item</t></is></c>
                  <c r="B1" t="inlineStr"><is><t>Price</t></is></c>
                </row>
                <row r="2">
                  <c r="A2" t="inlineStr"><is><t>Gamma</t></is></c>
                  <c r="B2"><v>30</v></c>
                </row>
                <row r="3">
                  <c r="A3" t="inlineStr"><is><t>Alpha</t></is></c>
                  <c r="B3"><v>10</v></c>
                </row>
                <row r="4">
                  <c r="A4" t="inlineStr"><is><t>Beta</t></is></c>
                  <c r="B4"><v>20</v></c>
                </row>
              </sheetData>
              <autoFilter ref="A1:B4"/>
            </worksheet>""".trimIndent()

        val xlsx = buildXlsxFile(baseWorkbook(listOf("Data")) + ("xl/worksheets/sheet1.xml" to sheet1Xml))
        val pfd = ParcelFileDescriptor.open(xlsx, ParcelFileDescriptor.MODE_READ_ONLY)
        OoxmlSpreadsheetSession(pfd).use { session ->
            // Sort by Price ascending: visual rows 1=Alpha(10, orig row 3), 2=Beta(20, orig row 4), 3=Gamma(30, orig row 2)
            assertTrue(session.applySheetFilterCommand(buildSortColumnCommand(1, asc = true)))
            val sortedPageText = session.getPageText(0)
            assertTrue("Visual row 1 must map to model row 2 (Alpha):\n$sortedPageText", sortedPageText.contains("[SP_ROW:1:2]Alpha\t10"))
            assertTrue("Visual row 2 must map to model row 3 (Beta):\n$sortedPageText", sortedPageText.contains("[SP_ROW:2:3]Beta\t20"))
            assertTrue("Visual row 3 must map to model row 1 (Gamma):\n$sortedPageText", sortedPageText.contains("[SP_ROW:3:1]Gamma\t30"))

            // collectDocumentSearchMatches must preserve visual cellRow=3 for jump/highlight AND original Excel badge A2!
            val matches = kotlinx.coroutines.runBlocking {
                collectDocumentSearchMatches(
                    query = "Gamma",
                    useReflowLayout = false,
                    fullReflowText = "",
                    viewportPageRanges = emptyList(),
                    totalPages = 1,
                    isHexSession = false,
                    isSpreadsheet = true,
                    sheetNames = listOf("Data"),
                    session = session
                )
            }
            assertEquals(1, matches.size)
            assertEquals("Visual cellRow for jump/highlight must be 3", 3, matches[0].cellRow)
            assertEquals("Excel badge must show original row A2", "A2", matches[0].customBadge)

            // Exclude-mode filter hiding only "Beta" must keep Alpha & Gamma visible and hide Beta from search & pageText
            assertTrue(
                session.applySheetFilterCommand(
                    buildSetColumnFilterCommand(0, listOf("Beta"), allSelected = false, excludeMode = true)
                )
            )
            val colA = parseSheetFilterColumnValuesJson(session.getSheetFilterColumnValuesJson(0))!!
            assertTrue("Column A must report exclude mode", colA.isExcludeMode)
            val map = colA.items.associateBy { it.value }
            assertEquals(false, map["Beta"]?.selected)
            assertEquals(true, map["Alpha"]?.selected)
            assertEquals(true, map["Gamma"]?.selected)

            assertEquals(-1L, session.search("Beta", 0))
            assertEquals(0L, session.search("Gamma", 0))
            val filteredText = session.getPageText(0)
            assertFalse("Filtered page text must omit hidden Beta:\n$filteredText", filteredText.contains("Beta"))
            assertTrue("Filtered page text must keep Gamma at visual row 3 (orig 1):\n$filteredText", filteredText.contains("[SP_ROW:3:1]Gamma\t30"))
        }
    }

    @Test
    fun customFiltersOpenpyxlAutoApplyAndFormattedValueMatchingWork() {
        val stylesXml = """<?xml version="1.0" encoding="UTF-8"?>
            <styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <numFmts count="1">
                <numFmt numFmtId="164" formatCode="#,##0.00"/>
              </numFmts>
              <fonts count="1"><font><sz val="11"/><name val="Calibri"/></font></fonts>
              <fills count="1"><fill><patternFill patternType="none"/></fill></fills>
              <borders count="1"><border/></borders>
              <cellXfs count="2">
                <xf numFmtId="0" fontId="0" fillId="0" borderId="0"/>
                <xf numFmtId="164" fontId="0" fillId="0" borderId="0" applyNumberFormat="1"/>
              </cellXfs>
            </styleSheet>""".trimIndent()

        // No hidden="1" on rows (like openpyxl/pandas): autoFilter MUST still auto-apply on load!
        val sheet1Xml = """<?xml version="1.0" encoding="UTF-8"?>
            <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <sheetData>
                <row r="1">
                  <c r="A1" t="inlineStr"><is><t>Item</t></is></c>
                  <c r="B1" t="inlineStr"><is><t>Cat</t></is></c>
                  <c r="C1" t="inlineStr"><is><t>Amount</t></is></c>
                </row>
                <row r="2">
                  <c r="A2" t="inlineStr"><is><t>CheapTool</t></is></c>
                  <c r="B2" t="inlineStr"><is><t>Hardware</t></is></c>
                  <c r="C2" s="1"><v>25</v></c>
                </row>
                <row r="3">
                  <c r="A3" t="inlineStr"><is><t>ExpensiveTool</t></is></c>
                  <c r="B3" t="inlineStr"><is><t>Hardware</t></is></c>
                  <c r="C3" s="1"><v>1250</v></c>
                </row>
                <row r="4">
                  <c r="A4" t="inlineStr"><is><t>ExpensiveSteak</t></is></c>
                  <c r="B4" t="inlineStr"><is><t>Food</t></is></c>
                  <c r="C4" s="1"><v>200</v></c>
                </row>
              </sheetData>
              <autoFilter ref="A1:C4">
                <filterColumn colId="1">
                  <filters><filter val="Hardware"/></filters>
                </filterColumn>
                <filterColumn colId="2">
                  <customFilters and="1">
                    <customFilter operator="greaterThan" val="50"/>
                  </customFilters>
                </filterColumn>
              </autoFilter>
            </worksheet>""".trimIndent()

        // Sheet 2 tests raw numeric <filter val="1250"/> matching formatted display text "1,250.00"
        val sheet2Xml = """<?xml version="1.0" encoding="UTF-8"?>
            <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <sheetData>
                <row r="1">
                  <c r="A1" t="inlineStr"><is><t>Name</t></is></c>
                  <c r="B1" t="inlineStr"><is><t>Amount</t></is></c>
                </row>
                <row r="2">
                  <c r="A2" t="inlineStr"><is><t>Hit</t></is></c>
                  <c r="B2" s="1"><v>1250</v></c>
                </row>
                <row r="3">
                  <c r="A3" t="inlineStr"><is><t>Miss</t></is></c>
                  <c r="B3" s="1"><v>99</v></c>
                </row>
              </sheetData>
              <autoFilter ref="A1:B3">
                <filterColumn colId="1">
                  <filters><filter val="1250"/></filters>
                </filterColumn>
              </autoFilter>
            </worksheet>""".trimIndent()

        val xlsx = buildXlsxFile(
            baseWorkbook(listOf("Mixed", "Formatted")) + mapOf(
                "xl/styles.xml" to stylesXml,
                "xl/worksheets/sheet1.xml" to sheet1Xml,
                "xl/worksheets/sheet2.xml" to sheet2Xml
            )
        )
        val pfd = ParcelFileDescriptor.open(xlsx, ParcelFileDescriptor.MODE_READ_ONLY)
        OoxmlSpreadsheetSession(pfd).use { session ->
            // On open without hidden="1", BOTH Cat=Hardware AND Amount>50 must already filter -> only ExpensiveTool visible!
            val st = parseSheetFilterStateJson(session.getSheetFilterStateJson())!!
            assertEquals(1, st.visibleRows)
            assertEquals("Item\tCat\tAmount\nExpensiveTool\tHardware\t${session.getCellText(2, 2)}", session.getSelectedRangeText(0, 0, 3, 2))

            // Changing Cat filter to allSelected=true must STILL preserve Amount>50 customFilter (ExpensiveTool + ExpensiveSteak, NOT CheapTool!)
            assertTrue(session.applySheetFilterCommand(buildSetColumnFilterCommand(1, emptyList(), allSelected = true)))
            val afterCatClear = parseSheetFilterStateJson(session.getSheetFilterStateJson())!!
            assertEquals(2, afterCatClear.visibleRows)
            assertTrue("Column C customFilter must remain active", 2 in afterCatClear.activeCols)
            assertEquals(-1L, session.search("CheapTool", 0))
            assertEquals(0L, session.search("ExpensiveSteak", 0))

            // Sheet 2: raw XML val="1250" must match formatted cell display text
            session.setActiveSheetIndex(1)
            val s2 = parseSheetFilterStateJson(session.getSheetFilterStateJson())!!
            assertEquals(1, s2.visibleRows)
            val visibleS2 = session.getPageText(1)
            assertTrue("Formatted matching row Hit must be visible:\n$visibleS2", visibleS2.contains("Hit"))
            assertFalse("Non-matching row Miss must be hidden:\n$visibleS2", visibleS2.contains("Miss"))
        }
    }

    @Test
    fun dateGroupItemFilterAndMergedCellsDuringFilteringWorkCleanly() {
        val stylesXml = """<?xml version="1.0" encoding="UTF-8"?>
            <styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <numFmts count="1">
                <numFmt numFmtId="165" formatCode="yyyy-mm-dd"/>
              </numFmts>
              <fonts count="1"><font><sz val="11"/><name val="Calibri"/></font></fonts>
              <fills count="1"><fill><patternFill patternType="none"/></fill></fills>
              <borders count="1"><border/></borders>
              <cellXfs count="2">
                <xf numFmtId="0" fontId="0" fillId="0" borderId="0"/>
                <xf numFmtId="165" fontId="0" fillId="0" borderId="0" applyNumberFormat="1"/>
              </cellXfs>
            </styleSheet>""".trimIndent()

        // Serial dates: 45731 = 2025-03-15, 45748 = 2025-04-01, 45366 = 2024-03-15
        val sheet1Xml = """<?xml version="1.0" encoding="UTF-8"?>
            <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <sheetData>
                <row r="1">
                  <c r="A1" t="inlineStr"><is><t>Date</t></is></c>
                  <c r="B1" t="inlineStr"><is><t>Team</t></is></c>
                  <c r="C1" t="inlineStr"><is><t>Note</t></is></c>
                </row>
                <row r="2">
                  <c r="A2" s="1"><v>45731</v></c>
                  <c r="B2" t="inlineStr"><is><t>Alpha</t></is></c>
                  <c r="C2" t="inlineStr"><is><t>March2025-Alpha</t></is></c>
                </row>
                <row r="3">
                  <c r="A3" s="1"><v>45731</v></c>
                  <c r="B3" t="inlineStr"><is><t>Beta</t></is></c>
                  <c r="C3" t="inlineStr"><is><t>March2025-Beta</t></is></c>
                </row>
                <row r="4">
                  <c r="A4" s="1"><v>45748</v></c>
                  <c r="B4" t="inlineStr"><is><t>Alpha</t></is></c>
                  <c r="C4" t="inlineStr"><is><t>April2025</t></is></c>
                </row>
                <row r="5">
                  <c r="A5" s="1"><v>45366</v></c>
                  <c r="B5" t="inlineStr"><is><t>Alpha</t></is></c>
                  <c r="C5" t="inlineStr"><is><t>March2024</t></is></c>
                </row>
              </sheetData>
              <mergeCells count="1"><mergeCell ref="C2:C3"/></mergeCells>
              <autoFilter ref="A1:C5">
                <filterColumn colId="0">
                  <filters>
                    <dateGroupItem year="2025" month="3" dateTimeGrouping="month"/>
                  </filters>
                </filterColumn>
                <filterColumn colId="1">
                  <filters>
                    <filter val="Alpha"/>
                  </filters>
                </filterColumn>
              </autoFilter>
            </worksheet>""".trimIndent()

        val xlsx = buildXlsxFile(
            baseWorkbook(listOf("Dates")) + mapOf(
                "xl/styles.xml" to stylesXml,
                "xl/worksheets/sheet1.xml" to sheet1Xml
            )
        )
        val pfd = ParcelFileDescriptor.open(xlsx, ParcelFileDescriptor.MODE_READ_ONLY)
        OoxmlSpreadsheetSession(pfd).use { session ->
            // Initial load: 2025-03 AND Team=Alpha -> only row 2 (March2025-Alpha) visible!
            val st0 = parseSheetFilterStateJson(session.getSheetFilterStateJson())!!
            assertEquals(1, st0.visibleRows)
            assertTrue(session.getPageText(0).contains("March2025-Alpha"))
            assertFalse(session.getPageText(0).contains("March2025-Beta"))
            assertFalse(session.getPageText(0).contains("April2025"))
            assertFalse(session.getPageText(0).contains("March2024"))

            // Clearing Team filter MUST immediately reveal March2025-Beta while keeping dateGroupItem 2025-03 active!
            assertTrue(session.applySheetFilterCommand(buildClearColumnFilterCommand(1)))
            val st1 = parseSheetFilterStateJson(session.getSheetFilterStateJson())!!
            assertEquals(2, st1.visibleRows)
            val txt1 = session.getPageText(0)
            assertTrue("March2025-Alpha must remain visible", txt1.contains("March2025-Alpha"))
            assertTrue("March2025-Beta must now be revealed", txt1.contains("March2025-Beta"))
            assertFalse("April2025 must stay filtered out by dateGroupItem", txt1.contains("April2025"))
            assertFalse("March2024 must stay filtered out by dateGroupItem", txt1.contains("March2024"))

            // Filter out row 2 (anchor of C2:C3 vertical merge), keeping only Beta (row 3), and render tile cleanly
            assertTrue(session.applySheetFilterCommand(buildSetColumnFilterCommand(1, listOf("Beta"), allSelected = false)))
            val bmp = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
            try {
                session.renderTile(0, 0, 0, 1000, bmp)
                session.applySheetFilterCommand(buildSortColumnCommand(2, asc = false))
                session.renderTile(0, 0, 0, 1000, bmp)
            } finally {
                bmp.recycle()
            }
        }
    }

    @Test
    fun uncachedFormulaDateGroupFilterDefaultRowHeightAndActiveSheetCopyAllWork() {
        val stylesXml = """<?xml version="1.0" encoding="UTF-8"?>
            <styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <numFmts count="1">
                <numFmt numFmtId="166" formatCode="dd mmm yyyy"/>
              </numFmts>
              <fonts count="1"><font><sz val="11"/><name val="Calibri"/></font></fonts>
              <fills count="1"><fill><patternFill patternType="none"/></fill></fills>
              <borders count="1"><border/></borders>
              <cellXfs count="2">
                <xf numFmtId="0" fontId="0" fillId="0" borderId="0"/>
                <xf numFmtId="166" fontId="0" fillId="0" borderId="0" applyNumberFormat="1"/>
              </cellXfs>
            </styleSheet>""".trimIndent()

        // Formula =DATE(2025,3,15) and =DATE(2025,4,1) with NO cached <v> and textual month format "dd mmm yyyy"
        val sheet1Xml = """<?xml version="1.0" encoding="UTF-8"?>
            <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <sheetFormatPr defaultRowHeight="24"/>
              <sheetData>
                <row r="1">
                  <c r="A1" t="inlineStr"><is><t>When</t></is></c>
                  <c r="B1" t="inlineStr"><is><t>Label</t></is></c>
                </row>
                <row r="2">
                  <c r="A2" s="1"><f>DATE(2025,3,15)</f></c>
                  <c r="B2" t="inlineStr"><is><t>FormulaMarchHit</t></is></c>
                </row>
                <row r="3">
                  <c r="A3" s="1"><f>DATE(2025,4,1)</f></c>
                  <c r="B3" t="inlineStr"><is><t>FormulaAprilMiss</t></is></c>
                </row>
              </sheetData>
              <autoFilter ref="A1:B3">
                <filterColumn colId="0">
                  <filters>
                    <dateGroupItem year="2025" month="3" dateTimeGrouping="month"/>
                  </filters>
                </filterColumn>
              </autoFilter>
            </worksheet>""".trimIndent()

        val sheet2Xml = """<?xml version="1.0" encoding="UTF-8"?>
            <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <sheetData>
                <row r="1"><c r="A1" t="inlineStr"><is><t>SecondSheetOnly</t></is></c></row>
                <row r="2"><c r="A2" t="inlineStr"><is><t>UniqueSheet2Value</t></is></c></row>
              </sheetData>
            </worksheet>""".trimIndent()

        val xlsx = buildXlsxFile(
            baseWorkbook(listOf("Formulas", "Summary")) + mapOf(
                "xl/styles.xml" to stylesXml,
                "xl/worksheets/sheet1.xml" to sheet1Xml,
                "xl/worksheets/sheet2.xml" to sheet2Xml
            )
        )
        val pfd = ParcelFileDescriptor.open(xlsx, ParcelFileDescriptor.MODE_READ_ONLY)
        OoxmlSpreadsheetSession(pfd).use { session ->
            // Non-default sheetFormatPr defaultRowHeight="24" must be exposed by getRowHeights()
            val heights = session.getRowHeights()
            assertTrue("Non-default row heights must be returned", heights.size == 3 && heights[0] > 70f)

            // Uncached formula =DATE(2025,3,15) must match <dateGroupItem year=2025 month=3>
            val st = parseSheetFilterStateJson(session.getSheetFilterStateJson())!!
            assertEquals(1, st.visibleRows)
            val txt = session.getPageText(0)
            assertTrue("FormulaMarchHit must match dateGroupItem:\n$txt", txt.contains("FormulaMarchHit"))
            assertFalse("FormulaAprilMiss must be filtered out:\n$txt", txt.contains("FormulaAprilMiss"))

            // Copy all text from Sheet 2 must copy Sheet 2, not Sheet 1, with no [SP_ROW:] tags
            session.setActiveSheetIndex(1)
            val copied = kotlinx.coroutines.runBlocking {
                collectDocumentText(
                    session = session,
                    useReflowLayout = false,
                    fullReflowText = "",
                    totalPages = 1,
                    allowRasterOcr = false,
                    recognizePage = { "" },
                    onProgress = { _, _ -> },
                    spreadsheetSheetIndex = 1
                )
            }
            assertTrue("Must copy active sheet 2 text:\n${copied.text}", copied.text.contains("UniqueSheet2Value"))
            assertFalse("Must not leak sheet 1 text:\n${copied.text}", copied.text.contains("FormulaMarchHit"))
            assertFalse("Must strip [SP_ROW:] markers:\n${copied.text}", copied.text.contains("[SP_ROW:"))
        }
    }

    private fun buildBinaryZipFile(entries: Map<String, ByteArray>, suffix: String): File {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            for ((name, data) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(data)
                zos.closeEntry()
            }
        }
        return File.createTempFile("ffs_bin_filter_", suffix).apply {
            writeBytes(out.toByteArray())
            deleteOnExit()
        }
    }

    private fun writeBiff12Record(out: ByteArrayOutputStream, recId: Int, payload: ByteArray) {
        var id = recId
        while (true) {
            val b = id and 0x7F
            id = id ushr 7
            out.write(if (id != 0) b or 0x80 else b)
            if (id == 0) break
        }
        var len = payload.size
        while (true) {
            val b = len and 0x7F
            len = len ushr 7
            out.write(if (len != 0) b or 0x80 else b)
            if (len == 0) break
        }
        out.write(payload)
    }

    private fun biff12WideString(s: String): ByteArray {
        val strBytes = s.toByteArray(StandardCharsets.UTF_16LE)
        val bb = ByteBuffer.allocate(4 + strBytes.size).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(s.length)
        bb.put(strBytes)
        return bb.array()
    }

    private fun writeBiff8Record(out: ByteArrayOutputStream, recId: Int, payload: ByteArray) {
        val hdr = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
        hdr.putShort(recId.toShort())
        hdr.putShort(payload.size.toShort())
        out.write(hdr.array())
        out.write(payload)
    }

    private fun wrapWorkbookInOle2Cfb(wbBytes: ByteArray): File {
        val paddedLen = maxOf(4096, ((wbBytes.size + 511) / 512) * 512)
        val wbSectors = paddedLen / 512
        val totalSectors = 2 + wbSectors
        val out = ByteArray(512 + totalSectors * 512)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        // Header magic
        val magic = byteArrayOf(0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte(), 0xA1.toByte(), 0xB1.toByte(), 0x1A, 0xE1.toByte())
        magic.copyInto(out, 0)
        bb.putShort(24, 0x003E)
        bb.putShort(26, 0x0003)
        bb.putShort(28, 0xFFFE.toShort())
        bb.putShort(30, 9) // 512B sectors
        bb.putShort(32, 6) // 64B mini sectors
        bb.putInt(44, 1) // 1 FAT sector
        bb.putInt(48, 1) // Directory sector = 1
        bb.putInt(56, 4096) // mini cutoff
        bb.putInt(60, -2) // no mini FAT
        bb.putInt(64, 0)
        bb.putInt(68, -2) // no DIFAT chain
        bb.putInt(72, 0)
        bb.putInt(76, 0) // DIFAT[0] = FAT at sector 0
        for (i in 1 until 109) bb.putInt(76 + i * 4, -1)

        // Sector 0: FAT
        val fatOff = 512
        for (i in 0 until 128) bb.putInt(fatOff + i * 4, -1)
        bb.putInt(fatOff + 0 * 4, -3) // FATSECT
        bb.putInt(fatOff + 1 * 4, -2) // DIR ENDOFCHAIN
        for (s in 0 until wbSectors) {
            val sec = 2 + s
            bb.putInt(fatOff + sec * 4, if (s + 1 < wbSectors) sec + 1 else -2)
        }

        // Sector 1: Directory (Root Entry + Workbook)
        val dirOff = 512 + 512
        fun putDirEntry(slot: Int, name: String, objType: Int, child: Int, startSec: Int, size: Int) {
            val eOff = dirOff + slot * 128
            val nameBytes = (name + "\u0000").toByteArray(StandardCharsets.UTF_16LE)
            nameBytes.copyInto(out, eOff)
            bb.putShort(eOff + 64, nameBytes.size.toShort())
            out[eOff + 66] = objType.toByte()
            out[eOff + 67] = 1 // black
            bb.putInt(eOff + 68, -1)
            bb.putInt(eOff + 72, -1)
            bb.putInt(eOff + 76, child)
            bb.putInt(eOff + 116, startSec)
            bb.putInt(eOff + 120, size)
        }
        putDirEntry(0, "Root Entry", 5, 1, -2, 0)
        putDirEntry(1, "Workbook", 2, -1, 2, wbBytes.size)

        // Sectors 2..: Workbook payload
        wbBytes.copyInto(out, 512 + 2 * 512)

        return File.createTempFile("ffs_biff8_filter_", ".xls").apply {
            writeBytes(out)
            deleteOnExit()
        }
    }

    @Test
    fun largeSpreadsheetPast2000RowsAndMultiSheetSearchWork() {
        val sb = StringBuilder()
        sb.append("""<?xml version="1.0" encoding="UTF-8"?><worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>""")
        sb.append("""<row r="1"><c r="A1" t="inlineStr"><is><t>ID</t></is></c><c r="B1" t="inlineStr"><is><t>Tag</t></is></c></row>""")
        for (r in 2..3200) {
            val label = if (r == 3150) "NeedleRow3150" else "RowVal$r"
            sb.append("""<row r="$r"><c r="A$r"><v>$r</v></c><c r="B$r" t="inlineStr"><is><t>$label</t></is></c></row>""")
        }
        sb.append("</sheetData></worksheet>")

        val sheet2Xml = """<?xml version="1.0" encoding="UTF-8"?>
            <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <sheetData>
                <row r="1"><c r="A1" t="inlineStr"><is><t>Header</t></is></c></row>
                <row r="2"><c r="A2" t="inlineStr"><is><t>NeedleSheet2Only</t></is></c></row>
              </sheetData>
            </worksheet>""".trimIndent()

        val xlsx = buildXlsxFile(
            baseWorkbook(listOf("BigSheet", "Details")) + mapOf(
                "xl/worksheets/sheet1.xml" to sb.toString(),
                "xl/worksheets/sheet2.xml" to sheet2Xml
            )
        )
        val pfd = ParcelFileDescriptor.open(xlsx, ParcelFileDescriptor.MODE_READ_ONLY)
        OoxmlSpreadsheetSession(pfd).use { session ->
            val pageText0 = session.getPageText(0)
            assertTrue("getPageText must emit rows past 2000", pageText0.contains("NeedleRow3150"))

            val deepMatches = kotlinx.coroutines.runBlocking {
                collectDocumentSearchMatches(
                    query = "NeedleRow3150",
                    useReflowLayout = false,
                    fullReflowText = "",
                    viewportPageRanges = emptyList(),
                    totalPages = 1,
                    isHexSession = false,
                    isSpreadsheet = true,
                    sheetNames = session.getSheetNames(),
                    session = session
                )
            }
            assertEquals(1, deepMatches.size)
            assertEquals(0, deepMatches[0].sheetIndex)
            assertEquals(3149, deepMatches[0].cellRow)
            assertEquals(1, deepMatches[0].cellCol)
            assertTrue(deepMatches[0].customBadge?.contains("B3150") == true)

            val sheet2Matches = kotlinx.coroutines.runBlocking {
                collectDocumentSearchMatches(
                    query = "NeedleSheet2Only",
                    useReflowLayout = false,
                    fullReflowText = "",
                    viewportPageRanges = emptyList(),
                    totalPages = 1,
                    isHexSession = false,
                    isSpreadsheet = true,
                    sheetNames = session.getSheetNames(),
                    session = session
                )
            }
            assertEquals("Multi-sheet search must find text on Sheet 2", 1, sheet2Matches.size)
            assertEquals(1, sheet2Matches[0].sheetIndex)
            assertEquals(1, sheet2Matches[0].cellRow)
            assertTrue(sheet2Matches[0].customBadge?.contains("Details") == true)
        }
    }

    @Test
    fun customConditionFilterCommandsAndJsonRoundtripWork() {
        val sheetXml = """<?xml version="1.0" encoding="UTF-8"?>
            <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <sheetData>
                <row r="1">
                  <c r="A1" t="inlineStr"><is><t>Item</t></is></c>
                  <c r="B1" t="inlineStr"><is><t>Price</t></is></c>
                </row>
                <row r="2"><c r="A2" t="inlineStr"><is><t>Laptop Pro</t></is></c><c r="B2"><v>1200</v></c></row>
                <row r="3"><c r="A3" t="inlineStr"><is><t>Phone Pro*</t></is></c><c r="B3"><v>800</v></c></row>
                <row r="4"><c r="A4" t="inlineStr"><is><t>Tablet Air</t></is></c><c r="B4"><v>500</v></c></row>
                <row r="5"><c r="A5" t="inlineStr"><is><t>Cable Mini</t></is></c><c r="B5"><v>50</v></c></row>
                <row r="6"><c r="A6" t="inlineStr"><is><t>Promo Bundle</t></is></c><c r="B6" t="inlineStr"><is><t>N/A</t></is></c></row>
              </sheetData>
              <autoFilter ref="A1:B6"/>
            </worksheet>""".trimIndent()

        val xlsx = buildXlsxFile(baseWorkbook(listOf("Catalog")) + mapOf("xl/worksheets/sheet1.xml" to sheetXml))
        val pfd = ParcelFileDescriptor.open(xlsx, ParcelFileDescriptor.MODE_READ_ONLY)
        OoxmlSpreadsheetSession(pfd).use { session ->
            // 1. Numeric range: >= 100 AND <= 900 must keep 800 & 500, excluding 1200, 50, AND "N/A"!
            assertTrue(
                session.applySheetFilterCommand(
                    buildSetColumnCustomFilterCommand(
                        col = 1,
                        matchAll = true,
                        criteria = listOf(
                            SpreadsheetCustomCriterionUi("greaterThanOrEqual", "100"),
                            SpreadsheetCustomCriterionUi("lessThanOrEqual", "900")
                        )
                    )
                )
            )
            val stRange = parseSheetFilterStateJson(session.getSheetFilterStateJson())!!
            assertEquals(2, stRange.visibleRows)
            val txtRange = session.getPageText(0)
            assertTrue(txtRange.contains("Phone Pro*"))
            assertTrue(txtRange.contains("Tablet Air"))
            assertFalse(txtRange.contains("Laptop Pro"))
            assertFalse(txtRange.contains("Cable Mini"))
            assertFalse("Non-numeric text must not pass numeric >=", txtRange.contains("Promo Bundle"))

            // Verify JSON roundtrip returns exact customRule for Condition UI pre-population
            val col1Ui = parseSheetFilterColumnValuesJson(session.getSheetFilterColumnValuesJson(1))!!
            assertTrue(col1Ui.hasCustomRule)
            val rule1 = col1Ui.customRule
            assertNotNull(rule1)
            rule1!!
            assertTrue(rule1.matchAll)
            assertEquals(2, rule1.criteria.size)
            assertEquals("greaterThanOrEqual", rule1.criteria[0].operator)
            assertEquals("100", rule1.criteria[0].value)

            // 2. Literal substring 'contains' with '*' must match ONLY "Phone Pro*" (not treating '*' as wildcard)
            assertTrue(session.applySheetFilterCommand(buildClearAllFiltersCommand()))
            assertTrue(
                session.applySheetFilterCommand(
                    buildSetColumnCustomFilterCommand(
                        col = 0,
                        matchAll = true,
                        criteria = listOf(SpreadsheetCustomCriterionUi("contains", "Pro*"))
                    )
                )
            )
            val stLit = parseSheetFilterStateJson(session.getSheetFilterStateJson())!!
            assertEquals(1, stLit.visibleRows)
            assertTrue(session.getPageText(0).contains("Phone Pro*"))

            // 3. Clearing via empty criteria restores all 5 rows
            assertTrue(session.applySheetFilterCommand(buildSetColumnCustomFilterCommand(0, true, emptyList())))
            assertEquals(5, parseSheetFilterStateJson(session.getSheetFilterStateJson())!!.visibleRows)

            // 4. Wildcard & empty/notEmpty normalization for Condition UI display
            assertEquals(
                SpreadsheetCustomCriterionUi("contains", "Pro"),
                normalizeCriterionForConditionUi(SpreadsheetCustomCriterionUi("equal", "*Pro*"))
            )
            assertEquals(
                SpreadsheetCustomCriterionUi("notContains", "Mini"),
                normalizeCriterionForConditionUi(SpreadsheetCustomCriterionUi("notEqual", "*Mini*"))
            )
            assertEquals(
                SpreadsheetCustomCriterionUi("startsWith", "Lap"),
                normalizeCriterionForConditionUi(SpreadsheetCustomCriterionUi("equal", "Lap*"))
            )
            assertEquals(
                SpreadsheetCustomCriterionUi("endsWith", "Air"),
                normalizeCriterionForConditionUi(SpreadsheetCustomCriterionUi("equal", "*Air"))
            )
            assertEquals(
                SpreadsheetCustomCriterionUi("empty", ""),
                normalizeCriterionForConditionUi(SpreadsheetCustomCriterionUi("empty", ""))
            )
            assertEquals(
                SpreadsheetCustomCriterionUi("notEmpty", ""),
                normalizeCriterionForConditionUi(SpreadsheetCustomCriterionUi("notEmpty", ""))
            )
            assertEquals(
                SpreadsheetCustomCriterionUi("empty", ""),
                normalizeCriterionForConditionUi(SpreadsheetCustomCriterionUi("equal", ""))
            )
            assertEquals(
                SpreadsheetCustomCriterionUi("notEmpty", ""),
                normalizeCriterionForConditionUi(SpreadsheetCustomCriterionUi("notEqual", ""))
            )
            assertEquals(
                listOf(SpreadsheetCustomCriterionUi("notEmpty", "")),
                buildConditionCriteriaForUi("notEmpty", "", "lessThanOrEqual", "")
            )
            assertEquals(
                listOf(
                    SpreadsheetCustomCriterionUi("greaterThan", "100"),
                    SpreadsheetCustomCriterionUi("empty", "")
                ),
                buildConditionCriteriaForUi("greaterThan", " 100 ", "empty", "")
            )
            assertTrue(buildConditionCriteriaForUi("contains", "  ", "lessThanOrEqual", "").isEmpty())
        }
    }

    @Test
    fun conditionEmptyAndNotEmptyFilterBlankRowsCleanly() {
        val sheetXml = """<?xml version="1.0" encoding="UTF-8"?>
            <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <sheetData>
                <row r="1">
                  <c r="A1" t="inlineStr"><is><t>Name</t></is></c>
                  <c r="B1" t="inlineStr"><is><t>Note</t></is></c>
                </row>
                <row r="2"><c r="A2" t="inlineStr"><is><t>Alpha</t></is></c><c r="B2" t="inlineStr"><is><t>Ready</t></is></c></row>
                <row r="3"><c r="A3" t="inlineStr"><is><t>Beta</t></is></c></row>
                <row r="4"><c r="A4" t="inlineStr"><is><t>Gamma</t></is></c><c r="B4" t="inlineStr"><is><t>   </t></is></c></row>
                <row r="5"><c r="A5" t="inlineStr"><is><t>Delta</t></is></c><c r="B5" t="inlineStr"><is><t>Done</t></is></c></row>
              </sheetData>
              <autoFilter ref="A1:B5"/>
            </worksheet>""".trimIndent()

        val xlsx = buildXlsxFile(baseWorkbook(listOf("Notes")) + mapOf("xl/worksheets/sheet1.xml" to sheetXml))
        val pfd = ParcelFileDescriptor.open(xlsx, ParcelFileDescriptor.MODE_READ_ONLY)
        OoxmlSpreadsheetSession(pfd).use { session ->
            assertTrue(
                session.applySheetFilterCommand(
                    buildSetColumnCustomFilterCommand(1, true, listOf(SpreadsheetCustomCriterionUi("empty", "")))
                )
            )
            assertEquals(2, parseSheetFilterStateJson(session.getSheetFilterStateJson())!!.visibleRows)
            val emptyTxt = session.getPageText(0)
            assertTrue(emptyTxt.contains("Beta"))
            assertTrue(emptyTxt.contains("Gamma"))
            assertFalse(emptyTxt.contains("Alpha"))

            assertTrue(
                session.applySheetFilterCommand(
                    buildSetColumnCustomFilterCommand(1, true, listOf(SpreadsheetCustomCriterionUi("notEmpty", "")))
                )
            )
            assertEquals(2, parseSheetFilterStateJson(session.getSheetFilterStateJson())!!.visibleRows)
            val nonEmptyTxt = session.getPageText(0)
            assertTrue(nonEmptyTxt.contains("Alpha"))
            assertTrue(nonEmptyTxt.contains("Delta"))
            assertFalse(nonEmptyTxt.contains("Beta"))
            val col1 = parseSheetFilterColumnValuesJson(session.getSheetFilterColumnValuesJson(1))!!
            assertEquals("notEmpty", col1.customRule?.criteria?.firstOrNull()?.operator)
            assertEquals(
                SpreadsheetCustomCriterionUi("notEmpty", ""),
                normalizeCriterionForConditionUi(col1.customRule!!.criteria[0])
            )
        }
    }

    @Test
    fun xlsbBinaryAutoFilterFiltersCustomAndHiddenRowRestoreWork() {
        // Build xl/sharedStrings.bin
        val sstOut = ByteArrayOutputStream()
        val sharedStrings = listOf("Name", "Category", "Price", "Laptop", "Tech", "Mouse", "Chair", "Furniture", "Phone")
        for (s in sharedStrings) {
            val sBytes = s.toByteArray(StandardCharsets.UTF_16LE)
            val p = ByteBuffer.allocate(5 + sBytes.size).order(ByteOrder.LITTLE_ENDIAN)
            p.put(0) // flags
            p.putInt(s.length)
            p.put(sBytes)
            writeBiff12Record(sstOut, 0x0013, p.array())
        }

        // Build xl/workbook.bin with BrtBundleSh (0x009C) for "Sales" -> rId1
        val wbOut = ByteArrayOutputStream()
        run {
            val rIdBytes = "rId1".toByteArray(StandardCharsets.UTF_16LE)
            val nmBytes = "Sales".toByteArray(StandardCharsets.UTF_16LE)
            val p = ByteBuffer.allocate(12 + rIdBytes.size + 4 + nmBytes.size).order(ByteOrder.LITTLE_ENDIAN)
            p.putInt(0) // hsState
            p.putInt(1) // iTabID
            p.putInt(4) // rId cch
            p.put(rIdBytes)
            p.putInt(5) // name cch
            p.put(nmBytes)
            writeBiff12Record(wbOut, 0x009C, p.array())
        }

        val wbRels = """<?xml version="1.0" encoding="UTF-8"?>
            <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
              <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.bin"/>
            </Relationships>""".trimIndent()

        // Build xl/worksheets/sheet1.bin
        val shOut = ByteArrayOutputStream()
        fun writeRowHdr(rowIdx: Int, miyTwips: Int, hidden: Boolean) {
            val p = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
            p.putInt(rowIdx)
            p.putInt(0)
            p.putShort(miyTwips.toShort())
            p.putShort((if (hidden) 0x1000 else 0).toShort())
            writeBiff12Record(shOut, 0x0000, p.array())
        }
        fun writeSstCell(col: Int, isst: Int) {
            val p = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
            p.putInt(col); p.putInt(0); p.putInt(isst)
            writeBiff12Record(shOut, 0x0007, p.array())
        }
        fun writeNumCell(col: Int, value: Double) {
            val p = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            p.putInt(col); p.putInt(0); p.putDouble(value)
            writeBiff12Record(shOut, 0x0005, p.array())
        }
        // Row 0: Header
        writeRowHdr(0, 300, false); writeSstCell(0, 0); writeSstCell(1, 1); writeSstCell(2, 2)
        // Row 1: Laptop / Tech / 1200 (visible)
        writeRowHdr(1, 300, false); writeSstCell(0, 3); writeSstCell(1, 4); writeNumCell(2, 1200.0)
        // Row 2: Mouse / Tech / 50 (hidden by > 500, custom height 500 twips = 25pt)
        writeRowHdr(2, 500, true); writeSstCell(0, 5); writeSstCell(1, 4); writeNumCell(2, 50.0)
        // Row 3: Chair / Furniture / 700 (hidden by Category=Tech)
        writeRowHdr(3, 400, true); writeSstCell(0, 6); writeSstCell(1, 7); writeNumCell(2, 700.0)
        // Row 4: Phone / Tech / 800 (visible)
        writeRowHdr(4, 300, false); writeSstCell(0, 8); writeSstCell(1, 4); writeNumCell(2, 800.0)

        // BrtBeginAFilter (0x00A1): rfx A1:C5 (0, 4, 0, 2)
        run {
            val p = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            p.putInt(0); p.putInt(4); p.putInt(0); p.putInt(2)
            writeBiff12Record(shOut, 0x00A1, p.array())
        }
        // Column 1: Category == "Tech"
        run {
            val fc = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(1).putInt(0).array()
            writeBiff12Record(shOut, 0x00A3, fc)
            val bf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(0).putInt(0).array()
            writeBiff12Record(shOut, 0x00A5, bf)
            writeBiff12Record(shOut, 0x00A7, biff12WideString("Tech"))
            writeBiff12Record(shOut, 0x00A6, ByteArray(0))
            writeBiff12Record(shOut, 0x00A4, ByteArray(0))
        }
        // Column 2: Price > 500
        run {
            val fc = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(2).putInt(0).array()
            writeBiff12Record(shOut, 0x00A3, fc)
            val bcf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(1).array()
            writeBiff12Record(shOut, 0x00AC, bcf)
            val cf = ByteBuffer.allocate(10).order(ByteOrder.LITTLE_ENDIAN)
                .put(0x04).put(0x04).putDouble(500.0).array()
            writeBiff12Record(shOut, 0x00AE, cf)
            writeBiff12Record(shOut, 0x00AD, ByteArray(0))
            writeBiff12Record(shOut, 0x00A4, ByteArray(0))
        }
        // Column 0: Name is not empty (BrtCustomFilter vts=0x0E)
        run {
            val fc = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(0).putInt(0).array()
            writeBiff12Record(shOut, 0x00A3, fc)
            val bcf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(1).array()
            writeBiff12Record(shOut, 0x00AC, bcf)
            val cf = ByteBuffer.allocate(10).order(ByteOrder.LITTLE_ENDIAN)
                .put(0x0E).put(0x05).putDouble(0.0).array()
            writeBiff12Record(shOut, 0x00AE, cf)
            writeBiff12Record(shOut, 0x00AD, ByteArray(0))
            writeBiff12Record(shOut, 0x00A4, ByteArray(0))
        }
        // Ensure a genuine BrtExternCellReal (0x0170) record does NOT falsely trigger SortState parsing
        writeBiff12Record(shOut, 0x0170, ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN).array())
        writeBiff12Record(shOut, 0x00A2, ByteArray(0))

        val xlsb = buildBinaryZipFile(
            mapOf(
                "xl/workbook.bin" to wbOut.toByteArray(),
                "xl/_rels/workbook.bin.rels" to wbRels.toByteArray(StandardCharsets.UTF_8),
                "xl/sharedStrings.bin" to sstOut.toByteArray(),
                "xl/worksheets/sheet1.bin" to shOut.toByteArray()
            ),
            ".xlsb"
        )
        val pfd = ParcelFileDescriptor.open(xlsb, ParcelFileDescriptor.MODE_READ_ONLY)
        OoxmlSpreadsheetSession(pfd).use { session ->
            val st = parseSheetFilterStateJson(session.getSheetFilterStateJson())!!
            assertTrue(st.hasFilter)
            assertTrue(st.fromFile)
            assertEquals(setOf(0, 1, 2), st.activeCols)
            assertEquals(-1, st.sortCol)
            assertEquals(2, st.visibleRows)
            assertEquals(4, st.totalDataRows)

            val col0 = parseSheetFilterColumnValuesJson(session.getSheetFilterColumnValuesJson(0))!!
            assertEquals("notEmpty", col0.customRule?.criteria?.firstOrNull()?.operator)

            val col2 = parseSheetFilterColumnValuesJson(session.getSheetFilterColumnValuesJson(2))!!
            assertTrue(col2.hasCustomRule)
            val xlsbRule = col2.customRule!!
            assertEquals("greaterThan", xlsbRule.criteria[0].operator)
            assertEquals("500", xlsbRule.criteria[0].value)

            // Clearing all filters must reveal row 2 & 3 AND restore row 2's custom 25pt unhidden height!
            assertTrue(session.applySheetFilterCommand(buildClearAllFiltersCommand()))
            val cleared = parseSheetFilterStateJson(session.getSheetFilterStateJson())!!
            assertEquals(4, cleared.visibleRows)
            val heights = session.getRowHeights()
            assertTrue("Row 2 unhidden height (~25pt) must be restored, got ${heights[2]}", heights[2] > heights[1] * 1.3f)
        }
    }

    @Test
    fun biff8XlsAutoFilterNameRecordCustomAndSimpleFiltersWork() {
        val wb = ByteArrayOutputStream()
        // Workbook BOF (0x0809): version=0x0600, type=0x0005
        writeBiff8Record(wb, 0x0809, ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putShort(0x0600).putShort(0x0005).array())
        // BOUNDSHEET (0x0085): "Orders"
        run {
            val nm = "Orders".toByteArray(StandardCharsets.ISO_8859_1)
            val p = ByteBuffer.allocate(8 + nm.size).order(ByteOrder.LITTLE_ENDIAN)
            p.putInt(0); p.putShort(0); p.put(nm.size.toByte()); p.put(0); p.put(nm)
            writeBiff8Record(wb, 0x0085, p.array())
        }
        // Lbl / NAME (0x0018): built-in _FilterDatabase (0x0D) for sheet 1 (itab=1), PtgArea A1:C5 (0..4, 0..2)
        run {
            val rgce = ByteBuffer.allocate(9).order(ByteOrder.LITTLE_ENDIAN)
                .put(0x25) // PtgArea
                .putShort(0).putShort(4) // rwFirst=0, rwLast=4
                .putShort(0).putShort(2) // colFirst=0, colLast=2
                .array()
            val p = ByteBuffer.allocate(14 + 2 + rgce.size).order(ByteOrder.LITTLE_ENDIAN)
            p.putShort(0x0020) // grbit fBuiltin
            p.put(0) // chKey
            p.put(1) // cch = 1
            p.putShort(rgce.size.toShort()) // cce
            p.putShort(0) // ixals
            p.putShort(1) // itab = 1 (Sheet 0)
            p.putInt(0) // menu/desc/help/status
            p.put(0) // fHighByte = 0
            p.put(0x0D) // _FilterDatabase builtin code
            p.put(rgce)
            writeBiff8Record(wb, 0x0018, p.array())
        }
        // Workbook EOF
        writeBiff8Record(wb, 0x000A, ByteArray(0))

        // Worksheet BOF (0x0809): version=0x0600, type=0x0010
        writeBiff8Record(wb, 0x0809, ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putShort(0x0600).putShort(0x0010).array())

        fun writeBiffRow(row: Int, miyTwips: Int, hidden: Boolean) {
            val p = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            p.putShort(row.toShort()); p.putShort(0); p.putShort(3)
            p.putShort(miyTwips.toShort())
            p.putShort(0); p.putShort(0)
            p.putShort((if (hidden) 0x0020 else 0).toShort())
            p.putShort(0)
            writeBiff8Record(wb, 0x0208, p.array())
        }
        fun writeBiffLabel(row: Int, col: Int, s: String) {
            val b = s.toByteArray(StandardCharsets.ISO_8859_1)
            val p = ByteBuffer.allocate(9 + b.size).order(ByteOrder.LITTLE_ENDIAN)
            p.putShort(row.toShort()); p.putShort(col.toShort()); p.putShort(0)
            p.putShort(s.length.toShort()); p.put(0); p.put(b)
            writeBiff8Record(wb, 0x0204, p.array())
        }
        fun writeBiffNumber(row: Int, col: Int, v: Double) {
            val p = ByteBuffer.allocate(14).order(ByteOrder.LITTLE_ENDIAN)
            p.putShort(row.toShort()); p.putShort(col.toShort()); p.putShort(0)
            p.putDouble(v)
            writeBiff8Record(wb, 0x0203, p.array())
        }

        writeBiffRow(0, 300, false); writeBiffLabel(0, 0, "Item"); writeBiffLabel(0, 1, "Region"); writeBiffLabel(0, 2, "Amount")
        writeBiffRow(1, 300, true); writeBiffLabel(1, 0, "OrderA"); writeBiffLabel(1, 1, "EU"); writeBiffNumber(1, 2, 1200.0)
        writeBiffRow(2, 300, false); writeBiffLabel(2, 0, "OrderB"); writeBiffLabel(2, 1, "EU"); writeBiffNumber(2, 2, 800.0)
        writeBiffRow(3, 520, true); writeBiffLabel(3, 0, "OrderC"); writeBiffLabel(3, 1, "US"); writeBiffNumber(3, 2, 50.0)
        writeBiffRow(4, 300, false); writeBiffLabel(4, 0, "OrderD"); writeBiffLabel(4, 1, "EU"); writeBiffNumber(4, 2, 400.0)

        // AUTOFILTERINFO (0x009D): 3 columns
        writeBiff8Record(wb, 0x009D, ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(3).array())
        // AUTOFILTER (0x009E): col 2 > 100 AND <= 900
        run {
            val p = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            p.putShort(2) // iEntry = col 2
            p.putShort(0) // wJoin = 0 (AND)
            // doper1: vt=0x04 (Xnum), sign=4 (>), 100.0
            p.put(0x04); p.put(0x04); p.putDouble(100.0)
            // doper2: vt=0x04 (Xnum), sign=3 (<=), 900.0
            p.put(0x04); p.put(0x03); p.putDouble(900.0)
            writeBiff8Record(wb, 0x009E, p.array())
        }
        // AUTOFILTER (0x009E): col 1 simple == "EU"
        run {
            val str = "EU".toByteArray(StandardCharsets.ISO_8859_1)
            val p = ByteBuffer.allocate(24 + 1 + str.size).order(ByteOrder.LITTLE_ENDIAN)
            p.putShort(1) // iEntry = col 1
            p.putShort(0x0004) // fSimple1
            // doper1: vt=0x06 (String), sign=2 (=), unused1(4), cch=2, fCompare=1, unused2(2)
            p.put(0x06); p.put(0x02); p.putInt(0); p.put(str.size.toByte()); p.put(1); p.putShort(0)
            // doper2: unused
            p.put(ByteArray(10))
            // rgch1: fHighByte=0 + "EU"
            p.put(0); p.put(str)
            writeBiff8Record(wb, 0x009E, p.array())
        }
        // Worksheet EOF
        writeBiff8Record(wb, 0x000A, ByteArray(0))

        val xlsFile = wrapWorkbookInOle2Cfb(wb.toByteArray())
        val pfd = ParcelFileDescriptor.open(xlsFile, ParcelFileDescriptor.MODE_READ_ONLY)
        Biff8XlsSession(pfd).use { session ->
            val st = parseSheetFilterStateJson(session.getSheetFilterStateJson())!!
            assertTrue(st.hasFilter)
            assertTrue(st.fromFile)
            assertEquals(setOf(1, 2), st.activeCols)
            assertEquals(2, st.visibleRows)
            assertEquals(4, st.totalDataRows)

            val txt = session.getPageText(0)
            assertTrue(txt.contains("OrderB"))
            assertTrue(txt.contains("OrderD"))
            assertFalse(txt.contains("OrderA"))
            assertFalse(txt.contains("OrderC"))

            val col2 = parseSheetFilterColumnValuesJson(session.getSheetFilterColumnValuesJson(2))!!
            assertTrue(col2.hasCustomRule)
            val xlsRule = col2.customRule!!
            assertEquals(2, xlsRule.criteria.size)
            assertEquals("greaterThan", xlsRule.criteria[0].operator)
            assertEquals("lessThanOrEqual", xlsRule.criteria[1].operator)

            // Clear all must unhide OrderA & OrderC and restore row 3's custom 26pt height!
            assertTrue(session.applySheetFilterCommand(buildClearAllFiltersCommand()))
            assertEquals(4, parseSheetFilterStateJson(session.getSheetFilterStateJson())!!.visibleRows)
            val heights = session.getRowHeights()
            assertTrue("Row 3 unhidden custom height must be restored", heights[3] > heights[2] * 1.3f)
        }
    }

    @Test
    fun odsDatabaseRangeAutoFilterSetItemsAndConditionsWork() {
        val contentXml = """<?xml version="1.0" encoding="UTF-8"?>
<office:document-content xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0"
  xmlns:style="urn:oasis:names:tc:opendocument:xmlns:style:1.0"
  xmlns:table="urn:oasis:names:tc:opendocument:xmlns:table:1.0"
  xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0"
  xmlns:fo="urn:oasis:names:tc:opendocument:xmlns:xsl-fo-compatible:1.0">
  <office:automatic-styles>
    <style:style style:name="RoTall" style:family="table-row">
      <style:table-row-properties style:row-height="28pt"/>
    </style:style>
  </office:automatic-styles>
  <office:body>
    <office:spreadsheet>
      <table:table table:name="Sales 2026">
        <table:table-column table:number-columns-repeated="3"/>
        <table:table-row>
          <table:table-cell office:value-type="string"><text:p>Item</text:p></table:table-cell>
          <table:table-cell office:value-type="string"><text:p>Status</text:p></table:table-cell>
          <table:table-cell office:value-type="string"><text:p>Total</text:p></table:table-cell>
        </table:table-row>
        <table:table-row>
          <table:table-cell office:value-type="string"><text:p>Laptop</text:p></table:table-cell>
          <table:table-cell office:value-type="string"><text:p>Active</text:p></table:table-cell>
          <table:table-cell office:value-type="float" office:value="1200"><text:p>1200</text:p></table:table-cell>
        </table:table-row>
        <table:table-row table:style-name="RoTall" table:visibility="filter">
          <table:table-cell office:value-type="string"><text:p>Cable</text:p></table:table-cell>
          <table:table-cell office:value-type="string"><text:p>Active</text:p></table:table-cell>
          <table:table-cell office:value-type="float" office:value="50"><text:p>50</text:p></table:table-cell>
        </table:table-row>
        <table:table-row table:visibility="filter">
          <table:table-cell office:value-type="string"><text:p>Monitor</text:p></table:table-cell>
          <table:table-cell office:value-type="string"><text:p>Archived</text:p></table:table-cell>
          <table:table-cell office:value-type="float" office:value="900"><text:p>900</text:p></table:table-cell>
        </table:table-row>
        <table:table-row>
          <table:table-cell office:value-type="string"><text:p>Phone</text:p></table:table-cell>
          <table:table-cell office:value-type="string"><text:p>Pending</text:p></table:table-cell>
          <table:table-cell office:value-type="float" office:value="800"><text:p>800</text:p></table:table-cell>
        </table:table-row>
      </table:table>
      <table:database-ranges>
        <table:database-range table:name="__Anonymous_Sheet_DB__0" table:target-range-address="'Sales 2026'.A1:'Sales 2026'.C5" table:display-filter-buttons="true">
          <table:filter>
            <table:filter-and>
              <table:filter-condition table:field-number="1" table:operator="=" table:value="">
                <table:filter-set-item table:value="Active"/>
                <table:filter-set-item table:value="Pending"/>
              </table:filter-condition>
              <table:filter-condition table:field-number="2" table:operator="&gt;=" table:value="500"/>
            </table:filter-and>
          </table:filter>
          <table:sort>
            <table:sort-by table:field-number="2" table:order="descending"/>
          </table:sort>
        </table:database-range>
      </table:database-ranges>
    </office:spreadsheet>
  </office:body>
</office:document-content>"""

        val odsFile = buildBinaryZipFile(
            mapOf("content.xml" to contentXml.toByteArray(StandardCharsets.UTF_8)),
            ".ods"
        )
        val pfd = ParcelFileDescriptor.open(odsFile, ParcelFileDescriptor.MODE_READ_ONLY)
        OdsSpreadsheetSession(pfd).use { session ->
            val st = parseSheetFilterStateJson(session.getSheetFilterStateJson())!!
            assertTrue("ODS saved database-range filter must be detected", st.hasFilter)
            assertTrue(st.fromFile)
            assertEquals(setOf(1, 2), st.activeCols)
            assertEquals(2, st.sortCol)
            assertFalse(st.sortAsc)
            assertEquals(2, st.visibleRows)
            assertEquals(4, st.totalDataRows)

            val col2 = parseSheetFilterColumnValuesJson(session.getSheetFilterColumnValuesJson(2))!!
            assertTrue(col2.hasCustomRule)
            val odsRule = col2.customRule!!
            assertEquals("greaterThanOrEqual", odsRule.criteria[0].operator)
            assertEquals("500", odsRule.criteria[0].value)

            // Clearing col 2 must reveal Cable (Active, 50) while still filtering out Monitor (Archived, 900)
            assertTrue(session.applySheetFilterCommand(buildClearColumnFilterCommand(2)))
            val st1 = parseSheetFilterStateJson(session.getSheetFilterStateJson())!!
            assertEquals(3, st1.visibleRows)
            val txt1 = session.getPageText(0)
            assertTrue(txt1.contains("Cable"))
            assertFalse(txt1.contains("Monitor"))
            val heights = session.getRowHeights()
            assertTrue("Unhidden ODS row height (28pt) must be restored", heights[2] > heights[1] * 1.4f)
        }
    }

    @Test
    fun odsPostFormulaAutoFilterResolutionMatchesEvaluatedCurrency() {
        val contentXml = """<?xml version="1.0" encoding="UTF-8"?>
<office:document-content xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0"
  xmlns:style="urn:oasis:names:tc:opendocument:xmlns:style:1.0"
  xmlns:number="urn:oasis:names:tc:opendocument:xmlns:datastyle:1.0"
  xmlns:table="urn:oasis:names:tc:opendocument:xmlns:table:1.0"
  xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0">
  <office:automatic-styles>
    <number:currency-style style:name="NUsd">
      <number:currency-symbol>$</number:currency-symbol>
      <number:number number:decimal-places="2" number:min-integer-digits="1" number:grouping="true"/>
    </number:currency-style>
    <style:style style:name="ceUsd" style:family="table-cell" style:data-style-name="NUsd"/>
  </office:automatic-styles>
  <office:body>
    <office:spreadsheet>
      <table:table table:name="Calc">
        <table:table-column table:number-columns-repeated="3"/>
        <table:table-row>
          <table:table-cell office:value-type="string"><text:p>Base</text:p></table:table-cell>
          <table:table-cell office:value-type="string"><text:p>Bonus</text:p></table:table-cell>
          <table:table-cell office:value-type="string"><text:p>Sum</text:p></table:table-cell>
        </table:table-row>
        <table:table-row>
          <table:table-cell office:value-type="float" office:value="1000"><text:p>1000</text:p></table:table-cell>
          <table:table-cell office:value-type="float" office:value="500"><text:p>500</text:p></table:table-cell>
          <table:table-cell table:style-name="ceUsd" table:formula="of:=SUM([.A2];[.B2])"/>
        </table:table-row>
        <table:table-row>
          <table:table-cell office:value-type="float" office:value="200"><text:p>200</text:p></table:table-cell>
          <table:table-cell office:value-type="float" office:value="300"><text:p>300</text:p></table:table-cell>
          <table:table-cell table:style-name="ceUsd" table:formula="of:=SUM([.A3];[.B3])"/>
        </table:table-row>
      </table:table>
      <table:database-ranges>
        <table:database-range table:name="__Anonymous_Sheet_DB__0" table:target-range-address="Calc.A1:Calc.C3" table:display-filter-buttons="true">
          <table:filter>
            <table:filter-condition table:field-number="2" table:operator="=" table:value="">
              <table:filter-set-item table:value="1500"/>
            </table:filter-condition>
          </table:filter>
        </table:database-range>
      </table:database-ranges>
    </office:spreadsheet>
  </office:body>
</office:document-content>"""

        val odsFile = buildBinaryZipFile(
            mapOf("content.xml" to contentXml.toByteArray(StandardCharsets.UTF_8)),
            ".ods"
        )
        val pfd = ParcelFileDescriptor.open(odsFile, ParcelFileDescriptor.MODE_READ_ONLY)
        OdsSpreadsheetSession(pfd).use { session ->
            val st = parseSheetFilterStateJson(session.getSheetFilterStateJson())!!
            assertTrue(st.hasFilter)
            assertEquals(1, st.visibleRows)
            val txt = session.getPageText(0)
            assertTrue("Evaluated $1,500.00 formula row must match raw value 1500:\n$txt", txt.contains("\$1,500.00"))
            assertFalse("Evaluated $500.00 row must be filtered out:\n$txt", txt.contains("\$500.00"))
            assertFalse("Row 2 must be filtered out:\n$txt", txt.contains("[SP_ROW:2]"))
        }
    }

    @Test
    fun biff8XlsDeferredIxtiMaskAndAutoFilterInfoHeaderDetectionWork() {
        val wb = ByteArrayOutputStream()
        writeBiff8Record(wb, 0x0809, ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putShort(0x0600).putShort(0x0005).array())
        for (sheetName in listOf("BannerSheet", "TargetSheet")) {
            val nm = sheetName.toByteArray(StandardCharsets.ISO_8859_1)
            val p = ByteBuffer.allocate(8 + nm.size).order(ByteOrder.LITTLE_ENDIAN)
            p.putInt(0); p.putShort(0); p.put(nm.size.toByte()); p.put(0); p.put(nm)
            writeBiff8Record(wb, 0x0085, p.array())
        }
        // Lbl BEFORE EXTERNSHEET: itab=0, PtgArea3d ixti=1 (TargetSheet), colFirst=0xC001 (col 1 + rel flags), colLast=0xC002 (col 2 + rel flags)
        run {
            val rgce = ByteBuffer.allocate(11).order(ByteOrder.LITTLE_ENDIAN)
                .put(0x3B) // PtgArea3d
                .putShort(1) // ixti = 1 -> sheet 1
                .putShort(0).putShort(2) // rows 0..2
                .putShort(0xC001.toShort()).putShort(0xC002.toShort()) // cols 1..2 with fRwRel/fColRel bits set
                .array()
            val p = ByteBuffer.allocate(14 + 2 + rgce.size).order(ByteOrder.LITTLE_ENDIAN)
            p.putShort(0x0020)
            p.put(0); p.put(1); p.putShort(rgce.size.toShort()); p.putShort(0); p.putShort(0) // itab=0!
            p.putInt(0); p.put(0); p.put(0x0D); p.put(rgce)
            writeBiff8Record(wb, 0x0018, p.array())
        }
        // EXTERNSHEET (0x0017) AFTER Lbl: XTI[0]->sheet 0, XTI[1]->sheet 1
        run {
            val p = ByteBuffer.allocate(2 + 12).order(ByteOrder.LITTLE_ENDIAN)
            p.putShort(2)
            p.putShort(0); p.putShort(0); p.putShort(0)
            p.putShort(0); p.putShort(1); p.putShort(1)
            writeBiff8Record(wb, 0x0017, p.array())
        }
        writeBiff8Record(wb, 0x000A, ByteArray(0))

        fun writeBiffLabel(row: Int, col: Int, s: String) {
            val b = s.toByteArray(StandardCharsets.ISO_8859_1)
            val p = ByteBuffer.allocate(9 + b.size).order(ByteOrder.LITTLE_ENDIAN)
            p.putShort(row.toShort()); p.putShort(col.toShort()); p.putShort(0)
            p.putShort(s.length.toShort()); p.put(0); p.put(b)
            writeBiff8Record(wb, 0x0204, p.array())
        }

        // Sheet 0 ("BannerSheet"): NO _FilterDatabase, title banner in row 0, blank row 1, headers at B3:C3 (row 2, cols 1..2)
        writeBiff8Record(wb, 0x0809, ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putShort(0x0600).putShort(0x0010).array())
        writeBiffLabel(0, 0, "Quarterly Report")
        writeBiffLabel(2, 1, "Key"); writeBiffLabel(2, 2, "Val")
        writeBiffLabel(3, 1, "K1"); writeBiffLabel(3, 2, "V1")
        writeBiff8Record(wb, 0x009D, ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(2).array())
        writeBiff8Record(wb, 0x000A, ByteArray(0))

        // Sheet 1 ("TargetSheet"): _FilterDatabase resolved via deferred ixti=1 -> B1:C3 (row 0..2, col 1..2)
        writeBiff8Record(wb, 0x0809, ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putShort(0x0600).putShort(0x0010).array())
        writeBiffLabel(0, 1, "Code"); writeBiffLabel(0, 2, "State")
        writeBiffLabel(1, 1, "A1"); writeBiffLabel(1, 2, "Open")
        writeBiffLabel(2, 1, "A2"); writeBiffLabel(2, 2, "Closed")
        writeBiff8Record(wb, 0x000A, ByteArray(0))

        val xlsFile = wrapWorkbookInOle2Cfb(wb.toByteArray())
        val pfd = ParcelFileDescriptor.open(xlsFile, ParcelFileDescriptor.MODE_READ_ONLY)
        Biff8XlsSession(pfd).use { session ->
            // Sheet 0 fallback must detect headerRow=2, firstCol=1, lastCol=2 (not row 0 col 0!)
            val st0 = parseSheetFilterStateJson(session.getSheetFilterStateJson())!!
            assertTrue(st0.hasFilter)
            assertEquals(2, st0.headerRow)
            assertEquals(1, st0.firstCol)
            assertEquals(2, st0.lastCol)

            // Sheet 1 deferred ixti must attach _FilterDatabase to Sheet 1 with 0x00FF masked cols 1..2!
            session.setActiveSheetIndex(1)
            val st1 = parseSheetFilterStateJson(session.getSheetFilterStateJson())!!
            assertTrue("Deferred ixti _FilterDatabase must resolve to Sheet 1", st1.hasFilter)
            assertEquals(0, st1.headerRow)
            assertEquals(1, st1.firstCol)
            assertEquals(2, st1.lastCol)
        }
    }

    @Test
    fun multiSheetSearchDoesNotCallSetActiveSheetIndexWhenSinglePagePerSheet() {
        val sheet1Xml = """<?xml version="1.0" encoding="UTF-8"?>
            <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <sheetData>
                <row r="1"><c r="A1" t="inlineStr"><is><t>HitOne</t></is></c></row>
              </sheetData>
            </worksheet>""".trimIndent()
        val sheet2Xml = """<?xml version="1.0" encoding="UTF-8"?>
            <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <sheetData>
                <row r="1"><c r="A1" t="inlineStr"><is><t>HitTwo</t></is></c></row>
              </sheetData>
            </worksheet>""".trimIndent()
        val xlsx = buildXlsxFile(
            baseWorkbook(listOf("First", "Second")) + mapOf(
                "xl/worksheets/sheet1.xml" to sheet1Xml,
                "xl/worksheets/sheet2.xml" to sheet2Xml
            )
        )
        val pfd = ParcelFileDescriptor.open(xlsx, ParcelFileDescriptor.MODE_READ_ONLY)
        OoxmlSpreadsheetSession(pfd).use { real ->
            var setSheetCalls = 0
            val spy = object : me.hlebkukleuski.fullfilestudio.core.engine.DocumentSession by real {
                override fun setActiveSheetIndex(index: Int) {
                    setSheetCalls++
                    real.setActiveSheetIndex(index)
                }
            }
            val matches = kotlinx.coroutines.runBlocking {
                collectDocumentSearchMatches(
                    query = "Hit",
                    useReflowLayout = false,
                    fullReflowText = "",
                    viewportPageRanges = emptyList(),
                    totalPages = 1,
                    isHexSession = false,
                    isSpreadsheet = true,
                    sheetNames = spy.getSheetNames(),
                    session = spy
                )
            }
            assertEquals(2, matches.size)
            assertEquals(0, matches[0].sheetIndex)
            assertEquals(1, matches[1].sheetIndex)
            assertEquals("Single-page multi-sheet search must avoid setActiveSheetIndex churn", 0, setSheetCalls)
        }
    }

    @Test
    fun odsCrossColumnOrStandardFilterPreservesSemanticsThroughSortAndEdits() {
        val contentXml = """<?xml version="1.0" encoding="UTF-8"?>
<office:document-content xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0"
  xmlns:table="urn:oasis:names:tc:opendocument:xmlns:table:1.0"
  xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0">
  <office:body>
    <office:spreadsheet>
      <table:table table:name="StdFilter">
        <table:table-column table:number-columns-repeated="4"/>
        <table:table-row>
          <table:table-cell office:value-type="string"><text:p>Dept</text:p></table:table-cell>
          <table:table-cell office:value-type="string"><text:p>Status</text:p></table:table-cell>
          <table:table-cell office:value-type="string"><text:p>Total</text:p></table:table-cell>
          <table:table-cell office:value-type="string"><text:p>Code</text:p></table:table-cell>
        </table:table-row>
        <table:table-row>
          <table:table-cell office:value-type="string"><text:p>Eng</text:p></table:table-cell>
          <table:table-cell office:value-type="string"><text:p>Active</text:p></table:table-cell>
          <table:table-cell office:value-type="float" office:value="200"><text:p>200</text:p></table:table-cell>
          <table:table-cell office:value-type="string"><text:p>Alpha</text:p></table:table-cell>
        </table:table-row>
        <table:table-row>
          <table:table-cell office:value-type="string"><text:p>Eng</text:p></table:table-cell>
          <table:table-cell office:value-type="string"><text:p>Archived</text:p></table:table-cell>
          <table:table-cell office:value-type="float" office:value="1500"><text:p>1500</text:p></table:table-cell>
          <table:table-cell office:value-type="string"><text:p>Beta</text:p></table:table-cell>
        </table:table-row>
        <table:table-row>
          <table:table-cell office:value-type="string"><text:p>Eng</text:p></table:table-cell>
          <table:table-cell office:value-type="string"><text:p>Archived</text:p></table:table-cell>
          <table:table-cell office:value-type="float" office:value="300"><text:p>300</text:p></table:table-cell>
          <table:table-cell office:value-type="string"><text:p>Gamma</text:p></table:table-cell>
        </table:table-row>
        <table:table-row>
          <table:table-cell office:value-type="string"><text:p>Sales</text:p></table:table-cell>
          <table:table-cell office:value-type="string"><text:p>Active</text:p></table:table-cell>
          <table:table-cell office:value-type="float" office:value="2000"><text:p>2000</text:p></table:table-cell>
          <table:table-cell office:value-type="string"><text:p>Delta</text:p></table:table-cell>
        </table:table-row>
      </table:table>
      <table:database-ranges>
        <table:database-range table:name="__Anonymous_Sheet_DB__0" table:target-range-address="StdFilter.A1:StdFilter.D5" table:display-filter-buttons="true">
          <table:filter>
            <table:filter-and>
              <table:filter-condition table:field-number="0" table:operator="=" table:value="Eng"/>
              <table:filter-or>
                <table:filter-condition table:field-number="1" table:operator="=" table:value="Active"/>
                <table:filter-condition table:field-number="2" table:operator="&gt;" table:value="1000"/>
              </table:filter-or>
            </table:filter-and>
          </table:filter>
        </table:database-range>
      </table:database-ranges>
    </office:spreadsheet>
  </office:body>
</office:document-content>"""

        val odsFile = buildBinaryZipFile(
            mapOf("content.xml" to contentXml.toByteArray(StandardCharsets.UTF_8)),
            ".ods"
        )
        val pfd = ParcelFileDescriptor.open(odsFile, ParcelFileDescriptor.MODE_READ_ONLY)
        OdsSpreadsheetSession(pfd).use { session ->
            // 1. Initial evaluation (with NO pre-hidden rows!) must evaluate Dept=Eng AND (Status=Active OR Total>1000)
            val st0 = parseSheetFilterStateJson(session.getSheetFilterStateJson())!!
            assertTrue(st0.hasFilter)
            assertEquals(setOf(0, 1, 2), st0.activeCols)
            assertEquals(2, st0.visibleRows)
            val txt0 = session.getPageText(0)
            assertTrue("Alpha (Eng, Active, 200) must pass:\n$txt0", txt0.contains("Alpha"))
            assertTrue("Beta (Eng, Archived, 1500) must pass cross-column OR:\n$txt0", txt0.contains("Beta"))
            assertFalse("Gamma (Eng, Archived, 300) must be hidden:\n$txt0", txt0.contains("Gamma"))
            assertFalse("Delta (Sales, Active, 2000) must be hidden by Dept=Eng:\n$txt0", txt0.contains("Delta"))

            // 2. Sorting by Total desc must keep cross-column OR intact (Beta before Alpha, still 2 rows!)
            assertTrue(session.applySheetFilterCommand(buildSortColumnCommand(2, false)))
            val stSorted = parseSheetFilterStateJson(session.getSheetFilterStateJson())!!
            assertEquals(2, stSorted.visibleRows)
            val txtSorted = session.getPageText(0)
            assertTrue("Beta (1500) must appear before Alpha (200) when sorted desc:\n$txtSorted", txtSorted.indexOf("Beta") in 0 until txtSorted.indexOf("Alpha"))

            // 3. Clearing unrelated col 0 (Dept) must reveal Delta while KEEPING (Status=Active OR Total>1000)
            assertTrue(session.applySheetFilterCommand(buildClearColumnFilterCommand(0)))
            val stClearedDept = parseSheetFilterStateJson(session.getSheetFilterStateJson())!!
            assertEquals(3, stClearedDept.visibleRows)
            val txtDept = session.getPageText(0)
            assertTrue(txtDept.contains("Delta"))
            assertFalse("Gamma must remain hidden by cross-column OR:\n$txtDept", txtDept.contains("Gamma"))

            // 4. Clearing col 1 releases the composite OR clause referencing col 1 -> all 4 rows visible
            assertTrue(session.applySheetFilterCommand(buildClearColumnFilterCommand(1)))
            assertEquals(4, parseSheetFilterStateJson(session.getSheetFilterStateJson())!!.visibleRows)
        }
    }

    @Test
    fun notStartsWithAndNotEndsWithWorkLiterallyAndNormalizeExcelWildcards() {
        // 1. UI normalization for Excel notEqual wildcards & canonical ODS operators
        assertEquals(
            SpreadsheetCustomCriterionUi("notStartsWith", "foo"),
            normalizeCriterionForConditionUi(SpreadsheetCustomCriterionUi("notEqual", "foo*"))
        )
        assertEquals(
            SpreadsheetCustomCriterionUi("notEndsWith", "bar"),
            normalizeCriterionForConditionUi(SpreadsheetCustomCriterionUi("notEqual", "*bar"))
        )
        assertEquals(
            SpreadsheetCustomCriterionUi("notStartsWith", "Pro*"),
            normalizeCriterionForConditionUi(SpreadsheetCustomCriterionUi("notStartsWith", "Pro*"))
        )
        assertEquals(
            SpreadsheetCustomCriterionUi("notEndsWith", "*End"),
            normalizeCriterionForConditionUi(SpreadsheetCustomCriterionUi("notEndsWith", "*End"))
        )

        // 2. ODS !begins with literal '*' must NOT treat '*' inside value as wildcard!
        val contentXml = """<?xml version="1.0" encoding="UTF-8"?>
<office:document-content xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0"
  xmlns:table="urn:oasis:names:tc:opendocument:xmlns:table:1.0"
  xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0">
  <office:body>
    <office:spreadsheet>
      <table:table table:name="Prefixes">
        <table:table-column table:number-columns-repeated="2"/>
        <table:table-row>
          <table:table-cell office:value-type="string"><text:p>Code</text:p></table:table-cell>
          <table:table-cell office:value-type="string"><text:p>Tag</text:p></table:table-cell>
        </table:table-row>
        <table:table-row>
          <table:table-cell office:value-type="string"><text:p>Pro*Max</text:p></table:table-cell>
          <table:table-cell office:value-type="string"><text:p>A</text:p></table:table-cell>
        </table:table-row>
        <table:table-row>
          <table:table-cell office:value-type="string"><text:p>Project</text:p></table:table-cell>
          <table:table-cell office:value-type="string"><text:p>B</text:p></table:table-cell>
        </table:table-row>
        <table:table-row>
          <table:table-cell office:value-type="string"><text:p>Basic*End</text:p></table:table-cell>
          <table:table-cell office:value-type="string"><text:p>C</text:p></table:table-cell>
        </table:table-row>
      </table:table>
      <table:database-ranges>
        <table:database-range table:name="__Anonymous_Sheet_DB__0" table:target-range-address="Prefixes.A1:Prefixes.B4" table:display-filter-buttons="true">
          <table:filter>
            <table:filter-and>
              <table:filter-condition table:field-number="0" table:operator="!begins" table:value="Pro*"/>
              <table:filter-condition table:field-number="0" table:operator="!ends" table:value="*End"/>
            </table:filter-and>
          </table:filter>
        </table:database-range>
      </table:database-ranges>
    </office:spreadsheet>
  </office:body>
</office:document-content>"""

        val odsFile = buildBinaryZipFile(
            mapOf("content.xml" to contentXml.toByteArray(StandardCharsets.UTF_8)),
            ".ods"
        )
        val pfd = ParcelFileDescriptor.open(odsFile, ParcelFileDescriptor.MODE_READ_ONLY)
        OdsSpreadsheetSession(pfd).use { session ->
            val st = parseSheetFilterStateJson(session.getSheetFilterStateJson())!!
            assertEquals(1, st.visibleRows)
            val txt = session.getPageText(0)
            assertTrue("Project must remain visible (literal Pro* must NOT match Project):\n$txt", txt.contains("Project"))
            assertFalse("Pro*Max must be excluded by !begins Pro*:\n$txt", txt.contains("Pro*Max"))
            assertFalse("Basic*End must be excluded by !ends *End:\n$txt", txt.contains("Basic*End"))

            val col0 = parseSheetFilterColumnValuesJson(session.getSheetFilterColumnValuesJson(0))!!
            val crits = col0.customRule!!.criteria
            assertEquals("notStartsWith", crits[0].operator)
            assertEquals("Pro*", crits[0].value)
            assertEquals("notEndsWith", crits[1].operator)
            assertEquals("*End", crits[1].value)
        }
    }

    @Test
    fun filterColumnValuesJsonStaysWithinBinderBudgetAndMarksTruncated() {
        val sb = StringBuilder()
        sb.append("""<?xml version="1.0" encoding="UTF-8"?><worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>""")
        sb.append("""<row r="1"><c r="A1" t="inlineStr"><is><t>Description</t></is></c></row>""")
        val pad = "X".repeat(290)
        for (r in 2..1501) {
            sb.append("""<row r="$r"><c r="A$r" t="inlineStr"><is><t>Row${r}_$pad</t></is></c></row>""")
        }
        sb.append("""</sheetData><autoFilter ref="A1:A1501"/></worksheet>""")

        val xlsx = buildXlsxFile(baseWorkbook(listOf("LongText")) + mapOf("xl/worksheets/sheet1.xml" to sb.toString()))
        val pfd = ParcelFileDescriptor.open(xlsx, ParcelFileDescriptor.MODE_READ_ONLY)
        OoxmlSpreadsheetSession(pfd).use { session ->
            val rawJson = session.getSheetFilterColumnValuesJson(0)
            assertTrue("Column filter JSON must stay safely below 360KB Binder cap, got ${rawJson.length}", rawJson.length in 1000..300_000)
            val parsed = parseSheetFilterColumnValuesJson(rawJson)!!
            assertTrue("Truncated flag must be set when JSON char budget stops emission", parsed.truncated)
            assertTrue("Dialog must still list hundreds of values", parsed.items.size > 500)
        }
    }

    @Test
    fun numericSortAndCustomFilterHandleThousandsEuropeanAndAccountingFormats() {
        val sheetXml = """<?xml version="1.0" encoding="UTF-8"?>
            <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <sheetData>
                <row r="1">
                  <c r="A1" t="inlineStr"><is><t>Label</t></is></c>
                  <c r="B1" t="inlineStr"><is><t>Amount</t></is></c>
                </row>
                <row r="2"><c r="A2" t="inlineStr"><is><t>UsThousand</t></is></c><c r="B2" t="inlineStr"><is><t>${'$'}1,500</t></is></c></row>
                <row r="3"><c r="A3" t="inlineStr"><is><t>Small</t></is></c><c r="B3" t="inlineStr"><is><t>${'$'}200</t></is></c></row>
                <row r="4"><c r="A4" t="inlineStr"><is><t>EuroDec</t></is></c><c r="B4" t="inlineStr"><is><t>1.500,25</t></is></c></row>
                <row r="5"><c r="A5" t="inlineStr"><is><t>EuroMillion</t></is></c><c r="B5" t="inlineStr"><is><t>1.000.000</t></is></c></row>
                <row r="6"><c r="A6" t="inlineStr"><is><t>AccountingNeg</t></is></c><c r="B6" t="inlineStr"><is><t>(${'$'}500)</t></is></c></row>
                <row r="7"><c r="A7" t="inlineStr"><is><t>EuroSmall</t></is></c><c r="B7" t="inlineStr"><is><t>0,125</t></is></c></row>
                <row r="8"><c r="A8" t="inlineStr"><is><t>DotDate</t></is></c><c r="B8" t="inlineStr"><is><t>15.03.2025</t></is></c></row>
              </sheetData>
              <autoFilter ref="A1:B8"/>
            </worksheet>""".trimIndent()

        val xlsx = buildXlsxFile(baseWorkbook(listOf("Numbers")) + mapOf("xl/worksheets/sheet1.xml" to sheetXml))
        val pfd = ParcelFileDescriptor.open(xlsx, ParcelFileDescriptor.MODE_READ_ONLY)
        OoxmlSpreadsheetSession(pfd).use { session ->
            // 1. Ascending sort must order -500 < 0.125 < 200 < 1500 < 1500.25 < 1000000
            assertTrue(session.applySheetFilterCommand(buildSortColumnCommand(1, true)))
            val sortedTxt = session.getPageText(0)
            val iNeg = sortedTxt.indexOf("AccountingNeg")
            val iEuroSmall = sortedTxt.indexOf("EuroSmall")
            val iSmall = sortedTxt.indexOf("Small")
            val iUsThousand = sortedTxt.indexOf("UsThousand")
            val iEuroDec = sortedTxt.indexOf("EuroDec")
            val iEuroMil = sortedTxt.indexOf("EuroMillion")
            assertTrue("Expected sorted order -500 < 0.125 < 200 < 1500 < 1500.25 < 1M:\n$sortedTxt",
                iNeg in 0 until iEuroSmall && iEuroSmall < iSmall && iSmall < iUsThousand && iUsThousand < iEuroDec && iEuroDec < iEuroMil)

            // 2. Filter > 1000 must keep $1,500, 1.500,25, 1.000.000 and exclude ($500), 0,125, $200, and date 15.03.2025
            assertTrue(
                session.applySheetFilterCommand(
                    buildSetColumnCustomFilterCommand(1, true, listOf(SpreadsheetCustomCriterionUi("greaterThan", "1000")))
                )
            )
            val gtTxt = session.getPageText(0)
            assertEquals(3, parseSheetFilterStateJson(session.getSheetFilterStateJson())!!.visibleRows)
            assertTrue(gtTxt.contains("UsThousand"))
            assertTrue(gtTxt.contains("EuroDec"))
            assertTrue(gtTxt.contains("EuroMillion"))
            assertFalse(gtTxt.contains("AccountingNeg"))
            assertFalse(gtTxt.contains("EuroSmall"))
            assertFalse(gtTxt.contains("DotDate"))

            // 3. Filter < 0 must keep ONLY ($500)
            assertTrue(
                session.applySheetFilterCommand(
                    buildSetColumnCustomFilterCommand(1, true, listOf(SpreadsheetCustomCriterionUi("lessThan", "0")))
                )
            )
            assertEquals(1, parseSheetFilterStateJson(session.getSheetFilterStateJson())!!.visibleRows)
            assertTrue(session.getPageText(0).contains("AccountingNeg"))
        }
    }

    @Test
    fun odsMixedAndOrOnSameColumnPreservesExactBooleanPrecedence() {
        fun buildMixedOds(orFirst: Boolean): File {
            val inner = if (orFirst) {
                """<table:filter-or>
                     <table:filter-condition table:field-number="0" table:operator="=" table:value="20"/>
                     <table:filter-condition table:field-number="0" table:operator="=" table:value="150"/>
                   </table:filter-or>
                   <table:filter-condition table:field-number="0" table:operator="&lt;" table:value="100"/>"""
            } else {
                """<table:filter-condition table:field-number="0" table:operator="&gt;" table:value="10"/>
                   <table:filter-condition table:field-number="0" table:operator="&lt;" table:value="100"/>
                   <table:filter-or>
                     <table:filter-condition table:field-number="0" table:operator="=" table:value="20"/>
                     <table:filter-condition table:field-number="0" table:operator="=" table:value="150"/>
                   </table:filter-or>"""
            }
            val xml = """<?xml version="1.0" encoding="UTF-8"?>
<office:document-content xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0"
  xmlns:table="urn:oasis:names:tc:opendocument:xmlns:table:1.0"
  xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0">
  <office:body>
    <office:spreadsheet>
      <table:table table:name="Mixed">
        <table:table-column table:number-columns-repeated="2"/>
        <table:table-row>
          <table:table-cell office:value-type="string"><text:p>Val</text:p></table:table-cell>
          <table:table-cell office:value-type="string"><text:p>Name</text:p></table:table-cell>
        </table:table-row>
        <table:table-row><table:table-cell office:value-type="float" office:value="5"><text:p>5</text:p></table:table-cell><table:table-cell office:value-type="string"><text:p>N5</text:p></table:table-cell></table:table-row>
        <table:table-row><table:table-cell office:value-type="float" office:value="20"><text:p>20</text:p></table:table-cell><table:table-cell office:value-type="string"><text:p>N20</text:p></table:table-cell></table:table-row>
        <table:table-row><table:table-cell office:value-type="float" office:value="80"><text:p>80</text:p></table:table-cell><table:table-cell office:value-type="string"><text:p>N80</text:p></table:table-cell></table:table-row>
        <table:table-row><table:table-cell office:value-type="float" office:value="150"><text:p>150</text:p></table:table-cell><table:table-cell office:value-type="string"><text:p>N150</text:p></table:table-cell></table:table-row>
      </table:table>
      <table:database-ranges>
        <table:database-range table:name="__Anonymous_Sheet_DB__0" table:target-range-address="Mixed.A1:Mixed.B5" table:display-filter-buttons="true">
          <table:filter>
            <table:filter-and>$inner</table:filter-and>
          </table:filter>
        </table:database-range>
      </table:database-ranges>
    </office:spreadsheet>
  </office:body>
</office:document-content>"""
            return buildBinaryZipFile(mapOf("content.xml" to xml.toByteArray(StandardCharsets.UTF_8)), ".ods")
        }

        for (orFirst in listOf(false, true)) {
            val ods = buildMixedOds(orFirst)
            val pfd = ParcelFileDescriptor.open(ods, ParcelFileDescriptor.MODE_READ_ONLY)
            OdsSpreadsheetSession(pfd).use { session ->
                val st = parseSheetFilterStateJson(session.getSheetFilterStateJson())!!
                assertEquals("orFirst=$orFirst must match ONLY N20", 1, st.visibleRows)
                val txt = session.getPageText(0)
                assertTrue("orFirst=$orFirst must include N20:\n$txt", txt.contains("N20"))
                assertFalse("orFirst=$orFirst must exclude N5:\n$txt", txt.contains("N5"))
                assertFalse("orFirst=$orFirst must exclude N80:\n$txt", txt.contains("N80"))
                assertFalse("orFirst=$orFirst must exclude N150:\n$txt", txt.contains("N150"))

                val colUi = parseSheetFilterColumnValuesJson(session.getSheetFilterColumnValuesJson(0))!!
                assertTrue("Composite rule protection flag must be exposed for UI", colUi.hasCompositeOrExternalRule)
            }
        }
    }

    @Test
    fun xlsxOmittedValCustomFilterFourCriteriaAndBiff8BlanksWork() {
        // 1. XLSX <customFilter operator="notEqual"/> with omitted val attribute
        val sheetXml = """<?xml version="1.0" encoding="UTF-8"?>
            <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <sheetData>
                <row r="1"><c r="A1" t="inlineStr"><is><t>Tag</t></is></c></row>
                <row r="2"><c r="A2" t="inlineStr"><is><t>Alpha</t></is></c></row>
                <row r="3"/>
                <row r="4"><c r="A4" t="inlineStr"><is><t>Beta</t></is></c></row>
                <row r="5"><c r="A5" t="inlineStr"><is><t>Gamma</t></is></c></row>
                <row r="6"><c r="A6" t="inlineStr"><is><t>Delta</t></is></c></row>
              </sheetData>
              <autoFilter ref="A1:A6">
                <filterColumn colId="0">
                  <customFilters>
                    <customFilter operator="notEqual"/>
                  </customFilters>
                </filterColumn>
              </autoFilter>
            </worksheet>""".trimIndent()

        val xlsx = buildXlsxFile(baseWorkbook(listOf("Tags")) + mapOf("xl/worksheets/sheet1.xml" to sheetXml))
        val pfd = ParcelFileDescriptor.open(xlsx, ParcelFileDescriptor.MODE_READ_ONLY)
        OoxmlSpreadsheetSession(pfd).use { session ->
            assertEquals(4, parseSheetFilterStateJson(session.getSheetFilterStateJson())!!.visibleRows)
            val col0 = parseSheetFilterColumnValuesJson(session.getSheetFilterColumnValuesJson(0))!!
            assertEquals(
                SpreadsheetCustomCriterionUi("notEmpty", ""),
                normalizeCriterionForConditionUi(col0.customRule!!.criteria[0])
            )

            // 2. 4 criteria built via list helper and applied cleanly (no silent 2-slot truncation)
            val four = buildConditionCriteriaForUi(
                listOf("notEqual", "notEqual", "notEqual", "notEmpty"),
                listOf("Alpha", "Beta", "Gamma", "")
            )
            assertEquals(4, four.size)
            assertTrue(session.applySheetFilterCommand(buildSetColumnCustomFilterCommand(0, true, four)))
            assertEquals(1, parseSheetFilterStateJson(session.getSheetFilterStateJson())!!.visibleRows)
            assertTrue(session.getPageText(0).contains("Delta"))
        }

        // 3. BIFF8 AUTOFILTER 0x0C (Blanks, even with fSimple1=1) emits canonical "empty"
        val wb = ByteArrayOutputStream()
        writeBiff8Record(wb, 0x0809, ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putShort(0x0600).putShort(0x0005).array())
        run {
            val nm = "Blanks".toByteArray(StandardCharsets.ISO_8859_1)
            val p = ByteBuffer.allocate(8 + nm.size).order(ByteOrder.LITTLE_ENDIAN)
            p.putInt(0); p.putShort(0); p.put(nm.size.toByte()); p.put(0); p.put(nm)
            writeBiff8Record(wb, 0x0085, p.array())
        }
        writeBiff8Record(wb, 0x000A, ByteArray(0))
        writeBiff8Record(wb, 0x0809, ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putShort(0x0600).putShort(0x0010).array())
        fun writeBiffLabel(row: Int, col: Int, s: String) {
            val b = s.toByteArray(StandardCharsets.ISO_8859_1)
            val p = ByteBuffer.allocate(9 + b.size).order(ByteOrder.LITTLE_ENDIAN)
            p.putShort(row.toShort()); p.putShort(col.toShort()); p.putShort(0)
            p.putShort(s.length.toShort()); p.put(0); p.put(b)
            writeBiff8Record(wb, 0x0204, p.array())
        }
        writeBiffLabel(0, 0, "Name"); writeBiffLabel(0, 1, "Note")
        writeBiffLabel(1, 0, "RowFull"); writeBiffLabel(1, 1, "Text")
        writeBiffLabel(2, 0, "RowSpace"); writeBiffLabel(2, 1, "   ")
        writeBiff8Record(wb, 0x009D, ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(2).array())
        run {
            val p = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            p.putShort(1) // col 1 (Note)
            p.putShort(0x0004) // fSimple1=1
            p.put(0x0C); p.put(0x02); p.putLong(0L) // vt=0x0C (All Blanks)
            p.put(ByteArray(10))
            writeBiff8Record(wb, 0x009E, p.array())
        }
        writeBiff8Record(wb, 0x000A, ByteArray(0))

        val xlsFile = wrapWorkbookInOle2Cfb(wb.toByteArray())
        val xlsPfd = ParcelFileDescriptor.open(xlsFile, ParcelFileDescriptor.MODE_READ_ONLY)
        Biff8XlsSession(xlsPfd).use { session ->
            assertEquals(1, parseSheetFilterStateJson(session.getSheetFilterStateJson())!!.visibleRows)
            val txt = session.getPageText(0)
            assertTrue("RowSpace (whitespace-only) must match canonical empty:\n$txt", txt.contains("RowSpace"))
            assertFalse("RowFull must be filtered out:\n$txt", txt.contains("RowFull"))
            val col1 = parseSheetFilterColumnValuesJson(session.getSheetFilterColumnValuesJson(1))!!
            assertEquals("empty", col1.customRule?.criteria?.firstOrNull()?.operator)
        }
    }

    @Test
    fun dateTimeSortingBiff8Latin1AndOdsOrCustomBeforeSetItemWork() {
        // 1. Date-time sorting & >= filtering with DD.MM.YYYY HH:MM and AM/PM
        val dtXml = """<?xml version="1.0" encoding="UTF-8"?>
            <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <sheetData>
                <row r="1"><c r="A1" t="inlineStr"><is><t>Event</t></is></c><c r="B1" t="inlineStr"><is><t>When</t></is></c></row>
                <row r="2"><c r="A2" t="inlineStr"><is><t>AprMorning</t></is></c><c r="B2" t="inlineStr"><is><t>02.04.2025 08:00</t></is></c></row>
                <row r="3"><c r="A3" t="inlineStr"><is><t>MarAfternoon</t></is></c><c r="B3" t="inlineStr"><is><t>03/15/2025 2:30 PM</t></is></c></row>
                <row r="4"><c r="A4" t="inlineStr"><is><t>MarMorning</t></is></c><c r="B4" t="inlineStr"><is><t>15.03.2025 09:30</t></is></c></row>
                <row r="5"><c r="A5" t="inlineStr"><is><t>MarEarly</t></is></c><c r="B5" t="inlineStr"><is><t>10.03.2025 23:59</t></is></c></row>
              </sheetData>
              <autoFilter ref="A1:B5"/>
            </worksheet>""".trimIndent()

        val dtXlsx = buildXlsxFile(baseWorkbook(listOf("Events")) + mapOf("xl/worksheets/sheet1.xml" to dtXml))
        val dtPfd = ParcelFileDescriptor.open(dtXlsx, ParcelFileDescriptor.MODE_READ_ONLY)
        OoxmlSpreadsheetSession(dtPfd).use { session ->
            assertTrue(session.applySheetFilterCommand(buildSortColumnCommand(1, true)))
            val sorted = session.getPageText(0)
            val iEarly = sorted.indexOf("MarEarly")
            val iMorn = sorted.indexOf("MarMorning")
            val iAft = sorted.indexOf("MarAfternoon")
            val iApr = sorted.indexOf("AprMorning")
            assertTrue("Timestamps must sort chronologically:\n$sorted", iEarly in 0 until iMorn && iMorn < iAft && iAft < iApr)

            assertTrue(
                session.applySheetFilterCommand(
                    buildSetColumnCustomFilterCommand(1, true, listOf(SpreadsheetCustomCriterionUi("greaterThanOrEqual", "15.03.2025 10:00")))
                )
            )
            val filtered = session.getPageText(0)
            assertEquals(2, parseSheetFilterStateJson(session.getSheetFilterStateJson())!!.visibleRows)
            assertTrue(filtered.contains("MarAfternoon"))
            assertTrue(filtered.contains("AprMorning"))
            assertFalse(filtered.contains("MarMorning"))
            assertFalse(filtered.contains("MarEarly"))
        }

        // 2. BIFF8 compressed UTF-16 (fHighByte=0, ISO-8859-1) "Café" in both cells & AUTOFILTER
        val wb = ByteArrayOutputStream()
        writeBiff8Record(wb, 0x0809, ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putShort(0x0600).putShort(0x0005).array())
        run {
            val nm = "Café".toByteArray(StandardCharsets.ISO_8859_1)
            val p = ByteBuffer.allocate(8 + nm.size).order(ByteOrder.LITTLE_ENDIAN)
            p.putInt(0); p.putShort(0); p.put(nm.size.toByte()); p.put(0); p.put(nm)
            writeBiff8Record(wb, 0x0085, p.array())
        }
        writeBiff8Record(wb, 0x000A, ByteArray(0))
        writeBiff8Record(wb, 0x0809, ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putShort(0x0600).putShort(0x0010).array())
        fun writeBiffLabelLatin1(row: Int, col: Int, s: String) {
            val b = s.toByteArray(StandardCharsets.ISO_8859_1)
            val p = ByteBuffer.allocate(9 + b.size).order(ByteOrder.LITTLE_ENDIAN)
            p.putShort(row.toShort()); p.putShort(col.toShort()); p.putShort(0)
            p.putShort(s.length.toShort()); p.put(0); p.put(b)
            writeBiff8Record(wb, 0x0204, p.array())
        }
        writeBiffLabelLatin1(0, 0, "Place"); writeBiffLabelLatin1(0, 1, "City")
        writeBiffLabelLatin1(1, 0, "Café"); writeBiffLabelLatin1(1, 1, "München")
        writeBiffLabelLatin1(2, 0, "Bistro"); writeBiffLabelLatin1(2, 1, "Berlin")
        writeBiff8Record(wb, 0x009D, ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(2).array())
        run {
            val str = "Café".toByteArray(StandardCharsets.ISO_8859_1)
            val p = ByteBuffer.allocate(24 + 1 + str.size).order(ByteOrder.LITTLE_ENDIAN)
            p.putShort(0); p.putShort(0x0004)
            p.put(0x06); p.put(0x02); p.putInt(0); p.put(str.size.toByte()); p.put(1); p.putShort(0)
            p.put(ByteArray(10))
            p.put(0); p.put(str)
            writeBiff8Record(wb, 0x009E, p.array())
        }
        writeBiff8Record(wb, 0x000A, ByteArray(0))
        val xlsFile = wrapWorkbookInOle2Cfb(wb.toByteArray())
        val xlsPfd = ParcelFileDescriptor.open(xlsFile, ParcelFileDescriptor.MODE_READ_ONLY)
        Biff8XlsSession(xlsPfd).use { session ->
            assertEquals("Café", session.getSheetNames().first())
            assertEquals(1, parseSheetFilterStateJson(session.getSheetFilterStateJson())!!.visibleRows)
            val txt = session.getPageText(0)
            assertTrue("ISO-8859-1 Café & München must decode and match cleanly:\n$txt", txt.contains("Café") && txt.contains("München"))
            assertFalse(txt.contains("Bistro"))
        }

        // 3. ODS <table:filter-or> on one column where custom (> 100) precedes <table:filter-set-item value="10"/>
        val odsXml = """<?xml version="1.0" encoding="UTF-8"?>
<office:document-content xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0"
  xmlns:table="urn:oasis:names:tc:opendocument:xmlns:table:1.0"
  xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0">
  <office:body>
    <office:spreadsheet>
      <table:table table:name="OrSet">
        <table:table-column table:number-columns-repeated="2"/>
        <table:table-row><table:table-cell office:value-type="string"><text:p>Val</text:p></table:table-cell><table:table-cell office:value-type="string"><text:p>Tag</text:p></table:table-cell></table:table-row>
        <table:table-row><table:table-cell office:value-type="float" office:value="10"><text:p>10</text:p></table:table-cell><table:table-cell office:value-type="string"><text:p>Hit10</text:p></table:table-cell></table:table-row>
        <table:table-row><table:table-cell office:value-type="float" office:value="50"><text:p>50</text:p></table:table-cell><table:table-cell office:value-type="string"><text:p>Miss50</text:p></table:table-cell></table:table-row>
        <table:table-row><table:table-cell office:value-type="float" office:value="200"><text:p>200</text:p></table:table-cell><table:table-cell office:value-type="string"><text:p>Hit200</text:p></table:table-cell></table:table-row>
      </table:table>
      <table:database-ranges>
        <table:database-range table:name="__Anonymous_Sheet_DB__0" table:target-range-address="OrSet.A1:OrSet.B4" table:display-filter-buttons="true">
          <table:filter>
            <table:filter-or>
              <table:filter-condition table:field-number="0" table:operator="&gt;" table:value="100"/>
              <table:filter-condition table:field-number="0" table:operator="=" table:value="">
                <table:filter-set-item table:value="10"/>
              </table:filter-condition>
            </table:filter-or>
          </table:filter>
        </table:database-range>
      </table:database-ranges>
    </office:spreadsheet>
  </office:body>
</office:document-content>"""
        val odsFile = buildBinaryZipFile(mapOf("content.xml" to odsXml.toByteArray(StandardCharsets.UTF_8)), ".ods")
        val odsPfd = ParcelFileDescriptor.open(odsFile, ParcelFileDescriptor.MODE_READ_ONLY)
        OdsSpreadsheetSession(odsPfd).use { session ->
            assertEquals(2, parseSheetFilterStateJson(session.getSheetFilterStateJson())!!.visibleRows)
            val txt = session.getPageText(0)
            assertTrue("Hit10 must pass set-item branch:\n$txt", txt.contains("Hit10"))
            assertTrue("Hit200 must pass > 100 branch (not dropped!):\n$txt", txt.contains("Hit200"))
            assertFalse("Miss50 must be filtered out:\n$txt", txt.contains("Miss50"))
        }
    }

    @Test
    fun sparseRawNumericOverridesFixAmbiguousCommaRoundedDatesAndPercentages() {
        // 1. Sparsity check: ordinary numbers take 0 map entries; ambiguous/rounded/date values are stored
        val sparse = HashMap<Long, Double>()
        me.hlebkukleuski.fullfilestudio.core.document.SpreadsheetGridSession.putSparseNumericOverride(sparse, 1L, "100", 100.0)
        me.hlebkukleuski.fullfilestudio.core.document.SpreadsheetGridSession.putSparseNumericOverride(sparse, 2L, "\$1,500.00", 1500.0)
        me.hlebkukleuski.fullfilestudio.core.document.SpreadsheetGridSession.putSparseNumericOverride(sparse, 3L, "50%", 0.5)
        assertEquals("Ordinary matching display numbers must use 0 override entries", 0, sparse.size)
        me.hlebkukleuski.fullfilestudio.core.document.SpreadsheetGridSession.putSparseNumericOverride(sparse, 4L, "1,500", 1.5)
        me.hlebkukleuski.fullfilestudio.core.document.SpreadsheetGridSession.putSparseNumericOverride(sparse, 5L, "15 Mar 2025", 45731.0)
        me.hlebkukleuski.fullfilestudio.core.document.SpreadsheetGridSession.putSparseNumericOverride(sparse, 6L, "1.5", 1.49)
        assertEquals(3, sparse.size)

        // 2. ODS ambiguous European 3-decimal "1,500" with raw office:value="1.5" vs "$200" (raw 200)
        val odsXml = """<?xml version="1.0" encoding="UTF-8"?>
<office:document-content xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0"
  xmlns:table="urn:oasis:names:tc:opendocument:xmlns:table:1.0"
  xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0">
  <office:body>
    <office:spreadsheet>
      <table:table table:name="Precision">
        <table:table-column table:number-columns-repeated="2"/>
        <table:table-row><table:table-cell office:value-type="string"><text:p>Name</text:p></table:table-cell><table:table-cell office:value-type="string"><text:p>Weight</text:p></table:table-cell></table:table-row>
        <table:table-row><table:table-cell office:value-type="string"><text:p>Heavy</text:p></table:table-cell><table:table-cell office:value-type="float" office:value="200"><text:p>200</text:p></table:table-cell></table:table-row>
        <table:table-row><table:table-cell office:value-type="string"><text:p>LightEuDecimal</text:p></table:table-cell><table:table-cell office:value-type="float" office:value="1.5"><text:p>1,500</text:p></table:table-cell></table:table-row>
      </table:table>
      <table:database-ranges>
        <table:database-range table:name="__Anonymous_Sheet_DB__0" table:target-range-address="Precision.A1:Precision.B3" table:display-filter-buttons="true"/>
      </table:database-ranges>
    </office:spreadsheet>
  </office:body>
</office:document-content>"""
        val odsFile = buildBinaryZipFile(mapOf("content.xml" to odsXml.toByteArray(StandardCharsets.UTF_8)), ".ods")
        OdsSpreadsheetSession(ParcelFileDescriptor.open(odsFile, ParcelFileDescriptor.MODE_READ_ONLY)).use { session ->
            assertTrue(session.applySheetFilterCommand(buildSortColumnCommand(1, true)))
            val sorted = session.getPageText(0)
            assertTrue(
                "Raw 1.5 displayed as '1,500' must sort BEFORE 200:\n$sorted",
                sorted.indexOf("LightEuDecimal") in 0 until sorted.indexOf("Heavy")
            )
            assertTrue(session.applySheetFilterCommand(buildSetColumnCustomFilterCommand(1, true, listOf(SpreadsheetCustomCriterionUi("greaterThan", "10")))))
            assertEquals(1, parseSheetFilterStateJson(session.getSheetFilterStateJson())!!.visibleRows)
            assertTrue(session.getPageText(0).contains("Heavy"))
            assertFalse("Raw 1.5 displayed as '1,500' must NOT pass > 10", session.getPageText(0).contains("LightEuDecimal"))
        }

        // 3. XLSX rounded values (1.49 vs 1.51 both formatted "1.5"), localized date names (dd mmm yyyy), and percentages
        val stylesXml = """<?xml version="1.0" encoding="UTF-8"?>
            <styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <numFmts count="3">
                <numFmt numFmtId="164" formatCode="0.0"/>
                <numFmt numFmtId="165" formatCode="dd mmm yyyy"/>
                <numFmt numFmtId="166" formatCode="0%"/>
              </numFmts>
              <cellXfs count="4">
                <xf numFmtId="0"/>
                <xf numFmtId="164" applyNumberFormat="1"/>
                <xf numFmtId="165" applyNumberFormat="1"/>
                <xf numFmtId="166" applyNumberFormat="1"/>
              </cellXfs>
            </styleSheet>""".trimIndent()
        val sheetXml = """<?xml version="1.0" encoding="UTF-8"?>
            <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <sheetData>
                <row r="1">
                  <c r="A1" t="inlineStr"><is><t>Tag</t></is></c>
                  <c r="B1" t="inlineStr"><is><t>Rounded</t></is></c>
                  <c r="C1" t="inlineStr"><is><t>DateLabel</t></is></c>
                  <c r="D1" t="inlineStr"><is><t>Share</t></is></c>
                </row>
                <row r="2"><c r="A2" t="inlineStr"><is><t>Row151Apr</t></is></c><c r="B2" s="1"><v>1.51</v></c><c r="C2" s="2"><v>45749</v></c><c r="D2" s="3"><v>0.15</v></c></row>
                <row r="3"><c r="A3" t="inlineStr"><is><t>Row149Mar15</t></is></c><c r="B3" s="1"><v>1.49</v></c><c r="C3" s="2"><v>45731</v></c><c r="D3" s="3"><v>0.5</v></c></row>
                <row r="4"><c r="A4" t="inlineStr"><is><t>Row150Mar10</t></is></c><c r="B4" s="1"><v>1.5</v></c><c r="C4" s="2"><v>45726</v></c><c r="D4" s="3"><v>1.2</v></c></row>
              </sheetData>
              <autoFilter ref="A1:D4"/>
            </worksheet>""".trimIndent()
        val xlsx = buildXlsxFile(baseWorkbook(listOf("Exact")) + mapOf("xl/styles.xml" to stylesXml, "xl/worksheets/sheet1.xml" to sheetXml))
        OoxmlSpreadsheetSession(ParcelFileDescriptor.open(xlsx, ParcelFileDescriptor.MODE_READ_ONLY)).use { session ->
            // Rounded sort: 1.49 < 1.50 < 1.51 despite all displaying "1.5"
            assertTrue(session.applySheetFilterCommand(buildSortColumnCommand(1, true)))
            val roundedSorted = session.getPageText(0)
            val i149 = roundedSorted.indexOf("Row149Mar15")
            val i150 = roundedSorted.indexOf("Row150Mar10")
            val i151 = roundedSorted.indexOf("Row151Apr")
            assertTrue("Rounded values must sort by raw Double 1.49 < 1.50 < 1.51:\n$roundedSorted", i149 in 0 until i150 && i150 < i151)

            // Rounded custom filter: > 1.50 keeps ONLY Row151Apr (1.51)
            assertTrue(session.applySheetFilterCommand(buildSetColumnCustomFilterCommand(1, true, listOf(SpreadsheetCustomCriterionUi("greaterThan", "1.50")))))
            assertEquals(1, parseSheetFilterStateJson(session.getSheetFilterStateJson())!!.visibleRows)
            assertTrue(session.getPageText(0).contains("Row151Apr"))

            // Localized date sort & filter > "2025-03-12"
            assertTrue(session.applySheetFilterCommand(buildClearAllFiltersCommand()))
            assertTrue(session.applySheetFilterCommand(buildSortColumnCommand(2, true)))
            val dateSorted = session.getPageText(0)
            val iMar10 = dateSorted.indexOf("Row150Mar10")
            val iMar15 = dateSorted.indexOf("Row149Mar15")
            val iApr02 = dateSorted.indexOf("Row151Apr")
            assertTrue("Localized dates (dd mmm yyyy) must sort chronologically:\n$dateSorted", iMar10 in 0 until iMar15 && iMar15 < iApr02)

            assertTrue(session.applySheetFilterCommand(buildSetColumnCustomFilterCommand(2, true, listOf(SpreadsheetCustomCriterionUi("greaterThan", "2025-03-12")))))
            val dateFiltered = session.getPageText(0)
            assertEquals(2, parseSheetFilterStateJson(session.getSheetFilterStateJson())!!.visibleRows)
            assertTrue(dateFiltered.contains("Row149Mar15"))
            assertTrue(dateFiltered.contains("Row151Apr"))
            assertFalse(dateFiltered.contains("Row150Mar10"))

            // Percentage custom filter: both "40%" and raw "0.4" keep 50% and 120%, excluding 15%
            assertTrue(session.applySheetFilterCommand(buildClearAllFiltersCommand()))
            for (threshold in listOf("40%", "0.4")) {
                assertTrue(session.applySheetFilterCommand(buildSetColumnCustomFilterCommand(3, true, listOf(SpreadsheetCustomCriterionUi("greaterThan", threshold)))))
                val pctTxt = session.getPageText(0)
                assertEquals("Threshold $threshold must keep 50% & 120%", 2, parseSheetFilterStateJson(session.getSheetFilterStateJson())!!.visibleRows)
                assertTrue(pctTxt.contains("Row149Mar15"))
                assertTrue(pctTxt.contains("Row150Mar10"))
                assertFalse(pctTxt.contains("Row151Apr"))
            }
        }
    }

    @Test
    fun mixedTypeColumnTimSortStressNeverViolatesTransitivity() {
        val stylesXml = """<?xml version="1.0" encoding="UTF-8"?>
            <styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <numFmts count="1">
                <numFmt numFmtId="164" formatCode="dd mmm yyyy"/>
              </numFmts>
              <cellXfs count="2">
                <xf numFmtId="0"/>
                <xf numFmtId="164" applyNumberFormat="1"/>
              </cellXfs>
            </styleSheet>""".trimIndent()
        val rowsSb = StringBuilder()
        rowsSb.append("""<row r="1"><c r="A1" t="inlineStr"><is><t>Tag</t></is></c><c r="B1" t="inlineStr"><is><t>Mixed</t></is></c></row>""")
        // 120 adversarial rows cycling numbers ("20", "100"), strings ("19abc", "20x", "100beta"), dates, and blanks
        for (i in 0 until 120) {
            val r = i + 2
            val tag = "R%03d".format(i)
            val cellXml = when (i % 8) {
                0 -> """<c r="B$r"><v>${20 + (i % 17)}</v></c>"""
                1 -> """<c r="B$r"><v>${100 + (i % 23)}</v></c>"""
                2 -> """<c r="B$r" t="inlineStr"><is><t>19abc_$i</t></is></c>"""
                3 -> """<c r="B$r" s="1"><v>${45720 + (i % 15)}</v></c>"""
                4 -> """<c r="B$r" t="inlineStr"><is><t></t></is></c>"""
                5 -> """<c r="B$r" t="inlineStr"><is><t>20x_$i</t></is></c>"""
                6 -> """<c r="B$r" t="inlineStr"><is><t>2025-03-${"%02d".format(1 + (i % 20))}</t></is></c>"""
                else -> """<c r="B$r" t="inlineStr"><is><t>100beta_$i</t></is></c>"""
            }
            rowsSb.append("""<row r="$r"><c r="A$r" t="inlineStr"><is><t>$tag</t></is></c>$cellXml</row>""")
        }
        val sheetXml = """<?xml version="1.0" encoding="UTF-8"?>
            <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <sheetData>$rowsSb</sheetData>
              <autoFilter ref="A1:B121"/>
            </worksheet>""".trimIndent()
        val xlsx = buildXlsxFile(baseWorkbook(listOf("MixedStress")) + mapOf("xl/styles.xml" to stylesXml, "xl/worksheets/sheet1.xml" to sheetXml))
        OoxmlSpreadsheetSession(ParcelFileDescriptor.open(xlsx, ParcelFileDescriptor.MODE_READ_ONLY)).use { session ->
            // 1. Filter dialog unique values sort must NOT throw TimSort IllegalArgumentException
            val colValues = parseSheetFilterColumnValuesJson(session.getSheetFilterColumnValuesJson(1))!!
            assertTrue("Must return unique mixed items cleanly", colValues.items.size > 50)
            assertEquals("Blank bucket must sort strictly last in filter dialog", "", colValues.items.last().value)

            // 2. Sort ascending: Numbers < Dates < Text < Blanks
            assertTrue(session.applySheetFilterCommand(buildSortColumnCommand(1, true)))
            val ascLines = session.getPageText(0).lines().drop(1).filter { it.isNotBlank() }
            assertEquals(120, ascLines.size)
            val ascVals = ascLines.map { it.substringAfter('\t', "") }
            assertEquals("First row ascending must be smallest number", "20", ascVals.first())
            assertTrue("Last 15 rows ascending must all be blanks", ascVals.takeLast(15).all { it.isEmpty() })
            val firstDateIdx = ascVals.indexOfFirst { it.contains("2025") }
            val firstTextIdx = ascVals.indexOfFirst { it.startsWith("100beta_") || it.startsWith("19abc_") || it.startsWith("20x_") }
            val firstBlankIdx = ascVals.indexOfFirst { it.isEmpty() }
            assertTrue(
                "Strict asc rank order Numbers < Dates < Text < Blanks violated: date=$firstDateIdx text=$firstTextIdx blank=$firstBlankIdx",
                firstDateIdx in 1 until firstTextIdx && firstTextIdx < firstBlankIdx
            )

            // 3. Sort descending: Text > Dates > Numbers, and Blanks MUST STILL be strictly last
            assertTrue(session.applySheetFilterCommand(buildSortColumnCommand(1, false)))
            val descLines = session.getPageText(0).lines().drop(1).filter { it.isNotBlank() }
            assertEquals(120, descLines.size)
            val descVals = descLines.map { it.substringAfter('\t', "") }
            assertTrue("First row descending must be Text (20x_*)", descVals.first().startsWith("20x_"))
            assertTrue("Last 15 rows descending must STILL all be blanks", descVals.takeLast(15).all { it.isEmpty() })
            val descFirstDateIdx = descVals.indexOfFirst { it.contains("2025") }
            val descFirstNumIdx = descVals.indexOfFirst { it.toDoubleOrNull() != null }
            val descFirstBlankIdx = descVals.indexOfFirst { it.isEmpty() }
            assertTrue(
                "Strict desc rank order Text > Dates > Numbers > Blanks violated: date=$descFirstDateIdx num=$descFirstNumIdx blank=$descFirstBlankIdx",
                descFirstDateIdx in 1 until descFirstNumIdx && descFirstNumIdx < descFirstBlankIdx
            )
        }
    }

    @Test
    fun customNumericSuffixDurationAndMac1904EpochZeroDateWorkAccurately() {
        // 1. Custom numeric suffix ("150 kg") & pure duration ("[h]:mm:ss" = "36:00:00") must NOT match date filter < 1950-01-01
        val styles1900 = """<?xml version="1.0" encoding="UTF-8"?>
            <styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <numFmts count="3">
                <numFmt numFmtId="164" formatCode="0&quot; kg&quot;"/>
                <numFmt numFmtId="165" formatCode="[h]:mm:ss"/>
                <numFmt numFmtId="166" formatCode="dd mmm yyyy"/>
              </numFmts>
              <cellXfs count="4">
                <xf numFmtId="0"/>
                <xf numFmtId="164" applyNumberFormat="1"/>
                <xf numFmtId="165" applyNumberFormat="1"/>
                <xf numFmtId="166" applyNumberFormat="1"/>
              </cellXfs>
            </styleSheet>""".trimIndent()
        val sheet1900 = """<?xml version="1.0" encoding="UTF-8"?>
            <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <sheetData>
                <row r="1"><c r="A1" t="inlineStr"><is><t>Tag</t></is></c><c r="B1" t="inlineStr"><is><t>Metric</t></is></c></row>
                <row r="2"><c r="A2" t="inlineStr"><is><t>Num200</t></is></c><c r="B2"><v>200</v></c></row>
                <row r="3"><c r="A3" t="inlineStr"><is><t>Weight150Kg</t></is></c><c r="B3" s="1"><v>150</v></c></row>
                <row r="4"><c r="A4" t="inlineStr"><is><t>Num100</t></is></c><c r="B4"><v>100</v></c></row>
                <row r="5"><c r="A5" t="inlineStr"><is><t>Dur36h</t></is></c><c r="B5" s="2"><v>1.5</v></c></row>
                <row r="6"><c r="A6" t="inlineStr"><is><t>RealDate1940</t></is></c><c r="B6" s="3"><v>14685</v></c></row>
              </sheetData>
              <autoFilter ref="A1:B6"/>
            </worksheet>""".trimIndent()
        val xlsx1900 = buildXlsxFile(baseWorkbook(listOf("Units")) + mapOf("xl/styles.xml" to styles1900, "xl/worksheets/sheet1.xml" to sheet1900))
        OoxmlSpreadsheetSession(ParcelFileDescriptor.open(xlsx1900, ParcelFileDescriptor.MODE_READ_ONLY)).use { session ->
            // Date filter < 1950-01-01 must ONLY match RealDate1940 (NOT "150 kg" and NOT "36:00:00"!)
            assertTrue(session.applySheetFilterCommand(buildSetColumnCustomFilterCommand(1, true, listOf(SpreadsheetCustomCriterionUi("lessThan", "1950-01-01")))))
            assertEquals(1, parseSheetFilterStateJson(session.getSheetFilterStateJson())!!.visibleRows)
            val dateTxt = session.getPageText(0)
            assertTrue(dateTxt.contains("RealDate1940"))
            assertFalse("150 kg must NOT be misclassified as 1900 date:\n$dateTxt", dateTxt.contains("Weight150Kg"))
            assertFalse("36:00:00 duration must NOT be misclassified as 1900 date:\n$dateTxt", dateTxt.contains("Dur36h"))

            // Numeric sort places 1.5 (36:00:00) < 100 < 150 kg < 200 before the calendar date
            assertTrue(session.applySheetFilterCommand(buildClearAllFiltersCommand()))
            assertTrue(session.applySheetFilterCommand(buildSortColumnCommand(1, true)))
            val sorted = session.getPageText(0)
            val iDur = sorted.indexOf("Dur36h")
            val i100 = sorted.indexOf("Num100")
            val i150 = sorted.indexOf("Weight150Kg")
            val i200 = sorted.indexOf("Num200")
            val iDate = sorted.indexOf("RealDate1940")
            assertTrue("Expected numeric order Dur36h < 100 < 150 kg < 200 < Date:\n$sorted", iDur in 0 until i100 && i100 < i150 && i150 < i200 && i200 < iDate)

            // Numeric filter > 120 matches 150 kg, 200, and RealDate1940 (serial 14685) while excluding 100 and 1.5
            assertTrue(session.applySheetFilterCommand(buildSetColumnCustomFilterCommand(1, true, listOf(SpreadsheetCustomCriterionUi("greaterThan", "120")))))
            val gtTxt = session.getPageText(0)
            assertTrue("150 kg must match > 120:\n$gtTxt", gtTxt.contains("Weight150Kg"))
            assertTrue(gtTxt.contains("Num200"))
            assertFalse(gtTxt.contains("Num100"))
            assertFalse(gtTxt.contains("Dur36h"))
        }

        // 2. Mac 1904 epoch serial 0.0 == 1904-01-01
        val wb1904 = """<?xml version="1.0" encoding="UTF-8"?>
            <workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"
                      xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
              <workbookPr date1904="1"/>
              <sheets><sheet name="MacDates" sheetId="1" r:id="rId1"/></sheets>
            </workbook>""".trimIndent()
        val sheet1904 = """<?xml version="1.0" encoding="UTF-8"?>
            <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <sheetData>
                <row r="1"><c r="A1" t="inlineStr"><is><t>Tag</t></is></c><c r="B1" t="inlineStr"><is><t>Date</t></is></c></row>
                <row r="2"><c r="A2" t="inlineStr"><is><t>Jan11</t></is></c><c r="B2" s="3"><v>10</v></c></row>
                <row r="3"><c r="A3" t="inlineStr"><is><t>EpochZero</t></is></c><c r="B3" s="3"><v>0</v></c></row>
              </sheetData>
              <autoFilter ref="A1:B3"/>
            </worksheet>""".trimIndent()
        val xlsx1904 = buildXlsxFile(
            baseWorkbook(listOf("MacDates")) + mapOf(
                "xl/workbook.xml" to wb1904,
                "xl/styles.xml" to styles1900,
                "xl/worksheets/sheet1.xml" to sheet1904
            )
        )
        OoxmlSpreadsheetSession(ParcelFileDescriptor.open(xlsx1904, ParcelFileDescriptor.MODE_READ_ONLY)).use { session ->
            assertTrue(session.applySheetFilterCommand(buildSortColumnCommand(1, true)))
            val sorted1904 = session.getPageText(0)
            assertTrue(
                "Mac 1904 serial 0.0 (01 Jan 1904) must sort before serial 10:\n$sorted1904",
                sorted1904.indexOf("EpochZero") in 0 until sorted1904.indexOf("Jan11")
            )
            assertTrue(session.applySheetFilterCommand(buildSetColumnCustomFilterCommand(1, true, listOf(SpreadsheetCustomCriterionUi("equal", "1904-01-01")))))
            assertEquals(1, parseSheetFilterStateJson(session.getSheetFilterStateJson())!!.visibleRows)
            val eqTxt = session.getPageText(0)
            assertTrue("Mac 1904 serial 0.0 must match equal 1904-01-01:\n$eqTxt", eqTxt.contains("EpochZero"))
            assertFalse(eqTxt.contains("Jan11"))
        }
    }

    @Test
    fun singlePassXlsxManualFilterAndConditionalFormatNumFmtSyncWorkCleanly() {
        // 1. Plain XLSX (NO saved <autoFilter>, NO formulas, NO CF): first-pass numericOverrides must still power manual sort
        val plainStyles = """<?xml version="1.0" encoding="UTF-8"?>
            <styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <numFmts count="1"><numFmt numFmtId="164" formatCode="0.0"/></numFmts>
              <cellXfs count="2"><xf numFmtId="0"/><xf numFmtId="164" applyNumberFormat="1"/></cellXfs>
            </styleSheet>""".trimIndent()
        val plainSheet = """<?xml version="1.0" encoding="UTF-8"?>
            <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <sheetData>
                <row r="1"><c r="A1" t="inlineStr"><is><t>Item</t></is></c><c r="B1" t="inlineStr"><is><t>Val</t></is></c></row>
                <row r="2"><c r="A2" t="inlineStr"><is><t>Higher151</t></is></c><c r="B2" s="1"><v>1.51</v></c></row>
                <row r="3"><c r="A3" t="inlineStr"><is><t>Lower149</t></is></c><c r="B3" s="1"><v>1.49</v></c></row>
              </sheetData>
            </worksheet>""".trimIndent()
        val plainXlsx = buildXlsxFile(baseWorkbook(listOf("Plain")) + mapOf("xl/styles.xml" to plainStyles, "xl/worksheets/sheet1.xml" to plainSheet))
        OoxmlSpreadsheetSession(ParcelFileDescriptor.open(plainXlsx, ParcelFileDescriptor.MODE_READ_ONLY)).use { session ->
            assertFalse(parseSheetFilterStateJson(session.getSheetFilterStateJson())!!.hasFilter)
            assertTrue(session.applySheetFilterCommand(buildToggleAutoFilterCommand()))
            assertTrue(session.applySheetFilterCommand(buildSortColumnCommand(1, true)))
            val sorted = session.getPageText(0)
            assertTrue(
                "Single-pass XLSX must preserve raw 1.49 < 1.51 without saved autoFilter:\n$sorted",
                sorted.indexOf("Lower149") in 0 until sorted.indexOf("Higher151")
            )
        }

        // 2. Conditional format changing display text ("100" -> "100 pts") must sync numericOverrides & DATE flag
        val cfStyles = """<?xml version="1.0" encoding="UTF-8"?>
            <styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <cellXfs count="1"><xf numFmtId="0"/></cellXfs>
              <dxfs count="1">
                <dxf><numFmt numFmtId="165" formatCode="0&quot; pts&quot;"/></dxf>
              </dxfs>
            </styleSheet>""".trimIndent()
        val cfSheet = """<?xml version="1.0" encoding="UTF-8"?>
            <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <sheetData>
                <row r="1"><c r="A1" t="inlineStr"><is><t>Name</t></is></c><c r="B1" t="inlineStr"><is><t>Score</t></is></c></row>
                <row r="2"><c r="A2" t="inlineStr"><is><t>Mid</t></is></c><c r="B2"><v>100</v></c></row>
                <row r="3"><c r="A3" t="inlineStr"><is><t>Low</t></is></c><c r="B3"><v>20</v></c></row>
                <row r="4"><c r="A4" t="inlineStr"><is><t>High</t></is></c><c r="B4"><v>150</v></c></row>
              </sheetData>
              <conditionalFormatting sqref="B2:B4">
                <cfRule type="cellIs" dxfId="0" priority="1" operator="greaterThan"><formula>50</formula></cfRule>
              </conditionalFormatting>
              <autoFilter ref="A1:B4"/>
            </worksheet>""".trimIndent()
        val cfXlsx = buildXlsxFile(baseWorkbook(listOf("CfSync")) + mapOf("xl/styles.xml" to cfStyles, "xl/worksheets/sheet1.xml" to cfSheet))
        OoxmlSpreadsheetSession(ParcelFileDescriptor.open(cfXlsx, ParcelFileDescriptor.MODE_READ_ONLY)).use { session ->
            // Verify conditional format actually overrode display text in getPageText, getCellText, getSelectedRangeText, and search
            val initialTxt = session.getPageText(0)
            assertTrue("CF numFmt must format 100 as '100 pts':\n$initialTxt", initialTxt.contains("100 pts"))
            assertTrue("CF numFmt must format 150 as '150 pts':\n$initialTxt", initialTxt.contains("150 pts"))
            assertEquals("100 pts", session.getCellText(1, 1))
            assertEquals("Mid\t100 pts", session.getSelectedRangeText(1, 0, 1, 1))
            assertTrue("search() must find conditionally formatted '100 pts'", session.search("100 pts", 0) >= 0L)

            // Numeric sort must still keep Low (20) < Mid (100 pts) < High (150 pts)
            assertTrue(session.applySheetFilterCommand(buildSortColumnCommand(1, true)))
            val sorted = session.getPageText(0)
            val iLow = sorted.indexOf("Low")
            val iMid = sorted.indexOf("Mid")
            val iHigh = sorted.indexOf("High")
            assertTrue("CF-formatted scores must sort numerically Low < Mid < High:\n$sorted", iLow in 0 until iMid && iMid < iHigh)

            // Numeric custom filter > 80 must keep Mid (100 pts) and High (150 pts)
            assertTrue(session.applySheetFilterCommand(buildSetColumnCustomFilterCommand(1, true, listOf(SpreadsheetCustomCriterionUi("greaterThan", "80")))))
            assertEquals(2, parseSheetFilterStateJson(session.getSheetFilterStateJson())!!.visibleRows)
            val gtTxt = session.getPageText(0)
            assertTrue(gtTxt.contains("Mid") && gtTxt.contains("High"))
            assertFalse(gtTxt.contains("Low"))

            // Date filter < 1950-01-01 must match 0 rows ("100 pts" is NOT a date!)
            assertTrue(session.applySheetFilterCommand(buildSetColumnCustomFilterCommand(1, true, listOf(SpreadsheetCustomCriterionUi("lessThan", "1950-01-01")))))
            assertEquals(0, parseSheetFilterStateJson(session.getSheetFilterStateJson())!!.visibleRows)
        }
    }

    @Test
    fun sortingAndClearingSortOnlyColumnPreserveExternalHiddenRows() {
        val sheetXml = """<?xml version="1.0" encoding="UTF-8"?>
            <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <sheetData>
                <row r="1"><c r="A1" t="inlineStr"><is><t>Status</t></is></c><c r="B1" t="inlineStr"><is><t>Score</t></is></c></row>
                <row r="2"><c r="A2" t="inlineStr"><is><t>VisHigh</t></is></c><c r="B2"><v>90</v></c></row>
                <row r="3" hidden="1"><c r="A3" t="inlineStr"><is><t>HiddenMid</t></is></c><c r="B3"><v>50</v></c></row>
                <row r="4"><c r="A4" t="inlineStr"><is><t>VisLow</t></is></c><c r="B4"><v>10</v></c></row>
                <row r="5" hidden="1"><c r="A5" t="inlineStr"><is><t>HiddenTop</t></is></c><c r="B5"><v>999</v></c></row>
              </sheetData>
              <autoFilter ref="A1:B5">
                <filterColumn colId="0"><colorFilter dxfId="0"/></filterColumn>
              </autoFilter>
            </worksheet>""".trimIndent()
        val xlsx = buildXlsxFile(baseWorkbook(listOf("ColorExt")) + mapOf("xl/worksheets/sheet1.xml" to sheetXml))
        OoxmlSpreadsheetSession(ParcelFileDescriptor.open(xlsx, ParcelFileDescriptor.MODE_READ_ONLY)).use { session ->
            val st0 = parseSheetFilterStateJson(session.getSheetFilterStateJson())!!
            assertEquals(setOf(0), st0.activeCols)
            assertEquals(2, st0.visibleRows)

            // 1. Sort asc on col 1 MUST keep hidden rows hidden while reordering VisLow before VisHigh
            assertTrue(session.applySheetFilterCommand(buildSortColumnCommand(1, true)))
            assertEquals(2, parseSheetFilterStateJson(session.getSheetFilterStateJson())!!.visibleRows)
            val ascTxt = session.getPageText(0)
            assertTrue("VisLow must sort before VisHigh:\n$ascTxt", ascTxt.indexOf("VisLow") in 0 until ascTxt.indexOf("VisHigh"))
            assertFalse("Hidden rows must NOT reappear on sort:\n$ascTxt", ascTxt.contains("HiddenMid") || ascTxt.contains("HiddenTop"))

            // 2. Clearing sort-only col 1 via clearColumn MUST still preserve col 0's external hidden rows
            assertTrue(session.applySheetFilterCommand(buildClearColumnFilterCommand(1)))
            val stAfterClearSort = parseSheetFilterStateJson(session.getSheetFilterStateJson())!!
            assertEquals(-1, stAfterClearSort.sortCol)
            assertEquals(setOf(0), stAfterClearSort.activeCols)
            assertEquals(2, stAfterClearSort.visibleRows)
            val afterSortClearTxt = session.getPageText(0)
            assertFalse("Hidden rows must stay hidden after clearing sort-only col:\n$afterSortClearTxt", afterSortClearTxt.contains("HiddenMid") || afterSortClearTxt.contains("HiddenTop"))

            // 3. Clearing the actual external filter column (col 0) reveals all 4 rows
            assertTrue(session.applySheetFilterCommand(buildClearColumnFilterCommand(0)))
            assertEquals(4, parseSheetFilterStateJson(session.getSheetFilterStateJson())!!.visibleRows)
        }
    }

    @Test
    fun wideAutoFilterA1ToXfdStaysUnderBinderBudgetAndPreservesExtraHeaders() {
        val deepFilterRef = me.hlebkukleuski.fullfilestudio.core.engine.grid.SpreadsheetCoordinateUtils.columnIndexToExcelLetters(5000)
        val deepSortRef = me.hlebkukleuski.fullfilestudio.core.engine.grid.SpreadsheetCoordinateUtils.columnIndexToExcelLetters(6000)
        val fallbackLetters = me.hlebkukleuski.fullfilestudio.core.engine.grid.SpreadsheetCoordinateUtils.columnIndexToExcelLetters(7000)
        val sheetXml = """<?xml version="1.0" encoding="UTF-8"?>
            <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <sheetData>
                <row r="1">
                  <c r="A1" t="inlineStr"><is><t>Name</t></is></c>
                  <c r="${deepFilterRef}1" t="inlineStr"><is><t>DeepMetric</t></is></c>
                  <c r="${deepSortRef}1" t="inlineStr"><is><t>DeepScore</t></is></c>
                </row>
                <row r="2">
                  <c r="A2" t="inlineStr"><is><t>Alpha</t></is></c>
                  <c r="${deepFilterRef}2" t="inlineStr"><is><t>Hit</t></is></c>
                  <c r="${deepSortRef}2"><v>42</v></c>
                </row>
                <row r="3">
                  <c r="A3" t="inlineStr"><is><t>Beta</t></is></c>
                  <c r="${deepFilterRef}3" t="inlineStr"><is><t>Miss</t></is></c>
                  <c r="${deepSortRef}3"><v>10</v></c>
                </row>
              </sheetData>
              <autoFilter ref="A1:XFD3">
                <filterColumn colId="5000"><filters><filter val="Hit"/></filters></filterColumn>
                <sortState ref="A2:XFD3"><sortCondition ref="${deepSortRef}2:${deepSortRef}3"/></sortState>
              </autoFilter>
            </worksheet>""".trimIndent()
        val xlsx = buildXlsxFile(baseWorkbook(listOf("WideSheet")) + mapOf("xl/worksheets/sheet1.xml" to sheetXml))
        OoxmlSpreadsheetSession(ParcelFileDescriptor.open(xlsx, ParcelFileDescriptor.MODE_READ_ONLY)).use { session ->
            val rawJson = session.getSheetFilterStateJson()
            assertTrue("Wide A1:XFD state JSON must stay well under Binder 360K limit, was ${rawJson.length}", rawJson.length < 250_000)
            val parsed = parseSheetFilterStateJson(rawJson)!!
            assertTrue(parsed.hasFilter)
            assertEquals(setOf(5000), parsed.activeCols)
            assertEquals(6000, parsed.sortCol)
            assertEquals("Name", parsed.headerLabelForCol(0))
            assertEquals("DeepMetric", parsed.headerLabelForCol(5000))
            assertEquals("DeepScore", parsed.headerLabelForCol(6000))
            assertEquals(fallbackLetters, parsed.headerLabelForCol(7000))
        }
    }

    @Test
    fun sheetFilterReplayLogPinsToggleAutoFilterCompactsDuplicatesAndHandlesFromFile() {
        // 1. Plain manual sheet: 100 edits must never evict toggleAutoFilter and must compact to 3 commands
        val manualLog = me.hlebkukleuski.fullfilestudio.ui.reader.SheetFilterReplayLog()
        manualLog.record(buildToggleAutoFilterCommand(), postStateHasFilter = true, postStateFromFile = false)
        for (i in 1..100) {
            manualLog.record(buildSetColumnFilterCommand(0, listOf("Val$i"), allSelected = false))
            manualLog.record(buildSortColumnCommand(1, i % 2 == 0))
        }
        val snap = manualLog.snapshot()
        assertEquals("Compacted manual log must keep only toggle + latest col0 + latest sort", 3, snap.size)
        assertTrue(snap[0].contains("\"toggleAutoFilter\""))
        assertTrue(snap[1].contains("\"Val100\""))
        assertTrue(snap[2].contains("\"sort\""))

        // Toggling OFF resets manual log completely
        manualLog.record(buildToggleAutoFilterCommand(), postStateHasFilter = false, postStateFromFile = false)
        assertTrue(manualLog.snapshot().isEmpty())

        // 2. File-defined sheet: clearColumn(1) followed by setColumnFilter(1) preserves clearColumn(1) before filter
        val fileLog = me.hlebkukleuski.fullfilestudio.ui.reader.SheetFilterReplayLog()
        fileLog.record(buildClearColumnFilterCommand(1))
        fileLog.record(buildSetColumnFilterCommand(1, listOf("Keep"), allSelected = false))
        val fileSnap = fileLog.snapshot()
        assertEquals(2, fileSnap.size)
        assertTrue(fileSnap[0].contains("\"clearColumn\""))
        assertTrue(fileSnap[1].contains("\"Keep\""))

        // toggleAutoFilter on fromFile=true compacts to clearAll
        fileLog.record(buildToggleAutoFilterCommand(), postStateHasFilter = true, postStateFromFile = true)
        assertEquals(listOf("""{"op":"clearAll"}"""), fileLog.snapshot())
    }

    @Test
    fun odsEarly1900DatesRoundTripWithoutLotusLeapOffsetAndRenderCompositeHighlight() {
        val contentXml = """<?xml version="1.0" encoding="UTF-8"?>
<office:document-content xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0"
  xmlns:table="urn:oasis:names:tc:opendocument:xmlns:table:1.0"
  xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0">
  <office:body>
    <office:spreadsheet>
      <table:table table:name="Early1900">
        <table:table-column table:number-columns-repeated="2"/>
        <table:table-row>
          <table:table-cell office:value-type="string"><text:p>Tag</text:p></table:table-cell>
          <table:table-cell office:value-type="string"><text:p>Date</text:p></table:table-cell>
        </table:table-row>
        <table:table-row>
          <table:table-cell office:value-type="string"><text:p>Jan1</text:p></table:table-cell>
          <table:table-cell office:value-type="date" office:date-value="1900-01-01"><text:p>01 Jan 1900</text:p></table:table-cell>
        </table:table-row>
        <table:table-row>
          <table:table-cell office:value-type="string"><text:p>Feb28</text:p></table:table-cell>
          <table:table-cell office:value-type="date" office:date-value="1900-02-28"><text:p>28 Feb 1900</text:p></table:table-cell>
        </table:table-row>
        <table:table-row>
          <table:table-cell office:value-type="string"><text:p>Mar1</text:p></table:table-cell>
          <table:table-cell office:value-type="date" office:date-value="1900-03-01"><text:p>01 Mar 1900</text:p></table:table-cell>
        </table:table-row>
      </table:table>
      <table:database-ranges>
        <table:database-range table:name="__Anonymous_Sheet_DB__0" table:target-range-address="Early1900.A1:Early1900.B4" table:display-filter-buttons="true"/>
      </table:database-ranges>
    </office:spreadsheet>
  </office:body>
</office:document-content>"""
        val odsFile = buildBinaryZipFile(mapOf("content.xml" to contentXml.toByteArray(StandardCharsets.UTF_8)), ".ods")
        OdsSpreadsheetSession(ParcelFileDescriptor.open(odsFile, ParcelFileDescriptor.MODE_READ_ONLY)).use { session ->
            for ((isoDate, expectedTag) in listOf("1900-01-01" to "Jan1", "1900-02-28" to "Feb28", "1900-03-01" to "Mar1")) {
                assertTrue(session.applySheetFilterCommand(buildSetColumnCustomFilterCommand(1, true, listOf(SpreadsheetCustomCriterionUi("equal", isoDate)))))
                assertEquals("ODS date $isoDate must match exactly 1 row", 1, parseSheetFilterStateJson(session.getSheetFilterStateJson())!!.visibleRows)
                assertTrue("ODS date $isoDate must match $expectedTag", session.getPageText(0).contains(expectedTag))
            }
        }
    }

    @Test
    fun replayLogClearSortedColumnDenseOdsHiddenRowMarkersAndFormulaErrorRawCleanupWork() {
        // 1. SheetFilterReplayLog: clearColumn on a sorted column in a fromFile sheet must record sort col=-1
        val fromFileLog = me.hlebkukleuski.fullfilestudio.ui.reader.SheetFilterReplayLog()
        fromFileLog.record(buildSortColumnCommand(2, asc = false))
        fromFileLog.record(buildClearColumnFilterCommand(2))
        val snap = fromFileLog.snapshot()
        assertTrue(
            "Clearing sorted column on fromFile sheet must emit explicit sort col=-1, got $snap",
            snap.any { it.contains("\"op\":\"sort\"") && it.contains("\"col\":-1") }
        )

        // 2. Dense ODS with manually hidden row (NO AutoFilter) must emit [SP_ROW:] tags after the hidden row,
        //    AND a formula evaluating to #DIV/0! must clear its stale cached numeric value (999).
        val contentXml = """<?xml version="1.0" encoding="UTF-8"?>
<office:document-content xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0"
  xmlns:table="urn:oasis:names:tc:opendocument:xmlns:table:1.0"
  xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0">
  <office:body>
    <office:spreadsheet>
      <table:table table:name="EdgeSheet">
        <table:table-column table:number-columns-repeated="2"/>
        <table:table-row>
          <table:table-cell office:value-type="string"><text:p>Name</text:p></table:table-cell>
          <table:table-cell office:value-type="string"><text:p>Val</text:p></table:table-cell>
        </table:table-row>
        <table:table-row>
          <table:table-cell office:value-type="string"><text:p>RowOne</text:p></table:table-cell>
          <table:table-cell office:value-type="float" office:value="999" table:formula="of:=1/0"/>
        </table:table-row>
        <table:table-row table:visibility="collapse">
          <table:table-cell office:value-type="string"><text:p>HiddenRowTwo</text:p></table:table-cell>
          <table:table-cell office:value-type="float" office:value="50"><text:p>50</text:p></table:table-cell>
        </table:table-row>
        <table:table-row>
          <table:table-cell office:value-type="string"><text:p>VisibleRowThree</text:p></table:table-cell>
          <table:table-cell office:value-type="float" office:value="750"><text:p>750</text:p></table:table-cell>
        </table:table-row>
      </table:table>
    </office:spreadsheet>
  </office:body>
</office:document-content>"""
        val odsFile = buildBinaryZipFile(mapOf("content.xml" to contentXml.toByteArray(StandardCharsets.UTF_8)), ".ods")
        OdsSpreadsheetSession(ParcelFileDescriptor.open(odsFile, ParcelFileDescriptor.MODE_READ_ONLY)).use { session ->
            val pageText = session.getPageText(0)
            assertFalse("Collapsed row 2 must be omitted from page text", pageText.contains("HiddenRowTwo"))
            assertTrue(
                "Row 3 after collapsed dense row 2 must carry [SP_ROW:3] marker for search accuracy:\n$pageText",
                pageText.contains("[SP_ROW:3]VisibleRowThree")
            )

            // Enable AutoFilter and filter Val > 500: #DIV/0! row (stale cached 999) MUST NOT match!
            assertTrue(session.applySheetFilterCommand(buildToggleAutoFilterCommand()))
            assertTrue(
                session.applySheetFilterCommand(
                    buildSetColumnCustomFilterCommand(1, true, listOf(SpreadsheetCustomCriterionUi("greaterThan", "500")))
                )
            )
            val filteredText = session.getPageText(0)
            assertTrue("Row 3 (750) must match > 500:\n$filteredText", filteredText.contains("VisibleRowThree"))
            assertFalse("Formula error #DIV/0! with stale cached 999 must NOT match > 500:\n$filteredText", filteredText.contains("RowOne"))
        }
    }

    @Test
    fun denseBlankRowsMultilineCellsReplayUserModifiedOdsFormulasAndXlsbFallbackWork() {
        // 1. Dense ODS with blank row + multiline cell + Err:502 + XLOOKUP cached value + string-value + string formula clearing NUMBER flag
        val contentXml = """<?xml version="1.0" encoding="UTF-8"?>
<office:document-content xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0"
  xmlns:table="urn:oasis:names:tc:opendocument:xmlns:table:1.0"
  xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0">
  <office:body>
    <office:spreadsheet>
      <table:table table:name="EdgeOds">
        <table:table-column table:number-columns-repeated="5"/>
        <table:table-row>
          <table:table-cell office:value-type="string"><text:p>Multi1</text:p><text:p>Multi2</text:p></table:table-cell>
          <table:table-cell office:value-type="string"><text:p>ColBVal</text:p></table:table-cell>
          <table:table-cell office:value-type="float" office:value="0" table:formula="of:=1+2"><text:p>Err:502</text:p></table:table-cell>
          <table:table-cell office:value-type="float" office:value="42.5" table:formula="of:=UNSUPPORTED_UDF(1;2)"/>
          <table:table-cell office:value-type="string" office:string-value="CachedAttrStr"/>
        </table:table-row>
        <table:table-row/>
        <table:table-row>
          <table:table-cell office:value-type="string"><text:p>AfterBlank</text:p></table:table-cell>
          <table:table-cell office:value-type="float" office:value="0" table:formula="of:=IF(1=1;&quot;TextOk&quot;;0)"/>
        </table:table-row>
      </table:table>
    </office:spreadsheet>
  </office:body>
</office:document-content>"""
        val odsFile = buildBinaryZipFile(mapOf("content.xml" to contentXml.toByteArray(StandardCharsets.UTF_8)), ".ods")
        OdsSpreadsheetSession(ParcelFileDescriptor.open(odsFile, ParcelFileDescriptor.MODE_READ_ONLY)).use { session ->
            val pageText = session.getPageText(0)
            // Multiline cell must NOT split row 0 across two lines; blank row 1 must stamp [SP_ROW:2] on row 2
            val lines = pageText.lines()
            assertEquals("Expected 2 non-empty rows in getPageText:\n$pageText", 2, lines.size)
            assertTrue("Row 0 must contain ColBVal on the same TSV line", lines[0].contains("Multi1 Multi2\tColBVal\t3\t42.5\tCachedAttrStr"))
            assertTrue("Row 2 after blank row 1 must carry [SP_ROW:2]:\n$pageText", lines[1].startsWith("[SP_ROW:2]AfterBlank\tTextOk"))
            assertEquals("3", session.getCellText(0, 2))
            assertEquals("42.5", session.getCellText(0, 3))
            assertEquals("CachedAttrStr", session.getCellText(0, 4))
            assertEquals("TextOk", session.getCellText(2, 1))
        }

        // 2. SheetFilterReplayLog: setColumnFilter(0) -> clearColumn(0) on a fromFile sheet with initialHiddenRows
        //    must replay forceUserModified=true so initialHiddenRows are NOT resurrected after crash recovery.
        val sheetXml = """<?xml version="1.0" encoding="UTF-8"?>
            <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <sheetData>
                <row r="1"><c r="A1" t="inlineStr"><is><t>Name</t></is></c></row>
                <row r="2"><c r="A2" t="inlineStr"><is><t>Alpha</t></is></c></row>
                <row r="3" hidden="1"><c r="A3" t="inlineStr"><is><t>StaleHidden</t></is></c></row>
              </sheetData>
              <autoFilter ref="A1:A3"/>
            </worksheet>""".trimIndent()
        val xlsx = buildXlsxFile(baseWorkbook(listOf("S1")) + mapOf("xl/worksheets/sheet1.xml" to sheetXml))
        val replayLog = me.hlebkukleuski.fullfilestudio.ui.reader.SheetFilterReplayLog()
        val setCmd = buildSetColumnFilterCommand(0, listOf("Alpha"), allSelected = false)
        val clearCmd = buildClearColumnFilterCommand(0)
        OoxmlSpreadsheetSession(ParcelFileDescriptor.open(xlsx, ParcelFileDescriptor.MODE_READ_ONLY)).use { live ->
            // Initially StaleHidden is hidden via initialHiddenRows
            assertEquals(1, parseSheetFilterStateJson(live.getSheetFilterStateJson())!!.visibleRows)
            assertTrue(live.applySheetFilterCommand(setCmd))
            replayLog.record(setCmd, postStateHasFilter = true, postStateFromFile = true)
            assertTrue(live.applySheetFilterCommand(clearCmd))
            replayLog.record(clearCmd, postStateHasFilter = true, postStateFromFile = true)
            assertEquals(2, parseSheetFilterStateJson(live.getSheetFilterStateJson())!!.visibleRows)
        }
        OoxmlSpreadsheetSession(ParcelFileDescriptor.open(xlsx, ParcelFileDescriptor.MODE_READ_ONLY)).use { recovered ->
            for (cmd in replayLog.snapshot()) {
                assertTrue("Replay command failed: $cmd", recovered.applySheetFilterCommand(cmd))
            }
            assertEquals(
                "Crash-recovered sheet must keep StaleHidden visible after set+clear",
                2,
                parseSheetFilterStateJson(recovered.getSheetFilterStateJson())!!.visibleRows
            )
        }

        // 3. Biff8XlsSession XLSB fallback: 0x0008 = BrtFmlaString (UTF-16LE), 0x0009 = BrtFmlaNum (IEEE 754 Double)
        val wbOut = ByteArrayOutputStream()
        run {
            val rId = "rId1".toByteArray(StandardCharsets.UTF_16LE)
            val nm = "BinFmla".toByteArray(StandardCharsets.UTF_16LE)
            val p = ByteBuffer.allocate(16 + rId.size + nm.size).order(ByteOrder.LITTLE_ENDIAN)
            p.putInt(0).putInt(1).putInt(4).put(rId).putInt(7).put(nm)
            writeBiff12Record(wbOut, 0x009C, p.array())
        }
        val shOut = ByteArrayOutputStream()
        // Row 0
        writeBiff12Record(shOut, 0x0000, ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(0).array())
        // Col 0: BrtFmlaString (0x0008) -> "FormulaStr"
        run {
            val s = "FormulaStr"
            val sBytes = s.toByteArray(StandardCharsets.UTF_16LE)
            val p = ByteBuffer.allocate(12 + sBytes.size).order(ByteOrder.LITTLE_ENDIAN)
            p.putInt(0).putInt(0).putInt(s.length).put(sBytes)
            writeBiff12Record(shOut, 0x0008, p.array())
        }
        // Col 1: BrtFmlaNum (0x0009) -> 123.5
        run {
            val p = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            p.putInt(1).putInt(0).putDouble(123.5)
            writeBiff12Record(shOut, 0x0009, p.array())
        }
        val xlsbFallbackFile = buildBinaryZipFile(
            mapOf("xl/workbook.bin" to wbOut.toByteArray(), "xl/worksheets/sheet1.bin" to shOut.toByteArray()),
            ".xlsb"
        )
        me.hlebkukleuski.fullfilestudio.core.document.Biff8XlsSession(
            ParcelFileDescriptor.open(xlsbFallbackFile, ParcelFileDescriptor.MODE_READ_ONLY)
        ).use { biff ->
            assertEquals("FormulaStr", biff.getCellText(0, 0))
            assertEquals("123.5", biff.getCellText(0, 1))
        }
    }

    @Test
    fun forwardCrossSheetConditionalFormattingResolvesIntoAutoFilterFormattedValues() {
        val stylesXml = """<?xml version="1.0" encoding="UTF-8"?>
            <styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <numFmts count="1">
                <numFmt numFmtId="164" formatCode="&quot;HOT:&quot;0"/>
              </numFmts>
              <fonts count="1"><font><sz val="11"/><name val="Calibri"/></font></fonts>
              <fills count="2"><fill><patternFill patternType="none"/></fill><fill><patternFill patternType="gray125"/></fill></fills>
              <borders count="1"><border><left/><right/><top/><bottom/><diagonal/></border></borders>
              <cellXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellXfs>
              <dxfs count="1">
                <dxf>
                  <numFmt numFmtId="164" formatCode="&quot;HOT:&quot;0"/>
                  <fill><patternFill patternType="solid"><fgColor rgb="FFFF0000"/><bgColor rgb="FFFF0000"/></patternFill></fill>
                </dxf>
              </dxfs>
            </styleSheet>""".trimIndent()
        val sheet1Xml = """<?xml version="1.0" encoding="UTF-8"?>
            <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <sheetData>
                <row r="1"><c r="A1" t="inlineStr"><is><t>Val</t></is></c></row>
                <row r="2"><c r="A2"><v>42</v></c></row>
                <row r="3"><c r="A3"><v>5</v></c></row>
              </sheetData>
              <autoFilter ref="A1:A3">
                <filterColumn colId="0">
                  <filters>
                    <filter val="42"/>
                  </filters>
                </filterColumn>
              </autoFilter>
              <conditionalFormatting sqref="A2:A3">
                <cfRule type="expression" dxfId="0" priority="1">
                  <formula>A2&gt;Sheet2!${'$'}A${'$'}1</formula>
                </cfRule>
              </conditionalFormatting>
            </worksheet>""".trimIndent()
        val sheet2Xml = """<?xml version="1.0" encoding="UTF-8"?>
            <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <sheetData>
                <row r="1"><c r="A1"><v>10</v></c></row>
              </sheetData>
            </worksheet>""".trimIndent()

        val xlsx = buildXlsxFile(
            baseWorkbook(listOf("Sheet1", "Sheet2")) + mapOf(
                "xl/styles.xml" to stylesXml,
                "xl/worksheets/sheet1.xml" to sheet1Xml,
                "xl/worksheets/sheet2.xml" to sheet2Xml
            )
        )
        ParcelFileDescriptor.open(xlsx, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            OoxmlSpreadsheetSession(pfd).use { session ->
                assertEquals(null, session.getLastError())
                val colValuesJson = session.getSheetFilterColumnValuesJson(0)
                val filterStateJson = session.getSheetFilterStateJson()
                assertTrue(
                    "Expected HOT:42 from forward cross-sheet CF resolved into AutoFilter, got colValues=$colValuesJson state=$filterStateJson",
                    colValuesJson.contains("HOT:42") || filterStateJson.contains("HOT:42")
                )
            }
        }
    }

    @Test
    fun odsHandlesOutOfBoundsAutoFilterAndShortEndRangeWithoutCrashing() {
        val contentXml = """<?xml version="1.0" encoding="UTF-8"?>
<office:document-content xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0"
  xmlns:table="urn:oasis:names:tc:opendocument:xmlns:table:1.0"
  xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0">
  <office:body>
    <office:spreadsheet>
      <table:table table:name="Sheet1">
        <table:table-row>
          <table:table-cell office:value-type="string"><text:p>Header</text:p></table:table-cell>
        </table:table-row>
        <table:table-row>
          <table:table-cell office:value-type="string"><text:p>Val</text:p></table:table-cell>
        </table:table-row>
      </table:table>
      <table:database-ranges>
        <table:database-range table:name="Filter1" table:target-range-address="Sheet1.A25:.C30" table:display-filter-buttons="true"/>
      </table:database-ranges>
    </office:spreadsheet>
  </office:body>
</office:document-content>"""
        val odsFile = buildBinaryZipFile(
            mapOf("content.xml" to contentXml.toByteArray(StandardCharsets.UTF_8)),
            ".ods"
        )
        ParcelFileDescriptor.open(odsFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            me.hlebkukleuski.fullfilestudio.feature.office.OdsSpreadsheetSession(pfd).use { ods ->
                assertEquals(null, ods.getLastError())
                assertTrue(ods.getPageText(0).contains("Header"))
            }
        }
    }
}
