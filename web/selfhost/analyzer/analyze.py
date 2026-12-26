#!/usr/bin/env python3
"""Label, calibrate, and smartly prune the camera's cloud backups with YOLO.

The camera runs YOLO11n (INT8, 640 px, once a second) on a 1.4 GHz MIPS
core: it misses small or distant things (a cat across the room) and takes a
fan's spinning blades for motion. This computer holds every backed-up
minute, so it looks again with a bigger model at a higher resolution, tracks
what it finds, classifies clips into:

  - confirmed: moving person / pet / vehicle that clears calibrated thresholds
  - unsure:    borderline moving candidate shown in the Android app's Unsure
               tab so the owner can quickly scrub and tap Keep or Discard
  - empty:     nothing important; discarded after a rolling hot buffer so the
               storage cap holds months of actually good footage

Motion gating uses an adaptive background + per-pixel noise floor + dual-
timescale persistent-motion suppression (fast + slow EMAs and spatial cell
recurrence) + connected-component blob filtering, so spinning/oscillating fans,
blowing curtains, shadows, and nighttime IR noise are suppressed while still
catching distant cats and people.

User Keep/Discard feedback submitted from the Android app (`clip_feedback` in
`index.sqlite`) is ingested on every pass:
  - Keep protects the clip and teaches the model to be more confident in
    similar detections / regions.
  - Discard hides the clip, allows its segment to be pruned, and teaches the
    model to suppress recurring false positives in that region / confidence band.

Environment:
  WB_CLOUD_DIR         storage server directory (required)
  WB_CLOUD_LISTEN      storage server host:port (default 127.0.0.1:8790)
  WB_ANALYZE_BIN       wb-analyze binary (default: repo target/release/wb-analyze)
  WB_ANALYZE_MODEL     YOLO model (default $MODELS_DIR/yolo26/yolo26m_ncnn_model)
  WB_ANALYZE_DEVICE    vulkan:0 for ncnn, else cpu
  WB_ANALYZE_IMGSZ     detector input size (default 1280)
  WB_ANALYZE_FPS       frames looked at per second of video (default 3)
  WB_ANALYZE_STATE     state sqlite (default ~/.local/share/whitebox-analyzer/state.sqlite)
  WB_PRUNE_ENABLED     1 to prune empty analyzed clips (default 1)
  WB_KEEP_RECENT_HOURS keep continuous footage for this many hours (default 6)
  WB_PRUNE_PAD_SECS    pre/post-roll seconds kept around events (default 15)
  WB_PRUNE_TARGET_PCT  rolling storage target % of quota (default 85)

  analyze.py                      run continuously: newest hour first + prune
  analyze.py --once               one pass over backlog + feedback + prune
  analyze.py --prune-only         sync feedback & run pruner only (add --dry-run)
  analyze.py --bench SEG_KEY...   time segments and print every track & verdict
"""

from __future__ import annotations

import json
import os
import sqlite3
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
from collections import deque
from dataclasses import dataclass, field
from pathlib import Path

# PyTorch's ROCm build crashes on this GPU (Radeon 8060S, gfx1151); the
# detector runs through ncnn on Vulkan instead, so keep torch off the GPU.
os.environ.setdefault("HIP_VISIBLE_DEVICES", "")
os.environ.setdefault("CUDA_VISIBLE_DEVICES", "")

import cv2
import numpy as np

HOUR_MS = 3_600_000
DAY_MS = 86_400_000
REPO = Path(__file__).resolve().parents[3]

STORE = os.environ.get("WB_CLOUD_DIR", "")
LISTEN = os.environ.get("WB_CLOUD_LISTEN", "127.0.0.1:8790")
BIN = os.environ.get("WB_ANALYZE_BIN", str(REPO / "target/release/wb-analyze"))
MODELS = Path(os.environ.get("MODELS_DIR", str(Path.home() / "models")))
MODEL = os.environ.get("WB_ANALYZE_MODEL", str(MODELS / "yolo26" / "yolo26m_ncnn_model"))
MODEL_640 = os.environ.get("WB_ANALYZE_MODEL_640", str(MODELS / "yolo26" / "yolo26m_640_ncnn_model"))
DEVICE = os.environ.get("WB_ANALYZE_DEVICE", "vulkan:0" if MODEL.endswith("_ncnn_model") else "cpu")
IMGSZ = int(os.environ.get("WB_ANALYZE_IMGSZ", "1280"))
CLOSEUP_MOTION_PX = int(os.environ.get("WB_CLOSEUP_MOTION_PX", "600"))
FPS = float(os.environ.get("WB_ANALYZE_FPS", "3"))
STATE = Path(os.environ.get("WB_ANALYZE_STATE", str(Path.home() / ".local/share/whitebox-analyzer/state.sqlite")))

PRUNE_ENABLED = os.environ.get("WB_PRUNE_ENABLED", "1").strip() not in ("0", "false", "False", "no")
KEEP_RECENT_HOURS = float(os.environ.get("WB_KEEP_RECENT_HOURS", "6"))
PRUNE_PAD_SECS = int(os.environ.get("WB_PRUNE_PAD_SECS", "15"))
PRUNE_TARGET_PCT = float(os.environ.get("WB_PRUNE_TARGET_PCT", "85"))
UNSURE_MAX_DAYS = float(os.environ.get("WB_UNSURE_MAX_DAYS", "14"))

# COCO classes worth an event, mapped to app labels (DetectClass wire names).
GROUPS = {
    0: "person",
    14: "pet", 15: "pet", 16: "pet", 17: "pet", 18: "pet", 19: "pet", 21: "pet",
    1: "vehicle", 2: "vehicle", 3: "vehicle", 5: "vehicle", 7: "vehicle",
}
# Base average-confidence thresholds for automatic confirmation.
BASE_MIN_CONF = {"person": 0.42, "pet": 0.32, "vehicle": 0.45}
# Safe bounds when adapting thresholds from user Keep/Discard feedback.
MIN_CONF_BOUNDS = {
    "person": (0.28, 0.62),
    "pet": (0.22, 0.55),
    "vehicle": (0.30, 0.65),
}
# Minimum peak confidence for a borderline track to enter the "Unsure" review queue.
UNSURE_MIN_CONF = {"person": 0.24, "pet": 0.20, "vehicle": 0.28}
# Low threshold fed into ByteTrack so tracks stay continuous through brief occlusion.
TRACK_CONF = 0.15

ACTIVE_FRAMES = 2
ACTIVE_PIXELS = 6
ACTIVE_SHARE = 0.01
MOVE_FRAME = 0.025
MOVE_SIZE = 0.30
MERGE_MS = 8_000
CONTIGUOUS_MS = 5_000

# Motion gate on 480x270 grayscale frames:
GATE_W, GATE_H = 480, 270
# Minimum luminance difference above room-median shift (adapted upward per-pixel by noise floor).
PIX_DIFF = 18.0
# Adaptive noise multiplier: threshold = max(PIX_DIFF, NOISE_MULT * local_mad).
NOISE_MULT = 3.2
NOISE_RATE = 1.0 / 90.0
# Short-horizon background EMA (~4 s at 3 FPS) to catch slow motion without 1-frame flicker.
BG_RATE = 0.08
# Dual-timescale persistent-motion masks (updated strictly from frame-to-frame
# `raw_prev` so lingering people/pets don't poison the fan mask):
# - fast (~30 s): catches spinning fans quickly
# - slow (~3 min): catches slow oscillating fans, fan fringes, swaying shadows/curtains
FAST_ACT_RATE = 1.0 / 75.0
SLOW_ACT_RATE = 1.0 / 540.0
FAST_ALWAYS = 0.20
SLOW_ALWAYS = 0.12
# Coarse spatial cell grid (16x16 px cells) to suppress persistent oscillating/flicker zones.
CELL_SIZE = 16
CELL_ACT_RATE = 1.0 / 360.0
CELL_ALWAYS = 0.24
# Freeze persistent-mask learning on frames with big new non-fan foreground motion
# so close-up people/pets walking past never get absorbed into the fan mask.
FAN_LEARN_MAX_RATIO = 0.04
# Coherent moving-blob filter (eliminates scattered noise & tiny fan fringes):
MIN_BLOB_AREA = 24       # ~20x20 px at 1080p: smaller than a distant cat
STRONG_BLOB_AREA = 64    # triggers immediately without needing 2-frame confirmation
MIN_TOTAL_CHANGED = 45   # fallback when split across 2+ nearby blobs (each >= 14 px)
MIN_SPLIT_BLOB = 14
# Foreground vs global scene shift:
# - 0.35..0.88: huge close-up subject filling the lens (trigger YOLO, freeze fan learning)
# - > 0.88: global IR cut / lights snap / full-frame pan transition
LARGE_FOREGROUND_CHANGE = 0.35
GLOBAL_SCENE_CHANGE = 0.88
# Sustained huge non-fan foreground motion (>= 4% of frame for >= 2 frames) emits
# an Unsure 'motion' fallback if YOLO missed every frame (e.g., cropped jacket close-up).
UNCLASSIFIED_MOTION_RATIO = 0.04
# Frames shown to YOLO before and after a moving frame.
BEFORE_FRAMES = 5
AFTER_MS = 1_800
# Stop force-running YOLO on a track that has been completely motionless for this long.
FOLLOW_STILL_MS = 6_000


def log(msg: str) -> None:
    print(msg, file=sys.stderr, flush=True)


# MARK: decrypt and decode


@dataclass
class Segment:
    seg_key: str
    thm_key: str | None
    bucket: int
    start_ms: int
    end_ms: int
    bytes: int = 0


def camera_id() -> str:
    out = subprocess.run([BIN, "--store", STORE, "camera-id"], capture_output=True, text=True, check=True)
    return out.stdout.strip()


def list_segments() -> list[Segment]:
    out = subprocess.run([BIN, "--store", STORE, "segments"], capture_output=True, check=True)
    segs = []
    for line in out.stdout.splitlines():
        o = json.loads(line)
        segs.append(Segment(o["seg_key"], o.get("thm_key"), o["bucket"], o["start_ms"], o["end_ms"], o.get("bytes", 0)))
    return segs


def frames(seg_key: str):
    """Yield (wall_ms, bgr frame) for FPS frames a second of one segment."""
    p = subprocess.Popen([BIN, "--store", STORE, "frames", seg_key], stdout=subprocess.PIPE)
    assert p.stdout is not None
    line = p.stdout.readline()
    if not line:
        p.wait()
        raise RuntimeError(f"{seg_key}: wb-analyze frames failed ({p.returncode})")
    head = json.loads(line)
    body = p.stdout.read(head["bytes"])
    p.wait()
    if p.returncode != 0 or not head["pts"]:
        raise RuntimeError(f"{seg_key}: wb-analyze frames failed ({p.returncode})")
    pts = head["pts"]
    span = (pts[-1] - pts[0]) / 1e6
    rate = (len(pts) - 1) / span if span > 0 else 30.0
    step = max(1, round(rate / FPS))
    w, h = head["width"], head["height"]
    ow = min(w, IMGSZ) & ~1
    oh = round(h * ow / w) & ~1
    codec = "hevc" if head["h265"] else "h264"
    wall0 = head["start_wall_ms"]
    for hw in (True, False):
        got = 0
        for k, frame in _decode(body, codec, step, ow, oh, hw):
            i = k * step
            if i >= len(pts):
                break
            got += 1
            yield wall0 + (pts[i] - pts[0]) // 1000, frame
        if got:
            return
        log(f"{seg_key}: {'VA-API' if hw else 'software'} decode gave nothing")
    raise RuntimeError(f"{seg_key}: could not decode")


def _decode(es: bytes, codec: str, step: int, w: int, h: int, hw: bool):
    pick = f"select='not(mod(n\\,{step}))'"
    if hw:
        vf = f"{pick},scale_vaapi=w={w}:h={h}:format=nv12,hwdownload,format=nv12"
        pre = ["-hwaccel", "vaapi", "-hwaccel_device", "/dev/dri/renderD128", "-hwaccel_output_format", "vaapi"]
    else:
        vf = f"{pick},scale={w}:{h}"
        pre = ["-threads", "8"]
    cmd = [
        "ffmpeg", "-hide_banner", "-loglevel", "error", *pre, "-f", codec, "-i", "pipe:0",
        "-vf", vf, "-fps_mode", "passthrough", "-pix_fmt", "bgr24", "-f", "rawvideo", "pipe:1",
    ]
    p = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
    assert p.stdin is not None and p.stdout is not None

    def feed():
        try:
            p.stdin.write(es)
        except BrokenPipeError:
            pass
        finally:
            p.stdin.close()

    t = threading.Thread(target=feed, daemon=True)
    t.start()
    size = w * h * 3
    k = 0
    try:
        while True:
            buf = p.stdout.read(size)
            if len(buf) < size:
                break
            yield k, np.frombuffer(buf, np.uint8).reshape(h, w, 3)
            k += 1
    finally:
        p.stdout.close()
        p.kill()
        p.wait()
        t.join(timeout=5)


# MARK: motion gate (adaptive background + fan/periodic suppression + blob filter)


class Gate:
    """Cheap pixel-difference motion gate that learns and suppresses consistent
    periodic motion (spinning or oscillating fans, fringes, swaying shadows,
    IR noise) while keeping high sensitivity for people and pets."""

    def __init__(self) -> None:
        self.prev: np.ndarray | None = None
        self.bg: np.ndarray | None = None
        self.noise = np.full((GATE_H, GATE_W), 5.0, np.float32)
        self.fast_act = np.zeros((GATE_H, GATE_W), np.float32)
        self.slow_act = np.zeros((GATE_H, GATE_W), np.float32)
        self.cell_h = (GATE_H + CELL_SIZE - 1) // CELL_SIZE
        self.cell_w = (GATE_W + CELL_SIZE - 1) // CELL_SIZE
        self.cell_act = np.zeros((self.cell_h, self.cell_w), np.float32)
        self.open_kernel = np.ones((3, 3), np.uint8)
        self.dilate_kernel = cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (5, 5))
        self.changed: np.ndarray | None = None
        self.clean_pixels = 0
        self.clean_ratio = 0.0
        self.scene_shifts = 0
        self.pending_frames = 0

    def reset(self, hard: bool = False) -> None:
        """Soft reset across a short gap keeps the learned fan mask warm;
        hard reset (jumping to a different hour/day) clears stale masks."""
        self.prev = None
        self.changed = None
        self.clean_pixels = 0
        self.clean_ratio = 0.0
        self.scene_shifts = 0
        self.pending_frames = 0
        if hard:
            self.bg = None
            self.noise.fill(5.0)
            self.fast_act.fill(0.0)
            self.slow_act.fill(0.0)
            self.cell_act.fill(0.0)

    def _persistent_mask(self) -> np.ndarray:
        core = ((self.fast_act > FAST_ALWAYS) | (self.slow_act > SLOW_ALWAYS)).astype(np.uint8)
        if not np.any(core):
            return core
        return cv2.dilate(core, self.dilate_kernel, iterations=2)

    def moving(self, frame: np.ndarray) -> bool:
        small = cv2.resize(frame, (GATE_W, GATE_H), interpolation=cv2.INTER_AREA)
        g = cv2.GaussianBlur(cv2.cvtColor(small, cv2.COLOR_BGR2GRAY), (5, 5), 0).astype(np.float32)
        prev, self.prev = self.prev, g
        self.changed = None
        self.clean_pixels = 0
        self.clean_ratio = 0.0
        if prev is None:
            self.bg = g.copy()
            return False
        assert self.bg is not None

        # Frame-to-frame difference (catches brisk motion + real fan oscillation)
        # and short-horizon background difference (catches slow motion without
        # 1-frame flicker), both compensated for whole-room lighting shifts.
        d_prev = g - prev
        d_prev -= float(np.median(d_prev))
        abs_prev = np.abs(d_prev)

        d_bg = g - self.bg
        d_bg -= float(np.median(d_bg))
        abs_bg = np.abs(d_bg)

        # Per-pixel adaptive threshold (rises gently in noisy/IR areas).
        thresh = np.maximum(PIX_DIFF, NOISE_MULT * self.noise)
        raw_prev = cv2.morphologyEx((abs_prev > thresh).astype(np.uint8), cv2.MORPH_OPEN, self.open_kernel)
        raw_bg = cv2.morphologyEx((abs_bg > (thresh * 1.15)).astype(np.uint8), cv2.MORPH_OPEN, self.open_kernel)
        raw = raw_prev | raw_bg

        changed_ratio = float(np.count_nonzero(raw)) / float(raw.size)
        if changed_ratio > GLOBAL_SCENE_CHANGE:
            self.scene_shifts += 1
            self.bg = g.copy()
            self.pending_frames = 0
            # Multi-frame global shift = camera PTZ pan / IR mode transition: decay old fan mask.
            if self.scene_shifts >= 2:
                self.fast_act *= 0.3
                self.slow_act *= 0.5
                self.cell_act *= 0.5
            return False
        self.scene_shifts = 0

        always = self._persistent_mask()
        if changed_ratio > LARGE_FOREGROUND_CHANGE:
            # Huge close-up foreground subject (e.g., person walking right past
            # the lens): trigger YOLO immediately, freeze fan learning, and slow
            # background absorption so the subject doesn't vanish into `bg`.
            self.bg += (g - self.bg) * (BG_RATE * 0.25)
            clean = raw & (always == 0)
            self.changed = clean
            self.clean_pixels = int(np.count_nonzero(clean))
            self.clean_ratio = float(self.clean_pixels) / float(clean.size)
            self.pending_frames = 2
            return True

        # Only learn persistent fan/periodic motion from frame-to-frame `raw_prev`
        # (never `raw_bg`!) and freeze learning whenever large new non-fan
        # foreground motion is present so people/pets never poison the fan mask.
        new_prev_ratio = float(np.count_nonzero(raw_prev & (always == 0))) / float(raw.size)
        if new_prev_ratio < FAN_LEARN_MAX_RATIO:
            raw_prev_f = raw_prev.astype(np.float32)
            self.fast_act += (raw_prev_f - self.fast_act) * FAST_ACT_RATE
            self.slow_act += (raw_prev_f - self.slow_act) * SLOW_ACT_RATE

            pad_h = self.cell_h * CELL_SIZE - GATE_H
            pad_w = self.cell_w * CELL_SIZE - GATE_W
            padded = np.pad(raw_prev, ((0, pad_h), (0, pad_w)), mode="constant")
            cell_hit = (padded.reshape(self.cell_h, CELL_SIZE, self.cell_w, CELL_SIZE).sum(axis=(1, 3)) >= 4).astype(np.float32)
            self.cell_act += (cell_hit - self.cell_act) * CELL_ACT_RATE

            clipped_noise = np.clip(abs_prev, 0.0, 25.0)
            self.noise += (clipped_noise - self.noise) * NOISE_RATE
            np.clip(self.noise, 4.0, 14.0, out=self.noise)

            always = self._persistent_mask()

        clean = raw & (always == 0)
        # Adapt background normally on static/fan pixels, slower inside active
        # foreground motion so a moving/pausing subject stays visible to `raw_bg`.
        bg_step = np.where(clean > 0, BG_RATE * 0.35, BG_RATE).astype(np.float32)
        self.bg += (g - self.bg) * bg_step

        # Check connected components: require a coherent blob, and reject blobs
        # confined entirely inside persistently-oscillating coarse cells.
        hot_cells = self.cell_act > CELL_ALWAYS
        n_comp, labels, stats, _ = cv2.connectedComponentsWithStats(clean, connectivity=8)
        keep_mask = np.zeros_like(clean)
        largest_blob = 0
        total_kept = 0
        for cid in range(1, n_comp):
            area = int(stats[cid, cv2.CC_STAT_AREA])
            if area < MIN_SPLIT_BLOB:
                continue
            comp_px = labels == cid
            # If the entire blob lies strictly inside persistently-active cells
            # and isn't huge, it's periodic background motion (oscillating fan / curtain).
            if area < 180 and np.any(hot_cells):
                ys, xs = np.where(comp_px)
                if bool(np.all(hot_cells[ys // CELL_SIZE, xs // CELL_SIZE])):
                    continue
            keep_mask[comp_px] = 1
            total_kept += area
            if area > largest_blob:
                largest_blob = area

        self.changed = keep_mask
        self.clean_pixels = total_kept
        self.clean_ratio = float(total_kept) / float(keep_mask.size)
        if largest_blob >= STRONG_BLOB_AREA:
            self.pending_frames = 2
            return True
        if largest_blob >= MIN_BLOB_AREA or (total_kept >= MIN_TOTAL_CHANGED and largest_blob >= MIN_SPLIT_BLOB):
            self.pending_frames += 1
            return self.pending_frames >= 2
        self.pending_frames = 0
        return False


# MARK: feedback learning model (adaptive thresholds + spatial suppression)


def bbox_iou(a: tuple[float, float, float, float], b: tuple[float, float, float, float]) -> float:
    ax0, ay0, ax1, ay1 = a[0] - a[2] / 2, a[1] - a[3] / 2, a[0] + a[2] / 2, a[1] + a[3] / 2
    bx0, by0, bx1, by1 = b[0] - b[2] / 2, b[1] - b[3] / 2, b[0] + b[2] / 2, b[1] + b[3] / 2
    ix0, iy0 = max(ax0, bx0), max(ay0, by0)
    ix1, iy1 = min(ax1, bx1), min(ay1, by1)
    inter = max(0.0, ix1 - ix0) * max(0.0, iy1 - iy0)
    if inter <= 0.0:
        return 0.0
    union = a[2] * a[3] + b[2] * b[3] - inter
    return inter / union if union > 0.0 else 0.0


class FeedbackModel:
    """Calibrates per-class confidence thresholds and spatial false-positive
    suppression zones from the user's Keep / Discard decisions."""

    def __init__(self) -> None:
        self.min_conf: dict[str, float] = dict(BASE_MIN_CONF)
        self.discard_boxes: dict[str, list[tuple[float, float, float, float]]] = {}
        self.keep_boxes: dict[str, list[tuple[float, float, float, float]]] = {}
        self.keep_count = 0
        self.discard_count = 0

    def fit(self, rows: list[dict]) -> None:
        self.min_conf = dict(BASE_MIN_CONF)
        self.discard_boxes = {}
        self.keep_boxes = {}
        self.keep_count = 0
        self.discard_count = 0
        by_label: dict[str, list[tuple[str, float]]] = {}
        for r in rows:
            decision = r.get("decision")
            score = float(r.get("score") or 0.0)
            labels = r.get("labels") or []
            bbox = r.get("bbox")
            box_t = tuple(float(v) for v in bbox) if isinstance(bbox, (list, tuple)) and len(bbox) == 4 else None
            if decision == "keep":
                self.keep_count += 1
            elif decision == "discard":
                self.discard_count += 1
            else:
                continue
            for lab in labels:
                if lab not in BASE_MIN_CONF:
                    continue
                by_label.setdefault(lab, []).append((decision, score))
                if box_t is not None:
                    if decision == "discard":
                        self.discard_boxes.setdefault(lab, []).append(box_t)
                    else:
                        self.keep_boxes.setdefault(lab, []).append(box_t)

        # Gentle EMA-like adjustment of per-class threshold from user feedback.
        for lab, samples in by_label.items():
            thr = BASE_MIN_CONF[lab]
            lo, hi = MIN_CONF_BOUNDS[lab]
            for decision, score in samples[-100:]:
                if decision == "keep" and score < thr:
                    # User wanted a borderline clip: nudge threshold slightly down toward it.
                    thr -= min(0.025, (thr - score) * 0.25)
                elif decision == "discard" and score >= thr - 0.12:
                    # User discarded a false positive near/above threshold: nudge slightly up.
                    thr += 0.02
            self.min_conf[lab] = round(max(lo, min(hi, thr)), 3)

    def evaluate(self, label: str, avg_conf: float, best_conf: float, bbox: tuple[float, float, float, float] | None) -> tuple[float, float, float, int]:
        """Return (effective_avg, effective_best, min_conf_threshold, discard_matches)."""
        thr = self.min_conf.get(label, BASE_MIN_CONF.get(label, 0.42))
        delta = 0.0
        discard_matches = 0
        if bbox is not None:
            for dbox in self.discard_boxes.get(label, []):
                if bbox_iou(bbox, dbox) >= 0.35:
                    discard_matches += 1
            keep_matches = sum(1 for kbox in self.keep_boxes.get(label, []) if bbox_iou(bbox, kbox) >= 0.35)
            if discard_matches >= 2:
                delta -= 0.12 * min(discard_matches, 3)
            elif keep_matches >= 2:
                delta += 0.05
        return max(0.0, min(1.0, avg_conf + delta)), max(0.0, min(1.0, best_conf + delta)), thr, discard_matches


# MARK: detect and track


@dataclass
class Track:
    label: str
    objects: dict[str, int] = field(default_factory=dict)
    first_ms: int = 0
    last_ms: int = 0
    last_active_ms: int = 0
    hits: int = 0
    conf_sum: float = 0.0
    best: float = 0.0
    best_box: tuple[float, float, float, float] = (0.5, 0.5, 0.1, 0.1)
    last_box: tuple[float, float, float, float] = (0.5, 0.5, 0.1, 0.1)
    start: tuple[float, float] = (0.0, 0.0)
    last_pos: tuple[float, float] = (0.0, 0.0)
    moved: float = 0.0
    size: float = 0.0
    active: int = 0
    max_frame_motion: float = 0.0

    def add(
        self,
        ms: int,
        obj: str,
        conf: float,
        active: bool,
        cx: float,
        cy: float,
        bw: float,
        bh: float,
        frame_motion: float = 0.0,
    ) -> None:
        if self.hits == 0:
            self.first_ms = ms
            self.last_active_ms = ms
            self.start = (cx, cy)
            self.last_pos = (cx, cy)
        step_move = ((cx - self.last_pos[0]) ** 2 + (cy - self.last_pos[1]) ** 2) ** 0.5
        if active or step_move >= 0.015:
            self.last_active_ms = ms
        self.last_pos = (cx, cy)
        self.last_box = (cx, cy, bw, bh)
        self.last_ms = ms
        self.hits += 1
        self.conf_sum += conf
        if conf >= self.best:
            self.best = conf
            self.best_box = (round(cx, 4), round(cy, 4), round(bw, 4), round(bh, 4))
        self.objects[obj] = self.objects.get(obj, 0) + 1
        self.active += int(active)
        self.moved = max(self.moved, ((cx - self.start[0]) ** 2 + (cy - self.start[1]) ** 2) ** 0.5)
        self.size = max(self.size, (bw * bh) ** 0.5)
        self.max_frame_motion = max(self.max_frame_motion, frame_motion)

    def verdict(self, fb: FeedbackModel | None = None) -> str:
        """Return 'confirmed', 'unsure', or 'skip'."""
        if self.hits == 0:
            return "skip"
        if self.label == "motion":
            # Safety-net track for huge sustained non-fan foreground motion where
            # YOLO missed every frame (e.g., cropped jacket walking inches from lens).
            return "unsure" if (self.hits >= 2 and self.max_frame_motion >= UNCLASSIFIED_MOTION_RATIO) else "skip"

        avg = self.conf_sum / self.hits
        if fb is not None:
            eff_avg, eff_best, thr, discard_matches = fb.evaluate(self.label, avg, self.best, self.best_box)
        else:
            eff_avg, eff_best, thr, discard_matches = avg, self.best, BASE_MIN_CONF[self.label], 0

        moved_ok = self.active >= ACTIVE_FRAMES or self.moved >= max(MOVE_FRAME, MOVE_SIZE * self.size)
        hits_ok = self.hits >= 3 or (self.hits >= 2 and eff_best >= 0.60)
        if hits_ok and eff_avg >= thr and moved_ok:
            return "confirmed"

        # Fast close-up crossing rescue: e.g., person enters at edge (low conf)
        # and fills the lens 1 frame later (high conf) before leaving in ~1.5 s.
        if discard_matches == 0 and self.hits >= 2 and eff_best >= 0.68 and self.active >= 1:
            return "confirmed"

        # Borderline candidate -> Unsure queue for quick human Keep/Discard review.
        # Never spam Unsure with repeated spatial false positives or totally static posters.
        if discard_matches >= 2:
            return "skip"
        some_motion = self.active >= 1 or self.moved >= max(MOVE_FRAME * 0.7, MOVE_SIZE * 0.7 * self.size)
        unsure_floor = UNSURE_MIN_CONF.get(self.label, 0.24)
        if self.hits >= 2 and eff_best >= unsure_floor and some_motion:
            return "unsure"
        # Single-frame high-confidence actively moving close-up (e.g., rapid walk-by).
        box_area = self.best_box[2] * self.best_box[3]
        if discard_matches == 0 and self.hits == 1 and eff_best >= 0.65 and self.active >= 1 and (
            box_area >= 0.03 or self.max_frame_motion >= UNCLASSIFIED_MOTION_RATIO
        ):
            return "unsure"
        return "skip"

    def counts(self, fb: FeedbackModel | None = None) -> bool:
        return self.verdict(fb) == "confirmed"


def _merge_detections(dets: list[tuple[str, str, float, tuple[float, float, float, float]]]) -> list[tuple[str, str, float, tuple[float, float, float, float]]]:
    """Class-group-aware greedy NMS combining 1280px (distant) and 640px (close-up) detections."""
    if len(dets) <= 1:
        return dets
    dets = sorted(dets, key=lambda d: d[2], reverse=True)
    kept: list[tuple[str, str, float, tuple[float, float, float, float]]] = []
    for d in dets:
        lab, _, _, box = d
        if any(klab == lab and bbox_iou(box, kbox) >= 0.45 for klab, _, _, kbox in kept):
            continue
        kept.append(d)
    return kept


class Detector:
    def __init__(self, fb: FeedbackModel | None = None) -> None:
        from ultralytics import YOLO

        self.model = YOLO(MODEL, task="detect")
        self.model_640 = None
        if MODEL_640 and IMGSZ > 640 and Path(MODEL_640).exists() and Path(MODEL_640) != Path(MODEL):
            self.model_640 = YOLO(MODEL_640, task="detect")
        self.name = f"{Path(MODEL).name.removesuffix('_ncnn_model').removesuffix('.pt')} {IMGSZ}"
        self.fb = fb or FeedbackModel()
        self.tracks: dict[int, Track] = {}
        self._next_tid = 1
        self.looked = 0
        extra = f" + {Path(MODEL_640).name}" if self.model_640 is not None else ""
        log(f"detector: {self.name}{extra} on {DEVICE}")

    def reset(self) -> list[Track]:
        """Forget active tracks (a gap in the video); returns the tracks it had."""
        done = list(self.tracks.values())
        self.tracks.clear()
        return done

    def _predict_one(self, model, frame: np.ndarray, imgsz: int) -> list[tuple[str, str, float, tuple[float, float, float, float]]]:
        r = model.predict(
            frame, imgsz=imgsz, conf=TRACK_CONF, classes=list(GROUPS),
            device=DEVICE, verbose=False,
        )[0]
        b = r.boxes
        out: list[tuple[str, str, float, tuple[float, float, float, float]]] = []
        if b is not None and len(b) > 0:
            for cls, conf, xywhn in zip(b.cls.int().tolist(), b.conf.tolist(), b.xywhn.tolist()):
                label = GROUPS.get(cls)
                if label is None:
                    continue
                out.append((label, r.names[cls], float(conf), tuple(float(v) for v in xywhn)))
        return out

    def look(
        self,
        ms: int,
        frame: np.ndarray,
        changed: np.ndarray | None,
        clean_pixels: int = 0,
        clean_ratio: float = 0.0,
    ) -> list[Track]:
        """Run dual-scale detection (1280px for distant subjects + fast 640px
        when close-up foreground motion is present) and associate into tracks;
        returns tracks that ended (not seen for 5 s)."""
        self.looked += 1
        dets = self._predict_one(self.model, frame, IMGSZ)
        # Close-up subjects spanning 40-100% of frame height exceed a 1280px
        # detector's effective receptive field; running the fast 640px model on
        # medium/large motion frames restores 0.70-0.94 recall on close-up people & pets.
        if self.model_640 is not None and (clean_pixels >= CLOSEUP_MOTION_PX or self.following(ms)):
            dets.extend(self._predict_one(self.model_640, frame, 640))
        dets = _merge_detections(dets)

        # Match detections to live tracks by semantic label using IoU OR center
        # distance (handles fast close-up crossings where 0.33 s step > box IoU,
        # and keeps a cat/dog track unified even if one blurry frame swaps pet subtype).
        used_tids: set[int] = set()
        for label, obj, conf, box in dets:
            cx, cy, bw, bh = box
            det_size = (bw * bh) ** 0.5
            best_tid: int | None = None
            best_score = -1.0
            for tid, t in self.tracks.items():
                if tid in used_tids or t.label != label or ms - t.last_ms > 3_500:
                    continue
                iou = bbox_iou(t.last_box, box)
                dist = ((cx - t.last_pos[0]) ** 2 + (cy - t.last_pos[1]) ** 2) ** 0.5
                max_dist = max(0.22, 0.85 * max(t.size, det_size))
                if iou >= 0.12 or dist <= max_dist:
                    score = iou * 2.0 + max(0.0, 1.0 - dist / max_dist)
                    if score > best_score:
                        best_score = score
                        best_tid = tid
            if best_tid is None:
                best_tid = self._next_tid
                self._next_tid += 1
                self.tracks[best_tid] = Track(label)
            used_tids.add(best_tid)
            self.tracks[best_tid].add(
                ms, obj, conf, _box_changed(changed, cx, cy, bw, bh), cx, cy, bw, bh, frame_motion=clean_ratio
            )

        ended = [tid for tid, t in self.tracks.items() if ms - t.last_ms > 5_000]
        return [self.tracks.pop(tid) for tid in ended]

    def following(self, ms: int) -> bool:
        """Keep running YOLO only while a track is brand-new (confirming) OR
        actively moving. Once a subject lies still (sleeping pet / sitting person)
        for > FOLLOW_STILL_MS, hand back to the motion gate so GPU doesn't spin
        at 100% forever; the gate wakes YOLO back up the moment anything moves."""
        return any(
            t.label != "motion"
            and ms - t.last_ms <= 3_000
            and (ms - t.first_ms < 4_000 or ms - t.last_active_ms <= FOLLOW_STILL_MS)
            for t in self.tracks.values()
        )


def _box_changed(changed: np.ndarray | None, cx: float, cy: float, bw: float, bh: float) -> bool:
    if changed is None:
        return False
    x0, x1 = max(0, int((cx - bw / 2) * GATE_W)), min(GATE_W, int((cx + bw / 2) * GATE_W) + 1)
    y0, y1 = max(0, int((cy - bh / 2) * GATE_H)), min(GATE_H, int((cy + bh / 2) * GATE_H) + 1)
    n = int(np.count_nonzero(changed[y0:y1, x0:x1]))
    return n >= max(ACTIVE_PIXELS, ACTIVE_SHARE * (x1 - x0) * (y1 - y0))


def scan(seg_key: str, det: Detector, gate: Gate) -> tuple[list[Track], int, int]:
    """Run the motion gate over one segment and YOLO only around real motion."""
    held: deque = deque(maxlen=BEFORE_FRAMES)
    until = -1
    ended: list[Track] = []
    sampled = looked = 0
    big_motion: Track | None = None
    for ms, frame in frames(seg_key):
        sampled += 1
        mv = gate.moving(frame)
        cpx = gate.clean_pixels
        cratio = gate.clean_ratio
        # Track huge sustained non-fan foreground motion as a safety net for Unsure
        # (publish() automatically drops it if any confirmed YOLO track overlaps).
        if mv and cratio >= UNCLASSIFIED_MOTION_RATIO and gate.changed is not None:
            ys, xs = np.where(gate.changed > 0)
            if len(xs) > 0:
                x0, x1 = float(xs.min()) / GATE_W, float(xs.max() + 1) / GATE_W
                y0, y1 = float(ys.min()) / GATE_H, float(ys.max() + 1) / GATE_H
                cx, cy, bw, bh = (x0 + x1) / 2.0, (y0 + y1) / 2.0, x1 - x0, y1 - y0
            else:
                cx, cy, bw, bh = 0.5, 0.5, 0.5, 0.5
            if big_motion is not None and ms - big_motion.last_ms > 3_000:
                ended.append(big_motion)
                big_motion = None
            if big_motion is None:
                big_motion = Track("motion")
            big_motion.add(ms, "motion", min(0.55, 0.30 + cratio), True, cx, cy, bw, bh, frame_motion=cratio)
        elif big_motion is not None and ms - big_motion.last_ms > 3_000:
            ended.append(big_motion)
            big_motion = None

        if mv or det.following(ms):
            until = ms + AFTER_MS
        if ms <= until:
            while held:
                ended += det.look(*held.popleft())
                looked += 1
            ended += det.look(ms, frame, gate.changed, cpx, cratio)
            looked += 1
        else:
            held.append((ms, frame, gate.changed, cpx, cratio))
    if big_motion is not None:
        ended.append(big_motion)
    return ended, sampled, looked


# MARK: state, feedback sync, publishing, and smart pruning


def db() -> sqlite3.Connection:
    STATE.parent.mkdir(parents=True, exist_ok=True)
    os.chmod(STATE.parent, 0o700)
    c = sqlite3.connect(STATE)
    c.executescript(
        """
        CREATE TABLE IF NOT EXISTS segments (
            seg_key TEXT PRIMARY KEY,
            bucket INTEGER,
            start_ms INTEGER,
            end_ms INTEGER,
            model TEXT,
            error TEXT,
            done_ms INTEGER
        );
        CREATE TABLE IF NOT EXISTS tracks (
            bucket INTEGER,
            start_ms INTEGER,
            end_ms INTEGER,
            label TEXT,
            object TEXT,
            score REAL,
            model TEXT
        );
        CREATE INDEX IF NOT EXISTS tracks_bucket ON tracks (bucket);
        CREATE TABLE IF NOT EXISTS pruned_segments (
            seg_key TEXT PRIMARY KEY,
            bucket INTEGER,
            start_ms INTEGER,
            pruned_ms INTEGER
        );
        CREATE INDEX IF NOT EXISTS pruned_bucket ON pruned_segments (bucket);
        CREATE TABLE IF NOT EXISTS applied_feedback (
            event_id TEXT PRIMARY KEY,
            decision TEXT NOT NULL,
            updated_ms INTEGER NOT NULL
        );
        """
    )
    # Online schema migration for existing state.sqlite databases.
    cols = {r[1] for r in c.execute("PRAGMA table_info(tracks)")}
    if "status" not in cols:
        c.execute("ALTER TABLE tracks ADD COLUMN status TEXT DEFAULT 'confirmed'")
    if "avg_score" not in cols:
        c.execute("ALTER TABLE tracks ADD COLUMN avg_score REAL DEFAULT 0.0")
    if "bbox" not in cols:
        c.execute("ALTER TABLE tracks ADD COLUMN bbox TEXT")
    if "event_id" not in cols:
        c.execute("ALTER TABLE tracks ADD COLUMN event_id TEXT")
    c.commit()
    return c


def load_server_feedback(cam: str) -> list[dict]:
    """Read user Keep/Discard feedback from the self-hosted server's index.sqlite."""
    idx_path = Path(STORE) / "index.sqlite"
    if not idx_path.is_file():
        return []
    try:
        sc = sqlite3.connect(f"file:{idx_path}?mode=ro", uri=True, timeout=5.0)
        try:
            exists = sc.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='clip_feedback'").fetchone()
            if not exists:
                return []
            rows = sc.execute(
                """SELECT event_id, bucket, start_ms, end_ms, decision, labels, objects, score, bbox, updated_ms
                   FROM clip_feedback WHERE camera = ? ORDER BY updated_ms ASC""",
                (cam,),
            ).fetchall()
        finally:
            sc.close()
    except sqlite3.Error as e:
        log(f"feedback: could not read index.sqlite: {e}")
        return []
    out = []
    for event_id, bucket, start_ms, end_ms, decision, labels, objects, score, bbox, updated_ms in rows:
        out.append({
            "event_id": event_id,
            "bucket": bucket,
            "start_ms": start_ms,
            "end_ms": end_ms,
            "decision": decision,
            "labels": json.loads(labels) if labels else [],
            "objects": json.loads(objects) if objects else [],
            "score": float(score or 0.0),
            "bbox": json.loads(bbox) if bbox else None,
            "updated_ms": int(updated_ms or 0),
        })
    return out


def sync_feedback(c: sqlite3.Connection, cam: str, fb_model: FeedbackModel, model: str) -> set[int]:
    """Ingest user Keep/Discard decisions, update track statuses & feedback model,
    and return hour buckets that need re-publishing."""
    rows = load_server_feedback(cam)
    fb_model.fit(rows)
    if not rows:
        return set()
    applied = {eid: (dec, ts) for eid, dec, ts in c.execute("SELECT event_id, decision, updated_ms FROM applied_feedback")}
    dirty_buckets: set[int] = set()
    for r in rows:
        eid = r["event_id"]
        dec = r["decision"]
        ts = r["updated_ms"]
        if applied.get(eid) == (dec, ts):
            continue
        new_status = "kept" if dec == "keep" else "discarded"
        bucket = int(r["bucket"])
        s, e = int(r["start_ms"]), int(r["end_ms"])
        cur = c.execute(
            """UPDATE tracks SET status = ?
               WHERE model = ? AND (event_id = ? OR (bucket = ? AND start_ms <= ? AND end_ms >= ?))""",
            (new_status, model, eid, bucket, e + MERGE_MS, s - MERGE_MS),
        )
        # If the user explicitly clicked Keep on a clip that wasn't in `tracks` yet, record it.
        if cur.rowcount == 0 and dec == "keep":
            lab = (r["labels"] or ["person"])[0]
            obj = (r["objects"] or [lab])[0]
            box_json = json.dumps(r["bbox"]) if r["bbox"] else None
            c.execute(
                "INSERT INTO tracks (bucket, start_ms, end_ms, label, object, score, model, status, avg_score, bbox, event_id) VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                (bucket, s, e, lab, obj, round(r["score"], 3), model, "kept", round(r["score"], 3), box_json, eid),
            )
        c.execute("INSERT OR REPLACE INTO applied_feedback (event_id, decision, updated_ms) VALUES (?,?,?)", (eid, dec, ts))
        dirty_buckets.add(bucket)
    if dirty_buckets:
        c.commit()
        log(
            f"feedback: applied updates in {len(dirty_buckets)} bucket(s); "
            f"totals keep={fb_model.keep_count} discard={fb_model.discard_count}, "
            f"calibrated thresholds={fb_model.min_conf}"
        )
    return dirty_buckets


def save_tracks(c: sqlite3.Connection, model: str, tracks: list[Track], fb: FeedbackModel | None = None) -> set[int]:
    buckets = set()
    for t in tracks:
        status = t.verdict(fb)
        if status == "skip":
            continue
        obj = max(t.objects, key=t.objects.get)
        b = t.first_ms // HOUR_MS
        eid = f"{b}:{t.first_ms}"
        avg = round(t.conf_sum / max(t.hits, 1), 3)
        box_json = json.dumps(list(t.best_box))
        c.execute(
            """INSERT INTO tracks (bucket, start_ms, end_ms, label, object, score, model, status, avg_score, bbox, event_id)
               VALUES (?,?,?,?,?,?,?,?,?,?,?)""",
            (b, t.first_ms, t.last_ms, t.label, obj, round(t.best, 3), model, status, avg, box_json, eid),
        )
        buckets.add(b)
    return buckets


def _merge_status(a: str, b: str) -> str:
    rank = {"kept": 3, "confirmed": 2, "unsure": 1, "discarded": 0}
    return a if rank.get(a, 0) >= rank.get(b, 0) else b


def publish(c: sqlite3.Connection, bucket: int, model: str) -> None:
    rows = c.execute(
        "SELECT start_ms, end_ms FROM segments WHERE bucket=? AND model=? AND error IS NULL ORDER BY start_ms",
        (bucket, model),
    ).fetchall()
    analyzed: list[list[int]] = []
    for s, e in rows:
        if analyzed and s <= analyzed[-1][1] + CONTIGUOUS_MS:
            analyzed[-1][1] = max(analyzed[-1][1], e)
        else:
            analyzed.append([s, e])

    events: list[dict] = []
    track_rows = c.execute(
        """SELECT start_ms, end_ms, label, object, score, COALESCE(status, 'confirmed'),
                  COALESCE(avg_score, score), bbox, event_id
           FROM tracks WHERE bucket=? AND model=? ORDER BY start_ms""",
        (bucket, model),
    ).fetchall()
    for s, e, label, obj, score, status, avg_score, bbox_raw, eid in track_rows:
        if status == "discarded":
            continue
        bbox = json.loads(bbox_raw) if bbox_raw else None
        last = events[-1] if events else None
        # Only merge adjacent events when both are confirmed/kept OR both are unsure.
        same_tier = last is not None and ((last["status"] == "unsure") == (status == "unsure"))
        if last and same_tier and s <= last["end_ms"] + MERGE_MS:
            last["end_ms"] = max(last["end_ms"], e)
            if label not in last["labels"]:
                last["labels"].append(label)
            if obj not in last["objects"]:
                last["objects"].append(obj)
            if score >= last["score"]:
                last["score"] = score
                if bbox is not None:
                    last["bbox"] = bbox
            last["avg_score"] = round(max(last["avg_score"], avg_score), 3)
            last["status"] = _merge_status(last["status"], status)
        else:
            ev: dict = {
                "start_ms": s,
                "end_ms": e,
                "labels": [label],
                "objects": [obj],
                "score": score,
                "event_id": eid or f"{bucket}:{s}",
                "status": status,
                "avg_score": round(avg_score, 3),
            }
            if bbox is not None:
                ev["bbox"] = bbox
            events.append(ev)

    # Don't nag the user in the Unsure tab for borderline tracks that already
    # overlap a confirmed/kept clip (within MERGE_MS); those clips are kept anyway.
    confirmed_spans = [(ev["start_ms"], ev["end_ms"]) for ev in events if ev["status"] in ("confirmed", "kept")]
    if confirmed_spans:
        events = [
            ev for ev in events
            if ev["status"] != "unsure"
            or not any(cs - MERGE_MS <= ev["end_ms"] and ce + MERGE_MS >= ev["start_ms"] for cs, ce in confirmed_spans)
        ]

    pruned_starts = [
        r[0] for r in c.execute("SELECT start_ms FROM pruned_segments WHERE bucket=? ORDER BY start_ms", (bucket,))
    ]
    payload: dict = {
        "bucket": bucket,
        "updated_ms": 0,
        "model": model,
        "analyzed": analyzed,
        "events": events,
    }
    if pruned_starts:
        payload["pruned_starts"] = pruned_starts
    body = json.dumps(payload)
    subprocess.run([BIN, "--store", STORE, "publish", str(bucket)], input=body.encode(), check=True)


def _post_internal_prune(cam: str, keys: list[str], prune_orphan_thumbs: bool = False) -> dict:
    token_path = Path(STORE) / ".internal-token"
    if not token_path.is_file():
        raise RuntimeError(f"{token_path} missing (restart whitebox-cloud.service)")
    token = token_path.read_text().strip()
    url = f"http://{LISTEN}/internal/prune"
    data = json.dumps({"camera": cam, "keys": keys, "prune_orphan_thumbs": prune_orphan_thumbs}).encode()
    req = urllib.request.Request(
        url,
        data=data,
        headers={"Content-Type": "application/json", "X-WB-Internal-Token": token},
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=30) as resp:
        return json.loads(resp.read().decode())


def _cloud_objects_snapshot(cam: str) -> tuple[list[dict], int, int]:
    """Read current objects and quota from the server's index.sqlite (read-only)."""
    idx_path = Path(STORE) / "index.sqlite"
    if not idx_path.is_file():
        return [], 0, 0
    sc = sqlite3.connect(f"file:{idx_path}?mode=ro", uri=True, timeout=5.0)
    try:
        rows = sc.execute(
            "SELECT obj_key, kind, start_ms, end_ms, bytes FROM cloud_objects WHERE camera = ? ORDER BY start_ms ASC",
            (cam,),
        ).fetchall()
        q = sc.execute("SELECT quota_bytes FROM cloud_quotas WHERE camera = ?", (cam,)).fetchone()
        used = sum(r[4] for r in rows)
        quota = int(q[0]) if q else 100 * 1024 * 1024 * 1024
    finally:
        sc.close()
    objs = [{"key": r[0], "kind": r[1], "start_ms": r[2], "end_ms": r[3], "bytes": r[4]} for r in rows]
    return objs, used, quota


def prune_storage(c: sqlite3.Connection, cam: str, model: str, dry_run: bool = False) -> None:
    """Discard analyzed empty segments older than KEEP_RECENT_HOURS, clean up
    orphaned thumbnails, and enforce a rolling storage target for good footage."""
    if not PRUNE_ENABLED and not dry_run:
        return
    objs, used_bytes, quota_bytes = _cloud_objects_snapshot(cam)
    if not objs:
        return

    now_ms = int(time.time() * 1000)
    hot_cutoff = now_ms - int(KEEP_RECENT_HOURS * HOUR_MS)
    pad_ms = PRUNE_PAD_SECS * 1000
    unsure_cutoff = now_ms - int(UNSURE_MAX_DAYS * DAY_MS)

    analyzed_keys = {
        k for (k,) in c.execute("SELECT seg_key FROM segments WHERE model = ? AND error IS NULL", (model,))
    }
    # Load all non-discarded events from tracks (grouped by bucket for fast overlap check).
    events_by_bucket: dict[int, list[tuple[int, int, str, str]]] = {}
    for b, s, e, label, status in c.execute(
        "SELECT bucket, start_ms, end_ms, label, COALESCE(status, 'confirmed') FROM tracks WHERE model = ?",
        (model,),
    ):
        if status == "discarded":
            continue
        if status == "unsure" and e < unsure_cutoff:
            continue
        events_by_bucket.setdefault(b, []).append((s, e, label, status))

    thm_by_start: dict[int, list[str]] = {}
    idx_by_start: dict[int, list[str]] = {}
    manifest_by_bucket: dict[int, str] = {}
    segs_on_server: list[dict] = []
    for o in objs:
        kind = o["kind"]
        if kind == "seg":
            segs_on_server.append(o)
        elif kind == "thm":
            thm_by_start.setdefault(o["start_ms"], []).append(o["key"])
        elif kind == "idx":
            idx_by_start.setdefault(o["start_ms"], []).append(o["key"])
        elif kind == "manifest":
            # manifests/<bucket>.wbman
            b = o["start_ms"] // HOUR_MS
            manifest_by_bucket[b] = o["key"]

    def seg_importance(seg: dict) -> tuple[int, str]:
        """Return (tier, reason): 0=empty, 1=unsure, 2=vehicle, 3=pet/person, 4=kept."""
        s, e = seg["start_ms"], seg["end_ms"]
        b0, b1 = (s - pad_ms) // HOUR_MS, (e + pad_ms) // HOUR_MS
        tier = 0
        reason = "empty"
        for b in range(b0, b1 + 1):
            for es, ee, label, status in events_by_bucket.get(b, ()):
                if es - pad_ms <= e and ee + pad_ms >= s:
                    if status == "kept":
                        t, r = 4, "kept"
                    elif status == "unsure":
                        t, r = 1, "unsure"
                    elif label in ("person", "pet"):
                        t, r = 3, label
                    else:
                        t, r = 2, label
                    if t > tier:
                        tier, reason = t, r
        return tier, reason

    # Pass 1: Identify empty analyzed segments older than KEEP_RECENT_HOURS.
    to_prune: list[dict] = []
    kept_cold: list[tuple[int, dict]] = []
    kept_by_bucket: dict[int, int] = {}
    for seg in segs_on_server:
        b = seg["start_ms"] // HOUR_MS
        if seg["end_ms"] >= hot_cutoff or seg["key"] not in analyzed_keys:
            kept_by_bucket[b] = kept_by_bucket.get(b, 0) + 1
            continue
        tier, _ = seg_importance(seg)
        if tier == 0:
            to_prune.append(seg)
        else:
            kept_by_bucket[b] = kept_by_bucket.get(b, 0) + 1
            kept_cold.append((tier, seg))

    reclaimed_est = sum(s["bytes"] for s in to_prune)
    projected_used = max(0, used_bytes - reclaimed_est)
    target_high = int(quota_bytes * (PRUNE_TARGET_PCT / 100.0))
    target_low = int(quota_bytes * (max(50.0, PRUNE_TARGET_PCT - 5.0) / 100.0))

    # Pass 2: Rolling cap for good footage — if still above target_high, evict
    # lowest-tier oldest segments first (unsure -> vehicle -> person/pet -> kept).
    rolling_pruned = 0
    if projected_used > target_high and kept_cold:
        kept_cold.sort(key=lambda item: (item[0], item[1]["start_ms"]))
        for tier, seg in kept_cold:
            if projected_used <= target_low:
                break
            to_prune.append(seg)
            b = seg["start_ms"] // HOUR_MS
            kept_by_bucket[b] = max(0, kept_by_bucket.get(b, 0) - 1)
            projected_used = max(0, projected_used - seg["bytes"])
            rolling_pruned += 1

    keys_to_delete: list[str] = []
    touched_buckets: set[int] = set()
    empty_buckets: set[int] = set()
    for seg in to_prune:
        keys_to_delete.append(seg["key"])
        keys_to_delete.extend(thm_by_start.get(seg["start_ms"], ()))
        keys_to_delete.extend(idx_by_start.get(seg["start_ms"], ()))
        touched_buckets.add(seg["start_ms"] // HOUR_MS)

    # Delete manifests for completely emptied cold hour buckets too.
    for b in touched_buckets:
        if kept_by_bucket.get(b, 0) == 0 and (b + 1) * HOUR_MS < hot_cutoff:
            mkey = manifest_by_bucket.get(b)
            if mkey:
                keys_to_delete.append(mkey)
                empty_buckets.add(b)

    if dry_run:
        mb = sum(s["bytes"] for s in to_prune) / (1024 * 1024)
        log(
            f"prune (dry-run): would discard {len(to_prune)} segments ({rolling_pruned} rolling, "
            f"{mb:.1f} MiB, {len(keys_to_delete)} objects, {len(empty_buckets)} empty manifests); "
            f"projected {projected_used / (1024 * 1024):.1f} / {quota_bytes / (1024 * 1024):.1f} MiB"
        )
        return

    if not keys_to_delete:
        # Still clean up any orphaned thumbnails left behind by failed uploads.
        try:
            res = _post_internal_prune(cam, [], prune_orphan_thumbs=True)
            if res.get("orphan_thumbs_deleted", 0) > 0:
                log(f"prune: cleaned up {res['orphan_thumbs_deleted']} orphaned thumbnails")
        except Exception as e:  # noqa: BLE001
            log(f"prune: orphan cleanup skipped: {e}")
        return

    total_deleted = 0
    orphan_deleted = 0
    last_resp: dict = {}
    for i in range(0, len(keys_to_delete), 500):
        chunk = keys_to_delete[i : i + 500]
        last_resp = _post_internal_prune(cam, chunk, prune_orphan_thumbs=(i == 0))
        total_deleted += int(last_resp.get("deleted", 0))
        orphan_deleted += int(last_resp.get("orphan_thumbs_deleted", 0))

    pruned_at = int(time.time() * 1000)
    for seg in to_prune:
        c.execute(
            "INSERT OR REPLACE INTO pruned_segments (seg_key, bucket, start_ms, pruned_ms) VALUES (?,?,?,?)",
            (seg["key"], seg["start_ms"] // HOUR_MS, seg["start_ms"], pruned_at),
        )
    c.commit()

    # Republish analysis for partially-pruned buckets so Android hides pruned segments cleanly.
    for b in sorted(touched_buckets):
        try:
            publish(c, b, model)
        except Exception as e:  # noqa: BLE001
            log(f"prune: republish bucket {b} failed: {e}")

    used_mb = last_resp.get("used_bytes", projected_used) / (1024 * 1024)
    quota_mb = last_resp.get("quota_bytes", quota_bytes) / (1024 * 1024)
    log(
        f"prune: discarded {len(to_prune)} segments ({rolling_pruned} rolling, {total_deleted} objects, "
        f"{orphan_deleted} orphan thumbs, {len(empty_buckets)} empty manifests); "
        f"cloud now {used_mb:.1f} / {quota_mb:.1f} MiB"
    )


def run(once: bool) -> None:
    c = db()
    cam = camera_id()
    fb = FeedbackModel()
    det = Detector(fb)
    gate = Gate()
    model = det.name
    last_end = 0
    last_prune = 0.0
    while True:
        dirty_fb = sync_feedback(c, cam, fb, model)
        for b in sorted(dirty_fb):
            publish(c, b, model)

        done = {k for (k,) in c.execute("SELECT seg_key FROM segments WHERE model=?", (model,))}
        pending = [s for s in list_segments() if s.seg_key not in done]
        if not pending:
            if time.monotonic() - last_prune >= 300.0 or dirty_fb or once:
                try:
                    prune_storage(c, cam, model)
                except Exception as e:  # noqa: BLE001
                    log(f"prune error: {e}")
                last_prune = time.monotonic()
            if once:
                return
            time.sleep(60)
            continue

        # Newest hour first (so today's clips are labelled within minutes),
        # oldest first inside each hour (so tracks carry across minute boundaries).
        bucket = max(s.bucket for s in pending)
        todo = sorted((s for s in pending if s.bucket == bucket), key=lambda s: s.start_ms)
        changed = {bucket}
        for s in todo:
            gap = s.start_ms - last_end
            if last_end == 0 or abs(gap) > HOUR_MS:
                changed |= save_tracks(c, model, det.reset(), fb)
                gate.reset(hard=True)
            elif gap > CONTIGUOUS_MS or gap < -1_000:
                changed |= save_tracks(c, model, det.reset(), fb)
                gate.reset(hard=False)
            t0 = time.monotonic()
            sampled = looked = 0
            err = None
            try:
                ended, sampled, looked = scan(s.seg_key, det, gate)
                changed |= save_tracks(c, model, ended, fb)
            except Exception as e:  # noqa: BLE001 - one bad segment must not stop the rest
                err = str(e)[:300]
                log(f"{s.seg_key}: {err}")
            last_end = s.end_ms
            c.execute(
                "INSERT OR REPLACE INTO segments VALUES (?,?,?,?,?,?,?)",
                (s.seg_key, s.bucket, s.start_ms, s.end_ms, model, err, int(time.time() * 1000)),
            )
            c.commit()
            log(f"{s.seg_key}: detector on {looked}/{sampled} frames, {time.monotonic() - t0:.1f} s")

        changed |= save_tracks(c, model, det.reset(), fb)
        gate.reset(hard=False)
        c.commit()
        for b in sorted(changed):
            publish(c, b, model)
        log(f"published hour {bucket} ({len(todo)} segments)")

        if time.monotonic() - last_prune >= 300.0:
            try:
                prune_storage(c, cam, model)
            except Exception as e:  # noqa: BLE001
                log(f"prune error: {e}")
            last_prune = time.monotonic()


def bench(keys: list[str]) -> None:
    """Time segments (in order, as one run) and print every track and its verdict."""
    fb = FeedbackModel()
    if STORE:
        try:
            fb.fit(load_server_feedback(camera_id()))
        except Exception:  # noqa: BLE001
            pass
    det = Detector(fb)
    gate = Gate()
    t0 = time.monotonic()
    tracks: list[Track] = []
    sampled = looked = 0
    for k in keys:
        ended, n, m = scan(k, det, gate)
        tracks += ended
        sampled += n
        looked += m
        log(f"{k}: detector on {m}/{n} frames")
    tracks += det.reset()
    dt = time.monotonic() - t0
    log(f"{len(keys)} segments in {dt:.1f} s: detector on {looked} of {sampled} frames ({100.0 * looked / max(sampled, 1):.1f}%)")
    for t in sorted(tracks, key=lambda t: t.first_ms):
        v = t.verdict(fb).upper().ljust(9)
        print(
            f"{v} {t.label:7} {max(t.objects, key=t.objects.get):10} "
            f"{time.strftime('%m-%d %H:%M:%S', time.localtime(t.first_ms / 1000))}"
            f" +{(t.last_ms - t.first_ms) / 1000:5.1f}s hits={t.hits:3} "
            f"conf={t.conf_sum / max(t.hits, 1):.2f}/{t.best:.2f}"
            f" moved={t.moved:.3f} size={t.size:.3f} active={t.active} box={t.best_box}"
        )


def main() -> None:
    if not STORE:
        sys.exit("WB_CLOUD_DIR is not set")
    args = sys.argv[1:]
    if args[:1] == ["--bench"] and len(args) >= 2:
        bench(args[1:])
    elif "--prune-only" in args:
        c = db()
        cam = camera_id()
        fb = FeedbackModel()
        model = f"{Path(MODEL).name.removesuffix('_ncnn_model').removesuffix('.pt')} {IMGSZ}"
        dirty = sync_feedback(c, cam, fb, model)
        if "--dry-run" not in args:
            for b in sorted(dirty):
                publish(c, b, model)
        prune_storage(c, cam, model, dry_run="--dry-run" in args)
    else:
        run(once="--once" in args)


if __name__ == "__main__":
    main()
