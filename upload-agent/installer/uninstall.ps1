<#
.SYNOPSIS
Removes the HyperQ Upload Agent service and program.

.DESCRIPTION
Stops and removes the HyperQUploadAgent service, its program files, its firewall rule, and its
Apps & features entry. The data folder (settings, API token, and upload history) is kept unless
-RemoveData is given, so a later installation continues where this one stopped.

Windows asks for administrator approval when the script is not already running as administrator.

.PARAMETER RemoveData
Also delete the data folder, including the saved API token and the upload history.
#>
[CmdletBinding()]
param(
    [switch]$RemoveData,
    # Set when the script reruns itself as administrator.
    [switch]$Elevated
)

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'common.ps1')

function Uninstall-Agent {
    $installed = Get-InstalledAgent
    $registered = Get-ItemProperty -Path $UninstallKey -ErrorAction SilentlyContinue
    $folder = $null
    if ($installed) {
        $folder = Split-Path -Parent $installed.Executable
    } elseif ($registered -and $registered.InstallLocation) {
        $folder = $registered.InstallLocation
    }
    $dataFolder = if ($installed -and $installed.DataDir) { $installed.DataDir } else { Get-DefaultDataDir }
    if (-not $installed -and -not $folder) {
        Write-Host "$DisplayName is not installed."
    }

    if ($installed) {
        Write-Host "Removing $DisplayName from $folder"
        if ($installed.State -ne 'Stopped') {
            Write-Step 'Stopping the service...'
            Stop-Service -Name $ServiceName -Force
            (Get-Service -Name $ServiceName).WaitForStatus('Stopped', [TimeSpan]::FromSeconds(30))
        }
        if (Test-Path -LiteralPath $installed.Executable -PathType Leaf) {
            # The agent also removes its event log source.
            $result = Invoke-Agent $installed.Executable @('uninstall')
            if ($result.ExitCode -ne 0) { throw "The service could not be removed: $($result.Output -join ' ')" }
        } else {
            & sc.exe delete $ServiceName | Out-Null
            if ($LASTEXITCODE -ne 0) { throw "The service could not be removed (sc.exe exit code $LASTEXITCODE)." }
        }
        $deadline = (Get-Date).AddSeconds(30)
        while ((Get-Service -Name $ServiceName -ErrorAction SilentlyContinue) -and (Get-Date) -lt $deadline) {
            Start-Sleep -Milliseconds 500
        }
        Write-Step 'Removed the service.'
    }

    Get-NetFirewallRule -Name $FirewallRuleName -ErrorAction SilentlyContinue | Remove-NetFirewallRule
    Remove-Item -Path $UninstallKey -Recurse -Force -ErrorAction SilentlyContinue

    if ($folder -and (Test-Path -LiteralPath $folder -PathType Container)) {
        # Only the files the installer placed there; anything else in the folder is left alone.
        foreach ($name in $ProgramFiles) {
            Remove-Item -LiteralPath (Join-Path $folder $name) -Force -ErrorAction SilentlyContinue
        }
        if (-not (Get-ChildItem -LiteralPath $folder -Force)) {
            Remove-Item -LiteralPath $folder -Force
            Write-Step "Removed $folder."
        } else {
            Write-Step "Kept $folder because it contains other files."
        }
    }

    if (Test-Path -LiteralPath $dataFolder -PathType Container) {
        if ($RemoveData) {
            Remove-Item -LiteralPath $dataFolder -Recurse -Force
            Write-Step "Deleted the data folder $dataFolder."
        } else {
            Write-Step "Kept the data folder $dataFolder (settings, token, and upload history). Use -RemoveData to delete it."
        }
    }
    Write-Host "$DisplayName is uninstalled." -ForegroundColor Green
}

try {
    if ($env:OS -ne 'Windows_NT') { throw 'The upload agent runs on Windows.' }
    if (-not (Test-Administrator)) {
        if ($Elevated) { throw 'Administrator rights were not granted.' }
        $parameters = @{}
        foreach ($name in $PSBoundParameters.Keys) { $parameters[$name] = $PSBoundParameters[$name] }
        $code = Invoke-Elevated $PSCommandPath $parameters
        if ($code -eq 0) {
            Write-Host "$DisplayName is uninstalled." -ForegroundColor Green
        } else {
            Write-Host "Uninstallation did not complete (exit code $code)." -ForegroundColor Red
        }
        exit $code
    }
    Uninstall-Agent
    Exit-Script 0 $false
} catch {
    Write-Host "Uninstallation failed: $($_.Exception.Message)" -ForegroundColor Red
    Exit-Script 1 $Elevated
}
