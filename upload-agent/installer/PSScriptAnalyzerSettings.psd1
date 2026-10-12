# Invoke-ScriptAnalyzer -Path upload-agent/installer -Recurse -Settings upload-agent/installer/PSScriptAnalyzerSettings.psd1
# The compatibility rules check that the scripts run on Windows PowerShell 5.1, which every supported
# Windows version includes, as well as PowerShell 7.
@{
    IncludeDefaultRules = $true
    ExcludeRules = @(
        'PSAvoidUsingWriteHost',                # Interactive scripts that write colored progress to the console.
        'PSUseDeclaredVarsMoreThanAssignments', # common.ps1 defines names used by the scripts that dot-source it.
        'PSAvoidUsingPositionalParameters'      # Test assertions read better positionally.
    )
    Rules = @{
        PSUseCompatibleSyntax = @{ Enable = $true; TargetVersions = @('5.1', '7.0') }
        PSUseCompatibleCommands = @{
            Enable = $true
            TargetProfiles = @(
                'win-48_x64_10.0.17763.0_5.1.17763.316_x64_4.0.30319.42000_framework', # Windows 10, PowerShell 5.1
                'win-8_x64_10.0.17763.0_5.1.17763.316_x64_4.0.30319.42000_framework'   # Windows Server 2019, PowerShell 5.1
            )
        }
        PSUseCompatibleTypes = @{
            Enable = $true
            TargetProfiles = @(
                'win-48_x64_10.0.17763.0_5.1.17763.316_x64_4.0.30319.42000_framework',
                'win-8_x64_10.0.17763.0_5.1.17763.316_x64_4.0.30319.42000_framework'
            )
        }
    }
}
