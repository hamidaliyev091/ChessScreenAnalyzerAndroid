# Presenter Technical Mastery Guide — PROSOL Briefing

> **Goal:** Equip you to walk into **PROSOL** and explain every architectural layer, OS security mechanism, real-device debugging story, and AI-assisted workflow choice from memory with precision and honesty.

---

## 1. 30-Second Elevator Pitch

> *"ChessScreenAnalyzerAndroid is a 100% offline, root-free Android 10–17 application built across 9 Gradle modules. It captures the screen via `MediaProjection`, preprocesses frames in C++17 NEON JNI, runs two FP32 ONNX models (`chess_yolo` and `board_reader`), validates legal transitions through a pure-Kotlin bitboard engine, searches with cross-compiled Stockfish 19 over UCI pipes, and renders a single-layer overlay (plus optional minimal-privilege Accessibility gestures). What made this project especially interesting from an engineering and security standpoint was diagnosing real Android 12–16 OS guardrails—like `FLAG_SECURE`, `BLOCK_UNTRUSTED_TOUCHES`, 16 KB ELF page alignment, and R8 hardening—directly on OPPO Find X9 Ultra and Samsung Galaxy S24 Ultra hardware."*

---

## 2. Plain-English + Deep Technical Layer Breakdown

### Layer 1: 9-Module Clean Architecture
- **Plain English:** Instead of putting UI, AI, chess rules, and Android services in one monolith, the app is split into 9 focused modules: pure-Kotlin logic at the bottom (`:core:model`, `:core:chess`), heavy compute in the middle (`:core:vision`, `:core:engine`), a central brain (`:core:controller`), three isolated Android system services (`:service:capture`, `:service:overlay`, `:service:autoclick`), and the Compose UI (`:app`).
- **Deep Technical Details:**
  - `:core:model` & `:core:chess` have **zero** Android SDK imports—so our 64-bit bitboard engine (`ChessBoard`, `MoveGenerator`, `BoardDiffMatcher`, `FenValidator`) runs natively on the JVM and passes `perft(1..5)` plus **10,000 `python-chess` parity vectors** (`contracts/parity_vectors.json`) with zero mismatches.
  - All 9 modules compile under Kotlin `2.2.0`, AGP `8.13.0`, `minSdk = 29`, `targetSdk = 36`, `compileSdk = 36`, `arm64-v8a` only.

### Layer 2: Capture -> C++ JNI -> ONNX Vision -> Tracker
- **Plain English:** Android gives us a virtual screen buffer. A C++ NEON library crops and normalizes the pixels directly in memory, two ONNX neural nets find the board and classify all 64 squares, a color verifier prevents cream/highlighted squares from tricking the model, and a move tracker confirms only legal chess moves happened.
- **Deep Technical Details:**
  - **Capture (`:service:capture`):** `CaptureForegroundService` (`foregroundServiceType="mediaProjection"`, `exported="false"`) runs an `ImageReader` (`RGBA_8888`, max 2 images). `ScreenCapturePipeline.invalidateCachedFrame()` drains pending buffers on foreground changes so LTPO static displays never replay stale black frames.
  - **C++17 NEON JNI (`libvision_prep.so`):** `NativeVisionPrep` writes directly from `ByteBuffer` to `FloatBuffer` (NCHW), masks out `excludeRects` (our HUD pill) for YOLO, and handles arbitrary `rowStride`/`pixelStride` plus `180°` flip when `BLACK_BOTTOM`.
  - **ONNX Runtime `1.32.0` (`XNNPACK`):**
    - `YoloBoardLocator` (`chess_yolo.onnx`) evaluates top-8 candidates (`>= 0.18f`) and snaps edges via `SobelBoardSnapper` (4.5% horizontal edge tolerance). After `Auto-Detect` succeeds, `closeYolo()` immediately frees YOLO memory.
    - `CheckerboardFallbackLocator` uses 2D integral images (`scoreCheckerboard8x8` + `scoreGridComb8x8`) as a deterministic fallback.
    - `FenifyBoardReader` (`board_reader.onnx`) classifies `64×13` squares, resolves `AUTO` orientation using weighted screen-row center-of-mass, and runs `PieceColorVerifier` (`p65Luma` + `brightNeutralWhiteFrac >= 0.26f` + `darkBodyFrac >= 0.45f` with border-ring background subtraction).
  - **Tracker & Clock:** `NeuralBoardTracker` matches 1-ply/2-ply legal moves, disambiguates 1-square color flips and post-castling noise, and debounces jumps behind `>= 3` agreeing high-confidence (`>= 0.85f`) frames. Pure-Kotlin `ClockDetector` reads `LIGHT_ON_DARK` and `DARK_ON_LIGHT` clocks (requiring **both** top and bottom clocks) and debounces `00:00` / `0.0` flags across 2 frames.

### Layer 3: Stockfish 19 ARM64 UCI + Adaptive Budgeting (`:core:engine`)
- **Plain English:** We compiled Stockfish 19 with its neural network baked in as an ARM64 binary, wrapped it in a tiny C guardian so Android never leaves zombie engine processes behind, and dynamically adjust search time based on your chess clock and phone temperature.
- **Deep Technical Details:**
  - `AndroidStockfishProcessFactory` runs `libsf_reap_wrapper.so` -> `libstockfish.so` (embedded `nn-1a298aa575a0.nnue`) on a **persistent single spawn thread**. Why? Because `prctl(PR_SET_PDEATHSIG, SIGKILL)` ties the child process to the *parent thread* in Linux; spawning on a pooled `Dispatchers.IO` thread would kill Stockfish as soon as that worker thread exits!
  - `ClockTimeManager` scales `ScrambleTimingProfile`:
    - `> 180 s` / `NORMAL`: configured time/depth, `320 ms` settle, `50 ms` tap / `95 ms` inter-tap.
    - `60–180 s`: `<= 380 ms` / `d14`, `320 ms` settle.
    - `20–60 s`: `<= 180 ms` / `d12`, `220 ms` settle.
    - `10–20 s` (`SCRAMBLE` / `FAST`): `<= 75 ms` / `d10`, `150 ms` settle, `35 ms` / `30 ms` taps, 1-frame stability.
    - `< 10 s` (`ULTRA_BULLET`): `<= 40 ms` / `d8`, `100 ms` settle, `28 ms` / `22 ms` taps, `pollIndex = 0` occupancy fallback.
  - `ThermalGovernor` listens to `PowerManager.addThermalStatusListener` (API 29+) to throttle or pause on `SEVERE` / `CRITICAL` heat.

### Layer 4: `AnalysisStateMachine` (`:core:controller`)
- **States:** `INIT`, `REGION_SELECT`, `CALIBRATE`, `IDLE`, `PAUSED`, `WAITING_OPPONENT`, `DETECTED_MOVE`, `ANALYZING`, `SHOWING_OVERLAY`, `CLICKING`, `VERIFYING`.
- **Key Guardrails:**
  - Suspends frame capture when `MainActivity` is in the foreground (`setOwnAppForeground(true)`).
  - Applies a `400 ms` transient cooldown on real app switches (ignoring `android`, `com.android.systemui`, and OEM screenshot packages).
  - Detects `isCheckmate()`, `isStalemate()`, `isInsufficientMaterial()`, and `00:00` clock flags -> `enterGameOver()` cleanly disarms with zero error vibrations and auto-clears on 2 consecutive `STARTING_BOARD_FEN` frames.
  - Enforces a single promotion verification retry (`360 ms` settle, `85 ms` dead-center tap) and loud auto-disarm alert if verification fails.

### Layer 5: Android Security & OS Internals (Core PROSOL Focus)
1. **`FLAG_SECURE` & `OplusScreenSecurityMask`:**
   - On OPPO `PMA110` (ColorOS 17 / Android 16), Chess.com's `RealGameActivity` sets `FLAG_SECURE`, and Google Search `CustomTabActivity` triggers `OplusScreenSecurityMask` / `ScreenProtectionController` (`screen_sharing_protection=1`). `SurfaceFlinger` withholds pixels from non-debuggable `MediaProjection`, returning black buffers.
   - We do **not** bypass `FLAG_SECURE`. Instead, `FlagSecureProbeOverlay` (`64×64` sentinel) and `VisionPreprocessor.sampleFrameLuminanceStats()` detect blank/secure frames and surface explicit diagnostics (`CAPTURE_BLOCKED_STATUS`).
2. **`BLOCK_UNTRUSTED_TOUCHES` (`0.95 > 0.80`) & `TYPE_ACCESSIBILITY_OVERLAY`:**
   - Android 12+ `InputDispatcher` drops touches through pass-through `TYPE_APPLICATION_OVERLAY` windows if total obscuring opacity exceeds `0.80`.
   - S24 Ultra logs proved our original `BoardOverlayView` + child `SurfaceView` stacked two `0.78` `USE_OPACITY` layers (`1 - (1 - 0.78)^2 = 0.9516 > 0.80`), silently blocking touches!
   - **Fix:** Removed `SurfaceView` so `BoardOverlayView` draws in a single hardware-accelerated `onDraw()` pass. When `ChessAccessibilityService` is connected, `OverlayCoordinator` uses `TYPE_ACCESSIBILITY_OVERLAY` (`alpha = 1.0f`, OS-trusted, exempt from `BLOCK_UNTRUSTED_TOUCHES`); otherwise it falls back to a board-cropped `TYPE_APPLICATION_OVERLAY` clamped to `<= 0.78f` by `OverlayTouchSafety`.
3. **Pre-Vsync Window Lifecycle Race:**
   - Checking `View.isAttachedToWindow` between rapid main-thread posts before the next vsync caused duplicate windows and orphaned overlays on Home. Fixed with `stateLock`, explicit added flags, and `attachedBoardWindows` pinning each view to its attaching `WindowManager`.
4. **16 KB (`0x4000`) ELF Alignment (Android 15/16/17+):**
   - Android 15+ devices with 16 KB kernel pages refuse to `dlopen()` `.so` files whose `PT_LOAD` segments are only 4 KB (`0x1000`) aligned. All 7 `arm64-v8a` `.so` libraries are linked with `-Wl,-z,max-page-size=16384` (`Align 0x4000`) and verified with `llvm-readelf -l` and `zipalign -c -P 16 -v 4`.
5. **R8 Full-Mode Hardening:**
   - Release builds shrink/obfuscate code (`386.80 MB` -> `309.85 MiB`) while `proguard-rules.pro` protects JNI native signatures (`NativeVisionPrep`), ONNX Runtime reflection, `@Serializable` enums/models (`**$$serializer`, `EnclosingMethod`), and DataStore Protobuf fields.

---

## 3. 60-Second Honest AI-Assisted Workflow Talking Track

> *"I want to be completely transparent about how this was engineered. I treated AI tools as specialized engineering stages while keeping 100% of the architecture decisions, security validation, and real-device debugging on myself:*
> - *First, **Claude Code with DeepSeek** helped me scaffold the 9-module structure and initial Kotlin bitboard and pipeline prototype.*
> - *Second, **DSH (DeepSeek Harness) with DeepSeek** accelerated iterative coding across the vision heuristics and unit test suites.*
> - *Third, I used **Gemini (Neon High) via Google AI Pro** as a design and prompt-architecture sounding board—for example, refining the Gruvbox Material UI hierarchy and state-machine edge cases.*
> - *Finally, I brought everything into **Google Antigravity** as an orchestrator to run live ADB `logcat` and `InputDispatcher` forensics on my OPPO Find X9 Ultra and Samsung S24 Ultra, verify Compose previews, harden R8 keep rules, and gate the 16 KB release build with 170 passing unit tests and 0 lint errors.*
> *AI wrote code fast, but every subtle Android OS bug—like `0.95 > 0.80` layer stacking, `PR_SET_PDEATHSIG` thread exit traps, and `FLAG_SECURE` cache stickiness—was solved through real hardware log forensics and automated test gates."*

---

## 4. 10 Anticipated PROSOL Technical & Cybersecurity Q&A

1. **Q: Accessibility services are a classic Android malware vector. How did you minimize the attack surface?**
   - **A:** Overlay mode doesn't require Accessibility at all. When opt-in `Autoclick` is used, `chess_accessibility_config.xml` sets `android:canRetrieveWindowContent="false"` and `android:canPerformGestures="true"`. It physically cannot read screen text, passwords, or view hierarchies—only gesture injection and `typeWindowStateChanged` package tracking (used solely to auto-disarm if you switch apps).

2. **Q: Explain `BLOCK_UNTRUSTED_TOUCHES` and how you fixed the `0.95 > 0.80` bug.**
   - **A:** Starting in Android 12 (API 31), `InputDispatcher` computes cumulative alpha across untrusted `TYPE_APPLICATION_OVERLAY` layers to stop tapjacking (`maximumObscuringOpacityForTouch`, default `0.80`). Our old `BoardOverlayView` wrapped a `SurfaceView`, creating two `0.78` `USE_OPACITY` layers (`1 - 0.22^2 = 0.9516 > 0.80`), so touches were dropped. Removing `SurfaceView` to draw in single-layer `onDraw()`, plus using `TYPE_ACCESSIBILITY_OVERLAY` when Accessibility is bound (or board-cropped `<= 0.78f` fallback via `OverlayTouchSafety`), eliminated the block cleanly.

3. **Q: Why didn't you try to bypass `FLAG_SECURE`?**
   - **A:** `FLAG_SECURE` is enforced inside `SurfaceFlinger` at the compositor level to protect sensitive content (banking, DRM, protected game windows). Trying to hook or bypass it requires root/Xposed or breaks OS security guarantees. Instead, we detect blank/secure buffers deterministically via `FlagSecureProbeOverlay` and luminance statistics and guide the user to non-secure browser/app surfaces.

4. **Q: How can a security auditor verify the app never exfiltrates screen captures?**
   - **A:** Check the merged manifest: zero `INTERNET` and zero `ACCESS_NETWORK_STATE` permissions, plus `android:allowBackup="false"`. Without `INTERNET`, the Linux kernel's network GID (`AID_INET`) blocks socket creation at the OS sandbox boundary—even if third-party code tried, it couldn't open a TCP/UDP socket.

5. **Q: Why did `libstockfish.so` need `libsf_reap_wrapper.so` and a single spawn thread?**
   - **A:** Android's OEM task killers (`lmkd`, ColorOS cleanup) send `SIGKILL` to the app process, which doesn't automatically kill native child processes spawned via `ProcessBuilder`. Our C wrapper calls `prctl(PR_SET_PDEATHSIG, SIGKILL)` right before `execv()`. Because Linux binds `PR_SET_PDEATHSIG` to the *spawning thread* rather than the whole process, spawning from a pooled coroutine thread kills Stockfish when the thread retires—so `AndroidStockfishProcessFactory` pins spawning to one persistent daemon thread.

6. **Q: What breaks in R8 full-mode when shipping JNI, ONNX, and Kotlinx Serialization?**
   - **A:** R8 aggressively strips unused enum values, reflection metadata (`EnclosingMethod`), and generated `$$serializer` companions. On our first release test on OPPO `PMA110`, R8 stripping broke serialization/manifest lookups until we added explicit `-keep` rules in `app/proguard-rules.pro` for `NativeVisionPrep`, `ai.onnxruntime.**`, `core.model.**` enums/serializers, `CheckerboardFallbackLocator*`, and DataStore Protobuf `GeneratedMessageLite`.

7. **Q: Why does 16 KB (`0x4000`) ELF alignment matter for Android 15–17?**
   - **A:** Newer ARM64 SoCs and Android 15+ kernels support 16 KB memory pages for performance. If a native `.so` has `PT_LOAD` segments aligned to 4 KB (`0x1000`), the dynamic linker refuses to `mmap` them on 16 KB devices. We compiled CMake (`vision_prep`), Stockfish 19, and `sf_reap_wrapper` with `-Wl,-z,max-page-size=16384`, used ONNX Runtime `1.32.0`, and verify all 7 `.so` libs with `llvm-readelf -l` and `zipalign -c -P 16 -v 4`.

8. **Q: How do Android 13–16 Restricted Settings, Samsung Auto Blocker, and ColorOS affect sideloaded security tools?**
   - **A:** Android 13+ locks `BIND_ACCESSIBILITY_SERVICE` for sideloaded APKs behind `App Info → Allow restricted settings`; Samsung Auto Blocker blocks browser-downloaded APK installs (`adb install` works for dev/QA); and ColorOS Phone Manager flags active Accessibility + overlay apps as suspicious. Rather than fighting OEM guards, `OemGuidanceProvider` detects `Build.MANUFACTURER` solely for non-blocking onboarding cards explaining the official OS toggles—and we update via `adb install -r` without `force-stop` so grants persist.

9. **Q: What happens if a neural net misclassifies a piece or flips board orientation?**
   - **A:** The vision output is never trusted blindly. `PieceColorVerifier` checks luminance and chroma neutrality against tile background rings; `FenifyBoardReader` enforces weighted center-of-mass orientation checks; `NeuralBoardTracker` validates every transition against our 10k-parity pure-Kotlin legal move generator (`BoardDiffMatcher`) and requires `>= 3` agreeing high-confidence frames before adopting unexpected jumps.

10. **Q: How do you prevent AI-generated code from introducing silent regressions or security gaps?**
    - **A:** Every change must pass our automated gate: all `170` unit tests across 9 modules (including `perft` bitboard parity, Robolectric window/overlay lifecycle tests, and FSM security/cooldown tests), `lintFullRelease` (`0` errors), release R8 APK assembly + `apksigner` + `zipalign -P 16` verification, and live `adb logcat` validation on two distinct OEM devices.
