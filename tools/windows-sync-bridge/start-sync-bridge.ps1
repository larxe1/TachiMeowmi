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

$PythonCmd = Get-Command python -ErrorAction SilentlyContinue
if (-not $PythonCmd) {
    Write-Host "ERROR: Python 3.12+ was not found on PATH."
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

& $PythonCmd.Source @PyArgs
$ExitCode = $LASTEXITCODE
if ($ExitCode -ne 0) {
    exit $ExitCode
}
