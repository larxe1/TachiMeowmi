param(
    [Alias("OutFile")]
    [string]$OutputPath = "D:\DevTools\suwayomi\TachiMeowmi.exe"
)

$ErrorActionPreference = "Stop"

$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$RepoRoot = (Resolve-Path (Join-Path $ScriptDir "..\..")).Path
$BridgeDir = Join-Path $RepoRoot "tools\windows-sync-bridge"
$WebUiDir = Join-Path $RepoRoot "desktop-webui"
$SourceCs = Join-Path $ScriptDir "TachiMeowmiLauncher.cs"
$VersionJsonPath = Join-Path $RepoRoot "version.json"
$IconPng = Join-Path $RepoRoot "app\src\main\res\mipmap-xxxhdpi\ic_launcher.png"
$CscExe = "C:\Windows\Microsoft.NET\Framework64\v4.0.30319\csc.exe"

if (-not (Test-Path $CscExe)) {
    throw "csc.exe not found at $CscExe"
}
if (-not (Test-Path $IconPng)) {
    throw "Icon PNG not found at $IconPng"
}
if (-not (Test-Path $WebUiDir)) {
    throw "WebUI directory not found at $WebUiDir"
}

foreach ($reqFile in @("index.html", "styles.css", "js\app.js")) {
    $reqPath = Join-Path $WebUiDir $reqFile
    if (-not (Test-Path $reqPath)) {
        throw "Required WebUI file missing: $reqPath"
    }
}

$TempDir = if (Test-Path "D:\DevTools\temp") { "D:\DevTools\temp" } else { $env:TEMP }
New-Item -ItemType Directory -Path $TempDir -Force | Out-Null
$IcoPath = Join-Path $TempDir "tachimeowmi-launcher.ico"
$WebUiZip = Join-Path $TempDir "desktop-webui.zip"
$BuiltInOAuthCs = Join-Path $TempDir "BuiltInOAuthConfig.g.cs"
$BuiltInVersionCs = Join-Path $TempDir "AppVersionInfo.g.cs"
$PlaceholderClientId = "YOUR_DESKTOP_OAUTH_CLIENT_ID.apps.googleusercontent.com"

function ConvertTo-CSharpStringLiteral {
    param([string]$Value)
    if ($null -eq $Value) { return "" }
    return $Value.Replace('\', '\\').Replace('"', '\"').Replace("`r", "").Replace("`n", "")
}

function Resolve-AppVersionInfo {
    $version = "1.0.3"
    $build = 8
    if (Test-Path $VersionJsonPath) {
        try {
            $meta = Get-Content -Path $VersionJsonPath -Raw | ConvertFrom-Json
            $rawVersion = ([string]$meta.version).Trim()
            if ($rawVersion.StartsWith("v") -or $rawVersion.StartsWith("V")) {
                $rawVersion = $rawVersion.Substring(1).Trim()
            }
            if (-not [string]::IsNullOrWhiteSpace($rawVersion)) {
                $version = $rawVersion
            }
            $parsedBuild = 0
            if ($null -ne $meta.build -and [int]::TryParse(([string]$meta.build), [ref]$parsedBuild) -and $parsedBuild -gt 0) {
                $build = $parsedBuild
            } elseif ($null -ne $meta.versionCode -and [int]::TryParse(([string]$meta.versionCode), [ref]$parsedBuild) -and $parsedBuild -gt 0) {
                $build = $parsedBuild
            }
        } catch {
            # Keep safe fallback defaults.
        }
    }
    return @{
        Version = $version
        Build = $build
    }
}

function Resolve-BuiltInDesktopOAuth {
    $cid = ""
    $csec = ""

    $oauthPropsPath = Join-Path $RepoRoot "oauth.properties"
    if (Test-Path $oauthPropsPath) {
        foreach ($line in (Get-Content -Path $oauthPropsPath)) {
            if ($line -match '^\s*googleDesktopClientId\s*=\s*(.*)$') {
                $cid = $matches[1].Trim()
            } elseif ($line -match '^\s*googleDesktopClientSecret\s*=\s*(.*)$') {
                $csec = $matches[1].Trim()
            }
        }
    }

    if ([string]::IsNullOrWhiteSpace($cid) -or ($cid -eq $PlaceholderClientId)) {
        $cfgPath = Join-Path $env:LOCALAPPDATA "TachiMeowmi\sync-bridge\config.json"
        if (Test-Path $cfgPath) {
            try {
                $cfg = Get-Content -Path $cfgPath -Raw | ConvertFrom-Json
                $candidateId = ([string]$cfg.googleClientId).Trim()
                $candidateSecret = ([string]$cfg.googleClientSecret).Trim()
                if (-not [string]::IsNullOrWhiteSpace($candidateId) -and ($candidateId -ne $PlaceholderClientId)) {
                    $cid = $candidateId
                    $csec = $candidateSecret
                }
            } catch {
                # Ignore invalid local config JSON.
            }
        }
    }

    if ([string]::IsNullOrWhiteSpace($cid) -or ($cid -eq $PlaceholderClientId)) {
        $envId = ([string]$env:GOOGLE_DESKTOP_CLIENT_ID).Trim()
        $envSecret = ([string]$env:GOOGLE_DESKTOP_CLIENT_SECRET).Trim()
        if (-not [string]::IsNullOrWhiteSpace($envId) -and ($envId -ne $PlaceholderClientId)) {
            $cid = $envId
            $csec = $envSecret
        }
    }

    if ([string]::IsNullOrWhiteSpace($cid) -or ($cid -eq $PlaceholderClientId)) {
        $cid = ""
        $csec = ""
    }

    return @{
        ClientId = $cid
        ClientSecret = $csec
        Embedded = (-not [string]::IsNullOrWhiteSpace($cid))
    }
}

$OutParent = Split-Path -Parent $OutputPath
if (-not [string]::IsNullOrWhiteSpace($OutParent) -and -not (Test-Path $OutParent)) {
    New-Item -ItemType Directory -Path $OutParent -Force | Out-Null
}

Add-Type -AssemblyName System.Drawing
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem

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

function New-WebUiZip {
    param(
        [string]$SourceDir,
        [string]$DestZipPath
    )

    if (Test-Path $DestZipPath) {
        Remove-Item -Path $DestZipPath -Force
    }

    $resolvedRoot = (Resolve-Path $SourceDir).Path.TrimEnd('\', '/')
    $rootPrefixLen = $resolvedRoot.Length + 1
    $files = Get-ChildItem -Path $resolvedRoot -Recurse -File

    $zip = [System.IO.Compression.ZipFile]::Open($DestZipPath, [System.IO.Compression.ZipArchiveMode]::Create)
    $count = 0
    try {
        foreach ($file in $files) {
            $rel = $file.FullName.Substring($rootPrefixLen).Replace('\', '/')
            $segments = $rel.Split('/')
            if ($segments -contains "tests") {
                continue
            }
            if ($rel.StartsWith(".")) {
                continue
            }
            [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
                $zip,
                $file.FullName,
                $rel,
                [System.IO.Compression.CompressionLevel]::Optimal
            ) | Out-Null
            $count++
        }
    } finally {
        $zip.Dispose()
    }

    return $count
}

$BridgeFiles = @(
    "tachimeowmi_sync_bridge.py",
    "sync_merger.py",
    "drive_client.py",
    "suwayomi_client.py"
)

try {
    Write-Host "Generating multi-size icon..."
    New-PngInIco -PngPath $IconPng -DestIcoPath $IcoPath -Sizes @(16, 32, 48, 256)

    Write-Host "Packaging desktop-webui into $WebUiZip (excluding tests/)..."
    $webUiCount = New-WebUiZip -SourceDir $WebUiDir -DestZipPath $WebUiZip
    Write-Host "Packaged $webUiCount WebUI file(s)."

    $versionInfo = Resolve-AppVersionInfo
    $escVer = ConvertTo-CSharpStringLiteral -Value $versionInfo.Version
    $buildNum = [int]$versionInfo.Build
    $generatedVersionCs = @"
namespace TachiMeowmiLauncher
{
    internal static class BuiltInAppVersion
    {
        public const string Version = "$escVer";
        public const int Build = $buildNum;
    }
}
"@
    [System.IO.File]::WriteAllText($BuiltInVersionCs, $generatedVersionCs, [System.Text.UTF8Encoding]::new($false))
    Write-Host "App version: $($versionInfo.Version) (build $buildNum)"

    $oauth = Resolve-BuiltInDesktopOAuth
    $escId = ConvertTo-CSharpStringLiteral -Value $oauth.ClientId
    $escSec = ConvertTo-CSharpStringLiteral -Value $oauth.ClientSecret
    $generatedCs = @"
namespace TachiMeowmiLauncher
{
    internal static class BuiltInOAuthConfig
    {
        public const string DesktopClientId = "$escId";
        public const string DesktopClientSecret = "$escSec";
    }
}
"@
    [System.IO.File]::WriteAllText($BuiltInOAuthCs, $generatedCs, [System.Text.UTF8Encoding]::new($false))
    if ($oauth.Embedded) {
        Write-Host "Built-in Desktop OAuth: embedded"
    } else {
        Write-Host "Built-in Desktop OAuth: not embedded"
    }

    $CscArgs = @(
        "/nologo",
        "/target:winexe",
        "/optimize+",
        "/platform:anycpu",
        "/d:HAS_APP_VERSION_INFO",
        "/out:$OutputPath",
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
    $CscArgs += "/resource:$WebUiZip,desktop-webui.zip"
    $CscArgs += $SourceCs
    $CscArgs += $BuiltInOAuthCs
    $CscArgs += $BuiltInVersionCs

    Write-Host "Compiling $OutputPath..."
    & $CscExe @CscArgs
    $ExitCode = $LASTEXITCODE
    if ($ExitCode -ne 0) {
        throw "csc.exe failed with exit code $ExitCode"
    }

    Write-Host "Built: $OutputPath ($((Get-Item $OutputPath).Length) bytes)"
} finally {
    Remove-Item -Path $IcoPath -Force -ErrorAction SilentlyContinue
    Remove-Item -Path $WebUiZip -Force -ErrorAction SilentlyContinue
    Remove-Item -Path $BuiltInOAuthCs -Force -ErrorAction SilentlyContinue
    Remove-Item -Path $BuiltInVersionCs -Force -ErrorAction SilentlyContinue
}
