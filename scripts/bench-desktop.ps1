# LinPlayer Windows 桌面端渲染与滚动性能基准门禁脚本
#
# 标准（1440x900 真实 OpenGL FemtoVG GPU 管线，192 卡首页书架 + 7 剧照 3D Hero + 200 卡媒体库网格）：
#   - 滚动浏览（首页 192 卡 / 媒体库 200 卡）：render P95 <= 6.5 ms，P99 <= 9.0 ms，>16.67ms == 0，>33.33ms == 0
#   - 3D Hero 全出血连续切卡压测：render P95 <= 13.0 ms，P99 <= 15.5 ms，>33.33ms == 0
#
# 用法：
#   powershell -ExecutionPolicy Bypass -File scripts\bench-desktop.ps1
#   powershell -ExecutionPolicy Bypass -File scripts\bench-desktop.ps1 -SnapDir build\perf-snaps

param(
    [string]$SnapDir = ""
)

$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot
$AppDir = Join-Path $Root "apps\windows-slint"

Push-Location $AppDir
try {
    Write-Host "== Building linplayer-win (release) =="
    cargo build --release
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

    $env:LP_PERF_BENCH = "1"
    $env:LP_PERF_ENFORCE = "1"
    if ($SnapDir -ne "") {
        New-Item -ItemType Directory -Force -Path $SnapDir | Out-Null
        $env:LP_PERF_SNAP_DIR = (Resolve-Path $SnapDir).Path
    } else {
        Remove-Item Env:LP_PERF_SNAP_DIR -ErrorAction SilentlyContinue
    }

    Write-Host "== Running Desktop GPU Perf Benchmark =="
    # windows_subsystem = "windows" 的进程必须通过管道阻塞等待并接管 stdout
    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    $output = & (Join-Path $AppDir "target\release\linplayer-win.exe") 2>&1 | Out-String
    $code = $LASTEXITCODE
    $ErrorActionPreference = $prevEap
    Write-Host $output
    if ($code -ne 0) {
        Write-Error "Desktop GPU Perf Benchmark FAILED (exit=$code)"
        exit $code
    }
} finally {
    Remove-Item Env:LP_PERF_BENCH -ErrorAction SilentlyContinue
    Remove-Item Env:LP_PERF_ENFORCE -ErrorAction SilentlyContinue
    Remove-Item Env:LP_PERF_SNAP_DIR -ErrorAction SilentlyContinue
    Pop-Location
}
