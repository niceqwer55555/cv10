# SPDX-License-Identifier: MIT
# Copies the OEM 6DoF binaries out of the official HwPCVRAssistant installer into a folder
# next to cv10-offload-host.exe. Requires innoextract (https://constexpr.org/innoextract/).
param(
    [Parameter(Mandatory = $true)] [string] $Installer,
    [Parameter(Mandatory = $true)] [string] $OutDir,
    [string] $InnoExtract = "innoextract"
)

$ErrorActionPreference = "Stop"

if (-not (Test-Path $Installer)) { throw "installer not found: $Installer" }
if (-not (Get-Command $InnoExtract -ErrorAction SilentlyContinue)) {
    throw "innoextract not found. Install it or pass -InnoExtract <path to innoextract.exe>"
}

$scratch = Join-Path ([System.IO.Path]::GetTempPath()) ("cv10-vendor-" + [Guid]::NewGuid())
New-Item -ItemType Directory -Path $scratch | Out-Null
try {
    & $InnoExtract -s -d $scratch $Installer | Out-Null
    $bin = Join-Path $scratch "app/steamVRDriver/huaweiVR/bin/win64"
    if (-not (Test-Path $bin)) { throw "unexpected installer layout: $bin missing" }

    New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
    Copy-Item -Path (Join-Path $bin "*") -Destination $OutDir -Recurse -Force

    $exe = Join-Path $PSScriptRoot "build/cv10-offload-host.exe"
    if (Test-Path $exe) {
        Copy-Item $exe $OutDir -Force
        Write-Host "copied host executable as well"
    }
    Write-Host "OEM files copied to $OutDir"
    Write-Host "next: cv10-offload-host.exe --dir `"$OutDir`" --save-config"
}
finally {
    Remove-Item -Recurse -Force $scratch -ErrorAction SilentlyContinue
}
