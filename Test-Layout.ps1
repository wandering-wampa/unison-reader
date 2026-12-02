param([string]$Serial='', [string[]]$Settings=@(), [string[]]$Screens=@(), [switch]$NoBuild, [string]$Size='', [string]$Density='')
# The layout audit (instrumentation mode `layout`): every phone screen at
# font scale 1.0 and 1.5, portrait and landscape, light and dark. Run it on an emulator signed in to a server.
#   -Settings 1.5-portrait-dark,1.0-landscape-light   only these settings
#   -Screens home,settings                              only these screens (names: LayoutChecks.kt, `screens`)
#   -Size 1080x2410 -Density 420                        the owner's phone's screen (put back with wm size reset / wm density reset)
#   -NoBuild                                            use the APKs already installed
# Screenshots, failures.txt and the contact sheets land in test-results\layout-audit\ . Exits non-zero unless the mode passed.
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
& adb -s $Serial shell am force-stop $package

$extra = @()
if ($Settings.Count) { $extra += @('-e', 'settings', ($Settings -join ',')) }
if ($Screens.Count) { $extra += @('-e', 'screens', ($Screens -join ',')) }
if ($Size) { $extra += @('-e', 'size', $Size) }
if ($Density) { $extra += @('-e', 'density', $Density) }
$timer = [Diagnostics.Stopwatch]::StartNew()
$result = & adb -s $Serial shell am instrument -w -e mode layout @extra "$package.test/$package.ReaderInstrumentation"
$result | Tee-Object -FilePath 'test-results/layout.txt'
$text = $result -join "`n"
$passed = ($text -match 'PASS: layout') -and ($text -notmatch 'FAIL:')
Write-Host ("Layout audit ran for {0:n1} minutes." -f $timer.Elapsed.TotalMinutes)

# Screenshots and the failure file, then the contact sheets.
$audit = Join-Path $PSScriptRoot 'test-results\layout-audit'
if (Test-Path -LiteralPath $audit) { Remove-Item -Recurse -Force -LiteralPath $audit }
& adb -s $Serial pull $remote (Join-Path $PSScriptRoot 'test-results')
if ($LASTEXITCODE -ne 0 -or -not (Test-Path -LiteralPath $audit)) {
    Write-Warning "Could not pull $remote from $Serial (did the mode start?)."
} else {
    $failureFile = Join-Path $audit 'failures.txt'
    if (Test-Path -LiteralPath $failureFile) { Write-Host "Failures: $failureFile"; Get-Content -LiteralPath $failureFile | Select-Object -First 1 | Write-Host }
    & "$PSScriptRoot\Make-ContactSheets.ps1" -Root $audit
    if (-not $?) { Write-Warning 'The contact sheets could not be made.' } else { Write-Host "Contact sheets: $audit\sheets" }
}
if (-not $passed) { Write-Host 'Layout audit FAILED.'; exit 1 }
Write-Host 'Layout audit passed.'
