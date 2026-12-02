param([string]$Root = (Join-Path $PSScriptRoot 'test-results\layout-audit'))
# Contact sheets for the layout audit (needs nothing but Windows' System.Drawing).
# Reads <Root>\<setting>\<nn>-<screen>.png (the audit's half-size screenshots) and writes <Root>\sheets\<setting>-<n>.png:
# six screens per sheet for portrait (three across, two down), four for landscape (two across, two down). Every tile carries
# its screen's name and every sheet its setting in a title bar; no sheet is larger than about 1600 px on its long side.
Add-Type -AssemblyName System.Drawing
$LongSide = 1600; $Gap = 8; $Label = 26; $Title = 34
if (-not (Test-Path -LiteralPath $Root)) { Write-Error "No such folder: $Root"; exit 1 }
$out = Join-Path $Root 'sheets'
New-Item -ItemType Directory -Force $out | Out-Null
Get-ChildItem -LiteralPath $out -Filter *.png | Remove-Item -Force
$font = New-Object System.Drawing.Font('Arial', 12)
$titleFont = New-Object System.Drawing.Font('Arial', 15, [System.Drawing.FontStyle]::Bold)
$white = [System.Drawing.Brushes]::White
$made = 0
foreach ($dir in (Get-ChildItem -LiteralPath $Root -Directory | Where-Object { $_.Name -ne 'sheets' } | Sort-Object Name)) {
    $files = @(Get-ChildItem -LiteralPath $dir.FullName -Filter *.png | Sort-Object Name)
    if ($files.Count -eq 0) { continue }
    $first = [System.Drawing.Image]::FromFile($files[0].FullName)
    $landscape = $first.Width -gt $first.Height
    if ($landscape) {
        $across = 2; $down = 2
        $tw = [int][math]::Floor(($LongSide - ($across + 1) * $Gap) / $across); $th = [int]($tw * $first.Height / $first.Width)
    } else {
        $across = 3; $down = 2
        $th = [int][math]::Floor(($LongSide - $Title - $down * $Label - ($down + 1) * $Gap) / $down); $tw = [int]($th * $first.Width / $first.Height)
    }
    $first.Dispose()
    $per = $across * $down
    $n = 0
    for ($start = 0; $start -lt $files.Count; $start += $per) {
        $n++
        $w = $across * $tw + ($across + 1) * $Gap
        $h = $Title + $down * ($th + $Label) + ($down + 1) * $Gap
        $bmp = New-Object System.Drawing.Bitmap $w, $h
        $g = [System.Drawing.Graphics]::FromImage($bmp)
        $g.Clear([System.Drawing.Color]::FromArgb(40, 40, 40))
        $g.InterpolationMode = 'HighQualityBicubic'
        $pages = [math]::Ceiling($files.Count / $per)
        $g.DrawString("$($dir.Name)   (sheet $n of $pages)", $titleFont, $white, 8, 6)
        for ($i = 0; $i -lt $per -and ($start + $i) -lt $files.Count; $i++) {
            $f = $files[$start + $i]
            $col = $i % $across; $row = [math]::Floor($i / $across)
            $x = $Gap + $col * ($tw + $Gap); $y = $Title + $Gap + $row * ($th + $Label + $Gap)
            $g.DrawString([IO.Path]::GetFileNameWithoutExtension($f.Name), $font, $white, $x + 2, $y + 4)
            $img = [System.Drawing.Image]::FromFile($f.FullName)
            $g.DrawImage($img, $x, $y + $Label, $tw, $th)
            $img.Dispose()
        }
        $g.Dispose()
        $bmp.Save((Join-Path $out ("{0}-{1}.png" -f $dir.Name, $n)), [System.Drawing.Imaging.ImageFormat]::Png)
        $bmp.Dispose(); $made++
    }
}
Write-Host "Made $made contact sheets in $out"
