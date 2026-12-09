param(
    [string]$Avd = "linplayer_tv_x86",
    [string]$Apk = (Join-Path $PSScriptRoot "..\build\android\app-tv-armeabi-v7a-release.apk"),
    [switch]$ColdBoot
)

$ErrorActionPreference = "Stop"
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "D:\WorkProgram\_toolchain\android-sdk" }
$adb = Join-Path $sdk "platform-tools\adb.exe"
$emu = Join-Path $sdk "emulator\emulator.exe"

if (-not (Test-Path $Apk)) {
    throw "APK not found: $Apk"
}

$devices = & $adb devices
$hasEmu = ($devices | Select-String "emulator-\d+\s+device") -ne $null

if (-not $hasEmu) {
    $argsList = @("-avd", $Avd, "-no-audio", "-no-boot-anim")
    if ($ColdBoot) { $argsList += "-no-snapshot-load" }
    Write-Host "Starting emulator ($Avd)..."
    Start-Process -FilePath $emu -ArgumentList $argsList
    & $adb wait-for-device | Out-Null
    for ($i = 0; $i -lt 60; $i++) {
        $boot = (& $adb shell getprop sys.boot_completed 2>$null)
        if ($boot -and $boot.Trim() -eq "1") { break }
        Start-Sleep -Seconds 1
    }
    Start-Sleep -Seconds 2
}

Write-Host "Installing $Apk ..."
& $adb install -r $Apk
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

Write-Host "Launching LinPlayer TV..."
& $adb shell am force-stop xyz.linplayer.app
& $adb shell am start -n "xyz.linplayer.app/xyz.linplayer.app.tv.TvActivity"
