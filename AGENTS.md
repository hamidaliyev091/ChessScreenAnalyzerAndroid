# AGENTS.md — ChessScreenAnalyzerAndroid

## Project Overview

Root-free, universal native Android 10–17 (`minSdk = 29`, `targetSdk = 36`, `compileSdk = 36`) `arm64-v8a` application porting the full **ChessScreenAnalyzer** desktop suite to Kotlin + Jetpack Compose + Coroutines/Flow:

- **`:core:model`** — Pure Kotlin domain contracts (`ChessConfig`, `ScreenRect`, `AnalysisResult`, `AnalysisLine`, `WdlStats`, `TelemetrySnapshot`, `MachineState`, `BoardOrientation`, `FlagSecureMode`, `PromotionProfile`, `GestureStyle`).
- **`:core:chess`** — Pure Kotlin 64-bit bitboard chess engine & move/FEN/SAN validator verified against `contracts/parity_vectors.json` (`perft(1..5)` + 10,000 `python-chess` parity positions + 1-ply/2-ply board diff matching with 0 mismatches).
- **`:core:vision`** — C++17 NEON JNI preprocessor (`libvision_prep.so`) + ONNX Runtime Android `1.32.0` (`XNNPACK` execution provider), `FenifyBoardReader` (`board_reader.onnx`, 64×13 piece classifier), `YoloBoardLocator` (`chess_yolo.onnx`, unloaded immediately after `Auto-Detect` via `closeYolo()`), `SobelBoardSnapper`, `NeuralBoardTracker`, and mask-aware `FrameChangeDetector`.
- **`:core:engine`** — Cross-compiled Stockfish 19 (`libstockfish.so` with embedded `nn-1a298aa575a0.nnue`) + parent-death orphan reaper (`libsf_reap_wrapper.so` via `prctl(PR_SET_PDEATHSIG, SIGKILL)`), `StockfishUciClient`, and `ThermalGovernor`.
- **`:core:controller`** — `AnalysisStateMachine` (`INIT`, `REGION_SELECT`, `CALIBRATE`, `IDLE`, `PAUSED`, `WAITING_OPPONENT`, `DETECTED_MOVE`, `ANALYZING`, `SHOWING_OVERLAY`, `CLICKING`, `VERIFYING`), `PreferencesRepository` (DataStore), and promotion-aware verification.
- **`:service:capture`** — `ScreenCaptureForegroundService` (`foregroundServiceType="mediaProjection"`), `MediaProjectionController`, `DisplayGeometryTracker` (`WindowMetrics` + `getLocationOnScreen()` offset subtraction), and `SingleAppCaptureDetector`.
- **`:service:overlay`** — Non-touchable `TYPE_APPLICATION_OVERLAY` board canvas (`OverlayCanvasRenderer`: MultiPV 1–3 arrows, opponent threat dashed arrow, hollow corner brackets, docked eval bar), draggable HUD pill (`FloatingHudPillView`), `RegionSelectorOverlayView` with live 8×8 grid & loupe, and `FlagSecureProbeOverlay` (`64×64` runtime self-capture probe + `SurfaceControl.Transaction` zero-strobing fallback).
- **`:service:autoclick`** — Opt-in `ChessAccessibilityService` (`canPerformGestures="true"`, `canRetrieveWindowContent="false"`), `GestureExecutor` (Tap-Tap default + curved Drag with `28 dp` inward edge-file clamp), and `PromotionCoordinator` (inward promotion slot geometry + hybrid neural `square_probs` picker localization for Lichess `[q,n,r,b]` & Chess.com `[q,r,b,n]`).
- **`:app`** — Matte-Obsidian Jetpack Compose UI (`DashboardScreen`, `SettingsScreen`, `OnboardingWizardScreen`, `LogConsoleSheet`), `OemGuidanceProvider` (runtime-only non-blocking tips for AOSP, Samsung One UI, Xiaomi HyperOS, OPPO/OnePlus/Realme ColorOS/OxygenOS), and `full` / `slim` product flavors.

---

## Windows Host Toolchain & Environment Invariants

1. **JDK 21 (`JAVA_HOME`):**
   - Windows `PATH` defaults to Oracle JRE 1.8 (no `javac`). Always set `JAVA_HOME` to Android Studio's bundled JBR 21 before running Gradle or `android` CLI:
     ```powershell
     $env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
     $env:ANDROID_HOME = "C:\Users\hamid\AppData\Local\Android\Sdk"
     ```
2. **Android SDK `adb.exe`:**
   - Always invoke the SDK platform-tools binary explicitly (`C:\Users\hamid\AppData\Local\Android\Sdk\platform-tools\adb.exe`) so WinGet's `adb` on `PATH` does not trigger server version conflicts.
3. **16 KB (`0x4000`) Page Size Compliance (Android 15/16/17+):**
   - All native `.so` binaries (`libstockfish.so`, `libsf_reap_wrapper.so`, `libvision_prep.so`, `libonnxruntime.so`) MUST maintain `PT_LOAD` alignment `0x4000` (`-Wl,-z,max-page-size=16384`) and packaged APKs must pass `zipalign -c -P 16 -v 4`.
4. **Universal Android First:**
   - Never hardcode device models, screen resolutions, or OEM-specific core logic. `Build.MANUFACTURER` / `Build.BRAND` is inspected **only** in `OemGuidanceProvider` for optional onboarding helper cards.

---

## Build, Test & Verification Commands

```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
$env:ANDROID_HOME = "C:\Users\hamid\AppData\Local\Android\Sdk"

# Run all unit tests across all 9 modules + both flavors
.\gradlew.bat test testFullDebugUnitTest testSlimDebugUnitTest --console=plain

# Lint & assemble both full (bundled ONNX models) and slim (SAF runtime model import) APKs
.\gradlew.bat lintFullDebug assembleFullDebug assembleSlimDebug --console=plain

# Render Jetpack Compose @Preview screens
& "C:\Users\hamid\AppData\AndroidCLI\android.exe" preview render --component-tree `
  --output "build\compose-preview" "gradle://.?:app@fullDebug" `
  --fqn "com.chessscreenanalyzer.android.ui.screens.DashboardScreenKt.DashboardPreview" `
  --fqn "com.chessscreenanalyzer.android.ui.screens.SettingsScreenKt.SettingsPreview" `
  --fqn "com.chessscreenanalyzer.android.ui.screens.OnboardingWizardScreenKt.OnboardingPreview" `
  --fqn "com.chessscreenanalyzer.android.ui.screens.LogConsoleSheetKt.LogConsolePreview"

# Run instrumented hardware pipeline verification on connected device
.\gradlew.bat connectedFullDebugAndroidTest --console=plain
```

---

## Runtime Lifecycle & Testing Invariants

- **Capture-active precondition & lazy Stockfish:** `AnalysisStateMachine` gates `CALIBRATE`, `IDLE` capture loops, `Auto-Detect`, `Resync`, and Stockfish startup on `isCaptureActive()`, starting `libstockfish.so` lazily on `onCaptureStarted()` or first analysis.
- **Portrait edge-to-edge board snapping:** `SobelBoardSnapper` clamps every candidate and return box to image bounds and snaps full-width portrait boards (`imgWidth <= imgHeight` touching horizontal edges) using vertical Sobel comb-peak starts so `VisionPreprocessor` never receives out-of-bounds crops.
- **HUD foreground auto-hide:** `AppContainer.setAppInForeground()` hides `FloatingHudPillView` whenever `MainActivity` is in the foreground and shows it only when `!appInForeground && captureActive && overlayEnabled && Settings.canDrawOverlays`.
- **Safe service teardown:** `shutdownAll()` / `stopCaptureAndAnalysis()` stop `CaptureForegroundService` via `context.stopService(...)` and explicit `NotificationManager.cancel(NOTIFICATION_ID)` rather than `startForegroundService()` stop intents (preventing `ForegroundServiceDidNotStartInTimeException`).
- **Robolectric main-thread coroutines:** Never call `suspend` functions that switch with `withContext(Dispatchers.Main)` from `runBlocking` on Robolectric's main thread; drive them with `CoroutineScope(SupervisorJob() + Dispatchers.Main)` + `Shadows.shadowOf(Looper.getMainLooper()).idle()`.
- **Gradle heap:** `gradle.properties` pins `org.gradle.jvmargs=-Xmx4096m -XX:MaxMetaspaceSize=1024m -Dfile.encoding=UTF-8` for AGP 9 + Lint + 369 MB APK packaging.
- **Continuous armed autoclick & premove/turn-flip guards:** Arming autoclick switches `config.mode` to `AppMode.AUTOCLICK` and stays continuously armed across turns (`handleAnalyzing` checks `autoclickArmed`). `NeuralBoardTracker` preserves `sideToMove` on identical 64-square placements and debounces non-1-ply/2-ply position jumps behind `>= 3` agreeing high-confidence (`>= 0.85f`) frames. `AnalysisStateMachine` preserves manual moves played during `SHOWING_OVERLAY`, applies a `400 ms` transient cooldown on real app switches (ignoring `android` / `com.android.systemui`), and enforces `canExecuteAutoclickMove` before `CLICKING`.
- **On-device chess clock & adaptive time management:** Pure-Kotlin `ClockDetector` (`:core:vision`, zero native `.so` dependencies, 16 KB safe) tracks ticking delta + active pill highlight (`MY_CLOCK_ACTIVE` / `OPPONENT_CLOCK_ACTIVE` / `UNKNOWN`) and `8x12` digit templates (`MM:SS` / `SS.d`), requiring **both** top and bottom clocks to be present (so untimed Chess.com bot games never trigger false clock states), feeding `ClockTimeManager` (`:core:engine`) to scale Stockfish movetime/depth (`>180s`, `60-180s`, `20-60s`, `<20s` scramble).
- **Universal board detection & 8×8 checkerboard fallback:** `YoloBoardLocator` evaluates top-8 candidates down to `conf >= 0.18f` with `SobelBoardSnapper` horizontal edge tolerance (`4.5%`) and `CheckerboardFallbackLocator` 8×8 alternating-tile + structural edge-grid comb scoring (`scoreCheckerboard8x8` + `scoreGridComb8x8`). `locateBoardFallback` runs a 2D integral-image multi-scale scan (`25%..100%` of `min(imgWidth, imgHeight)` at any `(x, y)` in portrait, landscape, or split-screen) when YOLO yields 0 accepted candidates, and surfaces `NOVELTY_SPRITE_HINT` if board geometry is locked with low piece confidence.
- **Whole-board piece color verification & legal-move disambiguation:** `PieceColorVerifier` runs on all 64 squares inside `FenifyBoardReader.readBoard()`—cancelling per-square highlight/tile color via the outer border ring, taking 40th-percentile interior foreground luma, dynamically clustering White vs. Black luma, and flagging ambiguous squares—while `NeuralBoardTracker` checks 1-square color-flip legal 1-ply/2-ply transitions before adopting a position jump.
- **Tracker sync, turn override, HUD sync & premove flicker guard:** `AnalysisStateMachine.verifySuccess` calls `forceSyncFen` so occupancy-fallback verifications advance `NeuralBoardTracker` cleanly; position jumps infer `sideToMove` from the changed-square diff and preserve `fullmoveNumber`; `Resync` or rapid Double-Arm (`OFF -> ON` within 3 s while waiting for opponent, unless `OPPONENT_CLOCK_ACTIVE`) overrides a stuck turn; `applyArmedInternal` / `TogglePause` recover immediately from `autoplayLocked` / `PAUSED`; `FloatingHudPillView` shows `"Resume"` and suppresses crimson `"ARMED"` when paused or `disarmAlertActive`; and `handleAnalyzing` requires 2 consecutive agreeing changed frames before cancelling Stockfish for a premove.
- **Mobile pawn promotion (`c7c8q`), settle & loud auto-disarm:** `PromotionCoordinator` waits `360 ms` post-move settle, taps promotion slots with an `85 ms` dead-center `tapPromotionPoint` stroke (never re-clicking `fromSq`), prioritizes vertical slot 0 for Queen on portrait boards, `AnalysisStateMachine` waits `320 ms` (`verifyInitialSettleMs`) before normal-move `VERIFYING`, and `OverlayCoordinator.notifyAutoDisarmAlert` triggers vibration + amber `⚠ PAUSED` / `⚠ Verify failed` HUD alert on `autoplayLocked`.
