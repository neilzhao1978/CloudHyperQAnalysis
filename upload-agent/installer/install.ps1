<#
.SYNOPSIS
Installs the HyperQ Upload Agent as a Windows service, or upgrades an installed agent in place.

.DESCRIPTION
Copies upload-agent.exe and these scripts to the program folder, installs and starts the
HyperQUploadAgent service, adds HyperQ Upload Agent to Apps & features, and opens the web UI.
If the agent is already installed, it is stopped, its program is replaced, and it is started again;
its settings, upload history, data folder, and web UI address are kept.

Windows asks for administrator approval when the script is not already running as administrator.

.PARAMETER InstallDir
Program folder for a new installation.

.PARAMETER DataDir
Folder for the agent's database, log, and temporary files, for a new installation.

.PARAMETER Listen
Web UI address for a new installation. The default accepts connections from this computer only.
0.0.0.0:9001 opens it to the network and adds a Windows Firewall rule; the UI has no login.

.PARAMETER NoBrowser
Do not open the web UI after installing.

.EXAMPLE
.\install.ps1

.EXAMPLE
.\install.ps1 -InstallDir 'D:\HyperQ\Upload Agent' -DataDir 'D:\HyperQ\UploadAgentData'
#>
[CmdletBinding()]
param(
    [string]$InstallDir = (Join-Path $env:ProgramFiles 'HyperQ Upload Agent'),
    [string]$DataDir,
    [string]$Listen = '127.0.0.1:9001',
    [switch]$NoBrowser,
    # Set when the script reruns itself as administrator.
    [switch]$Elevated
)

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'common.ps1')
# Inside functions $PSBoundParameters is their own, so the script's are kept here.
$ScriptParameters = $PSBoundParameters

function Copy-AgentFile([string]$Destination) {
    New-Item -ItemType Directory -Path $Destination -Force | Out-Null
    foreach ($name in $ProgramFiles) {
        $source = Join-Path $PSScriptRoot $name
        if (-not (Test-Path -LiteralPath $source -PathType Leaf)) { continue }
        $target = Join-Path $Destination $name
        if ((Resolve-Path -LiteralPath $source).Path -eq [IO.Path]::GetFullPath($target)) { continue }
        # The service process can hold the old program briefly after it reports stopped.
        for ($attempt = 1; ; $attempt++) {
            try {
                Copy-Item -LiteralPath $source -Destination $target -Force
                break
            } catch {
                if ($attempt -ge 20) { throw "Cannot replace ${target}: $($_.Exception.Message)" }
                Start-Sleep -Milliseconds 500
            }
        }
        # Files extracted from a downloaded ZIP are marked as coming from the internet.
        Unblock-File -LiteralPath $target -ErrorAction SilentlyContinue
    }
}

function Register-Program([string]$Folder, [string]$Version) {
    $executable = Join-Path $Folder 'upload-agent.exe'
    $powershell = Join-Path $env:SystemRoot 'System32\WindowsPowerShell\v1.0\powershell.exe'
    $uninstall = '"{0}" -NoProfile -ExecutionPolicy Bypass -File "{1}"' -f $powershell, (Join-Path $Folder 'uninstall.ps1')
    $size = [int]([math]::Ceiling((Get-ChildItem -LiteralPath $Folder -File | Measure-Object -Property Length -Sum).Sum / 1KB))
    New-Item -Path $UninstallKey -Force | Out-Null
    $values = [ordered]@{
        DisplayName = $DisplayName; DisplayVersion = $Version; Publisher = 'HyperQ'; DisplayIcon = $executable
        InstallLocation = $Folder; UninstallString = $uninstall; QuietUninstallString = $uninstall
        InstallDate = (Get-Date -Format 'yyyyMMdd')
    }
    foreach ($name in $values.Keys) {
        New-ItemProperty -Path $UninstallKey -Name $name -Value $values[$name] -PropertyType String -Force | Out-Null
    }
    foreach ($name in 'NoModify', 'NoRepair') {
        New-ItemProperty -Path $UninstallKey -Name $name -Value 1 -PropertyType DWord -Force | Out-Null
    }
    New-ItemProperty -Path $UninstallKey -Name EstimatedSize -Value $size -PropertyType DWord -Force | Out-Null
}

# A firewall rule is only needed when the web UI listens beyond this computer.
function Register-FirewallRule([string]$Executable, [string]$ListenAddress) {
    Get-NetFirewallRule -Name $FirewallRuleName -ErrorAction SilentlyContinue | Remove-NetFirewallRule
    if (Test-LoopbackListen $ListenAddress) { return }
    $port = (Split-Listen $ListenAddress).Port
    New-NetFirewallRule -Name $FirewallRuleName -DisplayName "$DisplayName web UI" -Direction Inbound -Action Allow `
        -Protocol TCP -LocalPort $port -Program $Executable -Profile Domain, Private | Out-Null
    Write-Step "Allowed inbound TCP $port in Windows Firewall (domain and private networks)."
}

function Install-Agent {
    if (-not [Environment]::Is64BitOperatingSystem) { throw 'The upload agent needs 64-bit Windows.' }
    $source = Join-Path $PSScriptRoot 'upload-agent.exe'
    if (-not (Test-Path -LiteralPath $source -PathType Leaf)) {
        throw 'upload-agent.exe is not next to this script. Extract the whole ZIP to a folder first, then run install.cmd from there.'
    }
    $result = Invoke-Agent $source @('version')
    $version = ($result.Output -join '').Trim()
    if ($result.ExitCode -ne 0 -or -not $version) { throw "Cannot run ${source}: $($result.Output -join ' ')" }
    $installed = Get-InstalledAgent

    if ($installed) {
        $folder = Split-Path -Parent $installed.Executable
        $previous = 'an earlier version'
        if (Test-Path -LiteralPath $installed.Executable -PathType Leaf) {
            # Version 1.0.0 builds made before the version command print usage instead.
            $result = Invoke-Agent $installed.Executable @('version')
            if ($result.ExitCode -eq 0 -and $result.Output.Count -eq 1) { $previous = $result.Output[0].Trim() }
        }
        Write-Host "Upgrading $DisplayName from $previous to $version in $folder"
        foreach ($name in 'InstallDir', 'DataDir', 'Listen') {
            if ($ScriptParameters.ContainsKey($name)) {
                Write-Warning "-$name applies to new installations only; the installed agent keeps its folders and address. Run uninstall.cmd first to change them (settings and history are kept)."
            }
        }
        if ($installed.State -ne 'Stopped') {
            Write-Step 'Stopping the service...'
            Stop-Service -Name $ServiceName -Force
            (Get-Service -Name $ServiceName).WaitForStatus('Stopped', [TimeSpan]::FromSeconds(30))
        }
        Copy-AgentFile $folder
        $listenAddress = if ($installed.Listen) { $installed.Listen } else { $DefaultListen }
        $dataFolder = if ($installed.DataDir) { $installed.DataDir } else { Get-DefaultDataDir }
    } else {
        $folder = Resolve-FullPath $InstallDir
        $dataFolder = if ($DataDir) { Resolve-FullPath $DataDir } else { Get-DefaultDataDir }
        $listenAddress = $Listen
        Split-Listen $listenAddress | Out-Null
        Write-Host "Installing $DisplayName $version"
        Write-Step "Program: $folder"
        Write-Step "Data:    $dataFolder"
        Copy-AgentFile $folder
        $executable = Join-Path $folder 'upload-agent.exe'
        $result = Invoke-Agent $executable @('-data', $dataFolder, '-listen', $listenAddress, 'install')
        # Warnings, such as a data folder whose access could not be restricted, are worth showing.
        $result.Output | Where-Object { $_ -match '^(warning|upload-agent):' } | ForEach-Object { Write-Warning $_ }
        if ($result.ExitCode -ne 0) { throw 'The service could not be installed.' }
    }

    $executable = Join-Path $folder 'upload-agent.exe'
    Register-Program $folder $version
    Register-FirewallRule $executable $listenAddress
    Write-Step 'Starting the service...'
    Start-Service -Name $ServiceName
    $url = Get-WebUiUrl $listenAddress
    if (-not (Wait-WebUi $url)) {
        Write-Warning "The service started, but its web UI did not answer at $url. See $(Join-Path $dataFolder 'agent.log') and the Application event log."
        return $false
    }
    Write-Host "$DisplayName $version is running. Settings: $url" -ForegroundColor Green
    return $true
}

function Show-Result([int]$Code, [string]$ListenAddress) {
    $installed = Get-InstalledAgent
    $address = if ($installed -and $installed.Listen) { $installed.Listen } else { $ListenAddress }
    $url = Get-WebUiUrl $address
    switch ($Code) {
        0 {
            Write-Host "$DisplayName is installed and running. Settings: $url" -ForegroundColor Green
            if (-not $NoBrowser) { Start-Process $url }
        }
        2 { Write-Host "$DisplayName is installed, but its web UI did not answer at $url." -ForegroundColor Yellow }
        default { Write-Host "Installation did not complete (exit code $Code)." -ForegroundColor Red }
    }
}

# Exit codes: 0 installed and running, 1 failed, 2 installed but the web UI did not answer.
try {
    if ($env:OS -ne 'Windows_NT') { throw 'The upload agent runs on Windows.' }
    if (-not (Test-Administrator)) {
        if ($Elevated) { throw 'Administrator rights were not granted.' }
        $parameters = @{}
        foreach ($name in $PSBoundParameters.Keys) { $parameters[$name] = $PSBoundParameters[$name] }
        $parameters['NoBrowser'] = $true
        $code = Invoke-Elevated $PSCommandPath $parameters
        # Reported and opened from this unelevated session, so the browser does not run as administrator.
        Show-Result $code $Listen
        exit $code
    }
    $code = if (Install-Agent) { 0 } else { 2 }
    if ($Elevated) { Exit-Script $code ($code -ne 0) }
    Show-Result $code $Listen
    exit $code
} catch {
    Write-Host "Installation failed: $($_.Exception.Message)" -ForegroundColor Red
    Exit-Script 1 $Elevated
}
