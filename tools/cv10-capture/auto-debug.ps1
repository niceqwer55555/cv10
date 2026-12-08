# SPDX-License-Identifier: GPL-3.0-or-later
# One-command unattended debug pass for CV10 hand tracking.
#
#   1. connects ADB and makes sure the OpenXR tracking worker is alive
#      (starts hello_xr automatically when no session is running);
#   2. records a log-only capture under captures\auto-<stamp>;
#   3. runs drift_check.py to turn the log into pass/fail drift metrics;
#   4. with -Apply, scans runtime tunables, keeps the best-scoring combination.
#
# Usage:
#   powershell -ExecutionPolicy Bypass -File tools\cv10-capture\auto-debug.ps1
#   powershell ... -Serial 192.168.43.50:5555 -Seconds 30
#   powershell ... -Apply
#
# Leave both controllers resting in front of the locator during the capture:
# the point of the run is to prove that a still controller does not drift.
param(
    [string]$Serial = "",
    [string]$Adb = "",
    [string]$Python = "",
    [int]$Seconds = 20,
    [string]$OutDir = "",
    [switch]$Apply,
    [string]$HelloXr = "org.khronos.openxr.hello_xr.opengles/android.app.NativeActivity",
    [string]$Package = "org.cv10.monado.out_of_process.launcher_preview"
)

$ErrorActionPreference = "Stop"
$scriptRoot = Split-Path -Parent $MyInvocation.MyCommand.Path
$repoRoot = Resolve-Path (Join-Path $scriptRoot "..\..")

function Find-Tool([string]$explicit, [string[]]$candidates, [string]$name) {
    if ($explicit -ne "" -and (Test-Path $explicit)) { return $explicit }
    foreach ($p in $candidates) { if (Test-Path $p) { return $p } }
    $cmd = Get-Command $name -ErrorAction SilentlyContinue
    if ($cmd -ne $null) { return $cmd.Source }
    throw "$name not found; pass its full path as a parameter"
}

$Adb = Find-Tool $Adb @(
    "F:\Tools\AndroidSDK\platform-tools\adb.exe",
    "D:\Tools\AndroidSDK\platform-tools\adb.exe"
) "adb"
$Python = Find-Tool $Python @(
    "D:\Tools\python\3.12\python.exe",
    "F:\Tools\python\3.12\python.exe"
) "python"

if ($OutDir -eq "") {
    $stamp = Get-Date -Format "yyyyMMdd-HHmmss"
    $OutDir = Join-Path $repoRoot "captures\auto-$stamp"
}
if (-not [System.IO.Path]::IsPathRooted($OutDir)) { $OutDir = Join-Path $repoRoot $OutDir }
New-Item -ItemType Directory -Force -Path $OutDir | Out-Null

$serialArgs = @()
if ($Serial -ne "") {
    if ($Serial -match ':\d+$') { & $Adb connect $Serial | Out-Null }
    $serialArgs = @("-s", $Serial)
}

function Invoke-Adb([string[]]$Arguments) {
    $all = $serialArgs + $Arguments
    return ((& $Adb @all 2>&1) -join "`n")
}

$model = (Invoke-Adb @("shell", "getprop", "ro.product.model")).Trim()
Write-Host "CV10 auto-debug: $model  ($Seconds s per round)"
Write-Host "  output: $OutDir"

function Test-Worker {
    # A fresh CV10_HAND_POSE line within the last ~3 s means the worker is alive.
    Invoke-Adb @("logcat", "-c") | Out-Null
    Start-Sleep -Seconds 3
    $recent = Invoke-Adb @("logcat", "-d", "-s", "CV10_HAND_POSE")
    return ($recent -match "CV10_HAND_POSE")
}

function Capture-Log([string]$dir) {
    New-Item -ItemType Directory -Force -Path $dir | Out-Null
    # High-rate diagnostic poses while capturing; drift_check.py needs enough samples to
    # tell a resting controller from a drifting one.
    Invoke-Adb @("shell", "setprop", "debug.cv10.pose_log_ms", "100") | Out-Null
    Invoke-Adb @("logcat", "-c") | Out-Null
    Start-Sleep -Seconds $Seconds
    $text = Invoke-Adb @("logcat", "-d", "-v", "threadtime")
    Invoke-Adb @("shell", "setprop", "debug.cv10.pose_log_ms", "2000") | Out-Null
    [System.IO.File]::WriteAllText((Join-Path $dir "logcat.txt"), $text,
        (New-Object System.Text.UTF8Encoding($false)))
    $packageDump = Invoke-Adb @("shell", "dumpsys", "package", $Package)
    $versionName = ""
    if ($packageDump -match 'versionName=([^\s]+)') { $versionName = $Matches[1] }
    $manifest = [ordered]@{
        started_utc  = (Get-Date).ToUniversalTime().ToString("o")
        serial       = $Serial
        package      = $Package
        version_name = $versionName
        model        = $model
        seconds      = $Seconds
    }
    $manifest | ConvertTo-Json -Depth 3 | Set-Content -Path (Join-Path $dir "session.json") -Encoding UTF8
}

function Invoke-Drift([string]$dir) {
    & $Python (Join-Path $scriptRoot "drift_check.py") $dir | Out-Host
    $code = $LASTEXITCODE
    $json = Join-Path $dir "drift.json"
    $score = [double]::MaxValue
    if (Test-Path $json) {
        $score = [double](Get-Content $json -Raw | ConvertFrom-Json).score
    }
    return @{ Code = $code; Score = $score }
}

if (-not (Test-Worker)) {
    Write-Host "  no live tracking worker; starting hello_xr session"
    Invoke-Adb @("shell", "am", "start", "-n", $HelloXr) | Out-Null
    Start-Sleep -Seconds 10
    if (-not (Test-Worker)) {
        Write-Host "FAIL: tracking worker did not start after hello_xr" -ForegroundColor Red
        exit 1
    }
}

if (-not $Apply) {
    Write-Host "  capturing (keep both controllers still)..."
    Capture-Log $OutDir
    $result = Invoke-Drift $OutDir
    if ($result.Code -ne 0) { exit $result.Code }
    exit 0
}

# --- tunable scan ---------------------------------------------------------
# ring_radius / depth_window / track_gap_ms decide depth and re-acquisition, not hand
# ownership. The scan still finds the combination with the least drift score.
$best = @{ Score = [double]::MaxValue; Radius = ""; Window = ""; Gap = ""; Dir = "" }
$round = 0
foreach ($radius in @("0.087", "0.0932")) {
    foreach ($window in @("5", "3")) {
        foreach ($gap in @("300", "200")) {
            $round++
            Invoke-Adb @("shell", "setprop", "debug.cv10.ring_radius", $radius) | Out-Null
            Invoke-Adb @("shell", "setprop", "debug.cv10.depth_window", $window) | Out-Null
            Invoke-Adb @("shell", "setprop", "debug.cv10.track_gap_ms", $gap) | Out-Null
            Start-Sleep -Seconds 2
            $dir = Join-Path $OutDir ("round-{0:d2}-r{1}-w{2}-g{3}" -f $round, $radius, $window, $gap)
            Write-Host "  round $round`: ring_radius=$radius depth_window=$window track_gap=$gap"
            Capture-Log $dir
            $result = Invoke-Drift $dir
            if ($result.Score -lt $best.Score) {
                $best = @{ Score = $result.Score; Radius = $radius; Window = $window; Gap = $gap; Dir = $dir }
            }
        }
    }
}
Write-Host ("  best: score={0:N1} ring_radius={1} depth_window={2} track_gap_ms={3}" -f `
    $best.Score, $best.Radius, $best.Window, $best.Gap)
if ($best.Radius -ne "") {
    Invoke-Adb @("shell", "setprop", "debug.cv10.ring_radius", $best.Radius) | Out-Null
    Invoke-Adb @("shell", "setprop", "debug.cv10.depth_window", $best.Window) | Out-Null
    Invoke-Adb @("shell", "setprop", "debug.cv10.track_gap_ms", $best.Gap) | Out-Null
}
$last = Invoke-Drift $best.Dir
if ($last.Code -ne 0) { exit $last.Code }
exit 0
