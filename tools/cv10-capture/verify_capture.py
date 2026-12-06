#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Unattended verifier for a CV10 real-device capture.

Reads a folder written by capture.ps1 (session.json, logcat.txt, frames/) and checks the
regressions that mattered on device:

  * every dumped stereo pair is complete and the right size;
  * stereo fixes agree with the calibrated ring radius (a wrong camera pairing used to
    triangulate 0.17 m for a hand whose ring said 0.30 m and briefly shrank the model);
  * no published hand is closer than the "hand can't be inside the glasses" floor
    (the huge-model / face-parking bug);
  * per-hand depth is stable in sliding windows (the ring radius used to alternate
    between LED subsets, 0.21..0.35 m, making the controller grow and bob);
  * no large position jump between nearby samples (teleports);
  * both hands reach optical tracking in the session (warning unless --require-both).

Exit code 0 = pass, 1 = hard failure. Standard library only; safe to run in CI or a
scheduled task without a phone.
"""

import argparse
import datetime as dt
import json
import math
import os
import re
import statistics
import sys

FRAME_BYTES = 640 * 480
TIME_RE = re.compile(r"^(\d\d-\d\d \d\d:\d\d:\d\d\.\d\d\d)")
FIX_RE = re.compile(
    r"\[cells=(\d+) r=(-?[\d.]+)px cam=\(([^)]*)\) world=\(([^)]*)\)( ST)?\]"
)
# Newer logcat lines are "I/CV10_HAND_POSE(pid): ..."; older ones are "CV10_HAND_POSE: ...".
HAND_RE = re.compile(
    r"CV10_HAND_POSE(?:\(\d+\))?: ([LR]) PNP\+([A-Z]+).*?"
    r"optical=(?:\(([^)]*)\)|none).*?pos=\(([^)]*)\)"
)
OPTICAL_TAG_RE = re.compile(r"CV10_OPTICAL(?:\(\d+\))?:")
CALIB_K_RE = re.compile(r"CV10_CALIB: cam0 k=\[([^\]]+)\]; cam1 k=\[([^\]]+)\]; ring_radius=([\d.]+)")
CALIB_REL_RE = re.compile(r"CV10_CALIB: rel q=\[([^\]]+)\] t=\[([^\]]+)\]")
# calibration.txt (capture.ps1 / motion captures): "cam0_k = fx fy cx cy", "ring_radius_m = 0.049".
CALIB_TXT_K_RE = re.compile(r"^cam0_k\s*=\s*(\S+)\s+(\S+)\s+(\S+)\s+(\S+)", re.M)
CALIB_TXT_R_RE = re.compile(r"^ring_radius_m\s*=\s*([\d.]+)", re.M)


def vec(text):
    return [float(x) for x in text.split(",")]


def parse_time(line, day_anchor):
    m = TIME_RE.match(line)
    if not m:
        return None
    try:
        parsed = dt.datetime.strptime(m.group(1), "%m-%d %H:%M:%S.%f")
    except ValueError:
        return None
    return (parsed - day_anchor).total_seconds()


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("session", help="capture folder (contains session.json and logcat.txt)")
    ap.add_argument("--min-frames", type=int, default=1, help="minimum complete stereo pairs")
    ap.add_argument("--min-hand-frames", type=int, default=5, help="optical samples per hand before warning")
    ap.add_argument("--require-both", action="store_true", help="fail instead of warn when a hand never tracks")
    ap.add_argument("--min-pos-norm", type=float, default=0.12,
                    help="metres; closer than this means the model is oversized. 0.12 keeps the "
                         "face-park guard but does not flag a hand resting at ~0.16 m "
                         "(measured on the 2026-12-06 static capture)")
    ap.add_argument("--max-z-range", type=float, default=0.12, help="metres; depth spread inside a 15-sample window")
    ap.add_argument("--max-jump", type=float, default=0.40, help="metres between samples <=0.3 s apart")
    ap.add_argument("--allow-no-frames", action="store_true", help="accept a log-only capture")
    ap.add_argument("--log", default="", help="explicit log file (default: logcat.txt or all logs/*.txt)")
    ap.add_argument("--frames", default="", help="explicit frames/ directory (default: <session>/frames)")
    ap.add_argument("--json", default="", help="report path (default: <session>/verify.json)")
    args = ap.parse_args()

    session = os.path.abspath(args.session)
    # Log source: explicit --log > logcat.txt (legacy) > every logs/*.txt (new motion captures).
    log_sources = []
    if args.log:
        log_sources = [args.log if os.path.isabs(args.log) else os.path.join(session, args.log)]
    else:
        legacy = os.path.join(session, "logcat.txt")
        if os.path.isfile(legacy):
            log_sources = [legacy]
        else:
            logs_dir = os.path.join(session, "logs")
            if os.path.isdir(logs_dir):
                log_sources = [os.path.join(logs_dir, n) for n in sorted(os.listdir(logs_dir))
                               if n.endswith(".txt")]
    log_sources = [p for p in log_sources if os.path.isfile(p)]
    if not log_sources:
        print("FAIL: no capture log found (looked for logcat.txt and logs/*.txt in %s)" % session)
        return 1
    lines = []
    for p in log_sources:
        lines.extend(open(p, encoding="utf-8", errors="replace").read().splitlines())

    report = {
        "session": session,
        "passed": False,
        "errors": [],
        "warnings": [],
        "stats": {},
    }

    def fail(msg):
        report["errors"].append(msg)

    def warn(msg):
        report["warnings"].append(msg)

    # Calibration in use (CV10_CALIB is logged once per session by current builds; older
    # captures fall back to the defaults below).
    fx0 = 235.0
    ring_radius = 0.087
    for line in lines:
        m = CALIB_K_RE.search(line)
        if m:
            fx0 = float(m.group(1).split(",")[0])
            ring_radius = float(m.group(3))
            break
    # Newer captures keep calibration in calibration.txt instead of a CV10_CALIB log line.
    calib_txt = os.path.join(session, "calibration.txt")
    if os.path.isfile(calib_txt):
        txt = open(calib_txt, encoding="utf-8", errors="replace").read()
        m = CALIB_TXT_K_RE.search(txt)
        if m:
            fx0 = float(m.group(1))
        m = CALIB_TXT_R_RE.search(txt)
        if m:
            ring_radius = float(m.group(1))

    # ---- frames -----------------------------------------------------------
    frames_dir = args.frames if args.frames else os.path.join(session, "frames")
    if not os.path.isabs(frames_dir):
        frames_dir = os.path.join(session, frames_dir)
    frame_names = sorted(os.listdir(frames_dir)) if os.path.isdir(frames_dir) else []
    cam0 = {n for n in frame_names if re.match(r"^cam_\d+\.y8$", n)}
    cam1 = {n for n in frame_names if re.match(r"^cam1_\d+\.y8$", n)}
    pairs = 0
    broken = 0
    for name in sorted(cam0):
        n = name[4:-3]
        peer = "cam1_%s.y8" % n
        if peer not in cam1:
            broken += 1
            continue
        s0 = os.path.getsize(os.path.join(frames_dir, name))
        s1 = os.path.getsize(os.path.join(frames_dir, peer))
        if s0 == FRAME_BYTES and s1 == FRAME_BYTES:
            pairs += 1
        else:
            broken += 1
    report["stats"]["frame_pairs"] = pairs
    report["stats"]["broken_frame_pairs"] = broken
    if broken:
        fail("%d incomplete/wrong-size stereo frame pairs" % broken)
    if pairs < args.min_frames and not args.allow_no_frames:
        fail("only %d complete stereo pairs (< %d); run capture during an active session"
             % (pairs, args.min_frames))

    # ---- log stream -------------------------------------------------------
    day_anchor = dt.datetime(2000, 1, 1)
    optical_frames = 0
    stereo_checked = 0
    stereo_bad = 0
    fixes = []
    poses = []  # (hand, time, source, optical_pos or None, pos)
    times = []
    last_t = -1e9

    for line in lines:
        t = parse_time(line, day_anchor)
        if t is None:
            continue
        if t < last_t - 3600:  # midnight rollover
            day_anchor -= dt.timedelta(days=1)
            t += 86400
        if OPTICAL_TAG_RE.search(line):
            optical_frames += 1
            times.append(t)
            for m in FIX_RE.finditer(line):
                rpx = float(m.group(2))
                cam = vec(m.group(3))
                stereo = m.group(5) is not None
                fixes.append((t, rpx, cam, stereo))
                if stereo:
                    stereo_checked += 1
                    mono = fx0 * ring_radius / rpx if rpx > 1e-3 else 0.0
                    if mono > 0 and not (0.7 * mono <= cam[2] <= 1.5 * mono):
                        stereo_bad += 1
        m = HAND_RE.search(line)
        if m:
            hand = m.group(1)
            source = m.group(2)
            optical = vec(m.group(3)) if m.group(3) else None
            pos = vec(m.group(4))
            poses.append((hand, t, source, optical, pos))

    if optical_frames == 0:
        fail("no CV10_OPTICAL lines; the locator tracking worker never ran")
    report["stats"]["optical_frames"] = optical_frames
    report["stats"]["fixes"] = len(fixes)
    report["stats"]["hand_pose_samples"] = len(poses)
    report["stats"]["stereo_fixes"] = stereo_checked
    report["stats"]["stereo_inconsistent"] = stereo_bad

    if stereo_checked and stereo_bad:
        fail("%d/%d stereo fixes disagree with the ring-radius depth (0.7-1.5x)"
             % (stereo_bad, stereo_checked))

    # ---- huge / face-parked hands ----------------------------------------
    too_close = []
    for hand, t, source, optical, pos in poses:
        if math.sqrt(pos[0] ** 2 + pos[1] ** 2 + pos[2] ** 2) < args.min_pos_norm:
            too_close.append((hand, t, pos))
    report["stats"]["too_close_samples"] = len(too_close)
    if too_close:
        fail("%d published poses closer than %.2f m to the head origin (oversized model)"
             % (len(too_close), args.min_pos_norm))

    # ---- depth stability per hand ----------------------------------------
    unstable = []
    for hand in ("L", "R"):
        samples = [(t, optical[2]) for h, t, source, optical, pos in poses if h == hand and optical is not None]
        window = 15
        for i in range(0, max(0, len(samples) - window + 1)):
            chunk = samples[i:i + window]
            if chunk[-1][0] - chunk[0][0] > 0.6:
                continue  # too sparse to call it one window
            zs = [z for _, z in chunk]
            spread = max(zs) - min(zs)
            if spread > args.max_z_range:
                unstable.append((hand, chunk[0][0], spread))
    report["stats"]["unstable_depth_windows"] = len(unstable)
    if unstable:
        fail("%d depth windows move more than %.2f m (controller grows/shrinks)"
             % (len(unstable), args.max_z_range))

    # ---- teleports --------------------------------------------------------
    jumps = []
    for hand in ("L", "R"):
        samples = [(t, pos) for h, t, source, optical, pos in poses if h == hand]
        for (t0, p0), (t1, p1) in zip(samples, samples[1:]):
            if 0 < t1 - t0 <= 0.3:
                d = math.sqrt(sum((a - b) ** 2 for a, b in zip(p0, p1)))
                if d > args.max_jump:
                    jumps.append((hand, t1, d))
    report["stats"]["jumps"] = len(jumps)
    if jumps:
        fail("%d position jumps over %.2f m between nearby samples" % (len(jumps), args.max_jump))

    # ---- both hands reach optical ----------------------------------------
    optical_counts = {"L": 0, "R": 0}
    for hand, t, source, optical, pos in poses:
        if source == "OPTICAL" and optical is not None:
            optical_counts[hand] += 1
    report["stats"]["optical_samples"] = optical_counts
    for hand in ("L", "R"):
        if optical_counts[hand] < args.min_hand_frames:
            msg = "hand %s reached optical tracking only %d times (< %d)" % (
                hand, optical_counts[hand], args.min_hand_frames)
            if args.require_both:
                fail(msg)
            else:
                warn(msg)

    report["stats"]["mean_depth"] = statistics.median(
        [f[2][2] for f in fixes]) if fixes else None
    report["passed"] = not report["errors"]

    out_path = args.json or os.path.join(session, "verify.json")
    with open(out_path, "w", encoding="utf-8") as fh:
        json.dump(report, fh, indent=2)

    print("CV10 capture verification: %s" % ("PASS" if report["passed"] else "FAIL"))
    print("  frames: %d pairs (%d broken)" % (pairs, broken))
    print("  optical: %d frames, %d fixes (%d stereo), %d hand samples"
          % (optical_frames, len(fixes), stereo_checked, len(poses)))
    print("  optical per hand: L=%d R=%d" % (optical_counts["L"], optical_counts["R"]))
    if fixes:
        print("  median fix depth: %.3f m" % report["stats"]["mean_depth"])
    for e in report["errors"]:
        print("  ERROR: %s" % e)
    for w in report["warnings"]:
        print("  WARN: %s" % w)
    print("  report: %s" % out_path)
    return 0 if report["passed"] else 1


if __name__ == "__main__":
    sys.exit(main())
