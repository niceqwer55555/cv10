#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Offline auto-tuner for the CV10 6DoF hand pipeline.

Goal: no drift and no size change. Uses a real capture (capture.ps1) to:

  * estimate the controller LED ring radius from the stereo fixes themselves
    (R = depth * radius_px / fx) so monocular depth matches stereo instead of
    relying on a hand-entered constant;
  * replay the recorded ring fixes through the same depth-filter maths as the
    runtime (median seed + freeze, stereo-only updates) and choose the seed
    window / re-acquisition gap that minimise published depth changes;
  * report the static-segment position jitter, so a capture that was not held
    still is flagged instead of being "tuned" on noise.

With --apply the recommendations are pushed to a running session with setprop
(the tracking service re-reads them every second); no rebuild or reinstall.

Usage:
  python tools/cv10-capture/autotune.py captures/<stamp>
  python tools/cv10-capture/autotune.py captures/<stamp> --apply --serial 192.168.43.50:5555
"""

import argparse
import json
import math
import os
import re
import statistics
import subprocess
import sys

TIME_RE = re.compile(r"^(\d\d-\d\d \d\d:\d\d:\d\d\.\d\d\d)")
FIX_RE = re.compile(
    r"\[cells=(\d+) r=(-?[\d.]+)px cam=\(([^)]*)\) world=\(([^)]*)\)( ST)?\]"
)
SIDE_RE = re.compile(r"\b([LR])=\(([^)]*)\)")
CALIB_K_RE = re.compile(r"CV10_CALIB: cam0 k=\[([^\]]+)\]; cam1 k=\[([^\]]+)\]; ring_radius=([\d.]+)")
HAND_RE = re.compile(r"CV10_HAND_POSE: ([LR]) PNP\+([A-Z]+).*?pos=\(([^)]*)\)")


def vec(text):
    return [float(x) for x in text.split(",")]


def parse_capture(session):
    log_path = os.path.join(session, "logcat.txt")
    if not os.path.isfile(log_path):
        raise SystemExit("missing %s" % log_path)
    lines = open(log_path, encoding="utf-8", errors="replace").read().splitlines()

    fx = 235.0
    ring_radius = 0.087
    for line in lines:
        m = CALIB_K_RE.search(line)
        if m:
            fx = float(m.group(1).split(",")[0])
            ring_radius = float(m.group(3))
            break

    streams = {"L": [], "R": []}
    poses = {"L": [], "R": []}
    import datetime as dt
    day_anchor = dt.datetime(2000, 1, 1)
    last_t = -1e9

    for line in lines:
        m = TIME_RE.match(line)
        if not m:
            continue
        try:
            parsed = dt.datetime.strptime(m.group(1), "%m-%d %H:%M:%S.%f")
        except ValueError:
            continue
        t = (parsed - day_anchor).total_seconds()
        if t < last_t - 3600:
            day_anchor -= dt.timedelta(days=1)
            t += 86400
        last_t = max(last_t, t)

        if "CV10_OPTICAL:" in line:
            sides = {}
            for sm in SIDE_RE.finditer(line):
                sides[sm.group(1)] = vec(sm.group(2))
            fixes = []
            for fm in FIX_RE.finditer(line):
                fixes.append({
                    "r": float(fm.group(2)),
                    "cam": vec(fm.group(3)),
                    "world": vec(fm.group(4)),
                    "stereo": fm.group(5) is not None,
                })
            for fix in fixes:
                best_hand, best_d = None, 0.05
                for hand, side in sides.items():
                    d = math.sqrt(sum((a - b) ** 2 for a, b in zip(fix["world"], side)))
                    if d <= best_d:
                        best_hand, best_d = hand, d
                if best_hand is not None:
                    streams[best_hand].append((t, fix))

        hm = HAND_RE.search(line)
        if hm:
            poses[hm.group(1)].append((t, vec(hm.group(3)), hm.group(2)))

    return {"fx": fx, "ring_radius": ring_radius, "streams": streams, "poses": poses}


def simulate(stream, window, gap_s, fx, ring_radius):
    """Same depth filter as OpticalTrack.measure: median seed, stereo-only updates."""
    depth = None
    samples = 0
    buf = []
    last_t = None
    out = []
    for t, fix in stream:
        r = fix["r"]
        if r <= 1.0:
            continue
        z = fx * ring_radius / r
        if last_t is not None and t - last_t > gap_s:
            samples, buf, depth = 0, [], None
        last_t = t
        if samples < window:
            buf.append(z)
            samples += 1
            ordered = sorted(buf)
            depth = ordered[len(ordered) // 2]
        elif fix["stereo"]:
            dt = max(0.005, 1.0 / 30.0)
            alpha = 1.0 - math.exp(-dt / 0.15)
            depth += alpha * (z - depth)
        out.append(depth)
    return out


def total_variation(values):
    return sum(abs(b - a) for a, b in zip(values, values[1:]))


def quiet_jitter(poses):
    """Median position range inside 2 s windows that are actually static."""
    ranges = []
    for hand, samples in poses.items():
        for i in range(len(samples)):
            chunk = [s for s in samples[i:] if s[0] - samples[i][0] <= 2.0]
            if len(chunk) < 8:
                continue
            span = 0.0
            for axis in range(3):
                vals = [p[1][axis] for p in chunk]
                span = max(span, max(vals) - min(vals))
            if span <= 0.04:  # truly held still
                ranges.append(span)
    return statistics.median(ranges) if ranges else None


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("session")
    ap.add_argument("--target-depth", type=float, default=0.30,
                    help="fallback hand distance when the capture has no stereo fixes")
    ap.add_argument("--apply", action="store_true", help="setprop the result on the device")
    ap.add_argument("--serial", default="", help="adb serial for --apply")
    ap.add_argument("--adb", default="adb")
    ap.add_argument("--json", default="")
    args = ap.parse_args()

    data = parse_capture(args.session)
    fx = data["fx"]
    streams = data["streams"]
    all_fixes = [f for s in streams.values() for _, f in s]
    if not all_fixes:
        raise SystemExit("no assigned ring fixes in this capture; hold both controllers in view")

    stereo = [f for f in all_fixes if f["stereo"]]
    if len(stereo) >= 3:
        estimates = sorted(f["cam"][2] * f["r"] / fx for f in stereo)
        ring_radius = statistics.median(estimates)
        source = "stereo fixes (n=%d)" % len(stereo)
    else:
        r_med = statistics.median([f["r"] for f in all_fixes])
        ring_radius = args.target_depth * r_med / fx
        source = "target depth %.3f m / median radius %.1f px" % (args.target_depth, r_med)
    ring_radius = min(0.15, max(0.03, ring_radius))

    # Grid search of the runtime filter parameters against the recorded stream.
    best = None
    for window in (3, 5, 7, 9):
        for gap_ms in (200, 300, 500):
            score = 0.0
            depth_values = []
            for stream in streams.values():
                if len(stream) < 3:
                    continue
                vals = simulate(stream, window, gap_ms / 1000.0, fx, ring_radius)
                depth_values.extend(vals)
                score += total_variation(vals)
                score += sum(2.0 for v in vals if not (0.18 <= v <= 0.80))
            if not depth_values:
                continue
            if best is None or score < best[0] - 1e-6:
                best = (score, window, gap_ms)
    if best is None:
        raise SystemExit("not enough fixes to tune the depth filter")
    _, best_window, best_gap = best

    median_depth = statistics.median([fx * ring_radius / f["r"] for f in all_fixes])
    jitter = quiet_jitter(data["poses"])

    report = {
        "session": os.path.abspath(args.session),
        "ring_radius_source": source,
        "ring_radius": round(ring_radius, 5),
        "depth_window": best_window,
        "track_gap_ms": best_gap,
        "median_mono_depth_m": round(median_depth, 4),
        "static_position_jitter_m": None if jitter is None else round(jitter, 4),
        "fixes": len(all_fixes),
        "stereo_fixes": len(stereo),
    }

    print("CV10 auto-tune")
    print("  ring radius : %.4f m  (%s)" % (ring_radius, source))
    print("  depth window: %d fixes" % best_window)
    print("  track gap   : %d ms" % best_gap)
    print("  median mono depth: %.3f m" % median_depth)
    if jitter is None:
        print("  WARN: no static 2 s segment; reproduce with both controllers held still to")
        print("        judge drift/size change (tuning above used the depth stream only)")
    else:
        print("  static position jitter: %.3f m (lower is better)" % jitter)

    if args.json:
        with open(args.json, "w", encoding="utf-8") as fh:
            json.dump(report, fh, indent=2)
        print("  report: %s" % args.json)

    if args.apply:
        if not args.serial:
            raise SystemExit("--apply needs --serial")
        props = [
            ("debug.cv10.ring_radius", "%.5f" % ring_radius),
            ("debug.cv10.depth_window", str(best_window)),
            ("debug.cv10.track_gap_ms", str(best_gap)),
        ]
        for key, value in props:
            print("  setprop %s=%s" % (key, value))
            subprocess.run([args.adb, "-s", args.serial, "shell", "setprop", key, value], check=False)
    else:
        print("  apply with: --apply --serial <adb-serial>")


if __name__ == "__main__":
    main()
