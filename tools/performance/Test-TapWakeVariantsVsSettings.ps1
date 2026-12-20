param(
    [string]$Serial = "adb-3286812832350600646-7mBulq._adb-tls-connect._tcp",
    [int]$Cycles = 3,
    [int]$SwipesPerLeg = 6,
    [int]$GestureMs = 200,
    [int]$PauseMs = 80
)
$ErrorActionPreference = "Stop"
$PSNativeCommandUseErrorActionPreference = $false
$script:Serial = $Serial
$script:Cycles = $Cycles
$script:SwipesPerLeg = $SwipesPerLeg
$script:GestureMs = $GestureMs
$script:PauseMs = $PauseMs
$script:Adb = Get-ChildItem "$env:LOCALAPPDATA\Microsoft\WinGet\Packages" -Directory -Filter "Google.PlatformTools*" |
    ForEach-Object { Join-Path $_.FullName "platform-tools\adb.exe" } |
    Where-Object { Test-Path $_ } | Select-Object -First 1
if (-not $script:Adb) { throw "ADB executable not found." }

function Invoke-Adb([string[]]$AdbArguments) {
    $previousPreference = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        $output = & $script:Adb -s $script:Serial @AdbArguments 2>&1
        $exitCode = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $previousPreference
    }
    if ($exitCode -ne 0) { throw "ADB failed ($exitCode): $($output -join ' ')" }
    return $output
}
function Invoke-Shell([string]$Command) {
    $output = Invoke-Adb @("shell", $Command)
    return ($output -join [Environment]::NewLine)
}
function Get-VisibleText {
    $remote = "/sdcard/tapwake_variants_bench.xml"
    $local = Join-Path $env:TEMP "tapwake_variants_bench.xml"
    Invoke-Adb @("shell", "uiautomator", "dump", $remote) | Out-Null
    Invoke-Adb @("pull", $remote, $local) | Out-Null
    [xml]$doc = Get-Content $local -Raw
    return @($doc.SelectNodes("//node") | ForEach-Object {
        $value = $_.GetAttribute("text")
        if ($value) { $value }
    } | Select-Object -Unique)
}
function Get-Metric([string]$Text, [string]$Pattern) {
    $m = [regex]::Match($Text, $Pattern, [Text.RegularExpressions.RegexOptions]::IgnoreCase)
    if ($m.Success) { return [int]$m.Groups[1].Value }
    return $null
}
function Invoke-SwipeBatch([bool]$Down) {
    $commands = @()
    for ($n = 1; $n -le $script:SwipesPerLeg; $n++) {
        if ($Down) { $commands += "input swipe 360 1380 360 320 $script:GestureMs" }
        else { $commands += "input swipe 360 320 360 1380 $script:GestureMs" }
        if ($script:PauseMs -gt 0) { $commands += ("sleep {0:N2}" -f ($script:PauseMs / 1000.0)) }
    }
    Invoke-Shell ($commands -join "; ") | Out-Null
}
function Run-Benchmark([string]$Label, [string]$Package, [string]$Component, [bool]$SettingsApp) {
    Invoke-Adb @("shell", "am", "force-stop", $Package) | Out-Null
    if ($SettingsApp) { Invoke-Adb @("shell", "am", "start", "-a", "android.settings.SETTINGS") | Out-Null }
    else { Invoke-Adb @("shell", "am", "start", "-n", $Component) | Out-Null }
    Start-Sleep -Seconds 2

    for ($n = 1; $n -le 3; $n++) {
        Invoke-Shell "input swipe 360 320 360 1380 450" | Out-Null
        Start-Sleep -Milliseconds 100
    }
    $topBefore = @(Get-VisibleText)
    Invoke-Shell "dumpsys gfxinfo $Package reset" | Out-Null

    $watch = [Diagnostics.Stopwatch]::StartNew()
    $bottomState = @()
    for ($cycle = 1; $cycle -le $script:Cycles; $cycle++) {
        Invoke-SwipeBatch $true
        if ($cycle -eq $script:Cycles) { $bottomState = @(Get-VisibleText) }
        Invoke-SwipeBatch $false
    }
    $watch.Stop()

    $topAfter = @(Get-VisibleText)
    $gfx = Invoke-Shell "dumpsys gfxinfo $Package"
    $total = Get-Metric $gfx "Total frames rendered:\s*(\d+)"
    $janky = Get-Metric $gfx "Janky frames:\s*(\d+)"
    $missed = Get-Metric $gfx "Frame deadline missed:\s*(\d+)"
    $jankPct = $null
    if ($total -gt 0 -and $null -ne $janky) { $jankPct = [math]::Round(($janky / $total) * 100, 2) }
    $bottomExpected = if ($SettingsApp) { [bool](($bottomState -join " ") -match "About phone|System") }
                      elseif ($Package -eq "com.tapwake.app.debug") { [bool](($bottomState -join " ") -match "Turn everything off") }
                      else { [bool](($bottomState -join " ") -match "Turn everything off") }
    $topVerified = [bool](($topBefore -join "|") -and (($topBefore -join "|") -eq ($topAfter -join "|")))

    return [pscustomobject][ordered]@{
        test = $Label
        package = $Package
        cycles = $script:Cycles
        swipes_each_direction = $script:Cycles * $script:SwipesPerLeg
        gesture_ms = $script:GestureMs
        pause_ms = $script:PauseMs
        swipe_sequence_elapsed_ms = $watch.ElapsedMilliseconds
        total_frames = $total
        janky_frames = $janky
        janky_percent = $jankPct
        frame_deadline_missed = $missed
        p50_ms = Get-Metric $gfx "50th percentile:\s*(\d+)\s*ms"
        p90_ms = Get-Metric $gfx "90th percentile:\s*(\d+)\s*ms"
        p95_ms = Get-Metric $gfx "95th percentile:\s*(\d+)\s*ms"
        p99_ms = Get-Metric $gfx "99th percentile:\s*(\d+)\s*ms"
        bottom_boundary_text_seen = $bottomExpected
        top_state_restored = $topVerified
        visible_top_before = ($topBefore -join " | ")
        visible_bottom_after_down = ($bottomState -join " | ")
        visible_top_after = ($topAfter -join " | ")
    }
}
$devices = Invoke-Adb @("devices")
if (-not (($devices -join [Environment]::NewLine) -match [regex]::Escape($Serial))) { throw "Target phone is not connected." }
$powerSaver = Invoke-Shell "settings get global low_power"
$settingsResult = Run-Benchmark "Android Settings" "com.android.settings" "" $true
$debugResult = Run-Benchmark "TapWake Debug" "com.tapwake.app.debug" "com.tapwake.app.debug/com.tapwake.app.MainActivity" $false
$releaseResult = Run-Benchmark "TapWake Release" "com.tapwake.app" "com.tapwake.app/.MainActivity" $false
$report = [pscustomobject]@{
    device_resolution = (Invoke-Shell "wm size").Trim()
    battery_saver_low_power = $powerSaver.Trim()
    settings = $settingsResult
    tapwake_debug = $debugResult
    tapwake_release = $releaseResult
}
$report | ConvertTo-Json -Depth 5 | Set-Content (Join-Path $PSScriptRoot "variants-vs-settings-200ms.json") -Encoding utf8
$report | ConvertTo-Json -Depth 5
