param([string]$Serial='', [string[]]$Settings=@(), [string[]]$Screens=@(), [switch]$NoBuild, [string]$Size='', [string]$Density='', [string[]]$Sizes=@())
# The layout audit (instrumentation mode `layout`): every phone screen at font scale 1.0 and 1.5, portrait and landscape, light and dark. Run it on an emulator signed in to a server.
#   -Settings 1.5-portrait-dark,1.0-landscape-light   only these settings
#   -Screens home,settings                              only these screens (names: LayoutChecks.kt, `screens`)
#   -Size 1080x2410 -Density 420                        one screen size (put back afterwards)
#   -Sizes small,owner,tablet10                         named screen sizes, one instrumentation run each (one build for all):
#       small 720x1560 at 320 (360 dp wide), owner 1080x2410 at 420 (411 dp, the owner's phone), large 1344x2992 at 480 (448 dp),
#       tablet7 1200x1920 at 320 (600 dp), tablet10 1600x2560 at 320 (800 dp); `all` is the five, `quick` is owner, small, tablet10.
#       Without -Settings: under `all`, owner and tablet10 run all eight settings and the others the four dark ones; under `quick` every size runs the four dark ones.
#   -NoBuild                                            use the APKs already installed
# Screenshots, failures.txt and the contact sheets land in test-results\layout-audit\ (with -Sizes: <size>\<setting>\, <size>\failures.txt, <size>\sheets\,
# and a failures.txt over all sizes with each line prefixed by its size). The emulator's screen size and density are put back as found.
# Exits non-zero unless every run passed.
$ErrorActionPreference='Stop'
Set-Location $PSScriptRoot
. "$PSScriptRoot\Enter-Android.ps1"
if (-not $Serial) {
    $running = @(& adb devices | Where-Object { $_ -match '^(emulator-\d+)\s+device' } | ForEach-Object { $Matches[1] })
    if ($running.Count -ne 1) { throw "$($running.Count) emulators are running ($($running -join ', ')): say which with -Serial." }
    $Serial = $running[0]
}
if ($Serial -notmatch '^emulator-') { throw "Layout audit runs on an emulator, not on '$Serial'." }
$package = 'dev.homescreenreader'
$remote = "/sdcard/Android/data/$package/files/layout-audit"
New-Item -ItemType Directory -Force test-results | Out-Null

# The runs: Name (null for the classic single run), size, density, settings.
$catalog = [ordered]@{
    small    = @{ Size = '720x1560';  Density = '320' }
    owner    = @{ Size = '1080x2410'; Density = '420' }
    large    = @{ Size = '1344x2992'; Density = '480' }
    tablet7  = @{ Size = '1200x1920'; Density = '320' }
    tablet10 = @{ Size = '1600x2560'; Density = '320' }
}
$dark = @('1.0-portrait-dark', '1.0-landscape-dark', '1.5-portrait-dark', '1.5-landscape-dark')
$runs = @()
$Sizes = @($Sizes | ForEach-Object { $_ -split ',' } | Where-Object { $_ })
if ($Sizes.Count) {
    $mode = ''
    if ($Sizes.Count -eq 1 -and $Sizes[0] -eq 'all') { $mode = 'all'; $names = @($catalog.Keys) }
    elseif ($Sizes.Count -eq 1 -and $Sizes[0] -eq 'quick') { $mode = 'quick'; $names = @('owner', 'small', 'tablet10') }
    else { $names = $Sizes }
    foreach ($n in $names) {
        if (-not $catalog.Contains($n)) { throw "Unknown size '$n': one of $($catalog.Keys -join ', '), all, quick." }
        if ($Settings.Count) { $s = $Settings }
        elseif ($mode -eq 'all' -and $n -in @('owner', 'tablet10')) { $s = @() }
        elseif ($mode -ne '') { $s = $dark }
        else { $s = @() }
        $runs += [pscustomobject]@{ Name = $n; Size = $catalog[$n].Size; Density = $catalog[$n].Density; Settings = $s }
    }
} else {
    $runs += [pscustomobject]@{ Name = $null; Size = $Size; Density = $Density; Settings = $Settings }
}

if (-not $NoBuild) {
    & .\gradlew.bat assembleDebug assembleDebugAndroidTest --console=plain
    if ($LASTEXITCODE -ne 0) { throw 'Build failed.' }
    & adb -s $Serial install -r app/build/outputs/apk/debug/app-debug.apk
    if ($LASTEXITCODE -ne 0) { throw 'APK installation failed.' }
    & adb -s $Serial install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
    if ($LASTEXITCODE -ne 0) { throw 'Test APK installation failed.' }
}
& adb -s $Serial shell pm grant $package android.permission.POST_NOTIFICATIONS
& adb -s $Serial shell input keyevent KEYCODE_WAKEUP
& adb -s $Serial shell wm dismiss-keyguard
# The system's "Viewing full screen" pop-up (shown once, the first time an app hides the bars, as the comic reader does) is a window above the app that takes the first taps; mark it as seen.
& adb -s $Serial shell settings put secure immersive_mode_confirmations confirmed

# The screen size and density as found: an override is put back, otherwise reset.
function Get-Override([string]$what) {
    $line = (& adb -s $Serial shell wm $what) | Where-Object { $_ -match '^Override' } | Select-Object -First 1
    if ($line -match ':\s*(\S+)\s*$') { return $Matches[1] }
    return $null
}
$origSize = Get-Override 'size'
$origDensity = Get-Override 'density'

$audit = Join-Path $PSScriptRoot 'test-results\layout-audit'
if (Test-Path -LiteralPath $audit) { Remove-Item -Recurse -Force -LiteralPath $audit }
$pullDir = Join-Path $PSScriptRoot 'test-results\_pull'
$summary = @()
$combined = @()
$allPassed = $true
try {
    foreach ($run in $runs) {
        $label = if ($run.Name) { $run.Name } else { 'audit' }
        & adb -s $Serial shell am force-stop $package
        $extra = @()
        if ($run.Settings.Count) { $extra += @('-e', 'settings', ($run.Settings -join ',')) }
        if ($Screens.Count) { $extra += @('-e', 'screens', ($Screens -join ',')) }
        if ($run.Size) { $extra += @('-e', 'size', $run.Size) }
        if ($run.Density) { $extra += @('-e', 'density', $run.Density) }
        $timer = [Diagnostics.Stopwatch]::StartNew()
        $result = & adb -s $Serial shell am instrument -w -e mode layout @extra "$package.test/$package.ReaderInstrumentation"
        $suffix = if ($run.Name) { "-$($run.Name)" } else { '' }
        $result | Tee-Object -FilePath "test-results/layout$suffix.txt"
        $text = $result -join "`n"
        $passed = ($text -match 'PASS: layout') -and ($text -notmatch 'FAIL:')
        $minutes = $timer.Elapsed.TotalMinutes

        # Screenshots and the failure file, then the contact sheets.
        $dest = if ($run.Name) { Join-Path $audit $run.Name } else { $audit }
        if (Test-Path -LiteralPath $pullDir) { Remove-Item -Recurse -Force -LiteralPath $pullDir }
        New-Item -ItemType Directory -Force $pullDir | Out-Null
        & adb -s $Serial pull $remote $pullDir | Out-Null
        $pulled = Join-Path $pullDir 'layout-audit'
        $count = 0
        if ($LASTEXITCODE -ne 0 -or -not (Test-Path -LiteralPath $pulled)) {
            Write-Warning "Could not pull $remote from $Serial (did the mode start?)."
            $passed = $false; $count = -1
        } else {
            New-Item -ItemType Directory -Force (Split-Path $dest) | Out-Null
            Move-Item -LiteralPath $pulled -Destination $dest
            $failureFile = Join-Path $dest 'failures.txt'
            if (Test-Path -LiteralPath $failureFile) {
                $lines = @(Get-Content -LiteralPath $failureFile | Where-Object { $_ -match '^LAYOUT ' })
                $count = $lines.Count
                if ($count -gt 0) { $passed = $false }
                if ($run.Name) { $combined += @($lines | ForEach-Object { "$($run.Name) $_" }) }
            }
            & "$PSScriptRoot\Make-ContactSheets.ps1" -Root $dest
            if (-not $?) { Write-Warning 'The contact sheets could not be made.' }
        }
        $line = if ($count -lt 0) { "$label ($($run.Size) at $($run.Density)): did not run" } elseif ($count -eq 0 -and $passed) { "$label ($($run.Size) at $($run.Density)): pass" } else { "$label ($($run.Size) at $($run.Density)): $count failures" }
        $summary += ("{0}, {1:n1} minutes" -f $line, $minutes)
        if (-not $passed) { $allPassed = $false }
    }
} finally {
    if ($origSize) { & adb -s $Serial shell wm size $origSize | Out-Null } else { & adb -s $Serial shell wm size reset | Out-Null }
    if ($origDensity) { & adb -s $Serial shell wm density $origDensity | Out-Null } else { & adb -s $Serial shell wm density reset | Out-Null }
    if (Test-Path -LiteralPath $pullDir) { Remove-Item -Recurse -Force -LiteralPath $pullDir }
}
if ($combined.Count -or $Sizes.Count) { New-Item -ItemType Directory -Force $audit | Out-Null; Set-Content -LiteralPath (Join-Path $audit 'failures.txt') -Value $combined }
$summary | ForEach-Object { Write-Host $_ }
Write-Host "Results: $audit"
if (-not $allPassed) { Write-Host 'Layout audit FAILED.'; exit 1 }
Write-Host 'Layout audit passed.'
