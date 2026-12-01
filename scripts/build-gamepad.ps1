<#
.SYNOPSIS
Build the Windows gamepad receiver zip fully offline (vendored NuGet package).
Used locally and by the GitHub Actions windows job.
#>
[CmdletBinding()]
param([string]$OutDir = (Join-Path $PSScriptRoot '../build/dist'))
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
$out = (New-Item -ItemType Directory -Path $OutDir -Force).FullName
$work = Join-Path ([IO.Path]::GetTempPath()) ('cv10-gamepad-' + [Guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $work -Force | Out-Null

try {
    $stage = Join-Path $work 'stage'
    & (Join-Path $root 'tools/cv10-gamepad/build.ps1') -OutDir $stage
    $zip = Join-Path $out 'Monado-CV10-Gamepad-Windows-x64.zip'
    if (Test-Path -LiteralPath $zip) { Remove-Item -LiteralPath $zip }
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    [IO.Compression.ZipFile]::CreateFromDirectory($stage, $zip)
    $hash = (Get-FileHash -LiteralPath $zip -Algorithm SHA256).Hash.ToLowerInvariant()
    Write-Host "Created $zip"
    Write-Host "SHA256: $hash"
} finally {
    Remove-Item -Recurse -Force -LiteralPath $work -ErrorAction SilentlyContinue
}
