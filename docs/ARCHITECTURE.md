# Architecture Deep Dive — ChessScreenAnalyzerAndroid

This document details the internal module boundaries, data flow, finite state machine, native JNI/process bridges, and Android windowing lifecycle of **ChessScreenAnalyzerAndroid** (`arm64-v8a`, `minSdk = 29`, `targetSdk = 36`, `versionName = "1.0.0"`).

---

## 1. 9-Module Dependency Graph

```mermaid
flowchart TB
    APP[":app<br/>Compose UI, MainAppViewModel, AppContainer, OemGuidanceProvider"]
    CTRL[":core:controller<br/>AnalysisStateMachine, PreferencesRepository"]
    CAP[":service:capture<br/>CaptureForegroundService, ScreenCapturePipeline, DisplayGeometryTracker"]
    OVL[":service:overlay<br/>OverlayCoordinator, BoardOverlayView, FloatingHudPillView, OverlayTouchSafety"]
    AUTO[":service:autoclick<br/>ChessAccessibilityService, AccessibilityBridge, GestureExecutor, PromotionCoordinator"]
    VIS[":core:vision<br/>NativeVisionPrep, YoloBoardLocator, FenifyBoardReader, NeuralBoardTracker, ClockDetector"]
    ENG[":core:engine<br/>StockfishUciClient, AndroidStockfishProcessFactory, ThermalGovernor, ClockTimeManager"]
    CHESS[":core:chess<br/>64-bit Bitboard, MoveGenerator, BoardDiffMatcher, FenValidator"]
    MODEL[":core:model<br/>ChessConfig, ScreenRect, AnalysisResult, MachineState, TelemetrySnapshot"]

    APP --> CTRL
    APP --> CAP
    APP --> OVL
    APP --> AUTO
    APP --> VIS
    APP --> ENG
    APP --> CHESS
    APP --> MODEL

    CTRL --> VIS
    CTRL --> ENG
    CTRL --> CHESS
    CTRL --> MODEL

    CAP --> CTRL
    CAP --> MODEL

    OVL --> VIS
    OVL --> MODEL

    AUTO --> CHESS
    AUTO --> MODEL

    VIS --> CHESS
    VIS --> MODEL

    ENG --> CHESS
    ENG --> MODEL

    CHESS --> MODEL
```

**Design Rule:** `:core:model` and `:core:chess` have zero Android framework dependencies and run at pure JVM speed, enabling deterministic `perft(1..5)` and 10,000-position `python-chess` parity testing (`contracts/parity_vectors.json`).

---

## 2. Frame-to-Move Data Flow

### Stage A — Screen Capture (`:service:capture`)
1. `CaptureForegroundService` (`foregroundServiceType="mediaProjection"`, `exported="false"`) acquires a `MediaProjection` session (user-consented **Entire screen** capture).
2. `ScreenCapturePipeline` configures a `VirtualDisplay` feeding an `ImageReader` (`PixelFormat.RGBA_8888`, `maxImages = 2`).
3. `DisplayGeometryTracker` computes physical display bounds via `WindowMetrics` and normalizes view coordinates using `getLocationOnScreen()` offset subtraction.
4. `invalidateCachedFrame()` drains pending `ImageReader` buffers on foreground transitions or after `FlagSecureProbeOverlay` completes so static LTPO screens never replay stale black frames.

### Stage B — C++17 NEON Preprocessing (`:core:vision` / `libvision_prep.so`)
- `NativeVisionPrep` (`core/vision/src/main/cpp/vision_prep.cpp`) provides zero-copy `ByteBuffer` -> `FloatBuffer` NCHW tensor preparation:
  - `nativePrepareYoloTensor()`: Area-downsamples full screen frames into `640×640` (or configured `YOLO_SIZE`) while masking out `excludeRects` (such as our own floating HUD pill) so the detector never locks onto its own UI.
  - `nativePrepareReaderTensor()`: Bilinearly crops and normalizes the board region (`READER_SIZE`), handling arbitrary `rowStride`/`pixelStride`, optional BGR->RGB swap, and `180°` flip when `BLACK_BOTTOM`.
  - `nativeSampleTileGridLuma()`: Fast native luma grid sampling for change detection and board verification.

### Stage C — Board Localization, Classification & Clock Reading (`:core:vision`)
1. **Board Localization:**
   - `YoloBoardLocator` (`chess_yolo.onnx` via ONNX Runtime `1.32.0` + `XNNPACK`) evaluates top-8 candidates (`conf >= 0.18f`) and snaps edges with `SobelBoardSnapper` (4.5% horizontal tolerance for full-width portrait boards). Once Auto-Detect commits, `closeYolo()` releases the YOLO session memory immediately.
   - `CheckerboardFallbackLocator` uses 2D integral images (`scoreCheckerboard8x8` + `scoreGridComb8x8`) as a universal fallback.
   - `VisionPreprocessor.sampleFrameLuminanceStats()` excludes the top 10% status bar and bottom 8% navigation bar and flags `meanLuma < 2.5f && p95Luma < 12 && nonBlackRatio < 0.08f` as `CAPTURE_BLOCKED_STATUS` (characteristic of `FLAG_SECURE`).
2. **64-Square Classification & Color Verification:**
   - `FenifyBoardReader` (`board_reader.onnx`) emits `64×13` class logits (`empty` + 12 piece classes).
   - Weighted screen-row center-of-mass (`computeScreenRowDistribution`) + `isUpsideDownBoardPlacement()` lock `AUTO` orientation reliably even if corner pieces drop transiently.
   - `PieceColorVerifier` inspects all 64 squares using `p65Luma`, `brightNeutralWhiteFrac` (`>= 0.26f`), and `darkBodyFrac` (`>= 0.45f`) with outer border-ring background subtraction to prevent White pieces on highlighted/cream tiles from flipping to Black.
3. **Move Tracking & Disambiguation (`NeuralBoardTracker`):**
   - Matches frame-to-frame changes against legal 1-ply and pruned 2-ply transitions via `BoardDiffMatcher`.
   - Applies 1-square color-flip disambiguation and stationary-noise legal-move resolution (e.g., after castling `O-O`).
   - Debounces non-1-ply/2-ply jumps behind `>= 3` high-confidence (`>= 0.85f`) frames and auto-resets after 2 consecutive `STARTING_BOARD_FEN` frames.
4. **Dual-Polarity Clock Detection (`ClockDetector`):**
   - Pure Kotlin (zero native `.so` dependencies).
   - Supports both `ClockPolarity.LIGHT_ON_DARK` and `ClockPolarity.DARK_ON_LIGHT`, `8×12` digit templates (`MM:SS` / `SS.d`), and active highlight / maroon flag (`00:00` / `0.0`) detection—requiring **both** top and bottom clocks to avoid false positives in untimed bot games.

### Stage D — Stockfish 19 Engine & Dynamic Budgeting (`:core:engine`)
- `AndroidStockfishProcessFactory` spawns `libsf_reap_wrapper.so` wrapping `libstockfish.so` (with embedded `nn-1a298aa575a0.nnue`) on a **persistent single spawn thread**. This is critical because Linux `prctl(PR_SET_PDEATHSIG, SIGKILL)` fires when the *spawning thread* exits—spawning from an ephemeral `Dispatchers.IO` worker thread would prematurely kill Stockfish when the pool thread retires.
- `StockfishUciClient` communicates over standard stdin/stdout UCI pipes with an asynchronous stderr drain thread and `Mutex`-serialized command execution.
- `ClockTimeManager` computes `ScrambleTimingProfile` dynamically:
  - `> 180 s` or `NORMAL`: configured `analysisTimeMs` / `analysisDepth`, `320 ms` verify settle, `50 ms` tap / `95 ms` inter-tap.
  - `60–180 s`: `<= 380 ms` / `d14`, `320 ms` settle.
  - `20–60 s`: `<= 180 ms` / `d12`, `220 ms` settle.
  - `10–19.999 s` (`SCRAMBLE` / `FAST`): `<= 75 ms` / `d10`, `150 ms` settle, `35 ms` tap / `30 ms` inter-tap, 1-frame stability.
  - `< 10 s` (`ULTRA_BULLET`): `<= 40 ms` / `d8`, `100 ms` settle, `28 ms` tap / `22 ms` inter-tap, `pollIndex = 0` occupancy fallback.
- `ThermalGovernor` subscribes to `PowerManager.addThermalStatusListener` (API 29+) and scales down threads/depth or pauses on `SEVERE` / `CRITICAL` thermal states.

---

## 3. Finite State Machine (`AnalysisStateMachine`)

```mermaid
stateDiagram-v2
    [*] --> INIT
    INIT --> REGION_SELECT: "Manual Region Select"
    INIT --> CALIBRATE: "Auto-Detect / Start Capture"
    REGION_SELECT --> CALIBRATE: "Region Confirmed"
    CALIBRATE --> IDLE: "Valid Board Read"
    IDLE --> DETECTED_MOVE: "FrameChangeDetector + Tracker Match"
    DETECTED_MOVE --> ANALYZING: "Legal Position Ready"
    ANALYZING --> SHOWING_OVERLAY: "Stockfish BestMove + MultiPV"
    SHOWING_OVERLAY --> CLICKING: "Autoclick Armed & Turn Confirmed"
    SHOWING_OVERLAY --> IDLE: "Overlay Dismiss / Opponent Turn"
    CLICKING --> VERIFYING: "GestureExecutor Dispatched"
    VERIFYING --> IDLE: "Move Verified on Board"
    VERIFYING --> PAUSED: "Verification Failed (Auto-Disarm) / Game Over"
    IDLE --> PAUSED: "Pause / Own-App Foreground / Game Over"
    PAUSED --> IDLE: "Resume / Resync / New Game"
```

---

## 4. Overlay Windowing & Untrusted-Touch Architecture (`:service:overlay`)

```mermaid
flowchart TD
    OC["OverlayCoordinator (stateLock)"] --> CHK{"ChessAccessibilityService<br/>bound &amp; activeOverlayWindowManager()?"}
    CHK -- Yes --> TRUSTED["Full-Screen Single-Layer BoardOverlayView<br/>TYPE_ACCESSIBILITY_OVERLAY<br/>alpha = 1.0f (Exempt from BLOCK_UNTRUSTED_TOUCHES)"]
    CHK -- No / BadTokenException --> FALLBACK["Cropped Single-Layer BoardOverlayView<br/>TYPE_APPLICATION_OVERLAY<br/>OverlayTouchSafety: alpha <= 0.78f"]
    TRUSTED --> DRAW["Direct Hardware-Accelerated onDraw()<br/>(No child SurfaceView BLAST layer)"]
    FALLBACK --> DRAW
    OC --> PILL["FloatingHudPillView<br/>(Auto-hidden when MainActivity in foreground)"]
```

- **Pre-Vsync Pinning:** `attachedBoardWindows: LinkedHashMap<BoardOverlayView, WindowManager>` pins every added view to the exact `WindowManager` instance that created it (`TYPE_ACCESSIBILITY_OVERLAY` vs `TYPE_APPLICATION_OVERLAY`), preventing mismatched `removeView` crashes or orphaned overlays if Accessibility detaches mid-frame.
- **Mask-Aware Change Detection:** `OverlayCoordinator` notifies `FrameChangeDetector` of drawn arrow/highlight masks (`OcclusionStroke`) so the analyzer's own rendered arrows never trigger false frame-change loops.
