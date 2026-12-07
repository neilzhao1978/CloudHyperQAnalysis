$ErrorActionPreference = 'Stop'
$projectDirectory = Split-Path $PSScriptRoot -Parent
$portableJdk = Get-ChildItem -LiteralPath (Join-Path $projectDirectory '.tools') -Directory -Filter 'jdk-27*' -ErrorAction SilentlyContinue | Select-Object -First 1
$javaCommand = if ($portableJdk) { Join-Path $portableJdk.FullName 'bin/java.exe' } elseif ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin/java.exe' } else { 'java.exe' }
Push-Location $projectDirectory
try {
    & $javaCommand -jar target/hyperq-cloud-1.0.0-SNAPSHOT.jar
    exit $LASTEXITCODE
} finally { Pop-Location }
