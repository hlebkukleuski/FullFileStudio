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

package me.hlebkukleuski.fullfilestudio.ui.reader

import android.net.Uri
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import me.hlebkukleuski.fullfilestudio.core.engine.DocumentSession

@Immutable
data class PersistedViewerState(
    val pageIndex: Int = 0,
    val sheetIndex: Int = 0,
    val zoomScale: Float = 1f,
    val panOffsetX: Float = 0f,
    val panOffsetY: Float = 0f,
    val orbitYaw: Float = 25f,
    val orbitPitch: Float = -20f,
    val orbitPanX: Float = 0f,
    val orbitPanY: Float = 0f,
    val orbitIs2dMode: Boolean? = null,
    val modelColorOverride: Int = 0,
    val reflowFontScale: Float = 1f,
    val htmlBrowserMode: Boolean? = null,
    val htmlZoomPercent: Int = 100,
    val isSearchVisible: Boolean = false,
    val searchQuery: String = ""
)

internal data class SessionStateFrame(
    val session: DocumentSession,
    val isArchive: Boolean,
    val archiveEntries: List<String>,
    val activeSessionId: Int,
    val viewerState: PersistedViewerState = PersistedViewerState(),
    val lastOpenedUri: Uri? = null
)

enum class UiErrorCategory {
    ACCESS_OR_SECURITY,
    CLOSED_LICENSE,
    PASSWORD_REQUIRED,
    FORMAT_STRUCTURE
}

@Immutable
data class StructuredUiError(
    val category: UiErrorCategory,
    val message: String,
    val allowHexFallback: Boolean = true
)

@Stable
data class ReaderUiState(
    val currentSession: DocumentSession? = null,
    val isArchiveSession: Boolean = false,
    val archiveEntries: List<String> = emptyList(),
    val activeSessionId: Int = -1,
    val hasSessionHistory: Boolean = false,
    val pendingUri: Uri? = null,
    val lastOpenedUri: Uri? = null,
    val structuredError: StructuredUiError? = null,
    val isBufferingFile: Boolean = false,
    val bufferingProgress: Float = 0f,
    val hasVirtualHexBackup: Boolean = false,
    val missingCompanionResources: List<String> = emptyList(),
    val viewerState: PersistedViewerState = PersistedViewerState()
) {
    val savedPageIndex: Int
        get() = viewerState.pageIndex

    val savedSheetIndex: Int
        get() = viewerState.sheetIndex
}

sealed interface ReaderUiAction {
    data class OpenUri(val uri: Uri, val password: String? = null) : ReaderUiAction
    data class OpenArchiveEntry(val entryName: String) : ReaderUiAction
    data class OpenHexFallback(val uri: Uri) : ReaderUiAction
    data object NavigateBack : ReaderUiAction
    data object DismissError : ReaderUiAction
    data class AttachCompanionTree(val treeUri: Uri) : ReaderUiAction
    data object DismissMissingCompanions : ReaderUiAction
    data class PageChanged(val pageIndex: Int) : ReaderUiAction
    data class SheetChanged(val sheetIndex: Int) : ReaderUiAction
    data class SyncViewerState(
        val viewerState: PersistedViewerState,
        val sourceSession: DocumentSession? = null
    ) : ReaderUiAction
}
