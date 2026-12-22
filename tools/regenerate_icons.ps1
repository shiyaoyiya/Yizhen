# 重新生成「一帧」桌面图标：保持原设计不变，仅把前景胶片符号整体缩小到画布中心
# 母版：tools\icon_master\foreground.png、monochrome.png（原始 432px 透明底黑符号）
# 用法：pwsh -File tools\regenerate_icons.ps1 [-Scale 0.68]
param([double]$Scale = 0.68)
Add-Type -AssemblyName System.Drawing

$root = Split-Path -Parent $PSScriptRoot
$res  = Join-Path $root 'app\src\main\res'
$masterDir = Join-Path $PSScriptRoot 'icon_master'

function Load-Bitmap([string]$path) {
    $bytes = [System.IO.File]::ReadAllBytes($path)
    $ms = [System.IO.MemoryStream]::new($bytes)
    return [System.Drawing.Bitmap]::new($ms)
}

$fg   = Load-Bitmap (Join-Path $masterDir 'foreground.png')
$mono = Load-Bitmap (Join-Path $masterDir 'monochrome.png')

function Set-HighQuality($g) {
    $g.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
    $g.PixelOffsetMode   = [System.Drawing.Drawing2D.PixelOffsetMode]::HighQuality
    $g.CompositingQuality = [System.Drawing.Drawing2D.CompositingQuality]::HighQuality
}

function Draw-Glyph($g, [System.Drawing.Bitmap]$master, [int]$canvas) {
    $k = ($canvas / $master.Width) * $Scale
    $w = $master.Width * $k
    $h = $master.Height * $k
    $x = ($canvas - $w) / 2.0
    $y = ($canvas - $h) / 2.0
    # 用画布变换缩放母版，避免 DrawImage 重载在 PowerShell 下的绑定歧义，同时保留亚像素居中
    $g.TranslateTransform([single]$x, [single]$y)
    $g.ScaleTransform([single]$k, [single]$k)
    $g.DrawImageUnscaled($master, 0, 0)
}

$yellow = [System.Drawing.Color]::FromArgb(255, 255, 214, 0)
$map = [ordered]@{ mdpi = @(108, 48); hdpi = @(162, 72); xhdpi = @(216, 96); xxhdpi = @(324, 144); xxxhdpi = @(432, 192) }

foreach ($d in $map.Keys) {
    $f = [int]$map[$d][0]
    $l = [int]$map[$d][1]
    $dir = Join-Path $res "mipmap-$d"

    # 1) 自适应图标前景 / 单色（透明底）
    foreach ($pair in @(@('ic_launcher_foreground', $fg), @('ic_launcher_monochrome', $mono))) {
        $bmp = [System.Drawing.Bitmap]::new($f, $f, [System.Drawing.Imaging.PixelFormat]::Format32bppArgb)
        $g = [System.Drawing.Graphics]::FromImage($bmp)
        $g.Clear([System.Drawing.Color]::Transparent)
        Set-HighQuality $g
        Draw-Glyph $g $pair[1] $f
        $g.Dispose()
        $bmp.Save((Join-Path $dir "$($pair[0]).png"), [System.Drawing.Imaging.ImageFormat]::Png)
        $bmp.Dispose()
    }

    # 2) 旧版方形图标（黄底）
    $bmp = [System.Drawing.Bitmap]::new($l, $l, [System.Drawing.Imaging.PixelFormat]::Format32bppArgb)
    $g = [System.Drawing.Graphics]::FromImage($bmp)
    $g.Clear($yellow)
    Set-HighQuality $g
    Draw-Glyph $g $fg $l
    $g.Dispose()
    $bmp.Save((Join-Path $dir 'ic_launcher.png'), [System.Drawing.Imaging.ImageFormat]::Png)
    $bmp.Dispose()

    # 3) 旧版圆形图标（透明底 + 黄色整圆）
    $bmp = [System.Drawing.Bitmap]::new($l, $l, [System.Drawing.Imaging.PixelFormat]::Format32bppArgb)
    $g = [System.Drawing.Graphics]::FromImage($bmp)
    $g.Clear([System.Drawing.Color]::Transparent)
    $g.SmoothingMode = [System.Drawing.Drawing2D.SmoothingMode]::AntiAlias
    $brush = [System.Drawing.SolidBrush]::new($yellow)
    $g.FillEllipse($brush, 0, 0, $l, $l)
    $brush.Dispose()
    $g.SmoothingMode = [System.Drawing.Drawing2D.SmoothingMode]::None
    Set-HighQuality $g
    Draw-Glyph $g $fg $l
    $g.Dispose()
    $bmp.Save((Join-Path $dir 'ic_launcher_round.png'), [System.Drawing.Imaging.ImageFormat]::Png)
    $bmp.Dispose()
}
"done, scale=$Scale"