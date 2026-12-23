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

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.util.Locale
import me.hlebkukleuski.fullfilestudio.core.engine.grid.CellRange
import me.hlebkukleuski.fullfilestudio.core.engine.grid.SpreadsheetCoordinateUtils
import me.hlebkukleuski.fullfilestudio.ui.i18n.AppStrings
import me.hlebkukleuski.fullfilestudio.ui.icons.AppIcons
import me.hlebkukleuski.fullfilestudio.ui.theme.LocalAppPalette
import me.hlebkukleuski.fullfilestudio.ui.theme.LocalAppStrings
import org.json.JSONArray
import org.json.JSONObject

@Immutable
internal data class SpreadsheetFilterStateUi(
    val hasFilter: Boolean,
    val fromFile: Boolean,
    val headerRow: Int,
    val lastRow: Int,
    val firstCol: Int,
    val lastCol: Int,
    val sortCol: Int,
    val sortAsc: Boolean,
    val hasActiveFilter: Boolean,
    val activeCols: Set<Int>,
    val headers: List<String>,
    val visibleRows: Int,
    val totalDataRows: Int,
    val extraHeaders: Map<Int, String> = emptyMap()
) {
    fun headerCellRange(): CellRange? =
        if (hasFilter) CellRange(headerRow, firstCol, headerRow, lastCol) else null

    fun headerLabelForCol(col: Int): String {
        val idx = col - firstCol
        return headers.getOrNull(idx)
            ?: extraHeaders[col]
            ?: SpreadsheetCoordinateUtils.columnIndexToExcelLetters(col)
    }
}

@Immutable
internal data class SpreadsheetFilterValueItem(
    val value: String,
    val count: Int,
    val selected: Boolean
)

@Immutable
internal data class SpreadsheetCustomCriterionUi(
    val operator: String,
    val value: String
)

@Immutable
internal data class SpreadsheetCustomRuleUi(
    val matchAll: Boolean,
    val criteria: List<SpreadsheetCustomCriterionUi>
)

@Immutable
internal data class SpreadsheetFilterColumnUi(
    val col: Int,
    val header: String,
    val colLetter: String,
    val isFiltered: Boolean,
    val isExcludeMode: Boolean,
    val hasCustomRule: Boolean,
    val hasCompositeOrExternalRule: Boolean = false,
    val sortDir: Int,
    val truncated: Boolean,
    val items: List<SpreadsheetFilterValueItem>,
    val customRule: SpreadsheetCustomRuleUi? = null
)

internal fun parseSheetFilterStateJson(raw: String): SpreadsheetFilterStateUi? {
    if (raw.isBlank()) return null
    return try {
        val obj = JSONObject(raw)
        val hasFilter = obj.optBoolean("hasFilter", false)
        if (!hasFilter) {
            return SpreadsheetFilterStateUi(
                hasFilter = false,
                fromFile = false,
                headerRow = 0,
                lastRow = 0,
                firstCol = 0,
                lastCol = 0,
                sortCol = -1,
                sortAsc = true,
                hasActiveFilter = false,
                activeCols = emptySet(),
                headers = emptyList(),
                visibleRows = 0,
                totalDataRows = 0
            )
        }
        val activeArr = obj.optJSONArray("activeCols")
        val activeCols = LinkedHashSet<Int>()
        if (activeArr != null) {
            for (i in 0 until activeArr.length()) activeCols.add(activeArr.optInt(i, -1))
        }
        val headersArr = obj.optJSONArray("headers")
        val headers = ArrayList<String>()
        if (headersArr != null) {
            for (i in 0 until headersArr.length()) headers.add(headersArr.optString(i, ""))
        }
        val extraObj = obj.optJSONObject("extraHeaders")
        val extraHeaders = if (extraObj != null && extraObj.length() > 0) {
            val map = HashMap<Int, String>(extraObj.length() * 2)
            val keys = extraObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val colIdx = k.toIntOrNull() ?: continue
                map[colIdx] = extraObj.optString(k, "")
            }
            map
        } else {
            emptyMap()
        }
        SpreadsheetFilterStateUi(
            hasFilter = true,
            fromFile = obj.optBoolean("fromFile", false),
            headerRow = obj.optInt("headerRow", 0),
            lastRow = obj.optInt("lastRow", 0),
            firstCol = obj.optInt("firstCol", 0),
            lastCol = obj.optInt("lastCol", 0),
            sortCol = obj.optInt("sortCol", -1),
            sortAsc = obj.optBoolean("sortAsc", true),
            hasActiveFilter = obj.optBoolean("hasActiveFilter", false),
            activeCols = activeCols,
            headers = headers,
            visibleRows = obj.optInt("visibleRows", 0),
            totalDataRows = obj.optInt("totalDataRows", 0),
            extraHeaders = extraHeaders
        )
    } catch (_: Exception) {
        null
    }
}

internal fun parseSheetFilterColumnValuesJson(raw: String): SpreadsheetFilterColumnUi? {
    if (raw.isBlank()) return null
    return try {
        val obj = JSONObject(raw)
        val itemsArr = obj.optJSONArray("items") ?: JSONArray()
        val items = ArrayList<SpreadsheetFilterValueItem>(itemsArr.length())
        for (i in 0 until itemsArr.length()) {
            val it = itemsArr.optJSONObject(i) ?: continue
            items.add(
                SpreadsheetFilterValueItem(
                    value = it.optString("v", ""),
                    count = it.optInt("c", 0),
                    selected = it.optBoolean("s", true)
                )
            )
        }
        val customRuleObj = obj.optJSONObject("customRule")
        val customRule = if (customRuleObj != null) {
            val critArr = customRuleObj.optJSONArray("criteria") ?: JSONArray()
            val criteria = ArrayList<SpreadsheetCustomCriterionUi>(critArr.length())
            for (i in 0 until critArr.length()) {
                val cObj = critArr.optJSONObject(i) ?: continue
                criteria.add(
                    SpreadsheetCustomCriterionUi(
                        operator = cObj.optString("op", "equal"),
                        value = cObj.optString("val", "")
                    )
                )
            }
            if (criteria.isNotEmpty()) {
                SpreadsheetCustomRuleUi(
                    matchAll = customRuleObj.optBoolean("matchAll", true),
                    criteria = criteria
                )
            } else {
                null
            }
        } else {
            null
        }
        SpreadsheetFilterColumnUi(
            col = obj.optInt("col", 0),
            header = obj.optString("header", ""),
            colLetter = obj.optString("colLetter", ""),
            isFiltered = obj.optBoolean("isFiltered", false),
            isExcludeMode = obj.optBoolean("isExcludeMode", false),
            hasCustomRule = obj.optBoolean("hasCustomRule", false),
            hasCompositeOrExternalRule = obj.optBoolean("hasCompositeOrExternalRule", false),
            sortDir = obj.optInt("sortDir", 0),
            truncated = obj.optBoolean("truncated", false),
            items = items,
            customRule = customRule
        )
    } catch (_: Exception) {
        null
    }
}

internal fun buildToggleAutoFilterCommand(): String =
    JSONObject().put("op", "toggleAutoFilter").toString()

internal fun buildSetColumnFilterCommand(
    col: Int,
    selectedValues: Collection<String>,
    allSelected: Boolean,
    excludeMode: Boolean = false
): String {
    val obj = JSONObject()
        .put("op", "setColumnFilter")
        .put("col", col)
        .put("allSelected", allSelected)
    if (!allSelected) {
        val arr = JSONArray()
        for (v in selectedValues) arr.put(v)
        if (excludeMode) {
            obj.put("mode", "exclude").put("excluded", arr)
        } else {
            obj.put("mode", "include").put("selected", arr)
        }
    }
    return obj.toString()
}

internal fun buildSetColumnCustomFilterCommand(
    col: Int,
    matchAll: Boolean,
    criteria: List<SpreadsheetCustomCriterionUi>
): String {
    val arr = JSONArray()
    for (c in criteria) {
        arr.put(JSONObject().put("op", c.operator).put("val", c.value))
    }
    return JSONObject()
        .put("op", "setColumnCustomFilter")
        .put("col", col)
        .put("matchAll", matchAll)
        .put("criteria", arr)
        .toString()
}

internal fun buildSortColumnCommand(col: Int, asc: Boolean?): String {
    val obj = JSONObject().put("op", "sort").put("col", col)
    if (asc == null) obj.put("asc", JSONObject.NULL) else obj.put("asc", asc)
    return obj.toString()
}

internal fun buildClearColumnFilterCommand(col: Int): String =
    JSONObject().put("op", "clearColumn").put("col", col).toString()

internal fun buildClearAllFiltersCommand(): String =
    JSONObject().put("op", "clearAll").toString()

@Composable
internal fun SpreadsheetFilterStatusBar(
    state: SpreadsheetFilterStateUi,
    onToggleAutoFilter: () -> Unit,
    onOpenColumnFilter: (Int) -> Unit,
    onClearAllFilters: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalAppPalette.current
    val strings = LocalAppStrings.current
    val filterActiveAccent = if (palette.isDark) Color(0xFF00C853) else Color(0xFF059669)

    Column(modifier = modifier.fillMaxWidth().background(palette.surface)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val toggleBg = when {
                state.hasActiveFilter -> filterActiveAccent
                state.hasFilter -> filterActiveAccent.copy(alpha = 0.16f)
                else -> palette.surfaceElevated
            }
            val toggleFg = when {
                state.hasActiveFilter -> Color.White
                state.hasFilter -> filterActiveAccent
                else -> palette.secondaryText
            }

            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(toggleBg)
                    .border(
                        1.dp,
                        if (state.hasFilter) filterActiveAccent.copy(alpha = 0.55f) else palette.border,
                        RoundedCornerShape(8.dp)
                    )
                    .clickable(role = Role.Button) {
                        if (state.hasFilter && state.fromFile) {
                            onOpenColumnFilter(state.firstCol)
                        } else {
                            onToggleAutoFilter()
                        }
                    }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = AppIcons.Filter,
                    contentDescription = null,
                    tint = toggleFg,
                    modifier = Modifier.size(14.dp)
                )
                Text(
                    text = if (state.hasFilter && state.totalDataRows > 0 && state.visibleRows < state.totalDataRows) {
                        "${strings.sheetFilterButton} (${state.visibleRows}/${state.totalDataRows})"
                    } else {
                        strings.sheetFilterButton
                    },
                    color = toggleFg,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
            }

            if (state.hasFilter) {
                if (state.hasActiveFilter) {
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(palette.surfaceElevated)
                            .border(1.dp, palette.border, RoundedCornerShape(8.dp))
                            .clickable(role = Role.Button, onClick = onClearAllFilters)
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = AppIcons.Close,
                            contentDescription = null,
                            tint = palette.primaryText,
                            modifier = Modifier.size(13.dp)
                        )
                        Text(
                            text = strings.sheetFilterClearAll,
                            color = palette.primaryText,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1
                        )
                    }
                }

                val chipCols = remember(state.firstCol, state.lastCol, state.activeCols, state.sortCol) {
                    val ordered = LinkedHashSet<Int>()
                    for (c in state.firstCol..state.lastCol) {
                        if (c in state.activeCols || state.sortCol == c) ordered.add(c)
                    }
                    var nonActiveAdded = 0
                    for (c in state.firstCol..state.lastCol) {
                        if (c in ordered) continue
                        if (nonActiveAdded >= 24) break
                        ordered.add(c)
                        nonActiveAdded++
                    }
                    ordered.toList()
                }
                for (col in chipCols) {
                    val colFiltered = col in state.activeCols
                    val colSorted = state.sortCol == col
                    val chipActive = colFiltered || colSorted
                    val label = state.headerLabelForCol(col)
                    val suffix = when {
                        colFiltered && colSorted -> if (state.sortAsc) " ↑" else " ↓"
                        colSorted -> if (state.sortAsc) " ↑" else " ↓"
                        else -> " ▾"
                    }
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (chipActive) filterActiveAccent.copy(alpha = 0.16f) else palette.surfaceElevated)
                            .border(
                                1.dp,
                                if (chipActive) filterActiveAccent.copy(alpha = 0.6f) else palette.border,
                                RoundedCornerShape(8.dp)
                            )
                            .clickable(role = Role.Button) { onOpenColumnFilter(col) }
                            .padding(horizontal = 9.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "$label$suffix",
                            color = if (chipActive) filterActiveAccent else palette.primaryText,
                            fontSize = 12.sp,
                            fontWeight = if (chipActive) FontWeight.SemiBold else FontWeight.Normal,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
        HorizontalDivider(color = palette.border)
    }
}

private val CONDITION_OPERATORS = listOf(
    "contains",
    "notContains",
    "startsWith",
    "notStartsWith",
    "endsWith",
    "notEndsWith",
    "equal",
    "notEqual",
    "greaterThan",
    "greaterThanOrEqual",
    "lessThan",
    "lessThanOrEqual",
    "empty",
    "notEmpty"
)

internal fun isValuelessConditionOperator(op: String): Boolean =
    op == "empty" || op == "notEmpty"

private fun conditionOperatorLabel(op: String, strings: AppStrings): String = when (op) {
    "contains" -> strings.sheetCondContains
    "notContains" -> strings.sheetCondNotContains
    "startsWith" -> strings.sheetCondStartsWith
    "notStartsWith" -> strings.sheetCondNotStartsWith
    "endsWith" -> strings.sheetCondEndsWith
    "notEndsWith" -> strings.sheetCondNotEndsWith
    "equal" -> strings.sheetCondEquals
    "notEqual" -> strings.sheetCondNotEquals
    "greaterThan" -> strings.sheetCondGreater
    "greaterThanOrEqual" -> strings.sheetCondGreaterOrEqual
    "lessThan" -> strings.sheetCondLess
    "lessThanOrEqual" -> strings.sheetCondLessOrEqual
    "empty" -> strings.sheetCondEmpty
    "notEmpty" -> strings.sheetCondNotEmpty
    else -> strings.sheetCondEquals
}

internal fun normalizeCriterionForConditionUi(criterion: SpreadsheetCustomCriterionUi): SpreadsheetCustomCriterionUi {
    val lower = criterion.operator.lowercase(Locale.ROOT)
    val rawVal = criterion.value
    if (lower == "empty" || lower == "isblank") {
        return SpreadsheetCustomCriterionUi("empty", "")
    }
    if (lower == "notempty" || lower == "isnotblank") {
        return SpreadsheetCustomCriterionUi("notEmpty", "")
    }
    if (lower == "equal" || lower == "notequal" || lower.isEmpty()) {
        val isNeg = lower == "notequal"
        if (rawVal.isEmpty()) {
            return SpreadsheetCustomCriterionUi(if (isNeg) "notEmpty" else "empty", "")
        }
        if (rawVal.length >= 2 && rawVal.startsWith("*") && rawVal.endsWith("*")) {
            val inner = rawVal.substring(1, rawVal.length - 1)
            if (!inner.contains('*') && !inner.contains('?') && !inner.contains('~')) {
                return SpreadsheetCustomCriterionUi(if (isNeg) "notContains" else "contains", inner)
            }
        }
        if (rawVal.length >= 2 && rawVal.endsWith("*") && !rawVal.startsWith("*")) {
            val inner = rawVal.substring(0, rawVal.length - 1)
            if (!inner.contains('*') && !inner.contains('?') && !inner.contains('~')) {
                return SpreadsheetCustomCriterionUi(if (isNeg) "notStartsWith" else "startsWith", inner)
            }
        }
        if (rawVal.length >= 2 && rawVal.startsWith("*") && !rawVal.endsWith("*")) {
            val inner = rawVal.substring(1)
            if (!inner.contains('*') && !inner.contains('?') && !inner.contains('~')) {
                return SpreadsheetCustomCriterionUi(if (isNeg) "notEndsWith" else "endsWith", inner)
            }
        }
    }
    val canonicalOp = when (lower) {
        "contains" -> "contains"
        "notcontains" -> "notContains"
        "startswith", "beginswith" -> "startsWith"
        "notstartswith", "notbeginswith", "doesnotbeginwith" -> "notStartsWith"
        "endswith" -> "endsWith"
        "notendswith", "doesnotendwith" -> "notEndsWith"
        "notequal" -> "notEqual"
        "greaterthan" -> "greaterThan"
        "greaterthanorequal" -> "greaterThanOrEqual"
        "lessthan" -> "lessThan"
        "lessthanorequal" -> "lessThanOrEqual"
        else -> "equal"
    }
    return SpreadsheetCustomCriterionUi(canonicalOp, rawVal)
}

internal fun buildConditionCriteriaForUi(
    ops: List<String>,
    vals: List<String>
): List<SpreadsheetCustomCriterionUi> = buildList {
    val count = minOf(ops.size, vals.size, 4)
    for (i in 0 until count) {
        val op = ops[i]
        val v = vals[i]
        if (isValuelessConditionOperator(op)) {
            add(SpreadsheetCustomCriterionUi(op, ""))
        } else if (v.isNotBlank()) {
            add(SpreadsheetCustomCriterionUi(op, v.trim()))
        }
    }
}

internal fun buildConditionCriteriaForUi(
    op1: String,
    val1: String,
    op2: String,
    val2: String
): List<SpreadsheetCustomCriterionUi> =
    buildConditionCriteriaForUi(listOf(op1, op2), listOf(val1, val2))

@Composable
private fun ConditionOperatorDropdown(
    selectedOp: String,
    accentColor: Color,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalAppPalette.current
    val strings = LocalAppStrings.current
    var expanded by remember { mutableStateOf(false) }

    Box(modifier = modifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(palette.surfaceElevated)
                .border(1.dp, palette.border, RoundedCornerShape(8.dp))
                .clickable(role = Role.DropdownList) { expanded = true }
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = conditionOperatorLabel(selectedOp, strings),
                color = palette.primaryText,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = "▾",
                color = palette.secondaryText,
                fontSize = 14.sp
            )
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            containerColor = palette.surfaceElevated,
            modifier = Modifier.heightIn(max = 320.dp)
        ) {
            for (op in CONDITION_OPERATORS) {
                val isSelected = op == selectedOp
                DropdownMenuItem(
                    text = {
                        Text(
                            text = conditionOperatorLabel(op, strings),
                            color = if (isSelected) accentColor else palette.primaryText,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                            fontSize = 13.sp
                        )
                    },
                    onClick = {
                        expanded = false
                        onSelect(op)
                    }
                )
            }
        }
    }
}

@Composable
internal fun SpreadsheetColumnFilterDialog(
    column: SpreadsheetFilterColumnUi,
    onDismiss: () -> Unit,
    onSort: (asc: Boolean?) -> Unit,
    onApplyValues: (values: Set<String>, allSelected: Boolean, excludeMode: Boolean) -> Unit,
    onApplyCustomRule: (matchAll: Boolean, criteria: List<SpreadsheetCustomCriterionUi>) -> Unit,
    onClearColumn: () -> Unit
) {
    val palette = LocalAppPalette.current
    val strings = LocalAppStrings.current
    val filterAccent = if (palette.isDark) Color(0xFF00C853) else Color(0xFF059669)

    val normalizedExistingCriteria = remember(column) {
        column.customRule?.criteria?.map(::normalizeCriterionForConditionUi).orEmpty()
    }
    val initialConditionSlotCount = maxOf(2, normalizedExistingCriteria.size.coerceAtMost(4))
    var activeTab by remember(column) { mutableIntStateOf(if (normalizedExistingCriteria.isNotEmpty()) 1 else 0) }
    var condMatchAll by remember(column) { mutableStateOf(column.customRule?.matchAll ?: true) }
    val condOps = remember(column) {
        mutableStateListOf<String>().apply {
            for (i in 0 until initialConditionSlotCount) {
                add(normalizedExistingCriteria.getOrNull(i)?.operator ?: if (i == 0) "contains" else "lessThanOrEqual")
            }
        }
    }
    val condVals = remember(column) {
        mutableStateListOf<String>().apply {
            for (i in 0 until initialConditionSlotCount) {
                add(normalizedExistingCriteria.getOrNull(i)?.value ?: "")
            }
        }
    }

    var searchQuery by remember(column.col) { mutableStateOf("") }
    var hasEditedSelection by remember(column) { mutableStateOf(false) }
    var truncatedKeepUnlisted by remember(column) {
        mutableStateOf(!column.isFiltered || column.isExcludeMode)
    }
    val selectionMap = remember(column) {
        mutableStateMapOf<String, Boolean>().apply {
            for (item in column.items) {
                put(item.value, item.selected)
            }
        }
    }

    val trimmedSearch = searchQuery.trim()
    val isSearchFiltered = trimmedSearch.isNotEmpty()
    val filteredItems = remember(column.items, trimmedSearch) {
        if (trimmedSearch.isEmpty()) column.items
        else column.items.filter { item ->
            val display = if (item.value.isEmpty()) strings.sheetFilterBlanks else item.value
            display.contains(trimmedSearch, ignoreCase = true)
        }
    }

    val allFilteredChecked = filteredItems.isNotEmpty() && filteredItems.all { selectionMap[it.value] == true }
    val filteredSelectedCount = filteredItems.count { selectionMap[it.value] == true }
    val totalSelectedCount = column.items.count { selectionMap[it.value] == true }
    val builtConditionCriteria = buildConditionCriteriaForUi(condOps, condVals)

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .heightIn(max = 600.dp),
            shape = RoundedCornerShape(16.dp),
            color = palette.surface,
            tonalElevation = 6.dp
        ) {
            Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    val colDisplay = if (column.header.equals(column.colLetter, ignoreCase = true)) {
                        column.colLetter
                    } else {
                        "${column.header} (${column.colLetter})"
                    }
                    Text(
                        text = strings.sheetFilterTitle(colDisplay),
                        color = palette.primaryText,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = onDismiss, modifier = Modifier.size(36.dp)) {
                        Icon(AppIcons.Close, contentDescription = strings.closeBtn, tint = palette.secondaryText)
                    }
                }

                Spacer(Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val ascActive = column.sortDir > 0
                    val descActive = column.sortDir < 0
                    OutlinedButton(
                        onClick = { onSort(if (ascActive) null else true) },
                        modifier = Modifier.weight(1f).height(40.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        border = androidx.compose.foundation.BorderStroke(
                            1.dp,
                            if (ascActive) filterAccent else palette.border
                        )
                    ) {
                        Text(
                            text = strings.sheetSortAsc,
                            color = if (ascActive) filterAccent else palette.primaryText,
                            fontSize = 12.sp,
                            fontWeight = if (ascActive) FontWeight.Bold else FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    OutlinedButton(
                        onClick = { onSort(if (descActive) null else false) },
                        modifier = Modifier.weight(1f).height(40.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        border = androidx.compose.foundation.BorderStroke(
                            1.dp,
                            if (descActive) filterAccent else palette.border
                        )
                    ) {
                        Text(
                            text = strings.sheetSortDesc,
                            color = if (descActive) filterAccent else palette.primaryText,
                            fontSize = 12.sp,
                            fontWeight = if (descActive) FontWeight.Bold else FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                Spacer(Modifier.height(10.dp))

                // Segmented switcher: Values | Condition
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(palette.surfaceElevated)
                        .border(1.dp, palette.border, RoundedCornerShape(10.dp))
                        .padding(3.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    val tabs = listOf(
                        0 to strings.sheetFilterTabValues,
                        1 to strings.sheetFilterTabCondition
                    )
                    for ((idx, label) in tabs) {
                        val selected = activeTab == idx
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(7.dp))
                                .background(if (selected) filterAccent.copy(alpha = 0.18f) else Color.Transparent)
                                .border(
                                    width = if (selected) 1.dp else 0.dp,
                                    color = if (selected) filterAccent.copy(alpha = 0.55f) else Color.Transparent,
                                    shape = RoundedCornerShape(7.dp)
                                )
                                .clickable(role = Role.Tab) { activeTab = idx }
                                .padding(vertical = 7.dp, horizontal = 8.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = label,
                                color = if (selected) filterAccent else palette.secondaryText,
                                fontSize = 12.sp,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (idx == 1 && column.hasCustomRule) {
                                Spacer(Modifier.width(5.dp))
                                Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(filterAccent)
                                )
                            }
                        }
                    }
                }

                Spacer(Modifier.height(10.dp))

                if (activeTab == 0) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        placeholder = { Text(strings.sheetFilterSearchPlaceholder, fontSize = 13.sp) },
                        singleLine = true,
                        leadingIcon = { Icon(AppIcons.Search, contentDescription = null, modifier = Modifier.size(18.dp)) },
                        trailingIcon = if (searchQuery.isNotEmpty()) {
                            {
                                IconButton(onClick = { searchQuery = "" }, modifier = Modifier.size(32.dp)) {
                                    Icon(AppIcons.Close, contentDescription = null, modifier = Modifier.size(16.dp))
                                }
                            }
                        } else null,
                        modifier = Modifier.fillMaxWidth()
                    )

                    Spacer(Modifier.height(8.dp))

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable {
                                val nextVal = !allFilteredChecked
                                hasEditedSelection = true
                                if (column.truncated && !isSearchFiltered) {
                                    truncatedKeepUnlisted = nextVal
                                }
                                for (item in filteredItems) {
                                    selectionMap[item.value] = nextVal
                                }
                            }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = allFilteredChecked,
                            onCheckedChange = { checked ->
                                hasEditedSelection = true
                                if (column.truncated && !isSearchFiltered) {
                                    truncatedKeepUnlisted = checked
                                }
                                for (item in filteredItems) {
                                    selectionMap[item.value] = checked
                                }
                            },
                            colors = CheckboxDefaults.colors(checkedColor = filterAccent)
                        )
                        Text(
                            text = strings.sheetFilterSelectAll,
                            color = palette.primaryText,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = if (isSearchFiltered) {
                                "$filteredSelectedCount / ${filteredItems.size}"
                            } else {
                                "$totalSelectedCount / ${column.items.size}"
                            },
                            color = palette.secondaryText,
                            fontSize = 12.sp
                        )
                    }

                    HorizontalDivider(color = palette.border)

                    if (filteredItems.isEmpty()) {
                        Box(
                            modifier = Modifier.fillMaxWidth().height(120.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = strings.sheetFilterEmptyNotice,
                                color = palette.secondaryText,
                                fontSize = 13.sp
                            )
                        }
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f, fill = false)
                                .heightIn(min = 120.dp, max = 260.dp)
                        ) {
                            items(filteredItems, key = { it.value }) { item ->
                                val checked = selectionMap[item.value] == true
                                val isBlank = item.value.isEmpty()
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            hasEditedSelection = true
                                            selectionMap[item.value] = !checked
                                        }
                                        .padding(vertical = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Checkbox(
                                        checked = checked,
                                        onCheckedChange = {
                                            hasEditedSelection = true
                                            selectionMap[item.value] = it
                                        },
                                        colors = CheckboxDefaults.colors(checkedColor = filterAccent)
                                    )
                                    Text(
                                        text = if (isBlank) strings.sheetFilterBlanks else item.value,
                                        color = if (isBlank) palette.secondaryText else palette.primaryText,
                                        fontStyle = if (isBlank) FontStyle.Italic else FontStyle.Normal,
                                        fontSize = 13.sp,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = item.count.toString(),
                                        color = palette.secondaryText,
                                        fontSize = 12.sp
                                    )
                                }
                            }
                        }
                    }
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        ConditionOperatorDropdown(
                            selectedOp = condOps[0],
                            accentColor = filterAccent,
                            onSelect = {
                                condOps[0] = it
                                if (isValuelessConditionOperator(it)) condVals[0] = ""
                            },
                            modifier = Modifier.fillMaxWidth()
                        )
                        if (!isValuelessConditionOperator(condOps[0])) {
                            OutlinedTextField(
                                value = condVals[0],
                                onValueChange = { condVals[0] = it },
                                placeholder = { Text(strings.sheetCondValuePlaceholder, fontSize = 13.sp) },
                                singleLine = true,
                                trailingIcon = if (condVals[0].isNotEmpty()) {
                                    {
                                        IconButton(onClick = { condVals[0] = "" }, modifier = Modifier.size(32.dp)) {
                                            Icon(AppIcons.Close, contentDescription = null, modifier = Modifier.size(16.dp))
                                        }
                                    }
                                } else null,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }

                        Spacer(Modifier.height(2.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = strings.sheetCondSecondLabel,
                                color = palette.secondaryText,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(Modifier.width(8.dp))
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(palette.surfaceElevated)
                                    .border(1.dp, palette.border, RoundedCornerShape(8.dp))
                                    .padding(2.dp),
                                horizontalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                val andSel = condMatchAll
                                Text(
                                    text = strings.sheetCondAnd,
                                    color = if (andSel) filterAccent else palette.secondaryText,
                                    fontSize = 11.sp,
                                    fontWeight = if (andSel) FontWeight.Bold else FontWeight.Medium,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(if (andSel) filterAccent.copy(alpha = 0.18f) else Color.Transparent)
                                        .clickable(role = Role.RadioButton) { condMatchAll = true }
                                        .padding(horizontal = 10.dp, vertical = 4.dp)
                                )
                                Text(
                                    text = strings.sheetCondOr,
                                    color = if (!andSel) filterAccent else palette.secondaryText,
                                    fontSize = 11.sp,
                                    fontWeight = if (!andSel) FontWeight.Bold else FontWeight.Medium,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(if (!andSel) filterAccent.copy(alpha = 0.18f) else Color.Transparent)
                                        .clickable(role = Role.RadioButton) { condMatchAll = false }
                                        .padding(horizontal = 10.dp, vertical = 4.dp)
                                )
                            }
                        }

                        for (slotIdx in 1 until condOps.size) {
                            val slotOp = condOps[slotIdx]
                            val slotVal = condVals[slotIdx]
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                ConditionOperatorDropdown(
                                    selectedOp = slotOp,
                                    accentColor = filterAccent,
                                    onSelect = {
                                        condOps[slotIdx] = it
                                        if (isValuelessConditionOperator(it)) condVals[slotIdx] = ""
                                    },
                                    modifier = Modifier.weight(1f)
                                )
                                if (slotIdx >= 2) {
                                    IconButton(
                                        onClick = {
                                            if (slotIdx in condOps.indices && slotIdx in condVals.indices) {
                                                condOps.removeAt(slotIdx)
                                                condVals.removeAt(slotIdx)
                                            }
                                        },
                                        modifier = Modifier.size(34.dp)
                                    ) {
                                        Icon(
                                            AppIcons.Close,
                                            contentDescription = strings.closeBtn,
                                            tint = palette.secondaryText,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    }
                                }
                            }
                            if (!isValuelessConditionOperator(slotOp)) {
                                OutlinedTextField(
                                    value = slotVal,
                                    onValueChange = { condVals[slotIdx] = it },
                                    placeholder = { Text(strings.sheetCondValuePlaceholder, fontSize = 13.sp) },
                                    singleLine = true,
                                    trailingIcon = if (slotVal.isNotEmpty()) {
                                        {
                                            IconButton(onClick = { condVals[slotIdx] = "" }, modifier = Modifier.size(32.dp)) {
                                                Icon(AppIcons.Close, contentDescription = null, modifier = Modifier.size(16.dp))
                                            }
                                        }
                                    } else null,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                        val lastIdx = condOps.lastIndex
                        val canAddSlot = condOps.size < 4 && (isValuelessConditionOperator(condOps[lastIdx]) || condVals[lastIdx].isNotBlank())
                        if (canAddSlot) {
                            TextButton(
                                onClick = {
                                    condOps.add("notEqual")
                                    condVals.add("")
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    text = "+ ${strings.sheetFilterTabCondition}",
                                    color = filterAccent,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                    }
                }

                HorizontalDivider(color = palette.border)
                Spacer(Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (column.isFiltered || column.sortDir != 0) {
                        TextButton(onClick = onClearColumn) {
                            Text(strings.sheetFilterClearColumn, color = palette.secondaryText)
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = onDismiss) {
                        Text(strings.cancelBtn, color = palette.secondaryText)
                    }
                    val applyEnabled = if (activeTab == 0) {
                        !isSearchFiltered || filteredItems.isNotEmpty()
                    } else {
                        builtConditionCriteria.isNotEmpty() || column.hasCustomRule
                    }
                    Button(
                        enabled = applyEnabled,
                        onClick = {
                            if (activeTab == 1) {
                                onApplyCustomRule(condMatchAll, builtConditionCriteria)
                            } else if (isSearchFiltered) {
                                // Excel semantics: applying while search filter is active selects only checked search results.
                                val selectedSet = LinkedHashSet<String>()
                                for (item in filteredItems) {
                                    if (selectionMap[item.value] == true) selectedSet.add(item.value)
                                }
                                val allSelected = selectedSet.size == column.items.size && !column.truncated
                                onApplyValues(selectedSet, allSelected, false)
                            } else if (!hasEditedSelection && (column.hasCustomRule || column.hasCompositeOrExternalRule)) {
                                onDismiss()
                            } else if (column.truncated && truncatedKeepUnlisted) {
                                val excludedSet = LinkedHashSet<String>()
                                for (item in column.items) {
                                    if (selectionMap[item.value] != true) excludedSet.add(item.value)
                                }
                                onApplyValues(excludedSet, excludedSet.isEmpty(), true)
                            } else {
                                val selectedSet = LinkedHashSet<String>()
                                for (item in column.items) {
                                    if (selectionMap[item.value] == true) selectedSet.add(item.value)
                                }
                                val allSelected = selectedSet.size == column.items.size && !column.truncated
                                onApplyValues(selectedSet, allSelected, false)
                            }
                        }
                    ) {
                        Text(
                            text = if (activeTab == 0 && isSearchFiltered) {
                                "${strings.sheetFilterApply} ($filteredSelectedCount)"
                            } else {
                                strings.sheetFilterApply
                            }
                        )
                    }
                }
            }
        }
    }
}
