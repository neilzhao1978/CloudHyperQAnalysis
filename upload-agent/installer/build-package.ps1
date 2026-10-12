<#
.SYNOPSIS
Builds the distributable HyperQ Upload Agent package.

.DESCRIPTION
Cross-compiles upload-agent.exe for 64-bit Windows and writes
dist\HyperQUploadAgent-<version>-windows-x64.zip with the installer scripts and README, plus a
.sha256 file. Needs Go 1.26 or newer on PATH. Runs on Windows PowerShell 5.1 and PowerShell 7,
including PowerShell 7 on Linux and macOS.

.PARAMETER Output
Folder for the package. Defaults to upload-agent\dist.
#>
[CmdletBinding()]
param([string]$Output = (Join-Path (Split-Path -Parent $PSScriptRoot) 'dist'))

$ErrorActionPreference = 'Stop'
$project = Split-Path -Parent $PSScriptRoot
$match = Select-String -LiteralPath (Join-Path $project 'main.go') -Pattern 'version\s*=\s*"([^"]+)"' | Select-Object -First 1
if (-not $match) { throw 'Cannot find the version in main.go.' }
$version = $match.Matches[0].Groups[1].Value
$name = "HyperQUploadAgent-$version-windows-x64"
New-Item -ItemType Directory -Path $Output -Force | Out-Null
$Output = (Resolve-Path -LiteralPath $Output).Path
$staging = Join-Path $Output $name
if (Test-Path -LiteralPath $staging) { Remove-Item -LiteralPath $staging -Recurse -Force }
New-Item -ItemType Directory -Path $staging | Out-Null

$saved = @{}
foreach ($variable in 'GOOS', 'GOARCH', 'CGO_ENABLED') { $saved[$variable] = [Environment]::GetEnvironmentVariable($variable) }
Push-Location $project
try {
    $env:GOOS = 'windows'; $env:GOARCH = 'amd64'; $env:CGO_ENABLED = '0'
    & go build -trimpath -ldflags '-s -w' -o (Join-Path $staging 'upload-agent.exe') .
    if ($LASTEXITCODE -ne 0) { throw "go build failed with exit code $LASTEXITCODE." }
} finally {
    Pop-Location
    foreach ($variable in $saved.Keys) { [Environment]::SetEnvironmentVariable($variable, $saved[$variable]) }
}

foreach ($file in 'install.ps1', 'uninstall.ps1', 'common.ps1', 'README.txt') {
    Copy-Item -LiteralPath (Join-Path $PSScriptRoot $file) -Destination $staging
}
# cmd.exe needs Windows line endings, whatever the checkout used.
foreach ($file in 'install.cmd', 'uninstall.cmd') {
    $lines = Get-Content -LiteralPath (Join-Path $PSScriptRoot $file)
    [IO.File]::WriteAllText((Join-Path $staging $file), (($lines -join "`r`n") + "`r`n"), [Text.Encoding]::ASCII)
}

$zip = Join-Path $Output "$name.zip"
if (Test-Path -LiteralPath $zip) { Remove-Item -LiteralPath $zip -Force }
Compress-Archive -Path $staging -DestinationPath $zip
$hash = (Get-FileHash -LiteralPath $zip -Algorithm SHA256).Hash.ToLowerInvariant()
[IO.File]::WriteAllText("$zip.sha256", "$hash  $name.zip`n", [Text.Encoding]::ASCII)
Remove-Item -LiteralPath $staging -Recurse -Force
Write-Host "Built $zip"
Write-Host "SHA-256 $hash"
