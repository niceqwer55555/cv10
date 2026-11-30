#!/usr/bin/env bash
# Rebuild ALVR 20.14.1 with the OpenXR Broker package-visibility fix.
# Usage: copy alvr.client.stable base.apk to ./alvr-original.apk, then run.
set -euo pipefail

export JAVA_HOME="${JAVA_HOME:-D:/Tools/AndroidSDK/jdk17tmp/jdk}"
export PATH="$JAVA_HOME/bin:$PATH"
BT="${BT:-D:/Tools/AndroidSDK/build-tools/34.0.0}"
APKTOOL="${APKTOOL:-D:/Personal/Documents/huawei_vr_compat_main/tools/apktool_2.10.0.jar}"
KS="${KS:-D:/Personal/Documents/huawei_vr_compat_main/signing/hvr-compat-debug.jks}"
KSPASS="${KSPASS:-android}"
SRC="${1:-alvr-original.apk}"

java -jar "$APKTOOL" d "$SRC" -o decoded -f

python - <<'PY'
import re
p = 'decoded/AndroidManifest.xml'
s = open(p, encoding='utf-8').read()
m = re.search(r'<queries>.*?</queries>', s, re.S)
assert m, 'no <queries> block'
block = m.group(0)
add = '''<package android:name="org.khronos.openxr.runtime_broker"/>
    <package android:name="org.khronos.openxr.system_runtime_broker"/>
    <package android:name="org.cv10.monado.out_of_process.launcher_preview"/>
    <package android:name="org.freedesktop.monado.openxr_runtime.out_of_process"/>
'''
if 'org.khronos.openxr.runtime_broker' not in block:
    new = block.replace('<queries>', '<queries>\n    ' + add, 1)
    s = s[:m.start()] + new + s[m.end():]
    open(p, 'w', encoding='utf-8').write(s)
    print('patched <queries>')
else:
    print('already patched')
PY

java -jar "$APKTOOL" b decoded -o fixed-unsigned.apk
"$BT/zipalign.exe" -f -p 4 fixed-unsigned.apk fixed-aligned.apk
java -jar "$BT/lib/apksigner.jar" sign \
  --ks "$KS" --ks-pass "pass:$KSPASS" --key-pass "pass:$KSPASS" \
  --out alvr-fixed.apk fixed-aligned.apk
java -jar "$BT/lib/apksigner.jar" verify --print-certs alvr-fixed.apk | head -4
echo "Built alvr-fixed.apk"

# Install (signature changed, so uninstall first):
# adb shell pm uninstall alvr.client.stable
# adb install -t alvr-fixed.apk
