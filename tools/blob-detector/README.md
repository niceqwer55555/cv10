# CV10 LED blob detector (diagnostic only)

A tiny TensorFlow Lite model + Java wrapper that answers one diagnostic question:

> **Does the locator camera actually see the controller's LEDs?**

## Critical scope note

This detector **does not** produce hand pose and is **not** fed into tracking. The stock
`libVR6Dof.so` discards its own AI detection return value, and hand pose comes from
`BlobDetection + PnP + IMU`. This model exists only to distinguish two failure modes in logcat:

| `CV10_BLOB_DETECT` says | Meaning |
|---|---|
| `blobs=0 [NO LED IN VIEW]` | Optical problem: LED not lit / not in field of view / exposure too short. Pose cannot start because there is nothing to solve. |
| `blobs=N` (with positions) but hand still grey | Downstream problem: light is visible, so the blocker is IMU / PnP / vendor-side filter, not the camera. |

## Model (v2 — dual-scale FPN)

- Input: `1×120×160×1` float32 — one 640×480 Y8 camera plane, downscaled 4× by a **4×4 MAX pool**
  (max preserves small bright LEDs; average would erase them), normalized to `[0,1]`.
- Output: `1×30×40×1` float32 — Gaussian heatmap; the Java side runs 3×3 non-max suppression
  above a threshold to get blob centers. **Tensor spec is identical to v1**, so no Java change
  was needed.
- Architecture mirrors the OEM `SDmmm1_fp16_480_640.om` (see `docs/cv10-ai-model-analysis.md`):
  a shallow stride-4 branch (30×40, resolves small/distant LEDs) plus a deep stride-8 branch
  (15×20 = OEM `out32` in source-frame terms, rejects bright-clutter false positives), fused by
  nearest-neighbor upsample + concat + 1×1 conv. The two scales are fused **inside** the model,
  so the Java post-processing stays a single-heatmap 3×3 NMS.
- Size: ~96 KB, fp16 weights, runs on CPU / NNAPI / DSP delegates.

Training data is now a mix of **controller LED rings** (elliptical perspective projection of
6–16 LEDs with occlusion + motion smear, matching the real `syntheticLedRig`), scattered points,
and empty/clutter frames (with explicit background suppression in the loss).

### Measured (synthetic validation set, 500 frames)

| Model | LED-frame recall | Empty-frame false positives | mean \|peaks−trueLed\| |
|---|---|---|---|
| v1 (27 KB, single scale) | 425/425 (100%) | 0/75 | 0.49 |
| v2 (dual-scale FPN) | 425/425 (100%) | 0/75 | 0.41 |

> Caveat: both models score near-perfect on **synthetic** frames because the signal is clean.
> The dual-scale advantage (small/distant vs. large/near LEDs, clutter rejection) can only be
> confirmed with real camera captures. This upgrade is architecture-correct, not a measured win
> on-device.

## Regenerate

```sh
pip install tensorflow-cpu numpy
python3 train_blob_detector.py --out ../../vendor/cv10-kit-sdk/blob_detector.tflite
```

Training data is synthetic (dim backgrounds + Gaussian bright spots), matching the physical
signal: active LEDs are the brightest small features in an otherwise dark grayscale frame.
The seed is fixed (7), so the exported model is reproducible for a given TF version.

After regenerating, update `vendor/SHA256SUMS.vendor` with the new sha256.

## Runtime

- `Cv10KitBlobDetector.java` loads `assets/cv10-kit-sdk/blob_detector.tflite` (bundled only in the
  full build via `-Pcv10KitSdkAssets`). If TFLite/aar or the asset is missing, it is a silent no-op.
- `Cv10KitTrackingService` samples it every 30 frames and logs `CV10_BLOB_DETECT` at most once/2s.
- Filter logcat: `adb logcat -s CV10_BLOB_DETECT`
