# Export the launcher's six aperture blades for use outside Android.
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Drawing
$root = Split-Path -Parent $PSScriptRoot
$out = Join-Path $root "docs\assets"
New-Item -ItemType Directory -Force -Path $out | Out-Null
$xml = [xml](Get-Content "$root\app\src\main\res\drawable\ic_aperture.xml" -Raw)
$blades = $xml.SelectNodes('//path')
$picture = [Drawing.Bitmap]::new(1024,1024,[Drawing.Imaging.PixelFormat]::Format32bppArgb)
$pen = [Drawing.Graphics]::FromImage($picture)
$pen.SmoothingMode = [Drawing.Drawing2D.SmoothingMode]::AntiAlias
$pen.Clear([Drawing.ColorTranslator]::FromHtml('#101413'))
$pen.TranslateTransform(512,512)
$pen.ScaleTransform(12.7,12.7)
$path = [Drawing.Drawing2D.GraphicsPath]::new()
$path.AddLine([single]-4.6,[single]-12,[single]25.65,[single]-12)
$path.AddArc([single]-28.35,[single]-28.35,[single]56.7,[single]56.7,[single]-25.08,[single]-55.68)
$path.CloseFigure()
foreach ($blade in $blades) {
    $color = $blade.GetAttribute("android:fillColor")
    $brush = [Drawing.SolidBrush]::new([Drawing.ColorTranslator]::FromHtml($color))
    $pen.FillPath($brush,$path)
    $brush.Dispose()
    $pen.RotateTransform(60)
}
$pen.Dispose()
$path.Dispose()
$small = [Drawing.Bitmap]::new(512,512)
$down = [Drawing.Graphics]::FromImage($small)
$down.InterpolationMode = [Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
$down.DrawImage($picture,0,0,512,512)
$small.Save("$out\Fujilink.png",[Drawing.Imaging.ImageFormat]::Png)
$down.Dispose()
$picture.Dispose()
$small.Dispose()
