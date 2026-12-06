# ADR-006: Unidirectional Data Flow (`ReaderViewModel` + `SavedStateHandle`) & 120 Hz Tile Canvas

- **Status:** Accepted
- **Date:** 2026-11-24

## Context

Holding document sessions, archive back-stacks, password prompts, and Binder connections inside `MainActivity` or giant `@Composable` functions makes process-death recovery fragile, couples business logic to Android UI lifecycles, and causes unnecessary Compose recompositions during high-frequency pan/zoom gestures and neural OCR overlays.

## Decision

1. **Pure UDF Architecture with Constructor-Injected `AppContainer`:**
   - `MainActivity` is restricted to system bars, Picture-in-Picture & Storage Access Framework (`OpenDocument`) launchers, display refresh-rate preference (`preferredDisplayModeId`), and hosting `ReaderRootScreen`.
   - `ReaderViewModel` extends `androidx.lifecycle.ViewModel` (zero `Application` or `Activity` references) and receives `SavedStateHandle`, `IsolatedRenderClient`, `DocumentIntentResolver`, `FirstLaunchEngineBootstrapper`, `StandaloneUpdateManager`, and `AppSettingsManager` from `AppContainer`.
   - All UI mutations flow through `dispatch(ReaderUiAction)` into a single `StateFlow<ReaderUiState>` marked `@Stable`, while canvas state is encapsulated in a single `@Stable ViewerCanvasController` backed by `@Immutable` domain snapshots (`CanvasTransformSnapshot`, `RenderedFrameSnapshot`, `ReflowContentSnapshot`, `DocumentSearchSnapshot`, `SelectionOverlaySnapshot`, `Orbit3dSnapshot`, `SlidePlaybackSnapshot`), gesture context (`BitmapGestureContext`), and `ViewerTileGridCache`.
2. **Settled Process-Death Resilience via `SavedStateHandle` (Zero 120 Hz Gesture Write Storm):**
   - `ObserveSettledViewerStatePersistence` (`ViewerRenderPipelines.kt`) observes viewport motion flags (`isGestureActive`, `isDraggingSlider`, `flingAnimatable.isRunning`, `orbit3d.animPlaying`) and dispatches `ReaderUiAction.SyncViewerState` **only** after motion settles (`350ms` idle debounce) plus once synchronously on `Lifecycle.Event.ON_STOP` / `onDispose`.
   - While a session is active, `ReaderViewModel` writes only changed keys (`writePersistedViewerStateDiff`) into `SavedStateHandle` and updates `currentPersistedViewerState` **without** re-emitting `ReaderUiState`, guaranteeing **0** `SavedStateHandle` writes during 120 Hz gestures and **0** root `ReaderRootScreen` recompositions. Across rotation, nested archive `SessionStateFrame` navigation, or OS process recreation, the exact `PersistedViewerState` (`pageIndex`, `sheetIndex`, `zoomScale`, `panOffsetX`, `panOffsetY`, `orbitYaw`, `orbitPitch`, `reflowFontScale`, `htmlBrowserMode`, `htmlZoomPercent`, `isSearchVisible`, `searchQuery`) is restored seamlessly.
3. **Modular Viewer Composition (`TiledZoomableCanvas`, `ViewerRenderPipelines`, `ViewerActionCoordinators`) & Stability Contracts:**
   Compose Compiler reports and metrics are generated in `app/build/compose_compiler/`, and UI state/settings/theme models (`ReaderUiState`, `PersistedViewerState`, `StructuredUiError`, `AppStrings`, `AppPalette`, `AppSettingsManager`, `ActiveAudioDeviceCapabilities`, `StandaloneReleaseInfo`, `StandaloneUpdateUiState`) carry explicit `@Immutable` or `@Stable` guarantees.
4. **Viewport-Culled 120 Hz `TiledZoomableCanvas` & `512x512` `renderRegionTile` Grid:**
   Pan/zoom transforms update draw-phase state without re-laying out the screen tree. At zoom `>= 1.6x`, `ViewerTileGridCache` (`LongSparseArray<Bitmap>`, bounded to 24 tiles) indexes `512x512` high-DPI viewport region tiles directly by 64-bit `PackedTileKey` (`pageIndex` [20b], `zoomPermille` [14b], `tileX` [15b signed], `tileY` [15b signed]) rendered via `DocumentSession.renderRegionTile(..., referenceWidth = overviewW, referenceHeight = overviewH)`, compositing them seamlessly over the `1x` overview buffer without mutating session document dimensions.

## Consequences

- **Positive:** `ReaderViewModel` is 100% unit-testable with fake `IsolatedRenderClient` implementations in milliseconds (`ReaderViewModelAndIntentTest`), including deterministic process-death restoration tests.
- **Positive:** Smooth 60/90/120 Hz pan/zoom rendering with zero `PackedTileKey` boxing allocations and debug `StrictMode` verification on the main thread.
- **Trade-off:** Session-mutating operations (such as archive entry navigation or password unlock) must explicitly model state transitions in `ReaderUiState` rather than mutating local composable state.
