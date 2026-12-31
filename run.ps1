param(
    [Parameter(Mandatory=$true)]
    [ValidateSet('Coordinator','Worker','ClientA','ClientB')]
    [string]$Role
)
$ErrorActionPreference='Stop'
& (Join-Path $PSScriptRoot 'build.ps1') -Tasks @("run$Role")
exit $LASTEXITCODE
