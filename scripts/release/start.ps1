param(
    [Alias('log-delivery-json')]
    [switch]$LogDeliveryJson,
    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]]$ExtraArgs
)
. (Join-Path $PSScriptRoot 'common.ps1')
try {
    foreach ($arg in @($ExtraArgs)) {
        if ([string]::IsNullOrEmpty($arg)) { continue }
        if ($arg -ieq '--log-delivery-json' -or $arg -ieq '/log-delivery-json') {
            $LogDeliveryJson = $true
        } elseif ($arg -ieq '--help' -or $arg -ieq '-h' -or $arg -ieq '/?') {
            Write-Host 'Usage: start.cmd [--log-delivery-json]'
            Write-Host '  --log-delivery-json, -LogDeliveryJson   Log the delivery JSON sent to and received from DELIVERY_ENDPOINT.'
            exit 0
        } else {
            throw "Unknown launch parameter: $arg. Usage: start.cmd [--log-delivery-json]"
        }
    }
    Test-ReleaseRequirements
    Import-ReleaseEnvironment
    Push-Location $releaseDirectory
    try {
        New-Item -ItemType Directory -Force -Path 'logs' | Out-Null
        $servicePort = if ($env:PORT) { $env:PORT } else { '8080' }
        Write-Host "Starting HyperQCloud at http://localhost:$servicePort/"
        Write-Host 'Uses the bundled Java runtime. Press Ctrl+C to stop. Logs: logs/service.log'
        $javaSocketDirectory = Get-ReleaseJavaSocketDirectory
        $javaArgs = @(
            '-Dfile.encoding=UTF-8',
            "-Djdk.net.unixdomain.tmpdir=$javaSocketDirectory",
            '-jar',
            (Join-Path $releaseDirectory 'app/hyperq-cloud.jar'),
            '--spring.config.location=classpath:/application.yml',
            '--logging.file.name=./logs/service.log'
        )
        if ($LogDeliveryJson) {
            Write-Host 'Delivery JSON logging enabled (--log-delivery-json). Logs contain patient details and signed download URLs.' -ForegroundColor Yellow
            $javaArgs += '--app.delivery.log-payload=true'
        }
        & (Join-Path $releaseDirectory 'runtime/bin/java.exe') @javaArgs
        exit $LASTEXITCODE
    } finally { Pop-Location }
} catch {
    Write-Host "Cannot start: $($_.Exception.Message)" -ForegroundColor Red
    exit 1
}
