# SPDX-License-Identifier: GPL-3.0-or-later
# Capture a real 6DoF session from the CV10 kit: raw stereo Y8 frames, CV10 logs and
# device/calibration metadata. The result is a self-contained folder that
# verify_capture.py can check later without a human and without the phone.
#
# Usage:
#   powershell -ExecutionPolicy Bypass -File tools\cv10-capture\capture.ps1 -Seconds 40
#   powershell ... -Serial 192.168.43.50:5555 -DumpEvery 20 -OutDir captures\run1
#
# The OpenXR session must already be running (start the 3D launcher / hello_xr first).
param(
    [string]$Serial = "",
    [string]$Adb = "D:\Tools\AndroidSDK\platform-tools\adb.exe",
    [int]$Seconds = 30,
    [int]$DumpEvery = 30,
    [string]$OutDir = "",
    [string]$Package = "org.cv10.monado.out_of_process.launcher_preview"
)

$ErrorActionPreference = "Stop"
$scriptRoot = Split-Path -Parent $MyInvocation.MyCommand.Path
$repoRoot = Resolve-Path (Join-Path $scriptRoot "..\..")

if (-not (Test-Path $Adb)) {
    $cmd = Get-Command adb -ErrorAction SilentlyContinue
    if ($cmd -eq $null) { throw "adb not found; pass -Adb <path-to-adb.exe>" }
    $Adb = $cmd.Source
}
if ($OutDir -eq "") {
    $stamp = Get-Date -Format "yyyyMMdd-HHmmss"
    $OutDir = Join-Path $repoRoot "captures\$stamp"
}
if (-not [System.IO.Path]::IsPathRooted($OutDir)) {
    $OutDir = Join-Path $repoRoot $OutDir
}
$framesDir = Join-Path $OutDir "frames"
New-Item -ItemType Directory -Force -Path $framesDir | Out-Null

$serialArgs = @()
if ($Serial -ne "") { $serialArgs = @("-s", $Serial) }

function Invoke-Adb([string[]]$Arguments) {
    $all = $serialArgs + $Arguments
    $out = & $Adb @all 2>&1
    return ($out -join "`n")
}

$started = Get-Date
$serialLabel = $Serial
if ($serialLabel -eq "") { $serialLabel = "(default)" }
Write-Host "Capturing to $OutDir"
Write-Host "  serial=$serialLabel seconds=$Seconds dumpEvery=$DumpEvery"

# Frames already on the device before this run: only pull the new ones.
$preList = Invoke-Adb @("shell", "run-as", $Package, "ls", "files")
$before = @()
foreach ($line in ($preList -split "`n")) {
    $name = $line.Trim()
    if ($name -match '^cam1?_[0-9]+\.y8$') { $before += $name }
}

Invoke-Adb @("logcat", "-c") | Out-Null
Invoke-Adb @("shell", "setprop", "debug.cv10.dump_frames", "$DumpEvery") | Out-Null

try {
    Start-Sleep -Seconds $Seconds
} finally {
    Invoke-Adb @("shell", "setprop", "debug.cv10.dump_frames", "0") | Out-Null
}

$logPath = Join-Path $OutDir "logcat.txt"
$logText = Invoke-Adb @("logcat", "-d", "-v", "threadtime")
[System.IO.File]::WriteAllText($logPath, $logText, (New-Object System.Text.UTF8Encoding($false)))

$postList = Invoke-Adb @("shell", "run-as", $Package, "ls", "files")
$newFrames = @()
foreach ($line in ($postList -split "`n")) {
    $name = $line.Trim()
    if ($name -match '^cam1?_[0-9]+\.y8$' -and $before -notcontains $name) { $newFrames += $name }
}

$frameNumbers = @{}
foreach ($name in $newFrames) {
    if ($name -match '^cam1?_([0-9]+)\.y8$') { $frameNumbers[$Matches[1]] = $true }
}
$pulled = @()
foreach ($n in $frameNumbers.Keys) {
    foreach ($name in @("cam_$n.y8", "cam1_$n.y8")) {
        if ($newFrames -contains $name) {
            $dest = Join-Path $framesDir $name
            $redirect = "`"$Adb`" $($serialArgs -join ' ') exec-out run-as $Package cat files/$name > `"$dest`""
            cmd /c $redirect | Out-Null
            if ((Test-Path $dest) -and ((Get-Item $dest).Length -eq 307200)) {
                $pulled += $name
            } else {
                Write-Warning "frame $name has unexpected size"
            }
        }
    }
}

$model = (Invoke-Adb @("shell", "getprop", "ro.product.model")).Trim()
$release = (Invoke-Adb @("shell", "getprop", "ro.build.version.release")).Trim()
$sdk = (Invoke-Adb @("shell", "getprop", "ro.build.version.sdk")).Trim()
$packageDump = Invoke-Adb @("shell", "dumpsys", "package", $Package)
$versionName = ""
if ($packageDump -match 'versionName=([^\s]+)') { $versionName = $Matches[1] }
$versionCode = ""
if ($packageDump -match 'versionCode=([0-9]+)') { $versionCode = $Matches[1] }
$serialNo = (Invoke-Adb @("get-serialno")).Trim()

$calibration = @()
foreach ($line in ($logText -split "`n")) {
    if ($line -match 'CV10_CALIB') { $calibration += $line }
}
if ($calibration.Count -gt 0) {
    [System.IO.File]::WriteAllText((Join-Path $OutDir "calibration.txt"),
        ($calibration -join "`n"), (New-Object System.Text.UTF8Encoding($false)))
}

$manifest = [ordered]@{
    started_utc   = $started.ToUniversalTime().ToString("o")
    finished_utc  = (Get-Date).ToUniversalTime().ToString("o")
    serial        = $serialNo
    adb_target    = $Serial
    package       = $Package
    version_name  = $versionName
    version_code  = $versionCode
    model         = $model
    android       = $release
    sdk           = $sdk
    seconds       = $Seconds
    dump_every    = $DumpEvery
    frames        = $pulled
    log_bytes     = (Get-Item $logPath).Length
    calibration   = $calibration
}
$manifest | ConvertTo-Json -Depth 4 | Set-Content -Path (Join-Path $OutDir "session.json") -Encoding UTF8

Write-Host ""
Write-Host "Done: $($pulled.Count) frame files, log $((Get-Item $logPath).Length) bytes"
Write-Host "  model=$model android=$release version=$versionName ($versionCode)"
Write-Host "  session: $OutDir"
