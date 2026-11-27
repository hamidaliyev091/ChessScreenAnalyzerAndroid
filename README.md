# ChessScreenAnalyzerAndroid

> **Offline-first Android computer-vision, native chess engine, and OS-security engineering showcase** — built in Kotlin, Jetpack Compose, C++17 NEON JNI, ONNX Runtime, and cross-compiled Stockfish 19 (`arm64-v8a`, Android 10–17 / API 29–36).

![Kotlin](https://img.shields.io/badge/Kotlin-2.2.0-7F52FF?style=flat-square&logo=kotlin&logoColor=white)
![Jetpack Compose](https://img.shields.io/badge/Jetpack_Compose-BOM_2025.05.00-4285F4?style=flat-square&logo=jetpackcompose&logoColor=white)
![Stockfish 19](https://img.shields.io/badge/Stockfish-19_ARM64_NNUE-5B7A2C?style=flat-square)
![ONNX Runtime](https://img.shields.io/badge/ONNX_Runtime-1.32.0_XNNPACK-C35E0A?style=flat-square)
![Android API](https://img.shields.io/badge/Android-API_29--36-3DDC84?style=flat-square&logo=android&logoColor=white)
![16 KB Aligned](https://img.shields.io/badge/ELF_Alignment-16_KB_(0x4000)-4F3829?style=flat-square)
![Unit Tests](https://img.shields.io/badge/Unit_Tests-170_Passing-5B7A2C?style=flat-square)
![Offline Privacy](https://img.shields.io/badge/Network-100%25_Offline_(Zero_INTERNET)-3D6E70?style=flat-square)

---

## Visual Showcase (Gruvbox Material Design System)

Designed around a calm, high-contrast **Gruvbox Material Light (Strong Contrast)** default (`#F9F5D7` parchment, `#4F3829` espresso ink, `#C35E0A` burnt terracotta) with a paired **Gruvbox Material Dark** (`#282828`) companion theme, vector Staunton pieces, and unified hairline-divided controls.

| Dashboard (Light) | Dashboard (Dark) | Settings | Onboarding Wizard |
| :---: | :---: | :---: | :---: |
| ![Dashboard Light](docs/assets/dashboard-light.png) | ![Dashboard Dark](docs/assets/dashboard-dark.png) | ![Settings](docs/assets/settings-light.png) | ![Onboarding Wizard](docs/assets/onboarding-light.png) |

---

## System Architecture

### End-to-End Pipeline

```mermaid
flowchart LR
    A["MediaProjection<br/>VirtualDisplay + ImageReader<br/>(:service:capture)"] --> B["NativeVisionPrep<br/>C++17 NEON JNI<br/>libvision_prep.so"]
    B --> C["ONNX Runtime 1.32.0 (XNNPACK)<br/>chess_yolo.onnx + board_reader.onnx<br/>+ CheckerboardFallback &amp; ClockDetector"]
    C --> D["PieceColorVerifier &amp;<br/>NeuralBoardTracker<br/>(:core:vision + :core:chess)"]
    D --> E["AnalysisStateMachine<br/>FSM + PreferencesRepository<br/>(:core:controller)"]
    E --> F["Stockfish 19 ARM64 UCI<br/>libsf_reap_wrapper.so + ThermalGovernor<br/>+ ClockTimeManager (:core:engine)"]
    F --> E
    E --> G["Single-Layer Overlay<br/>TYPE_ACCESSIBILITY_OVERLAY /<br/>Touch-Safe TYPE_APPLICATION_OVERLAY<br/>(:service:overlay)"]
    E -.->|"Opt-in (canRetrieveWindowContent=false)"| H["ChessAccessibilityService<br/>GestureExecutor &amp; PromotionCoordinator<br/>(:service:autoclick)"]
```

### 9-Module Clean Architecture

| Module | Primary Responsibility | Key Components |
| :--- | :--- | :--- |
| `:app` | Compose UI, Gruvbox Material themes, DI container, OEM onboarding | `MainActivity`, `MainAppViewModel`, `DashboardScreen`, `SettingsScreen`, `OnboardingWizardScreen`, `OemGuidanceProvider` |
| `:core:model` | Pure Kotlin immutable domain contracts & config sanitization | `ChessConfig`, `ScreenRect`, `AnalysisResult`, `MachineState`, `TelemetrySnapshot`, `AppThemeMode` |
| `:core:chess` | Pure Kotlin 64-bit bitboard engine & move/FEN/SAN validator | `ChessBoard`, `MoveGenerator`, `BoardDiffMatcher`, `FenValidator` (`perft(1..5)` + 10,000 `python-chess` parity vectors) |
| `:core:vision` | C++17 NEON preprocessing, ONNX inference, board/clock detection | `NativeVisionPrep` (`libvision_prep.so`), `YoloBoardLocator`, `CheckerboardFallbackLocator`, `SobelBoardSnapper`, `FenifyBoardReader`, `PieceColorVerifier`, `NeuralBoardTracker`, `ClockDetector`, `FrameChangeDetector` |
| `:core:engine` | Cross-compiled Stockfish 19 UCI & dynamic thermal/clock budgeting | `StockfishUciClient`, `AndroidStockfishProcessFactory`, `libsf_reap_wrapper.so`, `ThermalGovernor`, `ClockTimeManager` |
| `:core:controller` | Deterministic finite state machine & DataStore persistence | `AnalysisStateMachine` (`INIT` -> `VERIFYING`), `PreferencesRepository` |
| `:service:capture` | Root-free `MediaProjection` foreground service & display geometry | `CaptureForegroundService`, `ScreenCapturePipeline`, `DisplayGeometryTracker` |
| `:service:overlay` | Single-layer hardware-accelerated arrows, eval bar & floating HUD | `OverlayCoordinator`, `BoardOverlayView`, `OverlayCanvasRenderer`, `FloatingHudPillView`, `RegionSelectorOverlayView`, `OverlayTouchSafety` |
| `:service:autoclick` | Opt-in gesture dispatch & promotion picker localization | `ChessAccessibilityService`, `AccessibilityBridge`, `GestureExecutor`, `PromotionCoordinator`, `AccessibilityStatusHelper` |

### Product Flavors

- **`full`**: Bundles `board_reader.onnx` and `chess_yolo.onnx` (`noCompress += "onnx"`) directly inside `app/src/full/assets/models/`.
- **`slim`**: Lightweight APK without bundled ONNX weights; models are imported at runtime into app-private storage via the UI (`Import Model`).

---

## Engineering & Android Security Internals

Building a real-time, root-free screen-analysis and overlay system across modern Android (API 29–36) requires respecting—and accurately diagnosing—hardened OS security boundaries:

1. **`FLAG_SECURE` & Vendor Screen Protection (`OplusScreenSecurityMask`):**
   - Activities marked `FLAG_SECURE` (such as native `com.chess.realchess.ui.game.RealGameActivity` or Google Search `CustomTabActivity`) cause `SurfaceFlinger` and `ScreenProtectionController` to output solid-black frames to non-debuggable `MediaProjection` sessions.
   - `VisionPreprocessor.sampleFrameLuminanceStats()` and `FlagSecureProbeOverlay` (`64×64` self-capture sentinel probe) detect genuine secure-window blanking, prevent stale black-frame cache stickiness across static LTPO displays (`ScreenCapturePipeline.invalidateCachedFrame()`), and surface actionable `CAPTURE_BLOCKED_STATUS` diagnostics.
2. **Android 12–16 `BLOCK_UNTRUSTED_TOUCHES` (`0.95 > 0.80`) & `TYPE_ACCESSIBILITY_OVERLAY`:**
   - Real-device `InputDispatcher` forensics on Samsung Galaxy S24 Ultra revealed that nesting a `SurfaceView` inside `BoardOverlayView` stacked two `USE_OPACITY` (`0.78`) layers (`1 - (1 - 0.78)^2 = 0.9516 > 0.80`), causing Android to drop underlying touches.
   - **Solution:** Eliminated the child `SurfaceView` in favor of single-layer hardware-accelerated `BoardOverlayView.onDraw()`. When `ChessAccessibilityService` is bound, `OverlayCoordinator` renders via full-screen trusted `TYPE_ACCESSIBILITY_OVERLAY` (`alpha = 1.0f`, exempt from `BLOCK_UNTRUSTED_TOUCHES`); when disconnected, it falls back cleanly to a board-cropped `TYPE_APPLICATION_OVERLAY` clamped by `OverlayTouchSafety` (`<= 0.78f`).
   - Pre-vsync `WindowManager` pinning (`attachedBoardWindows` + `stateLock`) prevents duplicate or orphaned windows during rapid main-thread posts.
3. **Minimal-Privilege Accessibility (`canRetrieveWindowContent="false"`):**
   - `Overlay` mode requires **zero** Accessibility permissions. When opt-in `Autoclick` is enabled, `chess_accessibility_config.xml` strictly declares `canPerformGestures="true"` and `canRetrieveWindowContent="false"`—zero UI node tree scraping.
4. **16 KB (`0x4000`) ELF Page-Size Compliance (Android 15/16/17+):**
   - All 7 packaged `arm64-v8a` `.so` libraries (`libstockfish.so`, `libsf_reap_wrapper.so`, `libvision_prep.so`, `libonnxruntime.so`, etc.) are linked with `-Wl,-z,max-page-size=16384` and verified via `llvm-readelf -l` (`Align 0x4000`) and `zipalign -c -P 16 -v 4`.
5. **Orphan-Free Native Process Lifecycle (`prctl(PR_SET_PDEATHSIG, SIGKILL)`):**
   - `libsf_reap_wrapper.so` wraps `libstockfish.so` on a dedicated single spawn thread (`AndroidStockfishProcessFactory`), binding the native engine's lifetime to its host thread/process so an OEM task-killer `SIGKILL` immediately reaps the child engine.
6. **R8 Full-Mode Minification & JNI Keep Rules:**
   - Release builds run `isMinifyEnabled = true` and `isShrinkResources = true` with explicit `app/proguard-rules.pro` preservation for ONNX Runtime, `NativeVisionPrep`, `@kotlinx.serialization.Serializable` models/enums, DataStore Protobuf messages, and `OverlayCoordinator*`, cutting the full release APK from `386.80 MB` (debug) to `309.85 MiB` (`324,905,298` bytes, v2+v3 signed).
7. **100% Offline, Zero-Telemetry Posture:**
   - `AndroidManifest.xml` declares **zero** `INTERNET` or `ACCESS_NETWORK_STATE` permissions and sets `android:allowBackup="false"`. All CV inference and engine search stay on-device.

> Deep dives: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) · [SECURITY.md](SECURITY.md)

---

## Honest AI-Assisted Engineering Workflow

This project was engineered transparently through a multi-stage, AI-assisted workflow in which AI accelerated implementation and refactoring while the human engineer owned architecture, live hardware validation, security boundaries, and release gating:

1. **Initial Creation & Core Prototype — Claude Code + DeepSeek:** Scaffolded the 9-module architecture, initial Kotlin bitboard parity port, and core pipeline wiring.
2. **Agentic Iteration — DSH (DeepSeek Harness) + DeepSeek:** Iterative multi-module feature implementation, vision heuristics, and unit test expansion.
3. **Prompt Architecture & Design Discussions — Gemini (Neon High) via Google AI Pro:** Architectural trade-off analysis, Gruvbox Material visual system direction, and structured prompt engineering.
4. **Finalization, Forensics & Release Hardening — Google Antigravity:** Orchestrator workflow combining live ADB `logcat` / `dumpsys` / `InputDispatcher` forensics on real hardware (**OPPO Find X9 Ultra** on ColorOS 17 / Android 16 and **Samsung Galaxy S24 Ultra** on One UI), Compose Preview verification, R8 enum/serializer keep-rule hardening, and 16 KB ELF alignment verification.

---

## Prerequisites & Fresh-Clone Asset Setup

Large binaries and local release signing credentials are intentionally excluded from Git (see `.gitignore`):

1. **Java & Android SDK:** JDK 21 (e.g., Android Studio's bundled JBR) and Android SDK (`compileSdk = 36`, NDK `27.2.12479018`, CMake `3.22.1+`).
2. **Stockfish 19 (`libstockfish.so` & `libsf_reap_wrapper.so`):**
   ```powershell
   & .\scripts\build_stockfish_android.ps1 -StockfishSrcDir "<path\to\stockfish\src>"
   ```
3. **ONNX Models (for `full` flavor):** Place or quantize `board_reader.onnx` and `chess_yolo.onnx` into `app/src/full/assets/models/` (`python scripts/quantize_models.py`), or build `assembleSlimDebug` and import `.onnx` files in-app.
4. **Release Signing (Optional for `assembleFullRelease`):** Configure `RELEASE_STORE_FILE`, `RELEASE_STORE_PASSWORD`, `RELEASE_KEY_ALIAS`, and `RELEASE_KEY_PASSWORD` in gitignored `local.properties` or environment variables.

---

## Quickstart, Build & Verification (Windows PowerShell)

```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"

# 1. Run all 170 unit tests across all 9 modules sequentially
.\gradlew.bat :core:model:test :core:chess:test --console=plain
.\gradlew.bat testDebugUnitTest --console=plain
.\gradlew.bat :app:testFullDebugUnitTest --console=plain

# 2. Build v2+v3 signed, R8-minified, 16 KB aligned release APK & run lint
.\gradlew.bat assembleFullRelease --console=plain
.\gradlew.bat lintFullRelease --console=plain

# 3. Verify 16 KB zip alignment, APK signature, and ELF PT_LOAD alignment
& "$env:ANDROID_HOME\build-tools\36.1.0\zipalign.exe" -c -P 16 -v 4 `
  "app\build\outputs\apk\full\release\app-full-release.apk"

& "$env:ANDROID_HOME\build-tools\36.1.0\apksigner.bat" verify --verbose `
  "app\build\outputs\apk\full\release\app-full-release.apk"

& "$env:ANDROID_HOME\ndk\27.2.12479018\toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-readelf.exe" -l `
  "core\engine\src\main\jniLibs\arm64-v8a\libstockfish.so"
```

### Verified Baseline Metrics (v1.0.0)

| Check | Verified Result |
| :--- | :--- |
| **Unit Tests (9 modules)** | `170` passed, `0` failed, `0` skipped (`:app` 5, `:core:model` 4, `:core:chess` 10, `:core:vision` 33, `:core:engine` 16, `:core:controller` 49, `:service:capture` 10, `:service:overlay` 26, `:service:autoclick` 17) |
| **Release Lint (`lintFullRelease`)** | `0` errors |
| **Signed Release APK (`app-full-release.apk`)** | `324,905,298` bytes (`309.85 MiB` / `324.91 MB`), R8 minified, v2+v3 signed |
| **16 KB Page-Size Compliance** | `7/7` `arm64-v8a` `.so` libraries aligned to `0x4000` (`zipalign -c -P 16 -v 4` pass) |
| **Hardware Validation** | Live-tested on **OPPO Find X9 Ultra** (`PMA110`, ColorOS 17 / Android 16) & **Samsung Galaxy S24 Ultra** (One UI) |

---

## Educational & Responsible-Use Note

This repository is an **offline technical portfolio and Android systems-engineering showcase** exploring on-device computer vision, native C++/JNI integration, embedded NNUE engine IPC, and Android 10–17 windowing/security internals. It does not include telemetry, cloud services, or online platform bypasses, and is intended strictly for personal offline study, architecture demonstration, and authorized testing environments.
