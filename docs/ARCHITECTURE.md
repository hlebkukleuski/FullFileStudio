# FullFileStudio — System Architecture

**FullFileStudio** is an offline, multi-process universal file reader and inspector for Android 11+ (`minSdk = 30`, `targetSdk = 37`, Kotlin `2.4.21`, Java `25` build toolchain, C++20 NDK). Document, spreadsheet, presentation, CAD/3D, archive, database, raster/HEIC/AVIF image, and media metadata/subtitle streams are parsed out-of-process inside an unprivileged Linux sandbox (`android:isolatedProcess="true"` + `seccomp-bpf`), while rendered `PROT_READ` tiles and 3D geometry cross the process boundary via 16 KB-aligned kernel `SharedMemory` (`ashmem`). Interactive 3D CAD meshes render directly to an EGL14 `TextureView` window surface (`Gles30WindowContext`), and live audio/video playback (`HybridMediaPlayer` / `AudioTrack` in `:core:engine-media`) runs in `:app` strictly after out-of-process DRM and header screening.

---

## 1. Multi-Process Security & Rendering Boundary

```mermaid
flowchart LR
    subgraph UI["UI Process (:app)"]
        Act["MainActivity"]
        VM["ReaderViewModel\n(UDF + SavedStateHandle)"]
        URI["DocumentIntentResolver\n(Canonical Path & Symlink Guard)"]
        Canvas["TiledZoomableCanvas\n(60/90/120 Hz + Mesh3dSurfaceViewport)"]
        Proxy["ProxyDocumentSession\n(+ Gles30WindowContext / Gles30MeshRenderer)"]
        OCR["PaddleOcrManager\n(Local ONNX Runtime)"]
    end

    subgraph IPC["Kernel IPC Boundary"]
        AIDL["AIDL IIsolatedEngineService\n(Read-Only FD + Coordinates)"]
        Ashmem["16 KB-Aligned SharedMemory\n(PROT_READ-Sealed ARGB_8888 Tiles & 3D Meshes)"]
    end

    subgraph Render["Isolated Process (:render)\nandroid:isolatedProcess=true\nseccomp-bpf Active | Zero Storage | Zero Network"]
        Svc["IsolatedRenderService"]
        Gate["FileSignatureDetector\n+ LegalLicensePolicy\n+ MaliciousHeaderSanitizer"]
        Pool["AdaptiveRingBitmapPool\n(<= 24 MB Reusable ARGB_8888)"]
        IO["ZeroCacheReadableSource\n(Stateless Os.pread + posix_fadvise)"]
        Engines["Format Engines\n(Document / Office / CAD / Archive / DB / GPL / HEX)"]
    end

    Act --> VM
    VM --> URI
    VM --> Canvas
    Canvas --> Proxy
    Canvas --> OCR
    Proxy <--> AIDL
    Proxy <--> Ashmem
    AIDL <--> Svc
    Ashmem <--> Svc
    Svc --> Gate
    Gate --> Engines
    Svc --> Pool
    Engines --> IO
```

### Defense-in-Depth Layers

1. **URI, FIFO, Companion & Sandbox Escape Prevention (`DocumentIntentResolver`):**
   Incoming `content://` and `file://` URIs are opened strictly read-only. Local `file://` paths are opened with `O_RDONLY | O_NONBLOCK | O_CLOEXEC`, verified via `Os.fstat` (`S_ISREG` required — blocking named pipes/FIFOs and character devices are rejected immediately), cleared of `O_NONBLOCK` via `Os.fcntlInt(F_SETFL)` on the same open file description, wrapped via `ParcelFileDescriptor.dup` without reopening by path, and checked against canonical paths and `/proc/self/fd/<n>` symlinks so an attacker-crafted intent cannot trick the app into reading its own private sandbox (`dataDir` or `deviceProtectedDataDir`) or hanging an I/O thread. Companion resources requested by `:render` sessions (such as SQLite `-wal`/`-shm` journals, 3D scene assets, and SVG external images) are resolved with identical canonical/tree validation across both `file://` directories and SAF `content://` trees; external subtitle files (`.srt`, `.ass`, `.ssa`, `.vtt`, `.sbv`, `.sub`, `.lrc`) are loaded via the explicit user file picker.
2. **Kernel UID + `seccomp-bpf` Isolation (`IsolatedRenderService` + `SecurityArena`):**
   The `:render` service runs under an ephemeral Android isolated UID with zero filesystem permissions and zero network sockets. On startup, `native_security_arena.cpp` (compiled with `-Wall -Wextra -Werror`) pre-initializes logging, enforces `PR_SET_NO_NEW_PRIVS`, and installs a `seccomp-bpf` filter trapping `execve`, `execveat`, `socket` (all domains including `AF_UNIX`), `socketpair`, `connect`, `bind`, `listen`, `accept4`/`accept`, `sendto`, `recvfrom`, `sendmsg`, `recvmsg`, `sendmmsg`, `recvmmsg`, `setsockopt`, `getsockopt`, and `ptrace` with `EPERM` (verified at install time against `socket(AF_INET)`, `socket(AF_UNIX)`, and `connect(-1, ...)`).
3. **Out-of-Process Header Triage, Media/Subtitle Isolation, XML Prolog Gate & DRM Policy (`IsolatedRenderService` + `MaliciousHeaderSanitizer` + `XmlSecurity`):**
   - `:app` (`ReaderViewModel`) performs only a constant-space 576-byte `Os.pread` signature check to recognize host-played media streams; container detection (`FileSignatureDetector`), ZIP Central Directory + Local File Header fallback traversal, deflate/gzip/HTML payload inspection (`MaliciousHeaderSanitizer`), media DRM/metadata probing (`probeMediaFile`), AVI index building (`parseAviIndexIsolated`), and embedded/external subtitle parsing (`extractSubtitlesIsolated`, `parseExternalSubtitlesIsolated`) execute inside `:render` via `IIsolatedEngineService` (falling back to local parsing only if the isolated bridge is unavailable).
   - `LegalLicensePolicy` and `MediaDrmDetector` block proprietary DRM-encrypted containers (`Kindle KFX/DRM`, `Office IRM/RMS`, `DRM EPUB`, `DRM PDF`, encrypted/DRM media) and enforce PDF `/P` copy-restriction flags.
   - `XmlSecurity` decodes prolog streams through `CharsetDecoder` (`UTF-8`, `UTF-16LE/BE`, `UTF-32LE/BE` with or without BOM), halts prolog inspection in `O(1)` memory once the root `<Name` start-tag opens, validates XML 1.0 §4.5 codepoints including surrogate pairs inside numeric character references, forbids all `SYSTEM` DTDs, and wraps `XmlPullParser` in single-pass `PrologCheckingReader` + `EnforcingXmlPullParser` enforcement. All XML pull and DOM parsing across the repository routes exclusively through `XmlSecurity` (verified at build time by `CodeQualityConventionPlugin`).
4. **Crash Containment & Automatic Rebind (`AndroidIsolatedRenderClient`):**
   If a malformed multi-gigabyte file triggers a native abort or `OutOfMemoryError` inside `:render`, the UI process remains unaffected, surfaces a localized `StructuredUiError`, and automatically re-establishes the service binding.

---

## 2. 10-Module Directed Acyclic Graph (DAG)

All modules share centralized build conventions via the `build-logic` included build (`fullfilestudio.android.application`, `fullfilestudio.android.library`, `fullfilestudio.quality`), enforcing `allWarningsAsErrors = true` (`-Werror`), zero split-packages (`verifyZeroSplitPackages`), and package-to-directory parity (`verifyModuleArchitecture`).

```mermaid
flowchart TD
    App[":app\nCompose UI, UDF ReaderViewModel,\nIsolatedRenderService, ONNX OCR"]

    subgraph Features["Feature Modules"]
        Office[":features:office\nXLSX, XLSB, ODS, PPTX, ODP, CSV/TSV"]
        Cad[":features:cadvector\nUSD, glTF/Draco/meshopt, DAE, STEP,\nIGES, DXF, STL, OBJ, 3MF, PLY, 3DS"]
        Arc[":features:archives\nZIP, 7Z, RAR4/5, TAR, GZ, BZ2, XZ, ISO"]
        Gpl[":features:gpl-engines\nStrictly GPL-3.0-or-later:\nBLEND, FBX, DjVu, DWG/ACIS, MOBI, MDB/ACCDB"]
    end

    subgraph Core["Non-GPL Core Modules"]
        Doc[":core:engine-document\nPDF, DOC/DOCX/ODT/RTF, XLS, PPT, ONE,\nSVG (MPL-2.0), GLES30 Mesh, Fonts, Images"]
        Db[":core:engine-database\nSQLite, DuckDB, Realm, Parquet, DBF, HEX"]
        Media[":core:engine-media\nHybridMediaPlayer, ADPCM, AVI Demux,\nText & Graphical (PGS/VobSub/DVB) Subs"]
        Sec[":core:security\nC++20 seccomp/fadvise/NEON,\nZeroCacheReadableSource, CompressionCodecs"]
        Api[":core:engine-api\nAIDL Contracts, DocumentSession,\nFileSignatureDetector, SPI Bridges"]
    end

    App --> Office
    App --> Cad
    App --> Arc
    App --> Gpl
    App --> Doc
    App --> Db
    App --> Media
    App --> Sec
    App --> Api

    Office --> Doc
    Office --> Sec
    Office --> Api

    Cad --> Doc
    Cad --> Sec
    Cad --> Api

    Arc --> Doc
    Arc --> Sec
    Arc --> Api

    Gpl --> Cad
    Gpl --> Doc
    Gpl --> Db
    Gpl --> Sec
    Gpl --> Api

    Doc --> Sec
    Doc --> Api
    Db --> Sec
    Db --> Api
    Media --> Sec
    Media --> Api
    Sec --> Api
```

### GPL Copyleft Isolation Boundary

Non-GPL modules (`:core:*`, `:features:office`, `:features:cadvector`, `:features:archives`) have **zero compile-time dependencies** on `:features:gpl-engines`. Optional GPL-derived format support (`BLEND`, `FBX`, `DjVu`, `DWG/ACIS`, `MOBI/AZW3`, `MDB/ACCDB`) is wired inward via SPI interfaces (`GplCoreEngineBridge` in `me.hlebkukleuski.fullfilestudio.core.engine.bridge` inside `:core:engine-api`, and `GplCad3dBridge` in `me.hlebkukleuski.fullfilestudio.feature.cadvector` inside `:features:cadvector`). Removing `:features:gpl-engines` from `app/build.gradle.kts` yields a build containing solely first-party author-owned code and permissively licensed (`Apache-2.0` / `MIT` / `BSD-2-Clause` / `TOST-1.0` / file-level `MPL-2.0`) components; see [LICENSING.md](../LICENSING.md).

---

## 3. Unidirectional Data Flow (UDF) & Dependency Injection

```mermaid
sequenceDiagram
    participant User as Compose UI (ReaderRootScreen)
    participant VM as ReaderViewModel (SavedStateHandle)
    participant Resolver as DocumentIntentResolver
    participant IPC as IsolatedRenderClient (:render)

    User->>VM: dispatch(ReaderUiAction.OpenUri(uri))
    VM->>VM: Persist uri in SavedStateHandle
    VM->>Resolver: validateAndOpenReadOnly(uri)
    Resolver-->>VM: Validated ParcelFileDescriptor + ext
    VM->>IPC: openSessionWithPassword(pfd, ext, password)
    IPC-->>VM: sessionId / ProxyDocumentSession
    VM-->>User: Emit @Stable ReaderUiState(activeSession, initialViewerState)
    User->>VM: Settled / ON_STOP dispatch(ReaderUiAction.SyncViewerState(viewerState))
    VM->>VM: Write diff keys to SavedStateHandle without re-emitting root ReaderUiState
```

- **Constructor-Injected `AppContainer`:** `FullFileStudioApp` initializes a single `DefaultAppContainer` providing `AppSettingsManager`, `IsolatedRenderClient`, `DocumentIntentResolver`, `FirstLaunchEngineBootstrapper`, and flavor-specific `StandaloneUpdateManager`.
- **Zero Framework Coupling in `ReaderViewModel`:** `ReaderViewModel` extends `androidx.lifecycle.ViewModel` (not `AndroidViewModel`), enabling fast deterministic unit tests (`ReaderViewModelAndIntentTest`) covering URI routing, archive virtual-FD back-stack traversal, password retry flows, and OS process-death state restoration.

---

## 4. Compile-Time Flavor Isolation (`googlePlay` vs `standalone`)

| Capability | `googlePlay` Flavor | `standalone` Flavor |
| :--- | :--- | :--- |
| `INTERNET` / `ACCESS_NETWORK_STATE` | Stripped via `tools:node="remove"` | `INTERNET` & `ACCESS_NETWORK_STATE` enabled for GitHub Releases check |
| `REQUEST_INSTALL_PACKAGES` | Stripped & absent from DEX | Declared for user-approved APK upgrade |
| `StandaloneUpdateManager` | Offline no-op (`BuildConfig.ALLOW_CUSTOM_SERVER_DOWNLOADS == false`) | TLS 1.3 AEAD + Conscrypt 3-arg host-scoped SPKI CA pinning + mandatory APK SHA-256 + `GET_SIGNING_CERTIFICATES` key match |
| `FileProvider` (`file_paths.xml`) | Absent | Scoped strictly to `updates/` cache subdir |
| CI Binary Gate | Verified by `scripts/verify_play_isolation_and_alignment.py` | Built & signed alongside Play artifacts |

- **Accessibility & Vector Iconography (`AppIcons` + `AppStrings`):** UI navigation, media HUD controls, and dialogs use Material Compose `ImageVector` assets (`ui/icons/AppIcons.kt`), 48 dp touch targets, non-decorative localized labels (`AppStrings`), and TalkBack semantics on document canvases and 3D viewports.
- **Verification & CI Commands:** Because `:app` declares `googlePlay` and `standalone` product flavors, full test verification runs `./gradlew testDebugUnitTest :app:testGooglePlayDebugUnitTest :app:testStandaloneDebugUnitTest --no-daemon` alongside `verifyZeroSplitPackages` and `:module:verifyModuleArchitecture` across all 10 modules.

---

## 5. Architecture Decision Records

- [ADR-001: Unprivileged Isolated Process & `seccomp-bpf` Sandbox](adr/ADR-001-isolated-process-seccomp-sandbox.md)
- [ADR-002: Zero-Copy Positional I/O (`Os.pread`) & 16 KB `SharedMemory` Tile IPC](adr/ADR-002-zero-copy-pread-and-ashmem-ipc.md)
- [ADR-003: Source-Set Isolation Between `googlePlay` and `standalone` Product Flavors](adr/ADR-003-play-store-vs-standalone-flavor-isolation.md)
- [ADR-004: Physical Module Isolation of GPL-Derived Engines & Dual-Licensing Architecture](adr/ADR-004-gpl-module-boundary-and-dual-licensing.md)
- [ADR-005: 10-Module Directed Acyclic Graph & `build-logic` Gradle Convention Plugins](adr/ADR-005-multi-module-dag-and-convention-plugins.md)
- [ADR-006: Unidirectional Data Flow (`ReaderViewModel` + `SavedStateHandle`) & 120 Hz Tile Canvas](adr/ADR-006-unidirectional-data-flow-and-120fps-canvas.md)
