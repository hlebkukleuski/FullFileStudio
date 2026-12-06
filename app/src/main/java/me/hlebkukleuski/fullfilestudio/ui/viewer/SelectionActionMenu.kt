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

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.Rect as AndroidRect
import android.os.Build
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalView
import kotlin.math.roundToInt
import me.hlebkukleuski.fullfilestudio.ui.i18n.AppStrings

@Stable
class SelectionMenuActions(
    val selectedText: () -> String,
    val onCopy: () -> Unit,
    val onSelectAll: (() -> Unit)? = null,
    val onFindInDocument: ((String) -> Unit)? = null
)

@Stable
class SelectionActionMenu internal constructor(
    private val view: View,
    private val stringsProvider: () -> AppStrings
) {
    var isShown by mutableStateOf(false)
        private set

    private var actionMode: ActionMode? = null
    private val contentRect = AndroidRect()
    private var actions: SelectionMenuActions? = null
    private var processTextTargets: List<ResolveInfo> = emptyList()

    fun show(rectInRoot: Rect, menuActions: SelectionMenuActions) {
        actions = menuActions
        contentRect.set(
            rectInRoot.left.roundToInt(),
            rectInRoot.top.roundToInt(),
            rectInRoot.right.roundToInt().coerceAtLeast(rectInRoot.left.roundToInt() + 1),
            rectInRoot.bottom.roundToInt().coerceAtLeast(rectInRoot.top.roundToInt() + 1)
        )
        val existing = actionMode
        if (existing != null) {
            existing.invalidate()
            existing.invalidateContentRect()
            return
        }
        actionMode = view.startActionMode(callback, ActionMode.TYPE_FLOATING)
        isShown = actionMode != null
    }

    fun hide() {
        val mode = actionMode
        actionMode = null
        isShown = false
        mode?.finish()
    }

    private val callback = object : ActionMode.Callback2() {
        override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean = populate(menu)

        override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
            menu.clear()
            return populate(menu)
        }

        override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
            val current = actions ?: return false
            when (item.itemId) {
                ITEM_COPY -> {
                    current.onCopy()
                    hide()
                }
                ITEM_SELECT_ALL -> {
                    current.onSelectAll?.invoke()
                }
                ITEM_SHARE -> {
                    val text = current.selectedText()
                    if (text.isNotBlank()) {
                        val send = Intent(Intent.ACTION_SEND)
                            .setType("text/plain")
                            .putExtra(Intent.EXTRA_TEXT, text)
                        startSafely(Intent.createChooser(send, null))
                    }
                    hide()
                }
                ITEM_FIND -> {
                    val text = current.selectedText().trim()
                    if (text.isNotEmpty()) current.onFindInDocument?.invoke(text.take(MAX_FIND_QUERY_LENGTH))
                    hide()
                }
                else -> {
                    val target = processTextTargets.getOrNull(item.itemId - ITEM_PROCESS_TEXT_BASE) ?: return false
                    val text = current.selectedText()
                    if (text.isNotBlank()) {
                        val intent = Intent(Intent.ACTION_PROCESS_TEXT)
                            .setType("text/plain")
                            .setClassName(target.activityInfo.packageName, target.activityInfo.name)
                            .putExtra(Intent.EXTRA_PROCESS_TEXT, text)
                            .putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
                        startSafely(intent)
                    }
                    hide()
                }
            }
            return true
        }

        override fun onDestroyActionMode(mode: ActionMode) {
            if (actionMode === mode || actionMode == null) {
                actionMode = null
                isShown = false
            }
        }

        override fun onGetContentRect(mode: ActionMode, view: View, outRect: AndroidRect) {
            outRect.set(contentRect)
        }
    }

    private fun populate(menu: Menu): Boolean {
        val current = actions ?: return false
        val strings = stringsProvider()
        var order = 0
        menu.add(Menu.NONE, ITEM_COPY, order++, strings.copyActionButton)
            .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        if (current.onSelectAll != null) {
            menu.add(Menu.NONE, ITEM_SELECT_ALL, order++, strings.selectAllActionButton)
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        }
        menu.add(Menu.NONE, ITEM_SHARE, order++, strings.shareActionButton)
            .setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
        if (current.onFindInDocument != null) {
            menu.add(Menu.NONE, ITEM_FIND, order++, strings.findInDocumentAction)
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
        }
        processTextTargets = queryProcessTextTargets()
        processTextTargets.forEachIndexed { index, info ->
            val label = info.loadLabel(view.context.packageManager).toString()
            if (label.isNotBlank()) {
                menu.add(Menu.NONE, ITEM_PROCESS_TEXT_BASE + index, order++, label)
                    .setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
            }
        }
        return true
    }

    private fun queryProcessTextTargets(): List<ResolveInfo> {
        val pm = view.context.packageManager
        val probe = Intent(Intent.ACTION_PROCESS_TEXT).setType("text/plain")
        val own = view.context.packageName
        return try {
            val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(probe, PackageManager.ResolveInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(probe, 0)
            }
            resolved
                .filter { it.activityInfo != null && it.activityInfo.exported && it.activityInfo.packageName != own }
                .take(MAX_PROCESS_TEXT_ITEMS)
        } catch (_: RuntimeException) {
            emptyList()
        }
    }

    private fun startSafely(intent: Intent) {
        try {
            view.context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: ActivityNotFoundException) {
        } catch (_: SecurityException) {
        }
    }

    private companion object {
        const val ITEM_COPY = 1
        const val ITEM_SELECT_ALL = 2
        const val ITEM_SHARE = 3
        const val ITEM_FIND = 4
        const val ITEM_PROCESS_TEXT_BASE = 100
        const val MAX_PROCESS_TEXT_ITEMS = 8
        const val MAX_FIND_QUERY_LENGTH = 120
    }
}

@Composable
fun rememberSelectionActionMenu(strings: AppStrings): SelectionActionMenu {
    val view = LocalView.current
    val latestStrings = androidx.compose.runtime.rememberUpdatedState(strings)
    val menu = remember(view) { SelectionActionMenu(view) { latestStrings.value } }
    DisposableEffect(menu) {
        onDispose { menu.hide() }
    }
    return menu
}
