param(
    [switch]$Build,
    [switch]$DebugBuild,
    [string]$Apk = "",
    [string]$Device = "",
    [string]$CredFile = (Join-Path $PSScriptRoot ".local\mobile-test-account.local"),
    [string]$Server = "",
    [string]$Username = "",
    [string]$Password = "",
    [switch]$CleanData,
    [switch]$NoLogin
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
$androidDir = Join-Path $root "apps\android"

function Resolve-Adb {
    $localLatest = Join-Path $root ".toolchain\platform-tools-latest\platform-tools\adb.exe"
    if (Test-Path $localLatest) { return $localLatest }
    $cmd = Get-Command adb -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    $candidates = @(
        $env:ANDROID_HOME,
        $env:ANDROID_SDK_ROOT,
        "D:\WorkProgram\_toolchain\android-sdk",
        (Join-Path $env:LOCALAPPDATA "Android\Sdk")
    ) | Where-Object { $_ -and (Test-Path $_) }
    foreach ($sdk in $candidates) {
        $p = Join-Path $sdk "platform-tools\adb.exe"
        if (Test-Path $p) { return $p }
    }
    throw "adb.exe not found. Set ANDROID_HOME or add platform-tools to PATH."
}

function Read-CredFile([string]$path) {
    if (-not (Test-Path $path)) { return $null }
    $lines = Get-Content -Path $path -Encoding UTF8 |
        ForEach-Object { $_.Trim() } |
        Where-Object { $_ -and -not $_.StartsWith("#") }
    if ($lines.Count -lt 3) { return $null }
    return @{
        Server   = $lines[0]
        Username = $lines[1]
        Password = $lines[2]
    }
}

$pkg = if ($DebugBuild) { "xyz.linplayer.app.debug" } else { "xyz.linplayer.app" }
$activity = "$pkg/xyz.linplayer.app.MobileActivity"

if (-not $Apk) {
    $Apk = if ($DebugBuild) {
        Join-Path $androidDir "mobile\build\outputs\apk\debug\mobile-arm64-v8a-debug.apk"
    } else {
        Join-Path $androidDir "mobile\build\outputs\apk\release\mobile-arm64-v8a-release.apk"
    }
}

if ($Build) {
    $task = if ($DebugBuild) { ":mobile:assembleDebug" } else { ":mobile:assembleRelease" }
    Write-Host "Building $task ..."
    Push-Location $androidDir
    try {
        & .\gradlew.bat $task
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    } finally {
        Pop-Location
    }
}

if (-not (Test-Path $Apk)) {
    throw "APK not found: $Apk (pass -Build to build it first)"
}

$adb = Resolve-Adb
$devLines = & $adb devices | Select-Object -Skip 1 | ForEach-Object { $_.Trim() } | Where-Object { $_ }

$readyDevices = @()
$unauthDevices = @()
foreach ($ln in $devLines) {
    if ($ln -match "^(\S+)\s+device$") { $readyDevices += $matches[1] }
    elseif ($ln -match "^(\S+)\s+unauthorized$") { $unauthDevices += $matches[1] }
}

if ($readyDevices.Count -eq 0) {
    if ($unauthDevices.Count -gt 0) {
        throw "ADB device unauthorized ($($unauthDevices -join ', ')). Please allow USB debugging on the phone."
    }
    throw "No authorized Android device found via ADB. Connect USB and enable Developer Options -> USB Debugging."
}

$serial = if ($Device) { $Device } else { $readyDevices[0] }
$adbArgs = @("-s", $serial)
Write-Host "Target device: $serial"

if ($CleanData) {
    Write-Host "Cleaning previous install/data ($pkg)..."
    & $adb @adbArgs uninstall $pkg 2>$null | Out-Null
}

Write-Host "Installing $(Split-Path -Leaf $Apk) ..."
& $adb @adbArgs install -r -d $Apk
if ($LASTEXITCODE -ne 0) {
    throw "adb install failed (if signature mismatch with an older build, re-run with -CleanData)."
}

if (-not $NoLogin) {
    if (-not ($Server -and $Username -and $Password)) {
        $cred = Read-CredFile $CredFile
        if (-not $cred) {
            foreach ($fallback in @(
                (Join-Path $PSScriptRoot ".local\dev-test-account.local"),
                (Join-Path $root "mobile-test-account.local"),
                (Join-Path $root "dev-test-account.local")
            )) {
                $cred = Read-CredFile $fallback
                if ($cred) { break }
            }
        }
        if ($cred) {
            if (-not $Server) { $Server = $cred.Server }
            if (-not $Username) { $Username = $cred.Username }
            if (-not $Password) { $Password = $cred.Password }
        }
    }
}

Write-Host "Launching LinPlayer Mobile ($pkg)..."
& $adb @adbArgs shell am force-stop $pkg | Out-Null

if (-not $NoLogin -and $Server -and $Username -and $Password) {
    Write-Host "Passing local test account login intent (lp_login)..."
    $escaped = "$Server|$Username|$Password".Replace("'", "'`"'`"'")
    & $adb @adbArgs shell "am start -n '$activity' --es lp_login '$escaped'"
} else {
    & $adb @adbArgs shell "am start -n '$activity'"
}
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
