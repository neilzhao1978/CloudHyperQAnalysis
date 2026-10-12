param([Parameter(ValueFromRemainingArguments = $true)][string[]]$MavenArguments)
$ErrorActionPreference = 'Stop'
$projectDirectory = Split-Path $PSScriptRoot -Parent
$portableJdk = Get-ChildItem -LiteralPath (Join-Path $projectDirectory '.tools') -Directory -Filter 'jdk-27*' -ErrorAction SilentlyContinue | Select-Object -First 1
$oldJavaHome = $env:JAVA_HOME
try {
    if ($portableJdk) { $env:JAVA_HOME = $portableJdk.FullName }
    Push-Location $projectDirectory
    try { & mvn.cmd @MavenArguments; exit $LASTEXITCODE } finally { Pop-Location }
} finally { $env:JAVA_HOME = $oldJavaHome }
