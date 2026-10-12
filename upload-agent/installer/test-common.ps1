# Checks the installer's pure helpers. Run with PowerShell 7 on any OS, or Windows PowerShell 5.1:
#   pwsh -NoProfile -File upload-agent/installer/test-common.ps1
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'common.ps1')
$failures = 0

function Assert-Equal($Actual, $Expected, [string]$Name) {
    $actualText = ($Actual | ForEach-Object { "[$_]" }) -join ' '
    $expectedText = ($Expected | ForEach-Object { "[$_]" }) -join ' '
    if ($actualText -ceq $expectedText) { return }
    Write-Host "FAIL $Name`n  expected $expectedText`n  actual   $actualText" -ForegroundColor Red
    $script:failures++
}

function Assert-Failure([scriptblock]$Block, [string]$Name) {
    try { & $Block | Out-Null } catch { return }
    Write-Host "FAIL $Name did not throw" -ForegroundColor Red
    $script:failures++
}

# Command lines as Go's service manager writes them (EscapeArg on the program and each argument).
$agent = ConvertFrom-ServiceCommandLine '"C:\Program Files\HyperQ Upload Agent\upload-agent.exe" -data C:\ProgramData\HyperQUploadAgent -listen 127.0.0.1:9001'
Assert-Equal $agent.Executable 'C:\Program Files\HyperQ Upload Agent\upload-agent.exe' 'program with spaces'
Assert-Equal $agent.DataDir 'C:\ProgramData\HyperQUploadAgent' 'data folder'
Assert-Equal $agent.Listen '127.0.0.1:9001' 'listen address'
$agent = ConvertFrom-ServiceCommandLine 'D:\Agent\upload-agent.exe -data "D:\Agent Data\\" -listen=0.0.0.0:9001'
Assert-Equal $agent.DataDir 'D:\Agent Data\' 'quoted folder with a trailing backslash'
Assert-Equal $agent.Listen '0.0.0.0:9001' '-listen=value'
$agent = ConvertFrom-ServiceCommandLine 'C:\a\upload-agent.exe --data \\server\share\agent'
Assert-Equal $agent.DataDir '\\server\share\agent' 'UNC folder keeps its leading backslashes'
Assert-Equal $agent.Listen $null 'missing listen address'
Assert-Equal (Split-CommandLine 'a "b c" d\"e "f\\" g\\h') @('a', 'b c', 'd"e', 'f\', 'g\\h') 'CommandLineToArgvW rules'

foreach ($value in 'plain', 'with space', 'quote"inside', 'C:\folder\', 'C:\folder with space\', '\\server\share', 'ends\\"x', '') {
    $line = 'program.exe ' + (Format-Argument $value)
    Assert-Equal (Split-CommandLine $line)[1] $value "round trip of [$value]"
}

$arguments = Get-ElevatedArgumentList 'C:\Users\Clinic\Downloads\Agent Package\install.ps1' @{
    InstallDir = 'D:\HyperQ\Upload Agent'; NoBrowser = [System.Management.Automation.SwitchParameter]$true
    Listen = '0.0.0.0:9001'; Elevated = [System.Management.Automation.SwitchParameter]$true
}
Assert-Equal $arguments @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', '"C:\Users\Clinic\Downloads\Agent Package\install.ps1"',
    '-InstallDir', '"D:\HyperQ\Upload Agent"', '-Listen', '0.0.0.0:9001', '-NoBrowser', '-Elevated') 'elevated arguments'
Assert-Equal (Get-ElevatedArgumentList 'x.ps1' @{ RemoveData = [System.Management.Automation.SwitchParameter]$false }) @(
    '-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', 'x.ps1', '-Elevated') 'unset switch is dropped'

Assert-Equal (Get-WebUiUrl '127.0.0.1:9001') 'http://localhost:9001/' 'loopback UI'
Assert-Equal (Get-WebUiUrl '0.0.0.0:9001') 'http://localhost:9001/' 'all interfaces'
Assert-Equal (Get-WebUiUrl '[::1]:9002') 'http://localhost:9002/' 'IPv6 loopback'
Assert-Equal (Get-WebUiUrl ':9001') 'http://localhost:9001/' 'empty host'
Assert-Equal (Get-WebUiUrl '192.168.1.5:9001') 'http://192.168.1.5:9001/' 'specific address'
Assert-Equal (Get-WebUiUrl '[fe80::1]:9001') 'http://[fe80::1]:9001/' 'IPv6 address'
Assert-Equal (Test-LoopbackListen '127.0.0.1:9001') $true 'loopback'
Assert-Equal (Test-LoopbackListen 'localhost:9001') $true 'localhost'
Assert-Equal (Test-LoopbackListen '0.0.0.0:9001') $false 'all interfaces are not loopback'
Assert-Failure { Split-Listen '9001' } 'listen without a host'
Assert-Failure { Split-Listen '127.0.0.1:70000' } 'port out of range'
Assert-Failure { Split-Listen '127.0.0.1:0' } 'port zero'

if ($failures) { Write-Host "$failures check(s) failed." -ForegroundColor Red; exit 1 }
Write-Host 'All installer helper checks passed.' -ForegroundColor Green
