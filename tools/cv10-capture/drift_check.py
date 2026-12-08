#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Unattended drift / hand-assignment checker for a CV10 log capture.

verify_capture.py answers "did a frame pair break"; this script answers the question the
user actually feels: "does the controller drift, jump, or get stolen by the other hand?"
It reads only logcat.txt, so it runs without a phone and without raw frames.

Metrics per hand (parsed from CV10_HAND_POSE / CV10_OPTICAL / CV10_ARM_BASE):

  optical ratio   share of published samples that carried a fresh optical fix
  path / range    how far the published position travelled; a resting hand must not
  jumps           adjacent-sample moves over --max-step (default 5 cm); teleports
  source flaps    OPTICAL <-> non-OPTICAL transitions; the hand is being handed off
  depth range     optical z spread; a locked monocular depth must stay flat
  overhead        non-optical samples above --overhead-y (parked above the head)
  shared ring     frames with one visible ring where both hands publish the same spot

Exit code 0 = pass, 1 = fail (warnings alone do not fail).

Usage:
    python tools/cv10-capture/drift_check.py captures/auto-20261206-100000
    python tools/cv10-capture/drift_check.py captures/x --idle-window 2.0
"""

import argparse
import datetime as dt
import json
import math
import os
import re
import sys

TIME_RE = re.compile(r"^(\d\d-\d\d \d\d:\d\d:\d\d\.\d\d\d)")
# CV10_HAND_POSE: <L|R> <SOURCE...> ... optical=(x,y,z)|none ... pos=(x,y,z)
POSE_RE = re.compile(
    r"CV10_HAND_POSE: ([LR]) (\S+).*?optical=(?:\(([^)]*)\)|none).*?pos=\(([^)]*)\)"
)
# CV10_OPTICAL: rings=N ... [.. world=(x,y,z)..] L=(x,y,z)|none .. R=(x,y,z)|none
RINGS_RE = re.compile(r"CV10_OPTICAL: rings=(\d+)")
FIX_WORLD_RE = re.compile(r"world=\(([^)]*)\)")
TRACK_L_RE = re.compile(r" L=(\(([^)]*)\)|none)")
TRACK_R_RE = re.compile(r" R=(\(([^)]*)\)|none)")
# CV10_ARM_BASE: L vio=(..) wrist=(..) armDelta=(..) ... pos(..) anchor=(..)
ARM_RE = re.compile(r"CV10_ARM_BASE: ([LR]) vio=\(([^)]*)\).*?anchor=\(([^)]*)\)")


def vec(text):
    return [float(x) for x in text.split(",")]


def dist(a, b):
    return math.sqrt(sum((x - y) ** 2 for x, y in zip(a, b)))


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
    ap.add_argument("session", help="capture folder containing logcat.txt")
    ap.add_argument("--json", default="", help="report path (default: <session>/drift.json)")
    ap.add_argument("--max-step", type=float, default=0.05,
                    help="metres; adjacent samples closer than this are one resting segment")
    ap.add_argument("--max-jumps", type=int, default=3,
                    help="allowed adjacent-sample moves over --jump-step")
    ap.add_argument("--jump-step", type=float, default=0.08,
                    help="metres; a move between samples <=0.5 s apart above this is a jump")
    ap.add_argument("--min-optical-ratio", type=float, default=0.25,
                    help="warn below this share of optically-tracked samples per hand")
    ap.add_argument("--max-depth-range", type=float, default=0.12,
                    help="metres; optical z spread per hand")
    ap.add_argument("--overhead-y", type=float, default=0.25,
                    help="metres; head-frame y above which a non-optical hand is 'overhead'")
    ap.add_argument("--max-overhead-ratio", type=float, default=0.20,
                    help="fail when more than this share of a hand's samples is overhead")
    ap.add_argument("--max-shared-ring-ratio", type=float, default=0.20,
                    help="fail when one visible ring feeds both hands more often than this")
    ap.add_argument("--min-samples", type=int, default=20, help="minimum poses per hand")
    args = ap.parse_args()

    session = os.path.abspath(args.session)
    log_path = os.path.join(session, "logcat.txt")
    if not os.path.isfile(log_path):
        print("FAIL: missing %s" % log_path)
        return 1
    lines = open(log_path, encoding="utf-8", errors="replace").read().splitlines()

    report = {"session": session, "passed": False, "errors": [], "warnings": [], "stats": {}}

    def fail(msg):
        report["errors"].append(msg)

    def warn(msg):
        report["warnings"].append(msg)

    day_anchor = dt.datetime(2000, 1, 1)
    poses = {"L": [], "R": []}       # (t, source, optical, pos)
    optical_frames = 0
    single_ring_frames = 0
    shared_ring_frames = 0
    ring_counts = {}
    last_t = -1e9

    for line in lines:
        t = parse_time(line, day_anchor)
        if t is None:
            continue
        if t < last_t - 3600:  # midnight rollover
            day_anchor -= dt.timedelta(days=1)
            t += 86400
        last_t = max(last_t, t)

        if "CV10_OPTICAL:" in line:
            optical_frames += 1
            m = RINGS_RE.search(line)
            rings = int(m.group(1)) if m else 0
            ring_counts[rings] = ring_counts.get(rings, 0) + 1
            if rings == 1:
                single_ring_frames += 1
                ml = TRACK_L_RE.search(line)
                mr = TRACK_R_RE.search(line)
                if ml and mr and ml.group(1) != "none" and mr.group(1) != "none":
                    pl = vec(ml.group(2))
                    pr = vec(mr.group(2))
                    if dist(pl, pr) < 0.08:
                        shared_ring_frames += 1

        m = POSE_RE.search(line)
        if m:
            hand = m.group(1)
            source = m.group(2)
            optical = vec(m.group(3)) if m.group(3) else None
            pos = vec(m.group(4))
            poses[hand].append((t, source, optical, pos))

    report["stats"]["optical_frames"] = optical_frames
    report["stats"]["ring_counts"] = ring_counts
    report["stats"]["single_ring_frames"] = single_ring_frames
    report["stats"]["shared_ring_frames"] = shared_ring_frames
    report["stats"]["shared_ring_ratio"] = (
        shared_ring_frames / single_ring_frames if single_ring_frames else 0.0)
    hand_stats = {}

    for hand in ("L", "R"):
        samples = sorted(poses[hand], key=lambda s: s[0])
        n = len(samples)
        st = {"samples": n, "optical_ratio": 0.0, "path": 0.0, "range": [0.0, 0.0, 0.0],
              "jumps": 0, "source_flaps": 0, "depth_range": 0.0, "overhead_ratio": 0.0}
        hand_stats[hand] = st
        if n < args.min_samples:
            warn("hand %s has only %d pose samples (< %d); cannot judge drift"
                 % (hand, n, args.min_samples))
            continue

        optical_n = sum(1 for s in samples if s[1].find("OPTICAL") >= 0)
        st["optical_ratio"] = optical_n / n

        positions = [s[3] for s in samples]
        st["range"] = [max(p[i] for p in positions) - min(p[i] for p in positions)
                       for i in range(3)]
        st["path"] = sum(dist(positions[i], positions[i - 1]) for i in range(1, n))

        prev_optical = None
        for i, (t, source, optical, pos) in enumerate(samples):
            is_optical = source.find("OPTICAL") >= 0
            if prev_optical is not None and is_optical != prev_optical:
                st["source_flaps"] += 1
            prev_optical = is_optical
            if not is_optical and pos[1] > args.overhead_y:
                st["overhead_ratio"] += 1
            if i:
                pt, _, _, pp = samples[i - 1]
                if 0 < t - pt <= 0.5 and dist(pos, pp) > args.jump_step:
                    st["jumps"] += 1
        st["overhead_ratio"] /= n

        depths = [s[2][2] for s in samples if s[2] is not None]
        if depths:
            st["depth_range"] = max(depths) - min(depths)

        if st["jumps"] > args.max_jumps:
            fail("hand %s jumps %d times (> %d): adjacent samples move more than %.2f m"
                 % (hand, st["jumps"], args.max_jumps, args.jump_step))
        if st["overhead_ratio"] > args.max_overhead_ratio:
            fail("hand %s publishes above the head in %.0f%% of non-optical samples"
                 % (hand, 100 * st["overhead_ratio"]))
        if st["depth_range"] > args.max_depth_range:
            fail("hand %s optical depth spans %.2f m (> %.2f)"
                 % (hand, st["depth_range"], args.max_depth_range))
        if st["optical_ratio"] < args.min_optical_ratio:
            warn("hand %s is optically tracked in only %.0f%% of samples"
                 % (hand, 100 * st["optical_ratio"]))
        if st["source_flaps"] > max(8, n // 10):
            warn("hand %s switches OPTICAL/fallback %d times (unstable ownership)"
                 % (hand, st["source_flaps"]))

    if optical_frames == 0:
        fail("no CV10_OPTICAL lines; the tracking worker never ran")
    if report["stats"]["shared_ring_ratio"] > args.max_shared_ring_ratio:
        fail("one visible ring feeds both hands in %.0f%% of single-ring frames"
             % (100 * report["stats"]["shared_ring_ratio"]))

    report["stats"]["hands"] = hand_stats
    # Lower is better; used by auto-debug.ps1 to compare tuning rounds.
    score = 0.0
    for hand in ("L", "R"):
        st = hand_stats[hand]
        score += st["jumps"] * 5.0 + st["source_flaps"] * 0.5
        score += st["depth_range"] * 20.0 + st["overhead_ratio"] * 50.0
        score += max(0.0, 0.3 - st["optical_ratio"]) * 20.0
    score += report["stats"]["shared_ring_ratio"] * 100.0
    report["score"] = score
    report["passed"] = not report["errors"]

    out_path = args.json or os.path.join(session, "drift.json")
    with open(out_path, "w", encoding="utf-8") as fh:
        json.dump(report, fh, indent=2)

    print("CV10 drift check: %s (score %.1f)" % ("PASS" if report["passed"] else "FAIL", score))
    print("  optical frames=%d rings=%s shared-ring=%.0f%%"
          % (optical_frames, ring_counts, 100 * report["stats"]["shared_ring_ratio"]))
    for hand in ("L", "R"):
        st = hand_stats[hand]
        print("  %s samples=%d optical=%.0f%% path=%.2fm range=(%.2f,%.2f,%.2f) "
              "jumps=%d flaps=%d depth=%.2fm overhead=%.0f%%"
              % (hand, st["samples"], 100 * st["optical_ratio"], st["path"],
                 st["range"][0], st["range"][1], st["range"][2], st["jumps"],
                 st["source_flaps"], st["depth_range"], 100 * st["overhead_ratio"]))
    for e in report["errors"]:
        print("  ERROR: %s" % e)
    for w in report["warnings"]:
        print("  WARN: %s" % w)
    print("  report: %s" % out_path)
    return 0 if report["passed"] else 1


if __name__ == "__main__":
    sys.exit(main())
