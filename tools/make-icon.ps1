# Рисует иконку CamTether и сохраняет pc/CamTether.Server/app.ico (PNG внутри ICO).
# Запуск: powershell -ExecutionPolicy Bypass -File tools\make-icon.ps1
Add-Type -AssemblyName System.Drawing
$ErrorActionPreference = 'Stop'

function New-RoundRect([single]$x, [single]$y, [single]$w, [single]$h, [single]$rad) {
    $d = [Math]::Min($rad * 2, [Math]::Min($w, $h))
    $p = New-Object System.Drawing.Drawing2D.GraphicsPath
    $p.AddArc($x, $y, $d, $d, 180, 90)
    $p.AddArc($x + $w - $d, $y, $d, $d, 270, 90)
    $p.AddArc($x + $w - $d, $y + $h - $d, $d, $d, 0, 90)
    $p.AddArc($x, $y + $h - $d, $d, $d, 90, 90)
    $p.CloseFigure()
    return $p
}

function New-AppBitmap([int]$size) {
    $bmp = New-Object System.Drawing.Bitmap $size, $size
    $g = [System.Drawing.Graphics]::FromImage($bmp)
    $g.SmoothingMode = 'AntiAlias'
    $g.Clear([System.Drawing.Color]::Transparent)
    $s = [single]$size
    $p = New-RoundRect 0.5 0.5 ($s - 1) ($s - 1) ($s * 0.24)
    $br = New-Object System.Drawing.Drawing2D.LinearGradientBrush ((New-Object System.Drawing.RectangleF 0, 0, $s, $s)),
        ([System.Drawing.Color]::FromArgb(239, 83, 80)), ([System.Drawing.Color]::FromArgb(183, 28, 28)), 45.0
    $g.FillPath($br, $p)
    # Камера на сетке 100×100 (как AppIcon.DrawCamera)
    $k = [single]($s / 100.0)
    $pen = New-Object System.Drawing.Pen ([System.Drawing.Color]::White), ([single][Math]::Max(1.4, 7 * $k))
    $pen.StartCap = 'Round'; $pen.EndCap = 'Round'; $pen.LineJoin = 'Round'
    $body = New-Object System.Drawing.Drawing2D.GraphicsPath
    $pts = [System.Drawing.PointF[]]@(
        (New-Object System.Drawing.PointF (26 * $k), (34 * $k)), (New-Object System.Drawing.PointF (37 * $k), (34 * $k)),
        (New-Object System.Drawing.PointF (42 * $k), (25 * $k)), (New-Object System.Drawing.PointF (58 * $k), (25 * $k)),
        (New-Object System.Drawing.PointF (63 * $k), (34 * $k)), (New-Object System.Drawing.PointF (74 * $k), (34 * $k)))
    $body.AddLines($pts)
    $body.AddArc(68 * $k, 34 * $k, 12 * $k, 12 * $k, 270, 90)
    $body.AddArc(68 * $k, 64 * $k, 12 * $k, 12 * $k, 0, 90)
    $body.AddArc(20 * $k, 64 * $k, 12 * $k, 12 * $k, 90, 90)
    $body.AddArc(20 * $k, 34 * $k, 12 * $k, 12 * $k, 180, 90)
    $body.CloseFigure()
    $g.DrawPath($pen, $body)
    $g.DrawEllipse($pen, 38 * $k, 42 * $k, 24 * $k, 24 * $k)
    $g.Dispose()
    return $bmp
}

$sizes = 16, 24, 32, 48, 64, 128, 256
$pngs = foreach ($sz in $sizes) {
    $b = New-AppBitmap $sz
    $ms = New-Object System.IO.MemoryStream
    $b.Save($ms, [System.Drawing.Imaging.ImageFormat]::Png)
    $b.Dispose()
    , $ms.ToArray()
}

$out = Join-Path $PSScriptRoot '..\pc\CamTether.Server\app.ico'
$fs = [System.IO.File]::Create($out)
$w = New-Object System.IO.BinaryWriter $fs
$w.Write([uint16]0); $w.Write([uint16]1); $w.Write([uint16]$sizes.Count)
$offset = 6 + 16 * $sizes.Count
for ($i = 0; $i -lt $sizes.Count; $i++) {
    $sz = $sizes[$i]; $len = $pngs[$i].Length
    $w.Write([byte]($(if ($sz -ge 256) { 0 } else { $sz })))
    $w.Write([byte]($(if ($sz -ge 256) { 0 } else { $sz })))
    $w.Write([byte]0); $w.Write([byte]0)
    $w.Write([uint16]1); $w.Write([uint16]32)
    $w.Write([uint32]$len); $w.Write([uint32]$offset)
    $offset += $len
}
foreach ($png in $pngs) { $w.Write($png) }
$w.Close()
Write-Host "Saved $out"
