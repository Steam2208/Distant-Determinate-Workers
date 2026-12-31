param()
$ErrorActionPreference = 'Stop'
& (Join-Path $PSScriptRoot 'build.ps1') -Tasks @('build', 'writeLaunchManifests')
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
& python -I (Join-Path $PSScriptRoot 'tools\prepare_lab.py')
exit $LASTEXITCODE
