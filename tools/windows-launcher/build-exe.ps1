param(
    [string]$OutFile = "D:\DevTools\suwayomi\TachiMeowmi.exe"
)

$ErrorActionPreference = "Stop"

$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$RepoRoot = (Resolve-Path (Join-Path $ScriptDir "..\..")).Path
$BridgeDir = Join-Path $RepoRoot "tools\windows-sync-bridge"
$SourceCs = Join-Path $ScriptDir "TachiMeowmiLauncher.cs"
$IconPng = Join-Path $RepoRoot "app\src\main\res\mipmap-xxxhdpi\ic_launcher.png"
$CscExe = "C:\Windows\Microsoft.NET\Framework64\v4.0.30319\csc.exe"

if (-not (Test-Path $CscExe)) {
    throw "csc.exe not found at $CscExe"
}
if (-not (Test-Path $IconPng)) {
    throw "Icon PNG not found at $IconPng"
}

$TempDir = if (Test-Path "D:\DevTools\temp") { "D:\DevTools\temp" } else { $env:TEMP }
New-Item -ItemType Directory -Path $TempDir -Force | Out-Null
$IcoPath = Join-Path $TempDir "tachimeowmi-launcher.ico"

$OutParent = Split-Path -Parent $OutFile
if (-not [string]::IsNullOrWhiteSpace($OutParent) -and -not (Test-Path $OutParent)) {
    New-Item -ItemType Directory -Path $OutParent -Force | Out-Null
}

Add-Type -AssemblyName System.Drawing

function New-PngInIco {
    param(
        [string]$PngPath,
        [string]$DestIcoPath,
        [int[]]$Sizes
    )

    $src = [System.Drawing.Image]::FromFile($PngPath)
    $frames = New-Object System.Collections.Generic.List[byte[]]
    try {
        foreach ($sz in $Sizes) {
            $bmp = New-Object System.Drawing.Bitmap($sz, $sz, [System.Drawing.Imaging.PixelFormat]::Format32bppArgb)
            $g = [System.Drawing.Graphics]::FromImage($bmp)
            try {
                $g.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
                $g.SmoothingMode = [System.Drawing.Drawing2D.SmoothingMode]::HighQuality
                $g.PixelOffsetMode = [System.Drawing.Drawing2D.PixelOffsetMode]::HighQuality
                $g.Clear([System.Drawing.Color]::Transparent)
                $g.DrawImage($src, 0, 0, $sz, $sz)
            } finally {
                $g.Dispose()
            }

            $ms = New-Object System.IO.MemoryStream
            try {
                $bmp.Save($ms, [System.Drawing.Imaging.ImageFormat]::Png)
                $frames.Add($ms.ToArray())
            } finally {
                $ms.Dispose()
                $bmp.Dispose()
            }
        }
    } finally {
        $src.Dispose()
    }

    $fs = New-Object System.IO.FileStream($DestIcoPath, [System.IO.FileMode]::Create)
    $bw = New-Object System.IO.BinaryWriter($fs)
    try {
        # ICONDIR header
        $bw.Write([uint16]0)
        $bw.Write([uint16]1)
        $bw.Write([uint16]$Sizes.Count)

        $offset = 6 + (16 * $Sizes.Count)
        for ($i = 0; $i -lt $Sizes.Count; $i++) {
            $sz = $Sizes[$i]
            $bytes = $frames[$i]
            $w = if ($sz -ge 256) { [byte]0 } else { [byte]$sz }
            $h = if ($sz -ge 256) { [byte]0 } else { [byte]$sz }
            $bw.Write($w)
            $bw.Write($h)
            $bw.Write([byte]0)
            $bw.Write([byte]0)
            $bw.Write([uint16]1)
            $bw.Write([uint16]32)
            $bw.Write([uint32]$bytes.Length)
            $bw.Write([uint32]$offset)
            $offset += $bytes.Length
        }

        for ($i = 0; $i -lt $frames.Count; $i++) {
            $bw.Write($frames[$i])
        }
    } finally {
        $bw.Dispose()
        $fs.Dispose()
    }
}

Write-Host "Generating multi-size icon..."
New-PngInIco -PngPath $IconPng -DestIcoPath $IcoPath -Sizes @(16, 32, 48, 256)

$BridgeFiles = @(
    "tachimeowmi_sync_bridge.py",
    "sync_merger.py",
    "drive_client.py",
    "suwayomi_client.py"
)

$CscArgs = @(
    "/nologo",
    "/target:winexe",
    "/optimize+",
    "/platform:anycpu",
    "/out:$OutFile",
    "/win32icon:$IcoPath",
    "/r:System.dll",
    "/r:System.Drawing.dll",
    "/r:System.Windows.Forms.dll",
    "/r:System.Net.Http.dll",
    "/r:System.IO.Compression.dll",
    "/r:System.IO.Compression.FileSystem.dll",
    "/r:System.Web.Extensions.dll"
)

foreach ($f in $BridgeFiles) {
    $full = Join-Path $BridgeDir $f
    if (-not (Test-Path $full)) {
        throw "Bridge file missing: $full"
    }
    $CscArgs += "/resource:$full,$f"
}
$CscArgs += $SourceCs

Write-Host "Compiling $OutFile..."
& $CscExe @CscArgs
$ExitCode = $LASTEXITCODE
Remove-Item -Path $IcoPath -Force -ErrorAction SilentlyContinue
if ($ExitCode -ne 0) {
    throw "csc.exe failed with exit code $ExitCode"
}

Write-Host "Built: $OutFile ($((Get-Item $OutFile).Length) bytes)"
