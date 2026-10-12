# Shared by install.ps1 and uninstall.ps1. Runs on Windows PowerShell 5.1 and PowerShell 7.
$ServiceName = 'HyperQUploadAgent'
$DisplayName = 'HyperQ Upload Agent'
$UninstallKey = 'HKLM:\SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall\HyperQUploadAgent'
$FirewallRuleName = 'HyperQUploadAgent-WebUI'
# Files the installer places in the program folder; uninstall removes exactly these.
$ProgramFiles = @('upload-agent.exe', 'install.cmd', 'install.ps1', 'uninstall.cmd', 'uninstall.ps1', 'common.ps1', 'README.txt')

function Test-Administrator {
    $identity = [Security.Principal.WindowsIdentity]::GetCurrent()
    return ([Security.Principal.WindowsPrincipal]$identity).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
}

# Quotes one argument for a Windows command line, following the CommandLineToArgvW rules.
function Format-Argument([string]$Value) {
    if ($Value -ne '' -and $Value -notmatch '[\s"]') { return $Value }
    $escaped = $Value -replace '(\\*)"', '$1$1\"' -replace '(\\+)$', '$1$1'
    return '"' + $escaped + '"'
}

# Builds the arguments that rerun a script with the same parameters, marked as the elevated copy.
function Get-ElevatedArgumentList([string]$ScriptPath, [System.Collections.IDictionary]$Parameters) {
    $arguments = @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', (Format-Argument $ScriptPath))
    foreach ($name in @($Parameters.Keys | Sort-Object)) {
        $value = $Parameters[$name]
        if ($name -eq 'Elevated') { continue }
        if ($value -is [System.Management.Automation.SwitchParameter] -or $value -is [bool]) {
            if ([bool]$value) { $arguments += "-$name" }
        } else {
            $arguments += "-$name"
            $arguments += (Format-Argument ([string]$value))
        }
    }
    return $arguments + '-Elevated'
}

# Reruns a script as administrator (Windows shows its approval prompt), waits, and returns its exit code.
function Invoke-Elevated([string]$ScriptPath, [System.Collections.IDictionary]$Parameters) {
    $shell = [Diagnostics.Process]::GetCurrentProcess().MainModule.FileName
    try {
        $process = Start-Process -FilePath $shell -Verb RunAs -Wait -PassThru `
            -ArgumentList (Get-ElevatedArgumentList $ScriptPath $Parameters)
    } catch {
        throw 'Administrator approval is required. Run the script again and choose Yes when Windows asks.'
    }
    return $process.ExitCode
}

# Splits a command line into arguments with the CommandLineToArgvW rules, which Go's service manager
# follows when it writes the service command line: backslashes are literal unless they precede a quote.
function Split-CommandLine([string]$CommandLine) {
    $arguments = New-Object System.Collections.Generic.List[string]
    $current = New-Object System.Text.StringBuilder
    $quoted = $false
    $started = $false
    $i = 0
    while ($i -lt $CommandLine.Length) {
        $character = $CommandLine[$i]
        if ($character -eq [char]'\') {
            $count = 0
            while ($i -lt $CommandLine.Length -and $CommandLine[$i] -eq [char]'\') { $count++; $i++ }
            if ($i -lt $CommandLine.Length -and $CommandLine[$i] -eq [char]'"') {
                [void]$current.Append([char]'\', [int][math]::Floor($count / 2))
                if ($count % 2 -eq 1) { [void]$current.Append([char]'"'); $i++ }
            } else {
                [void]$current.Append([char]'\', $count)
            }
            $started = $true
        } elseif ($character -eq [char]'"') {
            $quoted = -not $quoted
            $started = $true
            $i++
        } elseif (-not $quoted -and ($character -eq [char]' ' -or $character -eq [char]"`t")) {
            if ($started) { $arguments.Add($current.ToString()); [void]$current.Clear(); $started = $false }
            $i++
        } else {
            [void]$current.Append($character)
            $started = $true
            $i++
        }
    }
    if ($started) { $arguments.Add($current.ToString()) }
    return , $arguments.ToArray()
}

# Reads the program, data folder, and web UI address from an installed agent's service command line.
function ConvertFrom-ServiceCommandLine([string]$CommandLine) {
    $arguments = Split-CommandLine $CommandLine
    $agent = [ordered]@{ Executable = $arguments[0]; DataDir = $null; Listen = $null }
    $fields = @{ data = 'DataDir'; listen = 'Listen' }
    for ($i = 1; $i -lt $arguments.Count; $i++) {
        # Go's flag package accepts -name value, -name=value, and the same with two dashes.
        if ($arguments[$i] -match '^--?(data|listen)=(.*)$') {
            $agent[$fields[$Matches[1]]] = $Matches[2]
        } elseif ($arguments[$i] -match '^--?(data|listen)$' -and $i + 1 -lt $arguments.Count) {
            $agent[$fields[$Matches[1]]] = $arguments[$i + 1]
            $i++
        }
    }
    return [pscustomobject]$agent
}

function Get-InstalledAgent {
    $service = Get-CimInstance -ClassName Win32_Service -Filter "Name='$ServiceName'" -ErrorAction SilentlyContinue
    if (-not $service) { return $null }
    $agent = ConvertFrom-ServiceCommandLine $service.PathName
    $agent | Add-Member -NotePropertyName State -NotePropertyValue $service.State
    return $agent
}

# The agent's defaults, used when its command line does not name them.
function Get-DefaultDataDir { return (Join-Path $env:ProgramData $ServiceName) }
$DefaultListen = '127.0.0.1:9001'

function Split-Listen([string]$Listen) {
    if ($Listen -notmatch '^(?:\[(?<host>[^\]]*)\]|(?<host>[^:]*)):(?<port>\d{1,5})$') {
        throw "Use -Listen host:port, such as 127.0.0.1:9001 or 0.0.0.0:9001 (got '$Listen')."
    }
    $port = [int]$Matches['port']
    if ($port -lt 1 -or $port -gt 65535) { throw "The port in -Listen must be 1-65535 (got '$Listen')." }
    return [pscustomobject]@{ Host = $Matches['host']; Port = $port }
}

function Test-LoopbackListen([string]$Listen) {
    $address = Split-Listen $Listen
    return $address.Host -eq 'localhost' -or $address.Host -match '^127\.' -or $address.Host -eq '::1'
}

# The address a browser on this computer uses to open the web UI.
function Get-WebUiUrl([string]$Listen) {
    $address = Split-Listen $Listen
    $hostName = $address.Host
    if ($hostName -eq '' -or $hostName -eq '0.0.0.0' -or $hostName -eq '::' -or (Test-LoopbackListen $Listen)) {
        $hostName = 'localhost'
    } elseif ($hostName.Contains(':')) {
        $hostName = "[$hostName]"
    }
    return "http://${hostName}:$($address.Port)/"
}

function Wait-WebUi([string]$Url, [int]$Seconds = 30) {
    $deadline = (Get-Date).AddSeconds($Seconds)
    while ((Get-Date) -lt $deadline) {
        try {
            $response = Invoke-WebRequest -Uri ($Url + 'api/status') -UseBasicParsing -TimeoutSec 3
            if ($response.StatusCode -eq 200) { return $true }
        } catch {
            Start-Sleep -Milliseconds 500
        }
    }
    return $false
}

function Write-Step([string]$Message) { Write-Host "  $Message" }

# A full path without a trailing backslash, which would escape the closing quote of a quoted argument.
function Resolve-FullPath([string]$Path) {
    $full = [IO.Path]::GetFullPath($Path)
    if ($full.Length -gt 3) { $full = $full.TrimEnd('\') }
    return $full
}

# Runs upload-agent.exe and returns its exit code and output. Windows PowerShell 5.1 turns a program's
# redirected error output into terminating errors under ErrorActionPreference Stop, so it is relaxed here.
function Invoke-Agent([string]$Executable, [string[]]$Arguments) {
    $preference = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $output = @(& $Executable @Arguments 2>&1 | ForEach-Object { "$_" })
        $code = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $preference
    }
    return [pscustomobject]@{ ExitCode = $code; Output = $output }
}

# Keeps the elevated window open after a failure so its messages can be read.
function Exit-Script([int]$Code, [bool]$Pause) {
    if ($Pause) {
        Write-Host ''
        Read-Host 'Press Enter to close this window' | Out-Null
    }
    exit $Code
}
