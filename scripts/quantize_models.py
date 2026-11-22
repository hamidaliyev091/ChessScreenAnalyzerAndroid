"""FP16 ONNX quantization and >=99.9% parity benchmark gate for ChessScreenAnalyzerAndroid.

Usage:
  1. Full pipeline (uses `uv run --with onnx --with onnxconverter-common` for conversion,
     then benchmarks in the active Python environment with PySide6/cv2/onnxruntime/chess):
       python scripts/quantize_models.py

  2. Split modes (for isolated environments):
       uv run --with onnx --with onnxconverter-common python scripts/quantize_models.py --quantize-only --staging-dir <dir>
       python scripts/quantize_models.py --benchmark-only --staging-dir <dir>
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import shutil
import subprocess
import sys
import tempfile
import time
import warnings
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence, Tuple

SCRIPT_DIR = Path(__file__).resolve().parent
ANDROID_REPO_ROOT = SCRIPT_DIR.parent
DEFAULT_DESKTOP_ROOT = ANDROID_REPO_ROOT.parent.parent / "Tools" / "ChessScreenAnalyzer"
DEFAULT_MODELS_OUT = ANDROID_REPO_ROOT / "app" / "src" / "full" / "assets" / "models"
DEFAULT_PARITY_VECTORS = ANDROID_REPO_ROOT / "contracts" / "parity_vectors.json"

MIN_SQUARE_AGREEMENT = 0.9990
MIN_YOLO_IOU = 0.98


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        while True:
            chunk = f.read(1024 * 1024)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest().upper()


def quantize_fp16(desktop_models_dir: Path, staging_dir: Path) -> Dict[str, Any]:
    """Convert desktop FP32 ONNX models to FP16 keeping float32 model I/O types."""
    import onnx
    from onnxconverter_common import float16

    staging_dir.mkdir(parents=True, exist_ok=True)
    results: Dict[str, Any] = {}

    for name in ("chess_yolo.onnx", "board_reader.onnx"):
        src_path = desktop_models_dir / name
        if not src_path.is_file():
            raise FileNotFoundError(f"Missing desktop ONNX model: {src_path}")

        t0 = time.perf_counter()
        model_fp32 = onnx.load(str(src_path))
        with warnings.catch_warnings():
            warnings.simplefilter("ignore", UserWarning)
            model_fp16 = float16.convert_float_to_float16(
                model_fp32,
                keep_io_types=True,
            )

        out_path = staging_dir / name
        onnx.save(model_fp16, str(out_path))
        elapsed = time.perf_counter() - t0

        in_types = [(i.name, i.type.tensor_type.elem_type) for i in model_fp16.graph.input]
        out_types = [(o.name, o.type.tensor_type.elem_type) for o in model_fp16.graph.output]
        for nm, et in in_types + out_types:
            if et != onnx.TensorProto.FLOAT:
                raise RuntimeError(f"Expected float32 I/O on {name}:{nm}, got elem_type={et}")

        results[name] = {
            "source_path": str(src_path),
            "fp16_path": str(out_path),
            "source_size_bytes": src_path.stat().st_size,
            "fp16_size_bytes": out_path.stat().st_size,
            "source_sha256": sha256_file(src_path),
            "fp16_sha256": sha256_file(out_path),
            "convert_seconds": round(elapsed, 3),
            "io_types_float32": True,
        }
        print(
            f"[quantize] {name}: {results[name]['source_size_bytes'] / (1024 * 1024):.2f} MiB -> "
            f"{results[name]['fp16_size_bytes'] / (1024 * 1024):.2f} MiB ({elapsed:.2f}s)"
        )

    return results


def _box_iou(a: Tuple[int, int, int, int], b: Tuple[int, int, int, int]) -> float:
    ax, ay, aw, ah = a
    bx, by, bw, bh = b
    ix1 = max(ax, bx)
    iy1 = max(ay, by)
    ix2 = min(ax + aw, bx + bw)
    iy2 = min(ay + ah, by + bh)
    inter = max(0, ix2 - ix1) * max(0, iy2 - iy1)
    union = aw * ah + bw * bh - inter
    return inter / float(union) if union > 0 else 0.0


def _collect_benchmark_positions(parity_path: Path) -> List[Tuple[str, str]]:
    """Return diverse (placement_fen, tag) pairs across openings, middlegames, endgames, promotions."""
    selected: List[Tuple[str, str]] = [
        ("rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR", "startpos"),
        ("rnbqkbnr/p3pppp/8/1p6/2pPP3/8/1P3PPP/RNBQKBNR", "cxb5_midgame"),
        ("8/5pk1/6p1/8/3Q4/8/5PPP/6K1", "endgame_q"),
        ("8/4K3/8/1B6/6b1/4k3/6p1/8", "promo_pre_g2g1"),
        ("8/4K3/8/1B6/6b1/4k3/8/6q1", "promo_post_g1q"),
        ("k7/2P5/8/8/8/8/8/4K3", "promo_pre_c7c8"),
        ("2N1k3/8/8/8/8/8/8/4K3", "promo_post_underpromo_n"),
        ("2R1k3/8/8/8/8/8/8/4K3", "promo_post_underpromo_r"),
        ("r3k2r/p1ppqpb1/bn2pnp1/3PN3/1p2P3/2N2Q1p/PPPBBPPP/R3K2R", "kiwipete"),
        ("r2q3r/pp1Bk1pp/4pp2/2ppN2b/3P1B2/Q3P3/P1P2PPP/b4K1R", "debug_0_input"),
        ("4k3/8/8/8/8/8/8/4K2R", "endgame_kr"),
        ("8/8/3k4/8/3P4/3K4/8/8", "endgame_kp"),
    ]

    if parity_path.is_file():
        data = json.loads(parity_path.read_text(encoding="utf-8"))
        seen = {p for p, _ in selected}
        step = max(1, len(data.get("positions", [])) // 80)
        for idx, item in enumerate(data.get("positions", [])):
            if not item.get("valid"):
                continue
            placement = item["fen"].split()[0]
            if placement in seen:
                continue
            if idx % step == 0 or len(selected) < 32:
                seen.add(placement)
                selected.append((placement, f"parity_{idx}"))
            if len(selected) >= 80:
                break

    return selected


def run_benchmark(
    desktop_root: Path,
    staging_dir: Path,
    parity_path: Path,
) -> Dict[str, Any]:
    """Benchmark FP16 models against FP32 models across >=64 boards and composite YOLO scenes."""
    os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
    if str(desktop_root) not in sys.path:
        sys.path.insert(0, str(desktop_root))

    import chess
    import cv2
    import numpy as np
    import onnxruntime as ort
    from PySide6.QtCore import QByteArray, QRectF
    from PySide6.QtGui import QColor, QImage, QPainter, QRadialGradient
    from PySide6.QtSvg import QSvgRenderer
    from PySide6.QtWidgets import QApplication

    from src.chess_engine.fen_builder import parse_fen_board
    from src.ui.widgets import _piece_svg
    from src.vision.neural_detector import (
        NeuralBoardLocator,
        NeuralBoardReader,
        validate_neural_placement,
    )

    _ = QApplication.instance() or QApplication([])

    def render_board(
        placement_fen: str,
        size: int,
        light_hex: str,
        dark_hex: str,
        black_bottom: bool,
        highlights: Tuple[str, ...],
        hl_light_hex: str,
        hl_dark_hex: str,
        check_sq: Optional[str],
        dark_piece_fill: str,
    ) -> np.ndarray:
        pieces = parse_fen_board(placement_fen + " w - - 0 1")
        assert pieces is not None
        img = QImage(size, size, QImage.Format_RGB888)
        p = QPainter(img)
        p.setRenderHint(QPainter.Antialiasing)
        sq_sz = size / 8.0
        hl_set = set(highlights)

        for fen_idx in range(64):
            r, c = fen_idx // 8, fen_idx % 8
            sr, sc = (7 - r, 7 - c) if black_bottom else (r, c)
            sqname = chr(ord("a") + c) + str(8 - r)
            rect = QRectF(sc * sq_sz, sr * sq_sz, sq_sz, sq_sz)
            is_l = (r + c) % 2 == 0
            if sqname in hl_set:
                p.fillRect(rect, QColor(hl_light_hex if is_l else hl_dark_hex))
            else:
                p.fillRect(rect, QColor(light_hex if is_l else dark_hex))
            if check_sq == sqname:
                grad = QRadialGradient(rect.center(), sq_sz * 0.55)
                grad.setColorAt(0.0, QColor(235, 30, 30, 230))
                grad.setColorAt(0.65, QColor(220, 20, 20, 140))
                grad.setColorAt(1.0, QColor(220, 20, 20, 0))
                p.fillRect(rect, grad)
            ch = pieces[fen_idx]
            if ch:
                svg = (
                    _piece_svg(ch)
                    .replace(b'stroke="#CBD5E1"', b'stroke="#111111"')
                    .replace(b'fill="#12161E"', f'fill="{dark_piece_fill}"'.encode("ascii"))
                )
                pad = sq_sz * 0.06
                QSvgRenderer(QByteArray(svg)).render(p, rect.adjusted(pad, pad, -pad, -pad))
        p.end()

        ptr = img.constBits()
        arr = np.frombuffer(ptr, dtype=np.uint8).reshape((size, img.bytesPerLine()))[:, : size * 3]
        rgb = arr.reshape((size, size, 3)).copy()
        return cv2.cvtColor(rgb, cv2.COLOR_RGB2BGR)

    fp32_reader_path = desktop_root / "models" / "board_reader.onnx"
    fp32_yolo_path = desktop_root / "models" / "chess_yolo.onnx"
    fp16_reader_path = staging_dir / "board_reader.onnx"
    fp16_yolo_path = staging_dir / "chess_yolo.onnx"

    # Benchmark using CPUExecutionProvider to mirror mobile CPU/XNNPACK behavior cleanly
    opts = ort.SessionOptions()
    opts.log_severity_level = 3
    fp32_reader_sess = ort.InferenceSession(str(fp32_reader_path), opts, providers=["CPUExecutionProvider"])
    fp16_reader_sess = ort.InferenceSession(str(fp16_reader_path), opts, providers=["CPUExecutionProvider"])
    fp32_yolo_sess = ort.InferenceSession(str(fp32_yolo_path), opts, providers=["CPUExecutionProvider"])
    fp16_yolo_sess = ort.InferenceSession(str(fp16_yolo_path), opts, providers=["CPUExecutionProvider"])

    reader_fp32 = NeuralBoardReader(session=fp32_reader_sess, provider_name="CPUExecutionProvider")
    reader_fp16 = NeuralBoardReader(session=fp16_reader_sess, provider_name="CPUExecutionProvider")
    locator_fp32 = NeuralBoardLocator(session=fp32_yolo_sess, provider_name="CPUExecutionProvider")
    locator_fp16 = NeuralBoardLocator(session=fp16_yolo_sess, provider_name="CPUExecutionProvider")

    themes = [
        ("lichess_brown", "#F0D9B5", "#B58863", "#CDD26A", "#AAA23A", "#181818"),
        ("chesscom_green", "#EEEED2", "#769656", "#F6F669", "#BACA2B", "#1E1E1E"),
        ("lichess_blue", "#DEE3E6", "#8CA2AD", "#9BC7E3", "#6AA0C7", "#181818"),
        ("lichess_dark", "#8B8987", "#5B5957", "#A3A06A", "#7A7742", "#141414"),
        ("chesscom_walnut", "#D8C3A5", "#8E6542", "#E6D367", "#B8A236", "#181818"),
        ("lichess_purple", "#E8EDF9", "#B7C0D8", "#B6C9E8", "#89A5D1", "#1B1B1B"),
        ("lichess_olive", "#D5D8C0", "#7A8D5E", "#CDD26A", "#AAA23A", "#181818"),
        ("chesscom_ice", "#EAE9D2", "#4B7399", "#C3D86B", "#7FA858", "#181818"),
    ]
    sizes = [480, 640, 720, 800, 960]

    positions = _collect_benchmark_positions(parity_path)
    # Use 80 synthetic rendered boards (= 5,120 squares)
    if len(positions) < 64:
        raise RuntimeError(f"Expected >= 64 positions, got {len(positions)}")

    total_squares = 0
    agree_squares = 0
    agree_boards = 0
    fp32_gt_squares = 0
    fp16_gt_squares = 0
    max_prob_diff = 0.0
    sum_prob_diff = 0.0
    prob_count = 0
    lat_fp32: List[float] = []
    lat_fp16: List[float] = []
    mismatches: List[Dict[str, Any]] = []

    for idx, (placement, tag) in enumerate(positions):
        t_name, light_h, dark_h, hll_h, hld_h, d_fill = themes[idx % len(themes)]
        sz = sizes[idx % len(sizes)]
        black_bottom = (idx % 2 == 1)

        gt_pieces = parse_fen_board(placement + " w - - 0 1")
        assert gt_pieces is not None

        # Choose realistic highlights & optional check square
        non_empty = [
            chr(ord("a") + (i % 8)) + str(8 - (i // 8))
            for i, p in enumerate(gt_pieces)
            if p is not None
        ]
        empty = [
            chr(ord("a") + (i % 8)) + str(8 - (i // 8))
            for i, p in enumerate(gt_pieces)
            if p is None
        ]
        hls: Tuple[str, ...] = ()
        if non_empty and empty and idx % 3 != 0:
            hls = (empty[idx % len(empty)], non_empty[idx % len(non_empty)])

        chk_sq: Optional[str] = None
        if idx % 5 == 0:
            for i, p in enumerate(gt_pieces):
                if p == "K":
                    chk_sq = chr(ord("a") + (i % 8)) + str(8 - (i // 8))
                    break

        img = render_board(
            placement_fen=placement,
            size=sz,
            light_hex=light_h,
            dark_hex=dark_h,
            black_bottom=black_bottom,
            highlights=hls,
            hl_light_hex=hll_h,
            hl_dark_hex=hld_h,
            check_sq=chk_sq,
            dark_piece_fill=d_fill,
        )

        orient_arg = "black_bottom" if black_bottom else "white_bottom"
        r32 = reader_fp32.read_board(img, orientation=orient_arg)
        r16 = reader_fp16.read_board(img, orientation=orient_arg)
        assert r32 is not None and r16 is not None

        lat_fp32.append(r32.latency_ms)
        lat_fp16.append(r16.latency_ms)

        sq_match = sum(1 for a, b in zip(r32.piece_chars, r16.piece_chars) if a == b)
        agree_squares += sq_match
        total_squares += 64
        if sq_match == 64:
            agree_boards += 1
        else:
            mismatches.append({"board_idx": idx, "tag": tag, "theme": t_name, "matched": sq_match})

        fp32_gt_squares += sum(1 for a, b in zip(r32.piece_chars, gt_pieces) if a == b)
        fp16_gt_squares += sum(1 for a, b in zip(r16.piece_chars, gt_pieces) if a == b)

        if r32.square_probs is not None and r16.square_probs is not None:
            diff = np.abs(r32.square_probs - r16.square_probs)
            max_prob_diff = max(max_prob_diff, float(diff.max()))
            sum_prob_diff += float(diff.sum())
            prob_count += diff.size

    # Also test real debug capture if present
    dbg_path = desktop_root / "logs" / "debug" / "0_input.png"
    if dbg_path.is_file():
        dbg = cv2.imread(str(dbg_path))
        if dbg is not None:
            r32 = reader_fp32.read_board(dbg, orientation="auto")
            r16 = reader_fp16.read_board(dbg, orientation="auto")
            if r32 is not None and r16 is not None:
                sq_match = sum(1 for a, b in zip(r32.piece_chars, r16.piece_chars) if a == b)
                agree_squares += sq_match
                total_squares += 64
                if sq_match == 64:
                    agree_boards += 1

    num_boards = total_squares // 64
    sq_agreement = agree_squares / float(total_squares)
    board_agreement = agree_boards / float(num_boards)
    fp32_gt_acc = fp32_gt_squares / float(len(positions) * 64)
    fp16_gt_acc = fp16_gt_squares / float(len(positions) * 64)

    # Composite desktop + mobile scenes for YOLO box IoU benchmark
    yolo_scenes: List[Tuple[str, Tuple[int, int], Tuple[int, int, int, int], List[Tuple[int, int, int, int]], int]] = [
        # (name, (canvas_w, canvas_h), (bx, by, bsize), exclude_rects, pos_idx)
        ("desktop_1080p_right", (1920, 1080), (980, 180, 720), [(20, 60, 420, 500)], 0),
        ("desktop_1080p_left", (1920, 1080), (140, 140, 760), [(1360, 120, 480, 600)], 1),
        ("desktop_1440p_center", (2560, 1440), (760, 220, 960), [(40, 60, 440, 520)], 2),
        ("desktop_1080p_small", (1920, 1080), (620, 240, 560), [(1400, 100, 460, 460)], 3),
        ("desktop_dark_theme", (1920, 1080), (880, 160, 720), [(30, 80, 380, 420)], 4),
        ("desktop_black_bottom", (1920, 1080), (800, 160, 760), [(30, 80, 380, 420)], 5),
        ("mobile_portrait_lichess", (1080, 2400), (40, 660, 1000), [(760, 120, 280, 160)], 6),
        ("mobile_portrait_chesscom", (1080, 2400), (24, 620, 1032), [(20, 2100, 300, 180)], 7),
        ("mobile_portrait_mid", (1080, 2340), (60, 680, 960), [], 8),
        ("mobile_portrait_browser", (1080, 2400), (48, 540, 984), [(700, 1900, 340, 180)], 9),
        ("mobile_landscape", (2400, 1080), (640, 90, 900), [(40, 60, 360, 400)], 10),
        ("mobile_tablet_1600", (2560, 1600), (800, 200, 1080), [(40, 60, 420, 500)], 11),
        ("desktop_1080p_walnut", (1920, 1080), (540, 140, 760), [(1450, 80, 400, 480)], 12),
        ("desktop_1080p_purple", (1920, 1080), (960, 150, 740), [(20, 60, 420, 500)], 13),
        ("mobile_portrait_olive", (1080, 2400), (40, 700, 1000), [], 14),
        ("mobile_portrait_ice", (1080, 2400), (36, 640, 1008), [], 15),
    ]

    fp16_vs_fp32_ious: List[float] = []
    fp32_gt_ious: List[float] = []
    fp16_gt_ious: List[float] = []
    yolo_lat_fp32: List[float] = []
    yolo_lat_fp16: List[float] = []
    yolo_failures: List[str] = []

    for s_idx, (s_name, (cw, ch), (bx, by, bsize), excludes, p_idx) in enumerate(yolo_scenes):
        placement, _ = positions[p_idx % len(positions)]
        t_name, light_h, dark_h, hll_h, hld_h, d_fill = themes[s_idx % len(themes)]
        scene = np.full((ch, cw, 3), 24, dtype=np.uint8)
        # Draw realistic app chrome panel behind board
        pad_x = max(20, int(bsize * 0.08))
        pad_top = max(40, int(bsize * 0.12))
        pad_bot = max(30, int(bsize * 0.10))
        cv2.rectangle(
            scene,
            (max(0, bx - pad_x), max(0, by - pad_top)),
            (min(cw - 1, bx + bsize + pad_x), min(ch - 1, by + bsize + pad_bot)),
            (38, 42, 48),
            -1,
        )
        cv2.rectangle(
            scene,
            (max(0, bx - pad_x), max(0, by - pad_top)),
            (min(cw - 1, bx + bsize + pad_x), min(ch - 1, by - pad_top + 48)),
            (52, 58, 66),
            -1,
        )
        board_img = render_board(
            placement_fen=placement,
            size=bsize,
            light_hex=light_h,
            dark_hex=dark_h,
            black_bottom=(s_idx % 2 == 1),
            highlights=(),
            hl_light_hex=hll_h,
            hl_dark_hex=hld_h,
            check_sq=None,
            dark_piece_fill=d_fill,
        )
        scene[by : by + bsize, bx : bx + bsize] = board_img

        # Draw mini-board inside first exclude_rect if large enough
        for ex, ey, ew, eh in excludes:
            ms = min(ew - 20, eh - 20)
            if ms >= 160:
                mini = render_board(
                    placement_fen="rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR",
                    size=ms,
                    light_hex="#F0D9B5",
                    dark_hex="#B58863",
                    black_bottom=False,
                    highlights=(),
                    hl_light_hex="#CDD26A",
                    hl_dark_hex="#AAA23A",
                    check_sq=None,
                    dark_piece_fill="#181818",
                )
                scene[ey + 10 : ey + 10 + ms, ex + 10 : ex + 10 + ms] = mini

        gt_box = (bx, by, bsize, bsize)
        res32 = locator_fp32.locate_board(scene, exclude_rects=excludes or None, reader=reader_fp32)
        yolo_lat_fp32.append(locator_fp32.last_latency_ms)
        res16 = locator_fp16.locate_board(scene, exclude_rects=excludes or None, reader=reader_fp16)
        yolo_lat_fp16.append(locator_fp16.last_latency_ms)

        if res32 is None or res16 is None:
            yolo_failures.append(f"{s_name}: res32={res32 is not None}, res16={res16 is not None}")
            fp16_vs_fp32_ious.append(0.0)
            fp32_gt_ious.append(_box_iou(res32[0], gt_box) if res32 else 0.0)
            fp16_gt_ious.append(_box_iou(res16[0], gt_box) if res16 else 0.0)
        else:
            box32, _ = res32
            box16, _ = res16
            fp16_vs_fp32_ious.append(_box_iou(box32, box16))
            fp32_gt_ious.append(_box_iou(box32, gt_box))
            fp16_gt_ious.append(_box_iou(box16, gt_box))

    mean_iou = float(np.mean(fp16_vs_fp32_ious))
    min_iou = float(np.min(fp16_vs_fp32_ious))
    mean_fp32_gt_iou = float(np.mean(fp32_gt_ious))
    mean_fp16_gt_iou = float(np.mean(fp16_gt_ious))

    gate_passed = (
        sq_agreement >= MIN_SQUARE_AGREEMENT
        and mean_iou >= MIN_YOLO_IOU
        and len(yolo_failures) == 0
    )

    metrics = {
        "gate_passed": gate_passed,
        "gate_thresholds": {
            "min_square_agreement": MIN_SQUARE_AGREEMENT,
            "min_yolo_iou": MIN_YOLO_IOU,
        },
        "board_reader": {
            "num_boards": num_boards,
            "num_squares": total_squares,
            "fp16_vs_fp32_square_agreement": round(sq_agreement, 6),
            "fp16_vs_fp32_square_agreement_pct": round(sq_agreement * 100.0, 4),
            "fp16_vs_fp32_board_agreement": round(board_agreement, 6),
            "fp32_gt_square_accuracy": round(fp32_gt_acc, 6),
            "fp16_gt_square_accuracy": round(fp16_gt_acc, 6),
            "max_abs_prob_diff": round(max_prob_diff, 6),
            "mean_abs_prob_diff": round(sum_prob_diff / max(1, prob_count), 8),
            "fp32_mean_cpu_ms": round(float(np.mean(lat_fp32)), 2),
            "fp16_mean_cpu_ms": round(float(np.mean(lat_fp16)), 2),
            "mismatched_boards": mismatches[:10],
        },
        "chess_yolo": {
            "num_scenes": len(yolo_scenes),
            "fp16_vs_fp32_mean_iou": round(mean_iou, 6),
            "fp16_vs_fp32_min_iou": round(min_iou, 6),
            "fp32_gt_mean_iou": round(mean_fp32_gt_iou, 6),
            "fp16_gt_mean_iou": round(mean_fp16_gt_iou, 6),
            "fp32_mean_cpu_ms": round(float(np.mean(yolo_lat_fp32)), 2),
            "fp16_mean_cpu_ms": round(float(np.mean(yolo_lat_fp16)), 2),
            "failures": yolo_failures,
        },
    }
    return metrics


def finalize_assets(
    desktop_models_dir: Path,
    staging_dir: Path,
    out_dir: Path,
    benchmark: Dict[str, Any],
) -> Dict[str, Any]:
    """Copy FP16 (if gate passed) or FP32 fallback models into assets/models and write manifest."""
    out_dir.mkdir(parents=True, exist_ok=True)
    use_fp16 = bool(benchmark["gate_passed"])
    chosen_format = "FP16" if use_fp16 else "FP32"

    models_meta: Dict[str, Any] = {}
    for name in ("chess_yolo.onnx", "board_reader.onnx"):
        fp32_src = desktop_models_dir / name
        fp16_src = staging_dir / name
        chosen_src = fp16_src if use_fp16 else fp32_src
        dst = out_dir / name
        shutil.copy2(chosen_src, dst)
        models_meta[name] = {
            "file": name,
            "format": chosen_format,
            "size_bytes": dst.stat().st_size,
            "sha256": sha256_file(dst),
            "source_fp32_size_bytes": fp32_src.stat().st_size,
            "source_fp32_sha256": sha256_file(fp32_src),
        }

    manifest = {
        "schema_version": 1,
        "generated_at_utc": datetime.now(timezone.utc).isoformat(),
        "selected_format": chosen_format,
        "gate_passed": use_fp16,
        "models": models_meta,
        "benchmark": benchmark,
    }
    manifest_path = out_dir / "models_manifest.json"
    manifest_path.write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    print(f"[manifest] Wrote {manifest_path} (selected_format={chosen_format}, gate_passed={use_fp16})")
    return manifest


def main() -> int:
    parser = argparse.ArgumentParser(description="Quantize and benchmark ONNX models for Android.")
    parser.add_argument("--desktop-root", type=Path, default=DEFAULT_DESKTOP_ROOT)
    parser.add_argument("--out-dir", type=Path, default=DEFAULT_MODELS_OUT)
    parser.add_argument("--parity-vectors", type=Path, default=DEFAULT_PARITY_VECTORS)
    parser.add_argument("--staging-dir", type=Path, default=None)
    parser.add_argument("--quantize-only", action="store_true")
    parser.add_argument("--benchmark-only", action="store_true")
    args = parser.parse_args()

    desktop_models = args.desktop_root / "models"

    if args.quantize_only:
        if args.staging_dir is None:
            raise SystemExit("--staging-dir is required with --quantize-only")
        quantize_fp16(desktop_models, args.staging_dir)
        return 0

    if args.benchmark_only:
        if args.staging_dir is None:
            raise SystemExit("--staging-dir is required with --benchmark-only")
        metrics = run_benchmark(args.desktop_root, args.staging_dir, args.parity_vectors)
        print(json.dumps(metrics, indent=2))
        finalize_assets(desktop_models, args.staging_dir, args.out_dir, metrics)
        return 0

    with tempfile.TemporaryDirectory(prefix="csa_fp16_") as tmp:
        staging = args.staging_dir or Path(tmp)
        try:
            import onnx  # noqa: F401
            import onnxconverter_common  # noqa: F401

            quantize_fp16(desktop_models, staging)
        except ImportError:
            cmd = [
                "uv",
                "run",
                "--with",
                "onnx",
                "--with",
                "onnxconverter-common",
                "python",
                str(Path(__file__).resolve()),
                "--desktop-root",
                str(args.desktop_root),
                "--staging-dir",
                str(staging),
                "--quantize-only",
            ]
            print("[quantize] Running via uv:", " ".join(cmd))
            subprocess.run(cmd, check=True)

        metrics = run_benchmark(args.desktop_root, staging, args.parity_vectors)
        print(json.dumps(metrics, indent=2))
        finalize_assets(desktop_models, staging, args.out_dir, metrics)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
