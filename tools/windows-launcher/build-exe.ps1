param(
    [Alias("OutFile")]
    [string]$OutputPath = "D:\DevTools\suwayomi\TachiMeowmi.exe",
    [string]$WebView2Package,
    [switch]$DesktopTest,
    [switch]$NoEmbeddedOAuth
)

$ErrorActionPreference = "Stop"

if ($DesktopTest -and (-not $PSBoundParameters.ContainsKey("OutputPath") -or
    (Test-Path -LiteralPath $OutputPath) -or
    [IO.Path]::GetFileName($OutputPath) -notlike "*.test.exe")) {
    throw "DesktopTest requires an unused, explicit *.test.exe output path."
}
if ($NoEmbeddedOAuth -and (-not $PSBoundParameters.ContainsKey("OutputPath") -or
    (Test-Path -LiteralPath $OutputPath))) {
    throw "NoEmbeddedOAuth requires a new, explicit output path."
}

$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$RepoRoot = (Resolve-Path (Join-Path $ScriptDir "..\..")).Path
$BridgeDir = Join-Path $RepoRoot "tools\windows-sync-bridge"
$WebUiDir = Join-Path $RepoRoot "desktop-webui"
$SourceCs = Join-Path $ScriptDir "TachiMeowmiLauncher.cs"
$VersionJsonPath = Join-Path $RepoRoot "version.json"
$IconIco = Join-Path $ScriptDir "tachimeowmi.ico"
$CscExe = "C:\Windows\Microsoft.NET\Framework64\v4.0.30319\csc.exe"

# Framework csc needs the unified Windows metadata for the WinRT async extensions.
# Use an existing SDK at build time only. OCR itself runs with the installed Windows language packs.
$KitsRoot = (Get-ItemProperty "HKLM:\SOFTWARE\Microsoft\Windows Kits\Installed Roots" -ErrorAction SilentlyContinue).KitsRoot10
if (!$KitsRoot) { $KitsRoot = Join-Path ${env:ProgramFiles(x86)} "Windows Kits\10" }
$WindowsMetadata = Get-ChildItem (Join-Path $KitsRoot "UnionMetadata\10.*\Windows.winmd") -File -ErrorAction SilentlyContinue |
    Sort-Object { [version]$_.Directory.Name } -Descending | Select-Object -First 1
if (!$WindowsMetadata) {
    throw "Windows SDK 10 UnionMetadata\10.*\Windows.winmd is required to build Windows OCR."
}

if (-not (Test-Path $CscExe)) {
    throw "csc.exe not found at $CscExe"
}
if (-not (Test-Path $IconIco)) {
    throw "App icon not found at $IconIco"
}
if (-not (Test-Path $WebUiDir)) {
    throw "WebUI directory not found at $WebUiDir"
}

foreach ($reqFile in @("index.html", "styles.css", "js\app.js", "js\text-lens.js")) {
    $reqPath = Join-Path $WebUiDir $reqFile
    if (-not (Test-Path $reqPath)) {
        throw "Required WebUI file missing: $reqPath"
    }
}

$TempDir = if (Test-Path "D:\DevTools\temp") { "D:\DevTools\temp" } else { $env:TEMP }
$TempDir = Join-Path $TempDir ("tm-build-" + [Guid]::NewGuid().ToString("N"))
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
    $sbUrl = ""
    $sbKey = ""

    $oauthPropsPath = Join-Path $RepoRoot "oauth.properties"
    if (Test-Path $oauthPropsPath) {
        foreach ($line in (Get-Content -Path $oauthPropsPath)) {
            if ($line -match '^\s*googleDesktopClientId\s*=\s*(.*)$') {
                $cid = $matches[1].Trim()
            } elseif ($line -match '^\s*googleDesktopClientSecret\s*=\s*(.*)$') {
                $csec = $matches[1].Trim()
            } elseif ($line -match '^\s*supabaseUrl\s*=\s*(.*)$') {
                $sbUrl = $matches[1].Trim()
            } elseif ($line -match '^\s*supabasePublishableKey\s*=\s*(.*)$') {
                $sbKey = $matches[1].Trim()
            }
        }
    }

    if ([string]::IsNullOrWhiteSpace($sbUrl)) {
        $sbUrl = ([string]$env:TACHIMEOWMI_SUPABASE_URL).Trim()
    }
    if ([string]::IsNullOrWhiteSpace($sbKey)) {
        $sbKey = ([string]$env:TACHIMEOWMI_SUPABASE_PUBLISHABLE_KEY).Trim()
    }
    if ([string]::IsNullOrWhiteSpace($sbUrl) -or [string]::IsNullOrWhiteSpace($sbKey)) {
        $sbUrl = ""
        $sbKey = ""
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
        SupabaseUrl = $sbUrl
        SupabasePublishableKey = $sbKey
        SupabaseConfigured = (-not [string]::IsNullOrWhiteSpace($sbUrl) -and -not [string]::IsNullOrWhiteSpace($sbKey))
    }
}

$OutParent = Split-Path -Parent $OutputPath
if (-not [string]::IsNullOrWhiteSpace($OutParent) -and -not (Test-Path $OutParent)) {
    New-Item -ItemType Directory -Path $OutParent -Force | Out-Null
}

Add-Type -AssemblyName System.Drawing
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem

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

function Get-WebView2Files {
    # Pin both the version and the complete NuGet artifact. No machine-wide install.
    $version = "1.0.4402.50"
    $expected = "CE932A5FC2E49A050839434EEC3D31F8FF0B7CB8E2FFCC79CB541B256F4B1F2B"
    $package = $WebView2Package
    if (-not $package) {
        $package = Join-Path $TempDir "webview2.nupkg"
        $url = "https://api.nuget.org/v3-flatcontainer/microsoft.web.webview2/$version/microsoft.web.webview2.$version.nupkg"
        Invoke-WebRequest -UseBasicParsing -Uri $url -OutFile $package -TimeoutSec 90
    }
    if ((Get-FileHash -LiteralPath $package -Algorithm SHA256).Hash -ne $expected) {
        throw "WebView2 SDK package did not match the pinned SHA-256."
    }
    $zip = [IO.Compression.ZipFile]::OpenRead((Resolve-Path -LiteralPath $package).Path)
    try {
        foreach ($rel in @("lib/net462/Microsoft.Web.WebView2.Core.dll",
            "lib/net462/Microsoft.Web.WebView2.WinForms.dll",
            "runtimes/win-x64/native/WebView2Loader.dll",
            "LICENSE.txt", "NOTICE.txt")) {
            $entry = $zip.GetEntry($rel)
            if (!$entry) { throw "Missing WebView2 package file: $rel" }
            $destination = Join-Path $TempDir $entry.Name
            [IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $destination)
            $destination
        }
    } finally {
        $zip.Dispose()
    }
}

try {
    $sdk = @(Get-WebView2Files)
    Copy-Item -LiteralPath $IconIco -Destination $IcoPath -Force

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

    $oauth = if ($DesktopTest -or $NoEmbeddedOAuth) {
        @{ ClientId = ""; ClientSecret = ""; Embedded = $false; SupabaseUrl = ""; SupabasePublishableKey = ""; SupabaseConfigured = $false }
    } else {
        Resolve-BuiltInDesktopOAuth
    }
    $escId = ConvertTo-CSharpStringLiteral -Value $oauth.ClientId
    $escSec = ConvertTo-CSharpStringLiteral -Value $oauth.ClientSecret
    $escSbUrl = ConvertTo-CSharpStringLiteral -Value $oauth.SupabaseUrl
    $escSbKey = ConvertTo-CSharpStringLiteral -Value $oauth.SupabasePublishableKey
    $generatedCs = @"
namespace TachiMeowmiLauncher
{
    internal static class BuiltInOAuthConfig
    {
        public const string DesktopClientId = "$escId";
        public const string DesktopClientSecret = "$escSec";
        public const string SupabaseUrl = "$escSbUrl";
        public const string SupabasePublishableKey = "$escSbKey";
    }
}
"@
    [System.IO.File]::WriteAllText($BuiltInOAuthCs, $generatedCs, [System.Text.UTF8Encoding]::new($false))
    if ($oauth.Embedded) {
        Write-Host "Built-in Desktop OAuth: embedded"
    } else {
        Write-Host "Built-in Desktop OAuth: not embedded"
    }
    if ($oauth.SupabaseConfigured) {
        Write-Host "Built-in Supabase Live Sync: configured"
    } else {
        Write-Host "Built-in Supabase Live Sync: not configured"
    }

    $target = if ($DesktopTest) { "exe" } else { "winexe" }
    $CscArgs = @(
        "/nologo",
        "/target:$target",
        "/optimize+",
        "/platform:x64",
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
    $CscArgs += "/resource:$IcoPath,tachimeowmi.ico"
    foreach ($lib in $sdk) {
        $name = [IO.Path]::GetFileName($lib)
        if ($name -like "Microsoft.Web.WebView2.*.dll") { $CscArgs += "/r:$lib" }
        $CscArgs += "/resource:$lib,Desktop.$name"
    }
    $CscArgs += "/r:System.Runtime.dll"
    $CscArgs += "/r:System.Runtime.WindowsRuntime.dll"
    $CscArgs += "/r:$($WindowsMetadata.FullName)"
    $CscArgs += Join-Path $ScriptDir "ReaderOcr.cs"
    $CscArgs += Join-Path $ScriptDir "DesktopReaderHost.cs"
    if ($DesktopTest) {
        $CscArgs += "/d:DESKTOP_TEST"
        $CscArgs += "/main:TachiMeowmiLauncher.DesktopReaderTests"
        $CscArgs += Join-Path $ScriptDir "DesktopReaderTests.cs"
    }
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
    Remove-Item -LiteralPath $TempDir -Recurse -Force -ErrorAction SilentlyContinue
}
