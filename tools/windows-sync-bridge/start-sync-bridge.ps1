param(
    [ValidateSet("setup-check", "login", "sync", "daemon", "status")]
    [string]$Command = "sync",
    [int]$Interval = 15,
    [switch]$InitConfig
)

$ErrorActionPreference = "Stop"

$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$EntryPoint = Join-Path $ScriptDir "tachimeowmi_sync_bridge.py"
$StateDir = Join-Path $env:LOCALAPPDATA "TachiMeowmi\sync-bridge"
$ConfigPath = Join-Path $StateDir "config.json"
$ExampleConfigPath = Join-Path $ScriptDir "config.example.json"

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

$PythonExe = Resolve-PythonExe
if (-not $PythonExe) {
    Write-Host "ERROR: Python 3.12+ was not found on PATH and portable python-embed\python.exe is missing."
    Write-Host "Run Start-TachiMeowmi-Windows.bat or Setup-Suwayomi-And-Bridge.ps1 to install portable Python automatically."
    exit 1
}

if ($InitConfig -and -not (Test-Path $ConfigPath)) {
    New-Item -ItemType Directory -Path $StateDir -Force | Out-Null
    Copy-Item -Path $ExampleConfigPath -Destination $ConfigPath -Force
    Write-Host "Created config template at: $ConfigPath"
    Write-Host "Open that file and set googleClientId (and optional googleClientSecret) before running login."
}

$PyArgs = @($EntryPoint, $Command)
if ($Command -eq "daemon") {
    $PyArgs += @("--interval", $Interval.ToString())
}
if ($Command -eq "setup-check" -and $InitConfig) {
    $PyArgs += "--init-config"
}

& $PythonExe @PyArgs
$ExitCode = $LASTEXITCODE
if ($ExitCode -ne 0) {
    exit $ExitCode
}
