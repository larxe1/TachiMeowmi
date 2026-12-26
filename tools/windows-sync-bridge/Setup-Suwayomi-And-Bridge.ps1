param(
    [switch]$SkipLaunch,
    [int]$Interval = 15,
    [string]$SuwayomiDir = ""
)

$ErrorActionPreference = "Stop"

$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$StateDir = Join-Path $env:LOCALAPPDATA "TachiMeowmi\sync-bridge"
$ConfigPath = Join-Path $StateDir "config.json"
$TokensPath = Join-Path $StateDir "tokens.json"
$ExampleConfigPath = Join-Path $ScriptDir "config.example.json"
$BridgeScript = Join-Path $ScriptDir "start-sync-bridge.ps1"

$SuwayomiVersion = "v2.4.2373"
$SuwayomiZipUrl = "https://github.com/Suwayomi/Suwayomi-Server/releases/download/$SuwayomiVersion/Suwayomi-Server-$SuwayomiVersion-windows-x64.zip"
$PythonEmbedUrl = "https://www.python.org/ftp/python/3.12.10/python-3.12.10-embed-amd64.zip"
$PlaceholderClientId = "YOUR_DESKTOP_OAUTH_CLIENT_ID.apps.googleusercontent.com"

function Get-DefaultSuwayomiDir {
    if (Test-Path "D:\") {
        return "D:\DevTools\suwayomi"
    }
    return Join-Path $env:LOCALAPPDATA "TachiMeowmi\suwayomi"
}

function Get-TempDir {
    if (Test-Path "D:\DevTools\temp") {
        return "D:\DevTools\temp"
    }
    if (Test-Path "D:\") {
        New-Item -ItemType Directory -Path "D:\DevTools\temp" -Force | Out-Null
        return "D:\DevTools\temp"
    }
    return $env:TEMP
}

function Resolve-PythonExe {
    $SystemPython = Get-Command python -ErrorAction SilentlyContinue
    if ($SystemPython) {
        try {
            $ver = & $SystemPython.Source -c "import sys; print(f'{sys.version_info.major}.{sys.version_info.minor}')" 2>$null
            if ($LASTEXITCODE -eq 0 -and $ver) {
                $parts = $ver.Trim().Split(".")
                if ([int]$parts[0] -gt 3 -or ([int]$parts[0] -eq 3 -and [int]$parts[1] -ge 12)) {
                    return $SystemPython.Source
                }
            }
        } catch {
            # Fall through to portable embeddable Python.
        }
    }

    $EmbedPython = Join-Path $ScriptDir "python-embed\python.exe"
    if (Test-Path $EmbedPython) {
        return $EmbedPython
    }

    return $null
}

function Download-File {
    param(
        [string]$Url,
        [string]$OutFile
    )
    $CurlCmd = Get-Command curl.exe -ErrorAction SilentlyContinue
    if ($CurlCmd) {
        & $CurlCmd.Source -L --fail --ssl-no-revoke -o $OutFile $Url
        if ($LASTEXITCODE -ne 0) {
            throw "Download failed (curl exit code $LASTEXITCODE): $Url"
        }
    } else {
        Invoke-WebRequest -Uri $Url -OutFile $OutFile -UseBasicParsing
    }
}

function Test-SuwayomiGraphQL {
    param([string]$Url)
    try {
        $body = '{"query":"{ __typename }"}'
        $resp = Invoke-RestMethod -Uri $Url -Method Post -ContentType "application/json" -Body $body -TimeoutSec 3
        if ($resp -and $resp.data -and $resp.data.__typename) {
            return $true
        }
    } catch {
        return $false
    }
    return $false
}

function Ensure-SuwayomiInstalled {
    param([string]$TargetDir)
    $LauncherBat = Join-Path $TargetDir "Suwayomi Launcher.bat"
    $ServerJar = Join-Path $TargetDir "bin\Suwayomi-Server.jar"
    if ((Test-Path $LauncherBat) -and (Test-Path $ServerJar)) {
        Write-Host "Suwayomi-Server is already installed at: $TargetDir"
        return
    }

    $TempDir = Get-TempDir
    $ZipPath = Join-Path $TempDir "Suwayomi-Server-$SuwayomiVersion-windows-x64.zip"
    $ExtractDir = Join-Path $TempDir "suwayomi-setup-extract"

    Write-Host "Downloading Suwayomi-Server $SuwayomiVersion (~328 MB)..."
    Download-File -Url $SuwayomiZipUrl -OutFile $ZipPath

    if (Test-Path $ExtractDir) {
        Remove-Item -Path $ExtractDir -Recurse -Force
    }
    Write-Host "Extracting Suwayomi-Server to $TargetDir..."
    Expand-Archive -Path $ZipPath -DestinationPath $ExtractDir -Force

    $ParentDir = Split-Path -Parent $TargetDir
    if (-not (Test-Path $ParentDir)) {
        New-Item -ItemType Directory -Path $ParentDir -Force | Out-Null
    }
    if (Test-Path $TargetDir) {
        Remove-Item -Path $TargetDir -Recurse -Force
    }

    $TopItems = Get-ChildItem -Path $ExtractDir
    if ($TopItems.Count -eq 1 -and $TopItems[0].PSIsContainer) {
        Move-Item -Path $TopItems[0].FullName -Destination $TargetDir
        Remove-Item -Path $ExtractDir -Recurse -Force
    } else {
        Move-Item -Path $ExtractDir -Destination $TargetDir
    }

    Remove-Item -Path $ZipPath -Force
    Write-Host "Installed Suwayomi-Server $SuwayomiVersion at: $TargetDir"
}

function Ensure-PythonAvailable {
    $Existing = Resolve-PythonExe
    if ($Existing) {
        Write-Host "Using Python: $Existing"
        return $Existing
    }

    $TempDir = Get-TempDir
    $ZipPath = Join-Path $TempDir "python-3.12.10-embed-amd64.zip"
    $EmbedDir = Join-Path $ScriptDir "python-embed"

    Write-Host "Python 3.12+ not found. Downloading portable Python 3.12..."
    Download-File -Url $PythonEmbedUrl -OutFile $ZipPath

    if (Test-Path $EmbedDir) {
        Remove-Item -Path $EmbedDir -Recurse -Force
    }
    New-Item -ItemType Directory -Path $EmbedDir -Force | Out-Null
    Expand-Archive -Path $ZipPath -DestinationPath $EmbedDir -Force
    Remove-Item -Path $ZipPath -Force

    $EmbedExe = Join-Path $EmbedDir "python.exe"
    if (-not (Test-Path $EmbedExe)) {
        throw "Portable Python extraction did not produce $EmbedExe"
    }
    Write-Host "Installed portable Python at: $EmbedExe"
    return $EmbedExe
}

function Ensure-LocalConfig {
    param([switch]$PromptIfMissing)

    New-Item -ItemType Directory -Path $StateDir -Force | Out-Null
    if (-not (Test-Path $ConfigPath)) {
        Copy-Item -Path $ExampleConfigPath -Destination $ConfigPath -Force
        Write-Host "Created local config at: $ConfigPath"
    }

    $ConfigText = Get-Content -Path $ConfigPath -Raw
    $Config = $ConfigText | ConvertFrom-Json

    $NeedsClientId = [string]::IsNullOrWhiteSpace($Config.googleClientId) -or ($Config.googleClientId -eq $PlaceholderClientId)
    if ($NeedsClientId -and $PromptIfMissing) {
        Write-Host ""
        Write-Host "Google Cloud Desktop OAuth setup (one-time, saved privately in %LOCALAPPDATA%):"
        Write-Host "Use the Desktop App Client ID and Client Secret from your TachiMeowmi Sync project."
        $EnteredId = (Read-Host "Paste Desktop OAuth Client ID").Trim()
        $EnteredSecret = (Read-Host "Paste Desktop OAuth Client Secret (leave blank if none)").Trim()

        if ([string]::IsNullOrWhiteSpace($EnteredId)) {
            throw "Desktop OAuth Client ID cannot be empty."
        }

        $Config.googleClientId = $EnteredId
        $Config.googleClientSecret = $EnteredSecret

        $JsonOut = $Config | ConvertTo-Json -Depth 5
        [System.IO.File]::WriteAllText($ConfigPath, $JsonOut, [System.Text.UTF8Encoding]::new($false))
        Write-Host "Saved credentials privately to: $ConfigPath"
    }

    return $Config
}

if ([string]::IsNullOrWhiteSpace($SuwayomiDir)) {
    $SuwayomiDir = Get-DefaultSuwayomiDir
}

Ensure-SuwayomiInstalled -TargetDir $SuwayomiDir
Ensure-PythonAvailable | Out-Null
$Config = Ensure-LocalConfig -PromptIfMissing:(-not $SkipLaunch)

if ($SkipLaunch) {
    Write-Host "Setup complete (-SkipLaunch specified)."
    exit 0
}

$BaseUrl = if ([string]::IsNullOrWhiteSpace($Config.suwayomiUrl)) {
    "http://127.0.0.1:4567"
} else {
    $Config.suwayomiUrl.TrimEnd("/")
}
$GraphQlUrl = "$BaseUrl/api/graphql"

if (-not (Test-SuwayomiGraphQL -Url $GraphQlUrl)) {
    $LauncherBat = Join-Path $SuwayomiDir "Suwayomi Launcher.bat"
    Write-Host "Starting Suwayomi-Server from $SuwayomiDir..."
    Start-Process -FilePath $LauncherBat -WorkingDirectory $SuwayomiDir | Out-Null

    $Ready = $false
    for ($i = 0; $i -lt 45; $i++) {
        Start-Sleep -Seconds 1
        if (Test-SuwayomiGraphQL -Url $GraphQlUrl) {
            $Ready = $true
            break
        }
    }
    if (-not $Ready) {
        Write-Host "WARNING: Suwayomi-Server did not respond on $GraphQlUrl within 45 seconds."
        Write-Host "If the Suwayomi Launcher window opened, click Start there and wait for it to load."
    } else {
        Write-Host "Suwayomi-Server is live at $BaseUrl"
    }
} else {
    Write-Host "Suwayomi-Server is already running at $BaseUrl"
}

if (-not (Test-Path $TokensPath)) {
    Write-Host ""
    Write-Host "Starting one-time Google Drive sign-in (your browser will open)..."
    & $BridgeScript -Command login
    if ($LASTEXITCODE -ne 0) {
        exit $LASTEXITCODE
    }
}

Write-Host ""
Write-Host "Starting TachiMeowmi Windows Sync Bridge (every $Interval minutes; press Ctrl+C to stop)..."
& $BridgeScript -Command daemon -Interval $Interval
if ($LASTEXITCODE -ne 0) {
    exit $LASTEXITCODE
}
