param(
    [string]$Package = "com.tapwake.app.debug",
    [string]$Serial = "adb-3286812832350600646-7mBulq._adb-tls-connect._tcp",
    [int]$Cycles = 3,
    [string]$OutputPath = (Join-Path $PSScriptRoot "scroll-benchmark.json")
)
$ErrorActionPreference = "Stop"
$PSNativeCommandUseErrorActionPreference = $false
$Adb = Get-ChildItem "$env:LOCALAPPDATA\Microsoft\WinGet\Packages" -Directory -Filter "Google.PlatformTools*" |
    ForEach-Object { Join-Path $_.FullName "platform-tools\adb.exe" } |
    Where-Object { Test-Path $_ } | Select-Object -First 1
if (-not $Adb) { throw "ADB executable not found." }

function Invoke-Adb([string[]]$AdbArgs) {
    $previousPreference = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        $result = & $script:Adb -s $script:Serial @AdbArgs 2>&1
        $exitCode = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $previousPreference
    }
    if ($exitCode -ne 0) { throw "ADB failed ($exitCode): $($result -join ' ')" }
    return $result
}
function Get-VisibleState {
    $remote = "/sdcard/tapwake_scroll_state.xml"
    $local = Join-Path $env:TEMP "tapwake_scroll_state.xml"
    Invoke-Adb @("shell", "uiautomator", "dump", $remote) | Out-Null
    Invoke-Adb @("pull", $remote, $local) | Out-Null
    [xml]$doc = Get-Content $local -Raw
    $scrollable = @($doc.SelectNodes("//node") | Where-Object { $_.GetAttribute("scrollable") -eq "true" })
    if ($scrollable.Count -eq 0) { throw "No scrollable view found in the current screen." }
    return @($doc.SelectNodes("//node") | Where-Object {
        $_.GetAttribute("text") -and $_.GetAttribute("bounds") -match '^\[(\d+),(\d+)\]\[(\d+),(\d+)\]$'
    } | ForEach-Object {
        $m = [regex]::Match($_.GetAttribute("bounds"), '^\[(\d+),(\d+)\]\[(\d+),(\d+)\]$')
        if ([int]$m.Groups[2].Value -lt 1474) { $_.GetAttribute("text") }
    })
}
$devices = Invoke-Adb @("devices")
if (-not ($devices -match [regex]::Escape($Serial))) { throw "Target phone is not connected: $Serial" }
Invoke-Adb @("shell", "am", "start", "-n", "com.tapwake.app.debug/com.tapwake.app.MainActivity") | Out-Null
Start-Sleep -Seconds 2
# Reset the list to the top before taking the visible-state baseline.
1..3 | ForEach-Object {
    Invoke-Adb @("shell", "input", "swipe", "360", "250", "360", "1420", "600") | Out-Null
    Start-Sleep -Milliseconds 250
}
$before = @(Get-VisibleState)
Invoke-Adb @("shell", "dumpsys", "gfxinfo", $Package, "reset") | Out-Null
$timer = [Diagnostics.Stopwatch]::StartNew()
for ($i = 1; $i -le $Cycles; $i++) {
    Invoke-Adb @("shell", "input", "swipe", "360", "1380", "360", "320", "700") | Out-Null
    Start-Sleep -Milliseconds 350
    Invoke-Adb @("shell", "input", "swipe", "360", "320", "360", "1380", "700") | Out-Null
    Start-Sleep -Milliseconds 350
}
# Leave the list away from the top so before/after comparison proves real motion.
Invoke-Adb @("shell", "input", "swipe", "360", "1380", "360", "320", "700") | Out-Null
Start-Sleep -Milliseconds 500
$timer.Stop()
$after = @(Get-VisibleState)
$gfx = (Invoke-Adb @("shell", "dumpsys", "gfxinfo", $Package) | Out-String)
function Metric([string]$Pattern) {
    $m = [regex]::Match($gfx, $Pattern, [Text.RegularExpressions.RegexOptions]::IgnoreCase)
    if ($m.Success) { return [int]$m.Groups[1].Value }
    return $null
}
$changed = (@($before) -join [Environment]::NewLine) -ne (@($after) -join [Environment]::NewLine)
if (-not $changed) { throw "Scroll verification failed: visible text did not change." }
$result = [ordered]@{
    package = $Package; serial = $Serial; cycles = $Cycles
    verified_scroll = $changed; visible_before = $before; visible_after = $after
    elapsed_ms = $timer.ElapsedMilliseconds
    total_frames = Metric "Total frames rendered:\s*(\d+)"
    janky_frames = Metric "Janky frames:\s*(\d+)"
    frame_deadline_missed = Metric "Frame deadline missed:\s*(\d+)"
    p50_ms = Metric "50th percentile:\s*(\d+)\s*ms"
    p90_ms = Metric "90th percentile:\s*(\d+)\s*ms"
    p95_ms = Metric "95th percentile:\s*(\d+)\s*ms"
    p99_ms = Metric "99th percentile:\s*(\d+)\s*ms"
    captured_at = (Get-Date).ToString("o")
}
$result | ConvertTo-Json -Depth 4 | Set-Content -Path $OutputPath -Encoding utf8
$result | Format-List
Write-Output "Saved benchmark: $OutputPath"
