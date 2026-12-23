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

package me.hlebkukleuski.fullfilestudio.core.engine;

import android.os.ParcelFileDescriptor;
import android.os.SharedMemory;
import me.hlebkukleuski.fullfilestudio.core.engine.ISessionStateCallback;

interface IIsolatedEngineService {
    int openSession(in ParcelFileDescriptor pfd, String extension);
    SharedMemory acquireTileArena(int sessionId, boolean regionChannel, int minSlotBytes);
    int renderTileToArena(int sessionId, int pageIndex, int tileX, int tileY, int zoomPermille, int width, int height);
    int renderRegionTileToArena(int sessionId, int pageIndex, int tileCenterX, int tileCenterY, int referenceWidth, int referenceHeight, int zoomPermille, int tileWidth, int tileHeight);
    boolean renderTile(int sessionId, int pageIndex, int tileX, int tileY, int zoomPermille, int width, int height, in SharedMemory sharedMemory);
    boolean renderRegionTile(int sessionId, int pageIndex, int tileCenterX, int tileCenterY, int referenceWidth, int referenceHeight, int zoomPermille, int tileWidth, int tileHeight, in SharedMemory sharedMemory);
    void configureRenderOptions(int sessionId, boolean isLightTheme, int localeOrdinal, int slideAnimationStep, int illustrationOnlyIndex);
    long search(int sessionId, String query, int startPage);
    void closeSession(int sessionId);
    int getPageCount(int sessionId);
    boolean is3dSession(int sessionId);
    int getMeshSceneEncodedSize(int sessionId);
    boolean exportMeshScene(int sessionId, in SharedMemory sharedMemory);
    String getPageText(int sessionId, int pageIndex);
    float getDocumentWidth(int sessionId);
    float getDocumentHeight(int sessionId);

    void registerSessionStateCallback(int sessionId, ISessionStateCallback callback);
    long getStateVersion(int sessionId);
    String getLastError(int sessionId);
    String[] getMissingResources(int sessionId);
    boolean provideResource(int sessionId, String name, in ParcelFileDescriptor pfd);
    boolean applyProvidedResources(int sessionId);

    boolean isArchiveSession(int sessionId);
    String[] getArchiveEntries(int sessionId);
    ParcelFileDescriptor openVirtualFile(int sessionId, String entryPath);

    String[] getSheetNames(int sessionId);
    int getActiveSheetIndex(int sessionId);
    void setActiveSheetIndex(int sessionId, int index);
    float[] getColumnWidths(int sessionId);
    String getCellText(int sessionId, int row, int col);
    String getSelectedRangeText(int sessionId, int startRow, int startCol, int endRow, int endCol);
    float[] getRowHeights(int sessionId);
    int openSessionWithPassword(in ParcelFileDescriptor pfd, String extension, String password);
    boolean isCopyRestricted(int sessionId);
    String getResolvedExtension(int sessionId);
    String probeMediaFile(in ParcelFileDescriptor pfd, String extensionHint);
    SharedMemory parseAviIndexIsolated(in ParcelFileDescriptor pfd);
    SharedMemory extractSubtitlesIsolated(in ParcelFileDescriptor pfd, String extensionHint);
    SharedMemory parseExternalSubtitlesIsolated(in ParcelFileDescriptor pfd, String nameHint);
    SharedMemory exportPageTextSharedMemory(int sessionId, int pageIndex);
    void releasePageTextSharedMemory(int sessionId);
    String getSheetFilterStateJson(int sessionId);
    String getSheetFilterColumnValuesJson(int sessionId, int col);
    boolean applySheetFilterCommand(int sessionId, String commandJson);
    void configure3dCamera(int sessionId, float panX, float panY, boolean isOrtho2d, int modelColorOverride);
    int get3dSceneCapabilities(int sessionId);
    SharedMemory decodeImageBlobIsolated(in SharedMemory encodedBytes, int maxDimension);
}
