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

## Model

- Input: `1×120×160×1` float32 — one 640×480 Y8 camera plane, downscaled 4× by a **4×4 MAX pool**
  (max preserves small bright LEDs; average would erase them), normalized to `[0,1]`.
- Output: `1×30×40×1` float32 — Gaussian heatmap; the Java side runs 3×3 non-max suppression
  above a threshold to get blob centers.
- Size: ~27 KB, fp16 weights, runs on CPU / NNAPI / DSP delegates.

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
