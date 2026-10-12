@echo off
"%SystemRoot%\System32\WindowsPowerShell\v1.0\powershell.exe" -NoLogo -NoProfile -ExecutionPolicy Bypass -File "%~dp0scripts\check.ps1"
set "checkResult=%errorlevel%"
pause
exit /b %checkResult%
