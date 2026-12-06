# SPDX-License-Identifier: GPL-3.0-or-later
# Unattended auto-tune loop for the CV10 6DoF hand pipeline.
#
# Each round: capture a real session, estimate the ring radius / depth-filter
# settings with autotune.py, push them to the running service with setprop, then
# capture again and verify that drift and size-change stay inside bounds.
#
# The controllers must be in the locator's view while this runs. For a
# no-drift/no-growth check, keep them resting still during the final capture.
#
# Usage:
#   powershell -ExecutionPolicy Bypass -File tools\cv10-capture\tune-loop.ps1 `
#     -Serial 192.168.43.50:5555 -Iterations 3 -Seconds 20
param(
    [string]$Serial = "",
    [string]$Adb = "D:\Tools\AndroidSDK\platform-tools\adb.exe",
    [int]$Iterations = 3,
    [int]$Seconds = 20,
    [string]$Python = "",
    [double]$TargetDepth = 0.30
)

$ErrorActionPreference = "Stop"
$scriptRoot = Split-Path -Parent $MyInvocation.MyCommand.Path
$repoRoot = Resolve-Path (Join-Path $scriptRoot "..\..")
if ($Python -eq "") {
    $candidate = "D:\Tools\python\3.12\python.exe"
    if (Test-Path $candidate) { $Python = $candidate } else { $Python = "python" }
}

for ($i = 1; $i -le $Iterations; $i++) {
    $dir = Join-Path $repoRoot ("captures\autotune-{0:D2}" -f $i)
    Write-Host "=== round $i / $Iterations : capture $dir ==="
    & powershell -ExecutionPolicy Bypass -File (Join-Path $scriptRoot "capture.ps1") `
        -Serial $Serial -Adb $Adb -Seconds $Seconds -OutDir $dir
    if ($LASTEXITCODE -ne 0) { throw "capture failed" }

    & $Python (Join-Path $scriptRoot "autotune.py") $dir --target-depth $TargetDepth `
        --apply --serial $Serial --adb $Adb
    if ($LASTEXITCODE -ne 0) { throw "autotune failed" }
}

$finalDir = Join-Path $repoRoot "captures\autotune-final"
Write-Host "=== final capture with the tuned parameters: $finalDir ==="
& powershell -ExecutionPolicy Bypass -File (Join-Path $scriptRoot "capture.ps1") `
    -Serial $Serial -Adb $Adb -Seconds $Seconds -OutDir $finalDir
if ($LASTEXITCODE -ne 0) { throw "final capture failed" }

& $Python (Join-Path $scriptRoot "verify_capture.py") $finalDir --require-both
exit $LASTEXITCODE
