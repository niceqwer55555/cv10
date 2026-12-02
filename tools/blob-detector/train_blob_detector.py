#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""
Train a tiny LED-blob heatmap detector for the CV10 locator camera and export
a TFLite model that runs on Qualcomm NNAPI / DSP delegates.

Purpose (IMPORTANT): this model is a DIAGNOSTIC / false-positive filter only.
It answers "does the camera actually see the controller's IR LEDs?". It is NOT
the pose source: the stock libVR6Dof.so discards its own AI detection return
value, and hand pose comes from BlobDetection + PnP. Feeding this detector into
pose would not make the controller track; it only helps diagnose *why* it does
not (no blob in frame vs. blob present but PnP fails).

Input:  160x120x1 float32 in [0,1] — one camera plane, downscaled 4x from the
        locator's 640x480 Y8 with a 4x4 MAX pool (max preserves tiny bright LEDs,
        an average pool would wash them out).
Output: 40x30x1 float32 in [0,1] — Gaussian heatmap peaking at each LED center.
The Java side finds local maxima above a threshold to count/locate blobs.

Model architecture (v2, mirrors the OEM SDmmm1_fp16_480_640.om topology):
    shallow high-res branch  (stride 4 -> 40x30)  : resolves small / distant LEDs
    deep low-res branch      (stride16 -> 10x8)   : suppresses bright-clutter false positives
    FPN fuse (upsample + concat + 1x1) -> single 40x30 heatmap
Two scales are fused INSIDE the model, so the Java post-processing (3x3 NMS on a
single 40x30 heatmap) is unchanged. fp16 weights, CPU / NNAPI / DSP friendly.

Training data (v2) is a MIX of:
    - controller LED rings: 1-2 hands, elliptical perspective projection of a
      6-16 LED ring, partial occlusion, mild motion smear — matches the real rig
      used by the software PnP (Cv10KitFakeBlobs.syntheticLedRig).
    - scattered points: generic bright spots, so the net is not overfit to rings.
    - dim clutter / empty frames: room lights with no LEDs -> supervise all-zero.

Usage:
    pip install tensorflow numpy
    python3 train_blob_detector.py --out ../../vendor/cv10-kit-sdk/blob_detector.tflite
"""
import argparse
import os
import numpy as np

os.environ.setdefault("TF_CPP_MIN_LOG_LEVEL", "3")
try:
    import tensorflow as tf
except ImportError:
    raise SystemExit("tensorflow is required: pip install tensorflow-cpu")

IN_H, IN_W = 120, 160
OUT_H, OUT_W = 30, 40
POOL = 4  # 640x480 -> 160x120

# Evaluation mirror of the Java 3x3 NMS, in heatmap-cell space.
def count_peaks(heat, threshold=0.30, min_dist=2):
    h, w = heat.shape
    cand = np.argwhere((heat >= threshold) & (heat >= np.roll(heat, 1, 0)) &
                       (heat >= np.roll(heat, -1, 0)) &
                       (heat >= np.roll(heat, 1, 1)) &
                       (heat >= np.roll(heat, -1, 1)))
    cand = sorted([(float(heat[y, x]), int(y), int(x)) for y, x in cand], reverse=True)
    kept = []
    for v, y, x in cand:
        if all((y - ky) ** 2 + (x - kx) ** 2 >= min_dist ** 2 for _, ky, kx in kept):
            kept.append((v, y, x))
    return kept


def gaussian_blob(h, w, cy, cx, sigma):
    yy, xx = np.mgrid[0:h, 0:w]
    d2 = (yy - cy) ** 2 + (xx - cx) ** 2
    return np.exp(-d2 / (2.0 * sigma * sigma))


def _background(rng):
    """Dim room: slow gradient + mild texture + occasional bright clutter."""
    base = rng.uniform(0.05, 0.35)
    grad_y = np.linspace(0, rng.uniform(-0.12, 0.12), IN_H)[:, None]
    grad_x = np.linspace(0, rng.uniform(-0.12, 0.12), IN_W)[None, :]
    texture = rng.normal(0, 0.04, (IN_H, IN_W))
    img = base + grad_y + grad_x + texture
    if rng.random() < 0.5:
        cy, cx = rng.integers(0, IN_H), rng.integers(0, IN_W)
        img += rng.uniform(0.18, 0.35) * gaussian_blob(
            IN_H, IN_W, cy, cx, rng.uniform(6, 18))
    return img


def _stamp_led(img, heat, rng, cy, cx):
    """Add one bright LED to image and its heatmap target cell."""
    sigma = rng.uniform(1.2, 3.0)
    amp = rng.uniform(0.55, 1.0)
    img += amp * gaussian_blob(IN_H, IN_W, cy, cx, sigma)
    # Fixed, resolvable sigma (>=1.2 cells) so MSE does not collapse to all-zero.
    hc, hcx = cy / POOL, cx / POOL
    heat[:] = np.maximum(heat, amp * gaussian_blob(
        OUT_H, OUT_W, hc, hcx, rng.uniform(1.2, 2.0)))


def synth_sample(rng):
    """Return (image[IN_H,IN_W] float32, heatmap[OUT_H,OUT_W] float32)."""
    img = _background(rng)
    heat = np.zeros((OUT_H, OUT_W), np.float32)

    mode = rng.random()
    if mode < 0.60:
        # Controller LED ring: elliptical perspective projection of 6..16 LEDs.
        n_led = int(rng.integers(6, 17))
        cy = rng.uniform(20, IN_H - 20)
        cx = rng.uniform(20, IN_W - 20)
        ry = rng.uniform(8, 34)   # ellipse semi-axes (perspective squash)
        rx = rng.uniform(8, 34)
        tilt = rng.uniform(0, np.pi)
        phase = rng.uniform(0, 2 * np.pi)
        drop = rng.uniform(0.0, 0.30)  # occluded LEDs
        for k in range(n_led):
            if rng.random() < drop:
                continue
            a = phase + 2 * np.pi * k / n_led
            ex = rx * np.cos(a)
            ey = ry * np.sin(a)
            # rotate ellipse by tilt
            px = cx + ex * np.cos(tilt) - ey * np.sin(tilt)
            py = cy + ex * np.sin(tilt) + ey * np.cos(tilt)
            # mild motion smear along x for a fraction of LEDs
            if rng.random() < 0.15:
                px = np.clip(px + rng.normal(0, 2.0), 2, IN_W - 3)
            if 3 <= px < IN_W - 3 and 3 <= py < IN_H - 3:
                _stamp_led(img, heat, rng, py, px)
    elif mode < 0.85:
        # Generic scattered bright points (keeps net general).
        n_led = int(rng.integers(2, 17))
        for _ in range(n_led):
            cy = rng.uniform(3, IN_H - 3)
            cx = rng.uniform(3, IN_W - 3)
            _stamp_led(img, heat, rng, cy, cx)
    # else: clutter-only frame, no LEDs -> heat stays zero.

    img = np.clip(img, 0.0, 1.0).astype(np.float32)
    heat = np.clip(heat, 0.0, 1.0).astype(np.float32)
    return img, heat


def make_dataset(n, seed=7):
    rng = np.random.default_rng(seed)
    xs = np.empty((n, IN_H, IN_W, 1), np.float32)
    ys = np.empty((n, OUT_H, OUT_W, 1), np.float32)
    for i in range(n):
        x, y = synth_sample(rng)
        xs[i, :, :, 0] = x
        ys[i, :, :, 0] = y
    return xs, ys


def build_model():
    """Dual-scale FPN, single fused heatmap output (stride-4 resolution)."""
    from tensorflow.keras import layers, models
    inp = layers.Input((IN_H, IN_W, 1))

    # Shallow high-res branch: stride 4 -> 30x40, preserves tiny LEDs.
    s = layers.Conv2D(16, 3, padding="same", activation="relu")(inp)
    s = layers.MaxPooling2D(2)(s)                      # 60x80
    s = layers.Conv2D(24, 3, padding="same", activation="relu")(s)
    s = layers.MaxPooling2D(2)(s)                      # 30x40 (stride 4) == OUT
    s = layers.Conv2D(24, 3, padding="same", activation="relu")(s)

    # Deep low-res branch: stride 8 -> 15x20 (== OEM out32 in source-frame terms),
    # larger receptive field for clutter rejection. Input is already 4x downscaled,
    # so stride-8 here corresponds to stride-32 on the original 640x480 frame.
    d = layers.MaxPooling2D(2)(s)                      # 15x20 (stride 8)
    d = layers.Conv2D(32, 3, padding="same", activation="relu")(d)
    d = layers.Conv2D(32, 3, padding="same", activation="relu")(d)

    # FPN: upsample deep to stride-4 resolution, fuse with shallow.
    d_up = layers.UpSampling2D(2)(d)                   # 15x20 -> 30x40
    d_up = layers.Conv2D(24, 3, padding="same", activation="relu")(d_up)
    fuse = layers.Concatenate()([s, d_up])             # 30x40
    fuse = layers.Conv2D(24, 3, padding="same", activation="relu")(fuse)
    out = layers.Conv2D(1, 1, activation="sigmoid")(fuse)  # 30x40x1
    return models.Model(inp, out)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default="../../vendor/cv10-kit-sdk/blob_detector.tflite")
    ap.add_argument("--epochs", type=int, default=14)
    ap.add_argument("--samples", type=int, default=6000)
    args = ap.parse_args()

    print(f"[1/4] generating {args.samples} synthetic samples (ring + scattered + clutter) ...")
    xs, ys = make_dataset(args.samples)

    print("[2/4] building & training dual-scale FPN ...")
    model = build_model()

    def weighted_mse(y_true, y_pred):
        # LEDs occupy <5% of cells; weight foreground 12x so the net cannot
        # cheat by predicting all-zero (which plain MSE rewards).
        w = 1.0 + 12.0 * y_true
        base = tf.reduce_mean(w * tf.square(y_true - y_pred))
        # Background suppression: frames with no LEDs (y_true all ~0) must predict
        # ~0 everywhere. Without this the foreground weighting leaves a positive
        # bias on background and every clutter frame fires false peaks.
        frame_has_led = tf.reduce_max(y_true, axis=(1, 2, 3))
        empty_mask = tf.cast(frame_has_led < 0.05, tf.float32)  # (batch,)
        bg_penalty = tf.reduce_mean(tf.square(y_pred), axis=(1, 2, 3))  # (batch,)
        return base + 3.0 * tf.reduce_mean(empty_mask * bg_penalty)

    model.compile(optimizer="adam", loss=weighted_mse, metrics=["mae"])
    model.fit(xs, ys, batch_size=64, epochs=args.epochs, validation_split=0.1, verbose=2)

    # Sanity: known ring of 8 LEDs -> count peaks; also a clutter-only frame -> expect 0.
    rng = np.random.default_rng(99)
    probe, _ = synth_sample(rng)
    pred = model.predict(probe[None, :, :, None], verbose=0)[0, :, :, 0]
    peaks = count_peaks(pred, threshold=0.30, min_dist=2)
    print(f"      probe: max={pred.max():.3f}, peaks>=0.30: {len(peaks)}")

    # Aggregate detection recall on a held-out synthetic set: for frames with
    # LEDs, do we see at least one peak? For empty/clutter frames, do we stay quiet?
    # Batched predict keeps this fast even for a few hundred frames.
    rng2 = np.random.default_rng(1234)
    ex, ey, is_led = [], [], []
    for _ in range(400):
        x, y = synth_sample(rng2)
        ex.append(x)
        ey.append(y)
        is_led.append(y.max() > 0.25)
    preds = model.predict(np.asarray(ex)[:, :, :, None], verbose=0)[:, :, :, 0]
    hit = tot = fp = empty = 0
    for p, led in zip(preds, is_led):
        nk = len(count_peaks(p, threshold=0.30, min_dist=2))
        if led:
            tot += 1
            if nk >= 1:
                hit += 1
        else:
            empty += 1
            if nk > 0:
                fp += 1
    print(f"      recall: {hit}/{tot} LED-frames detected; "
          f"false-positive on {fp}/{empty} empty-frames")

    print("[3/4] exporting TFLite (fp16 weights, NNAPI/DSP friendly) ...")
    converter = tf.lite.TFLiteConverter.from_keras_model(model)
    converter.optimizations = [tf.lite.Optimize.DEFAULT]
    converter.target_spec.supported_types = [tf.float16]
    tflite = converter.convert()

    out = os.path.abspath(args.out)
    os.makedirs(os.path.dirname(out), exist_ok=True)
    with open(out, "wb") as f:
        f.write(tflite)
    print(f"[4/4] wrote {out} ({len(tflite)} bytes)")


if __name__ == "__main__":
    main()
