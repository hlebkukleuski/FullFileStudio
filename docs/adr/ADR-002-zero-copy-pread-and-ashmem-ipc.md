# ADR-002: Zero-Copy Positional I/O (`Os.pread`) & 16 KB-Aligned `SharedMemory` Tile IPC

- **Status:** Accepted
- **Date:** 2026-11-24

## Context

Two classic bottlenecks cause Android document and CAD viewers to stutter or crash on multi-hundred-megabyte files:

1. **Temp-File Copying & Stream Re-Reading:** Copying `content://` streams into `cacheDir` doubles storage I/O, triggers flash wear, fails inside `isolatedProcess="true"` (where `cacheDir` is inaccessible), and pollutes the Linux page cache.
2. **Binder Transaction Buffer Exhaustion (`TransactionTooLargeException`):** Android's per-process Binder mmap buffer is shared across all active transactions (~1 MB total). Returning `Bitmap` parcels or multi-megabyte 3D triangle arrays directly over AIDL fails or stalls under rapid pan/zoom tile requests.

## Decision

1. **Thread-Safe Positional Reads via `ZeroCacheReadableSource`:**
   All random-access engines read directly from the caller's `FileDescriptor` using stateless POSIX `Os.pread(fd, directByteBuffer, offset)` (with automatic `EINTR` retry and `FileChannel.read(buf, position)` fallback for synthetic descriptors). Because `pread` does not mutate the kernel file offset, concurrent tile renderers read different regions without seek locks. Sequential large-file scans invoke `posix_fadvise(..., POSIX_FADV_DONTNEED)` via `SecurityArena` to avoid evicting hot UI pages.
2. **16 KB-Aligned `PROT_READ`-Sealed `SharedMemory` (`ashmem`) Tile Arenas & Mesh Transport:**
   - **Persistent Double-Buffered 2D & Region Tile Arenas (`acquireTileArena` + `renderTileToArena` / `renderRegionTileToArena`):** Per session channel, `:render` allocates a 2-slot 16 KB-aligned `SharedMemory` ring, maps its persistent writable `ByteBuffer` once, and immediately seals future `mmap` calls on the kernel descriptor to `OsConstants.PROT_READ` (`F_SEAL_FUTURE_WRITE` / `ASHMEM_SET_PROT_MASK`) before returning the arena over Binder. `ProxyDocumentSession` in `:app` maps the arena `PROT_READ` once per session and reads alternating double-buffer slots at steady state with zero per-frame `SharedMemory.create`, `mmap`, `munmap`, or FD churn.
   - **One-Shot `PROT_READ`-Sealed 3D Mesh Transport (`exportMeshScene`):** Because `MeshScene` carries structured binary headers (vertex/index counts), `:app` allocates a one-shot 16 KB-aligned `SharedMemory` region once per 3D document open; `:render` encodes the geometry, unmaps its writable view, permanently seals the region `PROT_READ`, and closes its Binder-duplicated FD before `:app` copies an immutable private byte snapshot, unmaps the shared region, and decodes `hostMeshScene` for local rendering via `Mesh3dSurfaceViewport` (`TextureView` + `Gles30WindowContext` + `Gles30MeshRenderer`, with `Gles30OffscreenContext` and `SoftwareMeshRasterizer` fallbacks).
   - Inside `:render`, `IsolatedRenderService` reuses `ARGB_8888` bitmaps via `AdaptiveRingBitmapPool` (bounded to 24 MB, trimmed to zero on `closeSession` / `onTrimMemory`), eliminating per-tile bitmap GC churn.
   - For 3D scenes (`MeshSceneSource`), `getMeshSceneEncodedSize` enforces checked `Long` size bounds up to 256 MB before allocation.

## Consequences

- **Positive:** Multi-hundred-megabyte PDFs, archives, databases, and 3D scenes open instantaneously with O(1) startup memory and zero temp-file copies for seekable descriptors.
- **Positive:** Binder transactions carry only compact file descriptors and primitive coordinates (< 256 bytes per IPC call), completely eliminating `TransactionTooLargeException`.
- **Trade-off:** Callers must rigorously `SharedMemory.unmap(...)` and `close()` descriptors in `finally` blocks; this lifecycle is centralized in `ProxyDocumentSession` and `IsolatedRenderService` and verified under Robolectric IPC tests (`IsolatedRenderServiceIpcTest`).
