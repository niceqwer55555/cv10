#!/usr/bin/env python3
# SPDX-License-Identifier: BSL-1.0
"""Extract the bundled CV10 kit assets and interaction models from an upstream
release APK, so the full build can be reproduced from source.

The 6DoF kit libraries under assets/cv10-kit-sdk/ and the controller GLBs are
not in the public source tree. They are embedded in the published full APK
(the GLBs live inside libopenxr_monado.so). This script recovers them verbatim
into vendor/ so the build can consume them via -Pcv10KitSdkAssets and
-Pcv10KitControllerModelDir / -Pcv10ControllerModel.

Usage:
    python3 tools/extract-assets/extract_from_release.py <full.apk> [repo_root]
"""
import hashlib
import json
import struct
import sys
import zipfile
from pathlib import Path

KIT_PREFIX = "assets/cv10-kit-sdk/"
LIB = "lib/arm64-v8a/libopenxr_monado.so"


def sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def main() -> None:
    if len(sys.argv) < 2:
        raise SystemExit("Usage: extract_from_release.py <full.apk> [repo_root]")
    apk = Path(sys.argv[1]).resolve()
    root = Path(sys.argv[2]).resolve() if len(sys.argv) > 2 else Path(__file__).resolve().parents[2]

    kit_out = root / "vendor" / "cv10-kit-sdk"
    model_out = root / "vendor" / "cv10-models"
    kit_out.mkdir(parents=True, exist_ok=True)
    model_out.mkdir(parents=True, exist_ok=True)

    with zipfile.ZipFile(apk) as z:
        # 1) Original 6DoF kit libraries/models.
        for name in z.namelist():
            if name.startswith(KIT_PREFIX):
                data = z.read(name)
                target = kit_out / name[len(KIT_PREFIX):]
                target.write_bytes(data)
                print(f"kit asset  {target.name:40s} {len(data):9d}  sha256={sha256(data)[:16]}")

        # 2) GLBs embedded in libopenxr_monado.so (emitted by embed_cv10_model.py).
        lib = z.read(LIB)
        glbs = []
        pos = 0
        while len(glbs) < 4:
            start = lib.find(b"glTF", pos)
            if start < 0:
                break
            length = struct.unpack_from("<I", lib, start + 8)[0]
            blob = lib[start:start + length]
            json_len = struct.unpack_from("<I", blob, 12)[0]
            doc = json.loads(blob[20:20 + json_len].decode("utf-8", "ignore"))
            node_name = (doc.get("nodes") or [{}])[0].get("name", "")
            glbs.append((node_name, blob))
            pos = start + length

        by_name = {}
        for name, blob in glbs:
            if "left controller" in name:
                by_name["cv10_kit_left.glb"] = blob
            elif "right controller" in name:
                by_name["cv10_kit_right.glb"] = blob
            elif name == "CF20":
                by_name["cf20.glb"] = blob
            elif "Monado CV10" in (blob[20:20 + 256].decode("utf-8", "ignore")):
                by_name["phone.glb"] = blob

        expected = {"cv10_kit_left.glb", "cv10_kit_right.glb", "cf20.glb", "phone.glb"}
        missing = expected - set(by_name)
        if missing:
            raise SystemExit(f"Could not recover models: {sorted(missing)}")

        for name in sorted(expected):
            data = by_name[name]
            target = model_out / name
            target.write_bytes(data)
            print(f"model      {name:40s} {len(data):9d}  sha256={sha256(data)[:16]}")

    print("\nRecovered into vendor/. Verify with tools/extract-assets/SHA256SUMS.vendor")


if __name__ == "__main__":
    main()
