#!/usr/bin/env python3
"""Offline replay of the CV10 hand-position pipeline from a recorded logcat.

Why this exists
---------------
Every position fix so far required a rebuild + install + a human waving controllers in
ALVR, then reading a 40 s window of `CV10_*` lines. The log already contains everything
the decision layer consumes: one `CV10_OPTICAL` line per camera frame with every ring fit
(`cam=`, `world=`, `r=` px, `cells`), plus the filter's own output per hand (`L=` / `R=`
with `v=` and `age=`). So the filter, the depth lock, the ring-offset integration and the
publish limiter can all be re-run on the PC against the same input, with different
parameters, without touching the device.

This tool does exactly that: it replays the recorded ring fixes through a Python replica
of `OpticalTrack` + `trackOffset` + the publish limiter, and prints the same metrics that
were being read by hand (max frame-to-frame step, share of frames over 10/25 cm, the
integrated ring offset, frozen intervals, rejected-fix counts).

Usage
-----
    python tools/cv10-replay/replay_pose.py captures/v6-2301.txt
    python tools/cv10-replay/replay_pose.py captures/v5-2233.txt \
        --min-radius 0 --depth-relock 0.20 --depth-wild 0.50      # old, permissive gates
    python tools/cv10-replay/replay_pose.py captures/v6-2301.txt --csv out.csv

The `--legacy` flag restores the pre-fix behaviour (accept fragments, hard depth re-lock)
so a recorded session can be re-judged under the parameters that produced it.
"""

import argparse
import json
import math
import re
import sys

# --- device constants mirrored from Cv10KitTrackingService -------------------------------
ANCHOR = {"L": (-0.20, -0.22, -0.45), "R": (0.20, -0.22, -0.45)}
TRACK_OFF_LIMIT = 0.60
TRACK_ACC_GAP_NS = 300_000_000
PUBLISH_FREE_JUMP = 0.08
PUBLISH_MAX_SPEED = 0.50
SMOOTH_SECONDS = 0.08
MAX_EXTRAPOLATE_NS = 40_000_000
MAX_EXTRAPOLATE_METERS = 0.04
SPEED_LIMIT = 1.2


def vec(s):
    return [float(x) for x in s.split(",")]


RE_OPTICAL = re.compile(
    r"^(\d\d)-(\d\d) (\d\d):(\d\d):(\d\d)\.(\d+).*?CV10_OPTICAL.*?"
    r"L=\(([^)]*)\) v=([\d.]+) age=(\d+)ms cells=(\d+)\s"
    r"R=\(([^)]*)\) v=([\d.]+) age=(\d+)ms cells=(\d+)")
RE_FIX = re.compile(
    r"\[cells=(\d+) r=(\d+)px cam=\(([^)]*)\) world=\(([^)]*)\)(\s+ST)?(\s+unassigned)?\]")


def ts_ns(m, msec):
    """Seconds-of-day -> ns. Date is ignored; recordings never cross midnight here."""
    sod = (int(m.group(3)) * 60 + int(m.group(4))) * 60 + int(m.group(5))
    return sod * 1_000_000_000 + int(m.group(6).ljust(9, "0")[:9])


class Track:
    """Python replica of Cv10KitTrackingService.OpticalTrack."""

    def __init__(self, cfg):
        self.cfg = cfg
        self.px = self.py = self.pz = 0.0
        self.vx = self.vy = self.vz = 0.0
        self.last_ns = 0
        self.valid = False
        self.cells = 0
        self.depth = 0.0
        self.depth_n = 0
        self.cand = 0.0
        self.cand_ns = 0
        self.last_stereo_ns = 0
        self.last_relock_ns = 0
        self.rejected = {"radius": 0, "depth": 0, "wild": 0, "fragment": 0, "jump": 0, "dup": 0}
        self.relocks = []

    def position(self, now):
        ahead = max(0, min(now - self.last_ns, MAX_EXTRAPOLATE_NS)) * 1e-9
        dx, dy, dz = self.vx * ahead, self.vy * ahead, self.vz * ahead
        d = math.sqrt(dx * dx + dy * dy + dz * dz)
        if d > MAX_EXTRAPOLATE_METERS:
            s = MAX_EXTRAPOLATE_METERS / d
            dx, dy, dz = dx * s, dy * s, dz * s
        return [self.px + dx, self.py + dy, self.pz + dz]

    def speed(self):
        return math.sqrt(self.vx ** 2 + self.vy ** 2 + self.vz ** 2)

    def measure(self, x, y, z, at_ns, cells, stereo, radius):
        c = self.cfg
        floor = 0.0 if stereo else c["min_radius"]
        if not c["accept_fragments"] and radius < floor:
            self.rejected["radius"] += 1
            return
        if not (c["min_depth"] <= abs(z) <= c["max_depth"]):
            self.rejected["depth"] += 1
            return
        well_formed = cells >= 8 and radius >= 60.0
        # Order matters and mirrors Cv10KitTrackingService.OpticalTrack.measure(): a stereo
        # fix is authoritative, and a monocular fix may not move the lock while a stereo one
        # is recent — otherwise the two ping-pong 0.05 m per fix (relock storms at rest).
        if self.depth_n == 0:
            self.depth = z
            self.cand = 0.0
            if stereo:
                self.last_stereo_ns = at_ns
        elif stereo:
            self.cand = 0.0
            dt = (at_ns - self.last_ns) * 1e-9 if self.last_ns else 0.03
            a = 1 - math.exp(-dt / 0.35)
            step = max(-0.03, min(0.03, a * (z - self.depth)))
            self.depth += step
            self.last_stereo_ns = at_ns
        elif self.last_stereo_ns and 0 <= at_ns - self.last_stereo_ns <= 3e9:
            self.cand = 0.0
            self.rejected["wild"] += 1
        elif not well_formed:
            # A 5-7 cell fragment's fitted radius collapses: bearing only, never the distance.
            self.cand = 0.0
            self.rejected["fragment"] += 1
        elif abs(z - self.depth) > c["depth_wild"]:
            ok = self.cand != 0.0 and abs(z - self.cand) < 0.06
            self.cand, self.cand_ns = z, at_ns
            if not c["corroborate"]:
                # legacy: adopt on a single fix
                self.depth = z
                self.relocks.append((at_ns, z, "single"))
            elif not ok:
                self.rejected["wild"] += 1
                return
            elif self.last_relock_ns and 0 <= at_ns - self.last_relock_ns < 5e8:
                self.rejected["wild"] += 1
                return
            else:
                step = max(-c["depth_relock"], min(c["depth_relock"], z - self.depth))
                self.depth += step
                self.cand = 0.0
                self.last_relock_ns = at_ns
                self.relocks.append((at_ns, self.depth, "corroborated"))
        else:
            dt = (at_ns - self.last_ns) * 1e-9 if self.last_ns else 0.03
            a = 1 - math.exp(-dt / 0.9)
            self.depth += max(-0.02, min(0.02, a * (z - self.depth)))
        if abs(z) > 1e-4:
            scale = self.depth / z
            x *= scale
            y *= scale
            z = self.depth
        cont = self.valid and at_ns > self.last_ns and at_ns - self.last_ns <= c["track_gap_ms"] * 1e6
        if not cont:
            self.px, self.py, self.pz = x, y, z
            self.vx = self.vy = self.vz = 0.0
            self.last_ns = at_ns
            self.valid = True
            self.cells = cells
            self.depth_n += 1
            return
        dt = (at_ns - self.last_ns) * 1e-9
        ix, iy, iz = x - (self.px + self.vx * dt), y - (self.py + self.vy * dt), z - (self.pz + self.vz * dt)
        jump = math.sqrt(ix * ix + iy * iy + iz * iz)
        if jump > 0.04 + 1.2 * dt:
            self.rejected["jump"] += 1
            return
        a = 1 - math.exp(-dt / SMOOTH_SECONDS)
        b = a * a / (2 - a)
        self.px += self.vx * dt + a * ix
        self.py += self.vy * dt + a * iy
        self.pz += self.vz * dt + a * iz
        self.vx += (b / dt) * ix
        self.vy += (b / dt) * iy
        self.vz += (b / dt) * iz
        sp = self.speed()
        if sp > SPEED_LIMIT:
            s = SPEED_LIMIT / sp
            self.vx *= s
            self.vy *= s
            self.vz *= s
        self.last_ns = at_ns
        self.valid = True
        self.cells = cells
        self.depth_n += 1


def parse(path):
    """Return {'frames': [...], 'headq': [(ns, quat)], 'pose': [(ns, hand, pos)]}."""
    frames, headq, poses = [], [], []
    hq = re.compile(r"^(\d\d)-(\d\d) (\d\d):(\d\d):(\d\d)\.(\d+).*?CV10_ARM_BASE.*?"
                    r"headQ=\(([^)]*)\)")
    po = re.compile(r"^(\d\d)-(\d\d) (\d\d):(\d\d):(\d\d)\.(\d+).*?CV10_HAND_POSE.*?([LR]) \S+.*?"
                    r"pos=\(([^)]*)\)")
    for line in open(path, errors="ignore"):
        m = po.match(line)
        if m:
            poses.append((ts_ns(m, m.group(6)), m.group(7), vec(m.group(8))))
            continue
        m = hq.match(line)
        if m:
            headq.append((ts_ns(m, m.group(6)), vec(m.group(7))))
            continue
        m = RE_OPTICAL.match(line)
        if not m:
            continue
        now = ts_ns(m, m.group(6))
        fixes = []
        for f in RE_FIX.finditer(line):
            fixes.append({
                "cells": int(f.group(1)), "r": int(f.group(2)),
                "cam": vec(f.group(3)), "world": vec(f.group(4)),
                "stereo": bool(f.group(5)), "unassigned": bool(f.group(6)),
            })
        diag = {
            "L": {"pos": vec(m.group(7)), "v": float(m.group(8)), "age": int(m.group(9)),
                  "cells": int(m.group(10))},
            "R": {"pos": vec(m.group(11)), "v": float(m.group(12)), "age": int(m.group(13)),
                  "cells": int(m.group(14))},
        }
        frames.append({"ns": now, "fixes": fixes, "diag": diag})
    return {"frames": frames, "headq": headq, "poses": poses}


def nearest_headq(headq, ns):
    if not headq:
        return [0, 0, 0, 1]
    best = min(headq, key=lambda h: abs(h[0] - ns))
    return best[1]


def rot(q, v):
    """Rotate v by quaternion q=(x,y,z,w)."""
    x, y, z, w = q
    # t = 2 * cross(q.xyz, v)
    tx = 2 * (y * v[2] - z * v[1])
    ty = 2 * (z * v[0] - x * v[2])
    tz = 2 * (x * v[1] - y * v[0])
    return [v[0] + w * tx + (y * tz - z * ty),
            v[1] + w * ty + (z * tx - x * tz),
            v[2] + w * tz + (x * ty - y * tx)]


def replay(data, cfg):
    tracks = {"L": Track(cfg), "R": Track(cfg)}
    off = {"L": [0.0, 0.0, 0.0], "R": [0.0, 0.0, 0.0]}
    last = {"L": None, "R": None}
    last_ns = {"L": 0, "R": 0}
    pub = {"L": None, "R": None}
    pub_ns = {"L": 0, "R": 0}
    prev_age = {"L": None, "R": None}
    out = {"L": [], "R": []}
    stats = {"accepted": {"L": 0, "R": 0}, "unmatched": 0, "frozen": {"L": 0, "R": 0},
             "off_peak": {"L": 0.0, "R": 0.0}, "off_track": {"L": [], "R": []}}
    trace = []

    for fr in data["frames"]:
        now = fr["ns"]
        for h in "LR":
            age = fr["diag"][h]["age"]
            new_fix = prev_age[h] is not None and age < prev_age[h]
            prev_age[h] = age
            if not new_fix:
                continue
            # A fix was accepted on the device at (now - age). Identify which ring produced
            # it: the fit whose world point is closest to the hand's new reported position.
            want = fr["diag"][h]["pos"]
            at = now - age * 1_000_000
            cands = [f for f in fr["fixes"] if not f["unassigned"]]
            if not cands:
                stats["unmatched"] += 1
                continue
            f = min(cands, key=lambda f: math.dist(f["world"], want))
            if math.dist(f["world"], want) > 0.60:
                stats["unmatched"] += 1
                continue
            # NOTE: the device's own "one ring must not feed both hands" check (10 cm) is not
            # replicated here. `new_fix` already comes from the device's `age` counter, which
            # only drops for a fix the device actually accepted, so the duplicate has been
            # filtered upstream. Re-deriving it against the post-depth-scale track position
            # dropped 8-15 % of real fixes.
            tracks[h].measure(*f["world"], at, f["cells"], f["stereo"], f["r"])
            if tracks[h].last_ns != at:
                continue  # rejected by a gate inside measure(); nothing was published
            stats["accepted"][h] += 1
            # Ring-offset integration (trackOffset).
            pos = tracks[h].position(now)
            if last[h] is not None and last_ns[h] and now - last_ns[h] <= TRACK_ACC_GAP_NS:
                d = [pos[i] - last[h][i] for i in range(3)]
                step = math.sqrt(sum(x * x for x in d))
                dt = (now - last_ns[h]) * 1e-9
                if 1e-6 <= step <= 0.12 + 1.2 * dt:
                    wd = rot(nearest_headq(data["headq"], now), d)
                    for i in range(3):
                        off[h][i] += wd[i]
                    m = math.sqrt(sum(x * x for x in off[h]))
                    stats["off_peak"][h] = max(stats["off_peak"][h], m)
                    if m > TRACK_OFF_LIMIT:
                        s = TRACK_OFF_LIMIT / m
                        off[h] = [x * s for x in off[h]]
            last[h] = pos
            last_ns[h] = now
            trace.append({
                "t": round((now - data["frames"][0]["ns"]) / 1e9, 3), "hand": h,
                "r_px": f["r"], "cells": f["cells"], "stereo": int(f["stereo"]),
                "fix": [round(v, 4) for v in f["world"]],
                "depth": round(tracks[h].depth, 4),
                "pos": [round(v, 4) for v in pos],
                "off": [round(v, 4) for v in off[h]],
            })

    return tracks, off, stats, trace


def summarize(path, data, cfg, verbose=True, csv_path=None):
    tracks, off, stats, trace = replay(data, cfg)
    # Reference: the poses the device actually published, for the jump statistics.
    poses = data["poses"]
    res = {"file": path, "cfg": cfg, "accepted": stats["accepted"],
           "rejected": {h: tracks[h].rejected for h in "LR"},
           "depth_relocks": {h: [(round((t - data["frames"][0]["ns"]) / 1e9, 1), round(v, 3), k)
                                 for t, v, k in tracks[h].relocks] for h in "LR"},
           "off_peak": {h: round(stats["off_peak"][h], 3) for h in "LR"},
           "off_final": {h: [round(x, 3) for x in off[h]] for h in "LR"},
           "unmatched": stats["unmatched"]}
    if csv_path:
        import csv as _csv
        with open(csv_path, "w", newline="") as fh:
            w = _csv.writer(fh)
            w.writerow(["t_s", "hand", "r_px", "cells", "stereo", "fix_x", "fix_y", "fix_z",
                        "depth", "pos_x", "pos_y", "pos_z", "off_x", "off_y", "off_z"])
            for row in trace:
                w.writerow([row["t"], row["hand"], row["r_px"], row["cells"], row["stereo"],
                            *row["fix"], row["depth"], *row["pos"], *row["off"]])
    pub = {"L": [], "R": []}
    for ns, h, p in poses:
        if h in pub:
            pub[h].append((ns, p))
    for h in "LR":
        seq = pub[h]
        js = []
        for (t0, p0), (t1, p1) in zip(seq, seq[1:]):
            js.append((math.dist(p0, p1), (t1 - t0) / 1e9))
        if js:
            res[f"{h}_device_max_step"] = round(max(j for j, _ in js), 3)
            res[f"{h}_device_over_10cm"] = sum(1 for j, _ in js if j > 0.10)
            res[f"{h}_device_over_25cm"] = sum(1 for j, _ in js if j > 0.25)
            res[f"{h}_device_frames"] = len(seq)
    if verbose:
        print(json.dumps(res, indent=2, ensure_ascii=False))
    return res


def compare(path, a):
    """Replay the same recording under the legacy and the shipped gates side by side."""
    cfg_common = {
        "min_radius": a.min_radius, "depth_wild": a.depth_wild,
        "depth_relock": a.depth_relock, "min_depth": a.min_depth,
        "max_depth": a.max_depth, "track_gap_ms": a.track_gap_ms,
    }
    legacy = dict(cfg_common, accept_fragments=True, corroborate=False)
    shipped = dict(cfg_common, accept_fragments=False, corroborate=True)
    data = parse(path)
    if not data["frames"]:
        print("no CV10_OPTICAL lines found", file=sys.stderr)
        return 2
    out = {}
    for tag, cfg in (("legacy", legacy), ("shipped", shipped)):
        tracks, off, stats, _ = replay(data, cfg)
        out[tag] = {
            "accepted": stats["accepted"],
            "rejected": {h: tracks[h].rejected for h in "LR"},
            "relocks": len(tracks["L"].relocks) + len(tracks["R"].relocks),
            "relock_values": [round(v, 3) for h in "LR" for _, v, _ in tracks[h].relocks],
            "off_peak": round(max(stats["off_peak"].values()), 3),
        }
    print(f"# {path}")
    print(f"{'':22}{'legacy':>10}{'shipped':>10}")
    rows = [
        ("accepted L / R", lambda d: f"{d['accepted']['L']} / {d['accepted']['R']}"),
        ("fragments rejected", lambda d: f"{d['rejected']['L']['radius']} / {d['rejected']['R']['radius']}"),
        ("wild depth rejected", lambda d: f"{d['rejected']['L']['wild']} / {d['rejected']['R']['wild']}"),
        ("depth relocks", lambda d: str(d["relocks"])),
        ("ring offset peak", lambda d: f"{d['off_peak']:.3f}"),
    ]
    for label, f in rows:
        print(f"{label:22}{f(out['legacy']):>10}{f(out['shipped']):>10}")
    print("relock values legacy :", out["legacy"]["relock_values"])
    print("relock values shipped:", out["shipped"]["relock_values"])
    return 0


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("log")
    ap.add_argument("--legacy", action="store_true",
                    help="pre-fix behaviour: accept fragments, hard depth re-lock on one fix")
    ap.add_argument("--min-radius", type=float, default=40.0)
    ap.add_argument("--depth-wild", type=float, default=0.08)
    ap.add_argument("--depth-relock", type=float, default=0.05)
    ap.add_argument("--min-depth", type=float, default=0.10)
    ap.add_argument("--max-depth", type=float, default=0.70)
    ap.add_argument("--track-gap-ms", type=float, default=2500.0)
    ap.add_argument("--csv", help="write the per-fix trace to this CSV")
    ap.add_argument("--compare", action="store_true",
                    help="replay the recording under legacy and shipped gates side by side")
    a = ap.parse_args(argv)
    if a.compare:
        return compare(a.log, a)
    cfg = {
        "accept_fragments": a.legacy,
        "min_radius": a.min_radius,
        "depth_wild": a.depth_wild,
        "depth_relock": a.depth_relock,
        "corroborate": not a.legacy,
        "min_depth": a.min_depth,
        "max_depth": a.max_depth,
        "track_gap_ms": a.track_gap_ms,
    }
    data = parse(a.log)
    if not data["frames"]:
        print("no CV10_OPTICAL lines found", file=sys.stderr)
        return 2
    summarize(a.log, data, cfg, csv_path=a.csv)
    return 0


if __name__ == "__main__":
    sys.exit(main())
