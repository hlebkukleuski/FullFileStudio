# FullFileStudio — Performance, Memory & Binary Hygiene

FullFileStudio is engineered for deterministic memory usage, zero main-thread disk I/O, 60/90/120 Hz viewport rendering, and Android 15+ 16 KB page-size compliance across multi-hundred-megabyte documents, archives, databases, and 3D CAD scenes.

---

## 1. Zero-Copy Positional I/O & Linux Page-Cache Discipline

| Subsystem | Implementation | Memory / Latency Guarantee |
| :--- | :--- | :--- |
| **Random-Access Reads** | `ZeroCacheReadableSource` (`Os.pread` + `EINTR` retry + `FileChannel` fallback) | Stateless thread-safe reads without seek locks or temporary `cacheDir` copies on seekable `content://` / `file://` descriptors |
| **Sequential Eviction Hints** | `SecurityArena.safeFadviseDontNeed` (`posix_fadvise(..., POSIX_FADV_DONTNEED)`) | Advises the Linux kernel to drop one-time sequential scan pages instead of evicting hot UI pages |
| **Isolated Scratch Storage** | `ScratchFiles` (`Os.memfd_create` with `MFD_CLOEXEC`) | Zero filesystem footprint inside `isolatedProcess="true"`; descriptors close deterministically when sessions end |
| **Tile Coordinate Keys** | `@JvmInline value class PackedTileKey(val raw: Long)` | Zero heap boxing for 4-field `(pageIndex [20b], zoomPermille [14b], tileX [15b signed], tileY [15b signed])` keys in `ViewerTileGridCache` |

---

## 2. Bounded Cross-Process Tile & Mesh Pipeline

Rendering occurs out-of-process inside `:render` (`IsolatedRenderService`) to isolate the UI heap from parser allocations:

1. **Reusable Render Target Pool (`AdaptiveRingBitmapPool`):**
   - Pools `ARGB_8888` bitmaps inside `:render` with a hard ceiling of **24 MB** (`MAX_POOL_BYTES`).
   - Automatically evicts all pooled bitmaps (`trimToZero()`) when the last session closes or when Android dispatches `TRIM_MEMORY_RUNNING_LOW` / `TRIM_MEMORY_UI_HIDDEN`.
2. **Persistent Double-Buffered `PROT_READ` `SharedMemory` (`ashmem`) Tile Arenas & `512x512` Region Grid:**
   - For 2D overview frames (`renderTileToArena`) and `512x512` zoomed region cells (`renderRegionTileToArena`), `IsolatedRenderService` allocates one persistent 2-slot 16 KB-aligned `SharedMemory` ring per session channel (`acquireTileArena`), pre-maps its writable `ByteBuffer` once, and immediately seals future `mmap` calls on the kernel descriptor to `OsConstants.PROT_READ` (`F_SEAL_FUTURE_WRITE` / `ASHMEM_SET_PROT_MASK`) before returning the arena over Binder. `ProxyDocumentSession` in `:app` maps `PROT_READ` once per session and reads alternating double-buffer slots (`0` / `1`) across thousands of scroll/zoom frames with **zero steady-state `SharedMemory.create`, `mmap`, `munmap`, or FD churn**.
   - Exported 3D `MeshScene` payloads (`exportMeshScene`) use a one-shot 16 KB-aligned `SharedMemory` region unmapped inside `:render` prior to `PROT_READ` sealing and copied once into a private `:app` snapshot buffer before `MeshSceneCodec.decode` runs, then rendered directly to an EGL14 window surface in `:app` (`Mesh3dSurfaceViewport` + `TextureView` + `Gles30WindowContext` + `Gles30MeshRenderer` reusing static bucket topology across `glBufferSubData` animation updates and calling `eglSwapBuffers()` on a dedicated GL thread with zero per-frame `glReadPixels`, with `SoftwareMeshRasterizer` fallback).
   - Tabular and document engines operate over windowed or sparse structures: `SqliteReader` reads 8-byte leaf headers when indexing B-tree milestones and overlays live `-wal` companions via `Os.pread`; `DbfWindowedRowList`, `JsonLinesWindowedRowList` (bounded up to `2,000,000` JSONL lines or `100,000` JSON array elements), `BsonWindowedRowList` (full BSON 1.1 type coverage, bounded up to `2,000,000` documents), `ParquetReader`, `DuckDbReader`, and `RealmReader` expose lazy block-cached `AbstractList` views; `OoxmlSpreadsheetSession` backs ECMA-376 (`1,048,576 × 16,384`) sheets with `SparseSheetGrid`; `DocxReader` loads `.docx` parts on demand from the ZIP Central Directory; and `PaddleOcrManager` runs on demand using 2x2 overlapping DBNet tiling on high-resolution rasters (`>= 1920 px`) plus Sauvola integral binarization fallback.
   - At zoom levels `>= 1.6x`, `TiledZoomableCanvas` retains the `1x` page overview bitmap for zero-blanking pan responsiveness and renders visible `512x512` high-DPI cells via `DocumentSession.renderRegionTile(..., referenceWidth = overviewW, referenceHeight = overviewH, zoomPermille = 2200..8000)` into `ViewerTileGridCache` (`LongSparseArray<Bitmap>`, bounded to 24 tiles) keyed by `PackedTileKey`, preserving exact overview layout/margins and document dimensions across all engines.
   - Avoids Android's shared ~1 MB Binder transaction buffer (`TransactionTooLargeException` is structurally impossible for pixel tiles and exported 3D `MeshScene` buffers).

---

## 3. Jetpack Compose Stability, Settled State Persistence & Compiler Metrics

Compose Compiler reports and metrics are emitted automatically on every `:app` compilation into `app/build/compose_compiler/<variant>/`:

- **Compose Compiler Configuration (`app/build.gradle.kts` + Kotlin `2.4.21` defaults):**
  - Strong Skipping, Intrinsic Remember, Non-Skipping Group Optimization, and Pausable Composition run with Kotlin `2.4.21` defaults alongside automated compiler reports/metrics output
- **Explicit Stability Contracts (`@Immutable` / `@Stable`):**
  - UI UDF & viewer state holders: `@Stable ReaderUiState`, `@Immutable PersistedViewerState`, `@Immutable StructuredUiError`, `@Stable AppContainer`, `@Stable IsolatedRenderClient`, `@Stable ViewerCanvasController`, `@Stable BitmapGestureContext`, `@Stable ViewerTileGridCache`
  - Settings, i18n & theming: `@Stable AppSettingsManager`, `@Immutable AppStrings`, `@Immutable AppPalette`, `@Immutable ActiveAudioDeviceCapabilities`
  - Bootstrap & update models: `@Stable FirstLaunchEngineBootstrapper`, `@Stable StandaloneUpdateManager`, `@Immutable StandaloneReleaseInfo`, `@Immutable StandaloneUpdateUiState`
- **Zero-Churn Gesture & Settled State Persistence:**
  - `TiledZoomableCanvas` (`ViewerRenderPipelines` + `ViewerActionCoordinators`) keeps 60/90/120 Hz pan, pinch-zoom, fling, and 3D orbit state inside local Compose/Snapshot state; `ObserveSettledViewerStatePersistence` debounces `SavedStateHandle` writes until gestures/flings/animations settle (`350 ms` idle) with synchronous flush on `ON_STOP` and `onDispose`, while `ReaderViewModel.writePersistedViewerStateDiff` updates process-death restoration state without re-emitting root `ReaderUiState`.
- **High-Refresh Display Negotiation:**
  - `MainActivity` and `detectMaxDisplayRefreshRate(context)` (`AudioDeviceCapabilities.kt`) query `Display.supportedModes` to unlock 90 Hz / 120 Hz rendering (`window.attributes.preferredDisplayModeId`) when configured by the user.

---

## 4. Device-Captured ART Baseline Profile (`baseline-prof.txt`)

- `app/src/main/baseline-prof.txt` contains **11,000+ pure ART Human-Readable Format (HRF) rules** captured directly on an Android 37 (`arm64-v8a`, `16 KB` page size) runtime from a clean package install (`adb uninstall` -> cold `MainActivity` launch -> `ProfileSaver` flush -> `cmd package dump-profiles --dump-classes-and-methods`), covering Jetpack Compose, AndroidX Activity/Lifecycle, Kotlin Coroutines, and first-party cold-startup rules without scripted flag inflation.
- **Syntax & Bytecode Verification Gate:** Unit test `AppSecurityAndLocaleTest.baselineProfileHasValidArtSyntaxAndCoversComposeFrameworkAndFirstPartyClasses` validates ART HRF syntax across all rules, asserts Jetpack Compose / AndroidX / Coroutines / FullFileStudio coverage, and verifies first-party method descriptors directly against compiled `.class` constant pools.
- **Release Packaging Gate:** `scripts/verify_play_isolation_and_alignment.py` (wired into Gradle via `:app:verifyReleaseBinaryCompliance`) verifies that `assets/dexopt/baseline.prof` and `assets/dexopt/baseline.profm` are compiled into `app-googlePlay-release.apk`, `BUNDLE-METADATA/com.android.tools.build.profiles/baseline.prof` is present in `app-googlePlay-release.aab`, and `apksigner` rejects unsigned or `Android Debug`-signed release APKs.

---

## 5. Android 15+ 16 KB ELF Page Alignment, ABI Slimming & Native Hardening

`core/security/src/main/cpp/CMakeLists.txt` compiles `libfullfilestudio_security.so` (C++20) with:

- `-Wall -Wextra -Werror -Wunused-function -Wunused-parameter` and `-U_FORTIFY_SOURCE -D_FORTIFY_SOURCE=3` — zero-warning native compilation with level-3 libc buffer fortification.
- `-Wl,-z,max-page-size=16384` — enforces 16 KB (`0x4000`) `PT_LOAD` ELF segment alignment for Android 15/16/17+ 16 KB page-size devices.
- `-Wl,-z,relro,-z,now` and `-Wl,-z,noexecstack` — full RELRO and non-executable stack.
- `-flto=thin` and `-fsanitize=cfi` (64-bit targets, plus `-fsanitize=shadow-call-stack` on `arm64-v8a` and `-fstack-protector-strong`) — Link-Time Optimization, Shadow Call Stack, and Control-Flow Integrity.
- Uncompressed (`ZIP_STORED`) `.so` packaging in APKs for direct kernel `mmap` without extraction overhead, verified both in JUnit (`IsolatedRenderServiceIpcTest.nativeCmakeAndBuiltSharedLibrariesEnforce16KbElfPageAlignment`) and on release APKs (`scripts/verify_play_isolation_and_alignment.py`).
- **Release ABI Hygiene:** Release builds package `arm64-v8a` native libraries by default (`-PincludeX86_64Release=true` opt-in for x86_64 desktop/emulator targets), eliminating ~106 MB of unused 32-bit/emulator `libonnxruntime.so` duplicates from standalone APKs while App Bundles deliver per-device ABI splits automatically.

---

## 6. Debug `StrictMode` Enforcement

In debug builds (`BuildConfig.DEBUG && !Process.isIsolated()`), `FullFileStudioApp.installDebugStrictMode()` activates:

- **`StrictMode.ThreadPolicy`:** Detects accidental disk reads, disk writes, network calls, and custom slow calls on the UI main thread (`penaltyLog()`).
- **`StrictMode.VmPolicy`:** Detects leaked `Closeable` / `ParcelFileDescriptor` / SQLite cursors, leaked Activity/Service instances, and `file://` URI exposure (`penaltyLog()`).
