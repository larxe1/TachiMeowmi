# Offline checks for the MangaDex Follows part of the launcher. Builds a small separate test program
# from the marked part of TachiMeowmiLauncher.cs plus MangaDexRelayTests.cs and runs it.
# No network, no real account, and nothing of the installed application is touched.
# Exits nonzero when a check fails.
$ErrorActionPreference = "Stop"

$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$SourceCs = Join-Path $ScriptDir "TachiMeowmiLauncher.cs"
$TestsCs = Join-Path $ScriptDir "MangaDexRelayTests.cs"
$CscExe = "C:\Windows\Microsoft.NET\Framework64\v4.0.30319\csc.exe"
if (-not (Test-Path $CscExe)) { throw "csc.exe not found at $CscExe" }

$source = [System.IO.File]::ReadAllText($SourceCs)
$region = [regex]::Match($source, "(?s)    // <mangadex-follows>.*?// </mangadex-follows>")
if (-not $region.Success) { throw "The mangadex-follows markers were not found in TachiMeowmiLauncher.cs" }
$tests = [System.IO.File]::ReadAllText($TestsCs)
if (-not $tests.Contains("//__REGION__")) { throw "MangaDexRelayTests.cs has no __REGION__ line" }

$TempRoot = if (Test-Path "D:\DevTools\temp") { "D:\DevTools\temp" } else { $env:TEMP }
$TempDir = Join-Path $TempRoot ("tm-mangadex-test-" + [Guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Path $TempDir -Force | Out-Null
try {
    $combined = Join-Path $TempDir "MangaDexRelayTests.g.cs"
    $exe = Join-Path $TempDir "mangadex-relay.test.exe"
    [System.IO.File]::WriteAllText($combined, $tests.Replace("//__REGION__", $region.Value), [System.Text.UTF8Encoding]::new($false))
    & $CscExe /nologo /target:exe "/out:$exe" /r:System.dll /r:System.Web.Extensions.dll $combined
    if ($LASTEXITCODE -ne 0) { throw "csc.exe failed with exit code $LASTEXITCODE" }
    & $exe
    $code = $LASTEXITCODE
} finally {
    Remove-Item -LiteralPath $TempDir -Recurse -Force -ErrorAction SilentlyContinue
}
if ($code -ne 0) { throw "MangaDex relay checks failed" }
Write-Host "MangaDex relay checks passed."