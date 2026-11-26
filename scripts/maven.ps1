param([Parameter(ValueFromRemainingArguments = $true)][string[]]$MavenArguments)
$ErrorActionPreference = 'Stop'
$projectDirectory = Split-Path $PSScriptRoot -Parent
$portableJdk = Get-ChildItem -LiteralPath (Join-Path $projectDirectory '.tools') -Directory -Filter 'jdk-27*' -ErrorAction SilentlyContinue | Select-Object -First 1
$oldJavaHome = $env:JAVA_HOME
try {
    if ($portableJdk) { $env:JAVA_HOME = $portableJdk.FullName }
    # Prefer Maven on PATH; otherwise use the portable copy in .tools.
    $maven = (Get-Command mvn.cmd -ErrorAction SilentlyContinue).Source
    if (-not $maven) {
        $portableMaven = Get-ChildItem -LiteralPath (Join-Path $projectDirectory '.tools') -Directory -Filter 'apache-maven-*' -ErrorAction SilentlyContinue |
            Sort-Object Name -Descending | Select-Object -First 1
        if ($portableMaven) { $maven = Join-Path $portableMaven.FullName 'bin/mvn.cmd' }
    }
    if (-not $maven -or -not (Test-Path -LiteralPath $maven)) { throw 'Maven 3.9+ is required: put mvn.cmd on PATH or extract Maven into .tools/apache-maven-*.' }
    Push-Location $projectDirectory
    try { & $maven @MavenArguments; exit $LASTEXITCODE } finally { Pop-Location }
} finally { $env:JAVA_HOME = $oldJavaHome }
