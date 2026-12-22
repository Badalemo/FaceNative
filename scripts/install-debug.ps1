param(
    [switch]$SkipRust
)

$ErrorActionPreference = "Stop"
$RepoRoot = Split-Path -Parent $PSScriptRoot
$AndroidDir = Join-Path $RepoRoot "android"

if (-not $env:JAVA_HOME -or -not (Test-Path "$env:JAVA_HOME\bin\java.exe")) {
    if (Test-Path "C:\Users\bolua\.jdks\temurin-21\bin\java.exe") {
        $env:JAVA_HOME = "C:\Users\bolua\.jdks\temurin-21"
    }
}
if (-not $env:ANDROID_HOME) {
    $env:ANDROID_HOME = Join-Path $env:LOCALAPPDATA "Android\Sdk"
}
$env:Path = "$env:JAVA_HOME\bin;$env:ANDROID_HOME\platform-tools;$env:Path"

if (-not $SkipRust) {
    & (Join-Path $PSScriptRoot "build-rust-android.ps1")
}

Push-Location $AndroidDir
try {
    $ErrorActionPreference = "Continue"
    & .\gradlew.bat testDebugUnitTest assembleDebug
    if ($LASTEXITCODE -ne 0) {
        throw "Gradle build failed with exit code $LASTEXITCODE"
    }
} finally {
    Pop-Location
}

$apk = Join-Path $AndroidDir "app\build\outputs\apk\debug\app-debug.apk"
if (-not (Test-Path $apk)) {
    throw "APK missing at $apk"
}
Write-Host "APK ready: $apk"

$adb = Join-Path $env:ANDROID_HOME "platform-tools\adb.exe"
$devices = & $adb devices | Select-String "\tdevice$"
if ($devices) {
    Write-Host "Installing onto connected device..."
    & $adb install -r $apk
    & $adb shell am start -n com.facenative.android/.MainActivity
} else {
    Write-Host "No ADB device connected. Run: `"$adb`" install -r `"$apk`""
}
