# Presenter Speaker Notes — ChessScreenAnalyzerAndroid (PROSOL)

> Slide-by-slide speaker script matching `docs/PROSOL_ChessScreenAnalyzerAndroid_Presentation.pptx` (11 slides, ~10–12 minutes total + Q&A).

---

## Slide 1 — ChessScreenAnalyzerAndroid (Cover)
- **Key Beat:** Introduce yourself, the audience (**PROSOL**), and the core framing.
- **Script:**
  *"Good afternoon everyone—thank you for having me at PROSOL. My name is Hamid Aliyev, and today I'm presenting **ChessScreenAnalyzerAndroid**—an offline-first Android 10–17 systems engineering project combining on-device computer vision, a cross-compiled native chess engine, and real-world Android OS security engineering."*

---

## Slide 2 — Project Vision & Engineering Challenge
- **Key Beat:** Explain why building this offline and root-free on Android is hard.
- **Script:**
  *"The engineering goal was simple to state and hard to build cleanly: analyze a chessboard on an Android screen in real time, **100% offline**, **without root**, and **without breaking modern Android security boundaries**. That meant solving three constraints at once: zero network permissions so screen buffers never leave RAM; sub-second latency across JNI, ONNX neural inference, and Stockfish 19; and surviving real-world OEM and Android 12–16 guardrails on Samsung One UI and OPPO ColorOS."*

---

## Slide 3 — System Architecture: 9-Module Pipeline
- **Key Beat:** Walk left-to-right across the pipeline diagram.
- **Script:**
  *"Here is the end-to-end architecture across 9 Gradle modules. `MediaProjection` captures raw RGBA frames into a foreground service. Those frames go straight into `libvision_prep.so`, a C++17 NEON JNI library that crops and builds normalized NCHW float tensors in memory. ONNX Runtime runs our YOLO board detector and 64-square classifier, feeding `NeuralBoardTracker`, which validates every move against a pure-Kotlin bitboard engine. `AnalysisStateMachine` then queries cross-compiled Stockfish 19 over UCI pipes and renders guidance through a single-layer hardware-accelerated overlay—or an optional minimal-privilege Accessibility service."*

---

## Slide 4 — Technology Stack Deep Dive
- **Key Beat:** Briefly scan the 6 Bento cards—connect each tech to why it was chosen.
- **Script:**
  *"On the UI side, it's Kotlin 2.2.0 and Jetpack Compose with Coroutines and Flow. For ML, ONNX Runtime 1.32.0 with the XNNPACK execution provider runs FP32 YOLO and board-reader models—and we support both a `full` flavor with bundled weights and a `slim` flavor for runtime import. Performance-critical pixel math runs in C++17 NDK 27.2 with ARM NEON, while Stockfish 19 runs natively with embedded NNUE and a custom C `prctl` reaper wrapper. Finally, the release APK is R8-minified, v2+v3 signed, and 16 KB ELF page-aligned."*

---

## Slide 5 — Inside the Vision & Engine Loop
- **Key Beat:** Explain why neural nets alone aren't enough—you need deterministic verification.
- **Script:**
  *"Raw neural outputs on mobile screens can flicker—especially under board highlights or castling animations. So we layer deterministic verification around the models: `YoloBoardLocator` snaps edges with `SobelBoardSnapper` and falls back to an 8×8 integral-image `CheckerboardFallbackLocator`. `PieceColorVerifier` inspects pixel luminance and border-ring backgrounds so highlighted cream tiles never flip piece colors. Then `NeuralBoardTracker` verifies every transition against our 10,000-position parity-tested legal move generator, while a pure-Kotlin dual-polarity `ClockDetector` dynamically scales Stockfish search time down to 40 ms in under-10-second ultra-bullet."*

---

## Slide 6 — Android Security & OS Internals (Tailored for PROSOL)
- **Key Beat:** This is the centerpiece slide for PROSOL's cybersecurity engineers—spend ~2 minutes here.
- **Script:**
  *"Since we're at PROSOL, I want to highlight four real Android security mechanisms we diagnosed on live hardware:*
  *First, **`FLAG_SECURE` and `OplusScreenSecurityMask`**: on ColorOS 17, protected activities like Chess.com's `RealGameActivity` cause `SurfaceFlinger` to withhold pixels. Rather than trying to bypass `FLAG_SECURE`, we built deterministic blank-frame detection and a `64×64` sentinel probe so the app diagnoses the block cleanly.*
  *Second, **Android 12–16 `BLOCK_UNTRUSTED_TOUCHES`**: `InputDispatcher` logs on my Samsung S24 Ultra proved that nesting a `SurfaceView` inside `BoardOverlayView` stacked two `0.78` opacity layers—resulting in `0.9516 > 0.80` cumulative alpha—causing Android to silently drop touches. We eliminated the `SurfaceView`, switched to single-layer `onDraw()`, and use trusted `TYPE_ACCESSIBILITY_OVERLAY` when Accessibility is connected, falling back to a board-cropped `<= 0.78` window via `OverlayTouchSafety`.*
  *Third, **Minimal-Privilege Accessibility & OEM Guards**: Overlay mode requires zero Accessibility access, and even opt-in Autoclick declares `canRetrieveWindowContent="false"`—so it can never scrape screen text or passwords.*
  *Fourth, **Native & Manifest Hardening**: zero `INTERNET` permissions, `allowBackup="false"`, R8 full-mode keep rules for JNI and Kotlinx Serialization, `prctl(PR_SET_PDEATHSIG, SIGKILL)` so Stockfish never lingers as an orphan process, and 16 KB `0x4000` ELF alignment across all 7 native `.so` libraries."*

---

## Slide 7 — Honest AI-Assisted Engineering Workflow
- **Key Beat:** Be completely candid about which AI tools played which role and what you owned.
- **Script:**
  *"I also want to be completely transparent about my AI-assisted engineering workflow. I used four specialized stages: **Claude Code + DeepSeek** for the initial 9-module scaffold and bitboard parity core; **DSH (DeepSeek Harness) + DeepSeek** for iterative vision heuristics and unit tests; **Gemini (Neon High) via Google AI Pro** for architecture trade-offs and Gruvbox Material design discussions; and **Google Antigravity** as the final orchestrator for live ADB `logcat` and `InputDispatcher` forensics, Compose previews, and release hardening. The key lesson: AI accelerates implementation, but the human engineer still owns architecture, real-device forensics, security boundaries, and verification."*

---

## Slide 8 — Verification, Testing & Multi-Device Results
- **Key Beat:** Cite only exact verified numbers.
- **Script:**
  *"Every claim is backed by repeatable verification gates: **170 unit tests** passing with zero failures and zero skipped across all 9 modules—including `perft(1..5)` and **10,000 `python-chess` parity vectors**; **0 lint errors** on `lintFullRelease`; a **309.85 MiB** (`324,905,298` bytes) R8-minified, v2+v3 signed release APK; **7 out of 7** ARM64 `.so` libraries verified at `0x4000` 16 KB alignment; and end-to-end validation on real **OPPO Find X9 Ultra** (ColorOS 17 / Android 16) and **Samsung Galaxy S24 Ultra** hardware."*

---

## Slide 9 — UI/UX Craft: Gruvbox Material Design System
- **Key Beat:** Point to the rendered Light and Dark app screens.
- **Script:**
  *"Technical tools shouldn't feel like messy debug consoles. We designed a calm, high-contrast **Gruvbox Material Light** default (`#F9F5D7` warm parchment, `#4F3829` espresso ink, `#C35E0A` terracotta accent) paired with a `#282828` **Dark** companion theme, vector Staunton pieces, hairline-divided Settings, and an OEM-aware Onboarding Wizard—plus a compact floating HUD pill that hides automatically whenever the main app is in the foreground."*

---

## Slide 10 — Sources & Technical References
- **Key Beat:** Briefly credit official documentation, open-source engines, and tools.
- **Script:**
  *"All technical references are grounded in official Android Developers documentation—particularly `MediaProjection`, `AccessibilityService`, `BLOCK_UNTRUSTED_TOUCHES`, 16 KB page alignment, and R8—alongside GPLv3 Stockfish 19, Microsoft ONNX Runtime, Kotlin/Compose Material 3, the Gruvbox Material palette, and the AI and design tools documented earlier."*

---

## Slide 11 — Thank You for Listening
- **Key Beat:** Warm close and open the floor to PROSOL's engineering team.
- **Script:**
  *"Thank you for listening. I'd love to take your questions—whether on the Android `InputDispatcher` forensics, 16 KB ELF compilation, JNI/ONNX pipeline, or how I structured the AI-assisted verification workflow."*
