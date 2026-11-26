# ChessScreenAnalyzerAndroid

Root-free, offline native Android (`arm64-v8a`, Android 10–17 / API 29–36) chess screen analyzer built with Kotlin, Jetpack Compose, Coroutines/Flow, C++17 NEON JNI, ONNX Runtime, and Stockfish 19.

---

## Key Capabilities

- **On-Device Vision & Tracking (`:core:vision`, `:core:chess`)**
  - C++17 NEON JNI preprocessor (`libvision_prep.so`) and ONNX Runtime Android (`XNNPACK` execution provider).
  - Universal chessboard localization via `YoloBoardLocator` (`chess_yolo.onnx`, unloaded after `Auto-Detect`) with 8×8 `CheckerboardFallbackLocator` and `SobelBoardSnapper` fallback.
  - 64×13 square classification (`FenifyBoardReader` / `board_reader.onnx`), `PieceColorVerifier`, `NeuralBoardTracker` (1-ply/2-ply legal move disambiguation & weighted `AUTO` orientation lock), and mask-aware `FrameChangeDetector`.
  - Pure-Kotlin dual-polarity `ClockDetector` supporting dark- and light-mode digital clocks with automatic game-over flag debouncing.
- **Stockfish 19 Engine & Time Management (`:core:engine`, `:core:controller`)**
  - Cross-compiled Stockfish 19 (`libstockfish.so` with embedded NNUE `nn-1a298aa575a0.nnue`) paired with `libsf_reap_wrapper.so` (`prctl(PR_SET_PDEATHSIG, SIGKILL)`).
  - `ThermalGovernor` and `ClockTimeManager` (`AUTO_CLOCK`, `NORMAL`, `FAST`, sub-20 s scramble, and sub-10 s ultra-bullet profiles) orchestrated by `AnalysisStateMachine`.
- **Single-Layer Hardware-Accelerated Overlay & HUD (`:service:overlay`)**
  - Renders MultiPV 1–3 arrows, opponent threat dashed arrow, hollow square brackets, docked eval bar, and board-lock indicator via single-layer `BoardOverlayView.onDraw()`.
  - Uses trusted `TYPE_ACCESSIBILITY_OVERLAY` (`alpha = 1.0f`) when Accessibility is connected, falling back to cropped, touch-safe `TYPE_APPLICATION_OVERLAY` (`OverlayTouchSafety` compliant with Android 12–16 `BLOCK_UNTRUSTED_TOUCHES` limits).
  - Draggable `FloatingHudPillView`, `RegionSelectorOverlayView` with live 8×8 grid & loupe, and `FlagSecureProbeOverlay`.
- **Optional Autoclick Automation (`:service:autoclick`)**
  - Overlay Mode works 100% without Accessibility permissions.
  - Opt-in minimal-privilege `ChessAccessibilityService` (`canPerformGestures="true"`, `canRetrieveWindowContent="false"` — zero UI tree scraping), `GestureExecutor` (Tap-Tap and curved Drag with `28 dp` edge clamping), and `PromotionCoordinator` (Lichess & Chess.com promotion pickers).
- **Gruvbox Material UI (`:app`)**
  - Jetpack Compose interface in **Gruvbox Material Light (Strong Contrast)** default and **Dark** companion theme (`DashboardScreen`, `SettingsScreen`, `OnboardingWizardScreen`, `LogConsoleSheet`), with non-blocking OEM setup tips in `OemGuidanceProvider`.

---

## Module Architecture

| Module | Role |
| :--- | :--- |
| `:app` | Compose UI, theming, `AppContainer`, `MainAppViewModel`, `OemGuidanceProvider`, `full` / `slim` flavors |
| `:core:model` | Pure Kotlin contracts (`ChessConfig`, `ScreenRect`, `AnalysisResult`, `MachineState`, telemetry) |
| `:core:chess` | Pure Kotlin 64-bit bitboard engine, SAN/UCI/FEN parser, legal move matching |
| `:core:vision` | NEON JNI preprocessor, ONNX Runtime wrappers, board/clock detection, frame diffing |
| `:core:engine` | Stockfish 19 UCI client, `libsf_reap_wrapper.so`, thermal throttling, clock time management |
| `:core:controller` | `AnalysisStateMachine`, DataStore `PreferencesRepository`, controller ports |
| `:service:capture` | `ScreenCaptureForegroundService` (`mediaProjection`), frame pipeline, display geometry |
| `:service:overlay` | `OverlayCoordinator`, `BoardOverlayView`, `FloatingHudPillView`, `OverlayTouchSafety` |
| `:service:autoclick` | `ChessAccessibilityService`, `AccessibilityBridge`, `GestureExecutor`, `PromotionCoordinator` |

### Product Flavors
- **`full`**: Bundles `board_reader.onnx` and `chess_yolo.onnx` directly in `app/src/full/assets/models/`.
- **`slim`**: Lightweight APK without bundled ONNX weights; models can be imported at runtime via the UI (`Import Model`).

---

## Prerequisites & Fresh-Clone Asset Setup

Large binaries and keystore credentials are intentionally excluded from Git (see `.gitignore`):

1. **Java & Android SDK**
   - JDK 21 (e.g., Android Studio's bundled JBR) and Android SDK (`compileSdk = 36`, NDK `27.2.12479018`, CMake).
2. **Stockfish 19 (`libstockfish.so` & `libsf_reap_wrapper.so`)**
   - Cross-compile 16 KB page-size aligned (`-Wl,-z,max-page-size=16384`) `arm64-v8a` binaries into `core/engine/src/main/jniLibs/arm64-v8a/`:
   ```powershell
   & .\scripts\build_stockfish_android.ps1 -StockfishSrcDir "<path\to\stockfish\src>"
   ```
3. **ONNX Models (for `full` flavor builds)**
   - Generate or place `board_reader.onnx` and `chess_yolo.onnx` into `app/src/full/assets/models/`:
   ```powershell
   python scripts/quantize_models.py
   ```
   - Or build/install the `slim` flavor (`assembleSlimDebug`) and import `.onnx` files in-app.
4. **Release Signing (Optional for `assembleFullRelease`)**
   - Provide `RELEASE_STORE_FILE`, `RELEASE_STORE_PASSWORD`, `RELEASE_KEY_ALIAS`, and `RELEASE_KEY_PASSWORD` via gitignored `local.properties` or environment variables.

---

## Build, Test & Verification (Windows PowerShell)

```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"

# 1. Run unit tests across all 9 modules sequentially
.\gradlew.bat :core:model:test :core:chess:test --console=plain
.\gradlew.bat testDebugUnitTest --console=plain
.\gradlew.bat :app:testFullDebugUnitTest --console=plain

# 2. Build R8-minified, 16 KB aligned release APK & run lint
.\gradlew.bat assembleFullRelease --console=plain
.\gradlew.bat lintFullRelease --console=plain

# 3. Verify 16 KB zip alignment (Android 15/16/17+)
& "$env:ANDROID_HOME\build-tools\36.1.0\zipalign.exe" -c -P 16 -v 4 `
  "app\build\outputs\apk\full\release\app-full-release.apk"
```

---

## Device Installation & OEM Notes

- **Preserve Permissions During Updates:** Update existing installations in-place rather than uninstalling or running `adb shell am force-stop`, so Android Accessibility and Restricted Settings grants stay intact:
  ```powershell
  & "$env:ANDROID_HOME\platform-tools\adb.exe" -s <serial> install -r `
    "app\build\outputs\apk\full\release\app-full-release.apk"
  ```
- **Screen Capture (`MediaProjection`):** Select **Entire screen** (not Single app). Avoid apps/activities that set `FLAG_SECURE` (e.g., native Chess.com `RealGameActivity` or Google Search Custom Tabs); play in Chrome (`ChromeTabbedActivity`) or the Lichess app.
- **Samsung One UI (Android 13–16):** Disable **Auto Blocker** before browser sideloading (or install via `adb install`), enable **App Info → ⋮ → Allow restricted settings** if Accessibility is greyed out, and set **Battery → Unrestricted**.
- **OPPO ColorOS / OxygenOS / Realme UI:** Whitelist the app in **Phone Manager → Block suspicious app activities**, tap **Keep it on** on any one-time Accessibility prompt, and exit via in-app **Stop & Exit** or HUD **✕**.
