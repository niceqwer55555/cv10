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

Training data is synthetic: dark/indoor backgrounds + Gaussian bright spots
(2..16 LEDs, radius 2..5px at 160x120, intensity well above background). This
matches the physical signal: active LEDs are the brightest small features in
an otherwise dim grayscale frame.

Usage:
    pip install tensorflow numpy Pillow
    python3 train_blob_detector.py --out ../../vendor/cv10-models/blob_detector.tflite
"""
import argparse
import numpy as np

try:
    import tensorflow as tf
except ImportError:
    raise SystemExit("tensorflow is required: pip install tensorflow-cpu")

# Keep TF quiet.
import os
os.environ.setdefault("TF_CPP_MIN_LOG_LEVEL", "3")

IN_H, IN_W = 120, 160
OUT_H, OUT_W = 30, 40
POOL = 4  # 640x480 -> 160x120


def gaussian_blob(h, w, cy, cx, sigma):
    yy, xx = np.mgrid[0:h, 0:w]
    d2 = (yy - cy) ** 2 + (xx - cx) ** 2
    return np.exp(-d2 / (2.0 * sigma * sigma))


def synth_sample(rng):
    """Return (image[IN_H,IN_W] float32, heatmap[OUT_H,OUT_W] float32)."""
    # Background: dim room with slow illumination gradient + mild texture/noise.
    base = rng.uniform(0.05, 0.35)
    grad_y = np.linspace(0, rng.uniform(-0.12, 0.12), IN_H)[:, None]
    grad_x = np.linspace(0, rng.uniform(-0.12, 0.12), IN_W)[None, :]
    texture = rng.normal(0, 0.04, (IN_H, IN_W))
    img = base + grad_y + grad_x + texture

    # Occasional bright clutter (room lights / screen), elongated, low intensity.
    if rng.random() < 0.5:
        cy, cx = rng.integers(0, IN_H), rng.integers(0, IN_W)
        img += 0.25 * gaussian_blob(IN_H, IN_W, cy, cx, rng.uniform(6, 18))

    heat = np.zeros((OUT_H, OUT_W), np.float32)
    n_led = rng.integers(2, 17)  # kit has up to 16 LEDs
    for _ in range(int(n_led)):
        cy = rng.uniform(3, IN_H - 3)
        cx = rng.uniform(3, IN_W - 3)
        sigma = rng.uniform(1.2, 3.0)
        amp = rng.uniform(0.55, 1.0)
        img += amp * gaussian_blob(IN_H, IN_W, cy, cx, sigma)
        # Heatmap is at 1/4 scale. Use a Fixed, resolvable sigma (>=1.2 cells) so
        # the target is not a sub-pixel spike that MSE collapses to all-zero.
        hc, hcx = cy / POOL, cx / POOL
        heat = np.maximum(heat, amp * gaussian_blob(OUT_H, OUT_W, hc, hcx, rng.uniform(1.2, 2.0)))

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
    from tensorflow.keras import layers, models
    inp = layers.Input((IN_H, IN_W, 1))
    x = layers.Conv2D(12, 3, padding="same", activation="relu")(inp)
    x = layers.MaxPooling2D(2)(x)                       # 60x60
    x = layers.Conv2D(24, 3, padding="same", activation="relu")(x)
    x = layers.MaxPooling2D(2)(x)                       # 30x40 == OUT_H x OUT_W
    x = layers.Conv2D(24, 3, padding="same", activation="relu")(x)
    x = layers.Conv2D(12, 3, padding="same", activation="relu")(x)
    out = layers.Conv2D(1, 1, activation="sigmoid")(x)
    return models.Model(inp, out)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default="../../vendor/cv10-kit-sdk/blob_detector.tflite")
    ap.add_argument("--epochs", type=int, default=12)
    ap.add_argument("--samples", type=int, default=4000)
    args = ap.parse_args()

    print(f"[1/4] generating {args.samples} synthetic samples ...")
    xs, ys = make_dataset(args.samples)

    print("[2/4] building & training tiny CNN ...")
    model = build_model()

    def weighted_mse(y_true, y_pred):
        import tensorflow as tf
        # LEDs occupy <5% of cells; weight foreground 12x so the net cannot
        # cheat by predicting all-zero (which plain MSE rewards).
        w = 1.0 + 12.0 * y_true
        return tf.reduce_mean(w * tf.square(y_true - y_pred))

    model.compile(optimizer="adam", loss=weighted_mse, metrics=["mae"])
    model.fit(xs, ys, batch_size=64, epochs=args.epochs, validation_split=0.1, verbose=2)

    # Quick sanity: count peaks on a synthetic frame with a known 8-LED pattern.
    rng = np.random.default_rng(99)
    probe, _ = synth_sample(rng)
    pred = model.predict(probe[None, :, :, None], verbose=0)[0, :, :, 0]
    peaks = count_peaks(pred, threshold=0.30, min_dist=2)
    print(f"      probe heatmap max={pred.max():.3f}, peaks>=0.30: {len(peaks)}")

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


def count_peaks(heat, threshold=0.30, min_dist=2):
    """Non-max suppression: local maxima above threshold, separated by min_dist."""
    h, w = heat.shape
    cand = np.argwhere((heat >= threshold) & (heat >= np.roll(heat, 1, 0)) &
                       (heat >= np.roll(heat, -1, 0)) & (heat >= np.roll(heat, 1, 1)) &
                       (heat >= np.roll(heat, -1, 1)))
    cand = sorted([(float(heat[y, x]), int(y), int(x)) for y, x in cand], reverse=True)
    kept = []
    for v, y, x in cand:
        if all((y - ky) ** 2 + (x - kx) ** 2 >= min_dist ** 2 for _, ky, kx in kept):
            kept.append((v, y, x))
    return kept


if __name__ == "__main__":
    main()
