@echo off
rem Installs or upgrades the HyperQ Upload Agent. Windows asks for administrator approval.
rem Options are passed to install.ps1, for example: install.cmd -NoBrowser
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0install.ps1" %*
if errorlevel 1 pause
