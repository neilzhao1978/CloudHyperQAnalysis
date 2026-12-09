param(
    [Alias('log-delivery-json')]
    [switch]$LogDeliveryJson,
    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]]$ExtraArgs
)
$ErrorActionPreference = 'Stop'
foreach ($arg in @($ExtraArgs)) {
    if ([string]::IsNullOrEmpty($arg)) { continue }
    if ($arg -ieq '--log-delivery-json' -or $arg -ieq '/log-delivery-json') {
        $LogDeliveryJson = $true
    } elseif ($arg -ieq '--help' -or $arg -ieq '-h' -or $arg -ieq '/?') {
        Write-Host 'Usage: ./scripts/start.ps1 [--log-delivery-json]'
        Write-Host '  --log-delivery-json, -LogDeliveryJson   Log the delivery JSON sent to and received from DELIVERY_ENDPOINT.'
        exit 0
    } else {
        throw "Unknown launch parameter: $arg. Usage: ./scripts/start.ps1 [--log-delivery-json]"
    }
}
$projectDirectory = Split-Path $PSScriptRoot -Parent
$portableJdk = Get-ChildItem -LiteralPath (Join-Path $projectDirectory '.tools') -Directory -Filter 'jdk-27*' -ErrorAction SilentlyContinue | Select-Object -First 1
$javaCommand = if ($portableJdk) { Join-Path $portableJdk.FullName 'bin/java.exe' } elseif ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin/java.exe' } else { 'java.exe' }
$javaArgs = @('-jar', 'target/hyperq-cloud-1.0.0-SNAPSHOT.jar')
if ($LogDeliveryJson) {
    Write-Host 'Delivery JSON logging enabled (--log-delivery-json). Logs contain patient details and signed download URLs.' -ForegroundColor Yellow
    $javaArgs += '--app.delivery.log-payload=true'
}
Push-Location $projectDirectory
try {
    & $javaCommand @javaArgs
    exit $LASTEXITCODE
} finally { Pop-Location }
