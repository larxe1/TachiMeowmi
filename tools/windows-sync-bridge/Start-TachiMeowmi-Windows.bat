@echo off
setlocal
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0Setup-Suwayomi-And-Bridge.ps1" %*
set "EXIT_CODE=%ERRORLEVEL%"
if not "%EXIT_CODE%"=="0" (
    echo.
    echo TachiMeowmi Windows setup or sync exited with code %EXIT_CODE%.
    pause
)
exit /b %EXIT_CODE%
