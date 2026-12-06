# SPDX-License-Identifier: GPL-3.0-or-later
# Build and run the synthetic-blob optical self-test on the JVM (no phone).
# Recompiles the changed Cv10KitTrackingService.java against the Gradle app classes, then
# runs OpticalAssignmentSelfTest with an android.util.Log stub (so Log.i does not throw).
param(
    [string]$AndroidJar = "D:\Tools\AndroidSDK\platforms\android-30\android.jar",
    [string]$JavaHome = ""
)

$ErrorActionPreference = "Stop"
$repo = Resolve-Path (Join-Path $PSScriptRoot "..\..")
$src = Join-Path $repo "src\xrt\targets\openxr_android\src\main\java\org\freedesktop\monado\openxr_runtime"
$classes = Join-Path $repo "src\xrt\targets\openxr_android\build\intermediates\javac\outOfProcessDebug\compileOutOfProcessDebugJavaWithJavac\classes"
$work = Join-Path $repo ".workbuddy\opticaltest"
$out = Join-Path $work "out"
$stub = Join-Path $work "stubs"
$tfliteJar = Join-Path $work "tflite.jar"

if ($JavaHome -ne "") {
    $javac = Join-Path $JavaHome "bin\javac.exe"
    $java = Join-Path $JavaHome "bin\java.exe"
} else {
    $javac = "javac"
    $java = "java"
}
if (-not (Test-Path $AndroidJar)) { throw "android.jar not found: $AndroidJar" }
if (-not (Test-Path $classes)) {
    throw "App classes not built: $classes (run assembleOutOfProcessDebug first)"
}
New-Item -ItemType Directory -Force -Path $out, $stub | Out-Null

# android.util.Log stub (Log.i must print, not throw the android.jar 'Stub!' exception).
$logJava = Join-Path $stub "android\util\Log.java"
if (-not (Test-Path $logJava)) {
    New-Item -ItemType Directory -Force -Path (Split-Path $logJava) | Out-Null
    @'
package android.util;
public final class Log {
    public static int i(String tag, String message) { System.out.println("  [" + tag + "] " + message); return 0; }
    public static int w(String tag, String message) { return i(tag, message); }
    public static int w(String tag, String message, Throwable error) { return i(tag, message); }
    public static int e(String tag, String message) { return i(tag, message); }
    public static int e(String tag, String message, Throwable error) { return i(tag, message); }
    public static int d(String tag, String message) { return i(tag, message); }
}
'@ | Set-Content -Path $logJava -Encoding UTF8
}
& $javac -encoding UTF-8 -d $stub $logJava
if ($LASTEXITCODE -ne 0) { exit 1 }

# TensorFlow Lite classes (Cv10KitBlobDetector imports Interpreter).
if (-not (Test-Path $tfliteJar)) {
    $aar = Get-ChildItem -Path "$env:USERPROFILE\.gradle\caches\modules-2\files-2.1\org.tensorflow\tensorflow-lite" `
        -Filter "tensorflow-lite-*.aar" -Recurse -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($aar -eq $null) { throw "tensorflow-lite AAR not found in the Gradle cache" }
    $zip = Join-Path $work "tflite.zip"
    Copy-Item $aar.FullName $zip -Force
    Expand-Archive -Path $zip -DestinationPath (Join-Path $work "tflite-aar") -Force
    Copy-Item (Join-Path $work "tflite-aar\classes.jar") $tfliteJar -Force
}

$compileCp = "$classes;$AndroidJar;$tfliteJar;$stub"
& $javac -encoding UTF-8 -cp $compileCp -d $out `
    (Join-Path $src "Cv10KitTrackingService.java") `
    (Join-Path $PSScriptRoot "OpticalAssignmentSelfTest.java")
if ($LASTEXITCODE -ne 0) { exit 1 }

$runCp = "$out;$classes;$tfliteJar;$stub;$AndroidJar"
& $java -cp $runCp org.freedesktop.monado.openxr_runtime.OpticalAssignmentSelfTest
exit $LASTEXITCODE
