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

# Run all unit tests across all 9 modules sequentially (avoid bundling release/lint/test in one invocation)
.\gradlew.bat :core:model:test :core:chess:test --console=plain
.\gradlew.bat testDebugUnitTest --console=plain
.\gradlew.bat :app:testFullDebugUnitTest --console=plain

# Build signed, R8-minified, 16 KB aligned v1.0.0 release APK & run release lint
.\gradlew.bat assembleFullRelease --console=plain
.\gradlew.bat lintFullRelease --console=plain

# Render Jetpack Compose @Preview screens
& "C:\Users\hamid\AppData\AndroidCLI\android.exe" preview render --component-tree `
  --output "build\compose-preview" "gradle://.?:app@fullDebug" `
  --fqn "com.chessscreenanalyzer.android.ui.screens.DashboardScreenKt.DashboardPreview" `
  --fqn "com.chessscreenanalyzer.android.ui.screens.SettingsScreenKt.SettingsPreview" `
  --fqn "com.chessscreenanalyzer.android.ui.screens.OnboardingWizardScreenKt.OnboardingPreview"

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
- **Universal board detection & 8×8 checkerboard fallback:** `YoloBoardLocator` evaluates top-8 candidates down to `conf >= 0.18f` with `SobelBoardSnapper` horizontal edge tolerance (`4.5%`) and `CheckerboardFallbackLocator` 8×8 alternating-tile + structural edge-grid comb scoring (`scoreCheckerboard8x8` + `scoreGridComb8x8`). `YOLO` candidates always take priority over `CheckerboardFallbackLocator`; passive background auto-detect filters thumbnails `< 45%` of `min(screenW, screenH)`, whereas explicit manual `Detect` / `locateBoardFallback` scans universally (`25%..100%` at any `(x, y)` via 2D integral images and uniform 8-row parity weight) and logs structured `Detect: source=YOLO|Fallback ...` diagnostics.
- **Own-app foreground isolation & hard-reset `Detect`:** `AppContainer.setAppInForeground(inForeground)` notifies `AnalysisStateMachine.setOwnAppForeground(inForeground)` so frame capture, calibration, and auto-detect suspend while `MainActivity` is visible (preventing locking `MiniBoard`); tapping Dashboard `Auto-Detect` backgrounds `MainActivity` first; and `runAutoDetectBoard` coalesces duplicate taps, hard-resets `boardRegion`, `NeuralBoardTracker`, active analysis/verification, and locks before capturing a fresh frame (YOLO reloads cleanly from disk even after `closeYolo()`). `NeuralBoardTracker` also auto-resets cleanly after 2 high-confidence frames of `STARTING_BOARD_FEN`.
- **Whole-board piece color verification & legal-move disambiguation:** `PieceColorVerifier` runs on all 64 squares inside `FenifyBoardReader.readBoard()`, using `p65Luma` + `brightNeutralWhiteFrac` (`>= 0.26f`, low chroma) + `darkBodyFrac` (`>= 0.45f`) with outer border ring background subtraction and `whiteCluster - blackCluster >= 45f` so White pieces on cream/highlighted tiles never flip to Black, while fixing Neo Black Queens (`q -> Q`) and feeding 1-square color-flip legal-move disambiguation in `NeuralBoardTracker`.
- **Clock safety, turn override, HUD sync & watchdogs:** `ClockTurnState.OPPONENT_CLOCK_ACTIVE` expires after `2.5 s` and only guards same-board false turn flips — never blocking `canExecuteAutoclickMove` on confirmed moves or Double-Arm (`< 3 s`) / `Resync` turn overrides. `AnalysisStateMachine` includes `8 s` gesture timeouts in `CLICKING`, bounded engine timeouts in `ANALYZING`, `forceSyncFen` after occupancy-fallback `VERIFYING`, and a 2-frame premove flicker guard; `FloatingHudPillView` syncs `"Resume"` and suppresses crimson `"ARMED"` when paused or locked.
- **Accessibility status normalization:** `AccessibilityStatusHelper` (`:service:autoclick`) matches both short (`pkg/.Class`) and full (`pkg/pkg.Class`) `ComponentName` formats in `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES`, separating `"Enabled (binding…)"` from `"Open Accessibility"` without calling `disableSelf()`.
- **Mobile pawn promotion (`c7c8q`), settle & loud auto-disarm:** `PromotionCoordinator` waits `360 ms` post-move settle, taps promotion slots with an `85 ms` dead-center `tapPromotionPoint` stroke (never re-clicking `fromSq`), prioritizes vertical slot 0 for Queen on portrait boards, `AnalysisStateMachine` waits `320 ms` (`verifyInitialSettleMs`) before normal-move `VERIFYING`, and `OverlayCoordinator.notifyAutoDisarmAlert` triggers vibration + amber `⚠ PAUSED` / `⚠ Verify failed` HUD alert on `autoplayLocked`.
- **v1.0.0 Game-Over Auto-Pause & Auto-Clear:** `ClockDetector` debounces `00:00` / `00:00.0` / `0:00` / `0:00.0` / `0.0` flags across 2 consecutive frames (suppressing dual-zero pre-game placeholders and unreadable frames) into `ClockSnapshot.confirmedFlagReason: GameOverReason`. `AnalysisStateMachine` also checks `ChessBoard.isCheckmate()`, `isStalemate()`, and `isInsufficientMaterial()` across `IDLE`, `CALIBRATE`, `DETECTED_MOVE`, `ANALYZING`, `SHOWING_OVERLAY`, `CLICKING`, and every `VERIFYING` poll, calling `enterGameOver()` to cleanly disarm (`autoplayLocked = false`, 0 retry clicks, 0 `notifyAutoDisarmAlert` error vibrations), cancel active analysis, clear overlays, and show a calm neutral/slate `"Game Over"` badge on `FloatingHudPillView` / `DashboardScreen`. `gameOverReason` auto-clears after 2 consecutive `STARTING_BOARD_FEN` frames or explicit `Detect` / `Resync` / `Arm` (preserving terminal state before turn-flip in `runResync()`).
- **v1.0.0 Sub-20 s Scramble & Sub-10 s Ultra-Bullet Pacing (`SpeedProfile` / `ScrambleTimingProfile`):** `ChessConfig.speedProfile` (`AUTO_CLOCK` default, `NORMAL`, `FAST`) drives `ClockTimeManager.computeTimingProfile()` across `NORMAL` (`320 ms` settle, `50 ms` tap / `95 ms` inter-tap), `SCRAMBLE` (`10–20 s` or `FAST`: `75 ms / d10`, `0 ms` move delay, `150 ms` settle, `35 ms` tap / `30 ms` inter-tap, `1`-frame stability at `conf >= 0.90f`), and `ULTRA_BULLET` (`< 10 s`: `40 ms / d8`, `100 ms` settle, `28 ms` tap / `22 ms` inter-tap, `pollIndex = 0` occupancy fallback for non-promotions). `PromotionCoordinator` strictly preserves `360 ms` settle and `85 ms` `tapPromotionPoint` even in `ULTRA_BULLET`.
- **v1.0.0 Signed R8 Release, ProGuard & ColorOS Resilience:** `OnboardingWizardScreen` surfaces a dedicated `ColorOS / OEM Accessibility Survival` card (`Phone Manager → Block suspicious app activities`, `Keep it on`, in-app `Stop & Exit` / HUD `✕` vs. `Force Stop`). `app/build.gradle.kts` (`versionCode = 10000`, `versionName = "1.0.0"`) enables `isMinifyEnabled = true` and `isShrinkResources = true` with `app/proguard-rules.pro` keeping `ai.onnxruntime.**`, `NativeVisionPrep` JNI, manifest services/`OverlayCoordinator*`/`MainAppViewModel`, Kotlinx Serialization serializers/enums, AndroidX DataStore Protobuf messages, and Coroutines dispatchers, while retaining `jniLibs.useLegacyPackaging = true` and 16 KB (`0x4000`) alignment across all 7 `arm64-v8a` `.so` libraries. Release signing reads `RELEASE_STORE_FILE`, `RELEASE_STORE_PASSWORD`, `RELEASE_KEY_ALIAS`, `RELEASE_KEY_PASSWORD` from gitignored `local.properties` or environment variables (local keystore at gitignored `keystore/chess_analyzer_release.jks`; zero secrets tracked in Git). Verified v1.0.0 metrics: `135` unit tests (`0` failures across 9 modules) and `324.80 MB` (`309.76 MiB`) v3-signed `app-full-release.apk` (down from `386.80 MB` debug).
- **ColorOS 17 / `FLAG_SECURE` Forensics, Full R8 Enum/Model Keep Rules & Blank-Frame Diagnostics:** Live OPPO `PMA110` (ColorOS 17 / Android 16) forensics confirmed ONNX Runtime + `libvision_prep.so` + all 3 `assets/models/*` files loaded cleanly in `app-full-release.apk`, while captured frames were solid black because `com.chess.realchess.ui.game.RealGameActivity` (Chess.com v4.10.29+) sets `FLAG_SECURE` (`SurfaceFlinger` skips capture), Google-Search `CustomTabActivity` triggers `OplusScreenSecurityMask`, and `ScreenProtectionController` (`screen_sharing_protection=1`) masks non-debuggable MediaProjection sessions on protected windows. `app/proguard-rules.pro` now keeps all `core.model.**` enums/classes, `@kotlinx.serialization.Serializable`, `**$$serializer`, `@SerialName`, `ModelsManifest*`, `ModelEntryManifest*`, `CheckerboardFallbackLocator*`, and `EnclosingMethod` verbatim. `VisionPreprocessor.sampleFrameLuminanceStats()`, `YoloBoardLocator` (`maxYoloConf`, `meanLuma`, `maxLuma`, `BLANK_OR_SECURE_FRAME`, `readerErr`), `ModelManager`, `OrtSessionFactory`, `NativeVisionPrep`, `ScreenCapturePipeline`, `CaptureForegroundService`, `AppContainer`, and `AnalysisStateMachine.CAPTURE_BLOCKED_STATUS` surface explicit diagnostics in status, HUD warnings, and Android `Log.*` (wrapped in `runCatching` for JVM tests) whenever frames are blank/secure-blocked instead of reporting `"No chessboard detected"`. **Live testing note:** avoid Google-Search `CustomTabActivity` and Chess.com's native `RealGameActivity` (`FLAG_SECURE`) — test Lichess/Chess.com in full Chrome (`ChromeTabbedActivity`) or the native Lichess app, and grant clean MediaProjection capture on OPPO/ColorOS without dismissing/blocking window mirroring.
