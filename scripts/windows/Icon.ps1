$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName PresentationCore
$svgPath = (Resolve-Path "$PSScriptRoot/../../../webui/public/favicon.svg").Path
$svg = Get-Content -LiteralPath $svgPath -Raw
$icoStream = [IO.File]::Create("$PSScriptRoot/BetterOrange.ico")
$ico = [IO.BinaryWriter]::new($icoStream)
try {
    $sizes = 16, 20, 24, 32, 48, 64, 96, 128, 256
    $ico.Write([int]65536)
    $ico.Write([int16]$sizes.Count)
    $offset = 6 + 16 * $sizes.Count
    $frames = @()
    $xml = [xml]$svg
    foreach ($n in $sizes) {
        $v = [Windows.Media.DrawingVisual]::new()
        $ctx = $v.RenderOpen()
        $ctx.PushTransform([Windows.Media.ScaleTransform]::new($n / 100, $n / 100))
        $innerSvg = $xml.SelectSingleNode('//*[local-name()="svg"]//*[local-name()="svg"]')
        $container = if ($innerSvg) { $innerSvg } else { $xml.DocumentElement }
        foreach ($node in $container.ChildNodes) {
            if ($node.NodeType -ne [System.Xml.XmlNodeType]::Element) { continue }
            $fill = $node.GetAttribute('fill')
            if ([string]::IsNullOrWhiteSpace($fill)) { continue }
            $color = $fill.Replace('#35d4d5', '#ff811e')
            $brush = [Windows.Media.SolidColorBrush]::new([Windows.Media.ColorConverter]::ConvertFromString($color))
            if ($node.LocalName -eq 'circle') {
                $cx = if ($node.HasAttribute('cx')) { [double]$node.GetAttribute('cx') } else { 50.0 }
                $cy = if ($node.HasAttribute('cy')) { [double]$node.GetAttribute('cy') } else { 50.0 }
                $r = [double]$node.GetAttribute('r')
                $ctx.DrawEllipse($brush, $null, [Windows.Point]::new($cx, $cy), $r, $r)
            } elseif ($node.HasAttribute('d')) {
                $ctx.DrawGeometry($brush, $null, [Windows.Media.Geometry]::Parse($node.GetAttribute('d')))
            }
        }
        $ctx.Close()
        $bmp = [Windows.Media.Imaging.RenderTargetBitmap]::new($n, $n, 96, 96, [Windows.Media.PixelFormats]::Pbgra32)
        $bmp.Render($v)
        $png = [Windows.Media.Imaging.PngBitmapEncoder]::new()
        $png.Frames.Add([Windows.Media.Imaging.BitmapFrame]::Create($bmp))
        $m = [IO.MemoryStream]::new()
        try {
            $png.Save($m)
            $bytes = $m.ToArray()
        } finally {
            $m.Dispose()
        }
        $frames += ,$bytes
        $ico.Write([int](($n % 256) * 257))
        $ico.Write([int]2097153)
        $ico.Write([int]$bytes.Length)
        $ico.Write([int]$offset)
        $offset += $bytes.Length
        if ($n -eq 96) {
            [IO.File]::WriteAllBytes("$PSScriptRoot/preview.png", $bytes)
        }
    }
    foreach ($frame in $frames) {
        $ico.Write([byte[]]$frame)
    }
} finally {
    $ico.Dispose()
}
