@echo off
rem Removes the HyperQ Upload Agent. Add -RemoveData to also delete its settings, token, and upload history.
rem One line, because uninstalling deletes this file while it runs.
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0uninstall.ps1" %* & if errorlevel 1 (pause & exit /b 1) else exit /b 0
